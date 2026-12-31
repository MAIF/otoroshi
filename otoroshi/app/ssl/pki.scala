package otoroshi.ssl.pki

import java.io.{ByteArrayInputStream, StringReader}
import java.math.BigInteger
import java.security.*
import java.security.cert.{CertificateFactory, X509Certificate}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.Materializer
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.*
import org.bouncycastle.asn1.{
  x509,
  ASN1EncodableVector,
  ASN1Integer,
  ASN1ObjectIdentifier,
  ASN1Sequence,
  DERIA5String,
  DERSequence
}
import org.bouncycastle.cert.{X509ExtensionUtils, X509v3CertificateBuilder}
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.operator.bc.BcRSAContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.operator.{DefaultDigestAlgorithmIdentifierFinder, DefaultSignatureAlgorithmIdentifierFinder}
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import org.bouncycastle.util.io.pem.PemReader
import otoroshi.ssl.pki.models.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import otoroshi.security.IdGenerator
import otoroshi.ssl.Cert
import otoroshi.ssl.SSLImplicits.*

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}
import org.bouncycastle.jce.ECNamedCurveTable
import org.jose4j.keys.X509Util
import org.bouncycastle.operator
import org.joda.time.DateTime
import otoroshi.ssl.CertParentHelper
import otoroshi.utils.http.DN

// the certificate requests that were not made by otoroshi: what a certificate can take from them
object OutsideCertificateRequest {

  // written again from the keys they are about, whatever the request says
  private val keyIdentifiers = Set(Extension.subjectKeyIdentifier, Extension.authorityKeyIdentifier)

  private def extensions(csr: PKCS10CertificationRequest): Seq[Extension] =
    Option(csr.getRequestedExtensions).toSeq.flatMap(exts => exts.getExtensionOIDs.toSeq.map(exts.getExtension))

  private def isSigned(csr: PKCS10CertificationRequest): Boolean = Try {
    csr.isSignatureValid(new JcaContentVerifierProviderBuilder().setProvider("BC").build(csr.getSubjectPublicKeyInfo))
  }.getOrElse(false)

  // why a request cannot be signed: its author has to own the private key, and only gets a certificate for its own use
  def refusal(csr: PKCS10CertificationRequest): Option[String] = {
    if (!isSigned(csr)) {
      Some("the signature of the certificate request does not match its public key")
    } else {
      Try(extensions(csr).flatMap(refusalOf).headOption).getOrElse(Some("the extensions of the certificate request cannot be read"))
    }
  }

  private def refusalOf(ext: Extension): Option[String] = ext.getExtnId match {
    case Extension.subjectAlternativeName => None
    case Extension.basicConstraints       =>
      if (BasicConstraints.getInstance(ext.getParsedValue).isCA) Some("the certificate request asks for a certificate authority")
      else None
    case Extension.keyUsage               =>
      val usage = KeyUsage.getInstance(ext.getParsedValue)
      if (usage.hasUsages(KeyUsage.keyCertSign) || usage.hasUsages(KeyUsage.cRLSign))
        Some("the certificate request asks for a key usage of a certificate authority (keyCertSign, cRLSign)")
      else None
    case Extension.extendedKeyUsage       =>
      if (ExtendedKeyUsage.getInstance(ext.getParsedValue).hasKeyPurposeId(KeyPurposeId.id_kp_OCSPSigning))
        Some("the certificate request asks to sign the OCSP answers of the certificate authority (OCSPSigning)")
      else None
    case id if keyIdentifiers.contains(id) => None
    case id                                => Some(s"the certificate request asks for an extension that is not supported: $id")
  }

