package otoroshi.auth

import org.opensaml.saml.common.SignableSAMLObject
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.core.{
  LogoutRequest,
  RequestAbstractType,
  Response,
  StatusCode,
  StatusResponseType,
  SubjectConfirmation
}
import org.opensaml.saml.security.impl.SAMLSignatureProfileValidator
import org.opensaml.xmlsec.signature.Signature
import org.opensaml.xmlsec.signature.support.SignatureValidator
import org.w3c.dom.Element
import play.api.Logger

import java.net.URI
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

object ValidatorUtils {

  import org.opensaml.security.credential.Credential

  lazy val logger: Logger = Logger("otoroshi-saml-validator-utils")

  private val signatureProfile = new SAMLSignatureProfileValidator()

  def validate(
      response: Response,
      responseIssuer: String,
      credentials: List[Credential],
      validateAssertions: Boolean
  ): Either[String, Unit] =
    validateResponse(response, responseIssuer) match {
      case Left(value) => Left(value)
      case Right(_)    => validateAssertion(response, responseIssuer, credentials, validateAssertions)
    }

  // the response as it was received: once its assertions are decrypted, it is not the document that was signed anymore
  def validateDocument(
      response: Response,
      credentials: List[Credential],
      validateSign: Boolean,
      validateAssertions: Boolean
  ): Either[String, Unit] = {
    val structure = if (validateSign || validateAssertions) validateStructure(response.getDOM) else Right(())
    structure match {
      case Left(value) => Left(value)
      case Right(_)    => validateSignature(response, credentials, validateSign)
    }
  }

  // an id names one element, and the assertions are the ones of the response
  private def validateStructure(response: Element): Either[String, Unit] = {
    val elements   = elementsOf(response)
    val ids        = elements.flatMap(e => Seq("ID", "Id").filter(name => e.hasAttribute(name)).map(name => e.getAttribute(name)))
    val assertions = elements.filter { e =>
      e.getNamespaceURI == SAMLConstants.SAML20_NS && (e.getLocalName == "Assertion" || e.getLocalName == "EncryptedAssertion")
    }
    if (ids.distinct.size != ids.size) Left("The response has several elements with the same id")
    else if (assertions.exists(a => !a.getParentNode.isSameNode(response))) Left("The response has an unexpected assertion")
    else Right(())
  }

  private def elementsOf(root: Element): Seq[Element] = {
    val nodes = root.getElementsByTagName("*")
    root +: (0 until nodes.getLength).map(i => nodes.item(i).asInstanceOf[Element])
  }

  def validateStatus(response: StatusResponseType): Either[String, Unit] = {
    val statusCode = response.getStatus.getStatusCode.getValue

    if (StatusCode.SUCCESS.equals(statusCode))
      Right(())
    else
      Left(s"Invalid status code: $statusCode")
  }

  def validateIssuer(response: StatusResponseType, responseIssuer: String): Either[String, Unit] = {
    if (response.getIssuer.getValue.equals(responseIssuer)) {
      if (logger.isDebugEnabled) logger.debug(s"Response Issuer validated : $responseIssuer")
      Right(())
    } else
      Left("The response issuer didn't match the expected value")
  }

  def validateIssuer(request: RequestAbstractType, requestIssuer: String): Either[String, Unit] =
    if (request.getIssuer.getValue.equals(requestIssuer)) {
      if (logger.isDebugEnabled) logger.debug(s"Request Issuer validated : $requestIssuer")
      Right(())
    } else
      Left("The request issuer didn't match the expected value")

  def validateAssertion(
      response: Response,
      responseIssuer: String,
      credentials: List[Credential],
      validateAssertions: Boolean
  ): Either[String, Unit] = {
    if (response.getAssertions.size() != 1)
      Left("The response doesn't contain exactly 1 assertion")
    else {
      val assertion = response.getAssertions.get(0)
      if (!assertion.getIssuer.getValue.equals(responseIssuer))
        Left("The assertion issuer didn't match the expected value")
      else if (assertion.getSubject.getNameID == null)
        Left("The NameID value is missing from the SAML response this is likely an IDP configuration issue")
      else if (!validate(assertion.getSignature, credentials, validateAssertions))
        Left("The assertion signature is invalid : wrong certificate")
      else
        Right(())
    }
  }

