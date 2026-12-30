package functional

import com.typesafe.config.ConfigFactory
import org.apache.pekko.util.ByteString
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.x509.{Extension, Extensions}
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.cert.ocsp.{BasicOCSPResp, CertificateID, OCSPReqBuilder, OCSPResp, OCSPRespBuilder}
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import otoroshi.ssl.{Cert, FakeKeyStore, P12Helper}
import play.api.Configuration
import play.api.libs.ws.WSBodyWritables.given
import play.api.libs.ws.{WSAuthScheme, WSResponse}
import play.api.test.FakeRequest

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import scala.concurrent.duration.DurationInt

abstract class OcspSpecBase extends PluginsTestSpecBase {

  protected def serial(value: Int): BigInteger = BigInteger.valueOf(900000000L + value)

  // the responder fails on the requests about a certificate for now (see "[to fix #24]" in TlsKnownDefectsCertsSpec):
  // the answers it signs are the ones of the requests about none
  protected def request(serials: Seq[BigInteger] = Seq.empty, nonce: Option[String] = None): Array[Byte] = {
    val issuer  = new JcaX509CertificateHolder(env.proxyState.certificate(Cert.OtoroshiCA).get.certificate.get)
    val digests = new JcaDigestCalculatorProviderBuilder().build()
    val builder = new OCSPReqBuilder()
    serials.foreach(s => builder.addRequest(new CertificateID(digests.get(CertificateID.HASH_SHA1), issuer, s)))
    nonce.foreach { value =>
      val extension = new Extension(
        OCSPObjectIdentifiers.id_pkix_ocsp_nonce,
        false,
        new DEROctetString(value.getBytes(StandardCharsets.UTF_8))
      )
      builder.setRequestExtensions(new Extensions(extension))
    }
    builder.build().getEncoded
  }

  protected def ask(body: Array[Byte]): WSResponse = ws
    .url(s"http://127.0.0.1:$port/.well-known/otoroshi/security/ocsp")
    .withHttpHeaders("Host" -> "ocsp.oto.tools", "Content-Type" -> "application/ocsp-request")
    .post(ByteString(body))
    .futureValue

  protected def signed(resp: WSResponse): BasicOCSPResp = {
    resp.status mustBe 200
    val ocsp = new OCSPResp(resp.bodyAsBytes.toArray)
    ocsp.getStatus mustBe OCSPRespBuilder.SUCCESSFUL
    ocsp.getResponseObject.asInstanceOf[BasicOCSPResp]
  }

  protected def nonceOf(resp: BasicOCSPResp): Option[Extension] =
    Option(resp.getExtension(OCSPObjectIdentifiers.id_pkix_ocsp_nonce))
}

// the limits of the ocsp responder, and the import of a pkcs#12 file
// sbt "testOnly functional.PkiEndpointsSpec functional.OcspNonceSpec functional.OcspDisabledSpec"
class PkiEndpointsSpec extends OcspSpecBase {

  "The ocsp responder" should {

    "keep its answers for a while" in {
      val first = ask(request())
      signed(first)
      await(1100.millis) // the date of an answer is in seconds
      ask(request()).bodyAsBytes mustBe first.bodyAsBytes
      // a nonce does not ask for an answer of its own
      val other = ask(request(nonce = Some("a nonce")))
      other.bodyAsBytes mustBe first.bodyAsBytes
      nonceOf(signed(other)) mustBe None
      // and the answer is not the one of the requests about a certificate
      ask(request(Seq(serial(1)))).bodyAsBytes must not be first.bodyAsBytes
    }

    "refuse a request about too many certificates, or too big" in {
      def statusOf(resp: WSResponse): Int = new OCSPResp(resp.bodyAsBytes.toArray).getStatus
      statusOf(ask(request((1 to 10).map(serial)))) must not be OCSPRespBuilder.MALFORMED_REQUEST
      val refused                         = ask(request((1 to 11).map(serial)))
      refused.status mustBe 400
      statusOf(refused) mustBe OCSPRespBuilder.MALFORMED_REQUEST
      ask(Array.fill[Byte](17 * 1024)(1)).status mustBe 413
    }
  }

  "The import of a pkcs#12 file" should {

    val password = "p@ss & wörd#1"
    val encoded  = Base64.getEncoder.encodeToString(password.getBytes(StandardCharsets.UTF_8))

    lazy val file: ByteString = {
      val generated = FakeKeyStore.createSelfSignedCertificate("p12.oto.tools", 1.day, None, None)(using env)
      val store     = KeyStore.getInstance("pkcs12")
      store.load(null, null)
      store.setKeyEntry("p12", generated.keyPair.getPrivate, password.toCharArray, Array(generated.cert))
      val out       = new ByteArrayOutputStream()
      store.store(out, password.toCharArray)
      ByteString(out.toByteArray)
    }

    def importFile(headers: Seq[(String, String)], query: Seq[(String, String)] = Seq.empty): Int = ws
      .url(s"http://127.0.0.1:$port/api/pki/certs/_p12")
      .withHttpHeaders((Seq("Host" -> "otoroshi-api.oto.tools", "Content-Type" -> "application/x-pkcs12") ++ headers)*)
      .withQueryStringParameters(query*)
      .withAuth("admin-api-apikey-id", "admin-api-apikey-secret", WSAuthScheme.BASIC)
      .post(file)
      .futureValue
      .status

    "take the password from a header, or from the query string" in {
      importFile(Seq(P12Helper.PasswordHeader -> encoded)) mustBe 200
      importFile(Seq.empty, Seq("password" -> password)) mustBe 200
      importFile(Seq.empty) mustBe 400
      importFile(Seq(P12Helper.PasswordHeader -> "bm90IHRoaXMgb25l")) mustBe 400
      val imported = env.datastores.certificatesDataStore
        .findAll()
        .futureValue
        .filter(_.certificate.exists(_.getSubjectX500Principal.getName.contains("p12.oto.tools")))
      imported.size mustBe 2
      imported.foreach(_.delete().futureValue)
    }

    "read the header first" in {
      P12Helper.passwordOf(FakeRequest("POST", "/?password=a").withHeaders("Otoroshi-P12-Password" -> encoded)) mustBe password
      P12Helper.passwordOf(FakeRequest("POST", "/?password=a")) mustBe "a"
      P12Helper.passwordOf(FakeRequest("POST", "/")) mustBe ""
      P12Helper.passwordOf(FakeRequest("POST", "/").withHeaders("Otoroshi-P12-Password" -> "%%")) mustBe ""
    }
  }
}

class OcspNonceSpec extends OcspSpecBase {

  override def configurationSpec: Configuration = Configuration(ConfigFactory.parseString("app.ocsp.nonce = true").resolve())

  "The ocsp responder" should {
    "answer the nonce of the requests when it is set to" in {
      val first = signed(ask(request(nonce = Some("nonce 1"))))
      new String(nonceOf(first).get.getExtnValue.getOctets, StandardCharsets.UTF_8) must include("nonce 1")
      val other = signed(ask(request(nonce = Some("nonce 2"))))
      new String(nonceOf(other).get.getExtnValue.getOctets, StandardCharsets.UTF_8) must include("nonce 2")
      nonceOf(signed(ask(request()))) mustBe None
    }
  }
}

class OcspDisabledSpec extends OcspSpecBase {

  override def configurationSpec: Configuration = Configuration(ConfigFactory.parseString("app.ocsp.enabled = false").resolve())

  "The ocsp responder" should {
    "answer nothing when it is disabled" in {
      ask(request()).status mustBe 404
    }
  }
}
