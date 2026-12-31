package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import com.typesafe.config.ConfigFactory
import org.apache.pekko.util.ByteString
import org.bouncycastle.asn1.x509.{Extension, Extensions, GeneralNames}
import org.bouncycastle.cert.jcajce.{JcaX509CertificateConverter, JcaX509CertificateHolder}
import org.bouncycastle.cert.ocsp.{BasicOCSPResp, CertificateID, OCSPReqBuilder, OCSPResp, RevokedStatus, UnknownStatus}
import org.bouncycastle.operator.jcajce.{JcaContentVerifierProviderBuilder, JcaDigestCalculatorProviderBuilder}
import otoroshi.api.Otoroshi
import otoroshi.env.Env
import otoroshi.plugins.jobs.kubernetes.{KubernetesCertSyncJob, KubernetesClient, KubernetesConfig}
import otoroshi.ssl.SSLImplicits.*
import otoroshi.ssl.pki.models.{GenCsrQuery, GenKeyPairQuery}
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider, FakeKeyStore}
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.*
import play.core.server.ServerConfig

import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, Executors}
import javax.net.ssl.{SNIHostName, SSLContext, SSLSocket, TrustManager, X509TrustManager}
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * Proofs, on a running instance, of the certificate model and lifecycle defects found by the TLS stack review of
 * 2026-12-04, still to fix: see manual/_doc-research/tls-stack-review-2026-12.md, the numbers of the tests are the
 * ones of the review (#8 renewal of CA-issued certificates, #9 a certificate with an empty chain freezes the TLS
 * contexts, #15 kubernetes cert sync flag, #23 negative serials after renewal, #24 OCSP responder).
 *
 * The OCSP responder does more than the review says: with the BouncyCastle of the classpath (1.85), it fails on every
 * request before reading it (`new Extensions` of no extension is rejected), so the answers the review describes
 * (revoked and signed by the root for the certificates of the intermediate CA, nothing for an unknown serial) are
 * hidden behind that failure. The #24 tests assert the correct answers, whatever the cause.
 *
 * Every `toFix` test asserts the correct behaviour, so it is reported pending while the defect is there (with the
 * failure message as the proof), and fails once the defect is fixed, to have its marker removed. The other tests are
 * controls: they check that the harness works, so that a pending test cannot come from a broken harness.
 *
 * The instance serves https (raw SSLSocket probes read the certificate served for an SNI), its default certificates
 * are the ones InitialCertsJob creates (root CA, intermediate CA, `*.oto.tools` wildcard, client certificate). The
 * kubernetes api is a fake one, answering the secrets endpoints the cert sync calls. The tests run in order and
 * share the instance: the ocsp tests come before the renewals of the default certificates, the kubernetes sync
 * (which reads the chain of every certificate) before the certificate with an empty chain.
 */
class TlsKnownDefectsCertsSpec extends OtoroshiSpec with ToFix {

  import TlsKnownDefectsCertsSpec.*

  private val otoRef      = new AtomicReference[Otoroshi]()
  private var otoEnv: Env = scala.compiletime.uninitialized
  private var kubeApi: FakeKubeApi = scala.compiletime.uninitialized

  private val testDomain = "tofix-certs.oto.tools"

  // the instance is started here rather than by startOtoroshi, the helpers poll its proxy state
  override def proxyStateEnv: Option[Env] = Option(otoEnv)

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
          |app.storage = "inmemory"
          |otoroshi.next.state-sync-interval = 1000
          |otoroshi.ssl.fromOutside.clientAuth = "None"
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  // -------------------------------------------------------------------------------------------------
  // startup and helpers
  // -------------------------------------------------------------------------------------------------

  private def startInstance(): Unit = {
    val otoroshi = Otoroshi(
      ServerConfig(
        address = "0.0.0.0",
        port = Some(port),
        sslPort = Some(httpsPort),
        rootDir = Files.createTempDirectory("otoroshi-tls-known-defects-certs").toFile
      ),
      getTestConfiguration(Configuration(ConfigFactory.parseString("").resolve())).underlying
    )
    otoRef.set(otoroshi.startAndStopOnShutdown())
    otoEnv = otoroshi.env
    awaitCond(60.seconds) {
      Try(
        wsClient.url(s"http://127.0.0.1:$port/health").withRequestTimeout(1.second).get().futureValue.status == 200
      ).getOrElse(false)
    }
  }

  /** for the setup: throws (a harness error, not a proof) when the condition is not met in time */
  private def awaitCond(timeout: FiniteDuration)(cond: => Boolean): Unit = {
    if (!waitFor(timeout)(cond)) throw new RuntimeException("condition not met within timeout")
  }

  /** for the observations: whether the condition was met in time */
  private def waitFor(timeout: FiniteDuration)(cond: => Boolean): Boolean = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) await(300.millis)
    cond
  }

  private def result[A](future: Future[A], timeout: FiniteDuration = 60.seconds): A = Await.result(future, timeout)

  private def certificate(id: String): Cert =
    result(otoEnv.datastores.certificatesDataStore.findById(id)(using otoEnv.otoroshiExecutionContext, otoEnv))
      .getOrElse(throw new IllegalStateException(s"harness: no certificate '$id'"))

  private def rootCa: X509Certificate         = certificate(Cert.OtoroshiCA).certificate.get
  private def intermediateCa: X509Certificate = certificate(Cert.OtoroshiIntermediateCA).certificate.get

  /** a certificate issued by the otoroshi intermediate CA the way the backoffice, autoCert and the pki api do */
  private def issueFromIntermediate(query: GenCsrQuery): Cert = {
    val ca = certificate(Cert.OtoroshiIntermediateCA)
    result(
      otoEnv.pki.genCert(query, ca.certificates.head, ca.certificates.tail, ca.cryptoKeyPair.getPrivate)(using
        otoEnv.otoroshiExecutionContext
      )
    ) match {
      case Left(err)   => throw new IllegalStateException(s"harness: cannot issue a certificate: $err")
      case Right(resp) => resp.toCert
    }
  }

  private def save(cert: Cert): Unit = result(cert.save()(using otoEnv.otoroshiExecutionContext, otoEnv))

  private def delete(ids: String*): Unit =
    result(otoEnv.datastores.certificatesDataStore.deleteByIds(ids)(using otoEnv.otoroshiExecutionContext, otoEnv))

  private def renew(cert: Cert): Either[String, Cert] =
    result(cert.renew()(using otoEnv, otoEnv.otoroshiExecutionContext, otoEnv.otoroshiMaterializer))

  /** what a renewal must keep of a certificate */
  private case class Issuance(
      subject: String,
      signedBy: String,
      sans: Set[String],
      usages: Set[String],
      keyAlgorithm: String
  )

  private def describe(cert: X509Certificate): Issuance = {
    val signers  = Seq("otoroshi-intermediate-ca" -> intermediateCa, "otoroshi-root-ca" -> rootCa, "itself" -> cert)
    val signedBy = signers
      .collectFirst { case (name, signer) if Try(cert.verify(signer.getPublicKey)).isSuccess => name }
      .getOrElse("unknown")
    // read with BouncyCastle: the pki writes an empty SAN extension for a certificate without hosts (the default
    // client certificate), the jdk 17 reads it as no name but recent jdks refuse to read it
    val sans     = Option(new JcaX509CertificateHolder(cert).getExtension(Extension.subjectAlternativeName))
      .map(ext => GeneralNames.getInstance(ext.getParsedValue).getNames.toSeq.map(_.getName.toString).toSet)
      .getOrElse(Set.empty[String])
    val usages   = Option(cert.getExtendedKeyUsage).map(_.asScala.map(ekuName).toSet).getOrElse(Set.empty)
    Issuance(cert.getSubjectX500Principal.getName, signedBy, sans, usages, cert.getPublicKey.getAlgorithm)
  }

  private def ekuName(oid: String): String = oid match {
    case "1.3.6.1.5.5.7.3.1" => "serverAuth"
    case "1.3.6.1.5.5.7.3.2" => "clientAuth"
    case "1.3.6.1.5.5.7.3.9" => "OCSPSigning"
    case other               => other
  }

  private def renewedIssuance(cert: Cert): Either[String, Issuance] =
    renew(cert).flatMap(_.certificate.map(describe).toRight("no certificate in the renewed chain"))

  /** issues certificates from the intermediate CA until one has a serial with the expected bit 63 */
  private def issueWithBit63(host: String, bit63: Boolean): Cert = {
    // one key pair for every attempt: only the serial number matters
    val keyPair = FakeKeyStore.createSelfSignedCertificate(host, 1.day, None, None)(using otoEnv).keyPair
    Iterator
      .continually(
        issueFromIntermediate(GenCsrQuery(hosts = Seq(host), name = Map("CN" -> host), existingKeyPair = Some(keyPair)))
      )
      .take(64)
      .find(_.certificate.get.getSerialNumber.testBit(63) == bit63)
      .getOrElse(throw new IllegalStateException("harness: no serial with the expected bit 63 in 64 attempts"))
      .copy(id = s"tofix-certs-${host.split('.').head}", name = host, caRef = Some(Cert.OtoroshiIntermediateCA))
  }

  // -------------------------------------------------------------------------------------------------
  // tls probe
  // -------------------------------------------------------------------------------------------------

  private def trustAllContext(): SSLContext = {
    val trustAll: Array[TrustManager] = Array(new X509TrustManager {
      def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def getAcceptedIssuers: Array[X509Certificate]                                = Array.empty
    })
    val ctx                           = SSLContext.getInstance("TLS")
    ctx.init(null, trustAll, new SecureRandom())
    ctx
  }

  /** the subject DN of the certificate served for an SNI on the https listener, None when the handshake fails */
  private def servedCertDn(sni: String): Option[String] = {
    val socket = trustAllContext().getSocketFactory.createSocket().asInstanceOf[SSLSocket]
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), 5000)
      socket.setSoTimeout(5000)
      socket.setEnabledProtocols(Array("TLSv1.2"))
      val params = socket.getSSLParameters
      params.setServerNames(java.util.List.of[javax.net.ssl.SNIServerName](new SNIHostName(sni)))
      socket.setSSLParameters(params)
      socket.startHandshake()
      Some(socket.getSession.getPeerCertificates()(0).asInstanceOf[X509Certificate].getSubjectX500Principal.getName)
    } catch {
      case _: Throwable => None
    } finally {
      Try(socket.close())
    }
  }

  private def serverCert(host: String): Cert =
    issueFromIntermediate(GenCsrQuery(hosts = Seq(host), name = Map("CN" -> host)))
      .copy(id = s"tofix-certs-${host.split('.').head}", name = host, description = host)

  // -------------------------------------------------------------------------------------------------
  // ocsp client
  // -------------------------------------------------------------------------------------------------

  /** what the ocsp responder answered for one certificate */
  private case class OcspAnswer(httpStatus: Int, responseStatus: Option[Int], certStatus: Option[String], signedBy: Option[String])

  private def askOcsp(issuer: X509Certificate, serial: BigInteger): OcspAnswer = {
    val digests  = new JcaDigestCalculatorProviderBuilder().build()
    val certId   = new CertificateID(digests.get(CertificateID.HASH_SHA1), new JcaX509CertificateHolder(issuer), serial)
    val request  = new OCSPReqBuilder().addRequest(certId).build()
    // the responder url written in the AIA extension of the certificates of the otoroshi pki
    val response = result(
      wsClient
        .url(s"http://127.0.0.1:$port/.well-known/otoroshi/ocsp")
        .withHttpHeaders("Host" -> "otoroshi-api.oto.tools", "Content-Type" -> "application/ocsp-request")
        .post(ByteString(request.getEncoded))
    )
    val ocsp     = Try(new OCSPResp(response.bodyAsBytes.toArray)).toOption
    val basic    = ocsp.flatMap(r => Option(r.getResponseObject)).collect { case b: BasicOCSPResp => b }
    val single   = basic.toSeq.flatMap(_.getResponses.toSeq).find(_.getCertID.getSerialNumber == serial)
    val status   = single.map(_.getCertStatus match {
      case null             => "good"
      case _: RevokedStatus => "revoked"
      case _: UnknownStatus => "unknown"
      case other            => other.getClass.getSimpleName
    })
    val signers  = Seq("otoroshi-intermediate-ca" -> intermediateCa, "otoroshi-root-ca" -> rootCa)
    def verifies(b: BasicOCSPResp, cert: X509Certificate): Boolean =
      Try(b.isSignatureValid(new JcaContentVerifierProviderBuilder().build(cert.getPublicKey))).getOrElse(false)
    val signedBy = basic.map { b =>
      signers
        .collectFirst { case (name, ca) if verifies(b, ca) => name }
        .orElse {
          // a delegated responder: a certificate of the response, issued by a CA, with the OCSPSigning usage
          b.getCerts.toSeq
            .map(h => new JcaX509CertificateConverter().getCertificate(h))
            .filter(c => verifies(b, c) && Option(c.getExtendedKeyUsage).exists(_.contains("1.3.6.1.5.5.7.3.9")))
            .flatMap(c => signers.collectFirst { case (name, ca) if Try(c.verify(ca.getPublicKey)).isSuccess => s"delegated by $name" })
            .headOption
        }
        .getOrElse("unknown")
    }
    OcspAnswer(response.status, ocsp.map(_.getStatus), status, signedBy)
  }

  // -------------------------------------------------------------------------------------------------
  // kubernetes
  // -------------------------------------------------------------------------------------------------

  private def kubeClient(): KubernetesClient = {
    val endpoint = s"http://127.0.0.1:${kubeApi.port}"
    // what KubernetesCrdsKindsFetchSpec does: every field that could point at a real cluster is overridden
    val config   = KubernetesConfig
      .theConfig(Json.obj("endpoint" -> endpoint, "token" -> "token"))(using otoEnv, otoEnv.otoroshiExecutionContext)
      .copy(
        endpoint = endpoint,
        token = Some("token"),
        userPassword = None,
        caCert = None,
        clientCert = None,
        clientCertKey = None,
        trust = false,
        namespaces = Seq("*"),
        labels = Map.empty,
        certsExportAuthorities = true
      )
    new KubernetesClient(config, otoEnv)
  }

  /** a tls secret created in kubernetes by someone else than otoroshi, to be imported */
  private def addTlsSecret(name: String): Unit = {
    val host = s"$name.$testDomain"
    val ca   = certificate(Cert.OtoroshiIntermediateCA)
    val resp = FakeKeyStore.createCertificateFromCA(host, 365.days, None, None, ca.certificates.head, ca.certificates.tail, ca.cryptoKeyPair)(
      using otoEnv
    )
    def b64(str: String): String = Base64.getEncoder.encodeToString(str.getBytes(StandardCharsets.UTF_8))
    kubeApi.put("tofix", name, Json.obj("tls.crt" -> b64(resp.cert.asPem), "tls.key" -> b64(resp.key.asPem)))
  }

  private def imported(name: String): Boolean =
    result(otoEnv.datastores.certificatesDataStore.findAll()(using otoEnv.otoroshiExecutionContext, otoEnv))
      .exists(_.entityMetadata.get("kubernetes-path").contains(s"tofix/$name"))

  private def runImport(client: KubernetesClient): Unit =
    result(KubernetesCertSyncJob.syncKubernetesSecretsToOtoroshiCerts(client, true)(using otoEnv, otoEnv.otoroshiExecutionContext))

  /** one run of the otoroshi to kubernetes sync, as the job runs it: the number of secrets it wrote */
  private def runPush(client: KubernetesClient): Int = {
    kubeApi.requests.clear()
    result(KubernetesCertSyncJob.syncOtoroshiCertToKubernetesSecrets(client, true)(using otoEnv, otoEnv.otoroshiExecutionContext))
    kubeApi.requests.asScala.count(r => r.startsWith("POST ") || r.startsWith("PUT "))
  }

  private def certificatesCount(): Int =
    result(otoEnv.datastores.certificatesDataStore.findAll()(using otoEnv.otoroshiExecutionContext, otoEnv)).size

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the certificates of a running instance" should {

    "warm up" in {
      startInstance()
      // InitialCertsJob creates the default certificates 5 seconds after the start
      awaitCond(90.seconds) {
        Seq(Cert.OtoroshiCA, Cert.OtoroshiIntermediateCA, Cert.OtoroshiWildcard, Cert.OtoroshiClient)
          .forall(id => otoEnv.proxyState.certificate(id).isDefined)
      }
      // the ocsp projection is filled by the tls contexts build that follows the proxy state sync
      awaitCond(60.seconds) {
        otoEnv.proxyState
          .certificate(Cert.OtoroshiWildcard)
          .flatMap(_.certificate)
          .exists(c => DynamicSSLEngineProvider._ocspProjectionCertificates.contains(c.getSerialNumber))
      }
      kubeApi = new FakeKubeApi()
    }

    "(control) issue the default wildcard and client certificates from the intermediate CA, without caRef" in {
      val wildcard = certificate(Cert.OtoroshiWildcard)
      val client   = certificate(Cert.OtoroshiClient)
      describe(wildcard.certificate.get).signedBy mustBe "otoroshi-intermediate-ca"
      describe(client.certificate.get).signedBy mustBe "otoroshi-intermediate-ca"
      describe(client.certificate.get).usages must contain("clientAuth")
      Seq(wildcard.caRef, client.caRef) mustBe Seq(None, None)
      Seq(wildcard.autoRenew, client.autoRenew) mustBe Seq(true, true)
    }

    // ------------------------------------------------------------------------------------------- #24

    "(control) the ocsp url of the otoroshi pki reaches the otoroshi responder" in {
      // whatever its status, the answer is an ocsp response, not a page of another handler
      val answer = askOcsp(rootCa, intermediateCa.getSerialNumber)
      withClue(s"$answer ") {
        answer.responseStatus mustBe defined
      }
    }

    // not in the review: the responder fails before reading the request, with the BouncyCastle on the classpath
    "[to fix #24] the ocsp responder answers GOOD, signed by the root CA, for the intermediate CA (a certificate of the root)" taggedAs ToFixTag in toFix(
      "tls-stack-review #24"
    ) {
      val answer  = askOcsp(rootCa, intermediateCa.getSerialNumber)
      // what OcspResponder.addResponse builds for every request: an Extensions without any extension
      val empty   = Try(new Extensions(Array.empty[Extension]))
      val bcJar   = Try(classOf[Extensions].getProtectionDomain.getCodeSource.getLocation.getPath.split('/').last)
      withClue(s"new Extensions(no extension): $empty (from ${bcJar.getOrElse("?")}), answer: ") {
        answer mustBe OcspAnswer(200, Some(0), Some("good"), Some("otoroshi-root-ca"))
      }
    }

    "[to fix #24] the ocsp responder answers GOOD, signed by the issuer, for a valid certificate of the intermediate CA" taggedAs ToFixTag in toFix(
      "tls-stack-review #24"
    ) {
      // the default wildcard: valid, issued by the intermediate CA, in the ocsp projection (checked by the warm up)
      val answer  = askOcsp(intermediateCa, certificate(Cert.OtoroshiWildcard).certificate.get.getSerialNumber)
      // the issuer the responder matches the requests against (OcspResponder.manageRequest)
      val matched = certificate(Cert.OtoroshiIntermediateCA).caFromChain.map(_.getSubjectX500Principal.getName)
      withClue(s"$answer, issuer the responder matches against: $matched ") {
        // RFC 6960: signed by the CA that issued the certificate, or by a responder that CA delegated
        (answer.certStatus, answer.signedBy.exists(s => s.endsWith("otoroshi-intermediate-ca"))) mustBe ((Some("good"), true))
      }
    }

    "[to fix #24] the ocsp responder answers a status for an unknown serial of each of its CAs" taggedAs ToFixTag in toFix(
      "tls-stack-review #24"
    ) {
      // no certificate has this serial: the answer can be unknown or revoked (extended revoke), not nothing
      val serial   = new BigInteger(64, new SecureRandom())
      val answers  = Map(
        "otoroshi-root-ca"         -> askOcsp(rootCa, serial),
        "otoroshi-intermediate-ca" -> askOcsp(intermediateCa, serial)
      )
      withClue(s"$answers ") {
        answers.filter(_._2.certStatus.isEmpty).keySet mustBe empty
      }
    }

    // ------------------------------------------------------------------------------------- #8 and #23

    "(control) renew a certificate that carries its caRef: same issuer, subject, SANs and usages, positive serial" in {
      // created the way FakeKeyStore.createCertificateFromCA does, which is what renew rebuilds from the domain
      val cert = issueWithBit63(s"renew-control.$testDomain", bit63 = false)
      try {
        val renewed = renew(cert)
        withClue(s"$renewed ") {
          renewed.flatMap(_.certificate.map(describe).toRight("no certificate")) mustBe Right(describe(cert.certificate.get))
          renewed.map(_.certificate.get.getSerialNumber.signum) mustBe Right(1)
        }
      } finally delete(cert.id)
    }

    "[to fix #8] renew the default wildcard and client certificates under the CA that issued them, as they were" taggedAs ToFixTag in toFix(
      "tls-stack-review #8"
    ) {
      // created by InitialCertsJob with autoRenew = true and no caRef: what the renewal job does once they come close
      // to their expiration
      val certs    = Seq(certificate(Cert.OtoroshiWildcard), certificate(Cert.OtoroshiClient))
      val before   = certs.map(c => c.id -> Right(describe(c.certificate.get))).toMap
      val after    = certs.map(c => c.id -> renewedIssuance(c)).toMap
      after mustBe before
    }

    "[to fix #8] renew a certificate issued from the backoffice under its CA, with its SANs and usages" taggedAs ToFixTag in toFix(
      "tls-stack-review #8"
    ) {
      // BackOfficeController.createCertificate: res.toCert.copy(client = client, autoRenew = true), then saved by the ui
      val hosts = Seq(s"api.$testDomain", s"admin.$testDomain")
      val cert  = issueFromIntermediate(
        GenCsrQuery(hosts = hosts, subject = Some(s"CN=api.$testDomain, OU=Otoroshi Test, O=Otoroshi"), client = true)
      ).copy(id = "tofix-certs-backoffice", name = "backoffice", client = true, autoRenew = true)
      save(cert)
      try {
        renewedIssuance(cert) mustBe Right(describe(cert.certificate.get))
      } finally delete(cert.id)
    }

    "[to fix #8] renew a certificate with an EC key" taggedAs ToFixTag in toFix("tls-stack-review #8") {
      val host = s"ec.$testDomain"
      // with its caRef, so that only the key algorithm is at stake
      val cert = issueFromIntermediate(
        GenCsrQuery(
          hosts = Seq(host),
          name = Map("CN" -> host),
          key = GenKeyPairQuery("ecdsa", 256),
          signatureAlg = "SHA256WithECDSA"
        )
      ).copy(id = "tofix-certs-ec", name = host, caRef = Some(Cert.OtoroshiIntermediateCA), autoRenew = true)
      val original = describe(cert.certificate.get)
      if (original.keyAlgorithm != "EC") throw new IllegalStateException(s"harness: not an EC certificate: $original")
      try {
        // the request renew builds with this key: signed with the default (RSA) signature algorithm
        val csr = result(
          otoEnv.pki.genCsr(GenCsrQuery(hosts = Seq(host), name = Map("CN" -> host), existingKeyPair = Some(cert.cryptoKeyPair)), None)(
            using otoEnv.otoroshiExecutionContext
          )
        )
        withClue(s"key: ${Try(cert.cryptoKeyPair.getPrivate.getAlgorithm)}, renewal csr: ${csr.map(_ => "built")} ") {
          renewedIssuance(cert) mustBe Right(original)
        }
      } finally delete(cert.id)
    }

    "[to fix #23] give a positive serial number to a renewed certificate whose serial does not fit a signed long" taggedAs ToFixTag in toFix(
      "tls-stack-review #23"
    ) {
      // otoroshi serials are 64 random bits: half of them have the bit 63 set
      val cert = issueWithBit63(s"renew-serial.$testDomain", bit63 = true)
      try {
        val renewed = renew(cert)
        withClue(s"serial before: ${cert.certificate.get.getSerialNumber}, after: ${renewed.map(_.certificate.get.getSerialNumber)} ") {
          renewed.map(_.certificate.get.getSerialNumber.signum) mustBe Right(1)
        }
      } finally delete(cert.id)
    }

    // ------------------------------------------------------------------------------------------- #15

    "(control) the kubernetes secrets import runs twice in a row" in {
      val client = kubeClient()
      addTlsSecret("imported-first")
      runImport(client)
      imported("imported-first") mustBe true
      addTlsSecret("imported-second")
      runImport(client)
      imported("imported-second") mustBe true
    }

    "(control) the first otoroshi to kubernetes sync pushes every certificate" in {
      val expected = certificatesCount()
      runPush(kubeClient()) mustBe expected
    }

    "[to fix #15] push the certificates again on the next sync, and keep importing the kubernetes secrets" taggedAs ToFixTag in toFix(
      "tls-stack-review #15"
    ) {
      val client   = kubeClient()
      val expected = certificatesCount()
      val pushed   = runPush(client)
      addTlsSecret("imported-after-sync")
      runImport(client)
      val observed = (pushed, imported("imported-after-sync"))
      withClue(s"(secrets written by the second sync, secret imported after it) for $expected certificates: ") {
        observed mustBe ((expected, true))
      }
    }

    // -------------------------------------------------------------------------------------------- #9

    "(control) a server certificate saved at runtime is served for its domain" in {
      val host = s"before.$testDomain"
      servedCertDn(host) mustBe None
      save(serverCert(host))
      withClue(s"served for $host: ") {
        waitFor(30.seconds)(servedCertDn(host).exists(_.contains(host))) mustBe true
      }
    }

    "[to fix #9] serve a certificate saved after a certificate with an empty chain was stored" taggedAs ToFixTag in toFix(
      "tls-stack-review #9"
    ) {
      // the template of the generic api holds no chain, and the api accepts it as is
      val brokenId           = "tofix-certs-empty-chain"
      val (template, status) = result(otoroshiApiCall("GET", "/apis/pki.otoroshi.io/v1/certificates/_template", customPort = Some(port)))
      if (status != 200) throw new IllegalStateException(s"harness: no certificate template: $status $template")
      val (created, createdStatus) = result(
        otoroshiApiCall(
          "POST",
          "/apis/pki.otoroshi.io/v1/certificates",
          Some(template.as[JsObject] ++ Json.obj("id" -> brokenId, "name" -> "empty chain", "chain" -> "")),
          customPort = Some(port)
        )
      )
      if (createdStatus != 200 && createdStatus != 201)
        throw new IllegalStateException(s"harness: the empty chain certificate was refused: $createdStatus $created")
      val host = s"after.$testDomain"
      try {
        awaitCond(30.seconds)(otoEnv.proxyState.certificate(brokenId).isDefined)
        await(3.seconds) // a rebuild started before it landed has finished
        val contextBefore = DynamicSSLEngineProvider.currentServer
        if (servedCertDn(host).isDefined) throw new IllegalStateException(s"harness: $host served before its certificate exists")
        save(serverCert(host))
        val served  = waitFor(30.seconds)(servedCertDn(host).exists(_.contains(host)))
        val rebuilt = DynamicSSLEngineProvider.currentServer ne contextBefore
        // the health only tells whether the first build happened
        val health  = result(wsClient.url(s"http://127.0.0.1:$port/health").get())
        val certs   = Try((health.json \ "certificates" \ "status").as[String]).getOrElse("?")
        withClue(s"tls contexts rebuilt since the empty chain was stored: $rebuilt, health: ${health.status} (certificates $certs), served for $host: ") {
          served mustBe true
        }
      } finally {
        result(otoroshiApiCall("DELETE", s"/apis/pki.otoroshi.io/v1/certificates/$brokenId", customPort = Some(port)))
      }
    }

    "shutdown" in {
      // the cert sync flag is global and #15 leaves it taken: release it the way a stopped job does (no api call),
      // for what runs next in this jvm
      Option(kubeApi).foreach { _ =>
        Try(result(KubernetesCertSyncJob.syncKubernetesSecretsToOtoroshiCerts(kubeClient(), false)(using otoEnv, otoEnv.otoroshiExecutionContext)))
      }
      Option(kubeApi).foreach(_.stop())
      Option(otoRef.get()).foreach(_.stop())
    }
  }
}

