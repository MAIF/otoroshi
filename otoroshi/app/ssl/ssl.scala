package otoroshi.ssl

import java.io.*
import play.api.libs.ws.WSBodyWritables.given
import java.lang.reflect.{Field, InaccessibleObjectException}
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.*
import java.security.cert.*
import java.security.spec.{KeySpec, PKCS8EncodedKeySpec}
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}
import java.util.regex.Pattern.CASE_INSENSITIVE
import java.util.regex.{Matcher, Pattern}
import java.util.{Base64, Date}
import otoroshi.actions.{ApiAction, ApiActionContext}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.{Materializer, TLSClientAuth}
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import org.apache.pekko.util.ByteString
import com.github.blemale.scaffeine.Scaffeine
import com.google.common.hash.Hashing
import com.typesafe.sslconfig.ssl.SSLConfigSettings
import otoroshi.metrics.{FakeHasMetrics, HasMetrics}
import otoroshi.env.Env
import otoroshi.events.{Alerts, CertAlmostExpiredAlert, CertExpiredAlert, CertRenewalAlert, CertRenewalFailedAlert}
import otoroshi.gateway.Errors

import javax.crypto.Cipher.DECRYPT_MODE
import javax.crypto.spec.PBEKeySpec
import javax.crypto.{Cipher, EncryptedPrivateKeyInfo, SecretKey, SecretKeyFactory}
import javax.net.ssl.*
import otoroshi.models.*
import org.apache.commons.codec.binary.Hex
import org.apache.commons.codec.digest.DigestUtils
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x509.{ExtendedKeyUsage, KeyPurposeId}
import org.bouncycastle.openssl.jcajce.{
  JcaPEMKeyConverter,
  JceOpenSSLPKCS8DecryptorProviderBuilder,
  JcePEMDecryptorProviderBuilder
}
import org.bouncycastle.openssl.{PEMEncryptedKeyPair, PEMKeyPair, PEMParser}
import org.bouncycastle.operator.DefaultAlgorithmNameFinder
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.bouncycastle.util.io.pem.PemReader
import org.joda.time.{DateTime, Interval}
import otoroshi.api.OtoroshiEnvHolder
import otoroshi.ssl.pki.models.{GenCertResponse, GenCsrQuery, GenKeyPairQuery}
import otoroshi.utils.letsencrypt.{LetsEncryptHelper, LetsEncryptSettings}
import otoroshi.utils.{RegexPool, TypedMap}
import play.api.libs.json.*
import play.api.libs.ws.WSProxyServer
import play.api.mvc.*
import play.api.{Configuration, Logger}
import play.core.ApplicationProvider
import play.server.api.SSLEngineProvider
import redis.RedisClientMasterSlaves
import otoroshi.security.IdGenerator
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.DN
import otoroshi.utils.syntax.implicits.*

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import scala.concurrent.duration.*
import otoroshi.utils.syntax.implicits.*

import java.nio.file.Files
import java.util
import java.util.function.BiFunction

/**
 * git over http works with otoroshi
 * ssh and other => http tunneling like https://github.com/mathieuancelin/node-httptunnel or https://github.com/larsbrinkhoff/httptunnel or https://github.com/luizluca/bridge
 */
sealed trait ClientAuth {
  def name: String
  def toAkkaClientAuth: TLSClientAuth
}
case object ClientAuthNone    extends ClientAuth {
  def name: String                    = "None"
  def toAkkaClientAuth: TLSClientAuth = TLSClientAuth.None
}
case object ClientAuthWant    extends ClientAuth {
  def name: String                    = "Want"
  def toAkkaClientAuth: TLSClientAuth = TLSClientAuth.Want
}
case object ClientAuthNeed    extends ClientAuth {
  def name: String                    = "Need"
  def toAkkaClientAuth: TLSClientAuth = TLSClientAuth.Need
}
case object ClientAuthDynamic extends ClientAuth {
  def name: String                    = "Dynamic"
  def toAkkaClientAuth: TLSClientAuth = TLSClientAuth.Need
}
object ClientAuth {

  val None    = ClientAuthNone
  val Want    = ClientAuthWant
  val Need    = ClientAuthNeed
  val Dynamic = ClientAuthDynamic

  def values: Seq[ClientAuth] = Seq(None, Want, Need, Dynamic)
  def apply(name: String): Option[ClientAuth] = {
    name.toLowerCase match {
      case "None"    => Some(None)
      case "none"    => Some(None)
      case "Want"    => Some(Want)
      case "want"    => Some(Want)
      case "Need"    => Some(Need)
      case "need"    => Some(Need)
      case "Dynamic" => Some(Dynamic)
      case "dynamic" => Some(Dynamic)
      case _         => scala.None
    }
  }
}

case class OCSPCertProjection(
    revoked: Boolean,
    valid: Boolean,
    expired: Boolean,
    revocationReason: String,
    from: Date,
    to: Date
)

case class Cert(
    id: String,
    name: String,
    description: String,
    chain: String,
    privateKey: String,
    caRef: Option[String],
    domain: String = "--",
    selfSigned: Boolean = false,
    ca: Boolean = false,
    valid: Boolean = false,
    exposed: Boolean = false,
    revoked: Boolean,
    autoRenew: Boolean = false,
    letsEncrypt: Boolean = false,
    client: Boolean = false,
    keypair: Boolean = false,
    subject: String = "--",
    from: DateTime = DateTime.now(),
    to: DateTime = DateTime.now(),
    sans: Seq[String] = Seq.empty,
    entityMetadata: Map[String, String] = Map.empty,
    tags: Seq[String] = Seq.empty,
    password: Option[String] = None,
    location: otoroshi.models.EntityLocation = otoroshi.models.EntityLocation()
) extends otoroshi.models.EntityLocationSupport {

  // printed in logs: without the private key
  override def toString: String        = s"Cert($id, $name)"
  def json: JsValue                    = toJson
  def internalId: String               = id
  def theDescription: String           = description
  def theMetadata: Map[String, String] = entityMetadata
  def theName: String                  = name
  def theTags: Seq[String]             = tags

  lazy val cleanChain: String = {
    val matcher: Matcher = DynamicSSLEngineProvider.CERT_PATTERN.matcher(chain)
    var certificates     = Seq.empty[String]
    var start            = 0
    while ({ matcher.find(start) }) {
      certificates = certificates :+ matcher.group(1)
      start = matcher.end
    }
    certificates
      .map(c => s"${PemHeaders.BeginCertificate}\n$c${PemHeaders.EndCertificate}")
      .flatMap(_.split("\\n"))
      .filterNot(_.trim.isEmpty)
      .mkString("\n")
  }

  lazy val certType = {
    if (client) "client"
    else if (ca) "ca"
    else if (letsEncrypt) "letsEncrypt"
    else if (keypair) "keypair"
    else if (selfSigned) "selfSigned"
    else "certificate"
  }

  lazy val notRevoked: Boolean                      = !revoked
  lazy val cacheKey: String                         = s"$id###$contentHash"
  lazy val contentHash: String                      = Hashing.sha256().hashString(s"$chain:$privateKey", StandardCharsets.UTF_8).toString
  lazy val bundle: String                           = s"${privateKey}\n\n${chain}\n"
  lazy val allDomains: Seq[String] = {
    // straight from the parsed metadata: enrich() would also compute isValid, which parses the private key
    // and builds a keystore entry, and it returns a copy whose lazy vals all start empty again. This runs
    // for every certificate when the key manager builds its index, so it stays on the metadata only.
    val meta      = this.metadata
    val theDomain = meta.flatMap(m => (m \ "domain").asOpt[String]).getOrElse(domain)
    val theSans   = meta.flatMap(m => (m \ "subAltNames").asOpt[Seq[String]]).getOrElse(sans)
    (Seq(theDomain) ++ theSans).filter(_.trim.nonEmpty).filterNot(_ == "--").distinct
  }
  def signature: Option[String]                     = this.metadata.map(v => (v \ "signature").as[String])
  def serialNumber: Option[String]                  = this.metadata.map(v => (v \ "serialNumber").as[String])
  def serialNumberLng: Option[java.math.BigInteger] =
    this.metadata.map(v => (v \ "serialNumberLng").as[java.math.BigInteger])
  def matchesDomain(dom: String): Boolean           =
    allDomains.exists(d => sanMatchesDomain(dom, d)) // allDomains.exists(d => RegexPool.apply(d).matches(dom))
  def sanMatchesDomain(dom: String, san: String): Boolean = {
    if (san.startsWith("*.")) {
      dom.endsWith(san.substring(1)) && dom.split("\\.").tail.mkString(".") == san.substring(2)
      // RegexPool.apply(san).matches(dom)
    } else {
      dom == san
    }
  }

  /**
   * Renews this certificate and PERSISTS it, keeping its id. Returns a Left when the renewal failed:
   * the ACME path can fail for good (rate limit, dns, challenge) and its callers must be able to tell,
   * instead of archiving a copy of the old certificate and alerting as if it had succeeded.
   *
   * A successful renewal emits exactly one CertRenewalAlert, from here, whether it was triggered by the
   * renewal job or manually through the api - the let's encrypt path used to emit one of its own on top
   * of the job's.
   */
  def renew(
      _duration: Option[FiniteDuration] = None
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[String, Cert]] = {
    import SSLImplicits.*
    val duration = _duration.getOrElse(FiniteDuration(365, TimeUnit.DAYS))
    val renewed: Future[Either[String, Cert]] = this match {
      case original if original.letsEncrypt => LetsEncryptHelper.renew(this)
      case _                                => {
        env.datastores.certificatesDataStore.findAll().flatMap { certificates =>
          val cas = certificates.filter(cert => cert.ca)
          Try {
            caRef.flatMap(ref => cas.find(_.id == ref)) match {
              case None if ca         =>
                val resp = FakeKeyStore
                  .createCA(subject, duration, Some(cryptoKeyPair), certificate.map(_.getSerialNumber.longValue()))
                copy(chain = resp.cert.asPem, privateKey = resp.key.asPem).enrich()
              case None if selfSigned =>
                val resp = FakeKeyStore.createSelfSignedCertificate(
                  domain,
                  duration,
                  Some(cryptoKeyPair),
                  certificate.map(_.getSerialNumber.longValue())
                )
                copy(chain = resp.cert.asPem, privateKey = resp.key.asPem).enrich()
              case None if keypair    =>
                val resp = FakeKeyStore.createSelfSignedCertificate(
                  domain,
                  duration,
                  Some(cryptoKeyPair),
                  certificate.map(_.getSerialNumber.longValue())
                )
                copy(chain = resp.cert.asPem, privateKey = resp.key.asPem).enrich()
              case None               => // should not happens
                val resp = FakeKeyStore.createSelfSignedCertificate(
                  domain,
                  duration,
                  Some(cryptoKeyPair),
                  certificate.map(_.getSerialNumber.longValue())
                )
                copy(chain = resp.cert.asPem, privateKey = resp.key.asPem).enrich()
              case Some(caCert) if ca =>
                val resp = FakeKeyStore.createSubCa(
                  domain,
                  duration,
                  Some(cryptoKeyPair),
                  certificate.map(_.getSerialNumber.longValue()),
                  caCert.certificate.get,
                  caCert.certificates.tail,
                  caCert.cryptoKeyPair
                )
                copy(chain = resp.cert.asPem + "\n" + caCert.chain, privateKey = resp.key.asPem).enrich()
              case Some(caCert)       =>
                val resp = FakeKeyStore.createCertificateFromCA(
                  domain,
                  duration,
                  Some(cryptoKeyPair),
                  certificate.map(_.getSerialNumber.longValue()),
                  caCert.certificate.get,
                  caCert.certificates.tail,
                  caCert.cryptoKeyPair
                )
                copy(chain = resp.cert.asPem + "\n" + caCert.chain, privateKey = resp.key.asPem).enrich()
              // case _                  =>
              //   // println("wait what ???")
              //   val resp = FakeKeyStore.createSelfSignedCertificate(
              //     domain,
              //     duration,
              //     Some(cryptoKeyPair),
              //     certificate.map(_.getSerialNumber.longValue())
              //   )
              //   copy(chain = resp.cert.asPem, privateKey = resp.key.asPem).enrich()
            }
          } match {
            case Failure(e)    =>
              Cert.logger.error(s"error while renewing certificate $id for $domain", e)
              FastFuture.successful(Left(s"error while renewing certificate $id for $domain: ${e.getMessage}"))
            case Success(cert) => cert.save().map(_ => Right(cert))
          }
        }
      }
    }
    renewed.andThen { case Success(Right(cert)) =>
      Alerts.send(CertRenewalAlert(env.snowflakeGenerator.nextIdStr(), env.env, cert))
    }
  }
  // def password: Option[String] = None
  def save()(using ec: ExecutionContext, env: Env) = {
    val current = this.enrich()
    env.datastores.certificatesDataStore.set(current)
  }
  lazy val notExpired: Boolean = from.isBefore(org.joda.time.DateTime.now()) && to.isAfter(org.joda.time.DateTime.now())
  def notExpiredAt(date: DateTime): Boolean             = from.isBefore(date) && to.isAfter(date)
  // still valid 15 days from now. a def, as a certificate instance can live longer than a day
  def notExpiredSoon: Boolean                           = notExpiredAt(DateTime.now().plusDays(15))
  lazy val expired: Boolean                             = !notExpired
  def enrich() = {
    val meta = this.metadata.get
    this.copy(
      domain = (meta \ "domain").asOpt[String].getOrElse("--"),
      selfSigned = (meta \ "selfSigned").asOpt[Boolean].getOrElse(false),
      ca = (meta \ "ca").asOpt[Boolean].getOrElse(false),
      // client = (meta \ "client").asOpt[Boolean].getOrElse(false),
      valid = this.isValid,
      subject = (meta \ "subjectDN").as[String],
      from = (meta \ "notBefore").asOpt[Long].map(v => new DateTime(v)).getOrElse(DateTime.now()),
      to = (meta \ "notAfter").asOpt[Long].map(v => new DateTime(v)).getOrElse(DateTime.now()),
      sans = (meta \ "subAltNames").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
    )
  }
  def delete()(using ec: ExecutionContext, env: Env) = env.datastores.certificatesDataStore.delete(this)
  def exists()(using ec: ExecutionContext, env: Env) = env.datastores.certificatesDataStore.exists(this)
  def toJson                                            = Cert.toJson(this)
  lazy val isUsable                                     = notRevoked && notExpired && isValid
  lazy val certificatesRaw: Seq[String]                 = Try {
    cleanChain
      .split(PemHeaders.BeginCertificate)
      .toSeq
      .tail
      .map(_.replace(PemHeaders.EndCertificate, "").trim())
      .map(c => s"${PemHeaders.BeginCertificate}\n$c\n${PemHeaders.EndCertificate}")
  }.toOption.toSeq.flatten
  lazy val certificates: Seq[X509Certificate]           = certificatesChain.toSeq /*{
    val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
    certificatesRaw
      .map(
        content =>
          Try(
            certificateFactory
              .generateCertificate(new ByteArrayInputStream(DynamicSSLEngineProvider.base64Decode(content)))
              .asInstanceOf[X509Certificate]
        )
      )
      .collect {
        case Success(cert) => cert
      }
  }*/

  lazy val certificatesChain: Array[X509Certificate] = { //certificates.toArray
    Try {
      cleanChain
        .split(PemHeaders.BeginCertificate)
        .toSeq
        .map(_.trim)
        .filterNot(_.isEmpty)
        .map { content =>
          content.replace(PemHeaders.BeginCertificate, "").replace(PemHeaders.EndCertificate, "")
        }
        .map { content =>
          val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
          certificateFactory
            .generateCertificate(new ByteArrayInputStream(DynamicSSLEngineProvider.base64Decode(content)))
            .asInstanceOf[X509Certificate]
        }
        .toArray
    }.getOrElse(Array.empty)
  }

  lazy val certificate: Option[X509Certificate] = Try {
    cleanChain.split(PemHeaders.BeginCertificate).toSeq.tail.headOption.map { cert =>
      val content: String                        = cert.replace(PemHeaders.EndCertificate, "")
      val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
      certificateFactory
        .generateCertificate(new ByteArrayInputStream(DynamicSSLEngineProvider.base64Decode(content)))
        .asInstanceOf[X509Certificate]
    }
  }.toOption.flatten

  lazy val caFromChain: Option[X509Certificate] = Try {
    cleanChain.split(PemHeaders.BeginCertificate).toSeq.tail.lastOption.map { cert =>
      val content: String                        = cert.replace(PemHeaders.EndCertificate, "")
      val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
      certificateFactory
        .generateCertificate(new ByteArrayInputStream(DynamicSSLEngineProvider.base64Decode(content)))
        .asInstanceOf[X509Certificate]
    }
  }.toOption.flatten
  lazy val metadata: Option[JsValue] = {
    cleanChain.split(PemHeaders.BeginCertificate).toSeq.tail.headOption.map { cert =>
      val content: String = cert.replace(PemHeaders.EndCertificate, "")
      CertificateData(content)
    }
  }
  lazy val isValid: Boolean = {
    Try {
      val keyStore: KeyStore = KeyStore.getInstance("JKS")
      keyStore.load(null, null)
      DynamicSSLEngineProvider.readPrivateKeyUniversal(this.id, this.privateKey, this.password, false).toOption.exists {
        (key: PrivateKey) =>
          // val key: PrivateKey = DynamicSSLEngineProvider.readPrivateKey(encodedKeySpec) /*Try(KeyFactory.getInstance("RSA")).map(_.generatePrivate(encodedKeySpec))
          //   .orElse(Try(KeyFactory.getInstance("EC")).map(_.generatePrivate(encodedKeySpec)))
          //   .orElse(Try(KeyFactory.getInstance("DSA")).map(_.generatePrivate(encodedKeySpec)))
          //   .orElse(Try(KeyFactory.getInstance("DiffieHellman")).map(_.generatePrivate(encodedKeySpec)))
          //   .get*/
          val certificateChain: Seq[X509Certificate] =
            DynamicSSLEngineProvider.readCertificateChain(this.id, this.cleanChain, false)
          if (certificateChain.isEmpty) {
            DynamicSSLEngineProvider.logger.error(s"[${this.id}] Certificate file does not contain any certificates :(")
            false
          } else {
            keyStore.setKeyEntry(
              this.id,
              key,
              this.password.getOrElse("").toCharArray,
              certificateChain.toArray[java.security.cert.Certificate]
            )
            true
          }
      }
    } recover { case e =>
      DynamicSSLEngineProvider.logger.error(s"Error while checking certificate validity (${name})")
      false
    } getOrElse false
  }
  lazy val cryptoKeyPair: KeyPair = {
    val privkey = DynamicSSLEngineProvider.readPrivateKeyUniversal(domain, privateKey, password).toOption.get

    //val privkey: PrivateKey = DynamicSSLEngineProvider.readPrivateKey(privkeySpec) /*Try(KeyFactory.getInstance("RSA"))
    //  .orElse(Try(KeyFactory.getInstance("DSA")))
    //  .map(_.generatePrivate(privkeySpec))
    //  .get
    val pubkey: PublicKey = certificate.get.getPublicKey
    new KeyPair(pubkey, privkey)
  }
}

