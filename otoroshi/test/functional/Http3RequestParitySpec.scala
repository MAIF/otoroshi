package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.{Channel, ChannelHandlerContext, ChannelInitializer, MultiThreadIoEventLoopGroup}
import io.netty.handler.codec.http3.*
import io.netty.handler.codec.quic.*
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.util.ReferenceCountUtil
import io.netty.util.concurrent.GenericFutureListener
import org.scalatest.BeforeAndAfterAll
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgTarget}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{
  AdditionalHeadersIn,
  AdditionalHeadersOut,
  CanaryMode,
  FixedWindow,
  JQResponse,
  JsonSchemaRequestValidator,
  OverrideHost,
  RemoveHeadersOut,
  XForwardedHeaders
}
import otoroshi.security.IdGenerator
import play.api.Configuration
import play.api.libs.json.{JsValue, Json}

import java.io.ByteArrayInputStream
import java.net.http.{HttpClient, HttpRequest as JHttpRequest, HttpResponse as JHttpResponse}
import java.net.{DatagramSocket, InetAddress, InetSocketAddress, Socket, URI}
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.concurrent.{ConcurrentHashMap, TimeUnit}
import javax.net.ssl.{SSLContext, SSLEngine, X509ExtendedTrustManager}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * HTTP/3 requests received by the experimental netty server must reach the backends like the same requests received
 * over HTTP/2, both being served on the same port (h2 on tcp, h3 on udp).
 *
 * The http3 codec of netty turns the headers frame of a request stream into an http/1.1 request: it marks every request
 * without content-length as chunked (an http/3 headers frame has no end-of-stream flag, the end of the body is the end
 * of the stream) and it adds the `x-http3-scheme` and `x-http3-stream-id` headers. A GET without body (curl sends no
 * content-length) then reached the backends with `transfer-encoding: chunked`, `content-length: 0`,
 * `content-type: application/octet-stream` and the x-http3 headers, and strict http/1.1 parsers (node, pekko-http)
 * answer 400 to a request carrying both content-length and transfer-encoding. The tests drive the server with a raw
 * netty HTTP/3 client that sends what curl sends, and compare with the JDK HTTP/2 client.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.Http3RequestParitySpec'
 */
class Http3RequestParitySpec extends OtoroshiSpec with BeforeAndAfterAll {

  /** a port free for tcp AND udp: the https listener and its http3 twin share the number, like in production */
  private def freeTcpAndUdpPort: Int = {
    var found = -1
    while (found == -1) {
      val candidate = TargetService.freePort
      if (Try(new DatagramSocket(candidate)).map(_.close()).isSuccess) found = candidate
    }
    found
  }

  private val port: Int = freeTcpAndUdpPort

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.http-port = -1
           |otoroshi.next.experimental.netty-server.https-port = $port
           |otoroshi.next.experimental.netty-server.native.enabled = false
           |otoroshi.next.experimental.netty-server.http3.enabled = true
           |otoroshi.next.experimental.netty-server.http3.port = $port
           |otoroshi.next.experimental.netty-server.http3.exposedPort = $port
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  // -------------------------------------------------------------------------------------------------
  // backends
  // -------------------------------------------------------------------------------------------------

  private val products: JsValue = Json.arr(
    Json.obj("id" -> 1, "name" -> "foo", "price" -> 12, "extra" -> "x"),
    Json.obj("id" -> 2, "name" -> "bar", "price" -> 42, "extra" -> "y")
  )

  private val transformedProducts: JsValue = Json.arr(
    Json.obj("id" -> 1, "name" -> "foo", "price" -> 12),
    Json.obj("id" -> 2, "name" -> "bar", "price" -> 42)
  )

  /** what the recording backend received, its headers as they were on the wire */
  private case class Received(method: String, headers: Seq[(String, String)], body: String) {
    def header(name: String): Option[String] = headers.find(_._1.equalsIgnoreCase(name)).map(_._2)
    def names: Set[String]                   = headers.map(_._1.toLowerCase).toSet
  }

  /** the requests of the recording backend, by the value of their x-test-id header */
  private val received = new ConcurrentHashMap[String, Received]()

