package functional

import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import otoroshi.next.models.{NgPluginInstance, NgRoute, NgTarget}
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import play.api.Configuration

import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * A client can send a message as soon as it knows that its connection is a websocket. The netty server and the http
 * listeners could lose this first message without any error: they upgraded the connection outside of its event loop, so
 * the message could be read before the connection was ready for it.
 *
 * It depends on a race, that was lost now and then: the clients are written with sockets, to answer as fast as possible,
 * and there are a lot of them.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.NettyWebsocketsSpec'
 */
class NettyWebsocketsSpec extends OtoroshiSpec with BeforeAndAfterAll {

  private val connections = 1000
  private val clients     = 8

  private val nettyHttpPort: Int    = TargetService.freePort
  private val nettyHttpsPort: Int   = TargetService.freePort
  private val listenerHttpPort: Int = TargetService.freePort

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.http-port = $nettyHttpPort
           |otoroshi.next.experimental.netty-server.https-port = $nettyHttpsPort
           |otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners {
           |  enabled = true
           |  listeners = [
           |    { id = "websockets", enabled = true, tls = false, port = $listenerHttpPort }
           |  ]
           |}
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  private val domain       = s"websockets-${IdGenerator.uuid}.oto.tools"
  private lazy val backend = new WebsocketBackend().await()

  private var route: NgRoute = scala.compiletime.uninitialized

  // a masked frame, as the ones of the clients have to be. the mask is only made of zeros
  private def frame(kind: Int, content: String): Array[Byte] = {
    val bytes = content.getBytes(StandardCharsets.UTF_8)
    Array[Byte]((0x80 | kind).toByte, (0x80 | bytes.length).toByte, 0, 0, 0, 0) ++ bytes
  }

  private val hello = frame(0x1, "hello")
  private val close = frame(0x8, "")

  /** opens a websocket, sends a message right after the answer to the upgrade, and gives what comes back */
  private def firstAnswer(port: Int): String = {
    val socket = new Socket("127.0.0.1", port)
    try {
      socket.setTcpNoDelay(true)
      socket.setSoTimeout(20000)
      val in     = socket.getInputStream
      val out    = socket.getOutputStream
      out.write(
        s"""GET / HTTP/1.1
           |Host: $domain:$port
           |Connection: Upgrade
           |Upgrade: websocket
           |Sec-WebSocket-Version: 13
           |Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==
           |
           |""".stripMargin.replace("\n", "\r\n").getBytes(StandardCharsets.US_ASCII)
      )
      // the backend only speaks when it is spoken to: nothing follows the headers
      val head   = new ByteArrayOutputStream()
      val buffer = new Array[Byte](4096)
      while (!head.toString.endsWith("\r\n\r\n")) {
        val read = in.read(buffer)
        if (read == -1) throw new RuntimeException(s"connection closed during the upgrade: $head")
        head.write(buffer, 0, read)
      }
      if (!head.toString.startsWith("HTTP/1.1 101 ")) throw new RuntimeException(s"no upgrade: $head")
      out.write(hello)
      val size   = in.readNBytes(2)(1) & 0x7f
      val answer = new String(in.readNBytes(size), StandardCharsets.UTF_8)
      out.write(close)
      answer
    } finally Try(socket.close())
  }

  private def answersOf(port: Int): Map[String, Int] = {
    val pool = Executors.newFixedThreadPool(clients)
    try {
      val call: Callable[String] = () => Try(firstAnswer(port)).fold(_.toString, identity)
      pool
        .invokeAll(Seq.fill(connections)(call).asJava, 5, TimeUnit.MINUTES)
        .asScala
        .toSeq
        .map(answer => Try(answer.get()).fold(_.toString, identity))
        .groupMapReduce(identity)(_ => 1)(_ + _)
    } finally pool.shutdownNow()
  }

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    // all the connections come from the same address
    val config = getOtoroshiConfig().futureValue
    updateOtoroshiConfig(config.copy(throttlingQuota = 100000L, perIpThrottlingQuota = 100000L)).futureValue
    route = createLocalRoute(
      rawDomain = Some(domain),
      target = Some(NgTarget(id = "ws", hostname = "127.0.0.1", port = backend.backendPort, tls = false)),
      plugins = Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]))
    ).futureValue
    await(2.seconds) // wait for router sync
  }

  override def afterAll(): Unit = {
    Try(deleteOtoroshiRoute(route).futureValue)
    Try(backend.stop())
    stopAll()
  }

  "the first message of a websocket" should {

    "reach the backend through the netty server" in {
      answersOf(nettyHttpPort) mustBe Map("Echo: hello" -> connections)
    }

    "reach the backend through a http listener" in {
      answersOf(listenerHttpPort) mustBe Map("Echo: hello" -> connections)
    }
  }
}
