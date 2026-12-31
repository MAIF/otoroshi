package otoroshi.plugins.oidc

import java.util.concurrent.TimeUnit
import play.api.libs.ws.WSBodyWritables.given
import java.util.concurrent.atomic.AtomicReference
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import otoroshi.auth.GenericOauth2ModuleConfig
import otoroshi.cluster.ClusterAgent
import otoroshi.utils.Base64Codec
import com.auth0.jwt.JWT
import otoroshi.env.Env
import otoroshi.gateway.Errors
import otoroshi.models.*
import otoroshi.next.plugins.api.{NgPluginCategory, NgPluginVisibility, NgStep}
import otoroshi.script.*
import otoroshi.utils.{RegexPool, TypedMap}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyWritables.writeableOf_urlEncodedSimpleForm
import play.api.libs.ws.WSAuthScheme
import play.api.mvc.Results.TooManyRequests
import play.api.mvc.{RequestHeader, Result, Results}
import otoroshi.security.IdGenerator
import otoroshi.utils.cache.Caches

import scala.concurrent.duration.Duration
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}

// MIGRATED
class OIDCHeaders extends RequestTransformer {

  override def name: String = "OIDC headers"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "OIDCHeaders" -> Json.obj(
          "profile"     -> Json.obj(
            "send"       -> true,
            "headerName" -> "X-OIDC-User"
          ),
          "idtoken"     -> Json.obj(
            "send"       -> false,
            "name"       -> "id_token",
            "headerName" -> "X-OIDC-Id-Token",
            "jwt"        -> true
          ),
          "accesstoken" -> Json.obj(
            "send"       -> false,
            "name"       -> "access_token",
            "headerName" -> "X-OIDC-Access-Token",
            "jwt"        -> true
          )
        )
      )
    )

  override def description: Option[String] =
    Some("""This plugin injects headers containing tokens and profile from current OIDC provider.
      |
      |This plugin can accept the following configuration
      |
      |```json
      |{
      |  "OIDCHeaders": {
      |    "profile": {
      |      "send": true,
      |      "headerName": "X-OIDC-User"
      |    },
      |    "idtoken": {
      |      "send": false,
      |      "name": "id_token",
      |      "headerName": "X-OIDC-Id-Token",
      |      "jwt": true
      |    },
      |    "accesstoken": {
      |      "send": false,
      |      "name": "access_token",
      |      "headerName": "X-OIDC-Access-Token",
      |      "jwt": true
      |    }
      |  }
      |}
      |```
    """.stripMargin)

  override def configSchema: Option[JsObject] =
    Some(
      Json
        .parse(
          """{"accesstoken.headerName":{"type":"string","props":{"label":"accesstoken.headerName"}},"idtoken.headerName":{"type":"string","props":{"label":"idtoken.headerName"}},"idtoken.name":{"type":"string","props":{"label":"idtoken.name"}},"accesstoken.name":{"type":"string","props":{"label":"accesstoken.name"}},"idtoken.send":{"type":"bool","props":{"label":"idtoken.send"}},"profile.headerName":{"type":"string","props":{"label":"profile.headerName"}},"accesstoken.send":{"type":"bool","props":{"label":"accesstoken.send"}},"idtoken.jwt":{"type":"bool","props":{"label":"idtoken.jwt"}},"profile.send":{"type":"bool","props":{"label":"profile.send"}},"accesstoken.jwt":{"type":"bool","props":{"label":"accesstoken.jwt"}}}""".stripMargin
        )
        .as[JsObject]
    )

  override def configFlow: Seq[String] =
    Seq(
      "profile.send",
      "profile.headerName",
      "idtoken.send",
      "idtoken.name",
      "idtoken.headerName",
      "idtoken.jwt",
      "accesstoken.send",
      "accesstoken.name",
      "accesstoken.headerName",
      "accesstoken.jwt"
    )

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)

  private def extract(payload: JsValue, name: String, jwt: Boolean): String = {
    (payload \ name).asOpt[String] match {
      case None               => "--"
      case Some(value) if jwt =>
        Try(new String(Base64Codec.decode(value.split("\\.")(1)))).getOrElse("--")
      case Some(value)        => value
    }
  }

  override def transformRequestWithCtx(
      ctx: TransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, HttpRequest]] = {
    ctx.user match {
      case Some(user) if user.token.asOpt[JsObject].exists(_.value.nonEmpty) => {

        val config = ctx.configFor("OIDCHeaders")

        val sendProfile       = (config \ "profile" \ "send").asOpt[Boolean].getOrElse(true)
        val profileHeaderName = (config \ "profile" \ "headerName").asOpt[String].getOrElse("X-OIDC-User")

        val sendIdToken       = (config \ "idtoken" \ "send").asOpt[Boolean].getOrElse(false)
        val idTokenName       = (config \ "idtoken" \ "name").asOpt[String].getOrElse("id_token")
        val idTokenHeaderName = (config \ "idtoken" \ "headerName").asOpt[String].getOrElse("X-OIDC-Id-Token")
        val idTokenJwt        = (config \ "idtoken" \ "jwt").asOpt[Boolean].getOrElse(true)

        val sendAccessToken       = (config \ "accesstoken" \ "send").asOpt[Boolean].getOrElse(false)
        val accessTokenName       = (config \ "accesstoken" \ "name").asOpt[String].getOrElse("access_token")
        val accessTokenHeaderName =
          (config \ "accesstoken" \ "headerName").asOpt[String].getOrElse("X-OIDC-Access-Token")
        val accessTokenJwt        = (config \ "accesstoken" \ "jwt").asOpt[Boolean].getOrElse(true)

        val profileMap     = if (sendProfile) Map(profileHeaderName -> Json.stringify(user.profile)) else Map.empty
        val idTokenMap     =
          if (sendIdToken) Map(idTokenHeaderName -> extract(user.token, idTokenName, idTokenJwt)) else Map.empty
        val accessTokenMap =
          if (sendAccessToken) Map(accessTokenHeaderName -> extract(user.token, accessTokenName, accessTokenJwt))
          else Map.empty

        Right(
          ctx.otoroshiRequest.copy(
            headers = ctx.otoroshiRequest.headers ++ profileMap ++ idTokenMap ++ accessTokenMap
          )
        ).future
      }
      case _ => Right(ctx.otoroshiRequest).future
    }
  }
}