  def addExtensions(csr: PKCS10CertificationRequest, caCert: X509Certificate, certgen: X509v3CertificateBuilder): Unit = {
    val requested = extensions(csr).filter(ext => refusalOf(ext).isEmpty)
    val utils     = new JcaX509ExtensionUtils()
    certgen.addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
    certgen.addExtension(
      Extension.subjectKeyIdentifier,
      false,
      utils.createSubjectKeyIdentifier(csr.getSubjectPublicKeyInfo)
    )
    certgen.addExtension(
      Extension.authorityKeyIdentifier,
      false,
      // the identifier the authority gives to its key, some clients compare them
      Option(caCert.getExtensionValue(Extension.subjectKeyIdentifier.getId))
        .map(JcaX509ExtensionUtils.parseExtensionValue)
        .map(id => new AuthorityKeyIdentifier(SubjectKeyIdentifier.getInstance(id).getKeyIdentifier))
        .getOrElse(utils.createAuthorityKeyIdentifier(caCert.getPublicKey))
    )
    requested
      .filterNot(ext => ext.getExtnId == Extension.basicConstraints || keyIdentifiers.contains(ext.getExtnId))
      .foreach(ext => certgen.addExtension(ext.getExtnId, ext.isCritical, ext.getParsedValue))
  }
}

trait Pki {

  // the json of a query, or why it cannot be read
  private def parseQuery(query: ByteString): Either[String, JsValue] =
    Try(Json.parse(query.utf8String)).toOption.toRight("the body is not json")

  // genkeypair          generate a public key / private key pair
  def genKeyPair(query: ByteString)(using ec: ExecutionContext): Future[Either[String, GenKeyPairResponse]] =
    parseQuery(query).flatMap(GenKeyPairQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genKeyPair(q)
    }

  // gencsr           generate a private key and a certificate request
  def genCsr(query: ByteString, caCert: Option[X509Certificate])(using
      ec: ExecutionContext
  ): Future[Either[String, GenCsrResponse]] =
    parseQuery(query).flatMap(GenCsrQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genCsr(q, caCert)
    }

  // gencert          generate a private key and a certificate
  def genCert(query: ByteString, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(using
      ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]] =
    parseQuery(query).flatMap(GenCsrQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genCert(q, caCert, caChain, caKey)
    }

  // sign             signs a certificate
  def signCert(
      csr: ByteString,
      validity: FiniteDuration,
      caCert: X509Certificate,
      caKey: PrivateKey,
      existingSerialNumber: Option[Long]
  )(using ec: ExecutionContext): Future[Either[String, SignCertResponse]] = {
    // the pem reader answers null for a body that is not pem
    Try {
      val pemReader = new PemReader(new StringReader(csr.utf8String))
      try new PKCS10CertificationRequest(pemReader.readPemObject().getContent)
      finally pemReader.close()
    } match {
      case Failure(_)    => Left("the body is not a PEM encoded certificate request").future
      case Success(_csr) =>
        OutsideCertificateRequest.refusal(_csr) match {
          case Some(err) => Left(err).future
          case None      => signCert(_csr, validity, caCert, caKey, existingSerialNumber, None)
        }
    }
  }

  // selfsign         generates a self-signed certificate
  def genSelfSignedCert(query: ByteString)(using ec: ExecutionContext): Future[Either[String, GenCertResponse]] =
    parseQuery(query).flatMap(GenCsrQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genSelfSignedCert(q)
    }

  def genSelfSignedCA(
      query: ByteString
  )(using ec: ExecutionContext, mat: Materializer): Future[Either[String, GenCertResponse]] =
    parseQuery(query).flatMap(GenCsrQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genSelfSignedCA(q)
    }

  def genSubCA(query: ByteString, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(using
      ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]] =
    parseQuery(query).flatMap(GenCsrQuery.fromJson) match {
      case Left(err) => Left(err).future
      case Right(q)  => genSubCA(q, caCert, caChain, caKey)
    }

  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // actual implementation
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  // genkeypair          generate a public key / private key pair
  def genKeyPair(query: GenKeyPairQuery)(using ec: ExecutionContext): Future[Either[String, GenKeyPairResponse]]

  // gencsr           generate a private key and a certificate request
  def genCsr(query: GenCsrQuery, caCert: Option[X509Certificate])(using
      ec: ExecutionContext
  ): Future[Either[String, GenCsrResponse]]

  // gencert          generate a private key and a certificate
  def genCert(query: GenCsrQuery, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(using
      ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]]

