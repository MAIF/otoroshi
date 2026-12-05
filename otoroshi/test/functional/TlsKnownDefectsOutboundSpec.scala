package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer, HttpsConfigurator, HttpsExchange, HttpsParameters, HttpsServer}
import com.typesafe.config.ConfigFactory
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import otoroshi.env.Env
import otoroshi.models.{EntityLocation, RoundRobin, TlsSettings}
import otoroshi.next.models.*
import otoroshi.security.IdGenerator
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider, TlsNamedGroups}
import play.api.Configuration
import play.api.libs.ws.{readableAsString, WSResponse}

import java.io.FileOutputStream
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.{CertificateException, X509Certificate}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.{ConcurrentLinkedQueue, ExecutorService, Executors}
import javax.net.ssl.*
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * End to end proofs of defects of the outbound tls stack (otoroshi calling its backends) found by the TLS stack review
 * of 2026-12-04, still to fix: see manual/_doc-research/tls-stack-review-2026-12.md, the numbers of the tests are the
 * ones of the review: #1, #2, #5, #6, #12 and #22 here, #21 and #29 in TlsKnownDefectsOutboundOptionsSpec, which needs
 * other client options (#29 has its control here).
 *
 * Every `toFix` test asserts the correct behaviour, so it is reported pending while the defect is there (with the
 * failure message as the proof), and fails once the defect is fixed, to have its marker removed. The other tests are
 * controls: the same calls in a configuration without the defect, so that a pending test cannot come from a broken
 * harness. A broken precondition inside a `toFix` test throws an IllegalStateException: the test then fails.
 *
 * The backends are JDK https servers recording, for every request, the client port of the connection (to count the
 * connections), the SNI and the client certificate they got. The JDK ca file of the instance (`otoroshi.ssl.cacert`)
 * and the JVM default trust store hold one test CA only, standing for a public CA (see OutboundTlsFixtures).
 *
 * The tests of this class share one instance (default client options, strict backend validation) and run in order:
 * #2 comes first (the JVM default context must not have been replaced by a trust all one yet), #22 last (it changes
 * the global tls settings).
 */
class TlsKnownDefectsOutboundSpec extends OtoroshiSpec with OutboundTlsHarness {

  import OutboundTlsFixtures.*

  private val cacerts = jvmTrustStore

