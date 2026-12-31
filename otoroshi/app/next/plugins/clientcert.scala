package otoroshi.next.plugins

import org.apache.pekko.Done
import org.apache.pekko.stream.Materializer
import otoroshi.utils.Base64Codec
import org.joda.time.DateTime
import otoroshi.cluster.ClusterAgent
import otoroshi.env.Env
import otoroshi.gateway.Errors
import otoroshi.models.{ApiKey, EntityLocation, RemainingQuotas, RouteIdentifier, ServiceDescriptor, ServiceDescriptorIdentifier}
import otoroshi.next.models.{MtlsAccessModeConfiguration, NgRoute, NgTlsConfig}
import otoroshi.next.plugins.api.*
import otoroshi.security.IdGenerator
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.utils.RegexPool
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.DN
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import com.github.blemale.scaffeine.Scaffeine
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import java.security.cert.X509Certificate
import scala.concurrent.duration.{DurationInt, DurationLong}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class NgClientCertAuthoritiesConfig(trustedCaRefs: Seq[String] = Seq.empty) extends NgPluginConfig {
  override def json: JsValue = Json.obj("trusted_ca_refs" -> trustedCaRefs)
}

object NgClientCertAuthoritiesConfig {
  val format = new Format[NgClientCertAuthoritiesConfig] {
    override def writes(o: NgClientCertAuthoritiesConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgClientCertAuthoritiesConfig] =
      JsSuccess(NgClientCertAuthoritiesConfig(MtlsAccessModeConfiguration.readTrustedCaRefs(json)))
  }
}

// the authorities whose client certificates a route accepts, and the apikey of a client certificate
object NgClientCertAuthorities {

  private val logger = Logger("otoroshi-plugins-client-cert-authorities")

  // the routes that refused a certificate, warned about once an hour each
  private val warnedRoutes = Scaffeine().expireAfterWrite(1.hour).maximumSize(1000).build[String, java.lang.Boolean]()

  def trusted(trustedCaRefs: Seq[String], chain: Seq[X509Certificate], route: NgRoute, plugin: String)(using
      env: Env
  ): Boolean = trusted(trustedCaRefs, chain, route.location, route.id, s"the plugin '$plugin'")

  // the plugins of the former engine have no list of authorities
  def trusted(chain: Seq[X509Certificate], descriptor: ServiceDescriptor, plugin: String)(using env: Env): Boolean =
    trusted(Seq.empty, chain, descriptor.location, descriptor.id, s"the plugin '$plugin'")

  // with `trusted_ca_refs`, the chain has to lead to one of those certificates of the store. Without it, to an
  // authority the organization of the route can read: the handshake accepts the ones of every organization
  def trusted(
      trustedCaRefs: Seq[String],
      chain: Seq[X509Certificate],
      location: EntityLocation,
      routeId: String,
      from: => String
  )(using env: Env): Boolean = {
    if (trustedCaRefs.nonEmpty) {
      NgClientCertApikeyExtractor.trusted(trustedCaRefs, chain, routeId, from)
    } else {
      val ok = DynamicSSLEngineProvider.isClientTrustedBy(location.tenant, chain, env)
      if (!ok && warnedRoutes.getIfPresent(routeId).isEmpty) {
        warnedRoutes.put(routeId, java.lang.Boolean.TRUE)
        logger.warn(
          s"a client certificate was refused by $from on the route '$routeId': no certificate that the organization " +
          s"'${location.tenant.value}' can read signed it. To accept its authority, name it in `trusted_ca_refs`, move " +
          "it to the organization '*', or name the authorities of the instance in `tlsSettings.trustedCAsServer`"
        )
      }
      ok
    }
  }

  private def encodedId(parts: String*): String = Base64Codec.encodeToString(parts.mkString("-").getBytes)

  // two authorities can give the same subject and the same serial number
  def apikeyId(cert: X509Certificate): String = encodedId(
    DN(cert.getSubjectX500Principal.getName).stringify,
    cert.getSerialNumber.toString,
    DN(cert.getIssuerX500Principal.getName).stringify
  )

