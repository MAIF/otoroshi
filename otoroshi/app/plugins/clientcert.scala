package otoroshi.plugins.clientcert

import java.security.cert.X509Certificate
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.Materializer
import otoroshi.env.Env
import otoroshi.next.plugins.NgClientCertAuthorities
import otoroshi.next.plugins.api.{NgPluginCategory, NgPluginVisibility, NgStep}
import otoroshi.script.*
import otoroshi.utils.RegexPool
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.{DN, MtlsConfig}
import play.api.libs.json.*
import play.api.mvc.Result
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.future.Implicits.*
import otoroshi.utils.http.MtlsConfig

import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}

// MIGRATED
class HasClientCertValidator extends AccessValidator {

  override def name: String = "Client Certificate Only"

  override def description: Option[String] = Some("Check if a client certificate is present in the request")

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def canAccess(context: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    context.request.clientCertificateChain match {
      case Some(chain) => FastFuture.successful(NgClientCertAuthorities.trusted(chain, context.descriptor, name))
      case _           => FastFuture.successful(false)
    }
  }
}

// MIGRATED
class HasClientCertMatchingApikeyValidator extends AccessValidator {

  override def name: String = "Client Certificate + Api Key only"

  override def description: Option[String] =
    Some(
      """Check if a client certificate is present in the request and that the apikey used matches the client certificate.
      |You can set the client cert. DN in an apikey metadata named `allowed-client-cert-dn`
      |""".stripMargin
    )

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def canAccess(context: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    context.request.clientCertificateChain match {
      case Some(chain) if NgClientCertAuthorities.trusted(chain, context.descriptor, name) =>
        context.apikey match {
          case Some(apikey) =>
            apikey.metadata.get("allowed-client-cert-dn") match {
              case Some(dn) =>
                context.request.clientCertificateChain match {
                  case Some(chain) =>
                    chain.headOption match {
                      // the subject of the client certificate, like NgHasClientCertMatchingApikeyValidator: the issuer
                      // is shared by every certificate of the same ca
                      case Some(cert) =>
                        FastFuture.successful(
                          RegexPool(DN(dn).stringify).matches(DN(cert.getSubjectX500Principal.getName).stringify)
                        )
                      case None       => FastFuture.successful(false)
                    }
                  case None        => FastFuture.successful(false)
                }
              case None     => FastFuture.successful(false)
            }
          case None         => FastFuture.successful(false)
        }
      case _       => FastFuture.successful(false)
    }
  }
}

case class SubIss(sn: String, subject: DN, issuer: DN)

// MIGRATED
class HasClientCertMatchingValidator extends AccessValidator {