object Cert {

  import SSLImplicits.*

  val OtoroshiCaDN             = s"CN=Otoroshi Default Root CA Certificate, OU=Otoroshi Certificates, O=Otoroshi"
  val OtoroshiCA               = "otoroshi-root-ca"
  val OtoroshiIntermediateCaDN =
    s"CN=Otoroshi Default Intermediate CA Certificate, OU=Otoroshi Certificates, O=Otoroshi"
  val OtoroshiIntermediateCA   = "otoroshi-intermediate-ca"
  val OtoroshiJwtSigningDn     = s"CN=Otoroshi Default Jwt Signing Keypair, OU=Otoroshi Certificates, O=Otoroshi"
  val OtoroshiJwtSigning       = "otoroshi-jwt-signing"
  val OtoroshiWildcard         = "otoroshi-wildcard"
  val OtoroshiClientDn         = s"CN=Otoroshi Default Client Certificate, OU=Otoroshi Certificates, O=Otoroshi"
  val OtoroshiClient           = "otoroshi-client"

  lazy val logger = Logger("otoroshi-cert")

  // the certificate with the fields read from its chain (subject, domain, sans, from, to, ca, selfSigned). A certificate
  // whose chain cannot be read, like the one of the template, is kept as it is
  def enrichedWhenReadable(cert: Cert): Cert = Try(cert.enrich()).getOrElse(cert)

  def apply(name: String, cert: String, privateKey: String): Cert = {
    Cert(
      id = IdGenerator.token(32),
      name = name,
      description = name,
      chain = cert,
      privateKey = privateKey,
      caRef = None,
      autoRenew = false,
      client = false,
      exposed = false,
      revoked = false
    ).enrich()
  }

  def apply(cert: X509Certificate, keyPair: KeyPair, caRef: Option[String], client: Boolean): Cert = {
    val c = Cert(
      id = IdGenerator.token(32),
      name = "none",
      description = "none",
      chain = cert.asPem,
      privateKey = keyPair.getPrivate.asPem,
      caRef = caRef,
      autoRenew = false,
      client = client,
      exposed = false,
      revoked = false
    ).enrich()
    c.copy(name = c.domain, description = s"Certificate for ${c.subject}")
  }

  def apply(cert: X509Certificate, keyPair: KeyPair, ca: Cert, client: Boolean): Cert = {
    val c = Cert(
      id = IdGenerator.token(32),
      name = "none",
      description = "none",
      chain = cert.asPem + "\n" + ca.chain,
      privateKey = keyPair.getPrivate.asPem,
      caRef = Some(ca.id),
      autoRenew = false,
      client = client,
      exposed = false,
      revoked = false
    ).enrich()
    c.copy(name = c.domain, description = s"Certificate for ${c.subject}")
  }

  def apply(chain: Seq[X509Certificate], keyPair: KeyPair, client: Boolean): Cert = {
    val c = Cert(
      id = IdGenerator.token(32),
      name = "none",
      description = "none",
      chain = chain.map(_.asPem).mkString("\n"),
      privateKey = keyPair.getPrivate.asPem,
      caRef = None,
      autoRenew = false,
      client = client,
      exposed = false,
      revoked = false
    ).enrich()
    c.copy(name = c.domain, description = s"Certificate for ${c.subject}")
  }

  def apply(cert: X509Certificate, keyPair: KeyPair, ca: X509Certificate, client: Boolean): Cert = {
    val c = Cert(
      id = IdGenerator.token(32),
      name = "none",
      description = "none",
      chain = cert.asPem + "\n" + ca.asPem,
      //s"${PemHeaders.BeginCertificate}\n${Base64.getEncoder
      //.encodeToString(cert.getEncoded)}\n${PemHeaders.EndCertificate}\n${PemHeaders.BeginCertificate}\n${Base64.getEncoder
      //.encodeToString(ca.getEncoded)}\n${PemHeaders.EndCertificate}\n",
      privateKey = keyPair.getPrivate.asPem,
      // s"${PemHeaders.BeginPrivateKey}\n${Base64.getEncoder.encodeToString(keyPair.getPrivate.getEncoded)}\n${PemHeaders.EndPrivateKey}",
      caRef = None,
      autoRenew = false,
      client = client,
      exposed = false,
      revoked = false
    ).enrich()
    c.copy(name = c.domain, description = s"Certificate for ${c.subject}")
  }

  val _fmt: Format[Cert]                           = new Format[Cert] {
    override def writes(cert: Cert): JsValue          =
      cert.location.jsonWithKey ++ Json.obj(
        "id"          -> cert.id,
        "domain"      -> cert.domain,
        "name"        -> cert.name,
        "description" -> cert.description,
        "chain"       -> cert.chain,
        "caRef"       -> cert.caRef,
        "privateKey"  -> cert.privateKey,
        "selfSigned"  -> cert.selfSigned,
        "ca"          -> cert.ca,
        "valid"       -> cert.valid,
        "exposed"     -> cert.exposed,
        "revoked"     -> cert.revoked,
        "autoRenew"   -> cert.autoRenew,
        "letsEncrypt" -> cert.letsEncrypt,
        "subject"     -> cert.subject,
        "from"        -> cert.from.getMillis,
        "to"          -> cert.to.getMillis,
        "client"      -> cert.client,
        "keypair"     -> cert.keypair,
        "sans"        -> JsArray(cert.sans.map(JsString.apply)),
        "certType"    -> cert.certType,
        "password"    -> cert.password,
        "metadata"    -> cert.entityMetadata,
        "tags"        -> JsArray(cert.tags.map(JsString.apply))
      )
    override def reads(json: JsValue): JsResult[Cert] =
      Try {
        // a flag can also be given as a string: "revoked": "true" must not read as a certificate that is not revoked
        def flag(key: String): Boolean =
          (json \ key).asOpt[Boolean].orElse((json \ key).asOpt[String].map(_.trim.equalsIgnoreCase("true"))).getOrElse(false)
        Cert(
          location = otoroshi.models.EntityLocation.readFromKey(json),
          id = (json \ "id").as[String],
          name = (json \ "name").asOpt[String].orElse((json \ "domain").asOpt[String]).getOrElse("none"),
          description = (json \ "description")
            .asOpt[String]
            .orElse((json \ "domain").asOpt[String].map(v => s"Certificate for $v"))
            .getOrElse("none"),
          domain = (json \ "domain").as[String],
          sans = (json \ "sans").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
          chain = (json \ "chain").as[String],
          caRef = (json \ "caRef").asOpt[String],
          password = (json \ "password").asOpt[String].filter(_.trim.nonEmpty),
          privateKey = (json \ "privateKey").asOpt[String].getOrElse(""),
          selfSigned = flag("selfSigned"),
          ca = flag("ca"),
          client = flag("client"),
          keypair = flag("keypair"),
          valid = flag("valid"),
          exposed = flag("exposed"),
          revoked = flag("revoked"),
          autoRenew = flag("autoRenew"),
          letsEncrypt = flag("letsEncrypt"),
          subject = (json \ "subject").asOpt[String].getOrElse("--"),
          from = (json \ "from").asOpt[Long].map(v => new DateTime(v)).getOrElse(DateTime.now()),
          to = (json \ "to").asOpt[Long].map(v => new DateTime(v)).getOrElse(DateTime.now()),
          entityMetadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
          tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq
        )
      } map { case sd =>
        JsSuccess(sd)
      } recover { case t =>
        logger.error("Error while reading Cert", t)
        JsError(t.getMessage)
      } get
  }
  def toJson(value: Cert): JsValue                 = _fmt.writes(value)
  def fromJsons(value: JsValue): Cert              =
    try {
      _fmt.reads(value).get
    } catch {
      case e: Throwable => {
        logger.error(s"Try to deserialize ${Json.prettyPrint(value)}")
        throw e
      }
    }
  def fromJsonSafe(value: JsValue): JsResult[Cert] = _fmt.reads(value)

  /**
   * Auto-issues an internal-PKI certificate for the hosts of every route flagged `issueCert` that has no
   * certificate yet.
   *
   * This used to call `.get` on a `find` that was None by construction - the hosts had just been filtered
   * down to exactly those with NO matching certificate - so the stream died on a NoSuchElementException
   * inside a scheduler runnable (silently, the failure had nowhere to go) and this auto-issuance never
   * actually issued anything.
   */
  def createFromServices()(using ec: ExecutionContext, env: Env, mat: Materializer): Future[Unit] = {
    env.datastores.certificatesDataStore.findAll().flatMap { certificates =>
      env.datastores.serviceDescriptorDataStore.findAll().flatMap { services =>
        val certs        = certificates.filterNot(_.letsEncrypt)
        val cas          = certificates.filter(c => c.ca && c.notRevoked && c.certificate.isDefined)
        val hostsToIssue = services
          .filter(_.issueCert)
          .flatMap(s => s.allHosts.map(h => (s, h)))
          .filterNot { case (_, host) => certs.exists(c => RegexPool(c.domain).matches(host)) }
          .distinctBy(_._2)
        Source(hostsToIssue.toList)
          .mapAsync(1) { case (service, host) =>
            val lockKey = s"${env.storageRoot}:certs-issuer:local:create:$host"
            env.datastores.rawDataStore.get(lockKey).flatMap {
              case Some(_) =>
                logger.warn(s"Certificate already in creating process: $host")
                FastFuture.successful(())
              case None    => {
                env.datastores.rawDataStore
                  .set(lockKey, ByteString("true"), Some(1.minutes.toMillis))
                  .flatMap { _ =>
                    service.issueCertCA.flatMap(ref => cas.find(_.id == ref)) match {
                      case None     =>
                        val caRef = service.issueCertCA.getOrElse("none")
                        logger.error(
                          s"no ca found to issue a certificate for $host (service ${service.id}, ca $caRef)"
                        )
                        FastFuture.successful(())
                      case Some(ca) =>
                        env.pki
                          .genCert(
                            GenCsrQuery(hosts = Seq(host), subject = Some(s"CN=$host")),
                            ca.certificate.get,
                            ca.certificates.tail,
                            ca.cryptoKeyPair.getPrivate
                          )
                          .flatMap {
                            case Left(err)   =>
                              logger.error(s"error while creating certificate for $host: $err")
                              FastFuture.successful(())
                            case Right(resp) => {
                              val cert = resp.toCert.copy(caRef = Some(ca.id), autoRenew = true)
                              cert
                                .copy(name = cert.domain, description = s"Certificate for ${cert.subject}")
                                .save()
                                .map(_ => logger.info(s"Successfully created certificate for $host"))
                            }
                          }
                    }
                  }
                  .andThen { case _ =>
                    env.datastores.rawDataStore.del(Seq(lockKey))
                  }
              }
            }
          }
          .runWith(Sink.ignore)
          .map(_ => ())
      }
    }
  }
}

object CertificateDataStore {
  // domain -> generation in flight, so concurrent handshakes on a new autoCert domain share one generation
  private[ssl] val autoCertGenerationsInFlight =
    new java.util.concurrent.ConcurrentHashMap[String, Future[Option[Cert]]]()
  // how many generations are running right now, to cap them: every one of them holds the thread driving a
  // handshake, since the jdk key manager api is synchronous
  private[ssl] val autoCertGenerationsRunning  = new AtomicInteger(0)
  // the certificates of the replyNicely path are persisted nowhere, so they get a cache of their own
  private[ssl] val notAllowedCerts             =
    Scaffeine().maximumSize(1000).expireAfterWrite(5.minutes).build[String, Cert]()
  // domain -> when its last generation attempt came back empty. Entries are kept longer than the window
  // they are read with, because the window itself is configurable (0 disables it).
  private[ssl] val autoCertLastFailures        =
    Scaffeine().maximumSize(1000).expireAfterWrite(1.hour).build[String, Long]()
}

trait CertificateDataStore extends BasicStore[Cert] {

  def syncTemplate(env: Env): Cert = {
    Cert(
      id = IdGenerator.namedId("cert", env),
      name = "a new certificate",
      description = "a new certificate",
      chain = "",
      privateKey = "",
      caRef = None,
      revoked = false
    )
  }

  def nakedTemplate(env: Env, ctx: Option[ApiActionContext[?]] = None): Future[Cert] = {
    val defaultCert = syncTemplate(env)
      .copy(location = EntityLocation.ownEntityLocation(ctx)(using env))
    env.datastores.globalConfigDataStore
      .latest()(using env.otoroshiExecutionContext, env)
      .templates
      .certificate
      .map { template =>
        Cert._fmt.reads(defaultCert.json.asObject.deepMerge(template)).get
      }
      .getOrElse {
        defaultCert
      }
      .vfuture
  }

  def template(ctx: Option[ApiActionContext[?]] = None)(using ec: ExecutionContext, env: Env): Future[Cert] = {
    nakedTemplate(env, ctx)
    // env.pki
    //   .genSelfSignedCert(
    //     GenCsrQuery(
    //       hosts = Seq("www.oto.tools"),
    //       subject = Some("C=FR, OU=Foo, O=Bar")
    //     )
    //   )
    //   .map { c =>
    //     c.toOption.get.toCert.copy(
    //       id = IdGenerator.namedId("cert", env),
    //       name = "a new certificate",
    //       description = "a new certificate",
    //       chain = "",
    //       privateKey = ""
    //     )
    //   }
  }

  def renewCertificates()(using ec: ExecutionContext, env: Env, mat: Materializer): Future[Unit] = {

    val letsEncryptSettings =
      env.datastores.globalConfigDataStore.latestSafe.map(_.letsEncryptSettings).getOrElse(LetsEncryptSettings())

    // A certificate must be renewed once the remaining part of its lifetime drops under the configured
    // threshold. The rule used to be a hardcoded 20 %, which is 18 days for a 90-day certificate but only
    // 9 days for the 47-day certificates public CAs will issue from 2029: `renewBeforeDays` expresses the
    // margin in absolute days instead, and takes precedence when set.
    def willBeInvalidSoon(cert: Cert): Boolean = {
      val enriched       = cert.enrich()
      val globalInterval = new Interval(enriched.from, enriched.to)
      if (enriched.to.isBefore(DateTime.now())) {
        false
      } else if (globalInterval.toDurationMillis <= 0L) {
        true
      } else {
        val nowInterval      = new Interval(DateTime.now(), enriched.to)
        val percentage: Long = (nowInterval.toDurationMillis * 100) / globalInterval.toDurationMillis
        percentage < letsEncryptSettings.renewalThresholdPercentage(globalInterval.toDurationMillis)
      }
    }

    // The "[UNTIL EXPIRATION]" copy exists so that jwt verifiers can still validate tokens signed with the
    // previous key of a rotated keypair (they look the previous certificate up through the
    // "nextCertificate" metadata). A replaced TLS server certificate has no such role, so for let's
    // encrypt certificates the copy is pure garbage that nothing ever purges - hence the opt-in setting.
    def archiveOldCertificate(c: Cert): Future[Unit] = {
      if (c.letsEncrypt && letsEncryptSettings.deleteOldCertificatesAfterRenewal) {
        // drop the archive copies left behind by the previous renewals of this certificate too
        env.datastores.certificatesDataStore
          .findAll()
          .flatMap { all =>
            val obsolete = all
              .filter(_.entityMetadata.get("untilExpiration").contains("true"))
              .filter(_.entityMetadata.get("nextCertificate").contains(c.id))
              .map(_.id)
            if (obsolete.isEmpty) FastFuture.successful(())
            else env.datastores.certificatesDataStore.deleteByIds(obsolete).map(_ => ())
          }
      } else {
        c.copy(
          id = IdGenerator.token,
          name = "[UNTIL EXPIRATION] " + c.name,
          entityMetadata = c.entityMetadata ++ Map(
            "untilExpiration" -> "true",
            "nextCertificate" -> c.id
          )
        ).save()
          .map(_ => ())
      }
    }

    // Shared by the CA pass and the leaf pass: renew, and only once the renewal actually succeeded,
    // archive the previous certificate. The renewal alert is emitted by Cert.renew itself.
    def renewAll(renewable: Seq[Cert]): Future[Unit] = {
      Source(renewable.toList)
        .mapAsync(1) { c =>
          c.renew().flatMap {
            case Left(err) =>
              Cert.logger.error(s"error while renewing certificate ${c.id} (${c.name}) for ${c.domain}: $err")
              Alerts.send(CertRenewalFailedAlert(env.snowflakeGenerator.nextIdStr(), env.env, c, err))
              FastFuture.successful(())
            case Right(_)  => archiveOldCertificate(c)
          }
        }
        .runWith(Sink.ignore)
        .map(_ => ())
    }

    def renewCAs(certificates: Seq[Cert]): Future[Unit] = {
      renewAll(
        certificates
          .filter(_.notRevoked)
          .filter(_.autoRenew)
          .filter(cert => cert.ca)
          .filter(willBeInvalidSoon)
          .filterNot(c =>
            c.entityMetadata.get("untilExpiration").contains("true") || c.name.startsWith("[UNTIL EXPIRATION] ")
          )
      )
    }

    def renewNonCaCertificates(certificates: Seq[Cert]): Future[Unit] = {
      renewAll(
        certificates
          .filter(_.notRevoked)
          .filter(_.autoRenew)
          .filterNot(_.ca)
          .filter(willBeInvalidSoon)
          .filterNot(c =>
            c.entityMetadata.get("untilExpiration").contains("true") || c.name.startsWith("[UNTIL EXPIRATION] ")
          )
      )
    }

    def markExpiredCertsAsExpired(certificates: Seq[Cert]): Future[Unit] = {
      val expiredWithFlagCertificates = certificates
        .map(_.enrich())
        .filterNot(_.entityMetadata.get("expired").contains("true"))
      val expiredCertificates         = certificates
        .map(_.enrich())
        .filter(_.notRevoked)
        .filterNot { cert =>
          cert.from.isBefore(org.joda.time.DateTime.now()) && cert.to.isAfter(org.joda.time.DateTime.now())
        }
      for {
        _ <- Source(expiredCertificates.toList)
               .mapAsync(1) {
                 case c if c.entityMetadata.get("expired").contains("true") || c.name.startsWith("[EXPIRED] ")    =>
                   c.applyOn(d => d.save().map(_ => d))
                 case c if !(c.entityMetadata.get("expired").contains("true") || c.name.startsWith("[EXPIRED] ")) =>
                   c.copy(name = "[EXPIRED] " + c.name, entityMetadata = c.entityMetadata ++ Map("expired" -> "true"))
                     .applyOn(d => d.save().map(_ => d))
                 case other => throw new IllegalStateException(s"unreachable case: $other")
               }
               .map { c =>
                 Alerts.send(
                   CertExpiredAlert(
                     env.snowflakeGenerator.nextIdStr(),
                     env.env,
                     c
                   )
                 )
               }
               .runWith(Sink.ignore)
               .map(_ => ())
        _ <- Source(expiredWithFlagCertificates.toList)
               .filter { cert =>
                 cert.from.isBefore(org.joda.time.DateTime.now()) && cert.to.isAfter(org.joda.time.DateTime.now())
               }
               .mapAsync(1) { cert =>
                 cert
                   .copy(name = cert.name.replace("[EXPIRED] ", ""), entityMetadata = cert.entityMetadata - "expired")
                   .save()
               }
               .runWith(Sink.ignore)
               .map(_ => ())
      } yield ()
    }

    def alertAlmostExpiredCerts(certificates: Seq[Cert]): Future[Unit] = {
      val almostExpiredCertificates = certificates
        .filter(_.notRevoked)
        .filterNot(_.ca)
        .filter(willBeInvalidSoon)
        .filterNot(c =>
          c.entityMetadata.get("untilExpiration").contains("true") || c.name.startsWith("[UNTIL EXPIRATION] ")
        )
      almostExpiredCertificates.foreach { c =>
        Alerts.send(
          CertAlmostExpiredAlert(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            c
          )
        )
      }
      ().future
    }

    (for {
      certificates   <- findAll()
      _              <- markExpiredCertsAsExpired(certificates)
      _              <- renewCAs(certificates)
      ncertificates  <- findAll()
      _              <- renewNonCaCertificates(ncertificates)
      nncertificates <- findAll()
      _              <- alertAlmostExpiredCerts(nncertificates)
    } yield ()).andThen { case Failure(e) =>
      DynamicSSLEngineProvider.logger.error("error during the certificate renew job", e)
    }
  }