  override def getTestConfiguration(configuration: Configuration): Configuration =
    Configuration(
      ConfigFactory
        .parseString(s"""
          |otoroshi.ssl.trust.strictBackendServerValidation = "strict"
          |otoroshi.ssl.cacert.path = "$cacerts"
          |otoroshi.ssl.cacert.password = "$cacertsPassword"
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)

  // client certificates, one per route (the rogue one aside) so that no two routes share an outbound tls context by
  // accident
  private val cNettyControl = clientCert("tofix-netty-control")
  private val c12aPekko     = clientCert("tofix-12a-pekko")
  private val c12aNetty     = clientCert("tofix-12a-netty")
  private val c12bPekko     = clientCert("tofix-12b-pekko")
  private val c12bNetty     = clientCert("tofix-12b-netty")
  private val rogue         = clientCert("tofix-rogue", rogueCa)
  private val c22Cached     = clientCert("tofix-22-cached")
  private val c22Fresh      = clientCert("tofix-22-fresh")
  private val c6            = clientCert("tofix-6-identity")

  // the server certificate otoroshi serves for its tls default domain (#6)
  private val defaultDomain     = "tofix-default-domain.oto.tools"
  private val defaultDomainCert = {
    val bundle = serverBundle(defaultDomain, otoroshiTrustedCa, defaultDomain)
    Cert(defaultDomain, bundle.getCertificatePEM + "\n" + otoroshiTrustedCa.getCertificatePEM, bundle.getPrivateKeyPEM)
      .copy(id = "tofix-default-domain-cert", name = "tofix-default-domain-cert")
  }

  private val nettyClient = Map("otoroshi-core-use-netty-http-client" -> "true")
  private val pekkoClient = Map("otoroshi-core-use-akka-http-client" -> "true")

  /** a handshake with the factory jndi uses for `ldaps://` when nobody gives it one: the subject of the server */
  private def defaultFactoryHandshake(port: Int): Try[String] = Try {
    val socket = SSLSocketFactory.getDefault.createSocket("127.0.0.1", port).asInstanceOf[SSLSocket]
    try {
      socket.setSoTimeout(5000)
      socket.startHandshake()
      socket.getSession.getPeerCertificates.head.asInstanceOf[X509Certificate].getSubjectX500Principal.getName
    } finally {
      socket.close()
    }
  }

  /** n successive calls, then the number of connections the backend got */
  private def successiveCalls(domain: String, backend: ProbeBackend, n: Int = 5): (Seq[Int], Int) = {
    val statuses = (1 to n).map { _ =>
      val status = call(domain).status
      // lets the client give the connection back to its pool
      await(100.millis)
      status
    }
    (statuses, backend.connections)
  }

  "the outbound tls stack" should {

    "warm up and set up fixtures" in {
      startOtoroshi()
      register(
        Seq(
          otoroshiTrustedCaCert,
          cNettyControl,
          c12aPekko,
          c12aNetty,
          c12bPekko,
          c12bNetty,
          rogue,
          c22Cached,
          c22Fresh,
          c6,
          defaultDomainCert
        )
      )
      // lets the asynchronous rebuild of the global contexts that addCertificates asked for happen now: #2 must not
      // see one later
      await(3.seconds)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #2: per-target contexts become the JVM default SSLContext
    // ---------------------------------------------------------------------------------------------------------------

    "(control) before any per-target context, the JVM default socket factory rejects a server signed by an unknown CA" in {
      withBackend(new ProbeBackend(Some(untrustedServer("localhost")))) { untrusted =>
        val handshake = defaultFactoryHandshake(untrusted.port)
        withClue(s"handshake with SSLSocketFactory.getDefault: $handshake ") {
          handshake.isFailure mustBe true
        }
      }
    }

    "[to fix #2] keep the JVM default SSLContext untouched by a call through a trust_all route" taggedAs ToFixTag in toFix(
      "tls-stack-review #2"
    ) {
      withBackend(new ProbeBackend(Some(untrustedServer("localhost")))) { untrusted =>
        val domain = "tofix-2-trustall.oto.tools"
        route(domain, target("localhost", untrusted.port, NgTlsConfig(enabled = true, trustAll = true)))
        val status = call(domain).status
        harness(status == 200, s"the trust_all route answered $status")
        // what the ldap auth module (jndi, ldaps://) uses: it must still refuse a server nobody trusts
        val handshake = defaultFactoryHandshake(untrusted.port)
        withClue(
          s"after one call through a trust_all route, a handshake with SSLSocketFactory.getDefault with a " +
          s"server signed by an unknown CA gives $handshake, the trust manager of SSLContext.getDefault is " +
          s"${Try(defaultTrustManagerClass).getOrElse("?")} "
        ) {
          handshake.isFailure mustBe true
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #1: the netty client opens a new connection pool per https request (fixed for the outbound named groups)
    // ---------------------------------------------------------------------------------------------------------------

    "(control) the netty client reuses one connection for successive calls to a plain http backend" in {
      withBackend(new ProbeBackend(None)) { backend =>
        val domain = "tofix-1-netty-http.oto.tools"
        route(domain, NgTarget(id = "probe", hostname = "localhost", port = backend.port, tls = false), nettyClient)
        val (statuses, connections) = successiveCalls(domain, backend)
        withClue(s"statuses: $statuses, connections: $connections, requests: ${backend.probes} ") {
          statuses.distinct mustBe Seq(200)
          connections mustBe 1
        }
      }
    }

    // the part of #1 older than 18.2.0 (1.5.15), not fixed: a new ssl context per request
    "[to fix #1] the netty client reuses one connection for successive calls to a backend with a tls config" taggedAs ToFixTag in toFix(
      "tls-stack-review #1"
    ) {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val domain = "tofix-1-netty-tls-config.oto.tools"
        val tls    = NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))
        route(domain, target("localhost", backend.port, tls), nettyClient)
        val (statuses, connections) = successiveCalls(domain, backend)
        harness(statuses.distinct == Seq(200), s"the calls answered $statuses")
        withClue(s"${statuses.size} successive calls opened $connections connections (client ports ${backend.probes
            .map(_.clientPort)}) ") {
          connections mustBe 1
        }
      }
    }

    "(#1) the netty client reuses one connection for successive calls to an https backend without tls config (outbound named groups)" in {
      // the 18.2.0 part: the outbound named groups only apply on a jdk that can set them (25.0.5+, 27+)
      assume(TlsNamedGroups.isSupported, s"the jdk ${System.getProperty("java.version")} cannot set the named groups")
      harness(env.tlsOutboundNamedGroups.nonEmpty, "no outbound named groups configured")
      // trusted through the JVM default trust store, which the default tls context of reactor-netty reads
      withBackend(new ProbeBackend(Some(publicBackendCert))) { backend =>
        val domain = "tofix-1-netty-no-tls-config.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig()), nettyClient)
        val (statuses, connections) = successiveCalls(domain, backend)
        harness(statuses.distinct == Seq(200), s"the calls answered $statuses")
        withClue(s"${statuses.size} successive calls opened $connections connections (client ports ${backend.probes
            .map(_.clientPort)}, outbound named groups ${env.tlsOutboundNamedGroups.getOrElse(Seq.empty).mkString(",")}) ") {
          connections mustBe 1
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #5: cache_connection_settings queues keyed by host and port only
    // ---------------------------------------------------------------------------------------------------------------

    // the default ws client ignores cache_connection_settings: the route without tls config is sent to the pekko http
    // client by its metadata, the routes with a tls config go there anyway
    "(control) routes with cache_connection_settings and no trust config are rejected by an untrusted backend" in {
      kept(new ProbeBackend(Some(untrustedServer("localhost")))) { untrusted =>
        val noTlsConfig = "tofix-5-control-no-tls-config.oto.tools"
        val noIdentity  = "tofix-5-control-no-identity.oto.tools"
        route(noTlsConfig, target("localhost", untrusted.port, NgTlsConfig()), pekkoClient, cachedConnections)
        route(noIdentity, target("localhost", untrusted.port, NgTlsConfig(enabled = true)), Map.empty, cachedConnections)
        Seq(call(noTlsConfig).status, call(noIdentity).status) mustBe Seq(502, 502)
        untrusted.probes mustBe empty
      }
    }

    "[to fix #5] reject an untrusted backend on a route with cache_connection_settings after a trust_all route called it" taggedAs ToFixTag in toFix(
      "tls-stack-review #5"
    ) {
      kept(new ProbeBackend(Some(untrustedServer("localhost")))) { untrusted =>
        val trustAll    = "tofix-5-trustall.oto.tools"
        val noTlsConfig = "tofix-5-no-tls-config.oto.tools"
        val noIdentity  = "tofix-5-no-identity.oto.tools"
        route(trustAll, target("localhost", untrusted.port, NgTlsConfig(enabled = true, trustAll = true)), Map.empty, cachedConnections)
        route(noTlsConfig, target("localhost", untrusted.port, NgTlsConfig()), pekkoClient, cachedConnections)
        route(noIdentity, target("localhost", untrusted.port, NgTlsConfig(enabled = true)), Map.empty, cachedConnections)
        val first = call(trustAll).status
        harness(first == 200, s"the trust_all route answered $first")
        val statuses = Seq(call(noTlsConfig).status, call(noIdentity).status)
        withClue(
          s"after a trust_all route called the same host:port, the route without tls config and the route with a tls " +
          s"config without identity answered $statuses, the untrusted backend served ${untrusted.probes.size} requests "
        ) {
          statuses mustBe Seq(502, 502)
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #6: the global client context presents a server certificate as client certificate
    // ---------------------------------------------------------------------------------------------------------------

    "(control) a call without tls identity presents no client certificate to a backend asking for one" in {
      harness(currentTlsSettings.defaultDomain.isEmpty, "a tls default domain is already set")
      withBackend(new ProbeBackend(Some(publicBackendCert), wantAnyClientCertNaming = Some(clientCa))) { backend =>
        val domain = "tofix-6-control.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig()), pekkoClient)
        val status = call(domain).status
        withClue(s"status: $status, requests: ${backend.probes} ") {
          status mustBe 200
          backend.probes.map(_.client) mustBe Seq(None)
        }
      }
    }

    "(control) a call with a tls identity presents its client certificate to a backend asking for one" in {
      withBackend(new ProbeBackend(Some(publicBackendCert), wantAnyClientCertNaming = Some(clientCa))) { backend =>
        val domain = "tofix-6-control-identity.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c6.id))))
        val status = call(domain).status
        withClue(s"status: $status, requests: ${backend.probes} ") {
          status mustBe 200
          backend.sawClient(c6.id) mustBe true
        }
      }
    }

    "[to fix #6] present no client certificate on a call without tls identity when a tls default domain is set" taggedAs ToFixTag in toFix(
      "tls-stack-review #6"
    ) {
      updateTlsSettings(_.copy(defaultDomain = Some(defaultDomain)))
      try {
        // a new backend (port): the pooled connection of the control has no handshake to show
        withBackend(new ProbeBackend(Some(publicBackendCert), wantAnyClientCertNaming = Some(clientCa))) { backend =>
          val domain = "tofix-6-default-domain.oto.tools"
          route(domain, target("localhost", backend.port, NgTlsConfig()), pekkoClient)
          val status = call(domain).status
          harness(status == 200, s"the route answered $status")
          withClue(
            s"with tlsSettings.defaultDomain = $defaultDomain (served with a server certificate CN=$defaultDomain), a " +
            s"call without tls identity presented the client certificates "
          ) {
            backend.probes.map(_.client) mustBe Seq(None)
          }
        }
      } finally {
        updateTlsSettings(_.copy(defaultDomain = None))
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #12: the custom tls context of the netty http/1.1-http/2 client
    // ---------------------------------------------------------------------------------------------------------------

    "(control) the netty client presents its only client certificate to a backend trusted through trusted certs" in {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert), requireClientCertFrom = Some(clientCa))) { backend =>
        val domain = "tofix-12-control-netty.oto.tools"
        val tls    = NgTlsConfig(enabled = true, certs = Seq(cNettyControl.id), trustedCerts = Seq(otoroshiTrustedCaCert.id))
        route(domain, target("localhost", backend.port, tls), nettyClient)
        val status = call(domain).status
        withClue(s"status: $status, requests: ${backend.probes} ") {
          status mustBe 200
          backend.sawClient(cNettyControl.id) mustBe true
        }
      }
    }

    "(control) the pekko client calls a backend trusted through the jdk CAs with client certificates only" in {
      withBackend(new ProbeBackend(Some(publicBackendCert), requireClientCertFrom = Some(clientCa))) { backend =>
        val domain = "tofix-12a-pekko.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c12aPekko.id))))
        val status = call(domain).status
        withClue(s"status: $status, requests: ${backend.probes} ") {
          status mustBe 200
          backend.sawClient(c12aPekko.id) mustBe true
        }
      }
    }

    "[to fix #12] netty client: trust the jdk CAs when the tls config has client certificates and no trusted certificate" taggedAs ToFixTag in toFix(
      "tls-stack-review #12"
    ) {
      withBackend(new ProbeBackend(Some(publicBackendCert), requireClientCertFrom = Some(clientCa))) { backend =>
        val domain = "tofix-12a-netty.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c12aNetty.id))), nettyClient)
        val resp = call(domain)
        withClue(s"like the pekko client: status ${resp.status} (${resp.body.take(160)}), requests: ${backend.probes} ") {
          (resp.status, backend.sawClient(c12aNetty.id)) mustBe (200, true)
        }
      }
    }

    "(control) the pekko client presents the accepted one of two client certificates" in {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert), requireClientCertFrom = Some(clientCa))) { backend =>
        val domain = "tofix-12b-pekko.oto.tools"
        val tls    = NgTlsConfig(enabled = true, certs = Seq(c12bPekko.id, rogue.id), trustedCerts = Seq(otoroshiTrustedCaCert.id))
        route(domain, target("localhost", backend.port, tls))
        val status = call(domain).status
        withClue(s"status: $status, requests: ${backend.probes} ") {
          status mustBe 200
          backend.sawClient(c12bPekko.id) mustBe true
        }
      }
    }

    "[to fix #12] netty client: present the accepted one of two client certificates, not the last one" taggedAs ToFixTag in toFix(
      "tls-stack-review #12"
    ) {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert), requireClientCertFrom = Some(clientCa))) { backend =>
        val domain = "tofix-12b-netty.oto.tools"
        val tls    = NgTlsConfig(enabled = true, certs = Seq(c12bNetty.id, rogue.id), trustedCerts = Seq(otoroshiTrustedCaCert.id))
        route(domain, target("localhost", backend.port, tls), nettyClient)
        val resp     = call(domain)
        val accepted = (resp.status, backend.sawClient(c12bNetty.id))
        // the same certificates the other way round: the accepted one is then the last one
        val reversed = "tofix-12b-netty-reversed.oto.tools"
        route(reversed, target("localhost", backend.port, tls.copy(certs = tls.certs.reverse)), nettyClient)
        val other    = call(reversed).status
        withClue(
          s"like the pekko client, (status, accepted certificate presented) with the certificates [accepted, rogue] " +
          s"(the same certificates as [rogue, accepted] answer $other, requests: ${backend.probes}) "
        ) {
          accepted mustBe (200, true)
        }
      }
    }

    "(control) the pekko client honours loose with a hostname mismatch" in {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val strict = "tofix-12c-pekko-strict.oto.tools"
        val loose  = "tofix-12c-pekko-loose.oto.tools"
        // the certificate does not name 127.0.0.1
        route(strict, target("127.0.0.1", backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))))
        route(loose, target("127.0.0.1", backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id), loose = true)))
        Seq(call(strict).status, call(loose).status) mustBe Seq(502, 200)
      }
    }

    "[to fix #12] netty client: honour loose with a hostname mismatch" taggedAs ToFixTag in toFix("tls-stack-review #12") {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val domain = "tofix-12c-netty-loose.oto.tools"
        val tls    = NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id), loose = true)
        route(domain, target("127.0.0.1", backend.port, tls), nettyClient)
        val resp = call(domain)
        withClue(s"like the pekko client: status ${resp.status} (${resp.body.take(160)}) ") {
          resp.status mustBe 200
        }
      }
    }

    "(control) the pekko client sends the hostname as SNI and checks it for a target with an ip_address (manualDnsResolve=true)" in {
      harness(env.manualDnsResolve, "manualDnsResolve is off")
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val trustAll = "tofix-29-control-trustall.oto.tools"
        val trusted  = "tofix-29-control-trusted.oto.tools"
        route(trustAll, ipTarget(backend.port, NgTlsConfig(enabled = true, trustAll = true)))
        route(trusted, ipTarget(backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))))
        val statuses = Seq(call(trustAll).status, call(trusted).status)
        withClue(s"statuses: $statuses, requests: ${backend.probes} ") {
          statuses mustBe Seq(200, 200)
          backend.probes.map(_.sni).distinct mustBe Seq(Some(backendHost))
        }
      }
    }

    // the review says the ip_address becomes the SNI and the verified host. reactor-netty ignores the remote address
    // given to the client when the request uri is absolute (UriEndpointFactory), so the ip_address is not used at all:
    // the hostname of the target is resolved instead
    "[to fix #12] netty client: connect to the ip_address of the target, with the hostname for SNI and the hostname verification" taggedAs ToFixTag in toFix(
      "tls-stack-review #12"
    ) {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val trustAll = "tofix-12d-netty-trustall.oto.tools"
        val trusted  = "tofix-12d-netty-trusted.oto.tools"
        route(trustAll, ipTarget(backend.port, NgTlsConfig(enabled = true, trustAll = true)), nettyClient)
        route(trusted, ipTarget(backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))), nettyClient)
        val trustAllStatus = call(trustAll).status
        val sni            = backend.probes.headOption.map(_.sni)
        val trustedStatus  = call(trusted).status
        withClue(
          s"like the pekko client, for a target $backendHost (no dns entry) with ip_address 127.0.0.1: (trust_all " +
          s"status, SNI the backend got, trusted certs status) "
        ) {
          (trustAllStatus, sni, trustedStatus) mustBe (200, Some(Some(backendHost)), 200)
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #22: the per-identity context caches ignore the global trust settings (fixed for the ws client tls identities and
    // the http3 client, see TlsKnownDefectsOutboundOptionsSpec)
    // ---------------------------------------------------------------------------------------------------------------

    "(control) includeJdkCaClient=false is applied to the global client context and to the contexts built after it" in {
      withBackend(new ProbeBackend(Some(publicBackendCert))) { backend =>
        val global = "tofix-22-global.oto.tools"
        val fresh  = "tofix-22-fresh.oto.tools"
        route(global, target("localhost", backend.port, NgTlsConfig()), pekkoClient)
        route(fresh, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c22Fresh.id))))
        harness(currentTlsSettings.includeJdkCaClient, "the jdk CAs are not trusted")
        call(global).status mustBe 200
        updateTlsSettings(_.copy(includeJdkCaClient = false))
        // the global client context is rebuilt by the next certificates sync, which sees the new fingerprint
        waitUntil("the global client context to stop trusting the jdk CAs")(call(global).status == 502)
        call(fresh).status mustBe 502
        updateTlsSettings(_.copy(includeJdkCaClient = true))
        waitUntil("the global client context to trust the jdk CAs again")(call(global).status == 200)
      }
    }

    // the part of #22 older than 18.2.0, not fixed: the cache of the pekko http client (1 hour)
    "[to fix #22] apply includeJdkCaClient=false to a tls identity that already called a backend" taggedAs ToFixTag in toFix(
      "tls-stack-review #22"
    ) {
      withBackend(new ProbeBackend(Some(publicBackendCert))) { backend =>
        val global = "tofix-22-global-check.oto.tools"
        val cached = "tofix-22-cached.oto.tools"
        route(global, target("localhost", backend.port, NgTlsConfig()), pekkoClient)
        route(cached, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c22Cached.id))))
        val before = call(cached).status
        harness(before == 200, s"the tls identity answered $before while the jdk CAs are trusted")
        updateTlsSettings(_.copy(includeJdkCaClient = false))
        try {
          waitUntil("the global client context to stop trusting the jdk CAs")(call(global).status == 502)
          val after = call(cached).status
          withClue(
            s"the backend is only trusted through the jdk CAs: the tls identity answered $before before " +
            s"includeJdkCaClient=false, then $after "
          ) {
            after mustBe 502
          }
        } finally {
          updateTlsSettings(_.copy(includeJdkCaClient = true))
        }
      }
    }

    "shutdown" in {
      keptBackends.asScala.foreach(_.stop())
      stopAll()
    }
  }
}

/**
 * The tests of the outbound tls defects that need non-default client options, so another instance:
 *
 *   - `otoroshi.options.manualDnsResolve = false` (#29);
 *   - `otoroshi.ssl.wsClientTlsIdentities.enabled = true` with `maxClients = 1` (#21, and #22 for the clients of the
 *     tls identities);
 *   - no outbound named groups, for the control of #1.
 *
 * See TlsKnownDefectsOutboundSpec.
 */
class TlsKnownDefectsOutboundOptionsSpec extends OtoroshiSpec with OutboundTlsHarness {

  import OutboundTlsFixtures.*

  private val cacerts = jvmTrustStore

  override def getTestConfiguration(configuration: Configuration): Configuration =
    Configuration(
      ConfigFactory
        .parseString(s"""
          |otoroshi.ssl.trust.strictBackendServerValidation = "strict"
          |otoroshi.ssl.cacert.path = "$cacerts"
          |otoroshi.ssl.cacert.password = "$cacertsPassword"
          |otoroshi.options.manualDnsResolve = false
          |otoroshi.ssl.wsClientTlsIdentities.enabled = true
          |otoroshi.ssl.wsClientTlsIdentities.maxClients = 1
          |otoroshi.ssl.outboundNamedGroups = []
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)

  private val c21a = clientCert("tofix-21-a")
  private val c21b = clientCert("tofix-21-b")
  private val c21c = clientCert("tofix-21-c")
  private val c22  = clientCert("tofix-22-ws-identity")

  private val nettyClient = Map("otoroshi-core-use-netty-http-client" -> "true")
  private val pekkoClient = Map("otoroshi-core-use-akka-http-client" -> "true")

  "the outbound tls stack with non-default client options" should {

    "warm up and set up fixtures" in {
      startOtoroshi()
      register(Seq(otoroshiTrustedCaCert, c21a, c21b, c21c, c22))
      await(3.seconds)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #22 (fixed): the clients of the tls identities of the ws client ignored the global trust settings
    // ---------------------------------------------------------------------------------------------------------------

    // first, while no other tls identity is cached: with maxClients=1, the cache would drop the client of this identity
    // in favour of the identities of #21, and every call would build a new one
    "(#22) ws client tls identities: apply includeJdkCaClient=false to a tls identity that already called a backend" in {
      harness(env.gatewayClient.wsTlsIdentities.size == 0L, "a tls identity is already cached")
      withBackend(new ProbeBackend(Some(publicBackendCert))) { backend =>
        val global = "tofix-22-ws-global-check.oto.tools"
        val cached = "tofix-22-ws-cached.oto.tools"
        route(global, target("localhost", backend.port, NgTlsConfig()), pekkoClient)
        route(cached, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(c22.id))))
        val before = call(cached).status
        harness(before == 200, s"the tls identity answered $before while the jdk CAs are trusted")
        harness(env.gatewayClient.wsTlsIdentities.size == 1L, "the call did not go through a ws client tls identity")
        updateTlsSettings(_.copy(includeJdkCaClient = false))
        try {
          waitUntil("the global client context to stop trusting the jdk CAs")(call(global).status == 502)
          val after = call(cached).status
          withClue(
            s"the backend is only trusted through the jdk CAs: the tls identity answered $before before " +
            s"includeJdkCaClient=false, then $after "
          ) {
            after mustBe 502
          }
        } finally {
          updateTlsSettings(_.copy(includeJdkCaClient = true))
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #1: without outbound named groups the netty client reuses its connections
    // ---------------------------------------------------------------------------------------------------------------

    "(control) without outbound named groups, the netty client reuses one connection to an https backend without tls config" in {
      env.tlsOutboundNamedGroups mustBe None
      withBackend(new ProbeBackend(Some(publicBackendCert))) { backend =>
        val domain   = "tofix-1-options-netty-no-tls-config.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig()), nettyClient)
        val statuses = (1 to 5).map { _ =>
          val status = call(domain).status
          await(100.millis)
          status
        }
        withClue(s"statuses: $statuses, requests: ${backend.probes} ") {
          statuses.distinct mustBe Seq(200)
          backend.connections mustBe 1
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #29: pekko client, manualDnsResolve=false and a target with an ip_address
    // ---------------------------------------------------------------------------------------------------------------

    "(control) the pekko client calls the backend of #29 through the same tls configs without ip_address" in {
      harness(!env.manualDnsResolve, "manualDnsResolve is on")
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val trustAll = "tofix-29-options-control-trustall.oto.tools"
        val trusted  = "tofix-29-options-control-trusted.oto.tools"
        // localhost (named by the certificate), no SNI for a name without a dot
        route(trustAll, target("localhost", backend.port, NgTlsConfig(enabled = true, trustAll = true)), pekkoClient)
        route(trusted, target("localhost", backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))), pekkoClient)
        Seq(call(trustAll).status, call(trusted).status) mustBe Seq(200, 200)
      }
    }

    "[to fix #29] pekko client with manualDnsResolve=false: use the hostname, not the ip_address, for SNI and the hostname verification" taggedAs ToFixTag in toFix(
      "tls-stack-review #29"
    ) {
      harness(!env.manualDnsResolve, "manualDnsResolve is on")
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        // the routes of the control of TlsKnownDefectsOutboundSpec, where manualDnsResolve=true
        val trustAll = "tofix-29-trustall.oto.tools"
        val trusted  = "tofix-29-trusted.oto.tools"
        route(trustAll, ipTarget(backend.port, NgTlsConfig(enabled = true, trustAll = true)))
        route(trusted, ipTarget(backend.port, NgTlsConfig(enabled = true, trustedCerts = Seq(otoroshiTrustedCaCert.id))))
        val trustAllStatus = call(trustAll).status
        val sni            = backend.probes.headOption.map(_.sni)
        val trustedStatus  = call(trusted).status
        withClue(
          s"for a target $backendHost with ip_address 127.0.0.1: (trust_all status, SNI the backend got, trusted " +
          s"certs status) "
        ) {
          (trustAllStatus, sni, trustedStatus) mustBe (200, Some(Some(backendHost)), 200)
        }
      }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // #21 (fixed): the tls identities of the ws client closed a client a request was about to use
    // ---------------------------------------------------------------------------------------------------------------

    "(control) concurrent calls through one tls identity of the ws client all succeed" in {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        val domain   = "tofix-21-control.oto.tools"
        route(domain, target("localhost", backend.port, NgTlsConfig(enabled = true, trustAll = true, certs = Seq(c21a.id))))
        val statuses = burst(Seq.fill(240)(domain))
        withClue(s"statuses: ${histogram(statuses)}, requests served: ${backend.probes.size} ") {
          statuses.distinct mustBe Seq(200)
          env.gatewayClient.wsTlsIdentities.size mustBe 1L
        }
      }
    }

    "(#21) concurrent calls through more tls identities of the ws client than maxClients all succeed" in {
      withBackend(new ProbeBackend(Some(otoroshiTrustedBackendCert))) { backend =>
        // three identities used in turn (with two, no call failed in our runs)
        val domains  = Seq(c21a, c21b, c21c).map { cert =>
          val domain = s"${cert.id}.oto.tools"
          route(domain, target("localhost", backend.port, NgTlsConfig(enabled = true, trustAll = true, certs = Seq(cert.id))))
          domain
        }
        val statuses = burst(Seq.tabulate(240)(idx => domains(idx % domains.size)))
        harness(backend.probes.nonEmpty, "no call reached the backend")
        withClue(
          s"with maxClients=1, ${statuses.size} calls (16 at a time) through 3 tls identities answered " +
          s"${histogram(statuses)}, the backend served ${backend.probes.size} of them (the otoroshi log gives " +
          s"'Closed' or 'Pool is already closed' for the calls whose ws client was released) "
        ) {
          statuses.distinct mustBe Seq(200)
        }
      }
    }

    "shutdown" in {
      stopAll()
    }
  }

  private def histogram(statuses: Seq[Int]): Map[Int, Int] = statuses.groupBy(identity).view.mapValues(_.size).toMap

  /** the calls, 16 at a time */
  private def burst(domains: Seq[String]): Seq[Int] = {
    given ExecutionContext = env.otoroshiExecutionContext
    domains.grouped(16).toSeq.flatMap { group =>
      Future
        .sequence(group.map { domain =>
          wsClient
            .url(s"http://127.0.0.1:$port/probe")
            .withHttpHeaders("Host" -> domain)
            .withRequestTimeout(30.seconds)
            .get()
            .map(_.status)
            .recover { case _ => 0 }
        })
        .futureValue
    }
  }
}

/** routes, calls and fixtures shared by the outbound tls defect specs */
private[functional] trait OutboundTlsHarness extends ToFix { self: OtoroshiSpec =>

  protected def env: Env = otoroshiComponents.env

  /** a broken precondition: the test fails instead of being reported pending */
  protected def harness(condition: Boolean, what: => String): Unit =
    if (!condition) throw new IllegalStateException(s"broken harness: $what")

  protected def waitUntil(what: String, timeout: FiniteDuration = 30.seconds)(condition: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    var done     = condition
    while (!done && System.currentTimeMillis() < deadline) {
      await(250.millis)
      done = condition
    }
    harness(done, s"waited $timeout for $what")
  }

  protected def register(certs: Seq[Cert]): Unit = {
    DynamicSSLEngineProvider.addCertificates(certs, env)
    certs.foreach(c => harness(DynamicSSLEngineProvider.certificates.contains(c.id), s"certificate ${c.id} not registered"))
  }

  protected def currentTlsSettings: TlsSettings =
    env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings).getOrElse(TlsSettings())

  protected def updateTlsSettings(f: TlsSettings => TlsSettings): Unit = {
    given Env              = env
    given ExecutionContext = env.otoroshiExecutionContext
    val config             = env.datastores.globalConfigDataStore.singleton().futureValue
    val updated            = f(config.tlsSettings)
    config.copy(tlsSettings = updated).save().futureValue
    waitUntil("the global config to carry the new tls settings")(currentTlsSettings == updated)
  }

  protected val cachedConnections: NgClientConfig =
    NgClientConfig.default.copy(cacheConnectionSettings = NgCacheConnectionSettings(enabled = true))

  protected def target(hostname: String, port: Int, tls: NgTlsConfig): NgTarget =
    NgTarget(id = "probe", hostname = hostname, port = port, tls = true, tlsConfig = tls)

  /** the host the backend certificates name, reached through an ip address */
  protected def ipTarget(port: Int, tls: NgTlsConfig): NgTarget =
    NgTarget(
      id = "probe",
      hostname = OutboundTlsFixtures.backendHost,
      port = port,
      tls = true,
      ipAddress = Some("127.0.0.1"),
      tlsConfig = tls
    )

  protected def route(
      domain: String,
      target: NgTarget,
      metadata: Map[String, String] = Map.empty,
      client: NgClientConfig = NgClientConfig.default
  ): NgRoute = {
    val route = NgRoute(
      location = EntityLocation.default,
      id = s"route_${IdGenerator.uuid}",
      name = domain,
      description = domain,
      tags = Seq.empty,
      metadata = metadata,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend(
        domains = Seq(NgDomainAndPath(domain)),
        headers = Map.empty,
        query = Map.empty,
        cookies = Map.empty,
        methods = Seq.empty,
        stripPath = true,
        exact = false
      ),
      backend = NgBackend(targets = Seq(target), root = "/", rewrite = false, loadBalancing = RoundRobin, client = client),
      plugins = NgPlugins(Seq.empty)
    )
    val (_, status) = createOtoroshiRoute(route).futureValue
    harness(status == 200 || status == 201, s"route $domain not created ($status)")
    route
  }

  protected def call(domain: String): WSResponse =
    wsClient
      .url(s"http://127.0.0.1:$port/probe")
      .withHttpHeaders("Host" -> domain)
      .withRequestTimeout(30.seconds)
      .withFollowRedirects(false)
      .get()
      .futureValue

  protected def withBackend[A](backend: ProbeBackend)(f: ProbeBackend => A): A =
    try f(backend)
    finally backend.stop()

  // the pekko connection queues (cache_connection_settings) are keyed by host:port and outlive a backend: a backend
  // they saw is kept until the end, so that its port is not handed to another backend of the spec
  protected val keptBackends = new ConcurrentLinkedQueue[ProbeBackend]()

  protected def kept[A](backend: ProbeBackend)(f: ProbeBackend => A): A = {
    keptBackends.add(backend)
    f(backend)
  }

  /** the class of the trust manager of SSLContext.getDefault, for a clue: the jdk does not expose it */
  protected def defaultTrustManagerClass: String = {
    val spi   = classOf[SSLContext].getDeclaredField("contextSpi")
    spi.setAccessible(true)
    val impl  = spi.get(SSLContext.getDefault)
    val field = Iterator
      .iterate[Class[?]](impl.getClass)(_.getSuperclass)
      .takeWhile(_ != null)
      .flatMap(c => Try(c.getDeclaredField("trustManager")).toOption)
      .next()
    field.setAccessible(true)
    field.get(impl).getClass.getName
  }
}

/** certificates of the outbound tls defect specs */
private[functional] object OutboundTlsFixtures {

  private def builder(): CertificateBuilder =
    new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(365, ChronoUnit.DAYS))
      .algorithm(Algorithm.rsa2048)