  // the id of the apikeys made before the issuer was in it
  private def formerApikeyId(cert: X509Certificate): String =
    encodedId(DN(cert.getSubjectX500Principal.getName).stringify, cert.getSerialNumber.toString)

  def findApikey(cert: X509Certificate)(using env: Env, ec: ExecutionContext): Future[Option[ApiKey]] = {
    val formerId = formerApikeyId(cert)
    env.proxyState.apikey(formerId) match {
      case Some(apikey) => apikey.some.vfuture
      case None         =>
        env.datastores.apiKeyDataStore.findById(apikeyId(cert)).flatMap {
          case Some(apikey) => apikey.some.vfuture
          case None         => env.datastores.apiKeyDataStore.findById(formerId)
        }
    }
  }
}

class NgHasClientCertValidator extends NgAccessValidator {

  override def name: String                                = "Client Certificate Only"
  override def description: Option[String]                 = "Check if a client certificate is present in the request".some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def defaultConfigObject: Option[NgPluginConfig] = NgClientCertAuthoritiesConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx
      .cachedConfig(internalName)(NgClientCertAuthoritiesConfig.format)
      .getOrElse(NgClientCertAuthoritiesConfig())
    ctx.request.clientCertificateChain match {
      case Some(chain) if NgClientCertAuthorities.trusted(config.trustedCaRefs, chain, ctx.route, name) =>
        NgAccess.NgAllowed.vfuture
      case _       =>
        Errors
          .craftResponseResult(
            "forbidden",
            Results.Forbidden,
            ctx.request,
            None,
            None,
            duration = ctx.report.getDurationNow(),
            overhead = ctx.report.getOverheadInNow(),
            attrs = ctx.attrs,
            maybeRoute = ctx.route.some
          )
          .map(r => NgAccess.NgDenied(r))
    }
  }
}

class NgHasClientCertMatchingApikeyValidator extends NgAccessValidator {

  override def name: String                = "Client Certificate + Api Key only"
  override def description: Option[String] =
    """Check if a client certificate is present in the request and that the apikey used matches the client certificate.
        |You can set the client cert. DN in an apikey metadata named `allowed-client-cert-dn`
        |""".stripMargin.some

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def defaultConfigObject: Option[NgPluginConfig] = NgClientCertAuthoritiesConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  def forbidden(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    Errors
      .craftResponseResult(
        "forbidden",
        Results.Forbidden,
        ctx.request,
        None,
        None,
        duration = ctx.report.getDurationNow(),
        overhead = ctx.report.getOverheadInNow(),
        attrs = ctx.attrs,
        maybeRoute = ctx.route.some
      )
      .map(r => NgAccess.NgDenied(r))
  }

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = ctx
      .cachedConfig(internalName)(NgClientCertAuthoritiesConfig.format)
      .getOrElse(NgClientCertAuthoritiesConfig())
    ctx.request.clientCertificateChain
      .filter(chain => NgClientCertAuthorities.trusted(config.trustedCaRefs, chain, ctx.route, name))
      .flatMap(_.headOption)
      .flatMap { cert =>
        ctx.apikey
          .flatMap(_.metadata.get("allowed-client-cert-dn"))
          .map { dn =>
            val subject = DN(cert.getSubjectX500Principal.getName).stringify
            if (RegexPool(DN(dn).stringify).matches(subject))
              NgAccess.NgAllowed.vfuture
            else
              forbidden(ctx)
          }
      }
      .getOrElse(forbidden(ctx))
  }
}

case class SubIss(sn: String, subject: DN, issuer: DN)

case class NgHasClientCertMatchingValidatorConfig(
    mandatory: Boolean = true,
    serialNumbers: Seq[String] = Seq.empty,
    subjectDNs: Seq[String] = Seq.empty,
    issuerDNs: Seq[String] = Seq.empty,
    regexSubjectDNs: Seq[String] = Seq.empty,
    regexIssuerDNs: Seq[String] = Seq.empty,
    trustedCaRefs: Seq[String] = Seq.empty
) extends NgPluginConfig {
  override def json: JsValue = Json.obj(
    "mandatory"         -> mandatory,
    "serial_numbers"    -> serialNumbers,
    "subject_dns"       -> subjectDNs,
    "issuer_dns"        -> issuerDNs,
    "regex_subject_dns" -> regexSubjectDNs,
    "regex_issuer_dns"  -> regexIssuerDNs,
    "trusted_ca_refs"   -> trustedCaRefs
  )
}