// MIGRATED
class OIDCAccessTokenValidator extends AccessValidator {

  override def name: String = "OIDC access_token validator"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "OIDCAccessTokenValidator" -> Json.obj(
          "enabled"    -> true,
          "atLeastOne" -> false,
          "config"     -> basicConfig.toJson
        )
      )
    )

  override def description: Option[String] =
    Some(
      s"""This plugin will use the third party apikey configuration and apply it while keeping the apikey mecanism of otoroshi.
           |Use it to combine apikey validation and OIDC access_token validation.
           |
           |This plugin can accept the following configuration
           |
           |```json
           |{
           |  "OIDCAccessTokenValidator": {
           |    "enabled": true,
           |    "atLeastOne": false,
           |    // config is optional and can be either an object config or an array of objects
           |    "config": ${basicConfig.toJson.prettify}
           |  }
           |}
           |```
         """.stripMargin
    )

  private val basicConfig = OIDCThirdPartyApiKeyConfig(
    enabled = true,
    oidcConfigRef = "some-oidc-auth-module-id".some
  )

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def canAccess(ctx: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    val conf       = ctx.configFor("OIDCAccessTokenValidators")
    val enabled    = (conf \ "enabled").asOpt[Boolean].getOrElse(false)
    // val useDescriptorConfig = (conf \ "useDescriptorConfig").asOpt[Boolean].getOrElse(false)
    val atLeastOne = (conf \ "atLeastOne").asOpt[Boolean].getOrElse(false)
    if (enabled) {

      val configs: Seq[ThirdPartyApiKeyConfig] = {
        (conf \ "config").asOpt[JsValue] match {
          // case None if useDescriptorConfig => Seq(ctx.descriptor.thirdPartyApiKey)
          // case None if !useDescriptorConfig => Seq.empty
          case None    => Seq.empty
          case Some(_) => {
            (conf \ "config")
              .asOpt[JsObject]
              .map(o => Seq(o))
              .orElse((conf \ "config").asOpt[JsArray].map(_.value))
              .map(seq =>
                seq.map(v => ThirdPartyApiKeyConfig.format.reads(v)).collect { case JsSuccess(c, _) =>
                  c
                }
              )
              .getOrElse(Seq.empty).toSeq
          }
        }
      }

      def checkOneConfig(config: ThirdPartyApiKeyConfig): Future[Boolean] = {
        config match {
          case a: OIDCThirdPartyApiKeyConfig =>
            val latestGlobalConfig = env.datastores.globalConfigDataStore.latest()
            val promise            = Promise[Boolean]()
            a.copy(enabled = true)
              .handleGen(ctx.request, ctx.descriptor, latestGlobalConfig, ctx.attrs) { _ =>
                promise.trySuccess(true)
                Results.Ok("--").right.future
              }
              .andThen {
                case _ if !promise.isCompleted => promise.trySuccess(false)
              }
            promise.future
          //case _                             => FastFuture.successful(true)
        }
      }

      Source(configs.toList)
        .mapAsync(1) { config =>
          checkOneConfig(config)
        }
        .runWith(Sink.seq)(using env.otoroshiMaterializer)
        .map { seq =>
          if (atLeastOne) {
            seq.contains(true)
          } else {
            !seq.contains(false)
          }
        }
    } else {
      FastFuture.successful(true)
    }
  }
}