  def readCertOrKey(conf: Configuration, path: String, env: Env): Option[String] = {
    conf.getOptionalWithFileSupport[String](path).flatMap { cacert =>
      if (
        (cacert.contains(PemHeaders.BeginCertificate) && cacert.contains(PemHeaders.EndCertificate)) ||
        (cacert.contains(PemHeaders.BeginPrivateKey) && cacert.contains(PemHeaders.EndPrivateKey)) ||
        (cacert.contains(PemHeaders.BeginPrivateECKey) && cacert.contains(PemHeaders.EndPrivateECKey)) ||
        (cacert.contains(PemHeaders.BeginPrivateRSAKey) && cacert.contains(PemHeaders.EndPrivateRSAKey))
      ) {
        Some(cacert)
      } else {
        val file = new File(cacert)
        if (file.exists()) {
          val content = new String(java.nio.file.Files.readAllBytes(file.toPath))
          if (
            (content.contains(PemHeaders.BeginCertificate) && content.contains(PemHeaders.EndCertificate)) ||
            (content.contains(PemHeaders.BeginPrivateKey) && content.contains(PemHeaders.EndPrivateKey)) ||
            (content.contains(PemHeaders.BeginPrivateECKey) && content.contains(PemHeaders.EndPrivateECKey)) ||
            (content.contains(PemHeaders.BeginPrivateRSAKey) && content.contains(PemHeaders.EndPrivateRSAKey))
          ) {
            Some(content)
          } else {
            None
          }
        } else {
          None
        }
      }
    }
  }

  def importOneCert(
      name: String,
      conf: Configuration,
      caPath: String,
      certPath: String,
      keyPath: String,
      logger: Logger,
      id: Option[String] = None,
      importCa: Boolean
  )(using
      env: Env,
      ec: ExecutionContext
  ): Unit = {
    if (importCa) {
      readCertOrKey(conf, caPath, env).foreach { cacert =>
        val _cert = Cert(
          id = IdGenerator.uuid,
          name = "none",
          description = "none",
          chain = cacert,
          privateKey = "",
          caRef = None,
          ca = true,
          client = false,
          exposed = false,
          revoked = false
        ).enrich()
        val cert  = _cert.copy(name = _cert.domain, description = s"Certificate for ${_cert.subject}")
        findAll().map { certs =>
          val found = certs
            .map(_.enrich())
            .exists(c =>
              (c.signature.isDefined && c.signature == cert.signature) && (c.serialNumber.isDefined && c.serialNumber == cert.serialNumber)
            )
          if (!found) {
            cert.save()(using ec, env).andThen {
              case Success(e) => logger.info(s"successful import of ${name} !")
              case Failure(e) => logger.error(s"error while storing ${name} ...", e)
            }
          } else {
            logger.info(s"${name} already exists, canceling import")
          }
        }
      }
    }
    for {
      caContent   <- readCertOrKey(conf, caPath, env).orElse(Some(""))
      certContent <- readCertOrKey(conf, certPath, env)
      keyContent  <- readCertOrKey(conf, keyPath, env)
    } yield {
      logger.info(s"importing ${name} ...")
      val _cert = Cert(
        id = IdGenerator.uuid,
        name = "none",
        description = "none",
        chain = certContent + s"\n${caContent}",
        privateKey = keyContent,
        caRef = None,
        client = false,
        exposed = false,
        revoked = false
      ).enrich()
      val cert  = _cert.copy(name = _cert.domain, description = s"Certificate for ${_cert.subject}")
      findAll().map { certs =>
        val found = certs
          .map(_.enrich())
          .exists(c =>
            (c.signature.isDefined && c.signature == cert.signature) && (c.serialNumber.isDefined && c.serialNumber == cert.serialNumber)
          )
        if (!found) {
          cert.save()(using ec, env).andThen {
            case Success(e) => logger.info(s"successful import of ${name} !")
            case Failure(e) => logger.error(s"error while storing ${name} ...", e)
          }
        } else {
          logger.info(s"${name} already exists, canceling import")
        }
      }
    }
  }

  def importInitialCerts(logger: Logger)(using env: Env, ec: ExecutionContext) = {
    importOneCert(
      "root CA certificate",
      env.configuration,
      "otoroshi.ssl.rootCa.ca",
      "otoroshi.ssl.rootCa.cert",
      "otoroshi.ssl.rootCa.key",
      logger,
      Some(Cert.OtoroshiCA),
      env.configuration.getOptional[Boolean]("otoroshi.ssl.rootCa.importCa").getOrElse(false)
    )(using env, ec)
    importOneCert(
      "initial certificate",
      env.configuration,
      "otoroshi.ssl.initialCacert",
      "otoroshi.ssl.initialCert",
      "otoroshi.ssl.initialCertKey",
      logger,
      None,
      env.configuration.getOptional[Boolean]("otoroshi.ssl.initialCertImportCa").getOrElse(false)
    )(using env, ec)
    env.configuration
      .getOptionalWithFileSupport[Seq[Configuration]]("otoroshi.ssl.initialCerts")
      .getOrElse(Seq.empty[Configuration]).toSeq
      .zipWithIndex
      .foreach { case (conf, idx) =>
        importOneCert(
          s"initial certificate ${idx}",
          conf,
          "ca",
          "cert",
          "key",
          logger,
          None,
          conf.getOptional[Boolean]("importCa").getOrElse(false)
        )(using env, ec)
      }
  }

  def hasInitialCerts()(using env: Env, ec: ExecutionContext): Boolean = {
    val hasInitialCert  =
      env.configuration.betterHas("otoroshi.ssl.initialCert") &&
      env.configuration.betterHas("otoroshi.ssl.initialCertKey")
    val hasInitialCerts = env.configuration.betterHas("otoroshi.ssl.initialCerts")
    val hasRootCA       = env.configuration.betterHas("otoroshi.ssl.rootCa.cert") && env.configuration.betterHas(
      "otoroshi.ssl.rootCa.key"
    )
    hasInitialCert || hasInitialCerts || hasRootCA
  }

  /**
   * Local, in memory dedup of the generations in flight: several handshakes can reach the same not yet
   * existing autoCert domain at the same time, and each of them would otherwise run its own key generation
   * and save its own entity. The first caller owns the generation, the others share its future, so a herd
   * gets one certificate instead of one each. It holds per JVM: two instances of a cluster can still each
   * generate one, which the check against the certificates already in RAM closes once one of them is synced.
   */
  def autoGenerateCertificateForDomain(
      domain: String
  )(using env: Env, ec: ExecutionContext): Future[Option[Cert]] = {
    val key     = domain.trim.toLowerCase
    val promise = Promise[Option[Cert]]()
    // a generation that came back empty is remembered for a short while: an attempt that fails for a lasting
    // reason (a caRef pointing nowhere, a pki error, an unreadable ca) fails the same way for every
    // connection on that domain, and the expensive part - the key generation - may already have run. The
    // window is short on purpose: a domain refused because no route served it must start working shortly
    // after the route is created.
    val failedRecently = CertificateDataStore.autoCertLastFailures
      .getIfPresent(key)
      .exists(at => (System.currentTimeMillis() - at) < env.autoCertFailureCacheDuration.toMillis)
    if (failedRecently) {
      FastFuture.successful(None)
    } else
    Option(CertificateDataStore.autoCertGenerationsInFlight.putIfAbsent(key, promise.future)) match {
      case Some(inFlight) => inFlight
      case None           =>
        // capped, and refused rather than queued: the caller is a handshake blocked on this, so queueing
        // would only make everyone wait past their timeout, cpu already burned. A burst of distinct new
        // domains - a scan of random subdomains, or a deployment creating many routes at once - therefore
        // cannot hold more than `autoCertMaxConcurrentGenerations` server threads at a time.
        if (CertificateDataStore.autoCertGenerationsRunning.get() >= env.autoCertMaxConcurrentGenerations) {
          CertificateDataStore.autoCertGenerationsInFlight.remove(key, promise.future)
          DynamicSSLEngineProvider.logger.warn(
            s"too many certificate generations in flight, none started for '$domain' (otoroshi.ssl.autoCertMaxConcurrentGenerations)"
          )
          FastFuture.successful(None)
        } else {
          CertificateDataStore.autoCertGenerationsRunning.incrementAndGet()
          promise.completeWith(generateCertificateForDomain(domain))
          promise.future.andThen { outcome =>
            CertificateDataStore.autoCertGenerationsRunning.decrementAndGet()
            CertificateDataStore.autoCertGenerationsInFlight.remove(key, promise.future)
            // the cap is not recorded here: it is transient, and turning it into a lasting refusal would be
            // worse than the burst it protects from
            outcome match {
              case Success(Some(_)) => CertificateDataStore.autoCertLastFailures.invalidate(key)
              case _                =>
                CertificateDataStore.autoCertLastFailures.put(key, System.currentTimeMillis())
            }
          }
        }
    }
  }

  /**
   * Persists an auto generated certificate. A worker holds a local in memory datastore that is wiped at the
   * next state sync, so there the certificate is handed to the leader, which owns persistence: otherwise
   * every worker serves its own certificate for the domain and generates a new one as soon as its in memory
   * copy expires.
   *
   * The hand over to the leader is deliberately NOT awaited. This runs inside a handshake, behind a blocking
   * wait, and the call is a round trip with retries (worker.retries x worker.timeout): waiting for it would
   * let a slow or unreachable leader fail a handshake that has everything it needs. The certificate serves
   * the handshake in progress from `DynamicKeyManager.cache` and stays available from `autogenCerts`, so the
   * leader only has to catch up, in the background. `saveCertificate` logs and recovers its own failures.
   */
  private def persistAutoGeneratedCert(cert: Cert)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    if (env.clusterConfig.mode.isWorker) {
      // held until the synced state carries it, so an unreachable leader does not turn into a new key pair
      // for the same domain every time the in memory copy would have expired
      DynamicSSLEngineProvider.pendingLeaderCerts
        .put(cert.id, DynamicSSLEngineProvider.PendingLeaderCert(cert, System.currentTimeMillis()))
      val _ = env.clusterAgent.saveCertificate(cert)
      FastFuture.successful(())
    } else {
      cert.save().map(_ => ())
    }
  }

  private def withAutoCertCa[A](
      ref: String,
      domain: String
  )(f: Cert => Future[Option[A]])(using env: Env, ec: ExecutionContext): Future[Option[A]] = {
    env.datastores.certificatesDataStore.findById(ref).flatMap {
      case None     =>
        DynamicSSLEngineProvider.logger.error(s"CA cert not found to generate certificate for $domain")
        FastFuture.successful(None)
      case Some(ca) => f(ca)
    }
  }

  private def servesDomain(domain: String)(implicit env: Env): Boolean = {
    val lower = domain.trim.toLowerCase
    // lower == env.backOfficeHost.toLowerCase ||
    // lower == env.privateAppsHost.toLowerCase ||
    // lower == env.adminApiExposedHost.toLowerCase ||
    // lower == env.adminApiHost.toLowerCase ||
    env.proxyState.servesDomain(lower) ||
      env.proxyState
        .allTcpServices()
        .exists(s =>
          s.enabled && s.sni.enabled && s.rules.exists(r => otoroshi.tcp.TcpService.domainMatch(r.domain, lower))
        )
  }

  private def generateCertificateForDomain(
      domain: String
  )(using env: Env, ec: ExecutionContext): Future[Option[Cert]] = {
    val domainKey = domain.trim.toLowerCase
    env.datastores.globalConfigDataStore.latestSafe match {
      case None         => FastFuture.successful(None)
      case Some(config) => {
        config.autoCert match {
          case AutoCert(true, Some(ref), allowed, notAllowed, replyNicely) => {
            // decided before any i/o, so a domain that will be refused costs nothing but two regexes
            val isAllowed =
              !notAllowed.exists(p => otoroshi.utils.RegexPool.apply(p).matches(domain)) &&
              allowed.exists(p => RegexPool.apply(p).matches(domain))
            if (isAllowed) {
              if (env.autoCertOnlyForServedDomains && !servesDomain(domain)) {
                // an allowed pattern is usually a wildcard, so without this every sni matching it gets a
                // certificate generated AND persisted, with autoRenew on: a scan of random subdomains
                // would grow the fleet for good, and a bigger fleet slows every context rebuild down.
                DynamicSSLEngineProvider.logger.warn(
                  s"no route serves '$domain', no certificate generated for it (otoroshi.ssl.autoCertOnlyForServedDomains)"
                )
                FastFuture.successful(None)
              } else {
                // from RAM rather than through a findAll(): this runs inside a handshake, where reading
                // the whole fleet from the datastore costs a read and a parse per certificate.
                // DynamicSSLEngineProvider.certificates is the proxy state merged with what has been
                // generated since, which is also what the key manager serves from.
                DynamicSSLEngineProvider.certificates.values.toSeq
                  .find(c => (c.sans :+ c.domain).contains(domain)) match {
                  case Some(_) => FastFuture.successful(None)
                  case _       =>
                    withAutoCertCa(ref, domain) { ca =>
                      env.pki
                        .genCert(
                          GenCsrQuery(
                            hosts = Seq(domain),
                            subject = Some(
                              s"CN=$domain,OU=Auto Generated Certificates, OU=Otoroshi Certificates, O=Otoroshi"
                            )
                          ),
                          ca.certificate.get,
                          ca.certificates.tail,
                          ca.cryptoKeyPair.getPrivate
                        )
                        .flatMap {
                          case Left(err)   =>
                            DynamicSSLEngineProvider.logger
                              .error(s"error while generating certificate for $domain: $err")
                            FastFuture.successful(None)
                          case Right(resp) => {
                            val generated = resp.toCert
                              .copy(
                                name = s"Certificate for $domain",
                                description = s"Auto Generated Certificate for $domain",
                                autoRenew = true
                              )
                            persistAutoGeneratedCert(generated).map(_ => Some(generated))
                          }
                        }
                    }
                }
              }
            } else if (replyNicely) {
              // the certificate of this branch carries a NotAllowedCert subject, so the handshake succeeds
              // and routeRequest answers a clean http error instead of a tls failure. It is persisted
              // nowhere, hence a cache of its own: without it every connection on an unknown domain
              // generates a key pair again, which is what a scan of random subdomains does.
              CertificateDataStore.notAllowedCerts.getIfPresent(domainKey) match {
                case Some(cached) => FastFuture.successful(Some(cached))
                case None         =>
                  withAutoCertCa(ref, domain) { ca =>
                    env.pki
                      .genCert(
                        GenCsrQuery(
                          hosts = Seq(domain),
                          subject = Some(SSLSessionJavaHelper.BadDN)
                        ),
                        ca.certificate.get,
                        ca.certificates.tail,
                        ca.cryptoKeyPair.getPrivate
                      )
                      .flatMap {
                        case Left(err)   =>
                          DynamicSSLEngineProvider.logger.error(s"error while generating certificate for $domain: $err")
                          FastFuture.successful(None)
                        case Right(resp) => {
                          val cert = resp.toCert
                            .copy(
                              name = s"Certificate for $domain",
                              description = s"Auto Generated Certificate for $domain",
                              autoRenew = true
                            )
                          CertificateDataStore.notAllowedCerts.put(domainKey, cert)
                          FastFuture.successful(Some(cert))
                        }
                      }
                  }
              }
            } else {
              FastFuture.successful(None)
            }
          }
          case _                                                           => FastFuture.successful(None)
        }
      }
    }
  }

  def jautoGenerateCertificateForDomain(domain: String, env: Env): Option[Cert] = {
    import scala.concurrent.duration.*
    Try {
      // TODO: blocking ec
      implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
      implicit val ev: otoroshi.env.Env = env
      // AWAIT: valid
      Await.result(
        env.datastores.certificatesDataStore.autoGenerateCertificateForDomain(domain),
        env.autoCertGenerationTimeout
      )
    } match {
      case Failure(e)   => None
      case Success(opt) => opt
    }
  }
}

object DynamicSSLEngineProvider {

  import org.bouncycastle.jce.provider.BouncyCastleProvider
  import java.security.Security

  val bouncyCastleProvider = new BouncyCastleProvider()
  Security.addProvider(bouncyCastleProvider)

  type KeyStoreError = String

  private val EMPTY_PASSWORD: Array[Char] = Array.emptyCharArray

  val logger = Logger("otoroshi-ssl-provider")

  private[ssl] val CERT_PATTERN: Pattern = Pattern.compile(
    "-+BEGIN\\s+.*CERTIFICATE[^-]*-+(?:\\s|\\r|\\n)+" + // Header
    "([a-z0-9+/=\\r\\n]+)" +                            // Base64 text
    "-+END\\s+.*CERTIFICATE[^-]*-+", // Footer
    CASE_INSENSITIVE
  )

