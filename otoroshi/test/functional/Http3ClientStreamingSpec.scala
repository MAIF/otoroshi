package functional

import com.typesafe.config.ConfigFactory
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.{ByteBufUtil, Unpooled}
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.{Channel, ChannelFuture, ChannelFutureListener, ChannelHandlerContext, ChannelInitializer, MultiThreadIoEventLoopGroup}
import io.netty.handler.codec.http3.*
import io.netty.handler.codec.quic.*
import io.netty.pkitesting.CertificateBuilder.Algorithm
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import io.netty.util.ReferenceCountUtil
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import otoroshi.models.HttpProtocols
import otoroshi.netty.{NettyHttp3Client, NettyHttp3ClientWsRequest}
import otoroshi.next.models.{NgTarget, NgTlsConfig}
import otoroshi.security.IdGenerator
import otoroshi.utils.http.MtlsConfig
import play.api.Configuration
import play.api.libs.ws.SourceBody

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{InetAddress, InetSocketAddress, URI}
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.Try

/**
 * The HTTP/3 client of otoroshi (`NettyHttp3Client`, used for the targets whose protocol is HTTP/3) only resolved
 * `stream()` once the stream was closed: its `andThen` waited for the close of the stream, blocking a thread, so a
 * response could not be streamed and the whole body piled up in memory first. It also read the response body and
 * pulled the request body without backpressure, sent the request body late (writes without flush from outside the
 * event loop), and decoded the response body as ASCII text, which corrupted every byte above 0x7f (#3006).
 *
 * This spec drives the client against a raw netty HTTP/3 server, directly and through a route whose target speaks
 * HTTP/3, to check that the response and the request go at the pace of both sides, and that a body comes out byte
 * for byte.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.Http3ClientStreamingSpec'
 */
class Http3ClientStreamingSpec extends OtoroshiSpec with BeforeAndAfterAll {

  private lazy val h3Client = new NettyHttp3Client(otoroshiComponents.env)
  private def mat           = otoroshiComponents.env.otoroshiMaterializer

  // released by the tests to let the backend send the end of a slow response
  private val slowLatch         = new AtomicReference[CountDownLatch](new CountDownLatch(1))
  // what the backend has written of the large response
  private val largeWritten      = new AtomicLong(0L)
  private val largeSize: Long   = 64L * 1024L * 1024L
  private val largeChunk        = Array.fill[Byte](64 * 1024)('x'.toByte)
  // the first chunk of a request body the backend received
  private val firstRequestChunk = new AtomicReference[Promise[String]](Promise[String]())
  // a body made of every byte value
  private val binaryBody        = Array.tabulate[Byte](16 * 256)(i => (i % 256).toByte)