  // sign             signs a certificate
  def signCert(
      csr: PKCS10CertificationRequest,
      validity: FiniteDuration,
      caCert: X509Certificate,
      caKey: PrivateKey,
      existingSerialNumber: Option[Long],
      originalQuery: Option[GenCsrQuery]
  )(using ec: ExecutionContext): Future[Either[String, SignCertResponse]]

  def genSelfSignedCA(query: GenCsrQuery)(using ec: ExecutionContext): Future[Either[String, GenCertResponse]]

  def genSelfSignedCert(query: GenCsrQuery)(using ec: ExecutionContext): Future[Either[String, GenCertResponse]]

  def genSubCA(query: GenCsrQuery, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(using
      ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]]
}

class BouncyCastlePki(generator: IdGenerator, env: Env) extends Pki {

  private val random = new SecureRandom()

  private def generateSerial(): Try[java.math.BigInteger] = {
    Try(new java.math.BigInteger(64, random))
  }

  // genkeypair          generate a public key / private key pair
  override def genKeyPair(
      query: GenKeyPairQuery
  )(using ec: ExecutionContext): Future[Either[String, GenKeyPairResponse]] = {
    Try {
      if (query.algo == "ecdsa") {
        val curve            = query.size match {
          case 256 => "secp256r1"
          case 384 => "secp384r1"
          case 521 => "secp521r1"
          case _   => "secp256r1"
        }
        val ecSpec           = ECNamedCurveTable.getParameterSpec(curve);
        val keyPairGenerator = KeyPairGenerator.getInstance(query.algo.toUpperCase(), "BC")
        keyPairGenerator.initialize(ecSpec, new SecureRandom())
        keyPairGenerator.generateKeyPair()
      } else {
        val keyPairGenerator = KeyPairGenerator.getInstance(query.algo.toUpperCase(), "BC")
        keyPairGenerator.initialize(query.size, new SecureRandom())
        keyPairGenerator.generateKeyPair()
      }
    } match {
      case Failure(e)       => Left(e.getMessage).future
      case Success(keyPair) => Right(GenKeyPairResponse(keyPair.getPublic, keyPair.getPrivate)).future
    }
  }

