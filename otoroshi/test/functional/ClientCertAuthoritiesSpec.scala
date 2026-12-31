package functional

import com.typesafe.config.ConfigFactory
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import otoroshi.api.Otoroshi
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.{NgPlugin, NgPluginHelper}
import otoroshi.next.plugins.wrappers.AccessValidatorWrapper
import otoroshi.plugins.clientcert.HasClientCertValidator
import otoroshi.security.IdGenerator
import otoroshi.ssl.{Cert, ClientAuth}
import otoroshi.utils.http.DN
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*
import play.core.server.ServerConfig
import plugins.{ApiPlanApikeyProbe, ApiPlanApikeySeen}

import java.io.{BufferedReader, InputStreamReader}
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.{SNIHostName, SSLContext, SSLSocket, TrustManager, X509TrustManager}
import scala.concurrent.duration.*
import scala.reflect.ClassTag
import scala.util.Try

/**
 * The authorities whose client certificates the routes of an organization accept. The handshake is the one of the whole
 * instance, so this spec has its own one, with an https listener that asks for client certificates.
 *
 * sbt "testOnly functional.ClientCertAuthoritiesSpec"
 */
class ClientCertAuthoritiesSpec extends OtoroshiSpec {

  private val otoRef = new AtomicReference[Otoroshi]()
  private var oto: Env = scala.compiletime.uninitialized
  private given Env    = oto

