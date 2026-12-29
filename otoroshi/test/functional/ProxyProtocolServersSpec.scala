package functional

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{Level, Logger as LogbackLogger}
import ch.qos.logback.core.AppenderBase
import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.{Actor, Props}
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.slf4j.LoggerFactory
import otoroshi.env.Env
import otoroshi.events.TcpEvent
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute, NgTarget}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{OverrideHost, StaticResponse, StaticResponseConfig}
import otoroshi.security.IdGenerator
import otoroshi.ssl.ClientAuth
import otoroshi.ssl.pki.models.GenCsrQuery
import otoroshi.tcp.*
import play.api.Configuration
import play.api.libs.json.JsObject

import java.io.{InputStream, OutputStream}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.net.{InetSocketAddress, ServerSocket, Socket, URI}
import java.security.KeyStore
import java.security.cert.{Certificate, X509Certificate}
import java.util.concurrent.{CompletableFuture, CompletionStage, ConcurrentLinkedQueue, Executors, TimeUnit}
import javax.net.ssl.*
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

object ProxyProtocolServersSpec {

  private class TcpEvents(events: ConcurrentLinkedQueue[TcpEvent]) extends Actor {
    override def receive: Receive = {
      case event: TcpEvent => events.add(event)
      case _               => ()
    }
  }

  private def daemon(run: => Unit): Unit = {
    val thread = new Thread(() => {
      Try(run)
      ()
    })
    thread.setDaemon(true)
    thread.start()
  }

  private def copy(in: InputStream, out: OutputStream): Unit = {
    val buffer = new Array[Byte](16384)
    var read   = in.read(buffer)
    while (read != -1) {
      out.write(buffer, 0, read)
      out.flush()
      read = in.read(buffer)
    }
  }

  /** Relays the bytes of its connections to a port, like a tcp load balancer does, after writing a header. */
  private class LoadBalancer(target: Int, header: ByteString) {
    private val server = new ServerSocket(0)
    val port: Int      = server.getLocalPort
    daemon {
      while (true) {
        val client  = server.accept()
        val backend = new Socket("127.0.0.1", target)
        Seq(client, backend).foreach(_.setTcpNoDelay(true))
        backend.getOutputStream.write(header.toArray)
        backend.getOutputStream.flush()
        def relay(from: Socket, to: Socket): Unit = daemon {
          // what ends one way does not end the other one, except when a side is gone
          Try(copy(from.getInputStream, to.getOutputStream)) match {
            case Success(_) => Try(to.shutdownOutput())
            case Failure(_) => Seq(from, to).foreach(socket => Try(socket.close()))
          }
        }
        relay(client, backend)
        relay(backend, client)
      }
    }
    def stop(): Unit   = Try(server.close())
  }

  /** Answers the size of the body it receives. */
  private class SizeServer {
    private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val port: Int      = server.getAddress.getPort
    server.setExecutor(Executors.newCachedThreadPool())
    server.createContext(
      "/",
      exchange => {
        val size = exchange.getRequestBody.readAllBytes().length.toString.getBytes
        exchange.sendResponseHeaders(200, size.length)
        exchange.getResponseBody.write(size)
        exchange.close()
      }
    )
    server.start()
    def stop(): Unit   = server.stop(0)
  }

  /** Answers what it receives. */
  private class EchoServer(context: Option[SSLContext]) {
    private val server = context.map(_.getServerSocketFactory.createServerSocket(0)).getOrElse(new ServerSocket(0))
    val port: Int      = server.getLocalPort
    daemon {
      while (true) {
        val socket = server.accept()
        daemon {
          Try(copy(socket.getInputStream, socket.getOutputStream))
          socket.close()
        }
      }
    }
    def stop(): Unit   = Try(server.close())
  }
}

/**
 * The PROXY protocol on every port otoroshi listens to with tcp: the main http and https ones, the ones of the netty
 * server and of the http listeners, the ones of the tcp services. A tcp relay plays the load balancer: it writes a
 * header at the start of its connections, then forwards the bytes as they are, so the clients are regular ones.
 *
 * The header is not required here, for the calls the tests make to the admin api. See [[ProxyProtocolSpec]] for the
 * header itself, and for the connections that are closed.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.ProxyProtocolServersSpec'
 */
class ProxyProtocolServersSpec extends OtoroshiSpec with BeforeAndAfterAll {

  import ProxyProtocolServersSpec.*

  private val nettyHttpPort: Int     = TargetService.freePort
  private val nettyHttpsPort: Int    = TargetService.freePort
  private val listenerHttpPort: Int  = TargetService.freePort
  private val listenerHttpsPort: Int = TargetService.freePort

