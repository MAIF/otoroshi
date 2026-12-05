package functional

import com.typesafe.config.ConfigFactory
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import otoroshi.api.Otoroshi
import otoroshi.env.Env
import otoroshi.ssl.{Cert, ClientAuth, DynamicSSLEngineProvider}
import play.api.Configuration
import play.api.libs.json.{JsObject, Json}
import play.core.server.ServerConfig

import java.io.{BufferedInputStream, ByteArrayOutputStream, EOFException}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * End to end proofs of the defects of the INBOUND TLS stack (JDK engines: the pekko https listener, the netty
 * server, the custom http listeners) found by the TLS stack review of 2026-12-04, still to fix: see
 * manual/_doc-research/tls-stack-review-2026-12.md, the numbers of the tests are the ones of the review.
 *
 * Every `toFix` test asserts the correct behaviour, so it is reported pending while the defect is there (with the
 * failure message as the proof), and fails once the defect is fixed, to have its marker removed. The "(control)"
 * tests check that the harness works, so that a pending test cannot come from a broken harness.
 *
 * The instance is started here, with the pekko https listener and the experimental netty server. The server
 * certificates are registered in the running provider (`DynamicSSLEngineProvider.addCertificates`), the probes are
 * raw `SSLSocket`s that set the SNI (or none) and the protocol explicitly, and read back the served certificate.
 */
class TlsKnownDefectsInboundSpec extends OtoroshiSpec with ToFix {

  private val nettyHttpsPort: Int = TargetService.freePort
  private val listenerPort: Int   = TargetService.freePort
  private val otoRef              = new AtomicReference[Otoroshi]()
  private var otoEnv: Env         = scala.compiletime.uninitialized

  // the instance is started here rather than by startOtoroshi, the helpers poll its proxy state
  override def proxyStateEnv: Option[Env] = Option(otoEnv)

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
          |otoroshi.next.state-sync-interval = 500
          |otoroshi.ssl.trust.strictBackendServerValidation = "strict"
          |otoroshi.ssl.fromOutside.clientAuth = "Dynamic"
          |otoroshi.next.experimental.netty-server.enabled = true
          |otoroshi.next.experimental.netty-server.http-port = -1
          |otoroshi.next.experimental.netty-server.https-port = $nettyHttpsPort
          |otoroshi.next.experimental.netty-server.native.enabled = false
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  private val servers = Seq("pekko" -> httpsPort, "netty" -> nettyHttpsPort)

  // -------------------------------------------------------------------------------------------------
  // certificates (netty pkitesting)
  // -------------------------------------------------------------------------------------------------

  private val rsaDomain      = "rsa.inbound.tofix.tools"
  private val ecDomain       = "ec.inbound.tofix.tools"
  private val caseDomain     = "api.case.tofix.tools"
  private val listenerDomain = "listener.inbound.tofix.tools"