  def ca(cn: String): X509Bundle =
    builder()
      .subject(s"CN=$cn, O=Otoroshi Test")
      .setIsCertificateAuthority(true)
      .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
      .buildSelfSigned()

  def serverBundle(cn: String, issuer: X509Bundle, names: String*): X509Bundle = {
    val b = builder()
      .subject(s"CN=$cn, O=Otoroshi Test")
      .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
      .addExtendedKeyUsageServerAuth()
    names.foreach(b.addSanDnsName)
    b.buildIssuedBy(issuer)
  }

  /** a server certificate nobody trusts: its CA is known neither by otoroshi nor by the jdk */
  def untrustedServer(name: String): X509Bundle = serverBundle(name, untrustedCa, name)

  /**
   * The host the backend certificates name, besides localhost. It does not resolve: a target with this hostname is
   * only reachable through its ip_address
   */
  val backendHost = "tofix-backend.invalid"

  /** stands for a public CA: the only CA of the jdk ca file of the instances and of the JVM default trust store */
  lazy val publicCa: X509Bundle          = ca("ToFix Public CA")
  /** a CA otoroshi knows (a certificate entity), used as trusted certificate in the tls configs */
  lazy val otoroshiTrustedCa: X509Bundle = ca("ToFix Otoroshi Trusted CA")
  /** the CA of the client certificates the backends accept */
  lazy val clientCa: X509Bundle          = ca("ToFix Client CA")
  /** the CA of a client certificate no backend accepts */
  lazy val rogueCa: X509Bundle           = ca("ToFix Rogue CA")
  /** a CA nobody knows */
  lazy val untrustedCa: X509Bundle       = ca("ToFix Untrusted CA")

