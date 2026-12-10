package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import io.netty.bootstrap.Bootstrap
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.{Channel, ChannelHandlerContext, MultiThreadIoEventLoopGroup}
import io.netty.handler.codec.http3.*
import io.netty.handler.codec.quic.*
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.util.ReferenceCountUtil
import org.scalatest.BeforeAndAfterAll
import otoroshi.next.models.{NgRoute, NgTarget}
import otoroshi.security.IdGenerator
import play.api.Configuration

import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration.*
import scala.concurrent.{Await, Promise}
import scala.util.Try

/**
 * The HTTP/3 server of the experimental netty server wrote the headers and the chunks of a streamed or chunked response
 * without flushing them, from outside the event loop: netty only queues such a write, without waking the event loop up,
 * so the response waited for the next wake up (a quic timer, an incoming packet), at worst the end of the body. It also
 * wrote the chunks as fast as the backend sent them, whatever the pace of the client: the whole body piled up in memory
 * and nothing slowed the backend down (#3004).
 *
 * Run it alone with:
 *   sbt 'testOnly functional.Http3ResponseStreamingSpec'
 */
class Http3ResponseStreamingSpec extends OtoroshiSpec with BeforeAndAfterAll {

  private val nettyHttpsPort: Int = TargetService.freePort
  private val http3Port: Int      = TargetService.freePort

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.http-port = -1
           |otoroshi.next.experimental.netty-server.https-port = $nettyHttpsPort
           |otoroshi.next.experimental.netty-server.native.enabled = false
           |otoroshi.next.experimental.netty-server.http3.enabled = true
           |otoroshi.next.experimental.netty-server.http3.port = $http3Port
           |otoroshi.next.experimental.netty-server.http3.exposedPort = $http3Port
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  // -------------------------------------------------------------------------------------------------
  // backend
  // -------------------------------------------------------------------------------------------------

  private val firstPart: String = "first-part;"
  private val lastPart: String  = "last-part"

  /** the backend holds its body after the first part until the test counts this latch down */
  private val release = new AtomicReference[CountDownLatch](new CountDownLatch(0))

  private val largeLength: Long = 128L * 1024L * 1024L

  /** what the backend wrote of the large body so far */
  private val largeWritten = new AtomicLong(0L)