  private val group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())

  private lazy val serverBundle: X509Bundle = new CertificateBuilder()
    .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
    .notAfter(Instant.now().plus(1, ChronoUnit.DAYS))
    .subject("CN=localhost, O=Otoroshi Test")
    .algorithm(Algorithm.ecp256)
    .addSanDnsName("localhost")
    .setIsCertificateAuthority(true)
    .buildSelfSigned()

  private lazy val backend: Channel = {
    val sslContext = QuicSslContextBuilder
      .forServer(serverBundle.getKeyPair.getPrivate, null, serverBundle.getCertificate)
      .applicationProtocols(Http3.supportedApplicationProtocols()*)
      .build()
    val codec      = Http3
      .newQuicServerCodecBuilder()
      .sslContext(sslContext)
      .maxIdleTimeout(30000, TimeUnit.MILLISECONDS)
      .initialMaxData(10000000)
      .initialMaxStreamDataBidirectionalLocal(1000000)
      .initialMaxStreamDataBidirectionalRemote(1000000)
      .initialMaxStreamsBidirectional(100)
      .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
      .handler(new ChannelInitializer[QuicChannel] {
        override def initChannel(ch: QuicChannel): Unit = {
          ch.pipeline()
            .addLast(new Http3ServerConnectionHandler(new ChannelInitializer[QuicStreamChannel] {
              override def initChannel(ch: QuicStreamChannel): Unit = ch.pipeline().addLast(new BackendHandler())
            }))
        }
      })
      .build()
    new Bootstrap()
      .group(group)
      .channel(classOf[NioDatagramChannel])
      .handler(codec)
      .bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
      .sync()
      .channel()
  }

  private lazy val backendPort: Int = backend.localAddress().asInstanceOf[InetSocketAddress].getPort

  /**
   * the backend, by path:
   *   - /slow: sends `first-part;`, waits for `slowLatch`, then sends `last-part`
   *   - /large: sends `largeSize` bytes, each chunk once the previous one is written, so at the pace of the client
   *   - /binary: sends `binaryBody`
   *   - /stall: never reads the request body, and never answers
   *   - /echo: answers the request body once it is complete, and records its first chunk in `firstRequestChunk`
   */
  private class BackendHandler extends Http3RequestStreamInboundHandler {

    private var path: String = ""
    private val received     = new ByteArrayOutputStream()

    override def channelRead(ctx: ChannelHandlerContext, frame: Http3HeadersFrame): Unit = {
      path = frame.headers().path().toString
      ReferenceCountUtil.release(frame)
      if (path == "/stall") ctx.channel().config().setAutoRead(false)
    }

    override def channelRead(ctx: ChannelHandlerContext, frame: Http3DataFrame): Unit = {
      val bytes = ByteBufUtil.getBytes(frame.content())
      ReferenceCountUtil.release(frame)
      if (received.size() == 0) firstRequestChunk.get().trySuccess(new String(bytes, StandardCharsets.UTF_8))
      received.write(bytes)
    }

    override def channelInputClosed(ctx: ChannelHandlerContext): Unit = path match {
      case "/slow"   =>
        writeHeaders(ctx)
        writeData(ctx, "first-part;".getBytes(StandardCharsets.UTF_8))
        val latch = slowLatch.get()
        new Thread(() => {
          latch.await(20, TimeUnit.SECONDS)
          writeData(ctx, "last-part".getBytes(StandardCharsets.UTF_8)).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
          ()
        }).start()
      case "/large"  =>
        writeHeaders(ctx)
        writeLarge(ctx, largeSize)
      case "/binary" =>
        writeHeaders(ctx)
        writeData(ctx, binaryBody).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
      case _         =>
        writeHeaders(ctx)
        writeData(ctx, received.toByteArray).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
    }

    private def writeHeaders(ctx: ChannelHandlerContext): ChannelFuture = {
      val frame = new DefaultHttp3HeadersFrame()
      frame.headers().status("200")
      ctx.writeAndFlush(frame)
    }

    private def writeData(ctx: ChannelHandlerContext, bytes: Array[Byte]): ChannelFuture =
      ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(bytes)))

    private def writeLarge(ctx: ChannelHandlerContext, remaining: Long): Unit = {
      if (remaining <= 0) {
        ctx.channel().asInstanceOf[QuicStreamChannel].shutdownOutput()
      } else {
        writeData(ctx, largeChunk).addListener(new ChannelFutureListener {
          override def operationComplete(future: ChannelFuture): Unit = {
            if (future.isSuccess) {
              largeWritten.addAndGet(largeChunk.length)
              writeLarge(ctx, remaining - largeChunk.length)
            }
          }
        })
      }
    }
  }

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString("""
           |otoroshi.next.state-sync-interval = 5
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  override def beforeAll(): Unit = {
    startOtoroshi()
    backendPort
  }

  override def afterAll(): Unit = {
    Try(backend.close().sync())
    Try(group.shutdownGracefully().sync())
    stopAll()
  }

  private def request(path: String): NettyHttp3ClientWsRequest = {
    h3Client
      .url(s"https://localhost:$backendPort$path")
      // the backend serves a self signed certificate: the h3 client only honours trustAll when mtls is on
      .withTlsConfig(MtlsConfig(mtls = true, trustAll = true, loose = true))
  }

  "The HTTP/3 client" should {

    "give the response as soon as its headers are there, and its body as it comes" in {
      slowLatch.set(new CountDownLatch(1))
      val latch  = slowLatch.get()
      val future = request("/slow").stream()
      // the body can only be read once: it is read chunk by chunk
      val body   =
        try {
          // the backend holds the end of the body: the response must not wait for it
          val response = Await.result(future, 3.seconds)
          response.status mustBe 200
          val body     = response.bodyAsSource.runWith(Sink.queue[ByteString]())(using mat)
          Await.result(body.pull(), 3.seconds).map(_.utf8String) mustBe Some("first-part;")
          body
        } finally {
          latch.countDown()
        }
      def rest(acc: ByteString): ByteString = Await.result(body.pull(), 10.seconds) match {
        case Some(chunk) => rest(acc ++ chunk)
        case None        => acc
      }
      rest(ByteString.empty).utf8String mustBe "last-part"
    }

    "read the response body at the pace of its consumer" in {
      largeWritten.set(0L)
      val future = request("/large").stream()
      // nobody reads the body: the backend must be held back by the flow control of quic
      Thread.sleep(3000)
      val written = largeWritten.get()
      withClue(s"the backend wrote $written bytes of $largeSize while nobody read the body: ") {
        written must be < (largeSize / 2)
      }
      // once read, the body comes whole
      val response = Await.result(future, 1.second)
      Await.result(response.bodyAsSource.runFold(0L)(_ + _.size)(using mat), 60.seconds) mustBe largeSize
    }

    "give the response body byte for byte" in {
      val response = Await.result(request("/binary").get(), 10.seconds)
      response.status mustBe 200
      response.bodyAsBytes mustBe ByteString(binaryBody)
    }

    "send the request body as it comes" in {
      val firstChunk = Promise[String]()
      firstRequestChunk.set(firstChunk)
      val release    = Promise[ByteString]()
      val body       = Source.single(ByteString("first-chunk;")).concat(Source.future(release.future))
      val future     = request("/echo")
        .copy(method = "POST", body = SourceBody(body), headers = Map("Content-Type" -> Seq("text/plain")))
        .stream()
      try {
        // the client holds the end of the body: its beginning must reach the backend anyway
        Await.result(firstChunk.future, 3.seconds) mustBe "first-chunk;"
      } finally {
        release.trySuccess(ByteString("last-chunk"))
      }
      val response = Await.result(future, 10.seconds)
      response.status mustBe 200
      Await.result(response.bodyAsSource.runFold(ByteString.empty)(_ ++ _)(using mat), 10.seconds).utf8String mustBe
      "first-chunk;last-chunk"
    }

    "read the request body at the pace of the backend" in {
      val pulled = new AtomicLong(0L)
      val body   = Source
        .repeat(ByteString(largeChunk))
        .take(largeSize / largeChunk.length)
        .map { chunk =>
          pulled.addAndGet(chunk.size)
          chunk
        }
      request("/stall")
        .copy(method = "POST", body = SourceBody(body), headers = Map("Content-Type" -> Seq("text/plain")))
        .stream()
      // the backend does not read the body: the client must be held back by the flow control of quic
      Thread.sleep(3000)
      val read   = pulled.get()
      withClue(s"the client read $read bytes of $largeSize of the request body while the backend read nothing: ") {
        read must be < (largeSize / 2)
      }
    }

    "let a route whose target speaks HTTP/3 stream its response" in {
      slowLatch.set(new CountDownLatch(1))
      val latch  = slowLatch.get()
      val domain = s"h3-target-${IdGenerator.uuid}.oto.tools"
      val route  = createLocalRoute(
        rawDomain = Some(domain),
        target = Some(
          NgTarget(
            id = "h3-backend",
            hostname = "127.0.0.1",
            port = backendPort,
            tls = true,
            protocol = HttpProtocols.HTTP_3_0,
            // the backend serves a self signed certificate
            tlsConfig = NgTlsConfig(enabled = true, trustAll = true, loose = true)
          )
        )
      ).futureValue
      await(2.seconds) // wait for router sync
      val ec     = ExecutionContext.global
      val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
      def readUpTo(in: InputStream, size: Int): String = {
        val bytes = in.readNBytes(size)
        new String(bytes, StandardCharsets.UTF_8)
      }
      try {
        val in =
          try {
            // the backend holds the end of the body: the response and its beginning must go through anyway
            val response = client
              .sendAsync(
                HttpRequest.newBuilder(URI.create(s"http://$domain:$port/slow")).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()
              )
              .get(5, TimeUnit.SECONDS)
            response.statusCode() mustBe 200
            val in       = response.body()
            Await.result(Future(readUpTo(in, "first-part;".length))(using ec), 5.seconds) mustBe "first-part;"
            in
          } finally {
            latch.countDown()
          }
        Await.result(Future(new String(in.readAllBytes(), StandardCharsets.UTF_8))(using ec), 10.seconds) mustBe
        "last-part"
      } finally {
        Try(deleteOtoroshiRoute(route).futureValue)
      }
    }
  }
}