  lazy val publicBackendCert: X509Bundle          = serverBundle("tofix public backend", publicCa, "localhost", backendHost)
  lazy val otoroshiTrustedBackendCert: X509Bundle =
    serverBundle("tofix trusted backend", otoroshiTrustedCa, "localhost", backendHost)

  lazy val otoroshiTrustedCaCert: Cert = {
    val cert = Cert("tofix-otoroshi-trusted-ca", otoroshiTrustedCa.getCertificatePEM, "")
      .copy(id = "tofix-otoroshi-trusted-ca", name = "tofix-otoroshi-trusted-ca")
    require(cert.ca, "the trusted ca certificate is not seen as a ca")
    cert
  }

  /** a client certificate entity (id = CN), its chain holds its CA like the certificates otoroshi generates */
  def clientCert(id: String, issuer: X509Bundle = clientCa): Cert = {
    val bundle = builder()
      .subject(s"CN=$id, O=Otoroshi Test")
      .setKeyUsage(true, KeyUsage.digitalSignature)
      .addExtendedKeyUsageClientAuth()
      .buildIssuedBy(issuer)
    Cert(id, bundle.getCertificatePEM + "\n" + issuer.getCertificatePEM, bundle.getPrivateKeyPEM)
      .copy(id = id, name = id, description = id, client = true)
  }