  val PRIVATE_KEY_PATTERN: Pattern = Pattern.compile(
    "-+BEGIN\\s+.*PRIVATE\\s+KEY[^-]*-+(?:\\s|\\r|\\n)+" + "([a-z0-9+/=\\r\\n]+)" + "-+END\\s+.*PRIVATE\\s+KEY[^-]*-+",
    CASE_INSENSITIVE
  )
  val PUBLIC_KEY_PATTERN: Pattern  = Pattern.compile(
    "-+BEGIN\\s+.*PUBLIC\\s+KEY[^-]*-+(?:\\s|\\r|\\n)+" + "([a-z0-9+/=\\r\\n]+)" + "-+END\\s+.*PUBLIC\\s+KEY[^-]*-+",
    CASE_INSENSITIVE
  )

  val autogenCerts                = Scaffeine().expireAfterWrite(5.minutes).maximumSize(1000).build[String, Cert]()
  // certificates a worker generated and could not hand over to the leader yet. No expiry, unlike
  // autogenCerts: on a worker nothing else holds them (its datastore is wiped at every state sync), so
  // letting them go while the leader is unreachable would have the next handshake generate another key pair
  // for the same domain, again and again. Entries leave when the synced state carries them, or by eviction.
  private[ssl] case class PendingLeaderCert(cert: Cert, lastAttempt: Long)
  private[ssl] val pendingLeaderCerts =
    Scaffeine().maximumSize(1000).build[String, PendingLeaderCert]()
  val _ocspProjectionCertificates = new UnboundedTrieMap[java.math.BigInteger, OCSPCertProjection]()

  private def allUnrevokedCertMap: TrieMap[String, Cert] = {
    val datastoreCerts = getCurrentEnv().proxyState.allCertificatesMap().filter(_._2.notRevoked)
    val genCerts       = autogenCerts.asMap()
    val pendingCerts   = pendingLeaderCerts.asMap().view.mapValues(_.cert).toMap
    new UnboundedTrieMap[String, Cert]().++=(datastoreCerts).++=(genCerts).++=(pendingCerts)
  }
  private def allUnrevokedCertSeq: Seq[Cert] = allUnrevokedCertMap.values.toSeq

  def certificates: TrieMap[String, Cert] = allUnrevokedCertMap // _certificates.filter(_._2.notRevoked)

  // one dedicated daemon thread for every context rebuild: the work is CPU heavy (it re-parses the whole
  // certificate fleet) and must never run on a thread that handles a handshake or a request
  private lazy val rebuildExecutor           = Executors.newSingleThreadExecutor { (r: Runnable) =>
    val thread = new Thread(r, "otoroshi-tls-context-rebuild")
    thread.setDaemon(true)
    thread
  }
  private val rebuildPending                 = new AtomicBoolean(false)
  private val lastFingerprint                = new AtomicReference[String]("")
  private lazy val firstSetupDone            = new AtomicBoolean(false)
  private lazy val currentKeyManagerServer   = new AtomicReference[KeyManager](null)
  private lazy val currentTrustManagerServer = new AtomicReference[TrustManager](null)
  private lazy val currentContextServer      = new AtomicReference[SSLContext](setupContext(FakeHasMetrics, true, Seq.empty))
  private lazy val currentContextClient      = new AtomicReference[SSLContext](setupContext(FakeHasMetrics, true, Seq.empty))
  private lazy val currentSslConfigSettings  = new AtomicReference[SSLConfigSettings](null)
  private val currentEnv                     = new AtomicReference[Env](null)
  private val defaultSslContext              = SSLContext.getDefault

  def isFirstSetupDone: Boolean = firstSetupDone.get()

  def setCurrentEnv(env: Env): Unit = {
    currentEnv.set(env)
  }

  def getCurrentEnv(): Env = {
    currentEnv.get()
  }

  private def setupContext(env: HasMetrics, includeJdkCa: Boolean, trustedCerts: Seq[String]): SSLContext = {
    setupContextAndManagers(env, includeJdkCa, trustedCerts)._1
  }

  def setupContextAndManagers(
      env: HasMetrics,
      includeJdkCa: Boolean,
      trustedCerts: Seq[String]
  ): (SSLContext, KeyManager, TrustManager) =
    env.metrics.withTimer("otoroshi.core.tls.setup-global-context") {

      val certificates                               = allUnrevokedCertMap // _certificates.filter(_._2.notRevoked)
      val trustedCertificates: TrieMap[String, Cert] = if (trustedCerts.nonEmpty) {
        new UnboundedTrieMap[String, Cert]() ++ trustedCerts
          // .flatMap(k => _certificates.get(k))
          .flatMap(k => allUnrevokedCertMap.get(k))
          .filter(_.notRevoked)
          .map(c => (c.id, c))
          .toMap
      } else {
        allUnrevokedCertMap // _certificates.filter(_._2.notRevoked)
      }

      // println(s"building context with ${trustedCertificates.size} trusted certificates")

      val optEnv = Option(currentEnv.get)

      val trustAll: Boolean =
        optEnv
          .flatMap(e => e.configuration.getOptionalWithFileSupport[Boolean]("otoroshi.ssl.trust.all"))
          .getOrElse(false)

      val (cacertPath, cacertPassword) = jdkCacertsLocation(optEnv)

      val dumpPath: Option[String] =
        optEnv.flatMap(e => e.configuration.getOptionalWithFileSupport[String]("play.server.https.keyStoreDumpPath"))

      if (logger.isDebugEnabled) logger.debug("Setting up SSL Context ")
      val sslContext: SSLContext               = SSLContext.getInstance("TLS")
      val keyStore: KeyStore                   = createKeyStore(certificates.values.toSeq)        //.filterNot(_.ca))
      val trustedKeyStore: KeyStore            = createKeyStore(trustedCertificates.values.toSeq) //.filterNot(_.ca))
      dumpPath.foreach { path =>
        if (logger.isDebugEnabled) logger.debug(s"Dumping keystore at $dumpPath")
        keyStore.store(new FileOutputStream(path), EMPTY_PASSWORD)
      }
      val keyManagerFactory: KeyManagerFactory =
        Try(KeyManagerFactory.getInstance("X509")).orElse(Try(KeyManagerFactory.getInstance("SunX509"))).get
      keyManagerFactory.init(keyStore, EMPTY_PASSWORD)

      val trustedkeyManagerFactory: KeyManagerFactory =
        Try(KeyManagerFactory.getInstance("X509")).orElse(Try(KeyManagerFactory.getInstance("SunX509"))).get
      trustedkeyManagerFactory.init(trustedKeyStore, EMPTY_PASSWORD)

      if (logger.isDebugEnabled) logger.debug("SSL Context init ...")
      val keyManagers: Array[KeyManager] = keyManagerFactory.getKeyManagers.map { m =>
        KeyManagerCompatibility.keyManager(
          () => certificates.values.toSeq,
          false,
          m.asInstanceOf[X509KeyManager],
          optEnv.get
        ) // new X509KeyManagerSnitch(m.asInstanceOf[X509KeyManager]).asInstanceOf[KeyManager]
      }
      val strictServerValidation         = optEnv.exists(_.strictBackendServerValidation)
      val tm: Array[TrustManager]        =
        if (strictServerValidation && trustAll) {
          Array[TrustManager](new VeryNiceTrustManager(Seq.empty[X509TrustManager]))
        } else {
          optEnv
            .flatMap(e =>
              e.configuration.getOptionalWithFileSupport[Boolean]("play.server.https.trustStore.noCaVerification")
            )
            .map {
              case true                   => Array[TrustManager](noCATrustManager)
              case false if includeJdkCa  => createTrustStoreWithJdkCAs(trustedKeyStore, cacertPath, cacertPassword)
              case false if !includeJdkCa => createTrustStore(trustedKeyStore)
              case other                  => throw new IllegalStateException(s"unreachable case: $other")
            }
            .getOrElse {
              if (trustAll) {
                Array[TrustManager](new VeryNiceTrustManager(Seq.empty[X509TrustManager]))
              } else if (includeJdkCa) {
                createTrustStoreWithJdkCAs(trustedKeyStore, cacertPath, cacertPassword)
              } else {
                createTrustStore(trustedKeyStore)
              }
            }
        }

      sslContext.init(keyManagers, tm, null)
      // dumpPath match {
      //   case Some(path) => {
      //     currentSslConfigSettings.set(
      //       SSLConfigSettings()
      //       //.withHostnameVerifierClass(classOf[OtoroshiHostnameVerifier])
      //         .withKeyManagerConfig(
      //           KeyManagerConfig().withKeyStoreConfigs(
      //             List(KeyStoreConfig(None, Some(path)).withPassword(Some(String.valueOf(EMPTY_PASSWORD))))
      //           )
      //         )
      //         .withTrustManagerConfig(
      //           TrustManagerConfig().withTrustStoreConfigs(
      //             certificates.values.toList.map(c => TrustStoreConfig(Option(c.chain).map(_.trim), None))
      //           )
      //         )
      //     )
      //   }
      //   case None => {
      //     currentSslConfigSettings.set(
      //       SSLConfigSettings()
      //       //.withHostnameVerifierClass(classOf[OtoroshiHostnameVerifier])
      //         .withKeyManagerConfig(
      //           KeyManagerConfig().withKeyStoreConfigs(
      //             certificates.values.toList.map(c => KeyStoreConfig(Option(c.chain).map(_.trim), None))
      //           )
      //         )
      //         .withTrustManagerConfig(
      //           TrustManagerConfig().withTrustStoreConfigs(
      //             certificates.values.toList.map(c => TrustStoreConfig(Option(c.chain).map(_.trim), None))
      //           )
      //         )
      //     )
      //   }
      // }
      if (logger.isDebugEnabled) logger.debug(s"SSL Context init done ! (${keyStore.size()})")
      SSLContext.setDefault(sslContext)
      (sslContext, keyManagers.head, tm.head)
    }

  /*
  def setupSslContextFor(cert: Cert, env: Env): SSLContext =
    env.metrics.withTimer("otoroshi.core.tls.setup-single-context") {

      val optEnv = Option(currentEnv.get)

      val trustAll: Boolean =
        optEnv.flatMap(e => e.configuration.getOptionalWithFileSupport[Boolean]("otoroshi.ssl.trust.all")).getOrElse(false)

      val cacertPath = optEnv
        .flatMap(e => e.configuration.getOptionalWithFileSupport[String]("otoroshi.ssl.cacert.path"))
        .map(
          path =>
            path
              .replace("${JAVA_HOME}", System.getProperty("java.home"))
              .replace("$JAVA_HOME", System.getProperty("java.home"))
        )
        .getOrElse(System.getProperty("java.home") + "/lib/security/cacerts")

      val cacertPassword = optEnv
        .flatMap(e => e.configuration.getOptionalWithFileSupport[String]("otoroshi.ssl.cacert.password"))
        .getOrElse("changeit")

      logger.debug("Setting up SSL Context ")
      val sslContext: SSLContext = SSLContext.getInstance("TLS")
      val keyStore: KeyStore     = createKeyStore(Seq(cert))

      val keyManagerFactory: KeyManagerFactory =
        Try(KeyManagerFactory.getInstance("X509")).orElse(Try(KeyManagerFactory.getInstance("SunX509"))).get
      keyManagerFactory.init(keyStore, EMPTY_PASSWORD)
      logger.debug("SSL Context init ...")
      val keyManagers: Array[KeyManager] = keyManagerFactory.getKeyManagers.map(
        m => new X509KeyManagerSnitch(m.asInstanceOf[X509KeyManager]).asInstanceOf[KeyManager]
      )
      val tm: Array[TrustManager] =
      optEnv.flatMap(e => e.configuration.getOptionalWithFileSupport[Boolean]("play.server.https.trustStore.noCaVerification")).map {
        case true  => Array[TrustManager](noCATrustManager)
        case false => createTrustStore(keyStore, cacertPath, cacertPassword)
      } getOrElse {
        if (trustAll) {
          Array[TrustManager](
            new VeryNiceTrustManager(Seq.empty[X509TrustManager])
          )
        } else {
          createTrustStore(keyStore, cacertPath, cacertPassword)
        }
      }

      sslContext.init(keyManagers, tm, null)
      logger.debug(s"SSL Context init done ! (${keyStore.size()})")
      SSLContext.setDefault(sslContext)
      sslContext
    }
   */

  def setupSslContextFor(
      _certs: Seq[Cert],
      _trustedCerts: Seq[Cert],
      forceTrustAll: Boolean,
      client: Boolean,
      env: Env
  ): SSLContext = setupSslContextForWithManagers(_certs, _trustedCerts, forceTrustAll, client, env)._1