  /**
   * `mode=chunked` and `mode=fixed`: the first part, then the last one once released, without and with a
   * content-length. `mode=large`: 128 MB as fast as they are read.
   */
  private lazy val backend: HttpServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.setExecutor(Executors.newCachedThreadPool())
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        Try {
          exchange.getRequestBody.readAllBytes()
          exchange.getResponseHeaders.set("Content-Type", "text/plain")
          val out = exchange.getResponseBody
          Option(exchange.getRequestURI.getQuery).getOrElse("") match {
            case "mode=large" =>
              exchange.sendResponseHeaders(200, largeLength)
              val chunk = new Array[Byte](64 * 1024)
              while (largeWritten.get() < largeLength) {
                out.write(chunk)
                largeWritten.addAndGet(chunk.length.toLong)
              }
            case query        =>
              val latch = release.get()
              val body  = (firstPart + lastPart).getBytes(StandardCharsets.UTF_8)
              exchange.sendResponseHeaders(200, if (query == "mode=fixed") body.length.toLong else 0L)
              out.write(firstPart.getBytes(StandardCharsets.UTF_8))
              out.flush()
              latch.await(30, TimeUnit.SECONDS)
              out.write(lastPart.getBytes(StandardCharsets.UTF_8))
          }
        }
        Try(exchange.close())
      }
    )
    server.start()
    server
  }

  private var route: NgRoute = scala.compiletime.uninitialized
  private var domain: String = scala.compiletime.uninitialized

  // -------------------------------------------------------------------------------------------------
  // clients
  // -------------------------------------------------------------------------------------------------

  private lazy val clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())

  private lazy val quicClientContext: QuicSslContext =
    QuicSslContextBuilder
      .forClient()
      .trustManager(InsecureTrustManagerFactory.INSTANCE)
      .applicationProtocols(Http3.supportedApplicationProtocols()*)
      .build()

  /** what a raw HTTP/3 request received so far */
  private class Exchange {
    val status: Promise[Int]   = Promise[Int]()
    val body: StringBuffer     = new StringBuffer()
    val ended: Promise[String] = Promise[String]()
  }

  /**
   * a raw HTTP/3 request, `readBody` false: it reads the headers of the response then stops reading, and quic flow
   * control lets the server send at most the 1 MB window of the stream. The http3 client of otoroshi cannot be used
   * here: its `stream()` only answers once the stream is closed
   */
  private def rawRequest(path: String, readBody: Boolean): (Channel, QuicChannel, Exchange) = {
    val codec    = Http3
      .newQuicClientCodecBuilder()
      .sslEngineProvider(new java.util.function.Function[QuicChannel, QuicSslEngine] {
        override def apply(q: QuicChannel): QuicSslEngine = quicClientContext.newEngine(q.alloc(), domain, http3Port)
      })
      .maxIdleTimeout(30000, TimeUnit.MILLISECONDS)
      .initialMaxData(10000000)
      .initialMaxStreamDataBidirectionalLocal(1000000)
      .initialMaxStreamDataBidirectionalRemote(1000000)
      .initialMaxStreamsBidirectional(100)
      .initialMaxStreamsUnidirectional(100)
      .initialMaxStreamDataUnidirectional(1000000)
      .build()
    val udp      = new Bootstrap()
      .group(clientGroup)
      .channel(classOf[NioDatagramChannel])
      .handler(codec)
      .bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
      .sync()
      .channel()
    val quic     = QuicChannel
      .newBootstrap(udp)
      .handler(new Http3ClientConnectionHandler())
      .remoteAddress(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), http3Port))
      .connect()
      .get(10, TimeUnit.SECONDS)
    val exchange = new Exchange()
    val stream   = Http3
      .newRequestStream(
        quic,
        new Http3RequestStreamInboundHandler() {
          override def channelRead(ctx: ChannelHandlerContext, frame: Http3HeadersFrame): Unit = {
            if (!readBody) ctx.channel().config().setAutoRead(false)
            exchange.status.trySuccess(Option(frame.headers().status()).map(_.toString.toInt).getOrElse(-1))
            ReferenceCountUtil.release(frame)
          }
          override def channelRead(ctx: ChannelHandlerContext, frame: Http3DataFrame): Unit = {
            exchange.body.append(frame.content().toString(StandardCharsets.UTF_8))
            ReferenceCountUtil.release(frame)
          }
          override def channelInputClosed(ctx: ChannelHandlerContext): Unit = {
            exchange.status.tryFailure(new RuntimeException("the request stream was closed without any response"))
            exchange.ended.trySuccess(exchange.body.toString)
            ctx.close()
          }
        }
      )
      .get(10, TimeUnit.SECONDS)
    val frame    = new DefaultHttp3HeadersFrame()
    frame.headers().method("GET").path(path).authority(s"$domain:$http3Port").scheme("https")
    stream.writeAndFlush(frame).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
    (udp, quic, exchange)
  }

  /** waits until the body received so far contains `expected` */
  private def awaitBody(exchange: Exchange, expected: String, timeout: FiniteDuration): String = {
    val deadline = timeout.fromNow
    while (!exchange.body.toString.contains(expected) && deadline.hasTimeLeft()) Thread.sleep(20)
    exchange.body.toString
  }

  // -------------------------------------------------------------------------------------------------
  // lifecycle
  // -------------------------------------------------------------------------------------------------

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    domain = s"h3-streaming-${IdGenerator.uuid}.oto.tools"
    route = createLocalRoute(
      rawDomain = Some(domain),
      target = Some(NgTarget(id = "streaming", hostname = "127.0.0.1", port = backend.getAddress.getPort, tls = false))
    ).futureValue
    await(2.seconds) // wait for router sync
  }

  override def afterAll(): Unit = {
    Try(release.get().countDown())
    Try(deleteOtoroshiRoute(route).futureValue)
    Try(clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync())
    Try(backend.stop(0))
    stopAll()
  }

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  private def streamsBeforeTheEnd(mode: String): Unit = {
    val latch                 = new CountDownLatch(1)
    release.set(latch)
    val (udp, quic, exchange) = rawRequest(s"/api?mode=$mode", readBody = true)
    try {
      // the backend holds the rest of its body until the latch is released
      Await.result(exchange.status.future, 10.seconds) mustBe 200
      awaitBody(exchange, firstPart, 10.seconds) mustBe firstPart
      exchange.ended.isCompleted mustBe false
      latch.countDown()
      Await.result(exchange.ended.future, 10.seconds) mustBe firstPart + lastPart
    } finally {
      latch.countDown()
      Try(quic.close().sync())
      Try(udp.close().sync())
    }
  }

  "the HTTP/3 server" should {

    "send the headers and the first bytes of a chunked response before its end" in {
      streamsBeforeTheEnd("chunked")
    }

    "send the headers and the first bytes of a response with a content-length before its end" in {
      streamsBeforeTheEnd("fixed")
    }

    "read the body of the backend at the pace of the client" in {
      largeWritten.set(0L)
      val (udp, quic, exchange) = rawRequest("/api?mode=large", readBody = false)
      try {
        // the backend writes as long as otoroshi reads: it has to stop once the window of the stream is full
        Thread.sleep(3000)
        val written = largeWritten.get()
        withClue(s"the backend wrote $written bytes of $largeLength to a client that reads nothing: ") {
          written must be < (32L * 1024L * 1024L)
        }
        Await.result(exchange.status.future, 10.seconds) mustBe 200
      } finally {
        Try(quic.close().sync())
        Try(udp.close().sync())
      }
    }
  }
}