// MIGRATED
class OIDCAccessTokenAsApikey extends PreRouting {

  override def name: String = "OIDC access_token as apikey"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "OIDCAccessTokenAsApikey" -> Json.obj(
          "enabled"    -> true,
          "atLeastOne" -> false,
          "config"     -> basicConfig.toJson
        )
      )
    )

  override def description: Option[String] =
    Some(
      s"""This plugin will use the third party apikey configuration to generate an apikey
         |
         |This plugin can accept the following configuration
         |
         |```json
         |{
         |  "OIDCAccessTokenValidator": {
         |    "enabled": true,
         |    "atLeastOne": false,
         |    // config is optional and can be either an object config or an array of objects
         |    "config": ${basicConfig.toJson.prettify}
         |  }
         |}
         |```
         """.stripMargin
    )

  private val basicConfig = OIDCThirdPartyApiKeyConfig(
    enabled = true,
    oidcConfigRef = "some-oidc-auth-module-id".some
  )

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.PreRoute)

  override def preRoute(ctx: PreRoutingContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val conf       = ctx.configFor("OIDCAccessTokenAsApikey")
    val enabled    = (conf \ "enabled").asOpt[Boolean].getOrElse(false)
    val atLeastOne = (conf \ "atLeastOne").asOpt[Boolean].getOrElse(false)
    if (enabled) {

      val configs: Seq[ThirdPartyApiKeyConfig] = {
        (conf \ "config").asOpt[JsValue] match {
          case None    => Seq.empty
          case Some(_) => {
            (conf \ "config")
              .asOpt[JsObject]
              .map(o => Seq(o))
              .orElse((conf \ "config").asOpt[JsArray].map(_.value))
              .map(seq =>
                seq.map(v => ThirdPartyApiKeyConfig.format.reads(v)).collect { case JsSuccess(c, _) =>
                  c
                }
              )
              .getOrElse(Seq.empty).toSeq
          }
        }
      }

      def checkOneConfig(config: ThirdPartyApiKeyConfig, ref: AtomicReference[ApiKey]): Future[Unit] = {
        config match {
          case a: OIDCThirdPartyApiKeyConfig =>
            val latestGlobalConfig = env.datastores.globalConfigDataStore.latest()
            a.copy(enabled = true)
              .handleGen(ctx.request, ctx.descriptor, latestGlobalConfig, ctx.attrs) { apk =>
                apk.foreach { key =>
                  if (atLeastOne) {
                    ref.compareAndSet(null, key)
                  } else {
                    ref.set(key)
                  }
                }
                Results.Ok("--").right.future
              }
              .map(_ => ())
          // case _                             => ().future
        }
      }

      val ref = new AtomicReference[ApiKey]()
      Source(configs.toList)
        .mapAsync(1) { config =>
          checkOneConfig(config, ref)
        }
        .runWith(Sink.seq)(using env.otoroshiMaterializer)
        .map { seq =>
          Option(ref.get()).foreach(apk => ctx.attrs.put(otoroshi.plugins.Keys.ApiKeyKey -> apk))
          ()
        }
    } else {
      ().future
    }
  }
}

sealed trait ThirdPartyApiKeyConfigType {
  def name: String
}

object ThirdPartyApiKeyConfigType {
  case object OIDC extends ThirdPartyApiKeyConfigType {
    def name: String = "OIDC"
  }
}