  def setupSslContextForWithManagers(
      _certs: Seq[Cert],
      _trustedCerts: Seq[Cert],
      forceTrustAll: Boolean,
      client: Boolean,
      env: Env
  ): (SSLContext, KeyManager, TrustManager) =
    env.metrics.withTimer("otoroshi.core.tls.setup-single-context") {

      val includeJdkCa: Boolean = if (client) {
        env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaClient).getOrElse(true)
      } else {
        env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaServer).getOrElse(true)
      }

      val certs        = _certs.filter(_.notRevoked)
      val trustedCerts = _trustedCerts.filter(_.notRevoked)

      val optEnv = Option(env)

      val trustAll: Boolean =
        if (forceTrustAll) true
        else
          optEnv
            .flatMap(e => e.configuration.getOptionalWithFileSupport[Boolean]("otoroshi.ssl.trust.all"))
            .getOrElse(false)

      val (cacertPath, cacertPassword) = jdkCacertsLocation(optEnv)

      if (logger.isDebugEnabled) logger.debug("Setting up SSL Context ")
      val sslContext: SSLContext               = SSLContext.getInstance("TLS")
      val keyStore1: KeyStore                  = createKeyStore(certs)
      val keyManagerFactory: KeyManagerFactory =
        Try(KeyManagerFactory.getInstance("X509")).orElse(Try(KeyManagerFactory.getInstance("SunX509"))).get
      keyManagerFactory.init(keyStore1, EMPTY_PASSWORD)
      if (logger.isDebugEnabled) logger.debug("SSL Context init ...")
      val keyManagers: Array[KeyManager]       = keyManagerFactory.getKeyManagers.map(m =>
        KeyManagerCompatibility.keyManager(
          () => certs,
          client,
          m.asInstanceOf[X509KeyManager],
          optEnv.get
        ) // new X509KeyManagerSnitch(m.asInstanceOf[X509KeyManager]).asInstanceOf[KeyManager]
      )

      val keyStore2: KeyStore     = if (trustedCerts.nonEmpty) createKeyStore(trustedCerts) else keyStore1
      // when the strict flag is ON, trustAll takes precedence over every other trust setting; otherwise
      // the behaviour is exactly the historical one.
      val strictServerValidation  = optEnv.exists(_.strictBackendServerValidation)
      val tm: Array[TrustManager] =
        if (strictServerValidation && trustAll) {
          Array[TrustManager](new VeryNiceTrustManager(Seq.empty[X509TrustManager]))
        } else {
          optEnv
            .flatMap(e =>
              e.configuration.getOptionalWithFileSupport[Boolean]("play.server.https.trustStore.noCaVerification")
            )
            .map {
              case true                   => Array[TrustManager](noCATrustManager)
              case false if includeJdkCa  => createTrustStoreWithJdkCAs(keyStore2, cacertPath, cacertPassword)
              case false if !includeJdkCa => createTrustStore(keyStore2)
              case other                  => throw new IllegalStateException(s"unreachable case: $other")
            }
            .getOrElse {
              if (trustAll) {
                Array[TrustManager](new VeryNiceTrustManager(Seq.empty[X509TrustManager]))
              } else if (includeJdkCa) {
                createTrustStoreWithJdkCAs(keyStore2, cacertPath, cacertPassword)
              } else {
                createTrustStore(keyStore2)
              }
            }
        }

      sslContext.init(keyManagers, tm, null)
      if (logger.isDebugEnabled) logger.debug(s"SSL Context init done ! (${keyStore1.size()} - ${keyStore2.size()})")
      SSLContext.setDefault(sslContext)
      (sslContext, keyManagers.head, tm.head)
    }

  /**
   * Ticks the hand over of the certificates a worker generated: drops those the synced state now carries -
   * the leader accepted them - and pushes the others again, with a floor between two attempts. Called from
   * the certificate datastore sync loop, so it runs on every node but only does something on a worker.
   */
  def syncPendingLeaderCerts(env: Env): Unit = {
    if (env.clusterConfig.mode.isWorker && pendingLeaderCerts.estimatedSize() > 0L) {
      val now = System.currentTimeMillis()
      pendingLeaderCerts.asMap().foreach { case (id, pending) =>
        if (env.proxyState.certificate(id).isDefined) {
          pendingLeaderCerts.invalidate(id)
        } else if ((now - pending.lastAttempt) > env.autoCertLeaderRetryEvery.toMillis) {
          pendingLeaderCerts.put(id, pending.copy(lastAttempt = now))
          val _ = env.clusterAgent.saveCertificate(pending.cert)
        }
      }
    }
  }

  def currentServerKeyManager   = currentKeyManagerServer.get()
  def currentServerTrustManager = currentTrustManagerServer.get()
  def currentServer             = currentContextServer.get()
  def currentClient             = currentContextClient.get()

  def sslConfigSettings: SSLConfigSettings = currentSslConfigSettings.get()

  def getHostNames(): Seq[String] = {
    getCurrentEnv().proxyState.allCertificates().filter(_.notRevoked).map(_.domain).distinct
    // _certificates.values.filter(_.notRevoked).map(_.domain).toSet.toSeq
  }

  /** adds auto generated certificates (autoCert) and asks for a rebuild. Called from the handshake path, so
    * the rebuild is asynchronous: the handshake in progress reads its certificate from
    * `DynamicKeyManager.cache`, which the caller populates, and does not need the new contexts.
    */
  def addCertificates(certs: Seq[Cert], env: Env): Unit = {
    certs.filter(_.notRevoked).foreach(crt => autogenCerts.put(crt.id, crt))
    requestRebuild(env, force = true, sync = false)
  }

  /** the periodic entry point (state loader job, certificate datastore loop). Rebuilds only when the
    * certificates or the tls settings actually changed, and never on the calling thread.
    */
  def setCertificates(env: Env): Unit = requestRebuild(env, force = false, sync = false)

  /** rebuilds unconditionally and synchronously: for callers that expect the new contexts to be installed
    * when this returns.
    */
  def forceUpdate(env: Env): Unit = requestRebuild(env, force = true, sync = true)

  /**
   * Everything the contexts are built from, hashed, so that a rebuild happens exactly when one of those
   * inputs moved. `validNow` is part of it because the certificate index filters on validity: it is what
   * makes a certificate that expires, or that becomes valid, trigger a rebuild on its own.
   */
  private def contextsFingerprint(env: Env): String = {
    val now         = System.currentTimeMillis()
    val tlsSettings = env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings)
    val certs       = allUnrevokedCertMap.values.toSeq
      .sortBy(_.id)
      .map { c =>
        val validNow = c.from.getMillis <= now && c.to.getMillis >= now
        s"${c.id}|${c.contentHash}|${c.revoked}|${c.client}|${c.ca}|${c.keypair}|$validNow|${c.location.tenant.value}"
      }
    val (cacertPath, _) = jdkCacertsLocation(Option(env))
    val settings        = Seq(
      tlsSettings.map(_.includeJdkCaServer).getOrElse(true).toString,
      tlsSettings.map(_.includeJdkCaClient).getOrElse(true).toString,
      tlsSettings.map(_.trustedCAsServerWithLocalCAs(env)).getOrElse(Seq.empty).mkString(","),
      // the trust managers are strict or not when they are built
      env.strictBackendServerValidation.toString,
      jdkCacertsFingerprint(cacertPath)
    )
    Hashing.sha256().hashString((certs ++ settings).mkString("\n"), StandardCharsets.UTF_8).toString
  }

  // what an organization trusts, by organization and state of the certificates: none when the handshake already decided
  private val organizationTrustManagers =
    Scaffeine().maximumSize(1000).expireAfterAccess(1.hour).build[String, Option[Seq[X509TrustManager]]]()

  private def isReadableBy(tenant: TenantId, cert: Cert): Boolean = {
    val owner = cert.location.tenant
    owner == tenant || owner == TenantId.all ||
    // the authorities otoroshi made for the whole instance
    (owner == TenantId.default && (cert.id == Cert.OtoroshiCA || cert.id == Cert.OtoroshiIntermediateCA))
  }

  private def trustManagersOf(tenant: TenantId, env: Env): Option[Seq[X509TrustManager]] = {
    val tlsSettings      = env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings)
    val (mine, others)   = allUnrevokedCertMap.values.toSeq.partition(isReadableBy(tenant, _))
    val config           = env.configuration
    // no chain is validated by the handshake then, whoever signed it
    val validatesNothing = !env.strictBackendServerValidation ||
      config.getOptionalWithFileSupport[Boolean]("otoroshi.ssl.trust.all").getOrElse(false) ||
      config.getOptionalWithFileSupport[Boolean]("play.server.https.trustStore.noCaVerification").getOrElse(false)
    // an admin of the instance named the authorities every organization trusts
    val named            = tlsSettings.exists(_.trustedCAsServerWithLocalCAs(env).nonEmpty)
    if (validatesNothing || named || others.isEmpty) {
      None
    } else {
      val keyStore                     = KeyStore.getInstance("JKS")
      keyStore.load(null, null)
      // like the trust store of the listener: every certificate of a bundle, the first one of a chain with its key
      mine
        .flatMap(cert => if (cert.ca || cert.privateKey.trim.isEmpty) cert.certificates else cert.certificate.toSeq)
        .zipWithIndex
        .foreach { case (c, idx) => keyStore.setCertificateEntry(s"trusted-$idx", c) }
      val factory                      = TrustManagerFactory.getInstance("SunX509")
      factory.init(keyStore)
      val (cacertPath, cacertPassword) = jdkCacertsLocation(Option(env))
      Some(
        factory.getTrustManagers.collect { case m: X509TrustManager => m }.toSeq ++
        (if (tlsSettings.forall(_.includeJdkCaServer)) jdkCaTrustManagers(cacertPath, cacertPassword) else Seq.empty)
      )
    }
  }

  /**
   * Without a list of trusted authorities, the listener trusts the certificates of every organization. Whether the
   * chain of a client is trusted with the certificates that a given organization can read too: its own ones, the ones
   * of every organization (`*`), the authorities of otoroshi, and the ones of the jdk when the listener trusts them.
   */
  def isClientTrustedBy(tenant: TenantId, chain: Seq[X509Certificate], env: Env): Boolean =
    organizationTrustManagers
      .get(s"${tenant.value}|${lastFingerprint.get()}", _ => trustManagersOf(tenant, env))
      .forall { managers =>
        // the kind of key exchange, only read for servers
        chain.nonEmpty && managers.exists(m => Try(m.checkClientTrusted(chain.toArray, "UNKNOWN")).isSuccess)
      }

  /**
   * The global settings a client context built by `setupSslContextForWithManagers` depends on, besides its
   * certificates. The caches of those contexts kept per tls identity (ws client tls identities, http3 client) add it
   * to their keys, so that a change of these settings is applied to the identities that already called a backend.
   */
  def clientContextSettingsKey(env: Env): String = {
    val includeJdkCa =
      env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaClient).getOrElse(true)
    s"includeJdkCa=$includeJdkCa|strict=${env.strictBackendServerValidation}"
  }

  /**
   * Single funnel for every rebuild trigger. A rebuild re-parses every certificate and every private key,
   * so it belongs on a thread that serves no traffic, and it is worth skipping altogether when the inputs
   * are unchanged. One dedicated thread does the work and `rebuildPending` collapses the triggers that
   * arrive while it runs, which also serializes the state loader job, the certificate datastore loop and
   * the autoCert path, so that a rebuild cannot install an older state over a newer one.
   */
  private def requestRebuild(env: Env, force: Boolean, sync: Boolean): Unit = {
    if (currentEnv.get() == null) {
      // the certificates are read through the env that the Env registers a moment after boot (setCurrentEnv),
      // and the certificate datastore loop can fire before that: there is nothing to build from yet. The state
      // loader job only starts after the registration, and its first sync does the first build
      ()
    } else if (sync || !firstSetupDone.get()) {
      // the first build must be in place before the listeners serve anything (isFirstSetupDone gates
      // readiness), and forceUpdate is an explicit action whose caller waits for the result
      Try(rebuildContexts(env, contextsFingerprint(env))) match {
        case Failure(e) => logger.error("error while building the tls contexts", e)
        case Success(_) => ()
      }
    } else if (rebuildPending.compareAndSet(false, true)) {
      rebuildExecutor.execute(() => {
        // released before the work: a change landing from now on queues exactly one more rebuild
        rebuildPending.set(false)
        Try {
          val fingerprint = contextsFingerprint(env)
          if (force || fingerprint != lastFingerprint.get()) rebuildContexts(env, fingerprint)
        } match {
          case Failure(e) => logger.error("error while rebuilding the tls contexts, keeping the previous ones", e)
          case Success(_) => ()
        }
      })
    }
  }

  private def rebuildContexts(env: Env, fingerprint: String): Unit = {
    allUnrevokedCertSeq
      .filter(r => r.serialNumberLng.isDefined && CertParentHelper.fromOtoroshiRootCa(r.certificate.get))
      // the validity is the one of the chain, whatever wrote the certificate
      .map(Cert.enrichedWhenReadable)
      .foreach(crt =>
        _ocspProjectionCertificates.put(
          crt.serialNumberLng.get,
          OCSPCertProjection(
            crt.revoked,
            crt.isValid,
            crt.expired,
            crt.entityMetadata.getOrElse("revocationReason", "VALID"),
            crt.from.toDate,
            crt.to.toDate
          )
        )
      )
    val ctxClient                                         = setupContext(
      env,
      env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaClient).getOrElse(true),
      env.datastores.globalConfigDataStore.latestSafe
        .map(_.tlsSettings.trustedCAsServerWithLocalCAs(env))
        .getOrElse(Seq.empty).toSeq
    )
    val (ctxServer, keyManagerServer, trustManagerServer) = setupContextAndManagers(
      env,
      env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaServer).getOrElse(true),
      env.datastores.globalConfigDataStore.latestSafe
        .map(_.tlsSettings.trustedCAsServerWithLocalCAs(env))
        .getOrElse(Seq.empty).toSeq
    )
    currentContextClient.set(ctxClient)
    currentContextServer.set(ctxServer)
    currentKeyManagerServer.set(keyManagerServer)
    currentTrustManagerServer.set(trustManagerServer)
    // the per-domain cache holds certificates picked by the previous manager, drop them with it
    DynamicKeyManager.cache.invalidateAll()
    lastFingerprint.set(fingerprint)
    firstSetupDone.compareAndSet(false, true)
  }

  def createKeyStore(certificates: Seq[Cert]): KeyStore = {

    import SSLImplicits.*

    if (logger.isDebugEnabled) logger.debug(s"Creating keystore ...")
    val keyStore: KeyStore = KeyStore.getInstance("JKS")
    keyStore.load(null, null)
    certificates.foreach {
      case cert if cert.ca                      => {
        // a CA certificate can be a bundle of several CAs to trust, like a kubernetes service account `ca.crt`
        cert.certificates.foreach(certificate => addTrustedCertificateEntry(keyStore, "ca-", certificate))
      }
      case cert if cert.privateKey.trim.isEmpty => {
        cert.certificate.foreach { certificate =>
          val certificateChain: Seq[X509Certificate] = readCertificateChain(cert.domain, cert.cleanChain)
          val domain                                 = Try {
            certificateChain.head.maybeDomain.getOrElse(cert.domain)
          }.toOption.getOrElse(cert.domain)
          // not sure it's actually needed
          if (!keyStore.containsAlias(domain)) {
            keyStore.setCertificateEntry(domain, certificate)
          }
          // Handle SANs, not sure it's actually needed
          cert.sans
            .filter(name => !keyStore.containsAlias(name))
            .foreach(name => {
              keyStore.setCertificateEntry(name, certificate)
            })
          // every certificate of the pem is trusted, not only the first one (whose domain alias may also be taken)
          certificateChain.foreach(c => addTrustedCertificateEntry(keyStore, "trusted-", c))
        }
      }
      case cert                                 => {
        cert.certificate.foreach { certificate =>
          Try {
            readPrivateKeyUniversal(cert.domain, cert.privateKey, cert.password).foreach { (key: PrivateKey) =>
              // val key: PrivateKey = readPrivateKey(encodedKeySpec)
              val certificateChain: Seq[X509Certificate] = readCertificateChain(cert.domain, cert.cleanChain)
              if (certificateChain.isEmpty) {
                logger.error(s"[${cert.id}] Certificate file does not contain any certificates :(")
              } else {
                if (logger.isDebugEnabled)
                  logger.debug(s"Adding entry for ${cert.domain} with chain of ${certificateChain.size}")
                val domain = Try {
                  certificateChain.head.maybeDomain.getOrElse(cert.domain)
                }.toOption.getOrElse(cert.domain)
                keyStore.setKeyEntry(
                  if (cert.client) "client-cert-" + certificate.getSerialNumber.toString(16) else domain,
                  key,
                  "".toCharArray,
                  certificateChain.toArray[java.security.cert.Certificate]
                )

                // Handle SANs
                if (!cert.client) {
                  cert.sans
                    .filter(name => !keyStore.containsAlias(name))
                    .foreach { name =>
                      keyStore.setKeyEntry(
                        name,
                        key,
                        "".toCharArray,
                        certificateChain.toArray[java.security.cert.Certificate]
                      )
                    }
                }

                certificateChain.tail.foreach(c => addTrustedCertificateEntry(keyStore, "ca-", c))
              }
            }
          } match {
            case Failure(e) => logger.error(s"Error while handling certificate: ${cert.name}: " + e.getMessage, e)
            case Success(e) =>
          }
        }
      }
    }
    keyStore
  }

  // A serial number is only unique per issuer (older kubeadm versions even created every cluster CA with the serial
  // number 0), so when another certificate already holds the serial based alias, its fingerprint is appended.
  private def addTrustedCertificateEntry(keyStore: KeyStore, prefix: String, certificate: X509Certificate): Unit = {
    val alias    = prefix + certificate.getSerialNumber.toString(16)
    val existing = keyStore.getCertificate(alias)
    if (existing == null) {
      keyStore.setCertificateEntry(alias, certificate)
    } else if (existing != certificate) {
      val uniqueAlias = alias + "-" + DigestUtils.sha256Hex(certificate.getEncoded)
      if (!keyStore.containsAlias(uniqueAlias)) {
        keyStore.setCertificateEntry(uniqueAlias, certificate)
      }
    }
  }

  // Picks the strict (NewFakeTrustManager) vs legacy (FakeTrustManager) server-cert behaviour based on the
  // `otoroshi.ssl.trust.strictBackendServerValidation` flag. Defaults to legacy when no env is available.
  private def wrapTrustManagers(managers: Seq[X509TrustManager]): X509ExtendedTrustManager = {
    if (Option(currentEnv.get).exists(_.strictBackendServerValidation)) new NewFakeTrustManager(managers)
    else new FakeTrustManager(managers)
  }

  /** where the jdk ca file lives, and the password to open it, resolved from the configuration */
  private[ssl] def jdkCacertsLocation(optEnv: Option[Env]): (String, String) = {
    val path     = optEnv
      .flatMap(e => e.configuration.getOptionalWithFileSupport[String]("otoroshi.ssl.cacert.path"))
      .map(p =>
        p.replace("${JAVA_HOME}", System.getProperty("java.home"))
          .replace("$JAVA_HOME", System.getProperty("java.home"))
      )
      .getOrElse(System.getProperty("java.home") + "/lib/security/cacerts")
    val password = optEnv
      .flatMap(e => e.configuration.getOptionalWithFileSupport[String]("otoroshi.ssl.cacert.password"))
      .getOrElse("changeit")
    (path, password)
  }

  /**
   * Size and last modification of the jdk ca file, cheap enough to be read on every fingerprint. It is part
   * of `contextsFingerprint`, so replacing that file - a jdk patch, a remounted bundle - is picked up like
   * any other input of the contexts: the next fingerprint differs and a rebuild is scheduled, on the rebuild
   * thread, which reloads the file below.
   */
  private[ssl] def jdkCacertsFingerprint(path: String): String = {
    val file = new File(path)
    s"${file.length()}-${file.lastModified()}"
  }

  private case class JdkCaTrustManagers(
      path: String,
      password: String,
      fingerprint: String,
      managers: Seq[X509TrustManager]
  )

  private val jdkCaTrustManagersRef = new AtomicReference[JdkCaTrustManagers](null)

  private def loadJdkCaTrustManagers(path: String, password: String): Seq[X509TrustManager] = {
    val keyStore = KeyStore.getInstance("JKS")
    val stream   = new FileInputStream(path)
    try {
      // KeyStore.load does not close the stream it is given, and JKS verifies a mac over the whole file on
      // the way in: this is the part worth doing once rather than on every context build
      keyStore.load(stream, password.toCharArray)
    } finally {
      Try(stream.close())
    }
    val factory = TrustManagerFactory.getInstance("SunX509")
    factory.init(keyStore)
    factory.getTrustManagers.map(_.asInstanceOf[X509TrustManager]).toSeq
  }

  /**
   * The jdk certificate authorities, loaded once and reloaded when the file changed. The instances are
   * immutable once built - the jdk shares its own between engines - so handing the same ones to several
   * contexts is safe.
   */
  private[ssl] def jdkCaTrustManagers(path: String, password: String): Seq[X509TrustManager] = {
    val current     = jdkCaTrustManagersRef.get()
    val fingerprint = jdkCacertsFingerprint(path)
    if (current != null && current.path == path && current.fingerprint == fingerprint) {
      current.managers
    } else {
      if (current != null) logger.info(s"jdk ca file '$path' changed, reloading it")
      val loaded = JdkCaTrustManagers(path, password, fingerprint, loadJdkCaTrustManagers(path, password))
      jdkCaTrustManagersRef.set(loaded)
      loaded.managers
    }
  }

  def createTrustStoreWithJdkCAs(
      keyStore: KeyStore,
      cacertPath: String,
      cacertPassword: String
  ): Array[TrustManager] = {
    if (logger.isDebugEnabled) logger.debug(s"Creating truststore ...")
    val tmf = TrustManagerFactory.getInstance("SunX509")
    tmf.init(keyStore)
    Array[TrustManager](
      wrapTrustManagers(
        tmf.getTrustManagers.map(_.asInstanceOf[X509TrustManager]).toSeq ++
        jdkCaTrustManagers(cacertPath, cacertPassword)
      )
    )
  }

  def createTrustStore(keyStore: KeyStore): Array[TrustManager] = {
    if (logger.isDebugEnabled) logger.debug(s"Creating truststore ...")
    val tmf = TrustManagerFactory.getInstance("SunX509")
    tmf.init(keyStore)
    Array[TrustManager](
      wrapTrustManagers(tmf.getTrustManagers.map(_.asInstanceOf[X509TrustManager]).toSeq)
    )
  }

  def readCertificateChain(id: String, certificateChain: String, log: Boolean = true): Seq[X509Certificate] = {
    if (log && logger.isDebugEnabled) logger.debug(s"Reading cert chain for $id")
    val matcher: Matcher                       = CERT_PATTERN.matcher(certificateChain)
    val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")
    var certificates                           = Seq.empty[X509Certificate]
    var start                                  = 0
    while ({ matcher.find(start) }) {
      val buffer: Array[Byte] = base64Decode(matcher.group(1))
      certificates = certificates :+ certificateFactory
        .generateCertificate(new ByteArrayInputStream(buffer))
        .asInstanceOf[X509Certificate]
      start = matcher.end
    }
    certificates
  }

  def _readPrivateKey(encodedKeySpec: KeySpec): Try[PrivateKey] = {
    Try(KeyFactory.getInstance("RSA").generatePrivate(encodedKeySpec))
      .orElse(Try(KeyFactory.getInstance("EC").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("DSA").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("DiffieHellman").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("XDH").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("X25519").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("X25519").generatePrivate(encodedKeySpec)))
      .orElse(Try(KeyFactory.getInstance("RSASSA-PSS").generatePrivate(encodedKeySpec)))
  }

  def _readPrivateKeySpec(
      id: String,
      content: String,
      keyPassword: Option[String],
      log: Boolean = true
  ): Either[KeyStoreError, KeySpec] = {
    if (log && logger.isDebugEnabled) logger.debug(s"Reading private key for $id")
    val matcher: Matcher = PRIVATE_KEY_PATTERN.matcher(content)
    if (!matcher.find) {
      if (logger.isDebugEnabled) logger.debug(s"[$id] Found no private key :(")
      Left(s"[$id] Found no private key")
    } else {
      val encodedKey: Array[Byte] = base64Decode(matcher.group(1))
      keyPassword
        .map { kpv =>
          val encryptedPrivateKeyInfo      = new EncryptedPrivateKeyInfo(encodedKey)
          val algName                      = encryptedPrivateKeyInfo.getAlgParameters.toString
          val keyFactory: SecretKeyFactory = SecretKeyFactory.getInstance(algName)
          val secretKey: SecretKey         = keyFactory.generateSecret(new PBEKeySpec(kpv.toCharArray))
          val cipher: Cipher               = Cipher.getInstance(algName)
          cipher.init(DECRYPT_MODE, secretKey, encryptedPrivateKeyInfo.getAlgParameters)
          val spec                         = encryptedPrivateKeyInfo.getKeySpec(cipher)
          Right(spec)
        }
        .getOrElse {
          Right(new PKCS8EncodedKeySpec(encodedKey))
        }
    }
  }

  def readPrivateKeyUniversal(
      id: String,
      content: String,
      keyPassword: Option[String],
      log: Boolean = true
  ): Either[KeyStoreError, PrivateKey] = {
    if (log && logger.isDebugEnabled) logger.debug(s"Reading private key for $id")
    val matcher: Matcher = PRIVATE_KEY_PATTERN.matcher(content)
    if (!matcher.find) {
      if (logger.isDebugEnabled) logger.debug(s"[$id] Found no private key :(")
      Left(s"[$id] Found no private key")
    } else {
      import otoroshi.utils.syntax.implicits.*
      Try {
        // val reader = new PemReader(new StringReader(privateKey))
        val parser    = new PEMParser(new StringReader(content))
        val converter = new JcaPEMKeyConverter().setProvider("BC")
        parser.readObject() match {
          case ckp: PEMEncryptedKeyPair if keyPassword.isEmpty                               => None
          case ckp: PEMEncryptedKeyPair if keyPassword.isDefined                             =>
            val decProv = new JcePEMDecryptorProviderBuilder().build(keyPassword.get.toCharArray)
            val kp      = converter.getKeyPair(ckp.decryptKeyPair(decProv))
            kp.getPrivate.some
          case ukp: PEMKeyPair                                                               =>
            val kp = converter.getKeyPair(ukp)
            kp.getPrivate.some
          case upk: org.bouncycastle.asn1.pkcs.PrivateKeyInfo if keyPassword.isEmpty         =>
            val kp = converter.getPrivateKey(upk)
            kp.some
          case _: org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo if keyPassword.nonEmpty =>
            CertInfo.stringToPrivateKey(content, keyPassword.get).some
          case _                                                                             => None
        }
      } match {
        case Failure(e)         =>
          // Left(s"[$id] error while reading private key: ${e.getMessage}".debugPrintln)
          _readPrivateKeySpec(id, content, keyPassword, log).flatMap(ks =>
            _readPrivateKey(ks).toEither match {
              case Left(r)  => Left(r.getMessage)
              case Right(r) => Right(r)
            }
          )
        case Success(None)      =>
          // Left(s"[$id] no valid key found".debugPrintln)
          _readPrivateKeySpec(id, content, keyPassword, log).flatMap(ks =>
            _readPrivateKey(ks).toEither match {
              case Left(r)  => Left(r.getMessage)
              case Right(r) => Right(r)
            }
          )
        case Success(Some(key)) => Right(key)
      }
    }
  }

  def isSelfSigned(cert: X509Certificate): Boolean = {
    Try { // Try to verify certificate signature with its own public key
      val key: PublicKey = cert.getPublicKey
      cert.verify(key)
      true
    } recover { case e =>
      false
    } get
  }

  def base64Decode(base64: String): Array[Byte] = Base64.getMimeDecoder.decode(base64.getBytes(US_ASCII))

  def createSSLEngine(
      _clientAuth: ClientAuth,
      cipherSuites: Option[Seq[String]],
      protocols: Option[Seq[String]],
      namedGroups: Option[Seq[String]],
      appProto: Option[String],
      env: => Env
  ): SSLEngine = {
    // println(s"create ssl engine: clientAuth: ${_clientAuth}")
    val context: SSLContext    = DynamicSSLEngineProvider.currentServer
    if (logger.isDebugEnabled) DynamicSSLEngineProvider.logger.debug(s"Create SSLEngine from: $context")
    val rawEngine              = context.createSSLEngine()
    val rawEnabledCipherSuites = rawEngine.getEnabledCipherSuites.toSeq
    val rawEnabledProtocols    = rawEngine.getEnabledProtocols.toSeq
    cipherSuites.foreach(s => rawEngine.setEnabledCipherSuites(s.toArray))
    protocols.foreach(p => rawEngine.setEnabledProtocols(p.toArray))
    val engine                 = new CustomSSLEngine(
      rawEngine,
      appProto,
      env.datastores.globalConfigDataStore.latestUnsafe.tlsSettings.bannedAlpnProtocols
    )
    val sslParameters          = new SSLParameters
    val matchers               = new java.util.ArrayList[SNIMatcher]()

    val clientAuth = _clientAuth match {
      case ClientAuth.Dynamic =>
        env.datastores.globalConfigDataStore.latestSafe
          .map(_.tlsSettings.clientAuth)
          .getOrElse(_clientAuth)
      //.debug(ca => println(s"Dynamic SSL client auth: ${ca}"))
      case _                  => _clientAuth
    }

    engine.setUseClientMode(false)
    clientAuth match {
      case ClientAuth.Want =>
        engine.setWantClientAuth(true)
        sslParameters.setWantClientAuth(true)
      case ClientAuth.Need =>
        engine.setNeedClientAuth(true)
        sslParameters.setNeedClientAuth(true)
      case _               =>
    }

    matchers.add(new SNIMatcher(0) {
      override def matches(sniServerName: SNIServerName): Boolean = {
        sniServerName match {
          case hn: SNIHostName =>
            val hostName = hn.getAsciiName
            if (logger.isDebugEnabled) logger.debug(s"createSSLEngine - for $hostName")
            engine.setEngineHostName(hostName)
          case _               =>
            if (logger.isDebugEnabled) logger.debug(s"Not a hostname :( $sniServerName")
        }
        true
      }
    })
    sslParameters.setSNIMatchers(matchers)
    cipherSuites.orElse(Some(rawEnabledCipherSuites)).foreach(s => sslParameters.setCipherSuites(s.toArray))
    protocols.orElse(Some(rawEnabledProtocols)).foreach(p => sslParameters.setProtocols(p.toArray))
    if (namedGroups.exists(_.nonEmpty) && TlsNamedGroups.isSupported) { // JDK 25.0.5+ or 27+
      namedGroups.foreach(p => TlsNamedGroups.set(sslParameters, p))
    }
    engine.setSSLParameters(sslParameters)
    // println("protocols: ", protocols.mkString(", "), "cipherSuites: ", cipherSuites.mkString(", "))
    // println("----")
    // println("engine supported", engine.getSupportedProtocols().toSeq.mkString(", "))
    // println("engine enabled", engine.getEnabledProtocols().toSeq.mkString(", "))
    // println("sslParameters", sslParameters.getProtocols().toSeq.mkString(", "))
    // println("----")
    // println("engine supported", engine.getSupportedCipherSuites().toSeq.mkString(", "))
    // println("engine enabled", engine.getEnabledCipherSuites().toSeq.mkString(", "))
    // println("sslParameters", sslParameters.getCipherSuites().toSeq.mkString(", "))
    // println("----")
    engine.locked()
  }
}

