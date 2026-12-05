package functional

import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.netty.TlsVersion
import otoroshi.security.IdGenerator
import otoroshi.ssl.pki.BouncyCastlePki
import otoroshi.ssl.pki.models.GenCsrQuery
import otoroshi.ssl.{Cert, DynamicKeyManager, DynamicSSLEngineProvider}

import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.net.ssl.*
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Success, Try}

/**
 * Pure proofs (no otoroshi instance) of defects found by the TLS stack review of 2026-12-04, still to fix: see
 * manual/_doc-research/tls-stack-review-2026-12.md, the numbers of the tests are the ones of the review.
 *
 * Every `toFix` test asserts the correct behaviour, so it is reported pending while the defect is there (with the
 * failure message as the proof), and fails once the defect is fixed, to have its marker removed. The other tests are
 * controls: they check that the harness works, so that a pending test cannot come from a broken harness.
 *
 * The handshakes run in memory between two SSLEngines: otoroshi uses engines (pekko http, netty, AHC), and the key
 * manager callbacks of the engines (`chooseEngineClientAlias`) are not the ones of the sockets.
 */
class TlsKnownDefectsUnitSpec extends AnyWordSpec with Matchers with ToFix {

  // -------------------------------------------------------------------------------------------------
  // certificates (netty pkitesting: real certificates, no otoroshi env needed)
  // -------------------------------------------------------------------------------------------------