  // gencsr           generate a private key and a certificate request
  override def genCsr(query: GenCsrQuery, caCert: Option[X509Certificate])(using
      ec: ExecutionContext
  ): Future[Either[String, GenCsrResponse]] = {
    genKeyPair(query.key).flatMap {
      case Left(e)     => Left(e).future
      case Right(_kpr) => {
        val kpr = query.existingKeyPair.map(v => GenKeyPairResponse(v.getPublic, v.getPrivate)).getOrElse(_kpr)
        Try {
          val privateKey          = PrivateKeyFactory.createKey(kpr.privateKey.getEncoded)
          val signatureAlgorithm  = new DefaultSignatureAlgorithmIdentifierFinder().find(query.signatureAlg)
          val digestAlgorithm     = new DefaultDigestAlgorithmIdentifierFinder().find(query.digestAlg)
          val signer              = contentSigner(signatureAlgorithm, digestAlgorithm, privateKey)
          val names               = new GeneralNames(query.hosts.map(name => new GeneralName(GeneralName.dNSName, name)).toArray)
          val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(new X500Name(query.subj), kpr.publicKey)
          val extensionsGenerator = new ExtensionsGenerator
          extensionsGenerator.addExtension(Extension.basicConstraints, true, new BasicConstraints(query.ca))
          if (!query.ca) {
            extensionsGenerator.addExtension(
              Extension.keyUsage,
              true,
              new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment)
            )
            // extensionsGenerator.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth).toArray))
            if (query.client && query.hasDnsNameOrCName) {
              extensionsGenerator.addExtension(
                Extension.extendedKeyUsage,
                false,
                new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth).toArray)
              )
            } else if (query.client) {
              extensionsGenerator.addExtension(
                Extension.extendedKeyUsage,
                false,
                new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth).toArray)
              )
            } else {
              extensionsGenerator.addExtension(
                Extension.extendedKeyUsage,
                false,
                new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_serverAuth).toArray)
              )
            }
            caCert.foreach(ca =>
              extensionsGenerator.addExtension(
                Extension.authorityKeyIdentifier,
                false,
                new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(ca.getPublicKey).getEncoded
                // new AuthorityKeyIdentifier(new ASN1Integer(ca.getSerialNumber).getEncoded)
              )
            // TODO: subjectkeyidentifier ????
            )
            extensionsGenerator.addExtension(Extension.subjectAlternativeName, false, names)
          } else {
            extensionsGenerator.addExtension(
              Extension.keyUsage,
              true,
              new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
            )
          }
          csrBuilder.addAttribute(
            PKCSObjectIdentifiers.pkcs_9_at_extensionRequest /* x509Certificate */,
            extensionsGenerator.generate
          )
          csrBuilder.build(signer)
        } match {
          case Failure(e)   => Left(e.getMessage).future
          case Success(csr) => Right(GenCsrResponse(csr, kpr.publicKey, kpr.privateKey)).future
        }
      }
    }
  }

  import org.bouncycastle.operator.*
  import org.bouncycastle.operator.bc.*
  import org.bouncycastle.crypto.params.*

  def contentSigner(
      signatureAlg: AlgorithmIdentifier,
      digestAlg: AlgorithmIdentifier,
      pkey: AsymmetricKeyParameter
  ): ContentSigner = {
    val asn1Oid = signatureAlg.getAlgorithm.toString
    val ec      = asn1Oid == "1.2.840.10045.4.3.2" || asn1Oid == "1.2.840.10045.4.3.3" || asn1Oid == "1.2.840.10045.4.3.4"
    if (!ec) {
      new BcRSAContentSignerBuilder(signatureAlg, digestAlg).build(pkey)
    } else {
      new BcECContentSignerBuilder(signatureAlg, digestAlg).build(pkey)
    }
  }

  // sign             signs a certificate
  override def signCert(
      csr: PKCS10CertificationRequest,
      validity: FiniteDuration,
      caCert: X509Certificate,
      caKey: PrivateKey,
      existingSerialNumber: Option[Long],
      originalQuery: Option[GenCsrQuery]
  )(using ec: ExecutionContext): Future[Either[String, SignCertResponse]] = {
    //generator.nextIdSafe().map { _serial =>
    generateSerial().map { _serial =>
      // val __issuer = new X500Name(caCert.getSubjectX500Principal.getName)
      val issuer = X500Name.getInstance(ASN1Sequence.getInstance(caCert.getSubjectX500Principal.getEncoded))
      val serial =
        existingSerialNumber
          .map(java.math.BigInteger.valueOf)
          .getOrElse(_serial) // new java.math.BigInteger(32, new SecureRandom)
      val from    = new java.util.Date
      val to      = new java.util.Date(System.currentTimeMillis + validity.toMillis)
      val certgen = new X509v3CertificateBuilder(issuer, serial, from, to, csr.getSubject, csr.getSubjectPublicKeyInfo)
      // the request was made by somebody else when there is no query
      if (originalQuery.isEmpty) OutsideCertificateRequest.addExtensions(csr, caCert, certgen)
      else csr.getAttributes.foreach(attr => {
        attr.getAttributeValues.collect { case exts: Extensions =>
          exts.getExtensionOIDs.map(id => exts.getExtension(id)).filter(_ != null).foreach { ext =>
            certgen.addExtension(ext.getExtnId, ext.isCritical, ext.getParsedValue)
          }
        }
      })

      if (originalQuery.exists(_.includeAIA) && CertParentHelper.fromOtoroshiRootCa(caCert)) {
        val access = buildAuthorityInfoAccess(serial)
        certgen.addExtension(access._1, access._2, access._3)
      }

      val digestAlgorithm                        = originalQuery
        .map(c => new DefaultDigestAlgorithmIdentifierFinder().find(c.digestAlg))
        .getOrElse(new DefaultDigestAlgorithmIdentifierFinder().find("SHA-256"))
      val parentSignatureAlg                     = new DefaultSignatureAlgorithmIdentifierFinder().find(caCert.getSigAlgName)
      val signer                                 = contentSigner(
        parentSignatureAlg /*csr.getSignatureAlg*/,
        digestAlgorithm,
        PrivateKeyFactory.createKey(caKey.getEncoded)
      )
      val holder                                 = certgen.build(signer)
      val certencoded                            = holder.toASN1Structure.getEncoded
      val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
      val cert                                   = certificateFactory
        .generateCertificate(new ByteArrayInputStream(certencoded))
        .asInstanceOf[X509Certificate]
      cert
    } match {
      case Failure(err)  => Left(err.getMessage).future
      case Success(cert) => Right(SignCertResponse(cert, csr, Some(caCert))).future
    }
  }

  private def buildAuthorityInfoAccess(certId: BigInteger): (ASN1ObjectIdentifier, Boolean, DERSequence) = {

    val caIssuers1 = new AccessDescription(
      AccessDescription.id_ad_caIssuers,
      new GeneralName(
        GeneralName.uniformResourceIdentifier,
        new DERIA5String(
          s"http://${env.backOfficeHost}${env.exposedHttpPort}/.well-known/otoroshi/certificates/$certId"
        )
      )
    )

    val caIssuers2 = new AccessDescription(
      AccessDescription.id_ad_caIssuers,
      new GeneralName(
        GeneralName.uniformResourceIdentifier,
        new DERIA5String(
          s"http://${env.adminApiExposedHost}${env.exposedHttpPort}/.well-known/otoroshi/certificates/$certId"
        )
      )
    )

    val ocsp1 = new AccessDescription(
      AccessDescription.id_ad_ocsp,
      new GeneralName(
        GeneralName.uniformResourceIdentifier,
        new DERIA5String(s"http://${env.backOfficeHost}${env.exposedHttpPort}/.well-known/otoroshi/ocsp")
      )
    )

    val ocsp2 = new AccessDescription(
      AccessDescription.id_ad_ocsp,
      new GeneralName(
        GeneralName.uniformResourceIdentifier,
        new DERIA5String(s"http://${env.adminApiExposedHost}${env.exposedHttpPort}/.well-known/otoroshi/ocsp")
      )
    )

    val aia_ASN = new ASN1EncodableVector()
    //aia_ASN.add(caIssuers1)
    aia_ASN.add(caIssuers2)
    //aia_ASN.add(ocsp1)
    aia_ASN.add(ocsp2)

    (Extension.authorityInfoAccess, false, new DERSequence(aia_ASN))
  }

  // gencert          generate a private key and a certificate
  override def genCert(query: GenCsrQuery, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(
      using ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]] = {
    (for {
      csr  <- genCsr(query, Some(caCert))
      cert <- csr match {
                case Left(err)   => FastFuture.successful(Left(err))
                case Right(_csr) =>
                  signCert(_csr.csr, query.duration, caCert, caKey, query.existingSerialNumber, query.some)
              }
    } yield cert match {
      case Left(err)   => Left(err)
      case Right(resp) =>
        Right(
          GenCertResponse(
            resp.cert.getSerialNumber,
            resp.cert,
            resp.csr,
            query.some,
            csr.toOption.get.privateKey,
            caCert,
            caChain
          )
        )
    }).transformWith {
      case Failure(e)               => Left(e.getMessage).future
      case Success(Left(e))         => Left(e).future
      case Success(Right(response)) => Right(response).future
    }
  }

  override def genSelfSignedCert(
      query: GenCsrQuery
  )(using ec: ExecutionContext): Future[Either[String, GenCertResponse]] = {
    if (query.ca) {
      genSelfSignedCA(query)
    } else {
      genKeyPair(query.key).flatMap {
        case Left(e)     => Left(e).future
        case Right(_kpr) =>
          val kpr = query.existingKeyPair.map(v => GenKeyPairResponse(v.getPublic, v.getPrivate)).getOrElse(_kpr)
          // generator.nextIdSafe().map { _serial =>
          generateSerial().map { _serial =>
            val serial =
              query.existingSerialNumber
                .map(java.math.BigInteger.valueOf)
                .getOrElse(_serial) // new java.math.BigInteger(32, new SecureRandom)
            val privateKey          = PrivateKeyFactory.createKey(kpr.privateKey.getEncoded)
            val signatureAlgorithm  = new DefaultSignatureAlgorithmIdentifierFinder().find(query.signatureAlg)
            val digestAlgorithm     = new DefaultDigestAlgorithmIdentifierFinder().find(query.digestAlg)
            val signer              = contentSigner(signatureAlgorithm, digestAlgorithm, privateKey)
            val names               = new GeneralNames(query.hosts.map(name => new GeneralName(GeneralName.dNSName, name)).toArray)
            val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(new X500Name(query.subj), kpr.publicKey)
            //val x500Name            = X500Name.getInstance(ASN1Sequence.getInstance(new X500Principal(query.subj).getEncoded))
            //val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(x500Name, kpr.publicKey)
            val extensionsGenerator = new ExtensionsGenerator
            extensionsGenerator.addExtension(Extension.basicConstraints, true, new BasicConstraints(query.ca))
            if (!query.ca) {
              extensionsGenerator.addExtension(
                Extension.keyUsage,
                true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment)
              )
              extensionsGenerator.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                new JcaX509ExtensionUtils().createSubjectKeyIdentifier(kpr.publicKey).getEncoded
                // new SubjectKeyIdentifier(new ASN1Integer(serial).getEncoded)
              )
              // extensionsGenerator.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth).toArray))
              if (query.client && query.hasDnsNameOrCName) {
                extensionsGenerator.addExtension(
                  Extension.extendedKeyUsage,
                  false,
                  new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth).toArray)
                )
              } else if (query.client) {
                extensionsGenerator.addExtension(
                  Extension.extendedKeyUsage,
                  false,
                  new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth).toArray)
                )
              } else {
                extensionsGenerator.addExtension(
                  Extension.extendedKeyUsage,
                  false,
                  new ExtendedKeyUsage(Seq(KeyPurposeId.id_kp_serverAuth).toArray)
                )
              }
              extensionsGenerator.addExtension(Extension.subjectAlternativeName, false, names)
            } else {
              extensionsGenerator.addExtension(
                Extension.keyUsage,
                true,
                new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
              )
            }
            csrBuilder.addAttribute(
              PKCSObjectIdentifiers.pkcs_9_at_extensionRequest /* x509Certificate */,
              extensionsGenerator.generate
            )
            val csr                 = csrBuilder.build(signer)
            val issuer              = csr.getSubject
            val from                = new java.util.Date
            val to                  = new java.util.Date(System.currentTimeMillis + query.duration.toMillis)
            val certgen             =
              new X509v3CertificateBuilder(issuer, serial, from, to, csr.getSubject, csr.getSubjectPublicKeyInfo)
            csr.getAttributes.foreach(attr => {
              attr.getAttributeValues.collect {
                case exts: Extensions => {
                  exts.getExtensionOIDs.map(id => exts.getExtension(id)).filter(_ != null).foreach { ext =>
                    certgen.addExtension(ext.getExtnId, ext.isCritical, ext.getParsedValue)
                  }
                }
              }
            })

            //val access = buildAuthorityInfoAccess()
            //certgen.addExtension(access._1, access._2, access._3)

            // val signatureAlgorithm = new DefaultSignatureAlgorithmIdentifierFinder().find("SHA256WithRSAEncryption")
            val holder                                 = certgen.build(signer)
            val certencoded                            = holder.toASN1Structure.getEncoded
            val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
            val cert                                   = certificateFactory
              .generateCertificate(new ByteArrayInputStream(certencoded))
              .asInstanceOf[X509Certificate]
            Right(GenCertResponse(_serial, cert, csr, query.some, kpr.privateKey, cert, Seq.empty))
          } match {
            case Failure(e)      => Left(e.getMessage).future
            case Success(either) => either.future
          }
      }
    }
  }

  override def genSelfSignedCA(
      query: GenCsrQuery
  )(using ec: ExecutionContext): Future[Either[String, GenCertResponse]] = {
    genKeyPair(query.key).flatMap {
      case Left(e)     => Left(e).future
      case Right(_kpr) =>
        val kpr = query.existingKeyPair.map(v => GenKeyPairResponse(v.getPublic, v.getPrivate)).getOrElse(_kpr)
        //generator.nextIdSafe().map { _serial =>
        generateSerial().map { _serial =>
          val serial =
            query.existingSerialNumber
              .map(java.math.BigInteger.valueOf)
              .getOrElse(_serial) // new java.math.BigInteger(32, new SecureRandom)
          val privateKey          = PrivateKeyFactory.createKey(kpr.privateKey.getEncoded)
          val signatureAlgorithm  = new DefaultSignatureAlgorithmIdentifierFinder().find(query.signatureAlg)
          val digestAlgorithm     = new DefaultDigestAlgorithmIdentifierFinder().find(query.digestAlg)
          val signer              = contentSigner(signatureAlgorithm, digestAlgorithm, privateKey)
          val names               = new GeneralNames(query.hosts.map(name => new GeneralName(GeneralName.dNSName, name)).toArray)
          val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(new X500Name(query.subj), kpr.publicKey)
          //val x500Name            = X500Name.getInstance(ASN1Sequence.getInstance(new X500Principal(query.subj).getEncoded))
          //val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(x500Name, kpr.publicKey)
          val extensionsGenerator = new ExtensionsGenerator
          extensionsGenerator.addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
          extensionsGenerator.addExtension(
            Extension.keyUsage,
            true,
            new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
          )
          extensionsGenerator.addExtension(
            Extension.authorityKeyIdentifier,
            false,
            new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(kpr.publicKey).getEncoded
            // new AuthorityKeyIdentifier(new ASN1Integer(serial).getEncoded)
          )
          extensionsGenerator.addExtension(
            Extension.subjectKeyIdentifier,
            false,
            new JcaX509ExtensionUtils().createSubjectKeyIdentifier(kpr.publicKey).getEncoded
            // new SubjectKeyIdentifier(new ASN1Integer(serial).getEncoded)
          )
          csrBuilder.addAttribute(
            PKCSObjectIdentifiers.pkcs_9_at_extensionRequest /* x509Certificate */,
            extensionsGenerator.generate
          )
          val csr                 = csrBuilder.build(signer)
          val issuer              = csr.getSubject
          val from                = new java.util.Date
          val to                  = new java.util.Date(System.currentTimeMillis + query.duration.toMillis)
          val certgen             =
            new X509v3CertificateBuilder(issuer, serial, from, to, csr.getSubject, csr.getSubjectPublicKeyInfo)
          csr.getAttributes.foreach(attr => {
            attr.getAttributeValues.collect {
              case exts: Extensions => {
                exts.getExtensionOIDs.map(id => exts.getExtension(id)).filter(_ != null).foreach { ext =>
                  certgen.addExtension(ext.getExtnId, ext.isCritical, ext.getParsedValue)
                }
              }
            }
          })

          if (query.includeAIA && DN(Cert.OtoroshiCaDN).isEqualsTo(DN(csr.getSubject.toString))) {
            val access = buildAuthorityInfoAccess(serial)
            certgen.addExtension(access._1, access._2, access._3)
          }

          val holder                                 = certgen.build(signer)
          val certencoded                            = holder.toASN1Structure.getEncoded
          val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
          val cert                                   = certificateFactory
            .generateCertificate(new ByteArrayInputStream(certencoded))
            .asInstanceOf[X509Certificate]
          Right(GenCertResponse(_serial, cert, csr, query.some, kpr.privateKey, cert, Seq.empty))
        } match {
          case Failure(e)      => Left(e.getMessage).future
          case Success(either) => either.future
        }
    }
  }

  override def genSubCA(query: GenCsrQuery, caCert: X509Certificate, caChain: Seq[X509Certificate], caKey: PrivateKey)(
      using ec: ExecutionContext
  ): Future[Either[String, GenCertResponse]] = {
    genKeyPair(query.key).flatMap {
      case Left(e)     => Left(e).future
      case Right(_kpr) =>
        val kpr = query.existingKeyPair.map(v => GenKeyPairResponse(v.getPublic, v.getPrivate)).getOrElse(_kpr)
        // generator.nextIdSafe().map { _serial =>
        generateSerial().map { _serial =>
          val serial =
            query.existingSerialNumber
              .map(java.math.BigInteger.valueOf)
              .getOrElse(_serial) // new java.math.BigInteger(32, new SecureRandom)
          val privateKey          = PrivateKeyFactory.createKey(kpr.privateKey.getEncoded)
          val signatureAlgorithm  = new DefaultSignatureAlgorithmIdentifierFinder().find(query.signatureAlg)
          val digestAlgorithm     = new DefaultDigestAlgorithmIdentifierFinder().find(query.digestAlg)
          val signer              = contentSigner(signatureAlgorithm, digestAlgorithm, PrivateKeyFactory.createKey(caKey.getEncoded))
          val names               = new GeneralNames(query.hosts.map(name => new GeneralName(GeneralName.dNSName, name)).toArray)
          val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(new X500Name(query.subj), kpr.publicKey)
          //val x500Name            = X500Name.getInstance(ASN1Sequence.getInstance(new X500Principal(query.subj).getEncoded))
          //val csrBuilder          = new JcaPKCS10CertificationRequestBuilder(x500Name, kpr.publicKey)
          val extensionsGenerator = new ExtensionsGenerator
          extensionsGenerator.addExtension(Extension.basicConstraints, true, new BasicConstraints(0))
          extensionsGenerator.addExtension(
            Extension.keyUsage,
            true,
            new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign | KeyUsage.digitalSignature)
          )
          extensionsGenerator.addExtension(
            Extension.authorityKeyIdentifier,
            false,
            new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(caCert.getPublicKey).getEncoded
            // new AuthorityKeyIdentifier(new ASN1Integer(caCert.getSerialNumber).getEncoded)
          )
          extensionsGenerator.addExtension(
            Extension.subjectKeyIdentifier,
            false,
            new JcaX509ExtensionUtils().createSubjectKeyIdentifier(kpr.publicKey).getEncoded
            // new SubjectKeyIdentifier(new ASN1Integer(serial).getEncoded)
          )
          csrBuilder.addAttribute(
            PKCSObjectIdentifiers.pkcs_9_at_extensionRequest /* x509Certificate */,
            extensionsGenerator.generate
          )
          val csr                 = csrBuilder.build(signer)
          // val issuer = csr.getSubject
          // val __issuer = new X500Name(caCert.getSubjectX500Principal.getName)
          val issuer              = X500Name.getInstance(ASN1Sequence.getInstance(caCert.getSubjectX500Principal.getEncoded))
          val from                = new java.util.Date
          val to                  = new java.util.Date(System.currentTimeMillis + query.duration.toMillis)
          val certgen             =
            new X509v3CertificateBuilder(issuer, serial, from, to, csr.getSubject, csr.getSubjectPublicKeyInfo)
          csr.getAttributes.foreach(attr => {
            attr.getAttributeValues.collect {
              case exts: Extensions => {
                exts.getExtensionOIDs.map(id => exts.getExtension(id)).filter(_ != null).foreach { ext =>
                  certgen.addExtension(ext.getExtnId, ext.isCritical, ext.getParsedValue)
                }
              }
            }
          })

          if (query.includeAIA && CertParentHelper.fromOtoroshiRootCa(caCert)) {
            val access = buildAuthorityInfoAccess(serial)
            certgen.addExtension(access._1, access._2, access._3)
          }

          val parentSignatureAlg                     = new DefaultSignatureAlgorithmIdentifierFinder().find(caCert.getSigAlgName)
          val certsigner                             = contentSigner(
            parentSignatureAlg /*csr.getSignatureAlg*/,
            digestAlgorithm,
            PrivateKeyFactory.createKey(caKey.getEncoded)
          )
          val holder                                 = certgen.build(certsigner)
          val certencoded                            = holder.toASN1Structure.getEncoded
          val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
          val cert                                   = certificateFactory
            .generateCertificate(new ByteArrayInputStream(certencoded))
            .asInstanceOf[X509Certificate]
          Right(GenCertResponse(_serial, cert, csr, query.some, kpr.privateKey, caCert, caChain))
        } match {
          case Failure(e)      => Left(e.getMessage).future
          case Success(either) => either.future
        }
    }
  }
}