  private def builder(days: Long): CertificateBuilder =
    new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(days, ChronoUnit.DAYS))

  private lazy val testCaBundle: X509Bundle = builder(3650)
    .subject("CN=ToFix Inbound CA, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private def serverBundle(host: String, algorithm: Algorithm, days: Long): X509Bundle =
    builder(days)
      .subject(s"CN=$host, O=Otoroshi Test")
      .algorithm(algorithm)
      .addSanDnsName(host)
      .applyKeyUsage(algorithm)
      .addExtendedKeyUsageServerAuth()
      .buildIssuedBy(testCaBundle)

  extension (b: CertificateBuilder) {
    // an EC key cannot encipher: digitalSignature only
    private def applyKeyUsage(algorithm: Algorithm): CertificateBuilder =
      if (algorithm == Algorithm.rsa2048) b.setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
      else b.setKeyUsage(true, KeyUsage.digitalSignature)
  }

  private def toCert(id: String, bundle: X509Bundle): Cert =
    Cert(id, bundle.getCertificatePEM, bundle.getPrivateKeyPEM).copy(id = id)

  // the rsa certificate lives the longest, so that randomIfNotFound picks it (and not the ec one, see #7)
  private lazy val rsaCert      = toCert("tofix-inbound-rsa", serverBundle(rsaDomain, Algorithm.rsa2048, 7300))
  private lazy val ecCert       = toCert("tofix-inbound-ec", serverBundle(ecDomain, Algorithm.ecp256, 30))
  private lazy val caseCert     = toCert("tofix-inbound-case", serverBundle(caseDomain, Algorithm.rsa2048, 300))
  private lazy val listenerCert = toCert("tofix-inbound-listener", serverBundle(listenerDomain, Algorithm.rsa2048, 300))
  private lazy val caCert       = toCert("tofix-inbound-ca", testCaBundle)

  // a client certificate signed by the CA registered in otoroshi: trusted by the strict validation
  private lazy val clientBundle: X509Bundle = builder(300)
    .subject("CN=tofix-inbound-client, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setKeyUsage(true, KeyUsage.digitalSignature)
    .addExtendedKeyUsageClientAuth()
    .buildIssuedBy(testCaBundle)

  private def fixtures: Seq[Cert] = Seq(caCert, rsaCert, ecCert, caseCert, listenerCert)

  // -------------------------------------------------------------------------------------------------
  // raw SSLSocket probes
  // -------------------------------------------------------------------------------------------------

  private val trustAll: Array[TrustManager] = Array(new X509TrustManager {
    def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
    def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
    def getAcceptedIssuers: Array[X509Certificate]                                = Array.empty
  })

  /**
   * opens a TLS connection: `sni = None` sends no server name at all (like a client connecting to an ip address),
   * the handshake is done with the given protocol only, and the client certificate is presented when asked for
   */
  private def connect(
      port: Int,
      sni: Option[String],
      protocol: String,
      client: Option[X509Bundle],
      readTimeout: FiniteDuration = 5.seconds
  ): SSLSocket = {
    val ctx    = SSLContext.getInstance("TLS")
    ctx.init(client.map(_.toKeyManagerFactory().getKeyManagers).orNull, trustAll, new SecureRandom())
    val socket = ctx.getSocketFactory.createSocket().asInstanceOf[SSLSocket]
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(readTimeout.toMillis.toInt)
      val params = socket.getSSLParameters
      params.setProtocols(Array(protocol))
      params.setServerNames(sni.toSeq.map(s => new SNIHostName(s): SNIServerName).asJava)
      socket.setSSLParameters(params)
      socket.startHandshake()
      socket
    } catch {
      case e: Throwable =>
        Try(socket.close())
        throw e
    }
  }

  /** the subject of the certificate served for a handshake, or why the handshake failed */
  private def served(
      port: Int,
      sni: Option[String],
      protocol: String = "TLSv1.2",
      client: Option[X509Bundle] = None,
      readTimeout: FiniteDuration = 5.seconds
  ): Try[String] =
    Try {
      val socket = connect(port, sni, protocol, client, readTimeout)
      try socket.getSession.getPeerCertificates()(0).asInstanceOf[X509Certificate].getSubjectX500Principal.getName
      finally Try(socket.close())
    }

  private def servesDomain(result: Try[String], domain: String): Boolean = result.toOption.exists(_.contains(domain))

  // -------------------------------------------------------------------------------------------------
  // in memory handshake against the server engine the listeners use: shows the server side error that the
  // socket probes only see as a closed connection or a timeout
  // -------------------------------------------------------------------------------------------------

  private def runTasks(engine: SSLEngine): Unit = {
    var task = engine.getDelegatedTask
    while (task != null) {
      task.run()
      task = engine.getDelegatedTask
    }
  }

  private def describe(e: Throwable): String =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .map(t => s"${t.getClass.getSimpleName}: ${t.getMessage}")
      .mkString(" <- ")

  /** Right(served subject) or Left(the error of the server engine) */
  private def serverEngineHandshake(sni: Option[String], protocol: String, clientAuth: ClientAuth): Try[Either[String, String]] =
    Try {
      val server = DynamicSSLEngineProvider.createSSLEngine(clientAuth, None, Some(Seq(protocol)), None, None, otoEnv)
      val ctx    = SSLContext.getInstance("TLS")
      ctx.init(null, trustAll, new SecureRandom())
      val client = ctx.createSSLEngine()
      client.setUseClientMode(true)
      val params = client.getSSLParameters
      params.setProtocols(Array(protocol))
      params.setServerNames(sni.toSeq.map(s => new SNIHostName(s): SNIServerName).asJava)
      client.setSSLParameters(params)
      val packet                      = 1 << 18
      val cToS                        = java.nio.ByteBuffer.allocate(packet)
      val sToC                        = java.nio.ByteBuffer.allocate(packet)
      val cIn                         = java.nio.ByteBuffer.allocate(packet)
      val sIn                         = java.nio.ByteBuffer.allocate(packet)
      val empty                       = java.nio.ByteBuffer.allocate(0)
      def done(e: SSLEngine): Boolean = e.getHandshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
      var serverError: Option[Throwable] = None
      def onServer(f: => Unit): Unit     = try f
      catch { case e: Throwable => serverError = Some(e) }
      client.beginHandshake()
      server.beginHandshake()
      var rounds = 0
      while (serverError.isEmpty && (!done(client) || !done(server)) && rounds < 200) {
        rounds += 1
        client.wrap(empty, cToS)
        runTasks(client)
        onServer { server.wrap(empty, sToC); runTasks(server) }
        cToS.flip()
        onServer { server.unwrap(cToS, sIn); runTasks(server) }
        cToS.compact()
        sToC.flip()
        client.unwrap(sToC, cIn)
        sToC.compact()
        runTasks(client)
      }
      serverError match {
        case Some(e)               => Left(describe(e))
        case None if rounds >= 200 => throw new IllegalStateException("the in memory handshake did not finish")
        case None                  =>
          Right(client.getSession.getPeerCertificates()(0).asInstanceOf[X509Certificate].getSubjectX500Principal.getName)
      }
    }

  /** an HTTP/1.1 keep-alive connection over TLS, on which requests are sent one after the other */
  private final class KeepAliveConnection(socket: SSLSocket) {
    private val in  = new BufferedInputStream(socket.getInputStream)
    private val out = socket.getOutputStream

    private def readLine(): Option[String] = {
      val buffer = new ByteArrayOutputStream()
      var byte   = in.read()
      if (byte == -1) None
      else {
        while (byte != -1 && byte != '\n') {
          if (byte != '\r') buffer.write(byte)
          byte = in.read()
        }
        Some(buffer.toString(StandardCharsets.UTF_8))
      }
    }

    private def skip(length: Int): Unit = {
      var left = length
      while (left > 0) {
        if (in.read() == -1) throw new EOFException("connection closed in the middle of a body")
        left -= 1
      }
    }

    /** the status of the response, or why there was none */
    def get(host: String, path: String): Try[Int] = Try {
      out.write(s"GET $path HTTP/1.1\r\nHost: $host\r\nAccept: */*\r\n\r\n".getBytes(StandardCharsets.UTF_8))
      out.flush()
      val statusLine = readLine().getOrElse(throw new EOFException("connection closed by the server"))
      val status     = statusLine.split(" ")(1).toInt
      var headers    = Map.empty[String, String]
      var line       = readLine()
      while (line.exists(_.nonEmpty)) {
        val l   = line.get
        val idx = l.indexOf(':')
        headers = headers + (l.take(idx).trim.toLowerCase -> l.drop(idx + 1).trim)
        line = readLine()
      }
      headers.get("content-length") match {
        case Some(length)                                                           => skip(length.toInt)
        case None if headers.get("transfer-encoding").exists(_.contains("chunked")) =>
          var size = Integer.parseInt(readLine().getOrElse("0").trim.split(";")(0), 16)
          while (size > 0) {
            skip(size)
            readLine()
            size = Integer.parseInt(readLine().getOrElse("0").trim.split(";")(0), 16)
          }
          readLine()
        case None                                                                   => ()
      }
      status
    }

    def close(): Unit = Try(socket.close())
  }

  // -------------------------------------------------------------------------------------------------
  // instance and settings
  // -------------------------------------------------------------------------------------------------

  private def awaitUntil(timeout: FiniteDuration)(cond: => Boolean): Boolean = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    var ok       = cond
    while (!ok && System.currentTimeMillis() < deadline) {
      await(300.millis)
      ok = cond
    }
    ok
  }

  private def awaitCond(what: String, timeout: FiniteDuration = 30.seconds)(cond: => Boolean): Unit = {
    if (!awaitUntil(timeout)(cond)) throw new RuntimeException(s"harness: $what not reached within $timeout")
  }

  private def startInstance(): Unit = {
    val otoroshi = Otoroshi(
      ServerConfig(
        address = "0.0.0.0",
        port = Some(port),
        sslPort = Some(httpsPort),
        rootDir = Files.createTempDirectory("otoroshi-tofix-inbound").toFile
      ),
      getTestConfiguration(Configuration(ConfigFactory.parseString("").resolve())).underlying
    )
    otoRef.set(otoroshi.startAndStopOnShutdown())
    otoEnv = otoroshi.env
    awaitCond("the admin api answering") {
      Try(
        wsClient.url(s"http://127.0.0.1:$port/health").withRequestTimeout(1.second).get().futureValue.status == 200
      ).getOrElse(false)
    }
  }

  private def registerFixtures(): Unit = {
    DynamicSSLEngineProvider.addCertificates(fixtures, otoEnv)
    servers.foreach { case (name, p) =>
      awaitCond(s"[$name] the rsa fixture served")(servesDomain(served(p, Some(rsaDomain)), rsaDomain))
    }
  }

  /** mutates the tls settings of the global config, and waits until the proxy reads them */
  private def setTls(f: otoroshi.models.TlsSettings => otoroshi.models.TlsSettings): Unit = {
    val gc       = getOtoroshiConfig(customPort = Some(port)).futureValue
    val expected = f(gc.tlsSettings)
    updateOtoroshiConfig(gc.copy(tlsSettings = expected), customPort = Some(port)).futureValue
    awaitCond("the new tls settings read by the proxy") {
      otoEnv.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings).contains(expected)
    }
  }

  // -------------------------------------------------------------------------------------------------
  // custom http listener (generic api entity)
  // -------------------------------------------------------------------------------------------------

  private val listenerId   = "http-listener_tofix-inbound"
  private val listenerPath = "/apis/http-listeners.proxy.otoroshi.io/v1/http-listeners"

  private def listenerJson(clientAuth: ClientAuth): JsObject = Json.obj(
    "_loc"        -> Json.obj("tenant" -> "default", "teams" -> Json.arr("default")),
    "id"          -> listenerId,
    "name"        -> "tofix inbound listener",
    "description" -> "tofix inbound listener",
    "tags"        -> Json.arr(),
    "metadata"    -> Json.obj(),
    "config"      -> Json.obj(
      "enabled"     -> true,
      "exclusive"   -> false,
      "tls"         -> true,
      "http1"       -> true,
      "http2"       -> false,
      "h2c"         -> false,
      "http3"       -> false,
      "port"        -> listenerPort,
      "exposedPort" -> listenerPort,
      "host"        -> "127.0.0.1",
      "accessLog"   -> false,
      "clientAuth"  -> clientAuth.name
    )
  )

  private def saveListener(clientAuth: ClientAuth, create: Boolean): Unit = {
    val (body, status) =
      if (create) otoroshiApiCall("POST", listenerPath, Some(listenerJson(clientAuth)), Some(port)).futureValue
      else otoroshiApiCall("PUT", s"$listenerPath/$listenerId", Some(listenerJson(clientAuth)), Some(port)).futureValue
    if (status != 200 && status != 201) throw new RuntimeException(s"harness: listener not saved: $status $body")
  }

  private def listenerAccepts(client: Option[X509Bundle]): Boolean =
    served(listenerPort, Some(listenerDomain), "TLSv1.2", client).isSuccess

  /** the listener restarted with clientAuth None: a handshake without client certificate passes */
  private def awaitListenerNone(): Unit =
    awaitCond("the listener serving with clientAuth None")(listenerAccepts(None))

  /** the listener restarted with clientAuth Need: a handshake fails without client certificate, passes with one */
  private def awaitListenerNeed(): Unit =
    awaitCond("the listener serving with clientAuth Need") {
      !listenerAccepts(None) && listenerAccepts(Some(clientBundle))
    }

  // one thread per event loop group a listener has bound: reactor-netty names the threads of a LoopResources
  // `<prefix>-<transport>-<counter>`, the counter is per LoopResources and the bind starts its first thread
  private val firstLoopThread = "otoroshi-https-[a-z_]+-1".r

  private def httpsLoopGroups(): Seq[String] =
    Thread.getAllStackTraces.keySet.asScala.toSeq
      .filter(_.isAlive)
      .map(_.getName)
      .filter(n => firstLoopThread.matches(n))
      .sorted

  private var keepAlive: KeepAliveConnection = scala.compiletime.uninitialized

  // -------------------------------------------------------------------------------------------------
  // fleet of certificates (#27)
  // -------------------------------------------------------------------------------------------------

  private val fleetSize = 800

  // ec keys: a fleet of 800 certificates is generated in a few seconds
  private lazy val fleetCa: X509Bundle = builder(3650)
    .subject("CN=ToFix Fleet CA, O=Otoroshi Test")
    .algorithm(Algorithm.ecp256)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private lazy val fleet: Seq[Cert] = (1 to fleetSize).map { i =>
    val host   = f"svc-$i%04d.fleet.tofix.tools"
    val bundle = builder(30)
      .subject(s"CN=$host, OU=Fleet, O=Otoroshi Test")
      .algorithm(Algorithm.ecp256)
      .addSanDnsName(host)
      .setKeyUsage(true, KeyUsage.digitalSignature)
      .addExtendedKeyUsageServerAuth()
      .buildIssuedBy(fleetCa)
    toCert(f"tofix-fleet-$i%04d", bundle)
  }

  /** what the certificate_authorities list of a TLS 1.2 CertificateRequest weighs: one 2 bytes length per name */
  private def authoritiesLength(certs: Seq[X509Certificate]): Int =
    certs.map(_.getSubjectX500Principal.getEncoded.length + 2).sum

  private def serverAcceptedIssuers(): Seq[X509Certificate] =
    DynamicSSLEngineProvider.currentServerTrustManager match {
      case tm: X509TrustManager => tm.getAcceptedIssuers.toSeq
      case _                    => Seq.empty
    }

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the inbound TLS stack" should {

    "warm up" in {
      startInstance()
      registerFixtures()
      createLocalRoute(rawDomain = Some(listenerDomain), customOtoroshiPort = Some(port)).futureValue
    }

    // #7 ------------------------------------------------------------------------------------------

    "(control) serve an RSA server certificate on both listeners, TLS 1.2 and 1.3" in {
      for {
        (name, p) <- servers
        protocol  <- Seq("TLSv1.2", "TLSv1.3")
      } {
        val result = served(p, Some(rsaDomain), protocol)
        withClue(s"[$name/$protocol] $result ") {
          servesDomain(result, rsaDomain) mustBe true
        }
      }
    }

    "[to fix #7] serve an EC server certificate on both listeners, TLS 1.2 and 1.3" taggedAs ToFixTag in toFix(
      "tls-stack-review #7"
    ) {
      val results = for {
        (name, p) <- servers
        protocol  <- Seq("TLSv1.2", "TLSv1.3")
      } yield s"$name/$protocol" -> served(p, Some(ecDomain), protocol)
      withClue(
        s"private key algorithm read by otoroshi: ${Try(ecCert.cryptoKeyPair.getPrivate.getAlgorithm)}, served: ${results
            .map { case (k, v) => s"$k -> $v" }
            .mkString(", ")} "
      ) {
        results.forall { case (_, result) => servesDomain(result, ecDomain) } mustBe true
      }
    }

    // #17 -----------------------------------------------------------------------------------------

    "(control) serve the certificate of a lower case SNI" in {
      servers.foreach { case (name, p) =>
        val result = served(p, Some(caseDomain))
        withClue(s"[$name] $result ")(servesDomain(result, caseDomain) mustBe true)
      }
    }

    "[to fix #17] serve the certificate of a mixed case SNI (API.Case.Tofix.Tools for api.case.tofix.tools)" taggedAs ToFixTag in toFix(
      "tls-stack-review #17"
    ) {
      val results = servers.map { case (name, p) => name -> served(p, Some("API.Case.Tofix.Tools")) }
      withClue(s"served: ${results.map { case (k, v) => s"$k -> $v" }.mkString(", ")} ") {
        results.forall { case (_, result) => servesDomain(result, caseDomain) } mustBe true
      }
    }

    // #18 -----------------------------------------------------------------------------------------

    "(control) serve the defaultDomain certificate to a handshake without SNI" in {
      setTls(_.copy(defaultDomain = Some(rsaDomain), randomIfNotFound = false))
      try {
        servers.foreach { case (name, p) =>
          val result = served(p, None)
          withClue(s"[$name] $result ")(servesDomain(result, rsaDomain) mustBe true)
        }
      } finally {
        setTls(_.copy(defaultDomain = None))
      }
    }

    "(control) serve a certificate to an unknown SNI with randomIfNotFound" in {
      setTls(_.copy(defaultDomain = None, randomIfNotFound = true))
      servers.foreach { case (name, p) =>
        val result = served(p, Some("unknown.nowhere.tofix.tools"))
        withClue(s"[$name] $result ")(result.isSuccess mustBe true)
      }
    }

    "[to fix #18] serve a certificate to a handshake without SNI with randomIfNotFound and no defaultDomain" taggedAs ToFixTag in toFix(
      "tls-stack-review #18"
    ) {
      try {
        // the socket probe waits up to 10 seconds: the pekko listener neither answers nor closes the connection
        val results    = servers.map { case (name, p) =>
          val start  = System.currentTimeMillis()
          val result = served(p, None, readTimeout = 10.seconds)
          (name, result, System.currentTimeMillis() - start)
        }
        val serverSide = serverEngineHandshake(None, "TLSv1.2", ClientAuth.None)
        withClue(
          s"served: ${results.map { case (k, v, ms) => s"$k -> $v after $ms ms" }.mkString(", ")}, server engine: $serverSide "
        ) {
          results.forall { case (_, result, _) => result.isSuccess } mustBe true
        }
      } finally {
        setTls(_.copy(randomIfNotFound = false))
      }
    }

    // #19 -----------------------------------------------------------------------------------------

    "(control) a custom TLS listener serves a keep-alive connection without client certificate, then requires one once restarted with clientAuth Need" in {
      saveListener(ClientAuth.None, create = true)
      awaitListenerNone()
      awaitCond("the route served on the listener") {
        val c = Try(new KeepAliveConnection(connect(listenerPort, Some(listenerDomain), "TLSv1.2", None)))
        val r = c.flatMap(_.get(listenerDomain, "/probe"))
        c.foreach(_.close())
        r.toOption.contains(200)
      }
      // the connection the next test reuses: opened without client certificate while clientAuth is None
      keepAlive = new KeepAliveConnection(connect(listenerPort, Some(listenerDomain), "TLSv1.2", None))
      withClue("first request on the keep-alive connection: ")(keepAlive.get(listenerDomain, "/probe").toOption mustBe Some(200))
      withClue("second request on the keep-alive connection: ")(keepAlive.get(listenerDomain, "/probe").toOption mustBe Some(200))
      saveListener(ClientAuth.Need, create = false)
      awaitListenerNeed()
      withClue("a new connection with a trusted client certificate: ") {
        val c = new KeepAliveConnection(connect(listenerPort, Some(listenerDomain), "TLSv1.2", Some(clientBundle)))
        try c.get(listenerDomain, "/probe").toOption mustBe Some(200)
        finally c.close()
      }
      withClue("a new connection without client certificate: ") {
        served(listenerPort, Some(listenerDomain), "TLSv1.2", None).isFailure mustBe true
      }
    }

    "[to fix #19] stop serving a connection opened without client certificate once the listener is restarted with clientAuth Need" taggedAs ToFixTag in toFix(
      "tls-stack-review #19"
    ) {
      val result = keepAlive.get(listenerDomain, "/probe")
      keepAlive.close()
      withClue(
        s"request on the connection opened (no client certificate) before the restart with clientAuth Need: $result "
      ) {
        result.toOption.contains(200) mustBe false
      }
    }

    "[to fix #19] release the event loops of a listener when it restarts" taggedAs ToFixTag in toFix(
      "tls-stack-review #19"
    ) {
      // the listener runs with clientAuth Need here
      val before   = httpsLoopGroups()
      val restarts = 4
      (1 to restarts).foreach { i =>
        if (i % 2 == 1) {
          saveListener(ClientAuth.None, create = false)
          awaitListenerNone()
        } else {
          saveListener(ClientAuth.Need, create = false)
          awaitListenerNeed()
        }
      }
      // a graceful shutdown of the old loops takes a few seconds
      awaitUntil(20.seconds)(httpsLoopGroups().size <= before.size)
      val after = httpsLoopGroups()
      withClue(
        s"event loop groups of the https listeners (first loop threads) before $restarts restarts: ${before
            .mkString("[", ", ", "]")}, after: ${after.mkString("[", ", ", "]")} "
      ) {
        after.size must be <= before.size
      }
    }

    // #27 -----------------------------------------------------------------------------------------

    "(control) complete a TLS 1.2 handshake with clientAuth Want before the fleet of certificates" in {
      setTls(_.copy(clientAuth = ClientAuth.Want))
      try {
        servers.foreach { case (name, p) =>
          val result = served(p, Some(rsaDomain), "TLSv1.2")
          withClue(s"[$name] $result ")(servesDomain(result, rsaDomain) mustBe true)
        }
      } finally {
        setTls(_.copy(clientAuth = ClientAuth.None))
      }
    }

    "(control) register a fleet of certificates whose names exceed a TLS 1.2 certificate_authorities list: TLS 1.2 without client auth and TLS 1.3 with clientAuth Want still pass" in {
      val jdkCas = Try {
        val tmf = TrustManagerFactory.getInstance("SunX509")
        tmf.init(null: java.security.KeyStore)
        tmf.getTrustManagers.head.asInstanceOf[X509TrustManager].getAcceptedIssuers.toSeq
      }.getOrElse(Seq.empty)
      val names  = authoritiesLength(fleet.flatMap(_.certificate)) + authoritiesLength(jdkCas)
      withClue(s"names of the fleet and of the jdk CAs: $names bytes ")(names must be > 65535)
      DynamicSSLEngineProvider.addCertificates(fixtures ++ fleet, otoEnv)
      awaitCond("the fleet in the server trust manager", 60.seconds)(serverAcceptedIssuers().size > fleetSize)
      // clientAuth None: no certificate request, TLS 1.2 passes with the fleet
      servers.foreach { case (name, p) =>
        awaitCond(s"[$name] the rsa fixture served")(servesDomain(served(p, Some(rsaDomain)), rsaDomain))
      }
      setTls(_.copy(clientAuth = ClientAuth.Want))
      servers.foreach { case (name, p) =>
        val result = served(p, Some(rsaDomain), "TLSv1.3")
        withClue(s"[$name] $result ")(servesDomain(result, rsaDomain) mustBe true)
      }
    }

    "[to fix #27] complete a TLS 1.2 handshake with clientAuth Want when otoroshi holds a large fleet of certificates" taggedAs ToFixTag in toFix(
      "tls-stack-review #27"
    ) {
      try {
        val issuers    = serverAcceptedIssuers()
        val results    = servers.map { case (name, p) => name -> served(p, Some(rsaDomain), "TLSv1.2") }
        val serverSide = serverEngineHandshake(Some(rsaDomain), "TLSv1.2", ClientAuth.Want)
        withClue(
          s"accepted issuers of the server trust manager: ${issuers.size} (${authoritiesLength(issuers)} bytes of names, the limit is 65535), served: ${results
              .map { case (k, v) => s"$k -> $v" }
              .mkString(", ")}, server engine: $serverSide "
        ) {
          results.forall { case (_, result) => servesDomain(result, rsaDomain) } mustBe true
        }
      } finally {
        setTls(_.copy(clientAuth = ClientAuth.None))
      }
    }

    "shutdown" in {
      Option(keepAlive).foreach(_.close())
      Option(otoRef.get()).foreach(_.stop())
    }
  }
}