/*class OtoroshiHostnameVerifier() extends HostnameVerifier {
  override def verify(s: String, sslSession: SSLSession): Boolean = {
    true
  }
}*/

object TlsNamedGroups {

  private lazy val setter =
    scala.util.Try {
      classOf[SSLParameters].getMethod(
        "setNamedGroups",
        classOf[Array[String]]
      )
    }.toOption

  // the jdk tls stack knows the post-quantum hybrid groups (JEP 527) from JDK 27, and from JDK 25.0.5 thanks to the
  // backport of JEP 527 to the JDK 25 updates (X25519MLKEM768 first in the default groups there too). JDK 26 and the
  // JDK 25 updates before 25.0.5 do not know them: a hybrid-only list would leave no usable group there
  def hasHybridGroups(version: Runtime.Version): Boolean = {
    val feature = version.feature()
    feature >= 27 || (feature == 25 && version.update() >= 5)
  }

  lazy val jdkHasHybridGroups: Boolean = hasHybridGroups(Runtime.version())

  def isSupported: Boolean = jdkHasHybridGroups && setter.isDefined

  def set(params: SSLParameters, groups: Seq[String]): Unit = {
    setter match {
      case Some(method) => method.invoke(params, groups.toArray.asInstanceOf[AnyRef])
      case None => // TLS named groups configuration is not supported by this JVM !
    }
  }
}

class DynamicSSLEngineProvider(appProvider: ApplicationProvider) extends SSLEngineProvider {

  lazy val cipherSuites =
    appProvider.get.get.configuration
      .getOptionalWithFileSupport[Seq[String]]("otoroshi.ssl.cipherSuites")
      .filterNot(_.isEmpty)
  lazy val protocols    =
    appProvider.get.get.configuration
      .getOptionalWithFileSupport[Seq[String]]("otoroshi.ssl.protocols")
      .filterNot(_.isEmpty)
  lazy val clientAuth = {
    val auth = appProvider.get.get.configuration
      .getOptionalWithFileSupport[String]("otoroshi.ssl.fromOutside.clientAuth")
      .flatMap(ClientAuth.apply)
      .getOrElse(ClientAuth.None)
    if (DynamicSSLEngineProvider.logger.isDebugEnabled)
      DynamicSSLEngineProvider.logger.debug(s"Otoroshi client auth: ${auth}")
    auth
  }

  override def createSSLEngine(): SSLEngine = {
    DynamicSSLEngineProvider.createSSLEngine(clientAuth, cipherSuites, protocols, OtoroshiEnvHolder.get().tlsNamedGroups, None, OtoroshiEnvHolder.get())
  }

  private def setupSslContext(): SSLContext = {
    new SSLContext(
      new SSLContextSpi() {
        override def engineCreateSSLEngine(): SSLEngine                     = createSSLEngine()
        override def engineCreateSSLEngine(s: String, i: Int): SSLEngine    = engineCreateSSLEngine()
        override def engineInit(
            keyManagers: Array[KeyManager],
            trustManagers: Array[TrustManager],
            secureRandom: SecureRandom
        ): Unit                                                             = ()
        override def engineGetClientSessionContext(): SSLSessionContext     =
          DynamicSSLEngineProvider.currentServer.getClientSessionContext
        override def engineGetServerSessionContext(): SSLSessionContext     =
          DynamicSSLEngineProvider.currentServer.getServerSessionContext
        override def engineGetSocketFactory(): SSLSocketFactory             =
          DynamicSSLEngineProvider.currentServer.getSocketFactory
        override def engineGetServerSocketFactory(): SSLServerSocketFactory =
          DynamicSSLEngineProvider.currentServer.getServerSocketFactory
      },
      new Provider(
        "Otoroshi SSlEngineProvider delegate",
        "1.0",
        "A provider that delegates calls to otoroshi dynamic one"
      )                   {},
      "Otoroshi SSLEngineProvider delegate"
    ) {}
  }

  override def sslContext(): SSLContext = setupSslContext()
}

object noCATrustManager extends X509TrustManager {
  val nullArray            = Array[X509Certificate]()
  def checkClientTrusted(x509Certificates: Array[X509Certificate], s: String): Unit = {
}
  def checkServerTrusted(x509Certificates: Array[X509Certificate], s: String): Unit = {
}
  def getAcceptedIssuers() = nullArray
}

object CertificateData {

  import otoroshi.ssl.SSLImplicits.*

  import scala.jdk.CollectionConverters.*

  private val logger                                 = Logger("otoroshi-cert-data")
  private val encoder                                = Base64.getEncoder
  private val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509")

  private def base64Decode(base64: String): Array[Byte] = Base64.getMimeDecoder.decode(base64.getBytes(US_ASCII))

  def apply(pemContent: String): JsValue = {
    val finContent                  = PemHeaders.BeginCertificate + "\n" + pemContent + "\n" + PemHeaders.EndCertificate
    val buffer                      = base64Decode(
      pemContent.replace(PemHeaders.BeginCertificate, "").replace(PemHeaders.EndCertificate, "")
    )
    val cert                        = certificateFactory.generateCertificate(new ByteArrayInputStream(buffer)).asInstanceOf[X509Certificate]
    val altNames                    = cert.altNames
    val rawDomain                   = cert.rawDomain
    val domain: String              = cert.domain
    val pemReader                   = new org.bouncycastle.openssl.PEMParser(new StringReader(finContent))
    val holder                      = pemReader.readObject().asInstanceOf[org.bouncycastle.cert.X509CertificateHolder]
    pemReader.close()
    val usages: Array[KeyPurposeId] = Option(holder.getExtensions)
      .flatMap(exts => Option(ExtendedKeyUsage.fromExtensions(exts)))
      .map(_.getUsages)
      .getOrElse(Array.empty)
    val client: Boolean             = usages.contains(KeyPurposeId.id_kp_clientAuth)
    // val client: Boolean = Try(cert.getExtensionValue("2.5.29.37")) match {
    Json.obj(
      "issuerDN"        -> DN(cert.getIssuerX500Principal.getName).stringify,
      "notAfter"        -> cert.getNotAfter.getTime,
      "notBefore"       -> cert.getNotBefore.getTime,
      "serialNumber"    -> cert.getSerialNumber.toString(16),
      "serialNumberLng" -> cert.getSerialNumber,
      "sigAlgName"      -> cert.getSigAlgName,
      "sigAlgOID"       -> cert.getSigAlgOID,
      "_signature"      -> new String(encoder.encode(cert.getSignature)),
      "signature"       -> DigestUtils.sha256Hex(cert.getSignature).toUpperCase().grouped(2).mkString(":"),
      "subjectDN"       -> DN(cert.getSubjectX500Principal.getName).stringify,
      "domain"          -> domain,
      "rawDomain"       -> rawDomain.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "version"         -> cert.getVersion,
      "type"            -> cert.getType,
      "publicKey"       -> cert.getPublicKey.asPem, // new String(encoder.encode(cert.getPublicKey.getEncoded)),
      "selfSigned"      -> DynamicSSLEngineProvider.isSelfSigned(cert),
      "constraints"     -> cert.getBasicConstraints,
      "ca"              -> (cert.getBasicConstraints != -1),
      "client"          -> client,
      "subAltNames"     -> JsArray(altNames.map(JsString.apply)),
      // the der encoded values of the extensions, as hexadecimal bytes: they are binary
      "cExtensions"     -> JsArray(
        Option(cert.getCriticalExtensionOIDs).map(_.asScala.toSeq).getOrElse(Seq.empty[String]).toSeq.map { oid =>
          val ext: String =
            Option(cert.getExtensionValue(oid)).map(bytes => Hex.encodeHexString(bytes).toUpperCase.grouped(2).mkString(":")).getOrElse("--")
          Json.obj(
            "oid"   -> oid,
            "value" -> ext
          )
        }
      ),
      "ncExtensions"    -> JsArray(
        Option(cert.getNonCriticalExtensionOIDs).map(_.asScala.toSeq).getOrElse(Seq.empty[String]).toSeq.map { oid =>
          val ext: String =
            Option(cert.getExtensionValue(oid)).map(bytes => Hex.encodeHexString(bytes).toUpperCase.grouped(2).mkString(":")).getOrElse("--")
          Json.obj(
            "oid"   -> oid,
            "value" -> ext
          )
        }
      )
    )
  }
}

object PemHeaders {
  val BeginCertificate        = "-----BEGIN CERTIFICATE-----"
  val EndCertificate          = "-----END CERTIFICATE-----"
  val BeginPublicKey          = "-----BEGIN PUBLIC KEY-----"
  val EndPublicKey            = "-----END PUBLIC KEY-----"
  val BeginPrivateKey         = "-----BEGIN PRIVATE KEY-----"
  val EndPrivateKey           = "-----END PRIVATE KEY-----"
  val BeginPrivateRSAKey      = "-----BEGIN RSA PRIVATE KEY-----"
  val BeginPrivateECKey       = "-----BEGIN EC PRIVATE KEY-----"
  val EndPrivateRSAKey        = "-----END RSA PRIVATE KEY-----"
  val EndPrivateECKey         = "-----END EC PRIVATE KEY-----"
  val BeginCertificateRequest = "-----BEGIN CERTIFICATE REQUEST-----"
  val EndCertificateRequest   = "-----END CERTIFICATE REQUEST-----"
}

object FakeKeyStore {

  import otoroshi.ssl.SSLImplicits.*

  private val EMPTY_PASSWORD = Array.emptyCharArray
  private val encoder        = Base64.getEncoder

  object SelfSigned {

    object Alias {
      val trustedCertEntry = "otoroshi-selfsigned-trust"
      val PrivateKeyEntry  = "otoroshi-selfsigned"
    }

    def DistinguishedName(host: String) = s"CN=$host, OU=Otoroshi Certificates, O=Otoroshi"
    def SubDN(host: String)             = s"CN=$host"
  }

  object KeystoreSettings {
    val SignatureAlgorithmName = "SHA256withRSA"
    val KeyPairAlgorithmName   = "RSA"
    val KeyPairKeyLength       = 2048 // 2048 is the NIST acceptable key length until 2030
    val KeystoreType           = "JKS"
  }