  /** the jdk http server keeps the headers as they came, transfer-encoding and content-length included */
  private lazy val recordingBackend: HttpServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        val body    = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val headers = exchange.getRequestHeaders.asScala.toSeq.flatMap { case (name, values) =>
          values.asScala.map(value => name -> value)
        }
        val record  = Received(exchange.getRequestMethod, headers, body)
        record.header("x-test-id").foreach(id => received.put(id, record))
        val payload = Json.stringify(products).getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, payload.length)
        exchange.getResponseBody.write(payload)
        exchange.close()
      }
    )
    server.start()
    server
  }

  private def recordingTarget: NgTarget =
    NgTarget(id = "recording", hostname = "127.0.0.1", port = recordingBackend.getAddress.getPort, tls = false)

  /** pekko-http answers 400 to a request carrying both content-length and transfer-encoding, like node */
  private lazy val strictBackend: TargetService =
    TargetService(None, "/api", "application/json", _ => Json.stringify(products)).await()

  private def strictTarget: NgTarget =
    NgTarget(id = "strict", hostname = "127.0.0.1", port = strictBackend.port, tls = false)

  // -------------------------------------------------------------------------------------------------
  // raw netty HTTP/3 client, sending what curl sends: no content-length when it has no body to send
  // -------------------------------------------------------------------------------------------------

  private lazy val clientGroup = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory())

  private case class H3Response(status: Int, headers: Map[String, String], body: String)

  private lazy val quicClientContext: QuicSslContext =
    QuicSslContextBuilder
      .forClient()
      .trustManager(InsecureTrustManagerFactory.INSTANCE)
      .applicationProtocols(Http3.supportedApplicationProtocols()*)
      .build()

  private def udpEndpoint(sni: String): Channel = {
    val codec = Http3
      .newQuicClientCodecBuilder()
      .sslEngineProvider(new java.util.function.Function[QuicChannel, QuicSslEngine] {
        override def apply(q: QuicChannel): QuicSslEngine = quicClientContext.newEngine(q.alloc(), sni, port)
      })
      .maxIdleTimeout(15000, TimeUnit.MILLISECONDS)
      .initialMaxData(10000000)
      .initialMaxStreamDataBidirectionalLocal(1000000)
      .initialMaxStreamDataBidirectionalRemote(1000000)
      .initialMaxStreamsBidirectional(100)
      .initialMaxStreamsUnidirectional(100)
      .initialMaxStreamDataUnidirectional(1000000)
      .build()
    new Bootstrap()
      .group(clientGroup)
      .channel(classOf[NioDatagramChannel])
      .handler(codec)
      .bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
      .sync()
      .channel()
  }

  private def scalaFuture[A](f: io.netty.util.concurrent.Future[A]): Future[A] = {
    val p = Promise[A]()
    f.addListener(new GenericFutureListener[io.netty.util.concurrent.Future[A]] {
      override def operationComplete(fu: io.netty.util.concurrent.Future[A]): Unit =
        if (fu.isSuccess) p.trySuccess(fu.getNow) else p.tryFailure(fu.cause())
    })
    p.future
  }

  private def connectQuic(udp: Channel): Future[QuicChannel] = {
    val init = new ChannelInitializer[QuicChannel] {
      override def initChannel(ch: QuicChannel): Unit = {
        ch.pipeline().addLast(new Http3ClientConnectionHandler())
      }
    }
    scalaFuture(
      QuicChannel
        .newBootstrap(udp)
        .handler(init)
        .remoteAddress(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        .connect()
    )
  }

  /** one request on a new stream: the headers frame, one data frame per body chunk, then the end of the stream */
  private def sendRequest(
      quic: QuicChannel,
      authority: String,
      method: String,
      path: String,
      headers: Seq[(String, String)],
      body: Seq[String]
  ): Future[H3Response] = {
    val result  = Promise[H3Response]()
    val handler = new Http3RequestStreamInboundHandler() {
      private var status                       = -1
      private var headers: Map[String, String] = Map.empty
      private val body                         = new StringBuilder()
      override def channelRead(ctx: ChannelHandlerContext, frame: Http3HeadersFrame): Unit = {
        if (status == -1) {
          status = Option(frame.headers().status()).map(_.toString.toInt).getOrElse(-1)
          headers = frame.headers().iterator().asScala.map(e => e.getKey.toString -> e.getValue.toString).toMap
        }
        ReferenceCountUtil.release(frame)
      }
      override def channelRead(ctx: ChannelHandlerContext, frame: Http3DataFrame): Unit = {
        body.append(frame.content().toString(StandardCharsets.UTF_8))
        ReferenceCountUtil.release(frame)
      }
      override def channelInputClosed(ctx: ChannelHandlerContext): Unit = {
        if (status == -1) result.tryFailure(new RuntimeException("the request stream was closed without any response"))
        else result.trySuccess(H3Response(status, headers, body.toString))
        ctx.close()
      }
      override def handleQuicException(ctx: ChannelHandlerContext, exception: QuicException): Unit = {
        result.tryFailure(exception)
      }
      override def handleHttp3Exception(ctx: ChannelHandlerContext, exception: Http3Exception): Unit = {
        result.tryFailure(exception)
      }
      override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit = {
        result.tryFailure(cause)
        ctx.close()
      }
    }
    scalaFuture(Http3.newRequestStream(quic, handler)).foreach { stream =>
      val frame = new DefaultHttp3HeadersFrame()
      frame.headers().method(method).path(path).authority(authority).scheme("https")
      headers.foreach { case (name, value) => frame.headers().add(name.toLowerCase, value) }
      if (body.isEmpty) {
        stream.writeAndFlush(frame).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
      } else {
        stream.writeAndFlush(frame)
        body.init.foreach { chunk =>
          stream.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.copiedBuffer(chunk, StandardCharsets.UTF_8)))
        }
        stream
          .writeAndFlush(new DefaultHttp3DataFrame(Unpooled.copiedBuffer(body.last, StandardCharsets.UTF_8)))
          .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
      }
    }(using ExecutionContext.parasitic)
    result.future
  }

  private def h3Call(
      domain: String,
      method: String,
      path: String = "/api",
      headers: Seq[(String, String)] = Seq.empty,
      body: Seq[String] = Seq.empty,
      timeout: FiniteDuration = 30.seconds
  ): H3Response = {
    val udp = udpEndpoint(domain)
    try {
      val quic = Await.result(connectQuic(udp), timeout)
      try Await.result(sendRequest(quic, s"$domain:$port", method, path, headers, body), timeout)
      finally Try(quic.close().sync())
    } finally Try(udp.close().sync())
  }

  // -------------------------------------------------------------------------------------------------
  // jdk HTTP/2 client, the reference
  // -------------------------------------------------------------------------------------------------

  private lazy val h2Client: HttpClient = {
    // an X509ExtendedTrustManager is not wrapped by the jdk: no chain nor host name check
    val trustAll = new X509ExtendedTrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit      = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit      = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit   = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit   = ()
      override def getAcceptedIssuers: Array[X509Certificate]                                               = Array.empty
    }
    val ctx      = SSLContext.getInstance("TLS")
    ctx.init(null, Array(trustAll), null)
    HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_2)
      .sslContext(ctx)
      .connectTimeout(java.time.Duration.ofSeconds(10))
      .build()
  }

  /**
   * `body` None: no body, Some with known length: a content-length, Some with unknown length: the body is streamed
   * without content-length
   */
  private def h2Call(
      domain: String,
      method: String,
      path: String = "/api",
      headers: Seq[(String, String)] = Seq.empty,
      body: Option[String] = None,
      knownLength: Boolean = true
  ): JHttpResponse[String] = {
    val publisher = body match {
      case None                      => JHttpRequest.BodyPublishers.noBody()
      case Some(text) if knownLength => JHttpRequest.BodyPublishers.ofString(text)
      case Some(text)                =>
        JHttpRequest.BodyPublishers.ofInputStream(() =>
          new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))
        )
    }
    val builder   = JHttpRequest
      .newBuilder(URI.create(s"https://$domain:$port$path"))
      .timeout(java.time.Duration.ofSeconds(30))
      .method(method, publisher)
    headers.foreach { case (name, value) => builder.header(name, value) }
    val response  = h2Client.send(builder.build(), JHttpResponse.BodyHandlers.ofString())
    response.version() mustBe HttpClient.Version.HTTP_2
    response
  }

  // -------------------------------------------------------------------------------------------------
  // lifecycle
  // -------------------------------------------------------------------------------------------------

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    await(2.seconds)                // wait for router sync
  }

  override def afterAll(): Unit = {
    Try(clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync())
    Try(recordingBackend.stop(0))
    Try(strictBackend.stop())
    stopAll()
  }

  private def plugin[A](config: JsValue = Json.obj())(using ct: scala.reflect.ClassTag[A]): NgPluginInstance =
    NgPluginInstance(
      plugin = NgPluginHelper.pluginId[A],
      config = NgPluginInstanceConfig(config.as[play.api.libs.json.JsObject])
    )

  private def route(target: NgTarget, plugins: Seq[NgPluginInstance]): (String, otoroshi.next.models.NgRoute) = {
    val domain = s"h3-parity-${IdGenerator.uuid}.oto.tools"
    val route  = createLocalRoute(rawDomain = Some(domain), target = Some(target), plugins = plugins).futureValue
    await(1.second) // wait for router sync
    (domain, route)
  }

  /** the request ids the two calls of a test send to the recording backend */
  private def ids(): (String, String) = (IdGenerator.uuid, IdGenerator.uuid)

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the HTTP/3 server" should {

    "forward a request without body like over HTTP/2: no invented transfer-encoding, content-type or x-http3 header" in {
      val (domain, r) = route(recordingTarget, Seq(plugin[OverrideHost]()))
      Seq("GET", "DELETE").foreach { method =>
        val (h2Id, h3Id) = ids()
        h2Call(domain, method, headers = Seq("x-test-id" -> h2Id)).statusCode() mustBe 200
        val h3           = h3Call(domain, method, headers = Seq("x-test-id" -> h3Id))
        withClue(s"$method over HTTP/3: ") {
          h3.status mustBe 200
          val fromH2 = received.get(h2Id)
          val fromH3 = received.get(h3Id)
          fromH3.method mustBe method
          fromH3.header("transfer-encoding") mustBe None
          fromH3.header("content-length") mustBe fromH2.header("content-length")
          fromH3.header("content-type") mustBe None
          fromH3.names.filter(_.startsWith("x-http3")) mustBe empty
          fromH3.body mustBe ""
          // the jdk client sends a user-agent, the raw http3 client does not
          (fromH3.names - "user-agent") mustBe (fromH2.names - "user-agent")
        }
      }
      deleteOtoroshiRoute(r).futureValue
    }

    "stream a body sent without content-length like over HTTP/2" in {
      val (domain, r)  = route(recordingTarget, Seq(plugin[OverrideHost]()))
      val chunks       = Seq("""{"name":""", """"foo",""", """"price":12}""")
      val (h2Id, h3Id) = ids()
      val h2           = h2Call(
        domain,
        "POST",
        headers = Seq("x-test-id" -> h2Id, "content-type" -> "application/json"),
        body = Some(chunks.mkString),
        knownLength = false
      )
      h2.statusCode() mustBe 200
      val h3           = h3Call(
        domain,
        "POST",
        headers = Seq("x-test-id" -> h3Id, "content-type" -> "application/json"),
        body = chunks
      )
      h3.status mustBe 200
      val fromH2       = received.get(h2Id)
      val fromH3       = received.get(h3Id)
      fromH3.body mustBe chunks.mkString
      fromH3.body mustBe fromH2.body
      fromH3.header("content-type") mustBe Some("application/json")
      fromH3.header("transfer-encoding") mustBe fromH2.header("transfer-encoding")
      fromH3.header("content-length") mustBe fromH2.header("content-length")
      fromH3.names.filter(_.startsWith("x-http3")) mustBe empty
      (fromH3.names - "user-agent") mustBe (fromH2.names - "user-agent")
      deleteOtoroshiRoute(r).futureValue
    }

    "forward a body sent with a content-length like over HTTP/2" in {
      val (domain, r)  = route(recordingTarget, Seq(plugin[OverrideHost]()))
      val payload      = """{"name":"foo","price":12}"""
      val (h2Id, h3Id) = ids()
      h2Call(
        domain,
        "POST",
        headers = Seq("x-test-id" -> h2Id, "content-type" -> "application/json"),
        body = Some(payload)
      ).statusCode() mustBe 200
      val h3           = h3Call(
        domain,
        "POST",
        headers = Seq(
          "x-test-id"      -> h3Id,
          "content-type"   -> "application/json",
          "content-length" -> payload.getBytes(StandardCharsets.UTF_8).length.toString
        ),
        body = Seq(payload)
      )
      h3.status mustBe 200
      val fromH2       = received.get(h2Id)
      val fromH3       = received.get(h3Id)
      fromH3.body mustBe payload
      fromH3.header("content-length") mustBe Some(payload.getBytes(StandardCharsets.UTF_8).length.toString)
      fromH3.header("transfer-encoding") mustBe None
      fromH3.names.filter(_.startsWith("x-http3")) mustBe empty
      (fromH3.names - "user-agent") mustBe (fromH2.names - "user-agent")
      deleteOtoroshiRoute(r).futureValue
    }

    "report the HTTP/3 version of the request, like HTTP/2 reports its own" in {
      val (domain, r)  = route(
        recordingTarget,
        Seq(
          plugin[OverrideHost](),
          plugin[AdditionalHeadersIn](Json.obj("headers" -> Json.obj("x-request-version" -> "${req.version}")))
        )
      )
      val (h2Id, h3Id) = ids()
      h2Call(domain, "GET", headers = Seq("x-test-id" -> h2Id)).statusCode() mustBe 200
      h3Call(domain, "GET", headers = Seq("x-test-id" -> h3Id)).status mustBe 200
      received.get(h2Id).header("x-request-version") mustBe Some("HTTP/2.0")
      received.get(h3Id).header("x-request-version") mustBe Some("HTTP/3.0")
      deleteOtoroshiRoute(r).futureValue
    }

    "answer the reported route transforming the response with jq (strict backend)" in {
      val (domain, r) = route(
        strictTarget,
        Seq(
          plugin[OverrideHost](),
          plugin[JQResponse](
            Json.obj(
              "filter" -> """if type == "array" then map({id, name, price}) else {id, name, price} end"""
            )
          ),
          plugin[RemoveHeadersOut](Json.obj("header_names" -> Json.arr("X-Powered-By"))),
          plugin[AdditionalHeadersOut](Json.obj("headers" -> Json.obj("x-out" -> "out"))),
          plugin[JsonSchemaRequestValidator](Json.obj("schema" -> """{"type":"object"}""")),
          plugin[AdditionalHeadersIn](Json.obj("headers" -> Json.obj("x-in" -> "in")))
        )
      )
      val h2          = h2Call(domain, "GET")
      h2.statusCode() mustBe 200
      Json.parse(h2.body()) mustBe transformedProducts
      val h3          = h3Call(domain, "GET")
      withClue(s"HTTP/3 response: $h3") {
        h3.status mustBe 200
        Json.parse(h3.body) mustBe transformedProducts
        h3.headers.get("x-out") mustBe Some("out")
      }
      deleteOtoroshiRoute(r).futureValue
    }

    "answer the reported route with canary mode and a rate limit (strict backend)" in {
      val (domain, r) = route(
        strictTarget,
        Seq(
          plugin[OverrideHost](),
          plugin[XForwardedHeaders](),
          plugin[CanaryMode](Json.obj("traffic" -> 0.2, "targets" -> Json.arr(strictTarget.json), "root" -> "/")),
          plugin[FixedWindow]()
        )
      )
      h2Call(domain, "GET").statusCode() mustBe 200
      (1 to 10).foreach { i =>
        val h3 = h3Call(domain, "GET")
        withClue(s"HTTP/3 call $i: $h3") {
          h3.status mustBe 200
          Json.parse(h3.body) mustBe products
        }
      }
      deleteOtoroshiRoute(r).futureValue
    }
  }
}
