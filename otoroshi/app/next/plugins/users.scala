package otoroshi.next.plugins

import org.apache.pekko.Done
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.gateway.Errors
import otoroshi.models.PrivateAppsUser
import otoroshi.next.plugins.api.{NgPreRoutingError, *}
import otoroshi.security.{IdGenerator, OtoroshiClaim}
import otoroshi.utils.JsonPathUtils
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.*

case class NgHasAllowedUsersValidatorConfig(
    usernames: Seq[String] = Seq.empty,
    emails: Seq[String] = Seq.empty,
    emailDomains: Seq[String] = Seq.empty,
    metadataMatch: Seq[String] = Seq.empty,
    metadataNotMatch: Seq[String] = Seq.empty,
    otoroshiDataMatch: Seq[String] = Seq.empty,
    otoroshiDataNotMatch: Seq[String] = Seq.empty,
    profileMatch: Seq[String] = Seq.empty,
    profileNotMatch: Seq[String] = Seq.empty
) extends NgPluginConfig {
  override def json: JsValue = Json.obj(
    "usernames"               -> usernames,
    "emails"                  -> emails,
    "email_domains"           -> emailDomains,
    "metadata_match"          -> metadataMatch,
    "metadata_not_match"      -> metadataNotMatch,
    "otoroshi_data_match"     -> otoroshiDataMatch,
    "otoroshi_data_not_match" -> otoroshiDataNotMatch,
    "profile_match"           -> profileMatch,
    "profile_not_match"       -> profileNotMatch
  )
}