  private implicit val ec: scala.concurrent.ExecutionContext = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))

  def generateKeyStore(host: String)(using env: Env): KeyStore = {
    val keyStore: KeyStore = KeyStore.getInstance(KeystoreSettings.KeystoreType)
    val (cert, keyPair)    = generateX509Certificate(host)
    keyStore.load(null, EMPTY_PASSWORD)
    keyStore.setKeyEntry(SelfSigned.Alias.PrivateKeyEntry, keyPair.getPrivate, EMPTY_PASSWORD, Array(cert))
    keyStore.setCertificateEntry(SelfSigned.Alias.trustedCertEntry, cert)
    keyStore
  }

  def generateX509Certificate(host: String)(using env: Env): (X509Certificate, KeyPair) = {
    val resp = createSelfSignedCertificate(host, 365.days, None, None)
    (resp.cert, resp.keyPair)
  }

  def generateCert(host: String)(using env: Env): Cert = {
    val (cert, keyPair) = generateX509Certificate(host)
    Cert(
      id = IdGenerator.token(32),
      name = host,
      description = s"Certificate for $host",
      domain = host,
      chain = cert.asPem,
      privateKey = keyPair.getPrivate.asPem,
      caRef = None,
      autoRenew = false,
      client = false,
      exposed = false,
      revoked = false
    )
  }

  def createSelfSignedCertificate(host: String, duration: FiniteDuration, kp: Option[KeyPair], serial: Option[Long])(
      using env: Env
  ): GenCertResponse = {

    val f = env.pki.genSelfSignedCert(
      GenCsrQuery(
        hosts = Seq(host),
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        name = Map("CN" -> host),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial
      )
    )

    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }

  def createClientCertificateFromCA(
      dn: String,
      duration: FiniteDuration,
      kp: Option[KeyPair],
      serial: Option[Long],
      ca: X509Certificate,
      caChain: Seq[X509Certificate],
      caKeyPair: KeyPair
  )(using env: Env): GenCertResponse = {

    val f = env.pki.genCert(
      GenCsrQuery(
        hosts = Seq.empty,
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        subject = Some(dn),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial,
        client = true
      ),
      ca,
      caChain,
      caKeyPair.getPrivate
    )

    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }

  def createSelfSignedClientCertificate(
      dn: String,
      duration: FiniteDuration,
      kp: Option[KeyPair],
      serial: Option[Long]
  )(using env: Env): GenCertResponse = {

    val f    = env.pki.genSelfSignedCert(
      GenCsrQuery(
        hosts = Seq.empty,
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        subject = Some(dn),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial,
        client = true
      )
    )
    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }

  def createCertificateFromCA(
      host: String,
      duration: FiniteDuration,
      kp: Option[KeyPair],
      serial: Option[Long],
      ca: X509Certificate,
      caChain: Seq[X509Certificate],
      caKeyPair: KeyPair
  )(using env: Env): GenCertResponse = {

    val f    = env.pki.genCert(
      GenCsrQuery(
        hosts = Seq(host),
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        name = Map("CN" -> host),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial
      ),
      ca,
      caChain,
      caKeyPair.getPrivate
    )
    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }

  def createSubCa(
      cn: String,
      duration: FiniteDuration,
      kp: Option[KeyPair],
      serial: Option[Long],
      ca: X509Certificate,
      caChain: Seq[X509Certificate],
      caKeyPair: KeyPair
  )(using env: Env): GenCertResponse = {

    val f    = env.pki.genSubCA(
      GenCsrQuery(
        hosts = Seq.empty,
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        subject = Some(cn),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial,
        ca = true
      ),
      ca,
      caChain,
      caKeyPair.getPrivate
    )
    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }

  def createCA(cn: String, duration: FiniteDuration, kp: Option[KeyPair], serial: Option[Long])(using
      env: Env
  ): GenCertResponse = {

    val f    = env.pki.genSelfSignedCA(
      GenCsrQuery(
        hosts = Seq.empty,
        key = GenKeyPairQuery(KeystoreSettings.KeyPairAlgorithmName, KeystoreSettings.KeyPairKeyLength),
        subject = Some(cn),
        duration = duration,
        existingKeyPair = kp,
        existingSerialNumber = serial,
        ca = true
      )
    )
    // AWAIT: valid
    val resp = Await.result(f, 30.seconds)

    resp.toOption.get
  }
}

class CustomSSLEngine(delegate: SSLEngine, appProto: Option[String], bannedProtos: Map[String, Seq[String]])
    extends SSLEngine {

  // println(delegate.getClass.getName)
  // sun.security.ssl.SSLEngineImpl
  // sun.security.ssl.X509TrustManagerImpl
  // javax.net.ssl.X509ExtendedTrustManager
  private val hostnameHolder = new AtomicReference[String]()
  private var lock           = false

  def locked(): CustomSSLEngine = {
    // it's fine as the set only appears in the same thread/function as object creation
    lock = true
    this
  }

  // TODO: add try to avoid future issue ?
  private lazy val field: Field = {
    val f = Option(classOf[SSLEngine].getDeclaredField("peerHost")).getOrElse(classOf[SSLEngine].getField("peerHost"))
    f.setAccessible(true)
    f
  }

  def setEngineHostName(hostName: String): Unit = {
    try {
      if (DynamicSSLEngineProvider.logger.isDebugEnabled)
        DynamicSSLEngineProvider.logger.debug(s"Setting current session hostname to $hostName")
      hostnameHolder.set(hostName)
      field.set(this, hostName)
      field.set(delegate, hostName)
    } catch {
      case e: InaccessibleObjectException
          if e.getMessage.contains(
            "Unable to make field private java.lang.String javax.net.ssl.SSLEngine.peerHost accessible: module java.base does not \"opens javax.net.ssl\" to "
          ) =>
        DynamicSSLEngineProvider.logger.warn("""
            |It seems that you're trying to use the otoroshi TLS engine without opening the SSL modules.
            |Please add the following options to your java configuration:
            |
            |--add-opens=java.base/javax.net.ssl=ALL-UNNAMED
            |--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED
            |--add-exports=java.base/sun.security.x509=ALL-UNNAMED
            |--add-opens=java.base/sun.security.ssl=ALL-UNNAMED
            |""".stripMargin)
      case e => e.printStackTrace()
    }
  }

  override def getPeerHost: String = Option(hostnameHolder.get()).getOrElse(delegate.getPeerHost)

  override def getPeerPort: Int = delegate.getPeerPort

  override def wrap(byteBuffers: Array[ByteBuffer], i: Int, i1: Int, byteBuffer: ByteBuffer): SSLEngineResult =
    delegate.wrap(byteBuffers, i, i1, byteBuffer)

  override def unwrap(byteBuffer: ByteBuffer, byteBuffers: Array[ByteBuffer], i: Int, i1: Int): SSLEngineResult =
    delegate.unwrap(byteBuffer, byteBuffers, i, i1)

  override def getDelegatedTask: Runnable = delegate.getDelegatedTask

  override def closeInbound(): Unit = delegate.closeInbound()

  override def isInboundDone: Boolean = delegate.isInboundDone

  override def closeOutbound(): Unit = delegate.closeOutbound()

  override def isOutboundDone: Boolean = delegate.isOutboundDone

  override def getSupportedCipherSuites: Array[String] = delegate.getSupportedCipherSuites

  override def getEnabledCipherSuites: Array[String] = delegate.getEnabledCipherSuites

  override def setEnabledCipherSuites(strings: Array[String]): Unit = {
    if (!lock) {
      delegate.setEnabledCipherSuites(strings)
    }
  }

  override def getSupportedProtocols: Array[String] = delegate.getSupportedProtocols

  override def getEnabledProtocols: Array[String] = delegate.getEnabledProtocols

  override def setEnabledProtocols(strings: Array[String]): Unit = {
    if (!lock) {
      delegate.setEnabledProtocols(strings)
    }
  }

  override def getSession: SSLSession = delegate.getSession

  override def beginHandshake(): Unit = delegate.beginHandshake()

  override def getHandshakeStatus: SSLEngineResult.HandshakeStatus = delegate.getHandshakeStatus

  override def setUseClientMode(b: Boolean): Unit = {
    if (!lock) {
      delegate.setUseClientMode(b)
    }
  }

  override def getUseClientMode: Boolean = delegate.getUseClientMode

  override def setNeedClientAuth(b: Boolean): Unit = {
    if (!lock) {
      delegate.setNeedClientAuth(b)
    }
  }

  override def getNeedClientAuth: Boolean = delegate.getNeedClientAuth

  override def setWantClientAuth(b: Boolean): Unit = {
    if (!lock) {
      delegate.setWantClientAuth(b)
    }
  }

  override def getWantClientAuth: Boolean = delegate.getWantClientAuth

  override def setEnableSessionCreation(b: Boolean): Unit = {
    if (!lock) {
      delegate.setEnableSessionCreation(b)
    }
  }

  override def getEnableSessionCreation: Boolean = delegate.getEnableSessionCreation

  override def wrap(var1: ByteBuffer, var2: ByteBuffer): SSLEngineResult = delegate.wrap(var1, var2)

  override def wrap(var1: Array[ByteBuffer], var2: ByteBuffer): SSLEngineResult = delegate.wrap(var1, var2)

  override def unwrap(var1: ByteBuffer, var2: ByteBuffer): SSLEngineResult = delegate.unwrap(var1, var2)

  override def unwrap(var1: ByteBuffer, var2: Array[ByteBuffer]): SSLEngineResult = delegate.unwrap(var1, var2)

  override def getHandshakeSession: SSLSession = delegate.getHandshakeSession

  override def getSSLParameters: SSLParameters = delegate.getSSLParameters

  override def setSSLParameters(var1: SSLParameters): Unit = {
    if (!lock) {
      delegate.setSSLParameters(var1)
    }
  }

  override def setHandshakeApplicationProtocolSelector(
      selector: BiFunction[SSLEngine, util.List[String], String]
  ): Unit = {
    import scala.jdk.CollectionConverters.*
    delegate.setHandshakeApplicationProtocolSelector(new BiFunction[SSLEngine, util.List[String], String] {
      override def apply(t: SSLEngine, u: util.List[String]): String = {
        Try(t.getPeerHost)
          .orElse(Try(t.getHandshakeSession).map(_.getPeerHost))
          .orElse(Try(t.getSession).map(_.getPeerHost)) match {
          case Failure(_)        => selector.apply(t, u)
          case Success(peerHost) => {
            // println(s"get selector on : ${peerHost} - ${u.toArray.mkString(", ")}")
            bannedProtos.get(peerHost) match {
              case None         => selector.apply(t, u)
              case Some(banned) => {
                val withoutBanned = u.asScala.filterNot(v => banned.contains(v))
                // println(s"can just use: ${withoutBanned.mkString(", ")}")
                selector.apply(t, withoutBanned.asJava)
              }
            }
          }
        }
      }
    })
  }

  override def getHandshakeApplicationProtocolSelector: BiFunction[SSLEngine, util.List[String], String] =
    delegate.getHandshakeApplicationProtocolSelector

  override def getHandshakeApplicationProtocol: String = delegate.getHandshakeApplicationProtocol

  override def getApplicationProtocol: String = appProto match {
    case None           => delegate.getApplicationProtocol
    case Some(protocol) => protocol
  }
}

sealed trait ClientCertificateValidationDataStore extends BasicStore[ClientCertificateValidator] {
  def getValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Option[Boolean]]
  def setValidation(key: String, value: Boolean, ttl: Long)(using ec: ExecutionContext, env: Env): Future[Boolean]
  def removeValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Long]
  def template: ClientCertificateValidator = {
    ClientCertificateValidator(
      id = IdGenerator.token,
      name = "validator",
      description = "A client certificate validator",
      url = "https://validator.oto.tools:8443",
      host = "validator.oto.tools",
      noCache = false,
      alwaysValid = false,
      proxy = None
    )
  }
}

class KvClientCertificateValidationDataStore(redisCli: RedisLike, env: Env)
    extends ClientCertificateValidationDataStore
    with RedisLikeStore[ClientCertificateValidator] {

  def dsKey(k: String)(using env: Env): String                                                           = s"${env.storageRoot}:certificates:clients:$k"
  override def getValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Option[Boolean]] =
    redisCli.get(dsKey(key)).map(_.map(_.utf8String.toBoolean))
  override def setValidation(key: String, value: Boolean, ttl: Long)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Boolean]                                                                                        =
    redisCli.set(dsKey(key), value.toString, pxMilliseconds = Some(ttl))
  def removeValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Long]                  = redisCli.del(dsKey(key))

  override def fmt: Format[ClientCertificateValidator]              = ClientCertificateValidator.fmt
  override def redisLike(using env: Env): RedisLike              = redisCli
  override def key(id: String): String                              = s"${env.storageRoot}:certificates:validators:$id"
  override def extractId(value: ClientCertificateValidator): String = value.id
}

// https://tools.ietf.org/html/rfc5280
// https://tools.ietf.org/html/rfc2585
// https://tools.ietf.org/html/rfc2560
// https://en.wikipedia.org/wiki/Public_key_infrastructure
// https://en.wikipedia.org/wiki/Validation_authority
// https://en.wikipedia.org/wiki/Online_Certificate_Status_Protocol
object ClientCertificateValidator {
  val logger   = Logger("otoroshi-client-cert-validator")
  val digester = MessageDigest.getInstance("SHA-1")
  val fmt      = new Format[ClientCertificateValidator] {

    override def reads(json: JsValue): JsResult[ClientCertificateValidator] =
      Try {
        JsSuccess(
          ClientCertificateValidator(
            location = otoroshi.models.EntityLocation.readFromKey(json),
            id = (json \ "id").as[String],
            name = (json \ "name").as[String],
            description = (json \ "description").asOpt[String].getOrElse("--"),
            url = (json \ "url").as[String],
            host = (json \ "host").as[String],
            goodTtl = (json \ "goodTtl").asOpt[Long].getOrElse(10 * 60000L),
            badTtl = (json \ "badTtl").asOpt[Long].getOrElse(1 * 60000L),
            method = (json \ "method").asOpt[String].getOrElse("POST"),
            path = (json \ "path").asOpt[String].getOrElse("/certificates/_validate"),
            timeout = (json \ "timeout").asOpt[Long].getOrElse(10000L),
            noCache = (json \ "noCache").asOpt[Boolean].getOrElse(false),
            alwaysValid = (json \ "alwaysValid").asOpt[Boolean].getOrElse(false),
            headers = (json \ "headers").asOpt[Map[String, String]].getOrElse(Map.empty),
            proxy = (json \ "proxy").asOpt[JsValue].flatMap(p => WSProxyServerJson.proxyFromJson(p)),
            metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
            tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq
          )
        )
      } recover { case e =>
        JsError(e.getMessage)
      } get

    override def writes(o: ClientCertificateValidator): JsValue =
      o.location.jsonWithKey ++ Json.obj(
        "id"          -> o.id,
        "name"        -> o.name,
        "description" -> o.description,
        "url"         -> o.url,
        "host"        -> o.host,
        "goodTtl"     -> o.goodTtl,
        "badTtl"      -> o.badTtl,
        "method"      -> o.method,
        "path"        -> o.path,
        "timeout"     -> o.timeout,
        "noCache"     -> o.noCache,
        "alwaysValid" -> o.alwaysValid,
        "headers"     -> o.headers,
        "proxy"       -> WSProxyServerJson.maybeProxyToJson(o.proxy),
        "metadata"    -> o.metadata,
        "tags"        -> JsArray(o.tags.map(JsString.apply))
      )
  }

  def fromJson(json: JsValue): Either[scala.collection.Seq[(JsPath, scala.collection.Seq[JsonValidationError])], ClientCertificateValidator] =
    ClientCertificateValidator.fmt.reads(json).asEither

  def fromJsons(value: JsValue): ClientCertificateValidator =
    try {
      fmt.reads(value).get
    } catch {
      case e: Throwable => {
        logger.error(s"Try to deserialize ${Json.prettyPrint(value)}")
        throw e
      }
    }
}

case class ClientCertificateValidator(
    id: String,
    name: String,
    description: String,
    url: String,
    host: String,
    goodTtl: Long = 10L * 60000L,
    badTtl: Long = 1L * 60000L,
    method: String = "POST",
    path: String = "/certificates/_validate",
    timeout: Long = 10000L,
    noCache: Boolean,
    alwaysValid: Boolean,
    headers: Map[String, String] = Map.empty,
    proxy: Option[WSProxyServer],
    location: otoroshi.models.EntityLocation = otoroshi.models.EntityLocation(),
    tags: Seq[String] = Seq.empty,
    metadata: Map[String, String] = Map.empty
) extends otoroshi.models.EntityLocationSupport {

  def json: JsValue                    = asJson
  def internalId: String               = id
  def theDescription: String           = description
  def theMetadata: Map[String, String] = metadata
  def theName: String                  = name
  def theTags: Seq[String]             = tags

  import otoroshi.utils.http.Implicits.*

  /*
  TEST CODE

  const express = require('express');
  const bodyParser = require('body-parser');
  const x509 = require('x509');

  const app = express();

  app.use(bodyParser.text());
  app.use(bodyParser.json());

  app.post('/certificates/_validate', (req, res) => {
    console.log('need to validate the following certificate chain');
    const service = req.body.service;
    const identity = req.body.apikey || req.body.user || { email: 'nobody@oto.tools' };
    const cert = x509.parseCert(req.body.chain);
    console.log(identity, service, cert);
    if (cert.subject.emailAddress === 'john.doe@oto.tools') {
      res.send({ status: "good" });
    } else {
      res.send({ status: "revoked" });
    }
  });

  app.listen(3000, () => console.log('certificate validation server'));
   */

  import play.api.http.websocket.{Message => PlayWSMessage}
  import otoroshi.ssl.SSLImplicits.*

  import scala.concurrent.duration.*

  def save()(using ec: ExecutionContext, env: Env) = env.datastores.clientCertificateValidationDataStore.set(this)

  def asJson: JsValue = ClientCertificateValidator.fmt.writes(this)

  private def validateCertificateChain(
      chain: Seq[X509Certificate],
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig
  )(using ec: ExecutionContext, env: Env): Future[Option[Boolean]] = {
    val certPayload                         = chain
      .map { cert =>
        cert.asPem
      // s"${PemHeaders.BeginCertificate}\n${Base64.getEncoder.encodeToString(cert.getEncoded)}\n${PemHeaders.EndCertificate}"
      }
      .mkString("\n")
    val payload                             = Json.obj(
      "apikey"       -> apikey.map(_.toJson.as[JsObject] - "clientSecret").getOrElse(JsNull).as[JsValue],
      "user"         -> user.map(_.toJson).getOrElse(JsNull).as[JsValue],
      "service"      -> Json.obj(
        "id"        -> desc.id,
        "name"      -> desc.name,
        "groups"    -> desc.groups,
        "domain"    -> desc.domain,
        "env"       -> desc.env,
        "subdomain" -> desc.subdomain,
        "root"      -> desc.root,
        "metadata"  -> desc.metadata
      ),
      "chain"        -> certPayload,
      "fingerprints" -> JsArray(chain.map(computeFingerPrint).map(JsString.apply))
    )
    val finalHeaders: Seq[(String, String)] =
      headers.toSeq ++ Seq("Host" -> host, "Content-Type" -> "application/json", "Accept" -> "application/json")
    env.Ws // no need for mtls here
      .url(url + path)
      .withHttpHeaders(finalHeaders*)
      .withMethod(method)
      .withBody(payload)
      .withRequestTimeout(Duration(timeout, TimeUnit.MILLISECONDS))
      .withMaybeProxyServer(proxy.orElse(config.proxies.authority))
      .execute()
      .map { resp =>
        resp.status match { // TODO: can be good | revoked | unknown
          case 200 =>
            (resp.json.as[JsObject] \ "status")
              .asOpt[String]
              .map(_.toLowerCase == "good") // TODO: return custom message, also device identification for logging
          case _   =>
            resp.ignore()(using env.otoroshiMaterializer)
            None
        }
      }
      .recover { case e =>
        ClientCertificateValidator.logger.error("Error while validating client certificate chain", e)
        None
      }
  }

  private def getLocalValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Option[Boolean]] = {
    env.datastores.clientCertificateValidationDataStore.getValidation(key)
  }

  private def setGoodLocalValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    env.datastores.clientCertificateValidationDataStore.setValidation(key, true, goodTtl).map(_ => ())
  }

  private def setBadLocalValidation(key: String)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    env.datastores.clientCertificateValidationDataStore.setValidation(key, false, badTtl).map(_ => ())
  }

  private def computeFingerPrint(cert: X509Certificate): String = {
    Hex.encodeHexString(ClientCertificateValidator.digester.digest(cert.getEncoded())).toLowerCase()
  }

  private def computeKeyFromChain(chain: Seq[X509Certificate]): String = {
    chain.map(computeFingerPrint).mkString("-")
  }

  private def isCertificateChainValid(
      chain: Seq[X509Certificate],
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig
  )(using ec: ExecutionContext, env: Env): Future[Boolean] = {
    val key = computeKeyFromChain(chain) + "-" + apikey
      .map(_.clientId)
      .orElse(user.map(_.randomId))
      .getOrElse("none") + "-" + desc.id
    if (noCache) {
      validateCertificateChain(chain, desc, apikey, user, config).map {
        case Some(bool) => bool
        case None       => false
      }
    } else {
      getLocalValidation(key).flatMap {
        case Some(true)  => FastFuture.successful(true)
        case Some(false) => FastFuture.successful(false)
        case None        => {
          validateCertificateChain(chain, desc, apikey, user, config).flatMap {
            case Some(false) => setBadLocalValidation(key).map(_ => false)
            case Some(true)  => setGoodLocalValidation(key).map(_ => true)
            case None        => setBadLocalValidation(key).map(_ => false)
          }
        }
      }
    }
  }

  private def internalValidateClientCertificates[A](
      request: RequestHeader,
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig,
      attrs: TypedMap
  )(
      f: => Future[A]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, A]] = {
    request.clientCertificateChain match {
      case Some(chain) if alwaysValid => f.map(Right.apply)
      case Some(chain)                =>
        isCertificateChainValid(chain, desc, apikey, user, config).flatMap {
          case true  => f.map(Right.apply)
          case false =>
            Errors
              .craftResponseResult(
                "You're not authorized here !",
                Results.Forbidden,
                request,
                None,
                None,
                attrs = attrs
              )
              .map(Left.apply)
        }
      case None                       =>
        Errors
          .craftResponseResult(
            "You're not authorized here !!!",
            Results.Forbidden,
            request,
            None,
            None,
            attrs = attrs
          )
          .map(Left.apply)
    }
  }

  def validateClientCertificates(
      req: RequestHeader,
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig,
      attrs: TypedMap
  )(f: => Future[Result])(using ec: ExecutionContext, env: Env): Future[Result] = {
    internalValidateClientCertificates(req, desc, apikey, user, config, attrs)(f).map {
      case Left(badResult)   => badResult
      case Right(goodResult) => goodResult
    }
  }

  def wsValidateClientCertificates(
      req: RequestHeader,
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig,
      attrs: TypedMap
  )(
      f: => Future[Either[Result, Flow[PlayWSMessage, PlayWSMessage, ?]]]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, Flow[PlayWSMessage, PlayWSMessage, ?]]] = {
    internalValidateClientCertificates(req, desc, apikey, user, config, attrs)(f).map {
      case Left(badResult)   => Left[Result, Flow[PlayWSMessage, PlayWSMessage, ?]](badResult)
      case Right(goodResult) => goodResult
    }
  }

  def validateClientCertificatesGen[A](
      req: RequestHeader,
      desc: ServiceDescriptor,
      apikey: Option[ApiKey] = None,
      user: Option[PrivateAppsUser] = None,
      config: GlobalConfig,
      attrs: TypedMap
  )(
      f: => Future[Either[Result, A]]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, A]] = {
    internalValidateClientCertificates(req, desc, apikey, user, config, attrs)(f).map {
      case Left(badResult)   => Left[Result, A](badResult)
      case Right(goodResult) => goodResult
    }
  }
}