sealed trait ThirdPartyApiKeyConfig {
  def enabled: Boolean
  def typ: ThirdPartyApiKeyConfigType
  def toJson: JsValue
  def handleGen[A](req: RequestHeader, descriptor: ServiceDescriptor, config: GlobalConfig, attrs: TypedMap)(
      f: Option[ApiKey] => Future[Either[Result, A]]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, A]]
}

sealed trait OIDCThirdPartyApiKeyConfigMode {
  def name: String
}

object OIDCThirdPartyApiKeyConfigMode {
  case object Tmp        extends OIDCThirdPartyApiKeyConfigMode {
    def name: String = "Tmp"
  }
  case object Hybrid     extends OIDCThirdPartyApiKeyConfigMode {
    def name: String = "Hybrid"
  }
  case object Persistent extends OIDCThirdPartyApiKeyConfigMode {
    def name: String = "Persistent"
  }
  def apply(str: String): Option[OIDCThirdPartyApiKeyConfigMode] = {
    str match {
      case "Tmp"        => Some(Tmp)
      case "tmp"        => Some(Tmp)
      case "Hybrid"     => Some(Hybrid)
      case "hybrid"     => Some(Hybrid)
      case "Persistent" => Some(Persistent)
      case "persistent" => Some(Persistent)
      case _            => None
    }
  }
}