  private def builder(days: Long = 365): CertificateBuilder =
    new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(days, ChronoUnit.DAYS))

  private lazy val clientCa: X509Bundle = builder()
    .subject("CN=ToFix Client CA, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private lazy val serverCa: X509Bundle = builder()
    .subject("CN=ToFix Server CA, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private lazy val serverBundle: X509Bundle = builder()
    .subject("CN=localhost, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .addSanDnsName("localhost")
    .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
    .addExtendedKeyUsageServerAuth()
    .buildIssuedBy(serverCa)

  private def clientBundle(cn: String, algorithm: Algorithm): X509Bundle =
    builder()
      .subject(s"CN=$cn, O=Otoroshi Test")
      .algorithm(algorithm)
      .setKeyUsage(true, KeyUsage.digitalSignature)
      .addExtendedKeyUsageClientAuth()
      .buildIssuedBy(clientCa)

  /** an otoroshi certificate holding the leaf only (no CA in the chain), like many imported client certificates */
  private def leafOnly(bundle: X509Bundle, name: String): Cert =
    Cert(name, bundle.getCertificatePEM, bundle.getPrivateKeyPEM).copy(id = name, client = true)

  private def serverCert(host: String, days: Long = 365): Cert = {
    val bundle = builder(days)
      .subject(s"CN=$host, O=Otoroshi Test")
      .algorithm(Algorithm.rsa2048)
      .addSanDnsName(host)
      .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
      .addExtendedKeyUsageServerAuth()
      .buildIssuedBy(clientCa)
    Cert(host, bundle.getCertificatePEM, bundle.getPrivateKeyPEM).copy(id = s"$host-$days")
  }

  // -------------------------------------------------------------------------------------------------
  // in memory handshake: a jdk server requiring a client certificate, an otoroshi client key manager
  // -------------------------------------------------------------------------------------------------

  private def emptyKeyManager: X509KeyManager = {
    val ks = KeyStore.getInstance("JKS")
    ks.load(null, null)
    val kmf = KeyManagerFactory.getInstance("SunX509")
    kmf.init(ks, Array.emptyCharArray)
    kmf.getKeyManagers.head.asInstanceOf[X509KeyManager]
  }

  /** the client key manager of a target tls config, as `setupSslContextFor(..., client = true)` builds it */
  private def otoroshiClientEngine(certs: Seq[Cert]): SSLEngine = {
    val km  = new DynamicKeyManager(() => certs, true, emptyKeyManager, null)
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(Array[KeyManager](km), serverCa.toTrustManagerFactory().getTrustManagers, null)
    val engine = ctx.createSSLEngine("localhost", 443)
    engine.setUseClientMode(true)
    engine
  }

  /** a backend requiring a client certificate signed by the client CA (named in its certificate request) */
  private def backendEngine(protocol: String): SSLEngine = {
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(
      serverBundle.toKeyManagerFactory().getKeyManagers,
      clientCa.toTrustManagerFactory().getTrustManagers,
      null
    )
    val engine = ctx.createSSLEngine()
    engine.setUseClientMode(false)
    engine.setNeedClientAuth(true)
    engine.setEnabledProtocols(Array(protocol))
    engine
  }

  private def runTasks(engine: SSLEngine): Unit = {
    var task = engine.getDelegatedTask
    while (task != null) {
      task.run()
      task = engine.getDelegatedTask
    }
  }

  private def handshake(client: SSLEngine, server: SSLEngine): Unit = {
    val packet = math.max(client.getSession.getPacketBufferSize, server.getSession.getPacketBufferSize)
    val app    = math.max(client.getSession.getApplicationBufferSize, server.getSession.getApplicationBufferSize)
    val cToS   = ByteBuffer.allocate(packet * 4)
    val sToC   = ByteBuffer.allocate(packet * 4)
    val cIn    = ByteBuffer.allocate(app * 4)
    val sIn    = ByteBuffer.allocate(app * 4)
    val empty  = ByteBuffer.allocate(0)
    def done(e: SSLEngine): Boolean = e.getHandshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
    client.beginHandshake()
    server.beginHandshake()
    var rounds = 0
    while ((!done(client) || !done(server)) && rounds < 200) {
      rounds += 1
      client.wrap(empty, cToS)
      runTasks(client)
      server.wrap(empty, sToC)
      runTasks(server)
      cToS.flip()
      server.unwrap(cToS, sIn)
      cToS.compact()
      runTasks(server)
      sToC.flip()
      client.unwrap(sToC, cIn)
      sToC.compact()
      runTasks(client)
    }
    if (rounds >= 200) throw new IllegalStateException("the handshake did not finish")
  }

  /** the subject of the client certificate the backend received, or the handshake failure */
  private def presentedClient(certs: Seq[Cert], protocol: String): Try[String] = Try {
    val client = otoroshiClientEngine(certs)
    val server = backendEngine(protocol)
    handshake(client, server)
    server.getSession.getPeerCertificates.head.asInstanceOf[X509Certificate].getSubjectX500Principal.getName
  }

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the outbound client key manager" should {

    "(control) present an RSA client certificate to a backend requiring one, TLS 1.2 and 1.3" in {
      val cert = leafOnly(clientBundle("tofix-rsa-client", Algorithm.rsa2048), "tofix-rsa-client")
      Seq("TLSv1.2", "TLSv1.3").foreach { protocol =>
        val presented = presentedClient(Seq(cert), protocol)
        withClue(s"[$protocol] $presented ") {
          presented.map(_.contains("tofix-rsa-client")) mustBe Success(true)
        }
      }
    }

    "[to fix #7] present an EC client certificate (the BC key algorithm is ECDSA, the JDK asks for EC)" taggedAs ToFixTag in toFix(
      "tls-stack-review #7"
    ) {
      val cert = leafOnly(clientBundle("tofix-ec-client", Algorithm.ecp256), "tofix-ec-client")
      withClue(s"private key algorithm: ${Try(cert.cryptoKeyPair.getPrivate.getAlgorithm)} ") {
        Seq("TLSv1.2", "TLSv1.3").foreach { protocol =>
          val presented = presentedClient(Seq(cert), protocol)
          withClue(s"[$protocol] $presented ") {
            presented.map(_.contains("tofix-ec-client")) mustBe Success(true)
          }
        }
      }
    }

    "[to fix #16] present one of two leaf-only client certificates when the backend names their CA" taggedAs ToFixTag in toFix(
      "tls-stack-review #16"
    ) {
      // a rotation: two client certificates of the same CA, their chains hold the leaf only. TLS 1.2 always carries
      // the CA names of the backend in its certificate request
      val first     = leafOnly(clientBundle("tofix-rotation-1", Algorithm.rsa2048), "tofix-rotation-1")
      val second    = leafOnly(clientBundle("tofix-rotation-2", Algorithm.rsa2048), "tofix-rotation-2")
      val presented = presentedClient(Seq(first, second), "TLSv1.2")
      withClue(s"$presented ") {
        presented.map(_.contains("tofix-rotation")) mustBe Success(true)
      }
    }
  }

  "the server certificate index" should {

    "[to fix #9] skip a certificate whose chain cannot be read instead of failing for every certificate" taggedAs ToFixTag in toFix(
      "tls-stack-review #9"
    ) {
      val good       = serverCert("tofix-good.oto.tools")
      // what the generic api accepts from the template: a certificate entity without any certificate in its chain
      val unreadable = good.copy(id = "tofix-unreadable", chain = "")
      val built      = Try(new DynamicKeyManager(() => Seq(good, unreadable), false, emptyKeyManager, null))
      withClue(s"$built ") {
        built.isSuccess mustBe true
      }
      DynamicKeyManager.validCertificates(Seq(good, unreadable)).map(_.id) mustBe Seq(good.id)
    }

    "[to fix #10] serve the certificate that expires last for an exact domain, like for a wildcard" taggedAs ToFixTag in toFix(
      "tls-stack-review #10"
    ) {
      // after a renewal: the "[UNTIL EXPIRATION]" copy of the old certificate is still valid, and expires first
      val renewed  = serverCert("tofix-renewed.oto.tools", days = 300)
      val archived = serverCert("tofix-renewed.oto.tools", days = 30)
      val (_, byDomain) = DynamicKeyManager.validCertificatesByDomains(Seq(renewed, archived))
      byDomain.get("tofix-renewed.oto.tools").map(_.id) mustBe Some(renewed.id)
    }

    "[to fix #11] leave out a certificate without private key, which cannot be served" taggedAs ToFixTag in toFix(
      "tls-stack-review #11"
    ) {
      // a partner certificate imported to trust it: chain only
      val bundle  = clientBundle("tofix-partner.oto.tools", Algorithm.rsa2048)
      val partner = Cert("tofix-partner", bundle.getCertificatePEM, "").copy(id = "tofix-partner")
      withClue(s"its key pair: ${Try(partner.cryptoKeyPair)} ") {
        DynamicKeyManager.validCertificates(Seq(partner)).map(_.id) mustBe empty
      }
    }

    "[to fix #17] match the SNI against the certificate names without regard to case" taggedAs ToFixTag in toFix(
      "tls-stack-review #17"
    ) {
      // the JDK keeps the case of the SNI sent by the client (java or go clients given a mixed case url)
      val cert = serverCert("tofix-api.oto.tools")
      new SNIHostName("TOFIX-Api.Oto.Tools").getAsciiName mustBe "TOFIX-Api.Oto.Tools"
      cert.matchesDomain("TOFIX-Api.Oto.Tools") mustBe true
      val (_, byDomain) = DynamicKeyManager.validCertificatesByDomains(Seq(cert))
      byDomain.get("TOFIX-Api.Oto.Tools").map(_.id) mustBe Some(cert.id)
    }
  }

  "the certificate parsing" should {

    "[to fix #26] read every certificate of a chain whose PEM lines end with spaces" taggedAs ToFixTag in toFix(
      "tls-stack-review #26"
    ) {
      val leaf  = clientBundle("tofix-pem-leaf", Algorithm.rsa2048)
      // the intermediate pasted with trailing spaces, which the MIME decoder ignores
      val ca    = clientCa.getCertificatePEM.linesIterator.map(_ + "  ").mkString("\n")
      val chain = leaf.getCertificatePEM + "\n" + ca + "\n"
      DynamicSSLEngineProvider.readCertificateChain("tofix-pem", chain, false).size mustBe 2
    }

    "(control) read a chain of two clean PEM blocks" in {
      val leaf  = clientBundle("tofix-pem-clean", Algorithm.rsa2048)
      val chain = leaf.getCertificatePEM + "\n" + clientCa.getCertificatePEM + "\n"
      DynamicSSLEngineProvider.readCertificateChain("tofix-pem-clean", chain, false).size mustBe 2
    }
  }

  "the pki" should {

    "[to fix #25] write an IP host as an iPAddress SAN" taggedAs ToFixTag in toFix("tls-stack-review #25") {
      // env is only read when includeAIA is set
      val pki  = new BouncyCastlePki(new IdGenerator(0L), null)
      val resp = Await.result(
        pki.genSelfSignedCert(GenCsrQuery(hosts = Seq("192.168.1.10"), name = Map("CN" -> "192.168.1.10"))),
        30.seconds
      )
      val cert = resp.toOption.get.cert
      // type 7 is iPAddress, 2 is dNSName (RFC 5280): the JDK and go only match an ip against type 7
      val sans = cert.getSubjectAlternativeNames.asScala.toSeq.map(l => (l.get(0).asInstanceOf[Integer].intValue(), l.get(1)))
      sans must contain((7, "192.168.1.10"))
    }
  }

  "the tls version of a netty connection" should {

    "[to fix #28] be read for TLS 1.2" taggedAs ToFixTag in toFix("tls-stack-review #28") {
      TlsVersion.parseSafe("TLSv1.2") mustBe Some(TlsVersion.TLS_1_2)
    }

    "[to fix #13] not throw on the null protocol of a session still in early data (0-RTT)" taggedAs ToFixTag in toFix(
      "tls-stack-review #13"
    ) {
      // the http3 access log reads the protocol of the session before the handshake is finished
      // (http3.scala: session.map(_.getProtocol).flatMap(TlsVersion.parseSafe)), null during early data
      val parsed = Try(TlsVersion.parseSafe(null))
      withClue(s"$parsed ") {
        parsed.isSuccess mustBe true
      }
    }

    "(control) read TLS 1.3" in {
      TlsVersion.parseSafe("TLSv1.3") mustBe Some(TlsVersion.TLS_1_3)
    }
  }
}