  override def getTestConfiguration(configuration: Configuration): Configuration =
    Configuration(
      ConfigFactory
        .parseString(s"""
          |otoroshi.next.state-sync-interval = 5
          |otoroshi.ssl.fromOutside.clientAuth = "Dynamic"
          |otoroshi.ssl.trust.strictBackendServerValidation = "global"
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)

  private def builder(cn: String, serial: Long): CertificateBuilder = new CertificateBuilder()
    .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
    .notAfter(Instant.now().plus(365, ChronoUnit.DAYS))
    .algorithm(Algorithm.rsa2048)
    .serial(BigInteger.valueOf(serial))
    .subject(s"CN=$cn, O=Otoroshi Test")

  private def ca(cn: String): X509Bundle = builder(cn, 1L)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private def client(issuer: X509Bundle): X509Bundle = builder("the-client", 42L)
    .setKeyUsage(true, KeyUsage.digitalSignature)
    .addExtendedKeyUsageClientAuth()
    .buildIssuedBy(issuer)

  private val orgA = "client-cert-org-a"
  private val orgB = "client-cert-org-b"

  private lazy val caA      = ca("Authority A")
  private lazy val caB      = ca("Authority B")
  private lazy val sharedCa = ca("Shared Authority")
  // under the name of a known one: a client only sends the certificates of the authorities the server names
  private lazy val ownCa    = ca("Authority A")
  // the same subject and the same serial number, from four authorities
  private lazy val ofA      = client(caA)
  private lazy val ofB      = client(caB)
  private lazy val ofShared = client(sharedCa)
  private lazy val ofNobody = client(ownCa)

  private def store(id: String, tenant: String, bundle: X509Bundle, key: Boolean = false): Unit =
    oto.datastores.certificatesDataStore
      .set(
        Cert(id, bundle.getCertificatePEM, if (key) bundle.getPrivateKeyPEM else "")
          .copy(id = id, name = id, location = EntityLocation(TenantId(tenant), Seq(TeamId.default)))
      )
      .futureValue

  private def awaitCond(what: String, timeout: FiniteDuration = 30.seconds)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) await(250.millis)
    withClue(what)(cond mustBe true)
  }

  private def call(host: String, clientCert: Option[X509Bundle]): Option[Int] = {
    val trustAll: Array[TrustManager] = Array(new X509TrustManager {
      def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def getAcceptedIssuers: Array[X509Certificate]                                = Array.empty
    })
    val ctx                           = SSLContext.getInstance("TLS")
    ctx.init(clientCert.map(_.toKeyManagerFactory().getKeyManagers).orNull, trustAll, null)
    val socket                        = ctx.getSocketFactory.createSocket().asInstanceOf[SSLSocket]
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), 5000)
      socket.setSoTimeout(5000)
      // with TLS 1.2 a refused certificate fails the handshake itself
      socket.setEnabledProtocols(Array("TLSv1.2"))
      val params = socket.getSSLParameters
      params.setServerNames(java.util.List.of[javax.net.ssl.SNIServerName](new SNIHostName(host)))
      socket.setSSLParameters(params)
      socket.startHandshake()
      socket.getOutputStream.write(s"GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".getBytes("UTF-8"))
      socket.getOutputStream.flush()
      val line = new BufferedReader(new InputStreamReader(socket.getInputStream)).readLine()
      Option(line).flatMap(l => Try(l.split(" ")(1).toInt).toOption)
    } catch {
      case _: Throwable => None
    } finally Try(socket.close())
  }

  private def slot[A <: NgPlugin](config: JsObject = Json.obj())(using ct: ClassTag[A]): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[A], config = NgPluginInstanceConfig(config))

  private var backend: TargetService = scala.compiletime.uninitialized

  private def domain(name: String): String = s"$name.client-cert.oto.tools"

  private def route(name: String, tenant: String, plugins: NgPluginInstance*): Unit = {
    val route = NgRoute(
      location = EntityLocation(TenantId(tenant), Seq(TeamId.default)),
      id = s"route_client_cert_$name",
      name = name,
      description = name,
      tags = Seq.empty,
      metadata = Map.empty,
      enabled = true,
      debugFlow = false,
      capture = false,
      exportReporting = false,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(domain(name)))),
      backend = NgBackend.empty.copy(targets =
        Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = backend.port, tls = false))
      ),
      plugins = NgPlugins(plugins)
    )
    oto.datastores.routeDataStore.set(route).futureValue
  }

  private def answers(name: String): Seq[Option[Int]] =
    Seq(ofA, ofB, ofShared).map(bundle => call(domain(name), Some(bundle)))

  private def refs(ids: String*): JsObject = Json.obj("trusted_ca_refs" -> ids)

  private val ok = Some(200)
  private val ko = Some(403)

  private def updateTls(f: TlsSettings => TlsSettings): Unit = {
    val config  = oto.datastores.globalConfigDataStore.singleton()(using oto.otoroshiExecutionContext, oto).futureValue
    val updated = f(config.tlsSettings)
    config.copy(tlsSettings = updated).save()(using oto.otoroshiExecutionContext, oto).futureValue
    awaitCond("the tls settings")(
      oto.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings).contains(updated)
    )
  }

  private val named = refs("client-cert-ca-b")

  "the client certificates a route accepts" should {
    "warm up" in {
      val otoroshi = Otoroshi(
        ServerConfig(
          address = "0.0.0.0",
          port = Some(port),
          sslPort = Some(httpsPort),
          rootDir = Files.createTempDirectory("otoroshi-client-cert-authorities").toFile
        ),
        getTestConfiguration(Configuration(ConfigFactory.parseString("").resolve())).underlying
      )
      otoRef.set(otoroshi.startAndStopOnShutdown())
      oto = otoroshi.env
      awaitCond("otoroshi")(
        Try(wsClient.url(s"http://127.0.0.1:$port/health").withRequestTimeout(1.second).get().futureValue.status == 200)
          .getOrElse(false)
      )
      backend = TargetService.full(None, "/", "application/json", _ => (200, "{}", List.empty)).await()
      store("client-cert-ca-a", orgA, caA)
      store("client-cert-ca-b", orgB, caB)
      store("client-cert-ca-shared", "*", sharedCa)
      val server   = Seq("any", "any-named", "any-of-b", "former-engine", "names", "names-named", "apikey", "apikey-named", "extractor")
        .foldLeft(builder("client-cert server", 2L))((b, name) => b.addSanDnsName(domain(name)))
        .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
        .addExtendedKeyUsageServerAuth()
        .buildIssuedBy(sharedCa)
      store("client-cert-server", "*", server, key = true)

      route("any", orgA, slot[NgHasClientCertValidator]())
      route("any-named", orgA, slot[NgHasClientCertValidator](named))
      route("any-of-b", orgB, slot[NgHasClientCertValidator]())
      route("former-engine", orgA, slot[AccessValidatorWrapper](Json.obj("plugin" -> NgPluginHelper.pluginId[HasClientCertValidator])))
      val names = Json.obj("mandatory" -> false, "regex_subject_dns" -> Json.arr(".*the-client.*"))
      route("names", orgA, slot[NgHasClientCertMatchingValidator](names))
      route("names-named", orgA, slot[NgHasClientCertMatchingValidator](names ++ named))
      route("apikey", orgA, slot[NgCertificateAsApikey](), slot[ApiPlanApikeyProbe](Json.obj("tag" -> "client-cert")))
      route("apikey-named", orgA, slot[NgCertificateAsApikey](named), slot[ApiPlanApikeyProbe](Json.obj("tag" -> "client-cert")))
      route("extractor", orgA, slot[NgClientCertApikeyExtractor]())

      updateTls(_.copy(clientAuth = ClientAuth.Want, strictBackendServerValidation = true, trustedCAsServer = Seq.empty))
      awaitCond("the routes and the certificates", 60.seconds)(
        call(domain("any"), Some(ofA)) == ok && call(domain("any-of-b"), Some(ofB)) == ok &&
        call(domain("extractor"), Some(ofA)) == ok
      )
    }
    "be signed by an authority its organization can read" in {
      answers("any") mustBe Seq(ok, ko, ok)
      answers("any-of-b") mustBe Seq(ko, ok, ok)
      answers("former-engine") mustBe Seq(ok, Some(400), ok)
      answers("names") mustBe Seq(ok, ko, ok)
      // the certificate is optional there
      call(domain("names"), None) mustBe ok
      answers("extractor") mustBe Seq(ok, Some(401), ok)
      // refused by the handshake
      call(domain("any"), Some(ofNobody)) mustBe None
    }
    "be signed by the authorities the plugin names" in {
      answers("any-named") mustBe Seq(ko, ok, ko)
      answers("names-named") mustBe Seq(ko, ok, ko)
    }
    "give an apikey per authority" in {
      def apikeyOf(name: String, bundle: X509Bundle): Option[String] = {
        ApiPlanApikeySeen.reset()
        call(domain(name), Some(bundle)) mustBe ok
        ApiPlanApikeySeen.get("client-cert")
      }
      val a      = apikeyOf("apikey", ofA)
      val shared = apikeyOf("apikey", ofShared)
      a.isDefined mustBe true
      shared.isDefined mustBe true
      a must not be shared
      apikeyOf("apikey", ofA) mustBe a
      // not a consumer of the route
      apikeyOf("apikey", ofB) mustBe None
      apikeyOf("apikey-named", ofA) mustBe None
      apikeyOf("apikey-named", ofB).isDefined mustBe true
      // the apikeys made without the issuer in their id are still used
      val subject = DN(ofA.getCertificate.getSubjectX500Principal.getName).stringify
      val known   = Base64.getEncoder.encodeToString(s"$subject-42".getBytes)
      oto.datastores.apiKeyDataStore
        .set(ApiKey(clientId = known, clientSecret = IdGenerator.token(16), clientName = known, authorizedEntities = Seq.empty))
        .futureValue
      awaitCond("the former apikey")(oto.proxyState.apikey(known).isDefined)
      apikeyOf("apikey", ofA) mustBe Some(known)
    }
    "be signed by the authorities of the instance, when an admin names them" in {
      updateTls(_.copy(trustedCAsServer = Seq("client-cert-ca-a", "client-cert-ca-b")))
      try {
        awaitCond("the named authorities")(call(domain("any"), Some(ofB)) == ok)
        answers("any").take(2) mustBe Seq(ok, ok)
        answers("any-named").take(2) mustBe Seq(ko, ok)
      } finally updateTls(_.copy(trustedCAsServer = Seq.empty))
      awaitCond("every authority again")(call(domain("any"), Some(ofB)) == ko)
    }
    "follow an authority that changes of organization" in {
      store("client-cert-ca-b", "*", caB)
      awaitCond("the shared authority")(answers("any") == Seq(ok, ok, ok))
      store("client-cert-ca-b", orgB, caB)
      awaitCond("the authority of its organization")(answers("any") == Seq(ok, ko, ok))
    }
    "be any of them when the handshake validates nothing" in {
      updateTls(_.copy(strictBackendServerValidation = false))
      awaitCond("the permissive mode")(call(domain("any"), Some(ofNobody)) == ok)
      answers("any") mustBe Seq(ok, ok, ok)
      // the named authorities do not depend on it
      answers("any-named") mustBe Seq(ko, ok, ko)
      call(domain("any-named"), Some(ofNobody)) mustBe ko
    }
    "shutdown" in {
      Try(backend.stop())
      Try(otoRef.get().stop())
    }
  }
}
