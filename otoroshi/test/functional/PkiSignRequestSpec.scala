package functional

import org.bouncycastle.asn1.{ASN1ObjectIdentifier, DERNull}
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.*
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme
import play.api.libs.ws.WSBodyWritables.given

import java.security.cert.X509Certificate
import java.security.{KeyPair, KeyPairGenerator}
import java.util.Base64
import scala.jdk.CollectionConverters.*

// the certificate requests signed by the admin api: sbt "testOnly functional.PkiSignRequestSpec"
class PkiSignRequestSpec extends PluginsTestSpecBase {

  private def keyPair(): KeyPair = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    generator.generateKeyPair()
  }

  private def pem(bytes: Array[Byte]): String =
    s"-----BEGIN CERTIFICATE REQUEST-----\n${Base64.getMimeEncoder(64, "\n".getBytes).encodeToString(bytes)}\n-----END CERTIFICATE REQUEST-----\n"

  private def request(keys: KeyPair, signedBy: KeyPair)(extensions: ExtensionsGenerator => Unit): String = {
    val generator = new ExtensionsGenerator()
    extensions(generator)
    val builder   = new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=somebody.oto.tools"), keys.getPublic)
    if (!generator.isEmpty) builder.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, generator.generate())
    pem(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(signedBy.getPrivate)).getEncoded)
  }

  private def request(extensions: ExtensionsGenerator => Unit): String = {
    val keys = keyPair()
    request(keys, keys)(extensions)
  }

  private def sign(csr: String): (Int, JsValue) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port/api/pki/cas/${Cert.OtoroshiIntermediateCA}/certs/_sign")
      .withHttpHeaders("Host" -> "otoroshi-api.oto.tools", "Content-Type" -> "application/x-pem-file")
      .withAuth("admin-api-apikey-id", "admin-api-apikey-secret", WSAuthScheme.BASIC)
      .post(csr)
      .futureValue
    (resp.status, resp.json)
  }

  private def signed(csr: String): X509Certificate = {
    val (status, body) = sign(csr)
    withClue(body)(status mustBe 200)
    DynamicSSLEngineProvider.readCertificateChain("signed", (body \ "cert").as[String]).head
  }

  private def refused(csr: String): String = {
    val (status, body) = sign(csr)
    withClue(body)(status mustBe 400)
    (body \ "error").as[String]
  }

  private val names = new GeneralNames(
    Array(new GeneralName(GeneralName.dNSName, "a.oto.tools"), new GeneralName(GeneralName.dNSName, "b.oto.tools"))
  )

  "the signature of a certificate request" should {
    "keep its names and its usages" in {
      waitFor(env.proxyState.certificate(Cert.OtoroshiIntermediateCA).isDefined)
      val cert = signed(request { extensions =>
        extensions.addExtension(Extension.subjectAlternativeName, false, names)
        extensions.addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
        extensions.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment))
        extensions.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
      })
      val ca   = env.proxyState.certificate(Cert.OtoroshiIntermediateCA).get.certificate.get
      cert.verify(ca.getPublicKey)
      cert.getSubjectX500Principal.getName mustBe "CN=somebody.oto.tools"
      cert.getSubjectAlternativeNames.asScala.map(_.get(1).toString).toSeq mustBe Seq("a.oto.tools", "b.oto.tools")
      cert.getBasicConstraints mustBe -1
      cert.getCriticalExtensionOIDs must contain(Extension.basicConstraints.getId)
      cert.getKeyUsage.zipWithIndex.collect { case (true, idx) => idx }.toSeq mustBe Seq(0, 2)
      cert.getExtendedKeyUsage.asScala.toSeq mustBe Seq(KeyPurposeId.id_kp_serverAuth.getId)
    }
    "accept a request without extension, and the ones of otoroshi" in {
      signed(request(_ => ())).getBasicConstraints mustBe -1
      val (csr, status) = otoroshiApiCall(
        "POST",
        "/api/pki/csrs",
        Some(
          Json.obj(
            "hosts"   -> Json.arr("mine.oto.tools"),
            "key"     -> Json.obj("algo" -> "rsa", "size" -> 2048),
            "subject" -> "CN=mine.oto.tools"
          )
        )
      ).futureValue
      withClue(csr)(status mustBe 200)
      signed((csr \ "csr").as[String]).getSubjectAlternativeNames.asScala.map(_.get(1).toString).toSeq mustBe
        Seq("mine.oto.tools")
    }
    "write the key identifiers itself" in {
      val other = keyPair()
      val utils = new JcaX509ExtensionUtils()
      val keys  = keyPair()
      val cert  = signed(request(keys, keys) { extensions =>
        extensions.addExtension(Extension.subjectKeyIdentifier, false, utils.createSubjectKeyIdentifier(other.getPublic))
      })
      JcaX509ExtensionUtils.parseExtensionValue(cert.getExtensionValue(Extension.subjectKeyIdentifier.getId)) mustBe
        utils.createSubjectKeyIdentifier(keys.getPublic).toASN1Primitive
    }
    "be refused to a request that is not signed with its own key" in {
      refused(request(keyPair(), keyPair())(_ => ())) must include("signature")
    }
    "be refused to a request for an authority, or for something else" in {
      refused(request { extensions =>
        extensions.addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
      }) must include("certificate authority")
      Seq(KeyUsage.keyCertSign, KeyUsage.cRLSign, KeyUsage.digitalSignature | KeyUsage.keyCertSign).foreach { usage =>
        refused(request { extensions =>
          extensions.addExtension(Extension.keyUsage, true, new KeyUsage(usage))
        }) must include("key usage")
      }
      refused(request { extensions =>
        extensions.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_OCSPSigning))
      }) must include("OCSPSigning")
      refused(request { extensions =>
        extensions.addExtension(new ASN1ObjectIdentifier("1.2.3.4.5"), false, DERNull.INSTANCE)
      }) must include("1.2.3.4.5")
    }
  }

  private def waitFor(condition: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 60000L
    while (!condition && System.currentTimeMillis() < deadline) Thread.sleep(250)
    condition mustBe true
  }
}