object NgHasClientCertMatchingValidatorConfig {
  val format = new Format[NgHasClientCertMatchingValidatorConfig] {
    override def writes(o: NgHasClientCertMatchingValidatorConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgHasClientCertMatchingValidatorConfig] = Try {
      NgHasClientCertMatchingValidatorConfig(
        mandatory = json.select("mandatory").asOptBoolean.getOrElse(true),
        serialNumbers = json.select("serial_numbers").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        subjectDNs = json.select("subject_dns").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        issuerDNs = json.select("issuer_dns").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        regexSubjectDNs = json.select("regex_subject_dns").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        regexIssuerDNs = json.select("regex_issuer_dns").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        trustedCaRefs = MtlsAccessModeConfiguration.readTrustedCaRefs(json)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgHasClientCertMatchingValidator extends NgAccessValidator {

  override def name: String                                = "Client certificate matching"
  override def description: Option[String]                 = "Check if client certificate matches the following configuration".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHasClientCertMatchingValidatorConfig().some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                          = Seq(NgStep.ValidateAccess)

  def forbidden(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    Errors
      .craftResponseResult(
        "forbidden",
        Results.Forbidden,
        ctx.request,
        None,
        None,
        duration = ctx.report.getDurationNow(),
        overhead = ctx.report.getOverheadInNow(),
        attrs = ctx.attrs,
        maybeRoute = ctx.route.some
      )
      .map(r => NgAccess.NgDenied(r))
  }

  override def access(context: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val config = context
      .cachedConfig(internalName)(NgHasClientCertMatchingValidatorConfig.format)
      .getOrElse(NgHasClientCertMatchingValidatorConfig())
    val chain  = context.request.clientCertificateChain
    chain
      .map(
        _.map(cert =>
          SubIss(cert.getSerialNumber.toString(16), DN(cert.getSubjectX500Principal.getName), DN(cert.getIssuerX500Principal.getName))
        )
      ) match {
      // the names are only worth the authority that wrote them
      case Some(_) if !NgClientCertAuthorities.trusted(config.trustedCaRefs, chain.get, context.route, name) =>
        forbidden(context)
      case Some(certs)            => {
        // the leaf only: the chain is the one the client sent, it may append any certificate of its own after a
        // valid leaf
        if (
          certs.headOption.exists { cert =>
            config.serialNumbers.contains(cert.sn) ||
            config.subjectDNs.exists(s => RegexPool(s).matches(cert.subject.stringify)) ||
            config.issuerDNs.exists(s => RegexPool(s).matches(cert.issuer.stringify)) ||
            config.regexSubjectDNs.exists(s => RegexPool.regex(s).matches(cert.subject.stringify)) ||
            config.regexIssuerDNs.exists(s => RegexPool.regex(s).matches(cert.issuer.stringify))
          }
        ) {
          NgAccess.NgAllowed.vfuture
        } else {
          forbidden(context)
        }
      }
      case _ if config.mandatory  => forbidden(context)
      case _                      => NgAccess.NgAllowed.vfuture
    }
  }
}

case class NgClientCertChainHeaderConfig(
    sendPem: Boolean = false,
    pemHeaderName: String = "X-Client-Cert-Pem",
    sendDns: Boolean = false,
    dnsHeaderName: String = "X-Client-Cert-DNs",
    sendChain: Boolean = false,
    chainHeaderName: String = "X-Client-Cert-Chain"
) extends NgPluginConfig {
  def json: JsValue = Json.obj(
    "send_pem"          -> sendPem,
    "pem_header_name"   -> pemHeaderName,
    "send_dns"          -> sendDns,
    "dns_header_name"   -> dnsHeaderName,
    "send_chain"        -> sendChain,
    "chain_header_name" -> chainHeaderName
  )
}

object NgClientCertChainHeaderConfig {
  val format = new Format[NgClientCertChainHeaderConfig] {
    override def writes(o: NgClientCertChainHeaderConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgClientCertChainHeaderConfig] = Try {
      NgClientCertChainHeaderConfig(
        sendPem = json.select("send_pem").asOpt[Boolean].getOrElse(false),
        pemHeaderName = json.select("pem_header_name").asOpt[String].getOrElse("X-Client-Cert-Pem"),
        sendDns = json.select("send_dns").asOpt[Boolean].getOrElse(false),
        dnsHeaderName = json.select("dns_header_name").asOpt[String].getOrElse("X-Client-Cert-DNs"),
        sendChain = json.select("send_chain").asOpt[Boolean].getOrElse(false),
        chainHeaderName = json.select("chain_header_name").asOpt[String].getOrElse("X-Client-Cert-Chain")
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgClientCertChainHeader extends NgRequestTransformer {

  override def name: String                = "Client certificate header"
  override def description: Option[String] =
    "This plugin pass client certificate informations to the target in headers. The same headers sent by the caller are always removed".some

  override def defaultConfigObject: Option[NgPluginConfig] = NgClientCertChainHeaderConfig().some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Headers)
  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)

  private def jsonChain(chain: Seq[X509Certificate]): JsArray =
    JsArray(
      chain.map { c =>
        val subjectDN = DN(c.getSubjectX500Principal.getName).stringify
        val issuerDN  = DN(c.getIssuerX500Principal.getName).stringify

        val subjectCN: String = subjectDN
          .split(",")
          .iterator
          .map(_.trim)
          .find(_.toLowerCase.startsWith("cn="))
          .map(_.drop(3))
          .getOrElse(subjectDN)

        val issuerCN: String = issuerDN
          .split(",")
          .iterator
          .map(_.trim)
          .find(_.toLowerCase.startsWith("cn="))
          .map(_.drop(3))
          .getOrElse(issuerDN)

        Json.obj(
          "subjectDN"    -> subjectDN,
          "issuerDN"     -> issuerDN,
          "notAfter"     -> c.getNotAfter.getTime,
          "notBefore"    -> c.getNotBefore.getTime,
          "serialNumber" -> c.getSerialNumber.toString(16),
          "subjectCN"    -> subjectCN,
          "issuerCN"     -> issuerCN
        )
      }
    )

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config  = ctx
      .cachedConfig(internalName)(NgClientCertChainHeaderConfig.format)
      .getOrElse(NgClientCertChainHeaderConfig())
    // these headers are only written here: the ones of the caller never go to the backend, sent by this plugin or not
    val names   = Seq(config.pemHeaderName, config.dnsHeaderName, config.chainHeaderName)
    val headers = ctx.otoroshiRequest.headers.filterNot(h => names.exists(_.equalsIgnoreCase(h._1)))
    ctx.request.clientCertificateChain match {
      case None        => Right(ctx.otoroshiRequest.copy(headers = headers)).future
      case Some(chain) => {
        val pemMap   =
          if (config.sendPem)
            Map(config.pemHeaderName -> ctx.request.inlinePem)
          else Map.empty
        val dnsMap   =
          if (config.sendDns)
            Map(
              config.dnsHeaderName -> Json.stringify(
                JsArray(chain.map(c => JsString(DN(c.getSubjectX500Principal.getName).stringify)))
              )
            )
          else Map.empty
        val chainMap =
          if (config.sendChain) Map(config.chainHeaderName -> Json.stringify(jsonChain(chain))) else Map.empty

        Right(
          ctx.otoroshiRequest.copy(
            headers = headers ++ pemMap ++ dnsMap ++ chainMap
          )
        ).future
      }
    }
  }
}

case class NgCertificateAsApikeyConfig(
    readOnly: Boolean = false,
    allowClientIdOnly: Boolean = false,
    throttlingQuota: Long = 100,
    dailyQuota: Long = RemainingQuotas.MaxValue,
    monthlyQuota: Long = RemainingQuotas.MaxValue,
    constrainedServicesOnly: Boolean = false,
    tags: Seq[String] = Seq.empty,
    metadata: Map[String, String] = Map.empty,
    trustedCaRefs: Seq[String] = Seq.empty
) extends NgPluginConfig {
  def json: JsValue = Json.obj(
    "read_only"                 -> readOnly,
    "allow_client_id_only"      -> allowClientIdOnly,
    "throttling_quota"          -> throttlingQuota,
    "daily_quota"               -> dailyQuota,
    "monthly_quota"             -> monthlyQuota,
    "constrained_services_only" -> constrainedServicesOnly,
    "tags"                      -> tags,
    "metadata"                  -> metadata,
    "trusted_ca_refs"           -> trustedCaRefs
  )
}

object NgCertificateAsApikeyConfig {
  val format = new Format[NgCertificateAsApikeyConfig] {
    override def writes(o: NgCertificateAsApikeyConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgCertificateAsApikeyConfig] = Try {
      NgCertificateAsApikeyConfig(
        readOnly = json.select("read_only").asOpt[Boolean].getOrElse(false),
        allowClientIdOnly = json.select("allow_client_id_only").asOpt[Boolean].getOrElse(false),
        throttlingQuota = json.select("throttling_quota").asOpt[Long].getOrElse(100L),
        dailyQuota = json.select("daily_quota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
        monthlyQuota = json.select("monthly_quota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
        constrainedServicesOnly = json.select("constrained_services_only").asOpt[Boolean].getOrElse(false),
        tags = json.select("tags").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        metadata = json.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        trustedCaRefs = MtlsAccessModeConfiguration.readTrustedCaRefs(json)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgCertificateAsApikey extends NgPreRouting {

  override def name: String                                = "Client certificate as apikey"
  override def description: Option[String]                 =
    "This plugin uses client certificate as an apikey. The apikey will be stored for classic apikey usage".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgCertificateAsApikeyConfig().some

  override def multiInstance: Boolean            = true
  override def core: Boolean                     = true
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.PreRoute)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.DatastoreAccess)

  override def preRoute(
      ctx: NgPreRoutingContext
  )(using env: Env, ec: ExecutionContext): Future[Either[NgPreRoutingError, Done]] = {
    val config =
      ctx.cachedConfig(internalName)(NgCertificateAsApikeyConfig.format).getOrElse(NgCertificateAsApikeyConfig())
    ctx.request.clientCertificateChain
      // a certificate of another authority is not a consumer of this route
      .filter(chain => NgClientCertAuthorities.trusted(config.trustedCaRefs, chain, ctx.route, name))
      .flatMap(_.headOption) match {
      case None       => Done.rightf
      case Some(cert) => {
        val serialNumber = cert.getSerialNumber.toString
        val subjectDN    = DN(cert.getSubjectX500Principal.getName).stringify
        val clientId     = NgClientCertAuthorities.apikeyId(cert)
        NgClientCertAuthorities
          .findApikey(cert)
          .flatMap {
            case Some(apikey) => apikey.vfuture
            case None         => {
              val apikey = ApiKey(
                clientId = clientId,
                clientSecret = IdGenerator.token(128),
                clientName = s"$subjectDN ($serialNumber)",
                authorizedEntities = Seq(RouteIdentifier(ctx.route.id)),
                validUntil = Some(new DateTime(cert.getNotAfter)),
                readOnly = config.readOnly,
                allowClientIdOnly = config.allowClientIdOnly,
                throttlingQuota = config.throttlingQuota,
                dailyQuota = config.dailyQuota,
                monthlyQuota = config.monthlyQuota,
                constrainedServicesOnly = config.constrainedServicesOnly,
                tags = config.tags,
                metadata = config.metadata
              )
              if (env.clusterConfig.mode.isWorker) {
                ClusterAgent.clusterSaveApikey(env, apikey)(using ec, env.otoroshiMaterializer)
              }
              apikey.save().map(_ => apikey)
            }
          }
          .map { apikey =>
            ctx.attrs.put(otoroshi.plugins.Keys.ApiKeyKey -> apikey)
            Done.right
          }
      }
    }
  }
}

case class NgHasClientCertMatchingHttpValidatorConfig(
    url: String = "https://validate.foo.bar",
    method: String = "GET",
    timeout: Long = 2000,
    headers: Map[String, String] = Map.empty,
    tls: NgTlsConfig = NgTlsConfig.default
) extends NgPluginConfig {
  override def json: JsValue = Json.obj(
    "url"     -> url,
    "method"  -> method,
    "timeout" -> timeout,
    "headers" -> headers,
    "tls"     -> tls.json
  )
}

object NgHasClientCertMatchingHttpValidatorConfig {
  val format = new Format[NgHasClientCertMatchingHttpValidatorConfig] {
    override def writes(o: NgHasClientCertMatchingHttpValidatorConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgHasClientCertMatchingHttpValidatorConfig] = Try {
      NgHasClientCertMatchingHttpValidatorConfig(
        url = json.select("url").asString,
        method = json.select("method").asOpt[String].getOrElse("GET"),
        timeout = json.select("timeout").asOpt[Long].getOrElse(2000),
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        tls = json
          .select("tls")
          .asOpt[JsValue]
          .flatMap(json => NgTlsConfig.format.reads(json).asOpt)
          .getOrElse(NgTlsConfig.default)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgHasClientCertMatchingHttpValidator extends NgAccessValidator {

  override def name: String                                = "Client certificate matching (over http)"
  override def description: Option[String]                 =
    "Check if client certificate matches the following fetched from an http endpoint".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHasClientCertMatchingHttpValidatorConfig().some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                          = Seq(NgStep.ValidateAccess)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.ExternalCalls, NgPluginFlag.LocalState)
  private val cache                                        = new UnboundedTrieMap[String, (Long, JsValue)]

  def forbidden(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    Errors
      .craftResponseResult(
        "forbidden",
        Results.Forbidden,
        ctx.request,
        None,
        None,
        duration = ctx.report.getDurationNow(),
        overhead = ctx.report.getOverheadInNow(),
        attrs = ctx.attrs,
        maybeRoute = ctx.route.some
      )
      .map(r => NgAccess.NgDenied(r))
  }

  private def validate(certs: Seq[X509Certificate], values: JsValue, ctx: NgAccessContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[NgAccess] = {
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
    // the leaf only: the chain is the one the client sent, it may append any certificate of its own after a valid leaf
    if (
      certs.headOption.exists { cert =>
        allowedSerialNumbers.exists(_ == cert.getSerialNumber.toString(16)) ||
        allowedSubjectDNs.exists(r => RegexPool(r).matches(DN(cert.getSubjectX500Principal.getName).stringify)) ||
        allowedIssuerDNs.exists(r => RegexPool(r).matches(DN(cert.getIssuerX500Principal.getName).stringify)) ||
        regexAllowedSubjectDNs
          .exists(r => RegexPool.regex(r).matches(DN(cert.getSubjectX500Principal.getName).stringify)) ||
        regexAllowedIssuerDNs.exists(r => RegexPool.regex(r).matches(DN(cert.getIssuerX500Principal.getName).stringify))
      }
    ) {
      NgAccess.NgAllowed.vfuture
    } else {
      forbidden(ctx)
    }
  }

  private def fetch(method: String, url: String, headers: Map[String, String], timeout: Long, tls: NgTlsConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[JsValue] = {
    env.MtlsWs
      .url(url, tls.legacy)
      .withMethod(method)
      .withHttpHeaders(headers.toSeq*)
      .withRequestTimeout(timeout.millis)
      .execute()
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

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    ctx.request.clientCertificateChain match {
      case Some(certs) => {
        val config = ctx
          .cachedConfig(internalName)(NgHasClientCertMatchingHttpValidatorConfig.format)
          .getOrElse(NgHasClientCertMatchingHttpValidatorConfig())
        val start  = System.currentTimeMillis()
        cache.get(config.url) match {
          case None                                                   =>
            fetch(config.method, config.url, config.headers, config.timeout, config.tls).flatMap(b =>
              validate(certs, b, ctx)
            )
          case Some((time, values)) if start - time <= config.timeout =>
            validate(certs, values, ctx)
          case Some((time, values)) if start - time > config.timeout  =>
            fetch(config.method, config.url, config.headers, config.timeout, config.tls)
            validate(certs, values, ctx)
          case other => throw new IllegalStateException(s"unreachable case: $other")
        }
      }
      case _           => forbidden(ctx)
    }
  }
}

// ---------------------------------------------------------------------------------------------------------------------
// RFC 9440 — Client-Cert HTTP Header Field
// https://datatracker.ietf.org/doc/rfc9440/
//
// Server-side: when Otoroshi terminates TLS with a client certificate, forward the certificate to the upstream
// using the standardized `Client-Cert` (end-entity) and `Client-Cert-Chain` (intermediates) headers as structured-field
// byte sequences (RFC 8941). Any incoming Client-Cert / Client-Cert-Chain headers from the original request are
// stripped before injection to defeat spoofing by untrusted clients (RFC 9440 §3 Security Considerations).
// ---------------------------------------------------------------------------------------------------------------------

case class NgRfc9440ClientCertHeaderConfig(
    sendChain: Boolean = true
) extends NgPluginConfig {
  def json: JsValue = Json.obj(
    "send_chain" -> sendChain
  )
}

object NgRfc9440ClientCertHeaderConfig {
  val format = new Format[NgRfc9440ClientCertHeaderConfig] {
    override def writes(o: NgRfc9440ClientCertHeaderConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgRfc9440ClientCertHeaderConfig] = Try {
      NgRfc9440ClientCertHeaderConfig(
        sendChain = json.select("send_chain").asOpt[Boolean].getOrElse(true)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgRfc9440ClientCertHeader extends NgRequestTransformer {

  override def name: String                                = "Client certificate header (RFC 9440)"
  override def description: Option[String]                 =
    "Forwards the TLS client certificate to the backend per RFC 9440 (`Client-Cert` and `Client-Cert-Chain` headers)".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgRfc9440ClientCertHeaderConfig().some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Headers)
  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = Seq("send_chain")
  override def configSchema: Option[JsObject] = Some(
    Json.obj(
      "send_chain" -> Json.obj(
        "type"  -> "bool",
        "label" -> "Send chain",
        "help"  -> "When true, also emit the `Client-Cert-Chain` header carrying the intermediate certificates."
      )
    )
  )

  private val LeafHeaderName  = "Client-Cert"
  private val ChainHeaderName = "Client-Cert-Chain"

  // RFC 8941 byte-sequence: the base64 payload is wrapped between two colons with no whitespace.
  private def asByteSequence(cert: X509Certificate): Option[String] =
    Try(java.util.Base64.getEncoder.encodeToString(cert.getEncoded)).toOption.map(b64 => s":$b64:")

  private def stripIncoming(headers: Map[String, String]): Map[String, String] =
    headers.filterNot { case (k, _) =>
      k.equalsIgnoreCase(LeafHeaderName) || k.equalsIgnoreCase(ChainHeaderName)
    }

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val stripped = stripIncoming(ctx.otoroshiRequest.headers)
    ctx.request.clientCertificateChain match {
      case None                         => Right(ctx.otoroshiRequest.copy(headers = stripped)).future
      case Some(chain) if chain.isEmpty => Right(ctx.otoroshiRequest.copy(headers = stripped)).future
      case Some(chain)                  =>
        val config        = ctx
          .cachedConfig(internalName)(NgRfc9440ClientCertHeaderConfig.format)
          .getOrElse(NgRfc9440ClientCertHeaderConfig())
        val leaf          = chain.head
        val intermediates = chain.drop(1)
        asByteSequence(leaf) match {
          case None              => Right(ctx.otoroshiRequest.copy(headers = stripped)).future
          case Some(leafEncoded) =>
            val withLeaf     = stripped + (LeafHeaderName -> leafEncoded)
            val finalHeaders =
              if (config.sendChain && intermediates.nonEmpty) {
                val encodedChain = intermediates.flatMap(asByteSequence)
                if (encodedChain.isEmpty) withLeaf
                else withLeaf + (ChainHeaderName -> encodedChain.mkString(", "))
              } else withLeaf
            Right(ctx.otoroshiRequest.copy(headers = finalHeaders)).future
        }
    }
  }
}