object TlsKnownDefectsCertsSpec {

  /** a fake kubernetes api server: the secrets endpoints the cert sync calls, every request recorded */
  final class FakeKubeApi {

    val requests = new ConcurrentLinkedQueue[String]()

    private val secrets = new ConcurrentHashMap[String, JsObject]()
    private val server  = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", (exchange: HttpExchange) => handle(exchange))
    server.setExecutor(Executors.newFixedThreadPool(4))
    server.start()

    def port: Int    = server.getAddress.getPort
    def stop(): Unit = server.stop(0)

    def put(namespace: String, name: String, data: JsObject, annotations: Map[String, String] = Map.empty): JsObject =
      store(namespace, name, Json.obj("type" -> "kubernetes.io/tls", "data" -> data, "metadata" -> Json.obj("annotations" -> annotations)))

    private def store(namespace: String, name: String, secret: JsObject): JsObject = {
      val stored = secret.deepMerge(
        Json.obj(
          "apiVersion" -> "v1",
          "kind"       -> "Secret",
          "metadata"   -> Json.obj("name" -> name, "namespace" -> namespace, "uid" -> s"$namespace-$name")
        )
      )
      secrets.put(s"$namespace/$name", stored)
      stored
    }

    private def list(namespace: Option[String]): JsObject =
      Json.obj(
        "apiVersion" -> "v1",
        "kind"       -> "SecretList",
        "items"      -> JsArray(secrets.values().asScala.toSeq.filter(s => namespace.forall(ns => (s \ "metadata" \ "namespace").asOpt[String].contains(ns))))
      )

