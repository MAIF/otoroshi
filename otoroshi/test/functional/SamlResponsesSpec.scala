package functional

import org.opensaml.core.config.InitializationService
import org.opensaml.core.xml.XMLObject
import org.opensaml.core.xml.config.XMLObjectProviderRegistrySupport
import org.opensaml.saml.common.{SAMLVersion, SignableSAMLObject}
import org.opensaml.saml.saml2.core.*
import org.opensaml.saml.saml2.encryption.Encrypter
import org.opensaml.security.x509.BasicX509Credential
import org.opensaml.xmlsec.encryption.support.{DataEncryptionParameters, EncryptionConstants, KeyEncryptionParameters}
import org.opensaml.xmlsec.signature.Signature
import org.opensaml.xmlsec.signature.support.{SignatureConstants, Signer}
import org.w3c.dom.{Document, Element}
import otoroshi.auth.*
import otoroshi.ssl.FakeKeyStore
import play.api.Configuration

import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import javax.xml.namespace.QName

// what a saml auth module accepts from its identity provider: sbt "testOnly functional.SamlResponsesSpec"
class SamlResponsesSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val issuer      = "https://idp.oto.tools/metadata"
  private val assertionNs = "urn:oasis:names:tc:SAML:2.0:assertion"
  private val dsigNs      = "http://www.w3.org/2000/09/xmldsig#"

  private lazy val (certificate, keyPair) = FakeKeyStore.generateX509Certificate("idp.oto.tools")
  private lazy val provider               = new BasicX509Credential(certificate, keyPair.getPrivate)

  private def base64(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)

  private lazy val module: SamlAuthModuleConfig = {
    InitializationService.initialize()
    SAMLModule.defaultConfig.copy(issuer = issuer, validatingCertificates = List(base64(certificate.getEncoded)))
  }

  private lazy val decryptingModule: SamlAuthModuleConfig = module.copy(credentials =
    SAMLCredentials(
      signingKey = Credential(),
      encryptionKey = Credential(Some(base64(certificate.getEncoded)), Some(base64(keyPair.getPrivate.getEncoded)), None, false),
      signedDocuments = false,
      encryptedAssertions = true
    )
  )

  private def build[T <: XMLObject](qname: QName): T = SAMLModule.buildObject(qname).asInstanceOf[T]

  private def issuerElement: Issuer = {
    val element = build[Issuer](Issuer.DEFAULT_ELEMENT_NAME)
    element.setValue(issuer)
    element
  }

  private def signature(): Signature = {
    val signature = build[Signature](Signature.DEFAULT_ELEMENT_NAME)
    signature.setSigningCredential(provider)
    signature.setSignatureAlgorithm(SignatureConstants.ALGO_ID_SIGNATURE_RSA_SHA256)
    signature.setCanonicalizationAlgorithm(SignatureConstants.ALGO_ID_C14N_EXCL_OMIT_COMMENTS)
    signature
  }

  private def sign(element: SignableSAMLObject): Unit = {
    XMLObjectProviderRegistrySupport.getMarshallerFactory.getMarshaller(element).marshall(element)
    Signer.signObject(element.getSignature)
  }

  private def assertion(user: String): Assertion = {
    val nameId    = build[NameID](NameID.DEFAULT_ELEMENT_NAME)
    nameId.setValue(user)
    val subject   = build[Subject](Subject.DEFAULT_ELEMENT_NAME)
    subject.setNameID(nameId)
    val assertion = build[Assertion](Assertion.DEFAULT_ELEMENT_NAME)
    assertion.setID("assertion-1")
    assertion.setVersion(SAMLVersion.VERSION_20)
    assertion.setIssueInstant(Instant.now())
    assertion.setIssuer(issuerElement)
    assertion.setSubject(subject)
    assertion
  }

  private def response(user: String, signResponse: Boolean = true, signAssertion: Boolean = true, encrypt: Boolean = false): Document = {
    InitializationService.initialize()
    val code      = build[StatusCode](StatusCode.DEFAULT_ELEMENT_NAME)
    code.setValue(StatusCode.SUCCESS)
    val status    = build[Status](Status.DEFAULT_ELEMENT_NAME)
    status.setStatusCode(code)
    val response  = build[Response](Response.DEFAULT_ELEMENT_NAME)
    response.setID("response-1")
    response.setVersion(SAMLVersion.VERSION_20)
    response.setIssueInstant(Instant.now())
    response.setIssuer(issuerElement)
    response.setStatus(status)
    val content   = assertion(user)
    if (signAssertion) {
      content.setSignature(signature())
      sign(content)
    }
    if (encrypt) {
      val data = new DataEncryptionParameters()
      data.setAlgorithm(EncryptionConstants.ALGO_ID_BLOCKCIPHER_AES128)
      val key  = new KeyEncryptionParameters()
      key.setAlgorithm(EncryptionConstants.ALGO_ID_KEYTRANSPORT_RSAOAEP)
      key.setEncryptionCredential(new BasicX509Credential(certificate))
      val encrypter = new Encrypter(data, key)
      encrypter.setKeyPlacement(Encrypter.KeyPlacement.INLINE)
      response.getEncryptedAssertions.add(encrypter.encrypt(content))
    } else {
      response.getAssertions.add(content)
    }
    if (signResponse) {
      response.setSignature(signature())
      sign(response)
    } else {
      XMLObjectProviderRegistrySupport.getMarshallerFactory.getMarshaller(response).marshall(response)
    }
    parse(serialize(response.getDOM.getOwnerDocument))
  }

  private def serialize(document: Document): String = {
    val writer = new StringWriter()
    XMLHelper.writeNode(document.getDocumentElement, writer)
    writer.toString.replace("encoding=\"UTF-16\"", "encoding=\"UTF-8\"")
  }

  private def parse(xml: String): Document = SAMLModule.createDOMParser().parse(new java.io.StringReader(xml))

  // the user the module reads in a response, or why it refuses it
  private def login(document: Document, config: SamlAuthModuleConfig = module): Either[String, String] =
    SAMLModule
      .decodeAndValidateSamlResponse(env, config, base64(serialize(document).getBytes(StandardCharsets.UTF_8)), "", None, None)
      .map(_.get(0).getSubject.getNameID.getValue)

  private def children(element: Element, ns: String, name: String): Seq[Element] = {
    val nodes = element.getChildNodes
    (0 until nodes.getLength).map(nodes.item).collect {
      case e: Element if e.getNamespaceURI == ns && e.getLocalName == name => e
    }
  }

  private def copy(element: Element): Element = element.cloneNode(true).asInstanceOf[Element]

  // an element as it was when it was signed
  private def unsigned(element: Element): Element = {
    children(element, dsigNs, "Signature").foreach(element.removeChild)
    element
  }

  // the place of a response for what the specification does not know
  private def extensions(document: Document): Element = {
    val root      = document.getDocumentElement
    val container = document.createElementNS(root.getNamespaceURI, s"${root.getPrefix}:Extensions")
    root.insertBefore(container, root.getFirstChild.getNextSibling)
    container
  }

  // the response of the document in another one, that has its signature
  private def wrap(document: Document): Unit = {
    val signed = document.getDocumentElement
    val root   = copy(signed)
    root.setAttribute("ID", "response-2")
    rename(children(root, assertionNs, "Assertion").head, "assertion-2", "alice")
    document.replaceChild(root, signed)
    extensions(document).appendChild(unsigned(signed))
  }

  private def rename(assertion: Element, id: String, user: String): Element = {
    assertion.setAttribute("ID", id)
    assertion.getElementsByTagNameNS(assertionNs, "NameID").item(0).setTextContent(user)
    assertion
  }

  "a saml auth module" should {

    "accept what its provider signs" in {
      login(response("bob")) mustBe Right("bob")
      login(response("bob", signResponse = false), module.copy(validateSignature = false)) mustBe Right("bob")
      login(response("bob", signAssertion = false), module.copy(validateAssertions = false)) mustBe Right("bob")
    }

    "accept the encrypted assertions its provider signs" in {
      login(response("bob", encrypt = true), decryptingModule) mustBe Right("bob")
      login(response("bob", signResponse = false, encrypt = true), decryptingModule.copy(validateSignature = false)) mustBe Right("bob")
      login(response("bob", signAssertion = false, encrypt = true), decryptingModule.copy(validateAssertions = false)) mustBe Right("bob")
    }

    "still accept anything when nothing has to be signed" in {
      login(
        response("bob", signResponse = false, signAssertion = false),
        module.copy(validateSignature = false, validateAssertions = false)
      ) mustBe Right("bob")
    }

    "refuse what its provider did not sign" in {
      login(response("bob", signResponse = false)).left.toOption mustBe defined
      login(response("bob", signAssertion = false)).left.toOption mustBe defined
      val changed = response("bob")
      changed.getElementsByTagNameNS(assertionNs, "NameID").item(0).setTextContent("alice")
      login(changed).left.toOption mustBe defined
    }

    "refuse a signed assertion that is not the one of the response" in {
      val document = response("bob", signResponse = false)
      val signed   = children(document.getDocumentElement, assertionNs, "Assertion").head
      val other    = rename(copy(signed), "assertion-2", "alice")
      document.getDocumentElement.replaceChild(other, signed)
      extensions(document).appendChild(unsigned(signed))
      login(document, module.copy(validateSignature = false)).left.toOption mustBe defined
    }

    "refuse a signed response inside of another one" in {
      val document = response("bob", signAssertion = false)
      wrap(document)
      login(document, module.copy(validateAssertions = false)).left.toOption mustBe defined
    }

    "refuse a signed response and its signed assertion inside of another one" in {
      val document = response("bob")
      val alone    = unsigned(copy(children(document.getDocumentElement, assertionNs, "Assertion").head))
      wrap(document)
      children(document.getDocumentElement, document.getDocumentElement.getNamespaceURI, "Extensions").head.appendChild(alone)
      login(document).left.toOption mustBe defined
      login(document, module.copy(validateAssertions = false)).left.toOption mustBe defined
      login(document, module.copy(validateSignature = false)).left.toOption mustBe defined
    }

    "refuse a response with the same id twice" in {
      val document = response("bob", signResponse = false)
      document.getDocumentElement.setAttribute("ID", "assertion-1")
      login(document, module.copy(validateSignature = false)).left.toOption mustBe defined
    }

    "refuse a response with an assertion somewhere else" in {
      val document = response("bob", signResponse = false)
      val signed   = children(document.getDocumentElement, assertionNs, "Assertion").head
      extensions(document).appendChild(rename(copy(signed), "assertion-2", "alice"))
      login(document, module.copy(validateSignature = false)).left.toOption mustBe defined
    }
  }
}