  val cacertsPassword = "changeit"

  /**
   * A jdk ca file holding the public CA only. It is the jdk ca file of the instances (`otoroshi.ssl.cacert.path`), and
   * the JVM default trust store, which the default tls context of the netty client (reactor-netty) reads. Set once per
   * JVM, before any default tls context is built.
   */
  lazy val jvmTrustStore: String = {
    val keyStore = KeyStore.getInstance("JKS")
    keyStore.load(null, null)
    keyStore.setCertificateEntry("tofix-public-ca", publicCa.getCertificate)
    val file     = Files.createTempFile("tofix-cacerts", ".jks").toFile
    file.deleteOnExit()
    val out      = new FileOutputStream(file)
    try keyStore.store(out, cacertsPassword.toCharArray)
    finally out.close()
    System.setProperty("javax.net.ssl.trustStore", file.getAbsolutePath)
    System.setProperty("javax.net.ssl.trustStorePassword", cacertsPassword)
    System.setProperty("javax.net.ssl.trustStoreType", "JKS")
    file.getAbsolutePath
  }
}

/**
 * A JDK http(s) backend recording, for every request, the client port of the connection, the SNI and the subject of
 * the client certificate. With `requireClientCertFrom` it requires a client certificate signed by that CA, with
 * `wantAnyClientCertNaming` it asks for an optional one (naming that CA in its request) and accepts any.
 */