  override def name: String = "Client certificate matching"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "HasClientCertMatchingValidator" -> Json.obj(
          "serialNumbers"   -> Json.arr(),
          "subjectDNs"      -> Json.arr(),
          "issuerDNs"       -> Json.arr(),
          "regexSubjectDNs" -> Json.arr(),
          "regexIssuerDNs"  -> Json.arr()
        )
      )
    )

  override def description: Option[String] =
    Some("""Check if client certificate matches the following configuration
      |
      |This plugin can accept the following configuration
      |
      |```json
      |{
      |  "HasClientCertMatchingValidator": {
      |    "serialNumbers": [],   // allowed certificated serial numbers
      |    "subjectDNs": [],      // allowed certificated DNs
      |    "issuerDNs": [],       // allowed certificated issuer DNs
      |    "regexSubjectDNs": [], // allowed certificated DNs matching regex
      |    "regexIssuerDNs": [],  // allowed certificated issuer DNs matching regex
      |  }
      |}
      |```
    """.stripMargin)

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def canAccess(context: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    // the leaf only: the chain is the one the client sent, it may append any certificate of its own after a valid leaf
    context.request.clientCertificateChain
      .filter(chain => NgClientCertAuthorities.trusted(chain, context.descriptor, name))
      .map(
        _.take(1).map(cert =>
          SubIss(cert.getSerialNumber.toString(16), DN(cert.getSubjectX500Principal.getName), DN(cert.getIssuerX500Principal.getName))
        )
      ) match {
      case Some(certs) => {
        val config                 = (context.config \ "HasClientCertMatchingValidator")
          .asOpt[JsValue]
          .orElse((context.globalConfig \ "HasClientCertMatchingValidator").asOpt[JsValue])
          .getOrElse(context.config)
        val allowedSerialNumbers   =
          (config \ "serialNumbers").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
        val allowedSubjectDNs      =
          (config \ "subjectDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
        val allowedIssuerDNs       =
          (config \ "issuerDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
        val regexAllowedSubjectDNs =
          (config \ "regexSubjectDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
        val regexAllowedIssuerDNs  =
          (config \ "regexIssuerDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
        if (
          certs.exists(cert => allowedSerialNumbers.contains(cert.sn)) ||
          certs.exists(cert => allowedSubjectDNs.exists(s => RegexPool(s).matches(cert.subject.stringify))) ||
          certs.exists(cert => allowedIssuerDNs.exists(s => RegexPool(s).matches(cert.issuer.stringify))) ||
          certs
            .exists(cert => regexAllowedSubjectDNs.exists(s => RegexPool.regex(s).matches(cert.subject.stringify))) ||
          certs.exists(cert => regexAllowedIssuerDNs.exists(s => RegexPool.regex(s).matches(cert.issuer.stringify)))
        ) {
          FastFuture.successful(true)
        } else {
          FastFuture.successful(false)
        }
      }
      case _           => FastFuture.successful(false)
    }
  }
}

/*
 * # HasClientCertMatchingHttpValidator
 *
 * Like HasClientCertMatchingValidator but with the config. returned by an http call
 *
 * {
 *   "url"          // url for the call
 *   "headers": {}  // http header for the call
 *   "ttl": 600000  // cache ttl
 * }
 *
 */
// MIGRATED
class HasClientCertMatchingHttpValidator extends AccessValidator {

  override def name: String = "Client certificate matching (over http)"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "HasClientCertMatchingHttpValidator" -> Json.obj(
          "url"        -> "http://foo.bar",
          "ttl"        -> 600000,
          "headers"    -> Json.obj(),
          "mtlsConfig" -> Json.obj(
            "certId" -> "...",
            "mtls"   -> false,
            "loose"  -> false
          )
        )
      )
    )

  override def description: Option[String] =
    Some("""Check if client certificate matches the following configuration
      |
      |expected response from http service is
      |
      |```json
      |{
      |  "serialNumbers": [],   // allowed certificated serial numbers
      |  "subjectDNs": [],      // allowed certificated DNs
      |  "issuerDNs": [],       // allowed certificated issuer DNs
      |  "regexSubjectDNs": [], // allowed certificated DNs matching regex
      |  "regexIssuerDNs": [],  // allowed certificated issuer DNs matching regex
      |}
      |```
      |
      |This plugin can accept the following configuration
      |
      |```json
      |{
      |  "HasClientCertMatchingValidator": {
      |    "url": "...",   // url for the call
      |    "headers": {},  // http header for the call
      |    "ttl": 600000,  // cache ttl,
      |    "mtlsConfig": {
      |      "certId": "xxxxx",
      |       "mtls": false,
      |       "loose": false
      |    }
      |  }
      |}
      |```
    """.stripMargin)

  override def configSchema: Option[JsObject] =
    super.configSchema.map(
      _ ++ Json.obj(
        "mtlsConfig.certId" -> Json.obj(
          "type"  -> "select",
          "props" -> Json.obj(
            "label"              -> "certId",
            "placeholer"         -> "Client cert used for mTLS call",
            "valuesFrom"         -> "/bo/api/proxy/api/certificates?client=true",
            "transformerMapping" -> Json.obj("label" -> "name", "value" -> "id")
          )
        )
      )
    )

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  private val cache = new UnboundedTrieMap[String, (Long, JsValue)]

  private def validate(certs: Seq[X509Certificate], values: JsValue): Boolean = {
    val allowedSerialNumbers   =
      (values \ "serialNumbers").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
    val allowedSubjectDNs      =
      (values \ "subjectDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
    val allowedIssuerDNs       =
      (values \ "issuerDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
    val regexAllowedSubjectDNs =
      (values \ "regexSubjectDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
    val regexAllowedIssuerDNs  =
      (values \ "regexIssuerDNs").asOpt[JsArray].map(_.value.map(_.as[String])).getOrElse(Seq.empty[String]).toSeq
    if (
      certs.exists(cert => allowedSerialNumbers.exists(s => s == cert.getSerialNumber.toString(16))) ||
      certs
        .exists(cert => allowedSubjectDNs.exists(s => RegexPool(s).matches(DN(cert.getSubjectX500Principal.getName).stringify))) ||
      certs
        .exists(cert => allowedIssuerDNs.exists(s => RegexPool(s).matches(DN(cert.getIssuerX500Principal.getName).stringify))) ||
      certs.exists(cert =>
        regexAllowedSubjectDNs.exists(s => RegexPool.regex(s).matches(DN(cert.getSubjectX500Principal.getName).stringify))
      ) ||
      certs.exists(cert =>
        regexAllowedIssuerDNs.exists(s => RegexPool.regex(s).matches(DN(cert.getIssuerX500Principal.getName).stringify))
      )
    ) {
      true
    } else {
      false
    }
  }

  private def fetch(url: String, headers: Map[String, String], ttl: Long, mtlsConfig: MtlsConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[JsValue] = {
    env.MtlsWs
      .url(url, mtlsConfig)
      .withHttpHeaders(headers.toSeq*)
      .get()
      .map {
        case r if r.status == 200 =>
          cache.put(url, (System.currentTimeMillis(), r.json))
          r.json
        case _                    =>
          cache.put(url, (System.currentTimeMillis(), Json.obj()))
          Json.obj()
      }
      .recover { case e =>
        e.printStackTrace()
        cache.put(url, (System.currentTimeMillis(), Json.obj()))
        Json.obj()
      }
  }

  override def canAccess(context: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    context.request.clientCertificateChain match {
      case Some(chain) => {
        // the leaf only: the chain is the one the client sent, it may append any certificate of its own after a
        // valid leaf
        val certs           = chain.take(1)
        val config: JsValue = (context.config \ "HasClientCertMatchingHttpValidator")
          .asOpt[JsValue]
          .orElse((context.globalConfig \ "HasClientCertMatchingHttpValidator").asOpt[JsValue])
          .getOrElse(context.config)
        val mtlsConfig      = MtlsConfig.read((config \ "mtlsConfig").asOpt[JsValue])
        val url             = (config \ "url").as[String]
        val headers         = (config \ "headers").asOpt[Map[String, String]].getOrElse(Map.empty)
        val ttl             = (config \ "ttl").asOpt[Long].getOrElse(10 * 60000L)
        val start           = System.currentTimeMillis()
        cache.get(url) match {
          case Some((time, values)) if start - time <= ttl =>
            FastFuture.successful(validate(certs, values))
          case Some((time, values)) if start - time > ttl  =>
            fetch(url, headers, ttl, mtlsConfig)
            FastFuture.successful(validate(certs, values))
          case _                                        =>
            fetch(url, headers, ttl, mtlsConfig).map(b => validate(certs, b))
        }
      }
      case _           => FastFuture.successful(false)
    }
  }
}

// MIGRATED
class ClientCertChainHeader extends RequestTransformer {

  override def name: String = "Client certificate header"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "ClientCertChain" -> Json.obj(
          "pem"    -> Json.obj("send" -> false, "header" -> "X-Client-Cert-Pem"),
          "dns"    -> Json.obj("send" -> false, "header" -> "X-Client-Cert-DNs"),
          "chain"  -> Json.obj("send" -> true, "header" -> "X-Client-Cert-Chain"),
          "claims" -> Json.obj("send" -> false, "name" -> "clientCertChain")
        )
      )
    )

  override def configFlow: Seq[String] =
    Seq(
      "pem.send",
      "pem.header",
      "dns.send",
      "dns.header",
      "chain.send",
      "chain.header",
      "claims.send",
      "claims.name"
    )

  override def configSchema =
    Some(
      Json.obj(
        "pem.send"     -> Json.obj("type" -> "bool", "props" -> Json.obj("label" -> "pem.send")),
        "pem.header"   -> Json.obj("type" -> "string", "props" -> Json.obj("label" -> "pem.header")),
        "dns.send"     -> Json.obj("type" -> "bool", "props" -> Json.obj("label" -> "dns.send")),
        "dns.header"   -> Json.obj("type" -> "string", "props" -> Json.obj("label" -> "dns.header")),
        "chain.send"   -> Json.obj("type" -> "bool", "props" -> Json.obj("label" -> "chain.send")),
        "chain.header" -> Json.obj("type" -> "string", "props" -> Json.obj("label" -> "chain.header")),
        "claims.send"  -> Json.obj("type" -> "bool", "props" -> Json.obj("label" -> "claims.send")),
        "claims.name"  -> Json.obj("type" -> "string", "props" -> Json.obj("label" -> "claims.names"))
      )
    )

  override def description: Option[String] =
    Some("""This plugin pass client certificate informations to the target in headers.
      |
      |This plugin can accept the following configuration
      |
      |```json
      |{
      |  "ClientCertChain": {
      |    "pem": { // send client cert as PEM format in a header
      |      "send": false,
      |      "header": "X-Client-Cert-Pem"
      |    },
      |    "dns": { // send JSON array of DNs in a header
      |      "send": false,
      |      "header": "X-Client-Cert-DNs"
      |    },
      |    "chain": { // send JSON representation of client cert chain in a header
      |      "send": true,
      |      "header": "X-Client-Cert-Chain"
      |    },
      |    "claims": { // pass JSON representation of client cert chain in the otoroshi JWT token
      |      "send": false,
      |      "name": "clientCertChain"
      |    }
      |  }
      |}
      |```
    """.stripMargin)

  private def jsonChain(chain: Seq[X509Certificate]): JsArray = {
    JsArray(
      chain.map(c =>
        Json.obj(
          "subjectDN"    -> DN(c.getSubjectX500Principal.getName).stringify,
          "issuerDN"     -> DN(c.getIssuerX500Principal.getName).stringify,
          "notAfter"     -> c.getNotAfter.getTime,
          "notBefore"    -> c.getNotBefore.getTime,
          "serialNumber" -> c.getSerialNumber.toString(16),
          "subjectCN"    -> Option(DN(c.getSubjectX500Principal.getName).stringify)
            .flatMap(_.split(",").toSeq.map(_.trim).find(_.toLowerCase().startsWith("cn=")))
            .map(_.replace("CN=", "").replace("cn=", ""))
            .getOrElse(DN(c.getSubjectX500Principal.getName).stringify)
            .asInstanceOf[String],
          "issuerCN"     -> Option(DN(c.getIssuerX500Principal.getName).stringify)
            .flatMap(_.split(",").toSeq.map(_.trim).find(_.toLowerCase().startsWith("cn=")))
            .map(_.replace("CN=", "").replace("cn=", ""))
            .getOrElse(DN(c.getIssuerX500Principal.getName).stringify)
            .asInstanceOf[String]
        )
      )
    )
  }

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)

  override def transformRequestWithCtx(
      ctx: TransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, HttpRequest]] = {
    val config          = ctx.configFor("ClientCertChain")
    val pemHeaderName   =
      (config \ "pem" \ "header").asOpt[String].getOrElse(env.Headers.OtoroshiClientCertChain + "-pem")
    val dnsHeaderName   =
      (config \ "dns" \ "header").asOpt[String].getOrElse(env.Headers.OtoroshiClientCertChain + "-dns")
    val chainHeaderName = (config \ "chain" \ "header").asOpt[String].getOrElse(env.Headers.OtoroshiClientCertChain)
    // these headers are only written here: the ones of the caller never go to the backend, sent by this plugin or not
    val names           = Seq(pemHeaderName, dnsHeaderName, chainHeaderName)
    val headers         = ctx.otoroshiRequest.headers.filterNot(h => names.exists(_.equalsIgnoreCase(h._1)))
    ctx.request.clientCertificateChain match {
      case None        => Right(ctx.otoroshiRequest.copy(headers = headers)).future
      case Some(chain) => {

        val sendAsPem = (config \ "pem" \ "send").asOpt[Boolean].getOrElse(false)
        val sendDns   = (config \ "dns" \ "send").asOpt[Boolean].getOrElse(false)
        val sendChain = (config \ "chain" \ "send").asOpt[Boolean].getOrElse(true)

        val sendClaims       = (config \ "claims" \ "send").asOpt[Boolean].getOrElse(false)
        val claimsHeaderName = (config \ "claims" \ "name").asOpt[String].getOrElse("clientCertChain")

        val pemMap   = if (sendAsPem) Map(pemHeaderName -> ctx.request.clientCertChainPemString) else Map.empty
        val dnsMap   =
          if (sendDns)
            Map(
              dnsHeaderName -> Json.stringify(JsArray(chain.map(c => JsString(DN(c.getSubjectX500Principal.getName).stringify))))
            )
          else Map.empty
        val chainMap = if (sendChain) Map(chainHeaderName -> Json.stringify(jsonChain(chain))) else Map.empty

        Right(
          ctx.otoroshiRequest.copy(
            headers = headers ++ pemMap ++ dnsMap ++ chainMap,
            claims =
              if (sendClaims) ctx.otoroshiRequest.claims.withJsArrayClaim(claimsHeaderName, Some(jsonChain(chain)))
              else ctx.otoroshiRequest.claims
          )
        ).future
      }
    }
  }
}
