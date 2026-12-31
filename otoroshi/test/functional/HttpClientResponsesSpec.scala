package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import org.apache.pekko.stream.scaladsl.Sink
import otoroshi.health.HealthCheckLogic
import otoroshi.models.{HealthCheck, Target}
import otoroshi.utils.http.HttpClientResponseTooLargeException
import otoroshi.utils.http.Implicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.ws.WSRequest

import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import scala.util.Try

// what the http clients of otoroshi read whole in memory: sbt "testOnly functional.HttpClientResponsesSpec"
class HttpClientResponsesSpec extends PluginsTestSpecBase {

  private val max = 100 * 1000

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString(s"otoroshi.options.maxHttpClientResponseInMemory = $max")
  )

  private val sent     = new AtomicLong(0L)
  private val executor = Executors.newCachedThreadPool()

  // answers with the number of bytes of its path, with a length or in chunks
  private val server = {
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.setExecutor(executor)
    s.createContext("/length/", exchange => answer(exchange, chunked = false))
    s.createContext("/chunks/", exchange => answer(exchange, chunked = true))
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

  private def answer(exchange: HttpExchange, chunked: Boolean): Unit = {
    val size  = exchange.getRequestURI.getPath.split("/").last.toLong
    val chunk = "healthy ".getBytes ++ Array.fill[Byte](1016)('x')
    exchange.getResponseHeaders.set("Content-Type", "text/plain; charset=utf-8")
    exchange.sendResponseHeaders(200, if (chunked) 0 else size)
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

  private def clients: Seq[(String, String => WSRequest)] = Seq(
    "default"         -> (url => env.Ws.classicUrl(url)),
    "default gateway" -> (url => env.gatewayClient.classicUrl(url)),
    "pekko"           -> (url => env.Ws.akkaUrl(url)),
    "netty"           -> (url => env.Ws.nettyClient.url(url))
  )

  "a response an http client reads whole in memory" should {
    Seq("default", "default gateway", "pekko", "netty").foreach { name =>
      s"have a maximum size with the $name client" in {
        val client = clients.toMap.apply(name)
        Seq("length", "chunks").foreach { kind =>
          withClue(s"$kind: ") {
            client(s"http://$address/$kind/$max").get().futureValue.bodyAsBytes.length mustBe max
            (1 to 3).foreach { _ =>
              val error = client(s"http://$address/$kind/${max + 1}").get().failed.futureValue
              error mustBe a[HttpClientResponseTooLargeException]
              error.getMessage mustBe s"the response of '127.0.0.1' is larger than $max bytes"
            }
            client(s"http://$address/$kind/10").get().futureValue.bodyAsBytes.length mustBe 10
          }
        }
      }
      s"have none when it is read as a stream with the $name client" in {
        val response = clients.toMap.apply(name)(s"http://$address/chunks/${max * 20}").withMethod("GET").stream().futureValue
        response.bodyAsSource.runWith(Sink.fold(0L)(_ + _.size)).futureValue mustBe max * 20L
      }
    }
    "have none when asked" in {
      Seq("pekko", "netty").foreach { name =>
        val request = clients.toMap.apply(name)(s"http://$address/length/${max * 20}").withoutMaxResponseSize()
        withClue(s"$name: ") { request.get().futureValue.bodyAsBytes.length mustBe max * 20 }
      }
    }
    "stop being received beyond that size" in {
      sent.set(0L)
      env.Ws.classicUrl(s"http://$address/chunks/${1024L * 1024L * 1024L}").get().failed.futureValue
      sent.get() must be < 100L * 1024L * 1024L
    }
  }

  "a health check" should {
    def health(path: String, healthCheck: HealthCheck => HealthCheck = identity): Option[String] = {
      val desc   = createLocalRoute().futureValue.serviceDescriptor
      val target = Target(address, "http")
      val check  = healthCheck(HealthCheck(enabled = true, url = path, logicCheck = false))
      HealthCheckLogic.checkTarget(desc.copy(healthCheck = check), target, logger).futureValue
      env.datastores.healthCheckDataStore.findLast(desc).futureValue.flatMap(_.health)
    }
    "only read the start of the response of a target" in {
      val huge = 1024L * 1024L * 1024L
      sent.set(0L)
      health(s"/chunks/$huge") mustBe Some("GREEN")
      health(s"/length/$huge") mustBe Some("GREEN")
      health(s"/chunks/$huge", _.copy(healthyRegexChecks = Seq("^healthy"))) mustBe Some("GREEN")
      health(s"/chunks/$huge", _.copy(healthyRegexChecks = Seq("sick"))) mustBe Some("RED")
      health(s"/chunks/$huge", _.copy(unhealthyRegexChecks = Seq("healthy"))) mustBe Some("RED")
      sent.get() must be < 400L * 1024L * 1024L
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