  def validateSignature(
      response: SignableSAMLObject,
      credentials: List[Credential],
      validateSign: Boolean
  ): Either[String, Unit] = {
    if (!validateSign) {
      if (logger.isDebugEnabled) logger.debug("Validation of Response Signature not required")
      Right(())
    } else if (response.getSignature == null)
      Left("The response is not signed")
    else if (!validate(response.getSignature, credentials, validateSign))
      Left("The response signature is invalid")
    else {
      if (logger.isDebugEnabled) logger.debug("Response Signature validated")
      Right(())
    }
  }

  def validate(signature: Signature, credentials: List[Credential], validateSign: Boolean): Boolean = {
    if (!validateSign)
      true
    else {
      if (credentials.isEmpty || signature == null || !signsItsParent(signature))
        false
      else
        credentials
          .exists(credential => {
            Try {
              SignatureValidator.validate(signature, credential)
              true
            } recover { case _: Throwable =>
              false
            } get
          })
    }
  }

  // a signature is the one of the element that carries it, the one that is read
  private def signsItsParent(signature: Signature): Boolean =
    Try(signatureProfile.validate(signature)) match {
      case Success(_) => true
      case Failure(e) =>
        logger.warn(s"A signature does not follow the SAML signature profile: ${e.getMessage}")
        false
    }

  // an assertion is only accepted within its validity window, for this service provider (the issuer of the requests
  // of otoroshi), posted to the recipient it names and, when it answers a request, for a request otoroshi sent (an
  // idp initiated response answers none)
  def validateConditions(
      response: Response,
      audience: String,
      recipient: Option[String],
      requestId: Option[String],
      clockSkewSeconds: Long
  ): Either[String, Unit] = {
    val assertion                     = response.getAssertions.get(0)
    val now                           = Instant.now()
    val skew                          = java.time.Duration.ofSeconds(math.max(0L, clockSkewSeconds))
    def notYet(at: Instant): Boolean  = at != null && now.plus(skew).isBefore(at)
    def expired(at: Instant): Boolean = at != null && !now.minus(skew).isBefore(at)
    val conditions                    = Option(assertion.getConditions)
    val bearers                       = Option(assertion.getSubject).toSeq
      .flatMap(_.getSubjectConfirmations.asScala)
      .filter(_.getMethod == SubjectConfirmation.METHOD_BEARER)
      .flatMap(confirmation => Option(confirmation.getSubjectConfirmationData))
    val answers                       = Option(response.getInResponseTo).toSeq ++ bearers.flatMap(d => Option(d.getInResponseTo))
    if (conditions.exists(c => notYet(c.getNotBefore))) {
      Left("The assertion is not valid yet")
    } else if (conditions.exists(c => expired(c.getNotOnOrAfter))) {
      Left("The assertion has expired")
    } else if (
      conditions.exists(_.getAudienceRestrictions.asScala.exists(!_.getAudiences.asScala.exists(_.getURI == audience)))
    ) {
      Left("The assertion is meant for another service provider")
    } else if (bearers.exists(d => expired(d.getNotOnOrAfter))) {
      Left("The subject confirmation has expired")
    } else if (
      recipient.exists(url => bearers.exists(d => d.getRecipient != null && !sameEndpoint(d.getRecipient, url)))
    ) {
      Left("The assertion is meant for another recipient")
    } else if (answers.exists(id => !requestId.contains(id))) {
      Left("The response answers a request otoroshi did not send")
    } else {
      Right(())
    }
  }

  // the host and the path: the scheme and the port may differ behind a proxy
  private def sameEndpoint(a: String, b: String): Boolean = {
    Try {
      val ua = new URI(a)
      val ub = new URI(b)
      ua.getHost.equalsIgnoreCase(ub.getHost) && ua.getPath.stripSuffix("/") == ub.getPath.stripSuffix("/")
    }.getOrElse(false)
  }

  def validateResponse(response: Response, responseIssuer: String): Either[String, Unit] = {
    validateIssuer(response, responseIssuer) match {
      case Left(value) => Left(value)
      case Right(_)    => validateStatus(response)
    }
  }

  def validateLogoutRequest(request: LogoutRequest, requestIssuer: String, nameID: String): Either[String, Unit] = {
    validateIssuer(request, requestIssuer) match {
      case Left(value) => Left(value)
      case Right(_)    => validateNameId(request, nameID)
    }
  }

  def validateNameId(request: LogoutRequest, nameID: String): Either[String, Unit] = {
    if (nameID == null || !nameID.equals(request.getNameID.getValue))
      Left("The nameID of the logout request is incorrect")
    else
      Right(())
  }
}