  override def serveHttps: Boolean = true

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.options.proxyProtocol.from = "127.0.0.1"
           |otoroshi.options.proxyProtocol.required = false
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.accesslog = true
           |otoroshi.next.experimental.netty-server.http-port = $nettyHttpPort
           |otoroshi.next.experimental.netty-server.https-port = $nettyHttpsPort
           |otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners {
           |  enabled = true
           |  listeners = [
           |    { id = "proxied-http", enabled = true, tls = false, h2c = true, port = $listenerHttpPort }
           |    { id = "proxied-https", enabled = true, tls = true, port = $listenerHttpsPort }
           |  ]
           |}
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  private val domain      = s"proxied-${IdGenerator.uuid}.oto.tools"
  private val sizeDomain  = s"size-${IdGenerator.uuid}.oto.tools"
  private val wsDomain    = s"ws-${IdGenerator.uuid}.oto.tools"
  private val tcpEvents   = new ConcurrentLinkedQueue[TcpEvent]()
  private val accessLogs  = new ConcurrentLinkedQueue[String]()
  private lazy val wsEcho = new WebsocketBackend().await()
  private lazy val sizes  = new SizeServer

  private var routes: Seq[NgRoute] = Seq.empty

  private given env: Env = otoroshiComponents.env

  private val trustAll: SSLContext = {
    // an X509ExtendedTrustManager is not wrapped by the jdk: no chain nor host name check
    val manager = new X509ExtendedTrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit               = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit               = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit    = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, s: Socket): Unit    = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, e: SSLEngine): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate]                                              = Array.empty
    }
    val context = SSLContext.getInstance("TLS")
    context.init(null, Array[TrustManager](manager), null)
    context
  }

  private def selfSigned(): SSLContext = {
    val cert     = env.pki
      .genSelfSignedCert(GenCsrQuery(hosts = Seq("tcp.oto.tools"), subject = Some("CN=tcp.oto.tools")))
      .futureValue
      .toOption
      .get
    val keyStore = KeyStore.getInstance("JKS")
    keyStore.load(null, null)
    keyStore.setKeyEntry("server", cert.key, Array.emptyCharArray, Array[Certificate](cert.cert))
    val manager  = KeyManagerFactory.getInstance("SunX509")
    manager.init(keyStore, Array.emptyCharArray)
    val context  = SSLContext.getInstance("TLS")
    context.init(manager.getKeyManagers, null, null)
    context
  }

  // a new client each time, for a new connection
  private def client(version: HttpClient.Version): HttpClient = HttpClient
    .newBuilder()
    .version(version)
    .sslContext(trustAll)
    .connectTimeout(java.time.Duration.ofSeconds(10))
    .build()

  private def get(port: Int, tls: Boolean, version: HttpClient.Version): HttpResponse[String] = {
    val request = HttpRequest
      .newBuilder(URI.create(s"${if (tls) "https" else "http"}://$domain:$port/api"))
      .timeout(java.time.Duration.ofSeconds(20))
      .build()
    client(version).send(request, HttpResponse.BodyHandlers.ofString())
  }

  private def through[A](target: Int, header: ByteString)(call: Int => A): A = {
    val balancer = new LoadBalancer(target, header)
    try call(balancer.port)
    finally balancer.stop()
  }

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    // otoroshi configures logback when it starts
    val appender = new AppenderBase[ILoggingEvent] {
      override def append(event: ILoggingEvent): Unit = accessLogs.add(event.getFormattedMessage)
    }
    appender.start()
    val logger   = LoggerFactory.getLogger("reactor.netty.http.server.AccessLog").asInstanceOf[LogbackLogger]
    logger.setLevel(Level.INFO)
    logger.addAppender(appender)
    val events   = env.analyticsActorSystem.actorOf(Props(new TcpEvents(tcpEvents)))
    env.analyticsActorSystem.eventStream.subscribe(events, classOf[TcpEvent])
    routes = Seq(
      createLocalRoute(
        rawDomain = Some(domain),
        target = Some(NgTarget(id = "none", hostname = "127.0.0.1", port = 1, tls = false)),
        plugins = Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[StaticResponse],
            config = NgPluginInstanceConfig(
              StaticResponseConfig(body = "${req.ip_address}", applyEl = true).json.as[JsObject]
            )
          )
        )
      ).futureValue,
      createLocalRoute(
        rawDomain = Some(sizeDomain),
        target = Some(NgTarget(id = "size", hostname = "127.0.0.1", port = sizes.port, tls = false)),
        plugins = Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]))
      ).futureValue,
      createLocalRoute(
        rawDomain = Some(wsDomain),
        target = Some(NgTarget(id = "ws", hostname = "127.0.0.1", port = wsEcho.backendPort, tls = false)),
        plugins = Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]))
      ).futureValue
    )
    // the certificates are generated a few seconds after the start
    val deadline = System.currentTimeMillis() + 60000L
    Seq(httpsPort, nettyHttpsPort, listenerHttpsPort).foreach { port =>
      while (
        !Try(get(port, tls = true, HttpClient.Version.HTTP_1_1).statusCode()).toOption.contains(200) &&
        System.currentTimeMillis() < deadline
      ) Thread.sleep(500)
    }
  }

  override def afterAll(): Unit = {
    routes.foreach(route => Try(deleteOtoroshiRoute(route).futureValue))
    Try(wsEcho.stop())
    Try(sizes.stop())
    stopAll()
  }

  private lazy val ports: Seq[(String, Int, Boolean)] = Seq(
    ("the http port", port, false),
    ("the https port", httpsPort, true),
    ("the http port of the netty server", nettyHttpPort, false),
    ("the https port of the netty server", nettyHttpsPort, true),
    ("a http listener", listenerHttpPort, false),
    ("a https listener", listenerHttpsPort, true)
  )

  "The PROXY protocol" should {

    "give the address of the caller to the routes, over http/1.1 and http/2" in {
      for {
        (name, target, tls) <- ports
        version             <- HttpClient.Version.values().toSeq.filter(v => v.name() == "HTTP_1_1" || v.name() == "HTTP_2")
        (kind, header, ip)  <- Seq(
                                 ("v1", ProxyProtocolHeaders.v1("192.0.2.1", 1234), "192.0.2.1"),
                                 ("v2", ProxyProtocolHeaders.v2("192.0.2.2", 1234), "192.0.2.2"),
                                 ("v2 ipv6", ProxyProtocolHeaders.v2("2001:db8::1", 1234), "2001:db8:0:0:0:0:0:1")
                               )
      } withClue(s"$name, $version, $kind: ") {
        val response = through(target, header)(port => get(port, tls, version))
        response.statusCode() mustBe 200
        response.body() mustBe ip
        if (tls) response.version() mustBe version
      }
    }

    "keep the address of the connections without header, or opened by the balancer for itself" in {
      val local = ProxyProtocolHeaders.v2(0x20, 0x00, ByteString.empty)
      ports.foreach { case (name, target, tls) =>
        withClue(s"$name: ") {
          get(target, tls, HttpClient.Version.HTTP_2).body() mustBe "127.0.0.1"
          through(target, local)(port => get(port, tls, HttpClient.Version.HTTP_2)).body() mustBe "127.0.0.1"
        }
      }
    }

    "leave the connections usable for several requests, large ones included" in {
      val body   = Array.fill[Byte](5 * 1024 * 1024)('a')
      val header = ProxyProtocolHeaders.v2("192.0.2.1", 1234)
      ports.foreach { case (name, target, tls) =>
        withClue(s"$name: ") {
          through(target, header) { port =>
            // no http/2 without tls: the upgrade of a request with a large body is refused, with this protocol or not
            val http   = client(if (tls) HttpClient.Version.HTTP_2 else HttpClient.Version.HTTP_1_1)
            val scheme = if (tls) "https" else "http"
            (1 to 3).foreach { _ =>
              val post = HttpRequest
                .newBuilder(URI.create(s"$scheme://$sizeDomain:$port/api"))
                .timeout(java.time.Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
              http.send(post, HttpResponse.BodyHandlers.ofString()).body() mustBe body.length.toString
              val get  = HttpRequest.newBuilder(URI.create(s"$scheme://$domain:$port/api")).build()
              http.send(get, HttpResponse.BodyHandlers.ofString()).body() mustBe "192.0.2.1"
            }
          }
        }
      }
    }

    "let the websockets go through" in {
      ports.foreach { case (name, target, tls) =>
        withClue(s"$name: ") {
          through(target, ProxyProtocolHeaders.v2("192.0.2.1", 1234)) { port =>
            val answer = new CompletableFuture[String]()
            val socket = client(HttpClient.Version.HTTP_1_1)
              .newWebSocketBuilder()
              .buildAsync(
                URI.create(s"${if (tls) "wss" else "ws"}://$wsDomain:$port/"),
                new WebSocket.Listener {
                  private val text                                               = new java.lang.StringBuilder()
                  override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
                    text.append(data)
                    if (last) answer.complete(text.toString)
                    ws.request(1)
                    null
                  }
                  override def onError(ws: WebSocket, error: Throwable): Unit    = answer.completeExceptionally(error)
                }
              )
              .get(20, TimeUnit.SECONDS)
            socket.sendText("hello", true)
            answer.get(20, TimeUnit.SECONDS) mustBe "Echo: hello"
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(20, TimeUnit.SECONDS)
          }
        }
      }
    }

    "give the address of the caller to the access log of the netty server" in {
      Seq((nettyHttpPort, false), (nettyHttpsPort, true)).foreach { case (target, tls) =>
        Seq(HttpClient.Version.HTTP_1_1, HttpClient.Version.HTTP_2).foreach { version =>
          withClue(s"tls $tls, $version: ") {
            accessLogs.clear()
            through(target, ProxyProtocolHeaders.v2("192.0.2.77", 1234))(port => get(port, tls, version))
            val deadline = System.currentTimeMillis() + 5000L
            while (accessLogs.isEmpty && System.currentTimeMillis() < deadline) Thread.sleep(50)
            accessLogs.asScala.toSeq.filterNot(_.startsWith("192.0.2.77 - ")) mustBe Seq.empty
            accessLogs.isEmpty mustBe false
          }
        }
      }
    }

    // the address is the one of the events of these services, and the balancer adds nothing to what the targets get
    "give the address of the caller to the tcp services" in {
      val echo    = new EchoServer(None)
      val tlsEcho = new EchoServer(Some(selfSigned()))
      try {
        val services = Seq(
          ("plain", TlsMode.Disabled, false, echo, false),
          ("tls", TlsMode.Enabled, false, echo, true),
          ("tls and sni", TlsMode.Enabled, true, echo, true),
          ("passthrough", TlsMode.PassThrough, false, tlsEcho, true),
          ("passthrough and sni", TlsMode.PassThrough, true, tlsEcho, true)
        ).map { case (name, mode, sni, target, tls) =>
          val service = TcpService(
            name = name,
            enabled = true,
            tls = mode,
            sni = SniSettings(enabled = sni, forwardIfNoMatch = false),
            clientAuth = ClientAuth.None,
            port = TargetService.freePort,
            rules = Seq(
              TcpRule(
                if (sni) "tcp.oto.tools" else "*",
                Seq(TcpTarget("localhost", Some("127.0.0.1"), target.port, tls = false))
              )
            ),
            tags = Seq.empty,
            metadata = Map.empty
          )
          env.datastores.tcpServiceDataStore.set(service).futureValue
          (service, tls)
        }
        try {
          services.foreach { case (service, tls) =>
            val deadline = System.currentTimeMillis() + 30000L
            while (
              !Try(new Socket("127.0.0.1", service.port).close()).isSuccess && System.currentTimeMillis() < deadline
            ) Thread.sleep(200)
            Seq(
              (ProxyProtocolHeaders.v1("192.0.2.1", 1234), "192.0.2.1:1234"),
              (ProxyProtocolHeaders.v2("192.0.2.2", 1234), "192.0.2.2:1234")
            ).foreach { case (header, address) =>
              withClue(s"${service.name}, $address: ") {
                through(service.port, header) { port =>
                  val socket = if (tls) {
                    val socket     = trustAll.getSocketFactory.createSocket("127.0.0.1", port).asInstanceOf[SSLSocket]
                    val parameters = socket.getSSLParameters
                    parameters.setServerNames(java.util.List.of(new SNIHostName("tcp.oto.tools")))
                    socket.setSSLParameters(parameters)
                    socket
                  } else new Socket("127.0.0.1", port)
                  socket.setSoTimeout(10000)
                  socket.getOutputStream.write("hello".getBytes)
                  socket.getOutputStream.flush()
                  new String(socket.getInputStream.readNBytes(5)) mustBe "hello"
                  // the event is prepared once the target is connected, and sent when the connection ends
                  Thread.sleep(200)
                  socket.close()
                }
                val eventDeadline = System.currentTimeMillis() + 10000L
                def remotes       = tcpEvents.asScala.filter(_.port == service.port).map(_.remote).toSeq
                while (!remotes.exists(_.endsWith(address)) && System.currentTimeMillis() < eventDeadline) {
                  Thread.sleep(50)
                }
                remotes.filter(_.endsWith(address)) must have size 1
              }
            }
          }
        } finally services.foreach { case (service, _) =>
          env.datastores.tcpServiceDataStore.delete(service.id).futureValue
        }
      } finally {
        echo.stop()
        tlsEcho.stop()
      }
    }
  }
}
