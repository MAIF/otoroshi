package functional

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory
import otoroshi.health.HealthCheckLogic
import otoroshi.models.{HealthCheck, Target}
import play.api.{Configuration, Logger}

import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters.*
import scala.util.Try

// what a health check reads of the response of a target: sbt "testOnly functional.HealthCheck*Spec"
trait HealthCheckResponses extends PluginsTestSpecBase {

  protected val sent   = new AtomicLong(0L)
  private val executor = Executors.newCachedThreadPool()

  // answers with the number of bytes of its path, with a length or in chunks
  private val server = {
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.setExecutor(executor)
    s.createContext("/length/", exchange => answer(exchange, chunked = false))
    s.createContext("/chunks/", exchange => answer(exchange, chunked = true))
    // the same, but healthy at the end of the response
    s.createContext("/end/", exchange => answer(exchange, chunked = true, atTheEnd = true))
    s.createContext(
      "/slow",
      exchange => {
        exchange.getResponseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, 0)
        Try {
          exchange.getResponseBody.write("{".getBytes)
          exchange.getResponseBody.flush()
          Thread.sleep(5000)
        }
        exchange.close()
      }
    )
    s.start()
    s
  }

  private val address = s"127.0.0.1:${server.getAddress.getPort}"

  private def answer(exchange: HttpExchange, chunked: Boolean, atTheEnd: Boolean = false): Unit = {
    val size  = exchange.getRequestURI.getPath.split("/").last.toLong
    val chunk =
      if (atTheEnd) Array.fill[Byte](size.toInt - 7)('x') ++ "healthy".getBytes
      else "healthy ".getBytes ++ Array.fill[Byte](1016)('x')
    exchange.getResponseHeaders.set("Content-Type", "text/plain; charset=utf-8")
    exchange.sendResponseHeaders(200, if (chunked) 0 else if (size == 0) -1 else size)
    Try {
      var left = size
      while (left > 0) {
        val length = Math.min(left, chunk.length.toLong).toInt
        exchange.getResponseBody.write(chunk, 0, length)
        sent.addAndGet(length)
        left = left - length
      }
    }
    Try(exchange.close())
  }

  override def afterAll(): Unit = {
    server.stop(0)
    executor.shutdownNow()
    super.afterAll()
  }

  protected def health(path: String, healthCheck: HealthCheck => HealthCheck = identity): Option[String] = {
    val desc   = createLocalRoute().futureValue.serviceDescriptor
    val target = Target(address, "http")
    val check  = healthCheck(HealthCheck(enabled = true, url = path, logicCheck = false))
    HealthCheckLogic.checkTarget(desc.copy(healthCheck = check), target, Logger(loggerName)).futureValue
    env.datastores.healthCheckDataStore.findLast(desc).futureValue.flatMap(_.health)
  }

  private val loggerName = "health-check-responses-spec"

  // the health given by f, and if the logs say that the response was cut
  protected def healthAndWarning(f: => Option[String]): (Option[String], Boolean) = {
    val healthLogger = LoggerFactory.getLogger(loggerName).asInstanceOf[ch.qos.logback.classic.Logger]
    val logs         = new ListAppender[ILoggingEvent]()
    logs.start()
    healthLogger.addAppender(logs)
    try {
      val result = f
      (result, logs.list.asScala.exists(_.getFormattedMessage.contains("otoroshi.healthcheck.max-response-size")))
    } finally healthLogger.detachAppender(logs)
  }
}

class HealthCheckResponsesSpec extends HealthCheckResponses {

  override def configurationSpec: Configuration = Configuration.empty

  "a health check" should {
    "only read the start of the response of a target" in {
      val large = 1024L * 1024L * 1024L
      sent.set(0L)
      health(s"/chunks/$large") mustBe Some("GREEN")
      health(s"/length/$large") mustBe Some("GREEN")
      health(s"/chunks/$large", _.copy(healthyRegexChecks = Seq("^healthy"))) mustBe Some("GREEN")
      health(s"/chunks/$large", _.copy(healthyRegexChecks = Seq("sick"))) mustBe Some("RED")
      health(s"/chunks/$large", _.copy(unhealthyRegexChecks = Seq("healthy"))) mustBe Some("RED")
      sent.get() must be < 400L * 1024L * 1024L
    }
    "read one megabyte by default" in {
      val max = 1024 * 1024
      healthAndWarning(health(s"/end/$max", _.copy(healthyRegexChecks = Seq("healthy")))) mustBe (Some("GREEN"), false)
      healthAndWarning(health(s"/end/${max + 1}", _.copy(healthyRegexChecks = Seq("healthy")))) mustBe (Some("RED"), true)
    }
    "check the content of a small response" in {
      health("/length/10", _.copy(healthyRegexChecks = Seq("^healthy xx$"))) mustBe Some("GREEN")
      health("/length/0") mustBe Some("GREEN")
      health("/length/0", _.copy(healthyRegexChecks = Seq("healthy"))) mustBe Some("RED")
    }
    "fail when the response does not end in time" in {
      health("/slow", _.copy(timeout = 1000)) mustBe Some("BLACK")
    }
  }
}

class HealthCheckMaxResponseSizeSpec extends HealthCheckResponses {

  private val max = 2000

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString(s"otoroshi.healthcheck.max-response-size = $max")
  )

  "a health check" should {
    "read a response up to the size of the configuration" in {
      healthAndWarning(health(s"/end/$max", _.copy(healthyRegexChecks = Seq("healthy")))) mustBe (Some("GREEN"), false)
    }
    "warn when its regular expressions do not see the whole response" in {
      healthAndWarning(health(s"/end/${max + 1}", _.copy(healthyRegexChecks = Seq("healthy")))) mustBe (Some("RED"), true)
      healthAndWarning(
        health(s"/end/${max + 1}", _.copy(healthyStatuses = Seq(200), healthyRegexChecks = Seq("healthy")))
      ) mustBe (Some("RED"), true)
    }
    "not warn when it has no regular expression" in {
      healthAndWarning(health(s"/end/${max * 10}")) mustBe (Some("GREEN"), false)
      healthAndWarning(health(s"/end/${max * 10}", _.copy(healthyStatuses = Seq(200)))) mustBe (Some("GREEN"), false)
    }
  }
}
