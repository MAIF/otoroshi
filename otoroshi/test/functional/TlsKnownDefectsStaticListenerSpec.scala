package functional

import com.typesafe.config.ConfigFactory
import io.netty.pkitesting.CertificateBuilder
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import org.scalatest.BeforeAndAfterAll
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import play.api.Configuration
import play.api.libs.json.Json

import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.net.ssl.*
import scala.concurrent.duration.*
import scala.util.Try

/**
 * Proof of a defect of the 18.2.0 post-quantum tls changes, still to fix (#30 of
 * manual/_doc-research/tls-stack-review-2026-12.md): the static http listeners of the configuration
 * (`otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners.listeners`) are started by
 * `adminExtensions.start()` while the `Env` is being built, before its `tlsNamedGroups` val is set. A listener without
 * `namedGroups` of its own then gets `null` named groups (`config.namedGroups.orElse(env.tlsNamedGroups)`):
 *
 *   - with tls, `DynamicSSLEngineProvider.createSSLEngine` calls `namedGroups.exists(...)` on that null for every
 *     connection, so no tls handshake can succeed on the listener;
 *   - with tls and http3, the http3 server matches on it at start (`MatchError: null`), and the instance does not boot.
 *
 * The same listener created as an entity, once the instance runs, is the control.
 */
class TlsKnownDefectsStaticListenerSpec extends OtoroshiSpec with BeforeAndAfterAll with ToFix {

  private val staticPort  = TargetService.freePort
  private val dynamicPort = TargetService.freePort
  private val domain      = "static-listener.tofix.tools"

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 1
           |otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners.listeners = [
           |  { id = "tofix-static-tls", enabled = true, tls = true, http1 = true, http2 = false, http3 = false, port = $staticPort, exposedPort = $staticPort }
           |]
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
  }

  override def afterAll(): Unit = {
    stopAll()
  }

  private lazy val serverCert: Cert = {
    val ca     = new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(365, ChronoUnit.DAYS))
      .subject("CN=ToFix Static Listener CA, O=Otoroshi Test")
      .algorithm(Algorithm.rsa2048)
      .setIsCertificateAuthority(true)
      .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
      .buildSelfSigned()
    val leaf   = new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(365, ChronoUnit.DAYS))
      .subject(s"CN=$domain, O=Otoroshi Test")
      .algorithm(Algorithm.rsa2048)
      .addSanDnsName(domain)
      .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
      .addExtendedKeyUsageServerAuth()
      .buildIssuedBy(ca)
    Cert(domain, leaf.getCertificatePEM, leaf.getPrivateKeyPEM).copy(id = "tofix-static-listener-cert")
  }

  /** the subject of the certificate served on the port for the domain, or the handshake failure */
  private def served(port: Int): Try[String] = Try {
    val trustAll: Array[TrustManager] = Array(new X509TrustManager {
      def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def getAcceptedIssuers: Array[X509Certificate]                                = Array.empty
    })
    val ctx                           = SSLContext.getInstance("TLS")
    ctx.init(null, trustAll, new SecureRandom())
    val socket                        = ctx.getSocketFactory.createSocket().asInstanceOf[SSLSocket]
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(10000)
      val params = socket.getSSLParameters
      params.setServerNames(java.util.List.of[SNIServerName](new SNIHostName(domain)))
      socket.setSSLParameters(params)
      socket.startHandshake()
      socket.getSession.getPeerCertificates.head.asInstanceOf[X509Certificate].getSubjectX500Principal.getName
    } finally {
      Try(socket.close())
    }
  }

  private def awaitCond(timeout: FiniteDuration)(cond: => Boolean): Boolean = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) await(300.millis)
    cond
  }

  "a static tls http listener of the configuration" should {

    "(control) serve the certificate of its domain when created as an entity once the instance runs" in {
      DynamicSSLEngineProvider.addCertificates(Seq(serverCert), otoroshiComponents.env)
      val (body, status) = otoroshiApiCall(
        "POST",
        "/apis/http-listeners.proxy.otoroshi.io/v1/http-listeners",
        Some(
          Json.obj(
            "id"          -> "http-listener_tofix-dynamic-tls",
            "name"        -> "tofix-dynamic-tls",
            "description" -> "the same listener as the static one, created as an entity",
            "tags"        -> Json.arr(),
            "metadata"    -> Json.obj(),
            "config"      -> Json.obj(
              "enabled"     -> true,
              "tls"         -> true,
              "http1"       -> true,
              "http2"       -> false,
              "http3"       -> false,
              "port"        -> dynamicPort,
              "exposedPort" -> dynamicPort
            )
          )
        )
      ).futureValue
      withClue(s"listener creation: $status $body ") {
        Seq(200, 201) must contain(status)
      }
      val ok = awaitCond(60.seconds)(served(dynamicPort).toOption.exists(_.contains(domain)))
      withClue(s"served by the entity listener: ${served(dynamicPort)} ") {
        ok mustBe true
      }
    }

    "[to fix #30] serve the certificate of its domain (its named groups are null when it starts)" taggedAs ToFixTag in toFix(
      "tls-stack-review #30"
    ) {
      val result = served(staticPort)
      withClue(s"served by the static listener: $result ") {
        result.toOption.exists(_.contains(domain)) mustBe true
      }
    }
  }
}

/** the same static listener with http3: the instance must boot */
class TlsKnownDefectsStaticHttp3ListenerSpec extends OtoroshiSpec with ToFix {

  private val staticPort = TargetService.freePort

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners.listeners = [
           |  { id = "tofix-static-h3", enabled = true, tls = true, http1 = true, http2 = false, http3 = true, port = $staticPort, exposedPort = $staticPort }
           |]
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  "a static tls + http3 http listener of the configuration" should {

    "[to fix #30] let the instance boot (its named groups are null when the http3 server starts)" taggedAs ToFixTag in toFix(
      "tls-stack-review #30"
    ) {
      val boot = Try(startOtoroshi())
      try {
        withClue(s"boot: $boot ") {
          boot.isSuccess mustBe true
        }
      } finally {
        if (boot.isSuccess) Try(stopAll())
      }
    }
  }
}