object NgHasAllowedUsersValidatorConfig {
  val format = new Format[NgHasAllowedUsersValidatorConfig] {
    override def writes(o: NgHasAllowedUsersValidatorConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgHasAllowedUsersValidatorConfig] = Try {
      NgHasAllowedUsersValidatorConfig(
        usernames = json.select("usernames").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        emails = json.select("emails").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        emailDomains = json.select("email_domains").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        metadataMatch = json.select("metadata_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        metadataNotMatch = json.select("metadata_not_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        otoroshiDataMatch = json.select("otoroshi_data_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        otoroshiDataNotMatch = json.select("otoroshi_data_not_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        profileMatch = json.select("profile_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        profileNotMatch = json.select("profile_not_match").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

object NgHasAllowedUsersValidator {
  // the domain of the email address or one of its subdomains: example.com does not match x@evilexample.com
  def emailInDomain(email: String, domain: String): Boolean = {
    val emailDomain = email.substring(email.lastIndexOf('@') + 1).toLowerCase()
    val expected    = domain.stripPrefix("@").toLowerCase()
    emailDomain == expected || emailDomain.endsWith("." + expected)
  }
}

class NgHasAllowedUsersValidator extends NgAccessValidator {

  private val logger                                       = Logger("otoroshi-plugins-hasallowedusersvalidator")
  override def name: String                                = "Allowed users only"
  override def description: Option[String]                 = "This plugin only let allowed users pass".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHasAllowedUsersValidatorConfig().some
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

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    ctx.user match {
      case Some(user) => {
        val config = ctx
          .cachedConfig(internalName)(NgHasAllowedUsersValidatorConfig.format)
          .getOrElse(NgHasAllowedUsersValidatorConfig())

        val userMetaRaw         = user.metadata
        val otoroshiUserMetaRaw = user.otoroshiData.getOrElse(Json.obj())

        // legacy FIX
        //  - user otoroshi data are managed with metadata fields
        //  - user metadata with otoroshi data fields

        // the match rules let users in, the not match rules keep users out whatever let them in: usernames [alice]
        // with profile_not_match [$.banned] lets alice in unless she is banned, and nobody else. without any match
        // rule, the not match rules alone let in everybody they do not keep out. an empty config lets nobody in

        val metaAllowed = config.otoroshiDataMatch.exists(userMetaRaw.contains)

        val metaForbidden = config.otoroshiDataNotMatch.exists(userMetaRaw.contains)

        val otoroshiMetaAllowed = config.metadataMatch.exists(JsonPathUtils.matchWith(otoroshiUserMetaRaw))

        val otoroshiMetaForbidden = config.metadataNotMatch.exists(JsonPathUtils.matchWith(otoroshiUserMetaRaw))

        val profileAllowed = config.profileMatch.exists(JsonPathUtils.matchWith(user.profile))

        val profileForbidden = config.profileNotMatch.exists(JsonPathUtils.matchWith(user.profile))

        val matched =
          config.usernames.contains(user.name) ||
          config.emails.contains(user.email) ||
          config.emailDomains.exists(domain => NgHasAllowedUsersValidator.emailInDomain(user.email, domain)) ||
          otoroshiMetaAllowed ||
          metaAllowed ||
          profileAllowed

        val keptOut = otoroshiMetaForbidden || metaForbidden || profileForbidden

        val hasMatchRules = Seq(
          config.usernames,
          config.emails,
          config.emailDomains,
          config.otoroshiDataMatch,
          config.metadataMatch,
          config.profileMatch
        ).exists(_.nonEmpty)

        val hasNotMatchRules =
          Seq(config.otoroshiDataNotMatch, config.metadataNotMatch, config.profileNotMatch).exists(_.nonEmpty)

        val isAllowed = (if (hasMatchRules) matched else hasNotMatchRules) && !keptOut

        if (isAllowed) {
          NgAccess.NgAllowed.vfuture
        } else {
          forbidden(ctx)
        }
      }
      case _          => forbidden(ctx)
    }
  }
}

case class NgJwtUserExtractorConfig(
    verifier: String,
    strict: Boolean = true,
    strip: Boolean = false,
    namePath: Option[String] = None,
    emailPath: Option[String] = None,
    metaPath: Option[String] = None
) extends NgPluginConfig {
  override def json: JsValue = Json.obj(
    "verifier"   -> verifier,
    "strict"     -> strict,
    "strip"      -> strip,
    "name_path"  -> namePath,
    "email_path" -> emailPath,
    "meta_path"  -> metaPath
  )
}

object NgJwtUserExtractorConfig {
  val format = new Format[NgJwtUserExtractorConfig] {
    override def writes(o: NgJwtUserExtractorConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgJwtUserExtractorConfig] = Try {
      NgJwtUserExtractorConfig(
        verifier = json.select("verifier").as[String],
        strict = json.select("strict").asOpt[Boolean].getOrElse(true),
        strip = json.select("strip").asOpt[Boolean].getOrElse(false),
        namePath = json.select("name_path").asOpt[String].orElse(json.select("namePath").asOpt[String]),
        emailPath = json.select("email_path").asOpt[String].orElse(json.select("emailPath").asOpt[String]),
        metaPath = json.select("meta_path").asOpt[String].orElse(json.select("metaPath").asOpt[String])
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgJwtUserExtractor extends NgPreRouting {

  override def name: String                                = "Jwt user extractor"
  override def description: Option[String]                 = "This plugin extract a user from a JWT token".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgJwtUserExtractorConfig("none").some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Authentication)
  override def steps: Seq[NgStep]                          = Seq(NgStep.PreRoute)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.ExpressionLanguage, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess, NgPluginFlag.LocalState)

  private val registeredClaims = Seq(
    "iss",
    "sub",
    "aud",
    "exp",
    "nbf",
    "iat",
    "jti"
  )

  override def preRoute(
      ctx: NgPreRoutingContext
  )(using env: Env, ec: ExecutionContext): Future[Either[NgPreRoutingError, Done]] = {
    val config =
      ctx.cachedConfig(internalName)(NgJwtUserExtractorConfig.format).getOrElse(NgJwtUserExtractorConfig("none"))
    env.datastores.globalJwtVerifierDataStore.findById(config.verifier).flatMap {
      case None if !config.strict =>
        Done.rightf
      case None if config.strict  =>
        NgPreRoutingErrorWithResult(
          Results.Unauthorized(
            Json.obj("error" -> "unauthorized", "error_description" -> "You have to provide a valid user")
          )
        ).leftf
      case Some(verifier)         => {
        verifier
          .verify(
            ctx.request,
            ctx.route.legacy,
            None,
            None,
            ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).get,
            ctx.attrs
          ) { jwtInjection =>
            jwtInjection.decodedToken match {
              case None if config.strict  => Results.Unauthorized(Json.obj()).future
              case None if !config.strict => Results.Ok(Json.obj()).future
              case Some(token)            => {
                val jsonToken                         = new String(OtoroshiClaim.decoder.decode(token.getPayload))
                val parsedJsonToken                   = Json.parse(jsonToken).as[JsObject]
                val strippedJsonToken                 = JsObject(parsedJsonToken.value.filter {
                  case (key, _) if registeredClaims.contains(key) => false
                  case _                                          => true
                })
                val tokenMap: Map[String, String]     = parsedJsonToken.value.collect {
                  case (key, JsNumber(number)) => (key, number.toString())
                  case (key, JsString(value))  => (key, value)
                  case (key, JsBoolean(value)) => (key, value.toString)
                }.toMap
                val meta: Option[JsValue]             =
                  config.metaPath
                    .flatMap(path => Try(JsonPathUtils.getAt[JsObject](jsonToken, path)).toOption.flatten)
                val user: PrivateAppsUser             = PrivateAppsUser(
                  randomId = IdGenerator.uuid,
                  name = JsonPathUtils.getAt[String](jsonToken, config.namePath.getOrElse("name")).getOrElse("--"),
                  email = JsonPathUtils.getAt[String](jsonToken, config.emailPath.getOrElse("email")).getOrElse("--"),
                  profile = if (config.strip) strippedJsonToken else parsedJsonToken,
                  token = Json.obj("jwt" -> token.getToken, "payload" -> parsedJsonToken),
                  realm = s"JwtUserExtractor@${ctx.route.id}",
                  authConfigId = s"JwtUserExtractor@${ctx.route.id}",
                  otoroshiData = meta,
                  createdAt = DateTime.now(),
                  expiredAt = DateTime.now().plusHours(1),
                  lastRefresh = DateTime.now(),
                  tags = Seq.empty,
                  metadata = Map.empty,
                  location = ctx.route.location
                )
                ctx.attrs.put(otoroshi.plugins.Keys.UserKey -> user)
                val newElContext: Map[String, String] = ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).get ++ tokenMap
                ctx.attrs.put(otoroshi.plugins.Keys.ElCtxKey -> newElContext)
                Results.Ok(Json.obj()).future
              }
              case other => throw new IllegalStateException(s"unreachable case: $other")
            }
          }
          .recover { case _: Throwable =>
            if (config.strict) Results.Unauthorized(Json.obj())
            else Results.Ok(Json.obj())
          }
          .flatMap { result =>
            result.header.status match {
              case 200 =>
                Done.rightf
              case _   =>
                if (!config.strict)
                  Done.rightf
                else
                  NgPreRoutingErrorWithResult(
                    Results.Unauthorized(
                      Json.obj("error" -> "unauthorized", "error_description" -> "You have to provide a valid user")
                    )
                  ).leftf
            }
          }
      }
      case other => throw new IllegalStateException(s"unreachable case: $other")
    }
  }
}
