package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import otoroshi.netty.NettyHttp3Client
import otoroshi.next.models.{NgRoute, NgTarget}
import otoroshi.security.IdGenerator
import otoroshi.utils.http.MtlsConfig
import play.api.Configuration

import java.io.InputStream
import java.net.http.{HttpClient, HttpRequest as JHttpRequest, HttpResponse as JHttpResponse}
import java.net.{InetSocketAddress, Socket, URI}
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.{SSLContext, SSLEngine, X509ExtendedTrustManager}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Try

/**
 * The experimental netty server wrote the content-length of the streamed responses as an int: a response of 2 GiB or
 * more reached the clients with a negative content-length (2927861760 bytes became -1367105536), and the browsers
 * showed no download progress (#3000). Its HTTP/3 server did the same.
 *
 * The backend announces a body of 3 GB but only sends its first bytes, then closes the connection: the tests read the
 * content-length the clients receive over HTTP/1.1, HTTP/2 and HTTP/3, without downloading the body.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.NettyLargeContentLengthSpec'
 */
class NettyLargeContentLengthSpec extends OtoroshiSpec with BeforeAndAfterAll {

  private val announcedLength: Long = 3000000000L

  private val nettyHttpPort: Int  = TargetService.freePort
  private val nettyHttpsPort: Int = TargetService.freePort
  private val http3Port: Int      = TargetService.freePort

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.http-port = $nettyHttpPort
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

  /**
   * announces the 3 GB, sends 1 KB, then closes the connection after a while: the HTTP/1.1 and HTTP/2 servers send the
   * response headers with the first bytes, the HTTP/3 one only once the body ends
   */
  private lazy val backend: HttpServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.setExecutor(Executors.newCachedThreadPool())
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        Try {
          exchange.getRequestBody.readAllBytes()
          exchange.getResponseHeaders.set("Content-Type", "application/octet-stream")
          exchange.sendResponseHeaders(200, announcedLength)
          exchange.getResponseBody.write(new Array[Byte](1024))
          exchange.getResponseBody.flush()
          Thread.sleep(2000)
        }
        // fewer bytes than announced: the jdk server closes the connection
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

  /** the status line and the headers of the response, read from the socket up to the empty line */
  private def h1Head(): (String, Map[String, String]) = {
    val socket = new Socket("127.0.0.1", nettyHttpPort)
    try {
      socket.setSoTimeout(30000)
      socket.getOutputStream.write(
        s"GET /api HTTP/1.1\r\nHost: $domain:$nettyHttpPort\r\nAccept: */*\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      socket.getOutputStream.flush()
      val in: InputStream = socket.getInputStream
      val head            = new java.lang.StringBuilder()
      while (head.length < 4 || head.substring(head.length - 4) != "\r\n\r\n") {
        val b = in.read()
        if (b == -1) throw new RuntimeException(s"connection closed before the end of the response headers: $head")
        head.append(b.toChar)
      }
      val lines = head.toString.trim.split("\r\n").toSeq
      val headers = lines.tail.flatMap { line =>
        line.split(":", 2) match {
          case Array(name, value) => Some(name.trim.toLowerCase -> value.trim)
          case _                  => None
        }
      }.toMap
      (lines.head, headers)
    } finally Try(socket.close())
  }

  private lazy val h2Client: HttpClient = {
    // an X509ExtendedTrustManager is not wrapped by the jdk: no chain nor host name check
    val trustAll = new X509ExtendedTrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit               = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit               = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit    = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit    = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate]                                             = Array.empty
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

  private lazy val h3Client = new NettyHttp3Client(otoroshiComponents.env)

  // -------------------------------------------------------------------------------------------------
  // lifecycle
  // -------------------------------------------------------------------------------------------------

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    domain = s"large-${IdGenerator.uuid}.oto.tools"
    route = createLocalRoute(
      rawDomain = Some(domain),
      target = Some(NgTarget(id = "large", hostname = "127.0.0.1", port = backend.getAddress.getPort, tls = false))
    ).futureValue
    await(2.seconds) // wait for router sync
  }

  override def afterAll(): Unit = {
    Try(deleteOtoroshiRoute(route).futureValue)
    Try(h3Client.close())
    Try(backend.stop(0))
    stopAll()
  }

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the netty server" should {

    "send the content-length of a response of more than 2 GiB over HTTP/1.1" in {
      val (status, headers) = h1Head()
      status mustBe "HTTP/1.1 200 OK"
      headers.get("content-length") mustBe Some(announcedLength.toString)
    }

    "send the content-length of a response of more than 2 GiB over HTTP/2" in {
      val request  = JHttpRequest
        .newBuilder(URI.create(s"https://$domain:$nettyHttpsPort/api"))
        .timeout(java.time.Duration.ofSeconds(30))
        .GET()
        .build()
      // returns once the headers are received, the body is not read
      val response = h2Client.send(request, JHttpResponse.BodyHandlers.ofInputStream())
      try {
        response.version() mustBe HttpClient.Version.HTTP_2
        response.statusCode() mustBe 200
        response.headers().firstValue("content-length").orElse(null) mustBe announcedLength.toString
      } finally Try(response.body().close())
    }
  }

  "the HTTP/3 server" should {

    "send the content-length of a response of more than 2 GiB" in {
      // resolves on the headers frame, the body is not read
      val response = Await.result(
        h3Client
          .url(s"https://$domain:$http3Port/api")
          // the h3 client only honours trustAll when mtls is on, and otoroshi serves a self signed cert here
          .withTlsConfig(MtlsConfig(mtls = true, trustAll = true, loose = true))
          .withRequestTimeout(30.seconds)
          .stream(),
        30.seconds
      )
      response.status mustBe 200
      response.headers.find(_._1.equalsIgnoreCase("content-length")).flatMap(_._2.headOption) mustBe Some(
        announcedLength.toString
      )
    }
  }
}