case class OIDCThirdPartyApiKeyConfig(
    enabled: Boolean = false,
    oidcConfigRef: Option[String],
    localVerificationOnly: Boolean = false,
    ttl: Long = 0,
    headerName: String = "Authorization",
    quotasEnabled: Boolean = true,
    uniqueApiKey: Boolean = false,
    throttlingQuota: Long = 100L,
    dailyQuota: Long = RemainingQuotas.MaxValue,
    monthlyQuota: Long = RemainingQuotas.MaxValue,
    excludedPatterns: Seq[String] = Seq.empty,
    mode: OIDCThirdPartyApiKeyConfigMode = OIDCThirdPartyApiKeyConfigMode.Tmp,
    scopes: Seq[String] = Seq.empty,
    roles: Seq[String] = Seq.empty,
    rolesPath: Seq[String] = Seq.empty
) extends ThirdPartyApiKeyConfig {

  import otoroshi.utils.http.Implicits.*

  def typ: ThirdPartyApiKeyConfigType = ThirdPartyApiKeyConfigType.OIDC

  def toJson: JsValue = OIDCThirdPartyApiKeyConfig.format.writes(this)

  protected def findAt(json: JsValue, path: String): Option[JsValue] = {
    val parts                                = path.split("\\.").toSeq
    def tail(rest: Seq[String]): Seq[String] = if (rest.isEmpty) Seq.empty[String] else rest.tail
    def navTo(value: JsValue, field: Option[String], rest: Seq[String]): Option[JsValue] = {
      field match {
        case None    => Some(value)
        case Some(f) => {
          (value \ f).asOpt[JsValue] match {
            case None      => None
            case Some(doc) => navTo(doc, rest.headOption, tail(rest))
          }
        }
      }
    }
    navTo(json, parts.headOption, tail(parts))
  }

  def handleGen[A](req: RequestHeader, descriptor: ServiceDescriptor, config: GlobalConfig, attrs: TypedMap)(
      f: Option[ApiKey] => Future[Either[Result, A]]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, A]] = {
    handleInternal(req, descriptor, config, attrs)(f).map {
      case Left(badResult)   => Left[Result, A](badResult)
      case Right(goodResult) => goodResult
    }
  }

  protected def shouldBeVerified(path: String): Boolean =
    !excludedPatterns.exists(p => RegexPool.regex(p).matches(path))

  protected def handleInternal[A](
      req: RequestHeader,
      descriptor: ServiceDescriptor,
      config: GlobalConfig,
      attrs: TypedMap
  )(
      f: Option[ApiKey] => Future[A]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, A]] = {
    shouldBeVerified(req.path) match {
      case false => f(None).fright[Result]
      case true  => {
        oidcConfigRef match {
          case None      =>
            Errors
              .craftResponseResult(
                message = "No OIDC configuration ref found",
                status = Results.InternalServerError,
                req = req,
                maybeDescriptor = Some(descriptor),
                maybeCauseId = Some("oidc.no.config.ref.found"),
                attrs = attrs
              )
              .fleft[A]
          case Some(ref) =>
            // env.datastores.authConfigsDataStore.findById(ref).flatMap {
            env.proxyState.authModuleAsync(ref).flatMap {
              case None       =>
                Errors
                  .craftResponseResult(
                    message = "No OIDC configuration found",
                    status = Results.InternalServerError,
                    req = req,
                    maybeDescriptor = Some(descriptor),
                    maybeCauseId = Some("oidc.no.config.found"),
                    attrs = attrs
                  )
                  .fleft[A]
              case Some(auth) => {
                val oidcAuth = auth.asInstanceOf[GenericOauth2ModuleConfig]
                oidcAuth.jwtVerifier match {
                  case None              =>
                    Errors
                      .craftResponseResult(
                        message = "No JWT verifier found",
                        status = Results.BadRequest,
                        req = req,
                        maybeDescriptor = Some(descriptor),
                        maybeCauseId = Some("oidc.no.jwt.verifier.found"),
                        attrs = attrs
                      )
                      .fleft[A]
                  case Some(jwtVerifier) =>
                    req.headers.get(headerName) match {
                      case None            =>
                        Errors
                          .craftResponseResult(
                            message = "No bearer header found",
                            status = Results.BadRequest,
                            req = req,
                            maybeDescriptor = Some(descriptor),
                            maybeCauseId = Some("oidc.no.bearer.found"),
                            attrs = attrs
                          )
                          .fleft[A]
                      case Some(rawHeader) => {
                        val header      = rawHeader.replace("Bearer ", "").replace("bearer ", "").trim()
                        val tokenHeader =
                          Try(Json.parse(Base64Codec.decode(header.split("\\.")(0)))).getOrElse(Json.obj())
                        val tokenBody   =
                          Try(Json.parse(Base64Codec.decode(header.split("\\.")(1)))).getOrElse(Json.obj())
                        val kid         = (tokenHeader \ "kid").asOpt[String].filterNot(_.trim.isEmpty)
                        val alg         = (tokenHeader \ "alg").asOpt[String].filterNot(_.trim.isEmpty).getOrElse("RS256")
                        jwtVerifier.asAlgorithmF(InputMode(alg, kid)) flatMap {
                          case None            =>
                            Errors
                              .craftResponseResult(
                                "Bad input algorithm",
                                Results.BadRequest,
                                req,
                                Some(descriptor),
                                maybeCauseId = Some("oidc.bad.input.algorithm.name"),
                                attrs = attrs
                              )
                              .fleft[A]
                          case Some(algorithm) => {
                            val verifier = JWT.require(algorithm).acceptLeeway(10).build()
                            Try(verifier.verify(header)) match {
                              case Failure(e) =>
                                Errors
                                  .craftResponseResult(
                                    "Bad token",
                                    Results.Unauthorized,
                                    req,
                                    Some(descriptor),
                                    maybeCauseId = Some("oidc.bad.token"),
                                    attrs = attrs
                                  )
                                  .fleft[A]
                              case Success(_) => {
                                val iss                                     = (tokenBody \ "iss").as[String]
                                val subject                                 = (tokenBody \ "sub").as[String]
                                val possibleMoreMeta: Seq[(String, String)] = (tokenBody \ oidcAuth.apiKeyMetaField)
                                  .asOpt[JsObject]
                                  .getOrElse(Json.obj())
                                  .value
                                  .toSeq
                                  .collect {
                                    case (key, JsString(str))     => (key, str)
                                    case (key, JsNumber(nbr))     => (key, nbr.toString())
                                    case (key, JsBoolean(b))      => (key, b.toString())
                                    case (key, arr @ JsArray(_))  => (key, Json.stringify(arr))
                                    case (key, obj @ JsObject(_)) => (key, Json.stringify(obj))
                                    case (key, JsNull)            => (key, "null")
                                  }
                                val possibleMoreTags: Seq[String]           = (tokenBody \ oidcAuth.apiKeyTagsField)
                                  .asOpt[JsArray]
                                  .getOrElse(JsArray())
                                  .value.toSeq
                                  .collect {
                                    case JsString(str)     => str
                                    case JsNumber(nbr)     => nbr.toString()
                                    case JsBoolean(b)      => b.toString()
                                    case arr @ JsArray(_)  => Json.stringify(arr)
                                    case obj @ JsObject(_) => Json.stringify(obj)
                                    case JsNull            => "null"
                                  }
                                val _apiKey                                 = ApiKey(
                                  clientId = uniqueApiKey match {
                                    case true  => s"${descriptor.id}-${oidcAuth.id}"
                                    case false => s"${descriptor.id}-${oidcAuth.id}-${subject}"
                                  },
                                  clientSecret = IdGenerator.token(128),
                                  clientName =
                                    s"Temporary apikey from ${oidcAuth.name} for $subject on ${descriptor.name}",
                                  authorizedEntities = Seq(ServiceDescriptorIdentifier(descriptor.id)),
                                  location = descriptor.location,
                                  enabled = false,
                                  readOnly = false,
                                  allowClientIdOnly = true,
                                  throttlingQuota = throttlingQuota,
                                  dailyQuota = dailyQuota,
                                  monthlyQuota = monthlyQuota,
                                  validUntil = None,
                                  tags = possibleMoreTags,
                                  metadata = Map(
                                    "type"     -> "Auto generated apikey corresponding to an OIDC JWT token. Please do not enable it !",
                                    "iss"      -> iss,
                                    "sub"      -> subject,
                                    "desc"     -> descriptor.id,
                                    "descName" -> descriptor.name,
                                    "auth"     -> oidcAuth.id,
                                    "authName" -> oidcAuth.name
                                  ) ++ possibleMoreMeta
                                )
                                val tokenScopes                             = (tokenBody \ "scope")
                                  .asOpt[String]
                                  .filterNot(_.trim.isEmpty)
                                  .map(_.split(" ").toSeq)
                                  .getOrElse(Seq.empty[String]).toSeq
                                val tokenRoles: Seq[String]                 = rolesPath
                                  .flatMap(p => findAt(tokenBody, p))
                                  .collect {
                                    case JsString(str) => Seq(str)
                                    case JsArray(v)    => v.flatMap(_.asOpt[String].filterNot(_.trim.isEmpty))
                                  }
                                  .flatten
                                // the apikey is shared by the users of the auth. module when it is the only one
                                def storedFor(apikey: ApiKey): Option[ApiKey]                =
                                  OIDCThirdPartyApiKeyConfig
                                    .storedFor(apikey, descriptor, oidcAuth.id, if (uniqueApiKey) None else Some(subject))
                                def persisted(apikey: ApiKey): Future[ApiKey]                = {
                                  if (env.clusterConfig.mode.isWorker) {
                                    ClusterAgent.clusterSaveApikey(env, apikey)(using ec, env.otoroshiMaterializer)
                                  }
                                  apikey.save().map(_ => apikey)
                                }
                                if (tokenScopes.intersect(scopes) == scopes && tokenRoles.intersect(roles) == roles) {
                                  (mode match {
                                    case OIDCThirdPartyApiKeyConfigMode.Tmp        => FastFuture.successful(_apiKey)
                                    case OIDCThirdPartyApiKeyConfigMode.Hybrid     =>
                                      env.datastores.apiKeyDataStore
                                        .findById(_apiKey.clientId)
                                        .map(_.flatMap(storedFor).getOrElse(_apiKey))
                                    case OIDCThirdPartyApiKeyConfigMode.Persistent =>
                                      env.datastores.apiKeyDataStore.findById(_apiKey.clientId).flatMap {
                                        case None      => persisted(_apiKey)
                                        case Some(apk) =>
                                          storedFor(apk) match {
                                            // the id is taken by an apikey of another organization: it is left as it is
                                            case None                                       => FastFuture.successful(_apiKey)
                                            case Some(usable) if usable.location == apk.location =>
                                              FastFuture.successful(usable)
                                            case Some(moved)                                => persisted(moved)
                                          }
                                      }
                                  }) flatMap { apiKey =>
                                    val fb: Future[(Boolean, Option[ApiKeyRotationInfo])] = if (quotasEnabled) {
                                      apiKey.withinQuotasAndRotation()
                                    } else {
                                      FastFuture.successful((true, None))
                                    }
                                    fb.flatMap {
                                      case (true, _)  => {
                                        if (localVerificationOnly) {
                                          f(Some(apiKey)).fright[Result]
                                        } else {
                                          val verdictKey = OIDCThirdPartyApiKeyConfig.verdictKey(oidcAuth.id, header)
                                          OIDCThirdPartyApiKeyConfig.cache.getIfPresent(verdictKey) match {
                                            case Some((stop, active)) if stop > System.currentTimeMillis() => {
                                              if (active) {
                                                f(Some(apiKey)).fright[Result]
                                              } else {
                                                Errors
                                                  .craftResponseResult(
                                                    "Invalid api key",
                                                    Results.Unauthorized,
                                                    req,
                                                    Some(descriptor),
                                                    maybeCauseId = Some("oidc.invalid.token"),
                                                    attrs = attrs
                                                  )
                                                  .fleft[A]
                                              }
                                            }
                                            case _                                                         => {
                                              val clientSecret = Option(oidcAuth.clientSecret).filterNot(_.trim.isEmpty)
                                              val builder      =
                                                env.MtlsWs.url(oidcAuth.introspectionUrl, oidcAuth.mtlsConfig)
                                              val future1      = if (oidcAuth.useJson) {
                                                builder.post(
                                                  Json.obj(
                                                    "token"     -> header,
                                                    "client_id" -> oidcAuth.clientId
                                                  ) ++ clientSecret
                                                    .map(s => Json.obj("client_secret" -> s))
                                                    .getOrElse(Json.obj())
                                                )
                                              } else {
                                                builder.post(
                                                  Map(
                                                    "token"     -> header,
                                                    "client_id" -> oidcAuth.clientId
                                                  ) ++ clientSecret.toSeq.map(s => ("client_secret" -> s))
                                                )(using writeableOf_urlEncodedSimpleForm)
                                              }
                                              future1
                                                .flatMap { resp =>
                                                  val active = (resp.json \ "active").asOpt[Boolean].getOrElse(false)
                                                  if (ttl > 0) {
                                                    // never kept after the end of the token
                                                    val stop = (tokenBody \ "exp")
                                                      .asOpt[Long]
                                                      .map(_ * 1000L)
                                                      .foldLeft(System.currentTimeMillis() + ttl)(Math.min(_, _))
                                                    OIDCThirdPartyApiKeyConfig.cache.put(verdictKey, (stop, active))
                                                  }
                                                  if (active) {
                                                    f(Some(apiKey)).fright[Result]
                                                  } else {
                                                    Errors
                                                      .craftResponseResult(
                                                        "Invalid api key",
                                                        Results.Unauthorized,
                                                        req,
                                                        Some(descriptor),
                                                        maybeCauseId = Some("oidc.invalid.token"),
                                                        attrs = attrs
                                                      )
                                                      .fleft[A]
                                                  }
                                                }
                                            }
                                          }
                                        }
                                      }
                                      case (false, _) =>
                                        Errors
                                          .craftResponseResult(
                                            "You performed too much requests",
                                            TooManyRequests,
                                            req,
                                            Some(descriptor),
                                            Some("errors.too.much.requests"),
                                            attrs = attrs
                                          )
                                          .fleft[A]
                                    }
                                  }
                                } else {
                                  Errors
                                    .craftResponseResult(
                                      "Invalid token",
                                      Results.Unauthorized,
                                      req,
                                      Some(descriptor),
                                      maybeCauseId = Some("oidc.invalid.token"),
                                      attrs = attrs
                                    )
                                    .fleft[A]
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                }
              }
            }
        }
      }
    }
  }
}

object OIDCThirdPartyApiKeyConfig {

  lazy val logger = Logger("otoroshi-oidc-apikey-config")

  // the answers of the introspection endpoints, kept until the given date
  val cache = Caches.bounded[String, (Long, Boolean)](10000)

  // the answer is about one token
  def verdictKey(authModuleId: String, token: String): String = s"$authModuleId-${token.sha256}"

  // the id of the apikey of a token can be the one of an apikey that has nothing to do with the route
  def usableOn(apikey: ApiKey, descriptor: ServiceDescriptor): Boolean =
    apikey.location.tenant == descriptor.location.tenant &&
      apikey.authorizedOnServiceOrGroups(descriptor.id, descriptor.groups)

  // the apikeys of the tokens used to be written in the default organization, whatever the one of the route: one that was
  // made for this route, this auth. module and this user is still the one of the token
  private def madeInDefaultOrganization(
      apikey: ApiKey,
      descriptor: ServiceDescriptor,
      authModuleId: String,
      subject: Option[String]
  ): Boolean =
    apikey.location.tenant == TenantId.default &&
      apikey.metadata.get("desc").contains(descriptor.id) &&
      apikey.metadata.get("auth").contains(authModuleId) &&
      subject.forall(apikey.metadata.get("sub").contains) &&
      apikey.authorizedOnServiceOrGroups(descriptor.id, descriptor.groups)

  // the apikeys that are not used are told once
  private val notUsed = Caches.bounded[String, Boolean](10000)

  // the stored apikey when it is the one of the token, in the organization of the route
  def storedFor(
      apikey: ApiKey,
      descriptor: ServiceDescriptor,
      authModuleId: String,
      subject: Option[String]
  ): Option[ApiKey] =
    if (usableOn(apikey, descriptor)) Some(apikey)
    else if (madeInDefaultOrganization(apikey, descriptor, authModuleId, subject))
      Some(apikey.copy(location = descriptor.location))
    else {
      if (notUsed.getIfPresent(apikey.clientId).isEmpty) {
        notUsed.put(apikey.clientId, true)
        logger.warn(
          s"the apikey '${apikey.clientId}' is not in the organization of the route '${descriptor.id}' or not authorized on it, a temporary one is used"
        )
      }
      None
    }

  implicit val format: play.api.libs.json.Format[OIDCThirdPartyApiKeyConfig] = new Format[OIDCThirdPartyApiKeyConfig] {

    override def reads(json: JsValue): JsResult[OIDCThirdPartyApiKeyConfig] =
      Try {
        OIDCThirdPartyApiKeyConfig(
          enabled = (json \ "enabled").asOpt[Boolean].getOrElse(false),
          quotasEnabled = (json \ "quotasEnabled").asOpt[Boolean].getOrElse(true),
          uniqueApiKey = (json \ "uniqueApiKey").asOpt[Boolean].getOrElse(false),
          oidcConfigRef = (json \ "oidcConfigRef").asOpt[String].filterNot(_.isEmpty),
          localVerificationOnly = (json \ "localVerificationOnly").asOpt[Boolean].getOrElse(false),
          mode = (json \ "mode")
            .asOpt[String]
            .flatMap(v => OIDCThirdPartyApiKeyConfigMode(v))
            .getOrElse(OIDCThirdPartyApiKeyConfigMode.Tmp),
          ttl = (json \ "ttl").asOpt[Long].getOrElse(0L),
          headerName = (json \ "headerName").asOpt[String].filterNot(_.trim.isEmpty).getOrElse("Authorization"),
          throttlingQuota = (json \ "throttlingQuota").asOpt[Long].getOrElse(100L),
          dailyQuota = (json \ "dailyQuota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
          monthlyQuota = (json \ "monthlyQuota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
          excludedPatterns = (json \ "excludedPatterns").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
          scopes = (json \ "scopes").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
          rolesPath = (json \ "rolesPath").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
          roles = (json \ "roles").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq
        )
      } map { case sd =>
        JsSuccess(sd)
      } recover { case t =>
        logger.error("Error while reading OIDCThirdPartyApiKeyConfig", t)
        JsError(t.getMessage)
      } get

    override def writes(o: OIDCThirdPartyApiKeyConfig): JsValue =
      Json.obj(
        "enabled"               -> o.enabled,
        "quotasEnabled"         -> o.quotasEnabled,
        "uniqueApiKey"          -> o.uniqueApiKey,
        "type"                  -> o.typ.name,
        "oidcConfigRef"         -> o.oidcConfigRef.map(JsString.apply).getOrElse(JsNull).as[JsValue],
        "localVerificationOnly" -> o.localVerificationOnly,
        "mode"                  -> o.mode.name,
        "ttl"                   -> o.ttl,
        "headerName"            -> o.headerName,
        "throttlingQuota"       -> o.throttlingQuota,
        "dailyQuota"            -> o.dailyQuota,
        "monthlyQuota"          -> o.monthlyQuota,
        "excludedPatterns"      -> JsArray(o.excludedPatterns.map(JsString.apply)),
        "scopes"                -> JsArray(o.scopes.map(JsString.apply)),
        "rolesPath"             -> JsArray(o.rolesPath.map(JsString.apply)),
        "roles"                 -> JsArray(o.roles.map(JsString.apply))
      )
  }
}

object ThirdPartyApiKeyConfig {

  implicit val format: play.api.libs.json.Format[ThirdPartyApiKeyConfig] = new Format[ThirdPartyApiKeyConfig] {

    override def reads(json: JsValue): JsResult[ThirdPartyApiKeyConfig] =
      Try {
        (json \ "type").as[String] match {
          case "OIDC" => OIDCThirdPartyApiKeyConfig.format.reads(json)
        }
      } recover { case e =>
        JsError(e.getMessage)
      } get

    override def writes(o: ThirdPartyApiKeyConfig): JsValue = o.toJson
  }
}