class VeryNiceTrustManager(managers: Seq[X509TrustManager]) extends X509ExtendedTrustManager {

  def checkClientTrusted(var1: Array[X509Certificate], var2: String): Unit = ()

  def checkServerTrusted(var1: Array[X509Certificate], var2: String): Unit = ()

  def getAcceptedIssuers: Array[X509Certificate] = managers.flatMap(_.getAcceptedIssuers).toArray

  def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit = ()

  def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit = ()

  def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit = ()

  def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit = ()
}

// Historical (permissive) trust manager: `checkServerTrusted` never throws — if no configured manager
// validates the chain, the cert is accepted anyway. Kept as the default to preserve legacy behaviour.
// Selected unless `otoroshi.ssl.trust.strictBackendServerValidation` is on (then NewFakeTrustManager).
class FakeTrustManager(managers: Seq[X509TrustManager]) extends X509ExtendedTrustManager {

  def checkClientTrusted(var1: Array[X509Certificate], var2: String): Unit = {
    managers.find(m => Try(m.checkClientTrusted(var1, var2)).isSuccess)
  }

  def checkServerTrusted(var1: Array[X509Certificate], var2: String): Unit = {
    managers.find(m => Try(m.checkServerTrusted(var1, var2)).isSuccess)
  }

  def getAcceptedIssuers: Array[X509Certificate] = managers.flatMap(_.getAcceptedIssuers).toArray

  def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit = {
    managers.find {
      case m: X509ExtendedTrustManager => Try(m.checkClientTrusted(var1, var2, var3)).isSuccess
      case m: X509TrustManager         => Try(m.checkClientTrusted(var1, var2)).isSuccess
    }
  }

  def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit = {
    managers.find {
      case m: X509ExtendedTrustManager => Try(m.checkServerTrusted(var1, var2, var3)).isSuccess
      case m: X509TrustManager         => Try(m.checkServerTrusted(var1, var2)).isSuccess
    }
  }

  def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit = {
    managers.find {
      case m: X509ExtendedTrustManager => Try(m.checkClientTrusted(var1, var2, var3)).isSuccess
      case m: X509TrustManager         => Try(m.checkClientTrusted(var1, var2)).isSuccess
    }
  }

  def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit = {
    managers.find {
      case m: X509ExtendedTrustManager => Try(m.checkServerTrusted(var1, var2, var3)).isSuccess
      case m: X509TrustManager         => Try(m.checkServerTrusted(var1, var2)).isSuccess
    }
  }
}

/**
 * Like [[FakeTrustManager]] but STRICT about SERVER certificates (outgoing calls): a server cert is
 * trusted iff at least one configured trust manager validates it, otherwise the validation error is
 * propagated so an untrusted / hostname-mismatched backend server cert is rejected. CLIENT-cert
 * validation (incoming mTLS) stays permissive (inherited from [[FakeTrustManager]]). Selected via the
 * `otoroshi.ssl.trust.strictBackendServerValidation` flag.
 */
class NewFakeTrustManager(managers: Seq[X509TrustManager]) extends FakeTrustManager(managers) {

  // A cert chain (server for outgoing calls, client for incoming mTLS) is trusted iff at least one
  // configured trust manager validates it; otherwise the validation error is propagated. Combined with
  // the engine's setWantClientAuth / setNeedClientAuth, this gives standard mTLS semantics for the client
  // side: Want = cert optional but validated if presented, Need = cert mandatory and validated.
  // When several managers reject the chain, every error is reported, in the managers order: the first manager is
  // the otoroshi truststore, whose error usually explains the rejection (hostname, expiry, signature...) far better
  // than the jdk one tried last ("No trusted certificate found").
  private def requireTrusted(what: String)(check: X509TrustManager => Unit): Unit = {
    var errors: List[Throwable] = Nil
    val trusted                 = managers.exists { m =>
      try { check(m); true }
      catch { case e: Throwable => errors = e :: errors; false }
    }
    if (!trusted) {
      errors.reverse match {
        case Nil                              =>
          throw new CertificateException(s"no configured trust manager could validate the $what certificate chain")
        case (e: CertificateException) :: Nil => throw e
        case all @ (first :: others)          =>
          val messages = all.zipWithIndex.map { case (e, idx) => s"(${idx + 1}) ${e.getMessage}" }.mkString(" ")
          val error    = new CertificateException(
            s"$what certificate chain not trusted by any trust manager: $messages",
            first
          )
          others.foreach(error.addSuppressed)
          throw error
      }
    }
  }

  override def checkServerTrusted(var1: Array[X509Certificate], var2: String): Unit =
    requireTrusted("server")(_.checkServerTrusted(var1, var2))

  override def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit =
    requireTrusted("server") {
      case m: X509ExtendedTrustManager => m.checkServerTrusted(var1, var2, var3)
      case m: X509TrustManager         => m.checkServerTrusted(var1, var2)
    }

  override def checkServerTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit =
    requireTrusted("server") {
      case m: X509ExtendedTrustManager => m.checkServerTrusted(var1, var2, var3)
      case m: X509TrustManager         => m.checkServerTrusted(var1, var2)
    }

  override def checkClientTrusted(var1: Array[X509Certificate], var2: String): Unit =
    requireTrusted("client")(_.checkClientTrusted(var1, var2))

  override def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: Socket): Unit =
    requireTrusted("client") {
      case m: X509ExtendedTrustManager => m.checkClientTrusted(var1, var2, var3)
      case m: X509TrustManager         => m.checkClientTrusted(var1, var2)
    }

  override def checkClientTrusted(var1: Array[X509Certificate], var2: String, var3: SSLEngine): Unit =
    requireTrusted("client") {
      case m: X509ExtendedTrustManager => m.checkClientTrusted(var1, var2, var3)
      case m: X509TrustManager         => m.checkClientTrusted(var1, var2)
    }
}

object SSLImplicits {

  import scala.jdk.CollectionConverters.*

  private val logger = Logger("otoroshi-ssl-implicits")

  implicit class EnhancedCertificate(val cert: java.security.cert.Certificate)           extends AnyVal {
    def asPem: String =
      s"${PemHeaders.BeginCertificate}\n${Base64.getEncoder.encodeToString(cert.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndCertificate}\n"
  }
  implicit class EnhancedX509Certificate(val cert: X509Certificate)                      extends AnyVal {
    def encoded: String             = Base64.getEncoder.encodeToString(cert.getEncoded)
    def encodedAndPadded: String    = encoded.grouped(64).mkString("\n")
    def asPem: String               =
      s"${PemHeaders.BeginCertificate}\n${encodedAndPadded}\n${PemHeaders.EndCertificate}\n"
    def altNames: Seq[String]       =
      CertInfo.getSubjectAlternativeNames(cert.getSubjectX500Principal.toString, cert, logger).asScala.toSeq
    def rawDomain: Option[String] = {
      Option(DN(cert.getSubjectX500Principal.getName).stringify)
        .flatMap(_.split(",").toSeq.map(_.trim).find(_.toLowerCase.startsWith("cn=")))
        .map(_.replace("CN=", "").replace("cn=", ""))
    }
    def maybeDomain: Option[String] = domains.headOption
    def domain: String              = domains.headOption.getOrElse(cert.getSubjectX500Principal.getName)
    def domains: Seq[String]        = (rawDomain ++ altNames).toSeq
    def asJson: JsObject            =
      Json.obj(
        "subjectDN"    -> DN(cert.getSubjectX500Principal.getName).stringify,
        "issuerDN"     -> DN(cert.getIssuerX500Principal.getName).stringify,
        "notAfter"     -> cert.getNotAfter.getTime,
        "notBefore"    -> cert.getNotBefore.getTime,
        "serialNumber" -> cert.getSerialNumber.toString(16),
        "subjectCN"    -> Option(DN(cert.getSubjectX500Principal.getName).stringify)
          .flatMap(_.split(",").toSeq.map(_.trim).find(_.startsWith("CN=")))
          .map(_.replace("CN=", ""))
          .getOrElse(DN(cert.getSubjectX500Principal.getName).stringify)
          .asInstanceOf[String],
        "issuerCN"     -> Option(DN(cert.getIssuerX500Principal.getName).stringify)
          .flatMap(_.split(",").toSeq.map(_.trim).find(_.startsWith("CN=")))
          .map(_.replace("CN=", ""))
          .getOrElse(DN(cert.getIssuerX500Principal.getName).stringify)
          .asInstanceOf[String]
      )
  }
  implicit class EnhancedKey(val key: java.security.Key)                                 extends AnyVal {
    def asPublicKeyPem: String  =
      s"${PemHeaders.BeginPublicKey}\n${Base64.getEncoder.encodeToString(key.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndPublicKey}\n"
    def asPrivateKeyPem: String =
      s"${PemHeaders.BeginPrivateKey}\n${Base64.getEncoder.encodeToString(key.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndPrivateKey}\n"
  }
  implicit class EnhancedPublicKey(val key: PublicKey)                                   extends AnyVal {
    def encoded: String = Base64.getEncoder.encodeToString(key.getEncoded)
    def asPem: String   =
      s"${PemHeaders.BeginPublicKey}\n${Base64.getEncoder.encodeToString(key.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndPublicKey}\n"
  }
  implicit class EnhancedPrivateKey(val key: PrivateKey)                                 extends AnyVal {
    def encoded: String          = Base64.getEncoder.encodeToString(key.getEncoded)
    def encodedAndPadded: String = encoded.grouped(64).mkString("\n")
    def asPem: String            =
      s"${PemHeaders.BeginPrivateKey}\n${Base64.getEncoder.encodeToString(key.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndPrivateKey}\n"
  }
  implicit class EnhancedPKCS10CertificationRequest(val csr: PKCS10CertificationRequest) extends AnyVal {
    def asPem: String =
      s"${PemHeaders.BeginCertificateRequest}\n${Base64.getEncoder.encodeToString(csr.getEncoded).grouped(64).mkString("\n")}\n${PemHeaders.EndCertificateRequest}\n"
  }
}

object SSLSessionJavaHelper {

  val NotAllowed = "CN=NotAllowedCert"
  val BadDN      = s"$NotAllowed, OU=Auto Generated Certs, OU=Otoroshi Certificates, O=Otoroshi"

  def computeKey(session: SSLSession): Option[String] = {
    computeKey(session.toString)
  }

  def computeKey(session: String): Option[String] = {
    Try(session.split(",")(0).replace("[", "")).toOption.map { header =>
      val idAndAlg = header.replace("Session(", "").replace(")", "")
      idAndAlg.contains("|") match {
        case true  => idAndAlg.split('|').toSeq.head
        case false => idAndAlg
      }
    }
  }
}

import scala.util.control.NoStackTrace

case class NoCertificateFoundException(hostname: String)
    extends RuntimeException(s"No certificate found for: $hostname !")
    with NoStackTrace
case class NoHostFoundException()     extends RuntimeException(s"No hostname or aliases found !") with NoStackTrace
case class NoAliasesFoundException()  extends RuntimeException(s"No aliases found in SSLContext !") with NoStackTrace
case class NoHostnameFoundException() extends RuntimeException(s"No hostname found in SSLContext !") with NoStackTrace

case class RawCertificate(
    pemChain: List[String],
    pemPrivateKey: String,
    password: Option[String] = None,
    ca: Boolean = false,
    client: Boolean = false
) {

  import SSLImplicits.*

  def matchesDomain(dom: String): Boolean = sans.exists(d => RegexPool.apply(d).matches(dom))

  lazy val cryptoKeyPair: KeyPair = {
    val privkey           = DynamicSSLEngineProvider.readPrivateKeyUniversal(domain, pemPrivateKey, password).toOption.get
    val pubkey: PublicKey = certificate.get.getPublicKey
    new KeyPair(pubkey, privkey)
  }
  lazy val certificatesChain: List[X509Certificate] = {
    pemChain.flatMap(str => DynamicSSLEngineProvider.readCertificateChain("", str))
  }
  lazy val certificate: Option[X509Certificate]           = certificatesChain.headOption
  lazy val certificatesChainArray: Array[X509Certificate] = certificatesChain.toArray
  lazy val from: DateTime                                 = new DateTime(certificate.get.getNotBefore)
  lazy val to: DateTime                                   = new DateTime(certificate.get.getNotAfter)
  lazy val name: String                                   = certificate.get.getSubjectX500Principal.toString
  lazy val domain: String                                 = certificate.get.domain
  lazy val serial: String                                 = certificate.get.getSerialNumber.toString()
  lazy val sans: List[String]                             = certificate.get.domains.toList
  lazy val cleanChain: String = {
    pemChain
      .map(c => s"${PemHeaders.BeginCertificate}\n$c${PemHeaders.EndCertificate}")
      .flatMap(_.split("\\n"))
      .filterNot(_.trim.isEmpty)
      .mkString("\n")
  }
}

object RawCertificate {
  def fromBundle(bundle: String): Option[RawCertificate] = Try {

    var started = false
    var chain   = List.empty[String]
    var pkey    = ""
    var current = ""

    bundle.split("\\n").foreach { raw =>
      raw.trim match {
        case line if !started && line.startsWith(PemHeaders.BeginCertificate)   => {
          started = true
          current = line
        }
        case line if started && line.startsWith(PemHeaders.EndCertificate)      => {
          started = false
          chain = chain :+ (current + "\n" + line)
        }
        case line if !started && line.startsWith(PemHeaders.BeginPrivateKey)    => {
          started = true
          current = line
        }
        case line if started && line.startsWith(PemHeaders.EndPrivateKey)       => {
          started = false
          pkey = (current + "\n" + line)
        }
        case line if !started && line.startsWith(PemHeaders.BeginPrivateRSAKey) => {
          started = true
          current = line
        }
        case line if started && line.startsWith(PemHeaders.EndPrivateRSAKey)    => {
          started = false
          pkey = (current + "\n" + line)
        }
        case line if !started && line.startsWith(PemHeaders.BeginPrivateECKey)  => {
          started = true
          current = line
        }
        case line if started && line.startsWith(PemHeaders.EndPrivateECKey)     => {
          started = false
          pkey = (current + "\n" + line)
        }
        case line if !started && line.isEmpty                                   => ()
        case line if started && line.isEmpty                                    => ()
        case line if started                                                    => current = current + "\n" + line
        case _                                                                  => ()
      }
    }
    RawCertificate(chain, pkey)
  }.toOption

  def fromChainAndKey(chain: String, pkey: String): Option[RawCertificate] = fromBundle(pkey + "\n\n" + chain)

  def fromChainAndKeyFiles(chainFile: File, pkeyFile: File): Option[RawCertificate] =
    fromChainAndKey(Files.readString(chainFile.toPath), Files.readString(pkeyFile.toPath))
  def fromBundleFile(file: File): Option[RawCertificate]                            = fromBundle(Files.readString(file.toPath))

  def fromChainAndKeyFilesPath(chainPath: String, pkeyPath: String): Option[RawCertificate] =
    fromChainAndKeyFiles(new File(chainPath), new File(pkeyPath))
  def fromBundleFilePath(path: String): Option[RawCertificate]                              = fromBundleFile(new File(path))

  def from(path: String): Option[RawCertificate] = fromBundleFile(new File(path))
  def from(file: File): Option[RawCertificate]   = fromBundleFile(file)
}