    private def handle(exchange: HttpExchange): Unit = {
      val method             = exchange.getRequestMethod
      val path               = exchange.getRequestURI.getPath
      requests.add(s"$method $path")
      val body               = Try(Json.parse(exchange.getRequestBody.readAllBytes()).as[JsObject]).getOrElse(Json.obj())
      val (status, response) = (method, path.stripPrefix("/").split("/").toSeq) match {
        case ("GET", Seq("api", "v1", "secrets"))                             => (200, list(None))
        case ("GET", Seq("api", "v1", "namespaces", ns, "secrets"))           => (200, list(Some(ns)))
        case ("POST", Seq("api", "v1", "namespaces", ns, "secrets"))          =>
          (201, store(ns, (body \ "metadata" \ "name").asOpt[String].getOrElse("unnamed"), body))
        case ("PUT", Seq("api", "v1", "namespaces", ns, "secrets", name))     => (200, store(ns, name, body))
        case ("DELETE", Seq("api", "v1", "namespaces", ns, "secrets", name))  =>
          secrets.remove(s"$ns/$name")
          (200, Json.obj("kind" -> "Status", "status" -> "Success"))
        case _                                                                => (404, Json.obj("kind" -> "Status", "code" -> 404))
      }
      val bytes              = Json.stringify(response).getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(status, bytes.length.toLong)
      exchange.getResponseBody.write(bytes)
      exchange.close()
    }
  }
}