private[functional] final class ProbeBackend(
    serverCert: Option[X509Bundle],
    requireClientCertFrom: Option[X509Bundle] = None,
    wantAnyClientCertNaming: Option[X509Bundle] = None
) {

  import ProbeBackend.*

  private val seen                       = new ConcurrentLinkedQueue[Probe]()
  private val executor: ExecutorService  = Executors.newCachedThreadPool { (r: Runnable) =>
    val thread = new Thread(r, "tofix-probe-backend")
    thread.setDaemon(true)
    thread
  }

  private val server: HttpServer = serverCert match {
    case None       => HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    case Some(cert) =>
      val ctx   = SSLContext.getInstance("TLS")
      val trust = requireClientCertFrom
        .map(_.toTrustManagerFactory().getTrustManagers)
        .orElse(wantAnyClientCertNaming.map(ca => Array[TrustManager](new AnyClientCert(ca.getCertificate))))
        .orNull
      ctx.init(cert.toKeyManagerFactory().getKeyManagers, trust, null)
      val https = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      https.setHttpsConfigurator(new HttpsConfigurator(ctx) {
        override def configure(p: HttpsParameters): Unit = {
          val params = ctx.getDefaultSSLParameters
          if (requireClientCertFrom.isDefined) params.setNeedClientAuth(true)
          else if (wantAnyClientCertNaming.isDefined) params.setWantClientAuth(true)
          p.setSSLParameters(params)
        }
      })
      https
  }

  server.createContext(
    "/",
    (exchange: HttpExchange) => {
      val session = exchange match {
        case https: HttpsExchange => Option(https.getSSLSession)
        case _                    => None
      }
      val sni     = session.flatMap {
        case s: ExtendedSSLSession =>
          s.getRequestedServerNames.asScala.collectFirst { case name: SNIHostName => name.getAsciiName }
        case _                     => None
      }
      val client  = session.flatMap(s =>
        Try(s.getPeerCertificates.head.asInstanceOf[X509Certificate].getSubjectX500Principal.getName).toOption
      )
      seen.add(Probe(exchange.getRemoteAddress.getPort, sni, client))
      exchange.getRequestBody.readAllBytes()
      val body    = """{"ok":true}""".getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, body.length.toLong)
      exchange.getResponseBody.write(body)
      exchange.close()
    }
  )
  server.setExecutor(executor)
  server.start()

  def port: Int                      = server.getAddress.getPort
  def probes: Seq[Probe]             = seen.asScala.toSeq
  /** the connections that served a request */
  def connections: Int               = probes.map(_.clientPort).distinct.size
  def sawClient(cn: String): Boolean = probes.flatMap(_.client).exists(_.contains(s"CN=$cn,"))

  def stop(): Unit = {
    server.stop(0)
    executor.shutdownNow()
  }
}

private[functional] object ProbeBackend {

  case class Probe(clientPort: Int, sni: Option[String], client: Option[String])

  /** accepts any client certificate, names `ca` in the certificate request */
  final class AnyClientCert(ca: X509Certificate) extends X509ExtendedTrustManager {
    def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                    = ()
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit    = ()
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = ()
    def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                    =
      throw new CertificateException("server side only")
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit    =
      throw new CertificateException("server side only")
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      throw new CertificateException("server side only")
    def getAcceptedIssuers: Array[X509Certificate]                                                   = Array(ca)
  }
}
