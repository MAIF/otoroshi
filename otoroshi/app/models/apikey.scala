package otoroshi.models

import java.security.interfaces.{ECPrivateKey, ECPublicKey, RSAPrivateKey, RSAPublicKey}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.util.ByteString
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.DecodedJWT

import java.nio.charset.StandardCharsets
import com.google.common.hash.Hashing
import otoroshi.env.Env
import otoroshi.utils.crypto.Signatures
import otoroshi.events.{Alerts, ApiKeyQuotasAlmostExceededAlert, ApiKeyQuotasAlmostExceededReason, ApiKeyQuotasExceededAlert, ApiKeyQuotasExceededReason, ApiKeySecretHasRotated, ApiKeySecretWillRotate, RevokedApiKeyUsageAlert}
import otoroshi.gateway.Errors
import org.joda.time.DateTime
import otoroshi.actions.ApiActionContext
import otoroshi.next.models.*
import otoroshi.next.plugins.{AllowedQuota, ThrottlingStrategyConfig}
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.Results.{BadGateway, BadRequest, NotFound, TooManyRequests, Unauthorized}
import play.api.mvc.{RequestHeader, Result, Results}
import otoroshi.security.{IdGenerator, OtoroshiClaim}
import otoroshi.storage.BasicStore
import otoroshi.utils.TypedMap
import otoroshi.utils.http.Audiences
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.utils.syntax.implicits.{BetterDecodedJWT, BetterJsLookupResult, BetterJsReadable, BetterJsValue, BetterSyntax}

import java.security.Signature
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

case class RemainingQuotas(
    authorizedCallsPerWindow: Long = RemainingQuotas.MaxValue,
    throttlingCallsPerWindow: Long = RemainingQuotas.MaxValue,
    remainingCallsPerWindow: Long = RemainingQuotas.MaxValue,
    authorizedCallsPerDay: Long = RemainingQuotas.MaxValue,
    currentCallsPerDay: Long = RemainingQuotas.MaxValue,
    remainingCallsPerDay: Long = RemainingQuotas.MaxValue,
    authorizedCallsPerMonth: Long = RemainingQuotas.MaxValue,
    currentCallsPerMonth: Long = RemainingQuotas.MaxValue,
    remainingCallsPerMonth: Long = RemainingQuotas.MaxValue
) {
  def toJson: JsObject = RemainingQuotas.fmt.writes(this).as[JsObject]
}

object RemainingQuotas {
  val MaxValue: Long = 10000000L
  implicit val fmt: play.api.libs.json.Format[RemainingQuotas] = new Format[RemainingQuotas] {

    override def reads(json: JsValue): JsResult[RemainingQuotas] = Try {
      RemainingQuotas(
        authorizedCallsPerWindow =
          json.select("authorizedCallsPerWindow").asOpt[Long].getOrElse(json.select("authorizedCallsPerSec").asLong),
        throttlingCallsPerWindow =
          json.select("throttlingCallsPerWindow").asOpt[Long].getOrElse(json.select("currentCallsPerSec").asLong),
        remainingCallsPerWindow =
          json.select("remainingCallsPerWindow").asOpt[Long].getOrElse(json.select("remainingCallsPerSec").asLong),
        authorizedCallsPerDay = json.select("authorizedCallsPerDay").asLong,
        currentCallsPerDay = json.select("currentCallsPerDay").asLong,
        remainingCallsPerDay = json.select("remainingCallsPerDay").asLong,
        authorizedCallsPerMonth = json.select("authorizedCallsPerMonth").asLong,
        currentCallsPerMonth = json.select("currentCallsPerMonth").asLong,
        remainingCallsPerMonth = json.select("remainingCallsPerMonth").asLong
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }

    override def writes(o: RemainingQuotas): JsValue = Json.obj(
      "authorizedCallsPerWindow" -> o.authorizedCallsPerWindow,
      "throttlingCallsPerWindow" -> o.throttlingCallsPerWindow,
      "remainingCallsPerWindow"  -> o.remainingCallsPerWindow,
      "authorizedCallsPerDay"    -> o.authorizedCallsPerDay,
      "currentCallsPerDay"       -> o.currentCallsPerDay,
      "remainingCallsPerDay"     -> o.remainingCallsPerDay,
      "authorizedCallsPerMonth"  -> o.authorizedCallsPerMonth,
      "currentCallsPerMonth"     -> o.currentCallsPerMonth,
      "remainingCallsPerMonth"   -> o.remainingCallsPerMonth
    )
  }
}

case class ApiKeyRotation(
    enabled: Boolean = false,
    rotationEvery: Long = 31 * 24,
    gracePeriod: Long = 7 * 24,
    nextSecret: Option[String] = None
) {
  def json: JsValue = ApiKeyRotation.fmt.writes(this)
}

case class ApiKeyRotationInfo(rotationAt: DateTime, remaining: Long) {
  def json: JsValue = Json.obj(
    "remaining"   -> remaining,
    "rotation_at" -> rotationAt.toString()
  )
}

object ApiKeyRotation         {
  val fmt = new Format[ApiKeyRotation] {
    override def writes(o: ApiKeyRotation): JsValue             =
      Json.obj(
        "enabled"       -> o.enabled,
        "rotationEvery" -> o.rotationEvery,
        "gracePeriod"   -> o.gracePeriod,
        "nextSecret"    -> o.nextSecret.map(JsString.apply).getOrElse(JsNull).as[JsValue]
      )
    override def reads(json: JsValue): JsResult[ApiKeyRotation] =
      Try {
        ApiKeyRotation(
          enabled = (json \ "enabled").asOpt[Boolean].getOrElse(false),
          rotationEvery = (json \ "rotationEvery").asOpt[Long].getOrElse(31 * 24),
          gracePeriod = (json \ "gracePeriod").asOpt[Long].getOrElse(7 * 24),
          nextSecret = (json \ "nextSecret").asOpt[String]
        )
      } match {
        case Failure(e)    => JsError(e.getMessage)
        case Success(apkr) => JsSuccess(apkr)
      }
  }
}
object EntityIdentifier       {
  def applyModern(json: JsObject): Option[EntityIdentifier] = {
    val id = json.select("id").asString
    json.select("kind").asOpt[String] match {
      case Some("group")             => ServiceGroupIdentifier(id).some
      case Some("service")           => ServiceDescriptorIdentifier(id).some
      case Some("route-composition") => RouteCompositionIdentifier(id).some
      case Some("route")             => RouteIdentifier(id).some
      case Some("api")               => ApiIdentifier(id).some
      case _                         => ServiceGroupIdentifier(id).some // should be None but could be useful for backward compatibility
    }
  }
  def apply(prefixedId: String): Option[EntityIdentifier] = {
    prefixedId match {
      case id if id.startsWith("group_")             => Some(ServiceGroupIdentifier(id.replaceFirst("group_", "")))
      case id if id.startsWith("service_")           => Some(ServiceDescriptorIdentifier(id.replaceFirst("service_", "")))
      case id if id.startsWith("route-composition_") =>
        Some(RouteCompositionIdentifier(id.replaceFirst("route-composition_", "")))
      case id if id.startsWith("route_")             => Some(RouteIdentifier(id.replaceFirst("route_", "")))
      case id if id.startsWith("api_")               => Some(ApiIdentifier(id.replaceFirst("api_", "")))
      case id                                        => Some(ServiceGroupIdentifier(id)) // should be None but could be useful for backward compatibility
    }
  }
}
sealed trait EntityIdentifier {
  def prefix: String
  def id: String
  def str: String                 = s"${prefix}_${id}"
  def json: JsValue               = JsString(str)
  def modernJson: JsValue         = Json.obj("kind" -> prefix, "id" -> id)
  def isService: Boolean          = false
  def isApi: Boolean              = false
  def isGroup: Boolean            = false
  def isRoute: Boolean            = false
  def isRouteComposition: Boolean = false
}
case class ServiceGroupIdentifier(id: String) extends EntityIdentifier {
  def prefix: String            = "group"
  override def isGroup: Boolean = true
}
case class ServiceDescriptorIdentifier(id: String) extends EntityIdentifier {
  def prefix: String              = "service"
  override def isService: Boolean = true
}
case class RouteIdentifier(id: String) extends EntityIdentifier {
  def prefix: String            = "route"
  override def isRoute: Boolean = true
}
case class ApiIdentifier(id: String) extends EntityIdentifier {
  def prefix: String          = "api"
  override def isApi: Boolean = true
}
case class RouteCompositionIdentifier(id: String) extends EntityIdentifier {
  def prefix: String                       = "route-composition"
  override def isRouteComposition: Boolean = true
}

// what makes an api key a shared credential: the key of a consumer (owner, the owner_ref of its subscriptions),
// authorized on nothing by itself, that the subscriptions of that consumer share. Each of them gets an alias key
// (ApiRef.credential) the consumer calls through the credential. Its secret, its rotation, its expiry and its enabled
// flag are its own, and are the ones of every call made through its aliases
//
// minted: the credential a subscription created for its owner ({"shared": true} in its token_refs), the only one the
// next subscriptions of that owner located where it is take without naming it (ApiSubscription.ownerCredentials). The
// owner is free text: a credential written by hand for an
// owner is not the one of that owner until a subscription names it, or anyone could write the credential the
// subscriptions of another consumer would share, and call with a secret it knows. Only a subscription and a super
// admin write a minted credential (ApiActionContext.canUserGrantApikeyRights)
case class SharedCredential(owner: String, minted: Boolean = false) {
  // written only on a minted credential: the json of the other ones is unchanged
  def json: JsValue = if (minted) Json.obj("owner" -> owner, "minted" -> true) else Json.obj("owner" -> owner)
}

object SharedCredential {
  def reads(json: JsValue): Option[SharedCredential] =
    json
      .asOpt[JsObject]
      .flatMap(_.select("owner").asOpt[String])
      .filter(_.trim.nonEmpty)
      .map(owner => SharedCredential(owner, json.select("minted").asOpt[Boolean].contains(true)))
}

case class ApiKey(
    clientId: String,     // = IdGenerator.token(16),
    clientSecret: String, // = IdGenerator.token(64),
    clientName: String,
    description: String = "",
    authorizedEntities: Seq[EntityIdentifier],
    enabled: Boolean = true,
    readOnly: Boolean = false,
    allowClientIdOnly: Boolean = false,
    throttlingStrategy: Option[ThrottlingStrategyConfig] = None,
    throttlingQuota: Long = RemainingQuotas.MaxValue,
    dailyQuota: Long = RemainingQuotas.MaxValue,
    monthlyQuota: Long = RemainingQuotas.MaxValue,
    constrainedServicesOnly: Boolean = false,
    restrictions: Restrictions = Restrictions(),
    validUntil: Option[DateTime] = None,
    rotation: ApiKeyRotation = ApiKeyRotation(),
    apiRef: Option[ApiRef] = None,
    sharedCredential: Option[SharedCredential] = None,
    plugins: Option[NgPluginsWithOverride] = None,
    tags: Seq[String] = Seq.empty[String],
    metadata: Map[String, String] = Map.empty[String, String],
    location: otoroshi.models.EntityLocation = otoroshi.models.EntityLocation()
) extends otoroshi.models.EntityLocationSupport {

  // printed in logs: without the secrets
  override def toString: String        = s"ApiKey($clientId, $clientName)"
  def json: JsValue                    = toJson
  def internalId: String               = clientId
  def theDescription: String           = description
  def theMetadata: Map[String, String] = metadata
  def theName: String                  = clientName
  def theTags: Seq[String]             = tags
  def jsonWithBearer: JsValue = {
    var base = Json.obj("bearer" -> toBearer())
    if (rotation.enabled && rotation.nextSecret.isDefined) {
      base = base ++ Json.obj("rotation" -> Json.obj("bearer" -> toNextBearer()))
    }
    json.asObject.deepMerge(base)
  }

  def save()(using ec: ExecutionContext, env: Env)     = env.datastores.apiKeyDataStore.set(this)
  def delete()(using ec: ExecutionContext, env: Env)   = env.datastores.apiKeyDataStore.delete(this)
  def exists()(using ec: ExecutionContext, env: Env)   = env.datastores.apiKeyDataStore.exists(this)
  def toJson                                              = ApiKey.toJson(this)
  // isBeforeNow on validUntil means the apikey has expired, so an apikey is active while that date
  // is still ahead of us, exactly like the `enabled` flag computed by the json format
  def isActive(): Boolean                                 = enabled && validUntil.forall(date => date.isAfterNow)
  def isInactive(): Boolean                               = !isActive()
  // an alias key (ApiRef.credential) has no secret of its own: it is called with the secret of the credential it
  // shares, checked on that credential (asCredentialOf). Whatever checks a secret against the alias itself refuses it:
  // the token endpoints of the client credentials flow, the basic auth of the api keys, the legacy extractors
  def isAlias: Boolean                                    = apiRef.exists(_.credential.isDefined)
  def isValid(value: String): Boolean                     =
    enabled && !isAlias && (Signatures.constantTimeEquals(value, clientSecret) ||
      (rotation.enabled && rotation.nextSecret.exists(secret => Signatures.constantTimeEquals(value, secret))))
  def isInvalid(value: String): Boolean                   = !isValid(value)
  // the key whose secret a call proves: the credential an alias key shares, or the key itself. Its rotation is the one
  // of the call
  def secretHolder(using env: Env): ApiKey                = apiRef match {
    case Some(ref) if ref.credential.isDefined => env.proxyState.apikey(ref.credential.get).getOrElse(this)
    case _                                     => this
  }
  // this key as the credential shared by an alias key (ApiRef.credential): the secret, the rotation, the expiry and
  // the enabled flag of the credential are checked, like for any api key (a disabled credential calls nothing), and the
  // alias decides whether its own subscription calls (enabled)
  def asCredentialOf(alias: ApiKey): ApiKey               = copy(
    enabled = enabled && alias.enabled && validUntil.forall(date => date.isAfterNow),
    allowClientIdOnly = allowClientIdOnly && alias.allowClientIdOnly
  )
  def authorizedOn(identifier: EntityIdentifier): Boolean = authorizedEntities.contains(identifier)
  def authorizedOnService(id: String): Boolean            = authorizedEntities.contains(ServiceDescriptorIdentifier(id))
  def authorizedOnGroup(id: String): Boolean              = authorizedEntities.contains(ServiceGroupIdentifier(id))
  def authorizedOnRoute(id: String): Boolean              = authorizedEntities.contains(RouteIdentifier(id))
  def authorizedOnApi(id: String): Boolean                = apiRef.exists(_.api == id) || authorizedEntities.contains(ApiIdentifier(id))
  def authorizedOnRouteComposition(id: String): Boolean   = authorizedEntities.contains(RouteCompositionIdentifier(id))
  def authorizedOnOneGroupFrom(ids: Seq[String]): Boolean = {
    val identifiers = ids.map(ServiceGroupIdentifier.apply)
    authorizedEntities.exists(e => identifiers.contains(e))
  }
  def authorizedOnServiceOrGroups(service: String, groups: Seq[String]): Boolean = {
    authorizedOnService(service) ||
    authorizedOnRoute(service) ||
    authorizedOnApi(service) ||
    authorizedOnRouteComposition(service) || {
      val identifiers = groups.map(ServiceGroupIdentifier.apply)
      authorizedEntities.exists(e => identifiers.contains(e))
    }
  }

  // called on every request carrying this apikey, so nothing is computed here that could have been
  // computed once: the chain of the plan comes precomputed from the api, and it is handed over as is
  // when the apikey brings no plugin of its own, which is the case of every apikey minted by a plan.
  def pluginFlow(env: Env): Option[NgPluginsWithOverride] = {
    if (plugins.isDefined || apiRef.isDefined) {
      val localPlugins  = plugins.map(_.plugins.slots).getOrElse(Seq.empty)
      val localOverride = plugins.exists(_.overrides)
      val planFlow      = apiRef.flatMap { ref =>
        env.proxyState.api(ref.api).flatMap(_.computedPluginsByPlan.get(ref.plan))
      }
      planFlow match {
        case Some(flow) if localPlugins.isEmpty => flow.some
        case Some(flow)                         => {
          // the plan comes first, the plugins of the apikey extend it
          NgPluginsWithOverride(
            NgPlugins(flow.plugins.slots ++ localPlugins),
            flow.overrides || localOverride
          ).some
        }
        case None if localPlugins.nonEmpty      => NgPluginsWithOverride(NgPlugins(localPlugins), localOverride).some
        case None                               => None
      }
    } else {
      None
    }
  }

  // def services(implicit ec: ExecutionContext, env: Env): Future[Seq[ServiceDescriptor]] = {
  //   FastFuture
  //     .sequence(authorizedEntities.map {
  //       case ServiceDescriptorIdentifier(id) => env.datastores.serviceDescriptorDataStore.findById(id).map(_.toSeq)
  //       case ServiceGroupIdentifier(id)      =>
  //         env.datastores.serviceGroupDataStore.findById(id).flatMap {
  //           case Some(group) => group.services
  //           case None        => FastFuture.successful(Seq.empty[ServiceDescriptor])
  //         }
  //     })
  //     .map(_.flatten)
  // }

  def updateQuotas()(using ec: ExecutionContext, env: Env): Future[RemainingQuotas]                    =
    env.datastores.apiKeyDataStore.updateQuotas(this)
  def updateQuotasAndCheck()(using ec: ExecutionContext, env: Env): Future[(RemainingQuotas, Boolean)] =
    env.datastores.apiKeyDataStore.updateQuotasAndCheck(this)
  def remainingQuotas()(using ec: ExecutionContext, env: Env): Future[RemainingQuotas]                 =
    env.datastores.apiKeyDataStore.remainingQuotas(this)
  def withinThrottlingQuota()(using ec: ExecutionContext, env: Env): Future[Boolean]                   =
    env.datastores.apiKeyDataStore.withinThrottlingQuota(this)
  def withinDailyQuota()(using ec: ExecutionContext, env: Env): Future[Boolean]                        =
    env.datastores.apiKeyDataStore.withinDailyQuota(this)
  def withinMonthlyQuota()(using ec: ExecutionContext, env: Env): Future[Boolean]                      =
    env.datastores.apiKeyDataStore.withinMonthlyQuota(this)
  def withinQuotas()(using ec: ExecutionContext, env: Env): Future[Boolean]                            =
    env.datastores.apiKeyDataStore.withingQuotas(this)
  def withinQuotasAndRotation()(using
      ec: ExecutionContext,
      env: Env
  ): Future[(Boolean, Option[ApiKeyRotationInfo])] = {
    for {
      within   <- env.datastores.apiKeyDataStore.withingQuotas(this)
      rotation <- env.datastores.apiKeyDataStore.keyRotation(this)
    } yield (within, rotation)
  }
  def withinQuotasAndRotationQuotas()(using
      ec: ExecutionContext,
      env: Env
  ): Future[(Boolean, Option[ApiKeyRotationInfo], RemainingQuotas)] = {
    for {
      quotas   <- env.datastores.apiKeyDataStore.remainingQuotas(this)
      rotation <- env.datastores.apiKeyDataStore.keyRotation(this)
    } yield {
      val within = quotas.remainingCallsPerWindow > 0 &&
        (quotas.currentCallsPerDay < dailyQuota) &&
        (quotas.currentCallsPerMonth < monthlyQuota)
      (within, rotation, quotas)
    }
  }
  // the metadata without the private key that signs the biscuits of the apikey
  def visibleMetadata: Map[String, String]                                                                = metadata -- ApiKey.privateMetadataKeys
  def metadataJson: JsValue                                                                               = JsObject(visibleMetadata.view.mapValues(JsString.apply).toMap)
  def lightJson: JsObject                                                                                 =
    Json.obj(
      "clientId"   -> clientId,
      "clientName" -> clientName,
      "metadata"   -> visibleMetadata,
      "tags"       -> tags
    )

  def allowedQuota: AllowedQuota =
    throttlingStrategy
      .map(_.quota)
      .getOrElse(AllowedQuota(window = throttlingQuota, daily = dailyQuota, monthly = monthlyQuota))

  def matchRouting(sr: ServiceDescriptor): Boolean = matchRouting(sr.apiKeyConstraints)

  def matchRouting(apiKeyConstraints: ApiKeyConstraints): Boolean = matchRouting(apiKeyConstraints.routing)

  def matchRouting(routing: ApiKeyRouteMatcher): Boolean = {

    import SeqImplicits.*

    val shouldNotSearchForAnApiKey = routing.hasNoRoutingConstraints

    if (shouldNotSearchForAnApiKey && constrainedServicesOnly) {
      false
    } else if (shouldNotSearchForAnApiKey) {
      true
    } else {
      val matchOnRole: Boolean   = Option(routing.oneTagIn)
        .filter(_.nonEmpty)
        .forall(tags => this.tags.findOne(tags))
      val matchAllRoles: Boolean = Option(routing.allTagsIn)
        .filter(_.nonEmpty)
        .forall(tags => this.tags.findAll(tags))
      val matchNoneRole: Boolean = !Option(routing.noneTagIn)
        .filter(_.nonEmpty)
        .exists(tags => this.tags.findOne(tags))
      val matchOneMeta: Boolean  = Option(routing.oneMetaIn.toSeq)
        .filter(_.nonEmpty)
        .forall(metas => this.metadata.toSeq.findOne(metas))
      val matchAllMeta: Boolean  = Option(routing.allMetaIn.toSeq)
        .filter(_.nonEmpty)
        .forall(metas => this.metadata.toSeq.findAll(metas))
      val matchNoneMeta: Boolean = !Option(routing.noneMetaIn.toSeq)
        .filter(_.nonEmpty)
        .exists(metas => this.metadata.toSeq.findOne(metas))

      val matchOneMetakeys: Boolean  = Option(routing.oneMetaKeyIn)
        .filter(_.nonEmpty)
        .forall(keys => this.metadata.toSeq.map(_._1).findOne(keys))
      val matchAllMetaKeys: Boolean  = Option(routing.allMetaKeysIn)
        .filter(_.nonEmpty)
        .forall(keys => this.metadata.toSeq.map(_._1).findAll(keys))
      val matchNoneMetaKeys: Boolean = !Option(routing.noneMetaKeysIn)
        .filter(_.nonEmpty)
        .exists(keys => this.metadata.toSeq.map(_._1).findOne(keys))

      val result = Seq(
        matchOnRole,
        matchAllRoles,
        matchNoneRole,
        matchOneMeta,
        matchAllMeta,
        matchNoneMeta,
        matchOneMetakeys,
        matchAllMetaKeys,
        matchNoneMetaKeys
      )
        .forall(bool => bool)
      result
    }
  }

  private def getSignedPrefix(): (String, String) = {
    val prefix    = getPrefix()
    val signature = Hashing.hmacSha256(clientSecret.getBytes("utf-8")).hashBytes(prefix.getBytes("utf-8")).toString
    (prefix, signature)
  }

  private def getNextSignedPrefix(): (String, String) = {
    val prefix    = getPrefix()
    val signature = Hashing
      .hmacSha256(rotation.nextSecret.getOrElse(clientSecret).getBytes("utf-8"))
      .hashBytes(prefix.getBytes("utf-8"))
      .toString
    (prefix, signature)
  }

  private def getPrefix(): String = {
    s"otoapk_${clientId}"
  }

  def toBearer(): String = {
    val (prefix, signature) = getSignedPrefix()
    s"${prefix}_${signature}"
  }

  def toNextBearer(): String = {
    val (prefix, signature) = getNextSignedPrefix()
    s"${prefix}_${signature}"
  }

  // like the next secret in isValid, the next bearer is only valid while the secret is rotating
  def checkBearer(value: String): Boolean = {
    // an alias key has no secret of its own (isAlias), nor a bearer made of it
    !isAlias && (Signatures.constantTimeEquals(value, toBearer()) ||
    (rotation.enabled && rotation.nextSecret.isDefined && Signatures.constantTimeEquals(value, toNextBearer())))
  }
}

class ServiceNotFoundException(serviceId: String)
    extends RuntimeException(s"Service descriptor with id: '$serviceId' does not exist")
class GroupNotFoundException(groupId: String)
    extends RuntimeException(s"Service group with id: '$groupId' does not exist")

object ApiKey {

  lazy val logger = Logger("otoroshi-apkikey")

  // what replaces the credentials of an apikey in a response for a caller that cannot see them
  val maskedSecret = "********"

  private def masking(fields: String*)(json: JsObject): JsObject =
    fields.foldLeft(json) { (obj, field) =>
      obj.value.get(field) match {
        case Some(JsString(value)) if value.nonEmpty => obj ++ Json.obj(field -> maskedSecret)
        case _                                       => obj
      }
    }

  // the json of an apikey without the credentials it carries: its secret, its bearer, and the next secret and bearer
  // of its rotation. Everything else (its rights, metadata, quotas...) stays readable
  def withoutSecrets(json: JsValue): JsValue = json match {
    case obj: JsObject =>
      val base = masking("clientSecret", "bearer")(obj)
      base.value.get("rotation") match {
        case Some(rotation: JsObject) => base ++ Json.obj("rotation" -> masking("nextSecret", "bearer")(rotation))
        case _                        => base
      }
    case other         => other
  }

  // an apikey written back with the masked credentials it was read with keeps the ones it has
  def keepingStoredSecrets(apikey: ApiKey, stored: Option[ApiKey]): ApiKey = stored match {
    case None         => apikey
    case Some(stored) =>
      apikey.copy(
        clientSecret = if (apikey.clientSecret == maskedSecret) stored.clientSecret else apikey.clientSecret,
        rotation =
          if (apikey.rotation.nextSecret.contains(maskedSecret))
            apikey.rotation.copy(nextSecret = stored.rotation.nextSecret)
          else apikey.rotation
      )
  }

  def carriesMaskedSecret(apikey: ApiKey): Boolean =
    apikey.clientSecret == maskedSecret || apikey.rotation.nextSecret.contains(maskedSecret)

  // rights of the holder of this apikey when it is used against the admin api, see
  // otoroshi.actions.ApiActionContextCapable
  val accessRightsMetadataKey = "otoroshi-access-rights"

  // the private key that signs the biscuits given for an apikey, and the name it had first, which told it was public
  val biscuitPrivkeyMetadataKey        = "biscuit_privkey"
  val legacyBiscuitPrivkeyMetadataKey  = "biscuit_pubkey"
  // the metadata that are never shown to who calls with an apikey, nor to the backends
  val privateMetadataKeys: Set[String] = Set(biscuitPrivkeyMetadataKey, legacyBiscuitPrivkeyMetadataKey)

  // every place enforcing apikey quotas has to raise the very same alerts, whether the apikey was
  // presented by the caller or minted from an api plan, so the alerting rules live here and not in
  // each call site.
  def sendQuotasAlmostExceededAlerts(
      key: ApiKey,
      quotas: RemainingQuotas,
      quotasSettings: QuotasAlmostExceededSettings
  )(using env: Env): Unit = {
    if (quotasSettings.enabled) {
      if (quotas.currentCallsPerDay >= (quotasSettings.dailyQuotasThreshold * quotas.authorizedCallsPerDay)) {
        ApiKeyQuotasAlmostExceededAlert(
          `@id` = env.snowflakeGenerator.nextIdStr(),
          `@env` = env.env,
          apikey = key,
          remainingQuotas = quotas,
          settings = quotasSettings,
          reason = ApiKeyQuotasAlmostExceededReason.DailyQuotasAlmostExceeded
        ).toAnalytics()
      }
      if (quotas.currentCallsPerMonth >= (quotasSettings.monthlyQuotasThreshold * quotas.authorizedCallsPerMonth)) {
        ApiKeyQuotasAlmostExceededAlert(
          `@id` = env.snowflakeGenerator.nextIdStr(),
          `@env` = env.env,
          apikey = key,
          remainingQuotas = quotas,
          settings = quotasSettings,
          reason = ApiKeyQuotasAlmostExceededReason.MonthlyQuotasAlmostExceeded
        ).toAnalytics()
      }
    }
  }

  def sendQuotasExceededAlerts(
      key: ApiKey,
      quotas: RemainingQuotas,
      quotasSettings: QuotasAlmostExceededSettings
  )(using env: Env): Unit = {
    if (quotas.currentCallsPerDay >= (quotasSettings.dailyQuotasThreshold * quotas.authorizedCallsPerDay)) {
      ApiKeyQuotasExceededAlert(
        `@id` = env.snowflakeGenerator.nextIdStr(),
        `@env` = env.env,
        apikey = key,
        remainingQuotas = quotas,
        reason = ApiKeyQuotasExceededReason.DailyQuotasExceeded
      ).toAnalytics()
    }
    if (quotas.currentCallsPerMonth >= (quotasSettings.monthlyQuotasThreshold * quotas.authorizedCallsPerMonth)) {
      ApiKeyQuotasExceededAlert(
        `@id` = env.snowflakeGenerator.nextIdStr(),
        `@env` = env.env,
        apikey = key,
        remainingQuotas = quotas,
        reason = ApiKeyQuotasExceededReason.MonthlyQuotasExceeded
      ).toAnalytics()
    }
  }

  val _fmt: Format[ApiKey]                           = new Format[ApiKey] {
    override def writes(apk: ApiKey): JsValue = {
      val enabled            = apk.validUntil match {
        case Some(date) if date.isBeforeNow => false
        case _                              => apk.enabled
      }
      val authGroup: JsValue = apk.authorizedEntities
        .find {
          case ServiceGroupIdentifier(_) => true
          case _                         => false
        }
        .map(_.id)
        .map(JsString.apply)
        .getOrElse(JsNull) // simulate old behavior
      apk.location.jsonWithKey ++ Json.obj(
        "clientId"                -> apk.clientId,
        "clientSecret"            -> apk.clientSecret,
        "clientName"              -> apk.clientName,
        "description"             -> apk.description,
        "authorizedGroup"         -> authGroup,
        "authorizedEntities"      -> JsArray(apk.authorizedEntities.map(_.json)),
        "authorizations"          -> JsArray(apk.authorizedEntities.map(_.modernJson)),
        "enabled"                 -> enabled, //apk.enabled,
        "readOnly"                -> apk.readOnly,
        "allowClientIdOnly"       -> apk.allowClientIdOnly,
        "throttlingStrategy"      -> apk.throttlingStrategy.map(_.json),
        "throttlingQuota"         -> apk.throttlingQuota,
        "dailyQuota"              -> apk.dailyQuota,
        "monthlyQuota"            -> apk.monthlyQuota,
        "constrainedServicesOnly" -> apk.constrainedServicesOnly,
        "restrictions"            -> apk.restrictions.json,
        "rotation"                -> apk.rotation.json,
        "apiRef"                  -> apk.apiRef.map(_.json).getOrElse(JsNull).as[JsValue],
        "plugins"                 -> apk.plugins.map(_.json).getOrElse(JsNull).as[JsValue],
        "validUntil"              -> apk.validUntil.map(v => JsNumber(v.toDate.getTime)).getOrElse(JsNull).as[JsValue],
        "tags"                    -> JsArray(apk.tags.map(JsString.apply)),
        "metadata"                -> JsObject(apk.metadata.filter(_._1.nonEmpty).view.mapValues(JsString.apply).toMap)
      ) ++ (apk.sharedCredential match {
        // written only on a shared credential: the json of the other keys is unchanged
        case Some(credential) => Json.obj("sharedCredential" -> credential.json)
        case None             => Json.obj()
      })
    }
    override def reads(json: JsValue): JsResult[ApiKey] =
      Try {
        val rawEnabled    = (json \ "enabled").asOpt[Boolean].getOrElse(true)
        val rawValidUntil = (json \ "validUntil").asOpt[Long].map(l => new DateTime(l))
        val enabled       = rawValidUntil match {
          case Some(date) if date.isBeforeNow => false
          case _                              => rawEnabled
        }
        for (
          clientId     <- (json \ "clientId").asOpt[String].filterNot(_.isBlank);
          clientSecret <- (json \ "clientSecret").asOpt[String].filterNot(_.isBlank);
          clientName   <- (json \ "clientName").asOpt[String].filterNot(_.isBlank)
        )
          yield ApiKey(
            location = otoroshi.models.EntityLocation.readFromKey(json),
            clientId = clientId,
            clientSecret = clientSecret,
            clientName = clientName,
            description = (json \ "description").asOpt[String].getOrElse(""),
            authorizedEntities = {
              val authorizations: Seq[EntityIdentifier]     = json
                .select("authorizations")
                .asOpt[Seq[JsValue]]
                .map { values =>
                  values
                    .collect {
                      case JsString(value)     => EntityIdentifier.apply(value)
                      case value @ JsObject(_) => EntityIdentifier.applyModern(value)
                    }
                    .collect { case Some(id) =>
                      id
                    }
                }
                .getOrElse(Seq.empty[EntityIdentifier]).toSeq
              val authorizedGroup: Seq[EntityIdentifier]    =
                (json \ "authorizedGroup").asOpt[String].map(ServiceGroupIdentifier.apply).toSeq
              val authorizedEntities: Seq[EntityIdentifier] =
                (json \ "authorizedEntities")
                  .asOpt[Seq[String]]
                  .map { identifiers =>
                    identifiers.map(EntityIdentifier.apply).collect { case Some(id) =>
                      id
                    }
                  }
                  .getOrElse(Seq.empty[EntityIdentifier]).toSeq
              (authorizations ++ authorizedEntities ++ authorizedGroup).distinct
            },
            enabled = enabled,
            readOnly = (json \ "readOnly").asOpt[Boolean].getOrElse(false),
            allowClientIdOnly = (json \ "allowClientIdOnly").asOpt[Boolean].getOrElse(false),
            throttlingStrategy = json.select("throttlingStrategy").asOpt(using ThrottlingStrategyConfig.fmt),
            throttlingQuota = (json \ "throttlingQuota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
            dailyQuota = (json \ "dailyQuota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
            monthlyQuota = (json \ "monthlyQuota").asOpt[Long].getOrElse(RemainingQuotas.MaxValue),
            constrainedServicesOnly = (json \ "constrainedServicesOnly").asOpt[Boolean].getOrElse(false),
            restrictions = Restrictions.format
              .reads((json \ "restrictions").asOpt[JsValue].getOrElse(JsNull))
              .getOrElse(Restrictions()),
            rotation = ApiKeyRotation.fmt
              .reads((json \ "rotation").asOpt[JsValue].getOrElse(JsNull))
              .getOrElse(ApiKeyRotation()),
            validUntil = rawValidUntil,
            apiRef = (json \ "apiRef").asOpt[JsObject].flatMap(o => ApiRef.format.reads(o).asOpt),
            sharedCredential = (json \ "sharedCredential").asOpt[JsValue].flatMap(SharedCredential.reads),
            plugins = (json \ "plugins").asOpt[JsObject].flatMap(o => NgPluginsWithOverride.format.reads(o).asOpt),
            tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
            // read entry by entry: one value that is not a string must not drop the whole map, and with it the
            // access rights of the apikey. such a value is kept as its json text
            metadata = (json \ "metadata")
              .asOpt[JsObject]
              .map(_.value.collect {
                case (key, JsString(value)) if key.nonEmpty => (key, value)
                case (key, value) if key.nonEmpty           => (key, Json.stringify(value))
              }.toMap)
              .getOrElse(Map.empty[String, String])
          )
      } map { case sd =>
        JsSuccess(sd.get)
      } recover { case t =>
        logger.error("Error while reading ApiKey", t)
        JsError(t.getMessage)
      } get
  }
  def toJson(value: ApiKey): JsValue                 = _fmt.writes(value)

  // what the admin api refuses of a write of an api key, about shared credentials and their alias keys: a change of
  // the credential of an alias (ApiRef.credential), set by the subscription that mints it once and for all, a key
  // that becomes or stops being a shared credential, or changes its owner (a credential is created as one, and its
  // aliases are the ones of its owner), and a shared credential that is not attached to nothing (authorized on an
  // entity, or minted by a plan). A new key under the client id of a credential that aliases still name is a matter of
  // rights (ApiActionContext.canUserGrantApikeyRights)
  def aliasWriteError(updated: ApiKey, stored: Option[ApiKey])(using env: Env): Option[String] = stored match {
    case Some(old) if old.apiRef.flatMap(_.credential) != updated.apiRef.flatMap(_.credential) =>
      Some("the credential of an alias key cannot change")
    case Some(old) if old.sharedCredential != updated.sharedCredential                         =>
      Some("an api key is created as a shared credential, for one owner, and stays one")
    case _ if updated.sharedCredential.isDefined && updated.apiRef.isDefined                   =>
      Some("a shared credential is not the api key of a plan")
    case _ if updated.sharedCredential.isDefined && updated.authorizedEntities.nonEmpty        =>
      Some("a shared credential is authorized on nothing: its alias keys are")
    case _                                                                                      => None
  }
  def fromJsons(value: JsValue): ApiKey              =
    try {
      _fmt.reads(value).get
    } catch {
      case e: Throwable => {
        logger.error(s"Try to deserialize ${Json.prettyPrint(value)}")
        throw e
      }
    }
  def fromJsonSafe(value: JsValue): JsResult[ApiKey] = _fmt.reads(value)
}

trait ApiKeyDataStore extends BasicStore[ApiKey] {
  def initiateNewApiKey(groupId: String, env: Env, ctx: Option[ApiActionContext[?]] = None): ApiKey = {
    val defaultApikey = ApiKey(
      clientId = IdGenerator.lowerCaseToken(16),
      clientSecret = IdGenerator.lowerCaseToken(64),
      clientName = "client-name-apikey",
      authorizedEntities = Seq(ServiceGroupIdentifier(groupId))
    )
      .copy(location = EntityLocation.ownEntityLocation(ctx)(using env))
    env.datastores.globalConfigDataStore
      .latest()(using env.otoroshiExecutionContext, env)
      .templates
      .apikey
      .map { template =>
        ApiKey._fmt.reads(defaultApikey.json.asObject.deepMerge(template)).get
      }
      .getOrElse {
        defaultApikey
      }
  }

  def template(env: Env, ctx: Option[ApiActionContext[?]] = None): ApiKey = {
    val defaultApikey = ApiKey(
      clientId = IdGenerator.lowerCaseToken(16),
      clientSecret = IdGenerator.lowerCaseToken(64),
      clientName = "client-name-apikey",
      authorizedEntities = Seq.empty
    )
      .copy(location = EntityLocation.ownEntityLocation(ctx)(using env))
    env.datastores.globalConfigDataStore
      .latest()(using env.otoroshiExecutionContext, env)
      .templates
      .apikey
      .map { template =>
        ApiKey._fmt.reads(defaultApikey.json.asObject.deepMerge(template)).get
      }
      .getOrElse {
        defaultApikey
      }
  }

  def remainingQuotas(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[RemainingQuotas]
  def resetQuotas(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[RemainingQuotas]
  def updateQuotas(apiKey: ApiKey, increment: Long = 1L)(using
      ec: ExecutionContext,
      env: Env
  ): Future[RemainingQuotas]
  def updateQuotasAndCheck(apiKey: ApiKey, increment: Long = 1L)(using
      ec: ExecutionContext,
      env: Env
  ): Future[(RemainingQuotas, Boolean)]
  def withingQuotas(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Boolean]
  def withinThrottlingQuota(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Boolean]
  def withinDailyQuota(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Boolean]
  def withinMonthlyQuota(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Boolean]
  def findByService(serviceId: String)(using ec: ExecutionContext, env: Env): Future[Seq[ApiKey]]
  def findByGroup(groupId: String)(using ec: ExecutionContext, env: Env): Future[Seq[ApiKey]]
  def findAuthorizeKeyFor(clientId: String, serviceId: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[ApiKey]]
  def findAuthorizeKeyForBearer(bearer: String, serviceId: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[ApiKey]]
  def findAuthorizeKeyForFromCache(clientId: String, serviceId: String)(using env: Env): Option[ApiKey]
  // whether an api key of the proxy state is authorized on a route, a route composition or a service
  def isAuthorizedFromCache(apiKey: ApiKey, serviceId: String)(using env: Env): Boolean
  // the alias key of a shared credential on the api of a route (ApiRef.credential), from the proxy state: what
  // identifies a call made with the credential on an api it is not authorized on
  def findAliasForFromCache(credential: ApiKey, serviceId: String)(using env: Env): Option[ApiKey]
  // the alias keys of credentials, read from the datastore
  def findAliasesOf(credentials: Seq[String])(using ec: ExecutionContext, env: Env): Future[Seq[ApiKey]]
  // deletes the alias keys of credentials, what a deleted credential takes with it
  def deleteAliasesOf(credentials: Seq[String])(using ec: ExecutionContext, env: Env): Future[Unit]
  def deleteFastLookupByGroup(groupId: String, apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Long]
  def deleteFastLookupByService(serviceId: String, apiKey: ApiKey)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Long]
  def addFastLookupByGroup(groupId: String, apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Long]
  def addFastLookupByService(serviceId: String, apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Long]
  def clearFastLookupByGroup(groupId: String)(using ec: ExecutionContext, env: Env): Future[Long]
  def clearFastLookupByService(serviceId: String)(using ec: ExecutionContext, env: Env): Future[Long]

  // def willBeRotatedAt(apiKey: ApiKey)(implicit ec: ExecutionContext, env: Env): Future[Option[(DateTime, Long)]] = {
  //   if (apiKey.rotation.enabled) {
  //     val key = s"${env.storageRoot}:apikeys-rotation:${apiKey.clientId}"
  //     env.datastores.rawDataStore.get(key).map {
  //       case None => None
  //       case Some(body) =>
  //         val json  = Json.parse(body.utf8String)
  //         val start = new DateTime((json \ "start").as[Long])
  //         val end   = start.plus(apiKey.rotation.rotationEvery * 3600000L)
  //         Some((end, new org.joda.time.Period(DateTime.now(), end).toStandardSeconds.getSeconds * 1000))
  //     }
  //   } else {
  //     FastFuture.successful(None)
  //   }
  // }

  def keyRotation(apiKey: ApiKey)(using ec: ExecutionContext, env: Env): Future[Option[ApiKeyRotationInfo]] = {
    if (apiKey.rotation.enabled) {
      val key = s"${env.storageRoot}:apikeys-rotation:${apiKey.clientId}"
      env.datastores.rawDataStore.get(key).flatMap {
        case None       =>
          val newApk                          = apiKey.copy(rotation = apiKey.rotation.copy(nextSecret = None))
          val start                           = DateTime.now()
          val end                             = start.plus(apiKey.rotation.rotationEvery * 3600000L)
          val remaining                       = end.getMillis - DateTime.now().getMillis
          val res: Option[ApiKeyRotationInfo] = Some(
            ApiKeyRotationInfo(
              end,
              remaining
            ) // new org.joda.time.Period(DateTime.now(), end).toStandardSeconds.getSeconds * 1000)
          )
          env.datastores.rawDataStore
            .set(
              key,
              ByteString(
                Json.stringify(
                  Json.obj(
                    "start" -> start.toDate.getTime
                  )
                )
              ),
              Some((newApk.rotation.rotationEvery * 60 * 60 * 1000) + (5 * 60 * 1000))
            )
            .flatMap { _ =>
              newApk.save().map(_ => res)
            }
        case Some(body) => {
          val json                            = Json.parse(body.utf8String)
          val start                           = new DateTime((json \ "start").as[Long])
          val end                             = start.plus(apiKey.rotation.rotationEvery * 3600000L)
          val startGrace                      = end.minus(apiKey.rotation.gracePeriod * 3600000L)
          val now                             = DateTime.now()
          val beforeGracePeriod               = now.isAfter(start) && now.isBefore(startGrace) && now.isBefore(end)
          val inGracePeriod                   = now.isAfter(start) && now.isAfter(startGrace) && now.isBefore(end)
          val afterGracePeriod                = now.isAfter(start) && now.isAfter(startGrace) && now.isAfter(end)
          val remaining                       = end.getMillis - DateTime.now().getMillis
          val res: Option[ApiKeyRotationInfo] = Some(
            ApiKeyRotationInfo(
              end,
              remaining
            ) //new org.joda.time.Period(DateTime.now(), end).toStandardSeconds.getSeconds * 1000)
          )
          if (beforeGracePeriod) {
            FastFuture.successful(res)
          } else if (inGracePeriod) {
            val newApk = apiKey.copy(
              rotation =
                apiKey.rotation.copy(nextSecret = apiKey.rotation.nextSecret.orElse(Some(IdGenerator.token(64))))
            )
            Alerts.send(
              ApiKeySecretWillRotate(
                `@id` = env.snowflakeGenerator.nextIdStr(),
                `@env` = env.env,
                apikey = newApk
              )
            )
            newApk.save().map(_ => res)
          } else if (afterGracePeriod) {
            val newApk = apiKey.copy(
              clientSecret = apiKey.rotation.nextSecret.getOrElse(IdGenerator.token(64)),
              rotation = apiKey.rotation.copy(nextSecret = None)
            )
            Alerts.send(
              ApiKeySecretHasRotated(
                `@id` = env.snowflakeGenerator.nextIdStr(),
                `@env` = env.env,
                oldApikey = apiKey,
                apikey = newApk
              )
            )
            env.datastores.rawDataStore
              .set(
                key,
                ByteString(
                  Json.stringify(
                    Json.obj(
                      "start" -> System.currentTimeMillis()
                    )
                  )
                ),
                Some((newApk.rotation.rotationEvery * 60 * 60 * 1000) + (5 * 60 * 1000))
              )
              .flatMap { _ =>
                newApk.save().map(_ => res)
              }
          } else {
            FastFuture.successful(res)
          }
        }
      }
    } else {
      FastFuture.successful(None)
    }
  }
}

sealed trait ApikeyLocationKind                                   {
  def name: String
}
object ApikeyLocationKind                                         {
  case object Header extends ApikeyLocationKind { def name: String = "Header" }
  case object Cookie extends ApikeyLocationKind { def name: String = "Cookie" }
  case object Query  extends ApikeyLocationKind { def name: String = "Query"  }
  case object Path   extends ApikeyLocationKind { def name: String = "Path"   }
}
case class ApikeyLocation(kind: ApikeyLocationKind, name: String) {
  def json: JsValue = Json.obj(
    "name" -> name,
    "kind" -> kind.name
  )
}
case class ApikeyTuple(
    clientId: String,
    clientSecret: Option[String] = None,
    jwtToken: Option[DecodedJWT] = None,
    location: Option[ApikeyLocation],
    otoBearer: Option[String]
)                                                                 {
  def json: JsValue = Json.obj(
    "client_id"     -> clientId,
    "client_secret" -> clientSecret.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "jwt_token"     -> jwtToken.map(_.json).getOrElse(JsNull).as[JsValue],
    "oto_bearer"    -> otoBearer.map(JsString.apply).getOrElse(JsNull).as[JsValue],
    "location"      -> location.map(_.json).getOrElse(JsNull).as[JsValue]
  )
  // for the messages that end up in the events: no credential, only which ones were sent
  def redactedJson: JsValue = Json.obj(
    "client_id"     -> clientId,
    "client_secret" -> clientSecret.isDefined,
    "jwt_token"     -> jwtToken.isDefined,
    "oto_bearer"    -> otoBearer.isDefined,
    "location"      -> location.map(_.json).getOrElse(JsNull).as[JsValue]
  )
}

object ApikeyTuple {
  def fromJson(json: JsValue): Either[Throwable, ApikeyTuple] = {
    Try {
      ApikeyTuple(
        clientId = json.select("client_id").asString,
        clientSecret = json.select("client_secret").asOpt[String],
        jwtToken = json.select("jwt_token").asOpt[String].map(JWT.decode),
        otoBearer = json.select("oto_bearer").asOpt[String],
        location = json.select("location").asOpt[JsObject].map { loc =>
          ApikeyLocation(
            name = loc.select("name").asString,
            kind = loc.select("kind").asString match {
              case "Query"  => ApikeyLocationKind.Query
              case "Cookie" => ApikeyLocationKind.Cookie
              case "Path"   => ApikeyLocationKind.Path
              case _        => ApikeyLocationKind.Header
            }
          )
        }
      )
    }.toEither
  }
}

object ApiKeyHelper {

  import otoroshi.utils.http.RequestImplicits.*
  import otoroshi.utils.syntax.implicits.*

  def decodeBase64(encoded: String): String = new String(OtoroshiClaim.decoder.decode(encoded), StandardCharsets.UTF_8)

  // the key pair that can verify a token for this apikey: the one the apikey names in its metadata. When it names none,
  // the `kid` of the token chooses it, among the ones of the tenant of the apikey and of the default one, or the default
  // jwt signing key pair of otoroshi when this kid is missing or finds nothing. Whoever signs the token writes this kid,
  // so the apikeys of the admin api always have to name their key pair, and all of them when the instance asks for it
  def jwtKeyPairOf(apikey: ApiKey, jwt: DecodedJWT)(using env: Env): Option[Cert] = {
    val kid = Option(jwt.getKeyId)
    apikey.metadata.get("jwt-sign-keypair") match {
      case Some(id) if env.apikeyJwtPinnedKeyPairOnly || kid.forall(_ == id) =>
        DynamicSSLEngineProvider.certificates.get(id)
      case None if !env.apikeyJwtPinnedKeyPairOnly && !isForAdminApi(apikey) =>
        def keyPair(id: String): Option[Cert] = DynamicSSLEngineProvider.certificates.get(id).filter { cert =>
          cert.location.tenant == TenantId.default || cert.location.tenant == apikey.location.tenant
        }
        kid.flatMap(keyPair).orElse(keyPair(Cert.OtoroshiJwtSigning).filter(cert => canVerify(cert, jwt)))
      case _                                                                 => None
    }
  }

  private def canVerify(cert: Cert, jwt: DecodedJWT): Boolean = {
    val algorithm = Option(jwt.getAlgorithm).getOrElse("")
    cert.cryptoKeyPair.getPublic match {
      case _: RSAPublicKey => algorithm.startsWith("RS")
      case _: ECPublicKey  => algorithm.startsWith("ES")
      case _               => false
    }
  }

  private def isForAdminApi(apikey: ApiKey)(using env: Env): Boolean =
    apikey.clientId == env.backOfficeApiKeyClientId || apikey.authorizedEntities.exists(isAdminApi)

  def isAdminApi(entity: EntityIdentifier)(using env: Env): Boolean = entity match {
    case ServiceGroupIdentifier(id) => id == env.backOfficeGroupId
    case other                      => other.id == env.backOfficeServiceId
  }

  def extractApiKey(req: RequestHeader, descriptor: ServiceDescriptor, attrs: TypedMap)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[ApiKey]] = {

    val authByOtoBearerToken       = OtoroshiBearerToken.extractTokenFromRequest(req, descriptor, attrs)
    val authByJwtToken             = req.headers
      .get(
        descriptor.apiKeyConstraints.jwtAuth.headerName
          .getOrElse(env.Headers.OtoroshiBearer)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Bearer "))
      )
      .map(_.replace("Bearer ", ""))
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.jwtAuth.queryName
              .getOrElse(env.Headers.OtoroshiBearerAuthorization)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.jwtAuth.cookieName
              .getOrElse(env.Headers.OtoroshiJWTAuthorization)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.jwtAuth.pathName.getOrElse("apikey_jwt")
            )
          )
      )
      .filter(_.split("\\.").length == 3)
    val authBasic                  = req.headers
      .get(
        descriptor.apiKeyConstraints.basicAuth.headerName
          .getOrElse(env.Headers.OtoroshiAuthorization)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Basic "))
      )
      .map(_.replace("Basic ", ""))
      .flatMap(e => Try(decodeBase64(e)).toOption)
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.basicAuth.queryName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .flatMap(_.lastOption)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.basicAuth.pathName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .map(_.value)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.basicAuth.pathName.getOrElse("apikey_basic")
            )
          )
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
    val authByCustomHeaders        = req.headers
      .get(
        descriptor.apiKeyConstraints.customHeadersAuth.clientIdHeaderName
          .getOrElse(env.Headers.OtoroshiClientId)
      )
      .flatMap(id =>
        req.headers
          .get(
            descriptor.apiKeyConstraints.customHeadersAuth.clientSecretHeaderName
              .getOrElse(env.Headers.OtoroshiClientSecret)
          )
          .map(s => (id, s))
      )
    val authBySimpleApiKeyClientId = req.headers
      .get(
        descriptor.apiKeyConstraints.clientIdAuth.headerName
          .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
      )
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.queryName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.cookieName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.clientIdAuth.pathName.getOrElse("apikey_simple_id")
            )
          )
      )

    val preExtractedApiKey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    if (preExtractedApiKey.isDefined) {
      FastFuture.successful(preExtractedApiKey)
    } else if (authByOtoBearerToken.isDefined && descriptor.apiKeyConstraints.otoBearerAuth.enabled) {
      val bearer = authByOtoBearerToken.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyForBearer(bearer, descriptor.id)
        .flatMap {
          case None      => FastFuture.successful(None)
          case Some(key) => FastFuture.successful(Some(key))
        }
    } else if (authBySimpleApiKeyClientId.isDefined && descriptor.apiKeyConstraints.clientIdAuth.enabled) {
      val clientId = authBySimpleApiKeyClientId.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyFor(clientId, descriptor.id)
        .flatMap {
          case Some(key) if !key.allowClientIdOnly => FastFuture.successful(None)
          case Some(key) if key.allowClientIdOnly  => FastFuture.successful(Some(key))
          case _                                   => FastFuture.successful(None)
        }
    } else if (authByCustomHeaders.isDefined && descriptor.apiKeyConstraints.customHeadersAuth.enabled) {
      val (clientId, clientSecret) = authByCustomHeaders.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyFor(clientId, descriptor.id)
        .flatMap {
          case Some(key) if key.isInvalid(clientSecret) => FastFuture.successful(None)
          case Some(key) if key.isValid(clientSecret)   => FastFuture.successful(Some(key))
          case _                                        => FastFuture.successful(None)
        }
    } else if (authByJwtToken.isDefined && descriptor.apiKeyConstraints.jwtAuth.enabled) {
      val jwtTokenValue = authByJwtToken.get
      Try {
        JWT.decode(jwtTokenValue)
      } map { jwt =>
        jwt
          .claimStr("clientId")
          .orElse(jwt.claimStr("client_id"))
          .orElse(jwt.claimStr("cid"))
          .orElse(jwt.claimStr("iss")) match {
          case Some(clientId) =>
            env.datastores.apiKeyDataStore
              .findAuthorizeKeyFor(clientId, descriptor.id)
              .flatMap {
                case Some(apiKey) => {
                  val kid                             =
                    if (descriptor.apiKeyConstraints.jwtAuth.keyPairSigned) jwtKeyPairOf(apiKey, jwt) else None
                  val kp                              = kid.map(_.cryptoKeyPair)
                  val algorithmOpt: Option[Algorithm] = Option(jwt.getAlgorithm).collect {
                    case "HS256" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC256(apiKey.clientSecret)
                    case "HS384" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC384(apiKey.clientSecret)
                    case "HS512" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC512(apiKey.clientSecret)
                    case "ES256" if kid.isDefined                                     =>
                      Algorithm.ECDSA256(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "ES384" if kid.isDefined                                     =>
                      Algorithm.ECDSA384(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "ES512" if kid.isDefined                                     =>
                      Algorithm.ECDSA512(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "RS256" if kid.isDefined                                     =>
                      Algorithm.RSA256(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                    case "RS384" if kid.isDefined                                     =>
                      Algorithm.RSA384(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                    case "RS512" if kid.isDefined                                     =>
                      Algorithm.RSA512(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                  } // getOrElse Algorithm.HMAC512(apiKey.clientSecret)
                  val exp                             =
                    Option(jwt.getClaim("exp")).filterNot(_.isNull).filterNot(_.isMissing).map(_.asLong())
                  val iat                             =
                    Option(jwt.getClaim("iat")).filterNot(_.isNull).filterNot(_.isMissing).map(_.asLong())
                  val httpPath                        = Option(jwt.getClaim("httpPath"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  val httpVerb                        = Option(jwt.getClaim("httpVerb"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  val httpHost                        = Option(jwt.getClaim("httpHost"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  algorithmOpt match {
                    case Some(algorithm) => {
                      val verifier =
                        JWT
                          .require(algorithm)
                          //.withIssuer(clientId)
                          .acceptLeeway(10)
                          .build
                      Try(verifier.verify(jwtTokenValue))
                        .filter { token =>
                          val xsrfToken       = token.getClaim("xsrfToken")
                          val xsrfTokenHeader = req.headers.get("X-XSRF-TOKEN")
                          if (!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isDefined) {
                            xsrfToken.asString() == xsrfTokenHeader.get
                          } else if (!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isEmpty) {
                            false
                          } else {
                            true
                          }
                        }
                        .filter { _ =>
                          descriptor.apiKeyConstraints.jwtAuth.maxJwtLifespanSecs.map { maxJwtLifespanSecs =>
                            if (exp.isEmpty || iat.isEmpty) {
                              false
                            } else {
                              if ((exp.get - iat.get) <= maxJwtLifespanSecs) {
                                true
                              } else {
                                false
                              }
                            }
                          } getOrElse {
                            true
                          }
                        }
                        .filter { _ =>
                          if (descriptor.apiKeyConstraints.jwtAuth.includeRequestAttributes) {
                            val matchPath = httpPath.exists(_ == req.relativeUri)
                            val matchVerb =
                              httpVerb.exists(_.toLowerCase == req.method.toLowerCase)
                            val matchHost = httpHost.exists(_.toLowerCase == req.theHost)
                            matchPath && matchVerb && matchHost
                          } else {
                            true
                          }
                        } match {
                        case Success(_) =>
                          attrs.put(
                            otoroshi.plugins.Keys.ApiKeyJwtKey -> Json
                              .parse(jwt.getPayload.byteString.decodeBase64.utf8String)
                          )
                          FastFuture.successful(Some(apiKey))
                        case Failure(e) => FastFuture.successful(None)
                      }
                    }
                    case None            => FastFuture.successful(None)
                  }
                }
                case None         => FastFuture.successful(None)
              }
          case None           => FastFuture.successful(None)
        }
      } getOrElse FastFuture.successful(None)
    } else if (authBasic.isDefined && descriptor.apiKeyConstraints.basicAuth.enabled) {
      val auth   = authBasic.get
      val parts  = auth.split(":")
      val id     = parts.headOption.map(_.trim)
      val secret = if (parts.length > 1) parts.tail.mkString(":").trim.some else None
      (id, secret) match {
        case (Some(apiKeyClientId), Some(apiKeySecret)) => {
          env.datastores.apiKeyDataStore
            .findAuthorizeKeyFor(apiKeyClientId, descriptor.id)
            .flatMap {
              case Some(key) if key.isInvalid(apiKeySecret) => FastFuture.successful(None)
              case Some(key) if key.isValid(apiKeySecret)   => FastFuture.successful(Some(key))
              case _                                        => FastFuture.successful(None)
            }
        }
        case _                                          => FastFuture.successful(None)
      }
    } else {
      FastFuture.successful(None)
    }
  }

  def detectApiKey(req: RequestHeader, descriptor: ServiceDescriptor, attrs: TypedMap)(using env: Env): Boolean = {

    val authByOtoBearerToken       = OtoroshiBearerToken.extractTokenFromRequest(req, descriptor, attrs)
    val authByJwtToken             = req.headers
      .get(
        descriptor.apiKeyConstraints.jwtAuth.headerName
          .getOrElse(env.Headers.OtoroshiBearer)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Bearer "))
      )
      .map(_.replace("Bearer ", ""))
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.jwtAuth.queryName
              .getOrElse(env.Headers.OtoroshiBearerAuthorization)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.jwtAuth.cookieName
              .getOrElse(env.Headers.OtoroshiJWTAuthorization)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.jwtAuth.pathName.getOrElse("apikey_jwt")
            )
          )
      )
      .filter(_.split("\\.").length == 3)
    val authBasic                  = req.headers
      .get(
        descriptor.apiKeyConstraints.basicAuth.headerName
          .getOrElse(env.Headers.OtoroshiAuthorization)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Basic "))
      )
      .map(_.replace("Basic ", ""))
      .flatMap(e => Try(decodeBase64(e)).toOption)
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.basicAuth.queryName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .flatMap(_.lastOption)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.basicAuth.pathName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .map(_.value)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.basicAuth.pathName.getOrElse("apikey_basic")
            )
          )
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
    val authByCustomHeaders        = req.headers
      .get(
        descriptor.apiKeyConstraints.customHeadersAuth.clientIdHeaderName
          .getOrElse(env.Headers.OtoroshiClientId)
      )
      .flatMap(id =>
        req.headers
          .get(
            descriptor.apiKeyConstraints.customHeadersAuth.clientSecretHeaderName
              .getOrElse(env.Headers.OtoroshiClientSecret)
          )
          .map(s => (id, s))
      )
    val authBySimpleApiKeyClientId = req.headers
      .get(
        descriptor.apiKeyConstraints.clientIdAuth.headerName
          .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
      )
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.queryName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.cookieName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.clientIdAuth.pathName.getOrElse("apikey_simple_id")
            )
          )
      )
    val preExtractedApiKey         = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    if (preExtractedApiKey.isDefined) {
      true
    } else if (authBySimpleApiKeyClientId.isDefined && descriptor.apiKeyConstraints.clientIdAuth.enabled) {
      true
    } else if (authByCustomHeaders.isDefined && descriptor.apiKeyConstraints.customHeadersAuth.enabled) {
      true
    } else if (authByJwtToken.isDefined && descriptor.apiKeyConstraints.jwtAuth.enabled) {
      true
    } else if (authBasic.isDefined && descriptor.apiKeyConstraints.basicAuth.enabled) {
      true
    } else if (authByOtoBearerToken.isDefined && descriptor.apiKeyConstraints.otoBearerAuth.enabled) {
      true
    } else {
      false
    }
  }

  case class PassWithApiKeyContext(
      req: RequestHeader,
      descriptor: ServiceDescriptor,
      attrs: TypedMap,
      config: GlobalConfig
  )

  def passWithApiKey[T](
      ctx: PassWithApiKeyContext,
      callDownstream: (GlobalConfig, Option[ApiKey], Option[PrivateAppsUser]) => Future[Either[Result, T]],
      errorResult: (Results.Status, String, String) => Future[Either[Result, T]]
  )(using ec: ExecutionContext, env: Env): Future[Either[Result, T]] = {

    val PassWithApiKeyContext(req, descriptor, attrs, config) = ctx

    def sendRevokedApiKeyAlert(key: ApiKey) = {
      Alerts.send(
        RevokedApiKeyUsageAlert(
          env.snowflakeGenerator.nextIdStr(),
          DateTime.now(),
          env.env,
          req,
          key,
          descriptor.some,
          env
        )
      )
    }

    def sendQuotasAlmostExceededError(key: ApiKey, quotas: RemainingQuotas): Unit =
      ApiKey.sendQuotasAlmostExceededAlerts(key, quotas, ctx.config.quotasSettings)

    def sendQuotasExceededError(key: ApiKey, quotas: RemainingQuotas): Unit =
      ApiKey.sendQuotasExceededAlerts(key, quotas, ctx.config.quotasSettings)

    // if (req.headers.get("Otoroshi-Client-Id").isEmpty) {
    //   println("no apikey", req.method, req.path)
    // } else {
    //   println("with apikey", req.method, req.path)
    // }

    // if (descriptor.thirdPartyApiKey.enabled) {
    //   descriptor.thirdPartyApiKey.handleGen[T](req, descriptor, config, attrs) { key =>
    //     callDownstream(config, key, None)
    //   }
    // } else {
    val authByOtoBearerToken       = OtoroshiBearerToken.extractTokenFromRequest(req, descriptor, attrs)
    val authByJwtToken             = req.headers
      .get(
        descriptor.apiKeyConstraints.jwtAuth.headerName
          .getOrElse(env.Headers.OtoroshiBearer)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Bearer "))
      )
      .map(_.replace("Bearer ", ""))
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.jwtAuth.queryName
              .getOrElse(env.Headers.OtoroshiBearerAuthorization)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.jwtAuth.cookieName
              .getOrElse(env.Headers.OtoroshiJWTAuthorization)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.jwtAuth.pathName.getOrElse("apikey_jwt")
            )
          )
      )
      .filter(_.split("\\.").length == 3)
    val authBasic                  = req.headers
      .get(
        descriptor.apiKeyConstraints.basicAuth.headerName
          .getOrElse(env.Headers.OtoroshiAuthorization)
      )
      .orElse(
        req.headers.get("Authorization").filter(_.startsWith("Basic "))
      )
      .map(_.replace("Basic ", ""))
      .flatMap(e => Try(decodeBase64(e)).toOption)
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.basicAuth.queryName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .flatMap(_.lastOption)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.basicAuth.pathName
              .getOrElse(env.Headers.OtoroshiBasicAuthorization)
          )
          .map(_.value)
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.basicAuth.pathName.getOrElse("apikey_basic")
            )
          )
          .flatMap(e => Try(decodeBase64(e)).toOption)
      )
    val authByCustomHeaders        = req.headers
      .get(
        descriptor.apiKeyConstraints.customHeadersAuth.clientIdHeaderName
          .getOrElse(env.Headers.OtoroshiClientId)
      )
      .flatMap(id =>
        req.headers
          .get(
            descriptor.apiKeyConstraints.customHeadersAuth.clientSecretHeaderName
              .getOrElse(env.Headers.OtoroshiClientSecret)
          )
          .map(s => (id, s))
      )
    val authBySimpleApiKeyClientId = req.headers
      .get(
        descriptor.apiKeyConstraints.clientIdAuth.headerName
          .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
      )
      .orElse(
        req.queryString
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.queryName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .flatMap(_.lastOption)
      )
      .orElse(
        req.cookies
          .get(
            descriptor.apiKeyConstraints.clientIdAuth.cookieName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .map(_.value)
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(
            _.pathParams.get(
              descriptor.apiKeyConstraints.clientIdAuth.pathName.getOrElse("apikey_simple_id")
            )
          )
      )

    val preExtractedApiKey = attrs.get(otoroshi.plugins.Keys.ApiKeyKey)
    if (preExtractedApiKey.isDefined) {
      preExtractedApiKey match {
        case Some(key) if key.isInvalid(key.clientSecret) => {
          sendRevokedApiKeyAlert(key)
          errorResult(Unauthorized, "Bad API key", "errors.bad.api.key")
        }
        case Some(key) if !key.matchRouting(descriptor)   => {
          errorResult(Unauthorized, "Invalid API key", "errors.bad.api.key")
        }
        case Some(key)
            if key.restrictions
              .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
              ._1 => {
          key.restrictions
            .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
            ._2
            .map(v => Left(v))
        }
        case Some(key) if key.isValid(key.clientSecret)   =>
          key.withinQuotasAndRotationQuotas().flatMap {
            case (true, rotationInfos, quotas) =>
              rotationInfos.foreach { i =>
                attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
              }
              attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
              sendQuotasAlmostExceededError(key, quotas)
              callDownstream(config, Some(key), None)
            case (false, _, quotas)            =>
              attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> key)
              sendQuotasExceededError(key, quotas)
              errorResult(TooManyRequests, "You performed too much requests", "errors.too.much.requests")
          }
        case _                                            => errorResult(Unauthorized, "Invalid API key", "errors.invalid.api.key")
      }
    } else if (authBySimpleApiKeyClientId.isDefined && descriptor.apiKeyConstraints.clientIdAuth.enabled) {
      val clientId = authBySimpleApiKeyClientId.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyFor(clientId, descriptor.id)
        .flatMap {
          case Some(key) if !key.allowClientIdOnly        =>
            errorResult(BadRequest, "Bad API key", "errors.bad.api.key")
          case Some(key) if !key.matchRouting(descriptor) =>
            errorResult(Unauthorized, "Invalid API key", "errors.bad.api.key")
          case Some(key)
              if key.restrictions.enabled && key.restrictions
                .isNotFound(
                  req.method,
                  req.theDomain,
                  req.relativeUri,
                  NgRoute.fromServiceDescriptor(descriptor, debug = false),
                  key.some
                ) => {
            errorResult(NotFound, "Not Found", "errors.not.found")
          }
          case Some(key)
              if key.restrictions
                .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
                ._1 => {
            key.restrictions
              .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
              ._2
              .map(v => Left(v))
          }
          case Some(key) if key.allowClientIdOnly         =>
            key.withinQuotasAndRotationQuotas().flatMap {
              case (true, rotationInfos, quotas) =>
                rotationInfos.foreach { i =>
                  attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                }
                attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
                sendQuotasAlmostExceededError(key, quotas)
                callDownstream(config, Some(key), None)
              case (false, _, quotas)            =>
                attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> key)
                sendQuotasExceededError(key, quotas)
                errorResult(TooManyRequests, "You performed too much requests", "errors.too.much.requests")
            }
          case _ =>
            errorResult(Unauthorized, "Invalid API key", "errors.invalid.api.key")
        }
    } else if (authByCustomHeaders.isDefined && descriptor.apiKeyConstraints.customHeadersAuth.enabled) {
      val (clientId, clientSecret) = authByCustomHeaders.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyFor(clientId, descriptor.id)
        .flatMap {
          case Some(key) if key.isInvalid(clientSecret)   => {
            sendRevokedApiKeyAlert(key)
            errorResult(Unauthorized, "Bad API key", "errors.bad.api.key")
          }
          case Some(key) if !key.matchRouting(descriptor) =>
            errorResult(Unauthorized, "Bad API key", "errors.bad.api.key")
          case Some(key)
              if key.restrictions
                .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
                ._1 => {
            key.restrictions
              .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
              ._2
              .map(v => Left(v))
          }
          case Some(key) if key.isValid(clientSecret)     =>
            key.withinQuotasAndRotationQuotas().flatMap {
              case (true, rotationInfos, quotas) =>
                rotationInfos.foreach { i =>
                  attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                }
                attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
                sendQuotasAlmostExceededError(key, quotas)
                callDownstream(config, Some(key), None)
              case (false, _, quotas)            =>
                attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> key)
                sendQuotasExceededError(key, quotas)
                errorResult(TooManyRequests, "You performed too much requests", "errors.too.much.requests")
            }
          case _ =>
            errorResult(Unauthorized, "Invalid API key", "errors.invalid.api.key")
        }
    } else if (authByOtoBearerToken.isDefined && descriptor.apiKeyConstraints.otoBearerAuth.enabled) {
      val bearer = authByOtoBearerToken.get
      env.datastores.apiKeyDataStore
        .findAuthorizeKeyForBearer(bearer, descriptor.id)
        .flatMap {
          case None                                       =>
            errorResult(Unauthorized, "Invalid API key", "errors.invalid.api.key")
          case Some(key) if !key.matchRouting(descriptor) =>
            errorResult(Unauthorized, "Bad API key", "errors.bad.api.key")
          case Some(key)
              if key.restrictions
                .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
                ._1 => {
            key.restrictions
              .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
              ._2
              .map(v => Left(v))
          }
          case Some(key)                                  =>
            key.withinQuotasAndRotationQuotas().flatMap {
              case (true, rotationInfos, quotas) =>
                rotationInfos.foreach { i =>
                  attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                }
                attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
                sendQuotasAlmostExceededError(key, quotas)
                callDownstream(config, Some(key), None)
              case (false, _, quotas)            =>
                attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> key)
                sendQuotasExceededError(key, quotas)
                errorResult(TooManyRequests, "You performed too much requests", "errors.too.much.requests")
            }
        }
    } else if (authByJwtToken.isDefined && descriptor.apiKeyConstraints.jwtAuth.enabled) {
      val jwtTokenValue = authByJwtToken.get
      Try {
        JWT.decode(jwtTokenValue)
      } map { jwt =>
        jwt
          .claimStr("clientId")
          .orElse(jwt.claimStr("client_id"))
          .orElse(jwt.claimStr("cid"))
          .orElse(jwt.claimStr("iss")) match {
          case Some(clientId) =>
            env.datastores.apiKeyDataStore
              .findAuthorizeKeyFor(clientId, descriptor.id)
              .flatMap {
                case Some(apiKey) => {
                  val kid                             =
                    if (descriptor.apiKeyConstraints.jwtAuth.keyPairSigned) jwtKeyPairOf(apiKey, jwt) else None
                  val kp                              = kid.map(_.cryptoKeyPair)
                  val algorithmOpt: Option[Algorithm] = Option(jwt.getAlgorithm).collect {
                    case "HS256" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC256(apiKey.clientSecret)
                    case "HS384" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC384(apiKey.clientSecret)
                    case "HS512" if descriptor.apiKeyConstraints.jwtAuth.secretSigned =>
                      Algorithm.HMAC512(apiKey.clientSecret)
                    case "ES256" if kid.isDefined                                     =>
                      Algorithm.ECDSA256(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "ES384" if kid.isDefined                                     =>
                      Algorithm.ECDSA384(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "ES512" if kid.isDefined                                     =>
                      Algorithm.ECDSA512(
                        kp.get.getPublic.asInstanceOf[ECPublicKey],
                        kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                      )
                    case "RS256" if kid.isDefined                                     =>
                      Algorithm.RSA256(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                    case "RS384" if kid.isDefined                                     =>
                      Algorithm.RSA384(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                    case "RS512" if kid.isDefined                                     =>
                      Algorithm.RSA512(
                        kp.get.getPublic.asInstanceOf[RSAPublicKey],
                        kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                      )
                  } //getOrElse Algorithm.HMAC512(apiKey.clientSecret)
                  val exp                             =
                    Option(jwt.getClaim("exp"))
                      .filterNot(_.isNull)
                      .filterNot(_.isMissing)
                      .map(_.asLong())
                  val iat                             =
                    Option(jwt.getClaim("iat"))
                      .filterNot(_.isNull)
                      .filterNot(_.isMissing)
                      .map(_.asLong())
                  val httpPath                        = Option(jwt.getClaim("httpPath"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  val httpVerb                        = Option(jwt.getClaim("httpVerb"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  val httpHost                        = Option(jwt.getClaim("httpHost"))
                    .filterNot(_.isNull)
                    .filterNot(_.isMissing)
                    .map(_.asString())
                  algorithmOpt match {
                    case Some(algorithm) => {
                      val verifier =
                        JWT
                          .require(algorithm)
                          // .withIssuer(clientId)
                          .acceptLeeway(10) // TODO: customize ???
                          .build
                      Try(verifier.verify(jwtTokenValue))
                        .filter { token =>
                          val xsrfToken       = token.getClaim("xsrfToken")
                          val xsrfTokenHeader = req.headers.get("X-XSRF-TOKEN")
                          if (!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isDefined) {
                            xsrfToken.asString() == xsrfTokenHeader.get
                          } else !(!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isEmpty)
                        }
                        .filter { _ =>
                          descriptor.apiKeyConstraints.jwtAuth.maxJwtLifespanSecs.map { maxJwtLifespanSecs =>
                            if (exp.isEmpty || iat.isEmpty) {
                              false
                            } else {
                              (exp.get - iat.get) <= maxJwtLifespanSecs
                            }
                          } getOrElse {
                            true
                          }
                        }
                        .filter { _ =>
                          if (descriptor.apiKeyConstraints.jwtAuth.includeRequestAttributes) {
                            val matchPath = httpPath.exists(_ == req.relativeUri)
                            val matchVerb =
                              httpVerb
                                .exists(_.toLowerCase == req.method.toLowerCase)
                            val matchHost =
                              httpHost.exists(_.toLowerCase == req.theHost)
                            matchPath && matchVerb && matchHost
                          } else {
                            true
                          }
                        } match {
                        case Success(_) if !apiKey.matchRouting(descriptor) =>
                          errorResult(Unauthorized, "Invalid API key", "errors.bad.api.key")
                        case Success(_)
                            if apiKey.restrictions
                              .handleRestrictions(descriptor.id, descriptor.some, None, Some(apiKey), req, attrs)
                              ._1 => {
                          apiKey.restrictions
                            .handleRestrictions(descriptor.id, descriptor.some, None, Some(apiKey), req, attrs)
                            ._2
                            .map(v => Left(v))
                        }
                        case Success(_)                                     =>
                          apiKey.withinQuotasAndRotationQuotas().flatMap {
                            case (true, rotationInfos, quotas) =>
                              rotationInfos.foreach { i =>
                                attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                              }
                              attrs.put(
                                otoroshi.plugins.Keys.ApiKeyJwtKey                     -> Json
                                  .parse(jwt.getPayload.byteString.decodeBase64.utf8String)
                              )
                              attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
                              sendQuotasAlmostExceededError(apiKey, quotas)
                              callDownstream(config, Some(apiKey), None)
                            case (false, _, quotas)            =>
                              attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> apiKey)
                              sendQuotasExceededError(apiKey, quotas)
                              errorResult(
                                TooManyRequests,
                                "You performed too much requests",
                                "errors.too.much.requests"
                              )
                          }
                        case Failure(e)                                     => {
                          e.printStackTrace()
                          sendRevokedApiKeyAlert(apiKey)
                          errorResult(BadRequest, s"Bad API key 1", "errors.bad.api.key")
                        }
                      }
                    }
                    case None            =>
                      errorResult(Unauthorized, "Invalid ApiKey provided", "errors.invalid.api.key")
                  }
                }
                case None         =>
                  errorResult(Unauthorized, "Invalid ApiKey provided", "errors.invalid.api.key")
              }
          case None           =>
            errorResult(Unauthorized, "Invalid ApiKey provided", "errors.invalid.api.key")
        }
      } getOrElse errorResult(Unauthorized, s"Invalid ApiKey provided", "errors.invalid.api.key")
    } else if (authBasic.isDefined && descriptor.apiKeyConstraints.basicAuth.enabled) {
      val auth   = authBasic.get
      val parts  = auth.split(":")
      val id     = parts.headOption.map(_.trim)
      val secret = if (parts.length > 1) parts.tail.mkString(":").trim.some else None
      (id, secret) match {
        case (Some(apiKeyClientId), Some(apiKeySecret)) => {
          env.datastores.apiKeyDataStore
            .findAuthorizeKeyFor(apiKeyClientId, descriptor.id)
            .flatMap {
              case Some(key) if key.isInvalid(apiKeySecret)   => {
                sendRevokedApiKeyAlert(key)
                errorResult(Unauthorized, "Bad API key", "errors.bad.api.key")
              }
              case Some(key) if !key.matchRouting(descriptor) =>
                errorResult(Unauthorized, "Invalid API key", "errors.bad.api.key")
              case Some(key)
                  if key.restrictions
                    .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
                    ._1 => {
                key.restrictions
                  .handleRestrictions(descriptor.id, descriptor.some, None, Some(key), req, attrs)
                  ._2
                  .map(v => Left(v))
              }
              case Some(key) if key.isValid(apiKeySecret)     =>
                key.withinQuotasAndRotationQuotas().flatMap {
                  case (true, rotationInfos, quotas) =>
                    rotationInfos.foreach { i =>
                      attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                    }
                    attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
                    sendQuotasAlmostExceededError(key, quotas)
                    callDownstream(config, Some(key), None)
                  case (false, _, quotas)            =>
                    attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> key)
                    sendQuotasExceededError(key, quotas)
                    errorResult(TooManyRequests, "You performed too much requests", "errors.too.much.requests")
                }
              case _ =>
                errorResult(Unauthorized, "Invalid API key", "errors.invalid.api.key")
            }
        }
        case _                                          =>
          errorResult(BadRequest, "No ApiKey provided", "errors.no.api.key")
      }
    } else {
      errorResult(BadRequest, "No ApiKey provided", "errors.no.api.key")
    }
    //}
  }

  def detectApikeyTuple(req: RequestHeader, constraints: ApiKeyConstraints, attrs: TypedMap)(using
      env: Env
  ): Option[ApikeyTuple] = {
    attrs.get(otoroshi.next.plugins.Keys.PreExtractedApikeyTupleKey) match {
      case s @ Some(_) => s
      case None        => {
        var location                                        = ApikeyLocation(ApikeyLocationKind.Header, "--")
        val authByOtoBearerToken: Option[ApikeyTuple]       =
          OtoroshiBearerToken.extractTokenAndLocationFromRequest(req, constraints, attrs).map { (bearer, bearerLocation) =>
            val clientId = OtoroshiBearerToken.extractClientId(bearer)
            ApikeyTuple(
              clientId = clientId,
              clientSecret = None,
              jwtToken = None,
              location = Some(bearerLocation),
              otoBearer = Some(bearer)
            )
          }
        val authByJwtToken: Option[ApikeyTuple]             = req.headers
          .get(
            constraints.jwtAuth.headerName
              .getOrElse(env.Headers.OtoroshiBearer)
          )
          .seffectOnWithPredicate(_.isDefined)(_ =>
            location = ApikeyLocation(
              ApikeyLocationKind.Header,
              constraints.jwtAuth.headerName.getOrElse(env.Headers.OtoroshiBearer)
            )
          )
          .orElse(
            req.headers
              .get("Authorization")
              .filter(_.startsWith("Bearer "))
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(ApikeyLocationKind.Header, "Authorization")
              )
          )
          .map(_.replace("Bearer ", ""))
          .orElse(
            req.queryString
              .get(
                constraints.jwtAuth.queryName
                  .getOrElse(env.Headers.OtoroshiBearerAuthorization)
              )
              .flatMap(_.lastOption)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Query,
                  constraints.jwtAuth.queryName.getOrElse(env.Headers.OtoroshiBearerAuthorization)
                )
              )
          )
          .orElse(
            req.cookies
              .get(
                constraints.jwtAuth.cookieName
                  .getOrElse(env.Headers.OtoroshiJWTAuthorization)
              )
              .map(_.value)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Cookie,
                  constraints.jwtAuth.cookieName.getOrElse(env.Headers.OtoroshiJWTAuthorization)
                )
              )
          )
          .orElse(
            attrs
              .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
              .flatMap(
                _.pathParams.get(
                  constraints.jwtAuth.pathName.getOrElse("apikey_jwt")
                )
              )
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Path,
                  constraints.jwtAuth.pathName.getOrElse("apikey_jwt")
                )
              )
          )
          .filter(_.split("\\.").length == 3)
          .flatMap(v => Try(JWT.decode(v)).toOption)
          .flatMap { jwt =>
            jwt
              .claimStr("clientId")
              .orElse(jwt.claimStr("client_id"))
              .orElse(jwt.claimStr("cid"))
              .orElse(jwt.claimStr("iss"))
              .map(cid => (cid, jwt))
          }
          .map(t => ApikeyTuple(t._1, jwtToken = t._2.some, location = location.some, otoBearer = None))
        val authBasic: Option[ApikeyTuple]                  = req.headers
          .get(
            constraints.basicAuth.headerName
              .getOrElse(env.Headers.OtoroshiAuthorization)
          )
          .seffectOnWithPredicate(_.isDefined)(_ =>
            location = ApikeyLocation(
              ApikeyLocationKind.Header,
              constraints.basicAuth.headerName.getOrElse(env.Headers.OtoroshiAuthorization)
            )
          )
          .orElse(
            req.headers
              .get("Authorization")
              .filter(_.startsWith("Basic "))
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(ApikeyLocationKind.Header, "Authorization")
              )
          )
          .map(_.replace("Basic ", ""))
          .flatMap(e => Try(decodeBase64(e)).toOption)
          .orElse(
            req.queryString
              .get(
                constraints.basicAuth.queryName
                  .getOrElse(env.Headers.OtoroshiBasicAuthorization)
              )
              .flatMap(_.lastOption)
              .flatMap(e => Try(decodeBase64(e)).toOption)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Query,
                  constraints.basicAuth.queryName.getOrElse(env.Headers.OtoroshiBasicAuthorization)
                )
              )
          )
          .orElse(
            req.cookies
              .get(
                constraints.basicAuth.pathName
                  .getOrElse(env.Headers.OtoroshiBasicAuthorization)
              )
              .map(_.value)
              .flatMap(e => Try(decodeBase64(e)).toOption)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Path,
                  constraints.basicAuth.pathName.getOrElse(env.Headers.OtoroshiBasicAuthorization)
                )
              )
          )
          .orElse(
            attrs
              .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
              .flatMap(
                _.pathParams.get(
                  constraints.basicAuth.pathName.getOrElse("apikey_basic")
                )
              )
              .flatMap(e => Try(decodeBase64(e)).toOption)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Path,
                  constraints.basicAuth.pathName.getOrElse("apikey_basic")
                )
              )
          )
          .map(_.split(":"))
          .collect {
            case arr if arr.length == 2 => arr
            case arr if arr.length > 2  => Array(arr.head, arr.tail.mkString(":"))
          }
          .map(parts => ApikeyTuple(parts.head, parts.lastOption, location = location.some, otoBearer = None))
        val authByCustomHeaders: Option[ApikeyTuple]        = req.headers
          .get(
            constraints.customHeadersAuth.clientIdHeaderName
              .getOrElse(env.Headers.OtoroshiClientId)
          )
          .seffectOnWithPredicate(_.isDefined)(_ =>
            location = ApikeyLocation(
              ApikeyLocationKind.Header,
              constraints.customHeadersAuth.clientIdHeaderName.getOrElse(env.Headers.OtoroshiClientId)
            )
          )
          .flatMap(id =>
            req.headers
              .get(
                constraints.customHeadersAuth.clientSecretHeaderName
                  .getOrElse(env.Headers.OtoroshiClientSecret)
              )
              .map(s => ApikeyTuple(id, s.some, location = location.some, otoBearer = None))
          )
        val authBySimpleApiKeyClientId: Option[ApikeyTuple] = req.headers
          .get(
            constraints.clientIdAuth.headerName
              .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
          )
          .seffectOnWithPredicate(_.isDefined)(_ =>
            location = ApikeyLocation(
              ApikeyLocationKind.Header,
              constraints.clientIdAuth.headerName.getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
            )
          )
          .orElse(
            req.queryString
              .get(
                constraints.clientIdAuth.queryName
                  .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
              )
              .flatMap(_.lastOption)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Query,
                  constraints.clientIdAuth.queryName.getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
                )
              )
          )
          .orElse(
            req.cookies
              .get(
                constraints.clientIdAuth.cookieName
                  .getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
              )
              .map(_.value)
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Cookie,
                  constraints.clientIdAuth.cookieName.getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
                )
              )
          )
          .orElse(
            attrs
              .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
              .flatMap(
                _.pathParams.get(
                  constraints.clientIdAuth.pathName.getOrElse("apikey_simple_id")
                )
              )
              .seffectOnWithPredicate(_.isDefined)(_ =>
                location = ApikeyLocation(
                  ApikeyLocationKind.Cookie,
                  constraints.clientIdAuth.pathName.getOrElse("apikey_simple_id")
                )
              )
          )
          .map(v => ApikeyTuple(v, location = location.some, otoBearer = None))
        val preExtractedApiKey                              = attrs
          .get(otoroshi.plugins.Keys.ApiKeyKey)
          .map(a => ApikeyTuple(a.clientId, a.clientSecret.some, location = None, otoBearer = None))
          .orElse(attrs.get(otoroshi.next.plugins.Keys.PreExtractedApikeyTupleKey))
        if (preExtractedApiKey.isDefined) {
          preExtractedApiKey
        } else if (authBySimpleApiKeyClientId.isDefined && constraints.clientIdAuth.enabled) {
          authBySimpleApiKeyClientId
        } else if (authByCustomHeaders.isDefined && constraints.customHeadersAuth.enabled) {
          authByCustomHeaders
        } else if (authByJwtToken.isDefined && constraints.jwtAuth.enabled) {
          authByJwtToken
        } else if (authBasic.isDefined && constraints.basicAuth.enabled) {
          authBasic
        } else if (authByOtoBearerToken.isDefined && constraints.otoBearerAuth.enabled) {
          authByOtoBearerToken
        } else {
          None
        }
      }
    }
  }

  def validateApikeyTuple(
      req: RequestHeader,
      apikeyTuple: ApikeyTuple,
      constraints: ApiKeyConstraints,
      service: String,
      attrs: TypedMap
  )(using env: Env): Either[(Option[ApiKey], Option[String]), ApiKey] = {
    attrs.get(otoroshi.next.plugins.Keys.PreExtractedApikeyKey) match {
      // the routing of the apikey plugin validates the apikey for every candidate route, a verdict only holds for the
      // route it was validated for
      case Some((validatedFor, either)) if validatedFor == service => either
      case _                                                       => {
        // the checks of the tuple against the key it names, or against the credential an alias key shares
        def check(apikey: ApiKey): Either[(Option[ApiKey], Option[String]), ApiKey] =
            apikeyTuple match {
              case ApikeyTuple(_, None, None, _, None) if apikey.allowClientIdOnly && apikey.enabled                => apikey.right
              case ApikeyTuple(_, None, None, _, Some(otoBearer)) if apikey.allowClientIdOnly && apikey.enabled && apikey.checkBearer(otoBearer) => apikey.right
              case ApikeyTuple(_, Some(secret), None, _, _) if apikey.isValid(secret)                               => apikey.right
              case ApikeyTuple(_, Some(secret), None, _, _) if apikey.isInvalid(secret)                             =>
                (
                  apikey.some,
                  s"apikey ${apikeyTuple.clientId}' disabled or secret/next.secret does not match".some
                ).left
              case ApikeyTuple(_, None, _, _, Some(otoBearer)) if apikey.checkBearer(otoBearer) && apikey.enabled   =>
                apikey.right
              case ApikeyTuple(_, None, _, _, Some(otoBearer)) if !apikey.checkBearer(otoBearer) || !apikey.enabled =>
                (apikey.some, s"apikey ${apikeyTuple.clientId}' bearer/next.bearer does not match".some).left
              case ApikeyTuple(_, None, Some(_), _, _) if !apikey.enabled                                           =>
                (apikey.some, s"apikey ${apikeyTuple.clientId}' disabled".some).left
              case ApikeyTuple(_, None, Some(jwt), _, _)                                                            => {
                val kid                             =
                  if (constraints.jwtAuth.keyPairSigned) jwtKeyPairOf(apikey, jwt) else None
                val kp                              = kid.map(_.cryptoKeyPair)
                val algorithmOpt: Option[Algorithm] = Option(jwt.getAlgorithm).collect {
                  case "HS256" if constraints.jwtAuth.secretSigned =>
                    Algorithm.HMAC256(apikey.clientSecret)
                  case "HS384" if constraints.jwtAuth.secretSigned =>
                    Algorithm.HMAC384(apikey.clientSecret)
                  case "HS512" if constraints.jwtAuth.secretSigned =>
                    Algorithm.HMAC512(apikey.clientSecret)
                  case "ES256" if kid.isDefined                    =>
                    Algorithm.ECDSA256(
                      kp.get.getPublic.asInstanceOf[ECPublicKey],
                      kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                    )
                  case "ES384" if kid.isDefined                    =>
                    Algorithm.ECDSA384(
                      kp.get.getPublic.asInstanceOf[ECPublicKey],
                      kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                    )
                  case "ES512" if kid.isDefined                    =>
                    Algorithm.ECDSA512(
                      kp.get.getPublic.asInstanceOf[ECPublicKey],
                      kp.get.getPrivate.asInstanceOf[ECPrivateKey]
                    )
                  case "RS256" if kid.isDefined                    =>
                    Algorithm.RSA256(
                      kp.get.getPublic.asInstanceOf[RSAPublicKey],
                      kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                    )
                  case "RS384" if kid.isDefined                    =>
                    Algorithm.RSA384(
                      kp.get.getPublic.asInstanceOf[RSAPublicKey],
                      kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                    )
                  case "RS512" if kid.isDefined                    =>
                    Algorithm.RSA512(
                      kp.get.getPublic.asInstanceOf[RSAPublicKey],
                      kp.get.getPrivate.asInstanceOf[RSAPrivateKey]
                    )
                }
                val exp                             =
                  Option(jwt.getClaim("exp")).filterNot(_.isNull).filterNot(_.isMissing).map(_.asLong())
                val iat                             =
                  Option(jwt.getClaim("iat")).filterNot(_.isNull).filterNot(_.isMissing).map(_.asLong())
                val httpPath                        = Option(jwt.getClaim("httpPath"))
                  .filterNot(_.isNull)
                  .filterNot(_.isMissing)
                  .map(_.asString())
                val httpVerb                        = Option(jwt.getClaim("httpVerb"))
                  .filterNot(_.isNull)
                  .filterNot(_.isMissing)
                  .map(_.asString())
                val httpHost                        = Option(jwt.getClaim("httpHost"))
                  .filterNot(_.isNull)
                  .filterNot(_.isMissing)
                  .map(_.asString())
                algorithmOpt match {
                  case Some(algorithm) => {
                    val verifier =
                      JWT
                        .require(algorithm)
                        //.withIssuer(clientId)
                        .acceptLeeway(10)
                        .build
                    Try(verifier.verify(jwt))
                      .filter { token =>
                        val urls =
                          Option(token.getAudience).map(_.asScala.toSeq).getOrElse(Seq.empty).filter(Audiences.isUrl)
                        urls.isEmpty || urls.exists(url => Audiences.matches(url, req))
                      }
                      .filter { token =>
                        val xsrfToken       = token.getClaim("xsrfToken")
                        val xsrfTokenHeader = req.headers.get("X-XSRF-TOKEN")
                        if (!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isDefined) {
                          xsrfToken.asString() == xsrfTokenHeader.get
                        } else if (!xsrfToken.isNull && !xsrfToken.isMissing && xsrfTokenHeader.isEmpty) {
                          false
                        } else {
                          true
                        }
                      }
                      .filter { _ =>
                        constraints.jwtAuth.maxJwtLifespanSecs.map { maxJwtLifespanSecs =>
                          if (exp.isEmpty || iat.isEmpty) {
                            false
                          } else {
                            if ((exp.get - iat.get) <= maxJwtLifespanSecs) {
                              true
                            } else {
                              false
                            }
                          }
                        } getOrElse {
                          true
                        }
                      }
                      .filter { _ =>
                        if (constraints.jwtAuth.includeRequestAttributes) {
                          val matchPath = httpPath.exists(_ == req.relativeUri)
                          val matchVerb =
                            httpVerb.exists(_.toLowerCase == req.method.toLowerCase)
                          val matchHost = httpHost.exists(_.toLowerCase == req.theHost)
                          matchPath && matchVerb && matchHost
                        } else {
                          true
                        }
                      } match {
                      case Success(_) =>
                        attrs.put(
                          otoroshi.plugins.Keys.ApiKeyJwtKey -> Json.parse(
                            jwt.getPayload.byteString.decodeBase64.utf8String
                          )
                        )
                        apikey.right
                      case Failure(e) => (None/*apikey.some*/, "no apikey".some).left
                    }
                  }
                  case None            => (apikey.some, "JWT alg does not match supported ones".some).left
                }
              }
              case _                                                                                                => (apikey.some, s"unmatched ApikeyTuple(${apikeyTuple.redactedJson.stringify})".some).left
            }
        env.proxyState.apikey(apikeyTuple.clientId) match {
          case None                                                                                     =>
            (None, s"apikey '${apikeyTuple.clientId}' not found in datastore".some).left
          case Some(apikey) if env.datastores.apiKeyDataStore.isAuthorizedFromCache(apikey, service) =>
            apikey.apiRef match {
              // an alias key is called through the credential it shares, it has no secret of its own
              case Some(ref) if ref.credential.isDefined =>
                (apikey.some, s"apikey '${apikey.clientId}' is an alias, call with the credential it shares".some).left
              case _                                     => check(apikey)
            }
          // the only place where the credential of an alias key is looked for: a key found, but not authorized on the
          // api of the route
          case Some(credential)                                                                         =>
            env.datastores.apiKeyDataStore.findAliasForFromCache(credential, service) match {
              case None        => (None, s"apikey '${apikeyTuple.clientId}' not found in datastore".some).left
              case Some(alias) =>
                check(credential.asCredentialOf(alias)) match {
                  case Right(_)                   => alias.right
                  case Left((Some(_), message)) => (alias.some, message).left
                  case left                       => left
                }
            }
        }
      }
    }
  }

  def passWithApiKeyFromCache(
      req: RequestHeader,
      constraints: ApiKeyConstraints,
      attrs: TypedMap,
      service: String,
      route: Option[NgRoute],
      incrementQuotas: Boolean,
      routingEnabled: Boolean,
      // false when the caller only tries to identify the consumer and lets the call go on when no apikey is found
      // (a non mandatory ApikeyCalls): 'no apikey' and 'invalid apikey tuple' then send no event, as the call is
      // not refused there. Every other error refuses the call, and its event is the event of the call
      sendEventWhenUnidentified: Boolean = true
  )(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[Result, ApiKey]] = {

    val config = env.datastores.globalConfigDataStore.latest()

    def error(
        status: Results.Status,
        message: String,
        code: String,
        extraAnalyticsMessage: Option[String],
        sendEvent: Boolean = true
    ): Future[Either[Result, ApiKey]] = {
      val finalAttrs = extraAnalyticsMessage match {
        case None          => attrs
        case Some(message) => {
          val key = "apikey_rejection_reason"
          attrs.update(otoroshi.plugins.Keys.ExtraAnalyticsDataKey) {
            case Some(obj @ JsObject(_)) => obj ++ Json.obj(key -> message)
            case None                    => Json.obj(key -> message)
          }
        }
      }
      Errors
        .craftResponseResult(
          message,
          status,
          req,
          None /* TODO: pass the service None */,
          code.some,
          attrs = finalAttrs,
          sendEvent = sendEvent
        )
        .map(Left.apply)
    }

    def sendRevokedApiKeyAlert(key: ApiKey) = {
      Alerts.send(
        RevokedApiKeyUsageAlert(env.snowflakeGenerator.nextIdStr(), DateTime.now(), env.env, req, key, None, env)
      )
    }

    def sendQuotasAlmostExceededError(key: ApiKey, quotas: RemainingQuotas): Unit =
      ApiKey.sendQuotasAlmostExceededAlerts(key, quotas, config.quotasSettings)

    def sendQuotasExceededError(key: ApiKey, quotas: RemainingQuotas): Unit =
      ApiKey.sendQuotasExceededAlerts(key, quotas, config.quotasSettings)

    detectApikeyTuple(req, constraints, attrs) match {
      case None              =>
        error(
          Results.BadRequest,
          "no apikey",
          "errors.no.api.key",
          "no apikey detected in the http request".some,
          sendEvent = sendEventWhenUnidentified
        )
      case Some(apikeyTuple) =>
        attrs.putIfAbsent(otoroshi.next.plugins.Keys.PreExtractedApikeyTupleKey -> apikeyTuple)
        validateApikeyTuple(req, apikeyTuple, constraints, service, attrs) match {
          case Left((None, additionalMessage))                                      =>
            error(
              Results.BadRequest,
              "invalid apikey tuple",
              "errors.invalid.api.key.tuple",
              additionalMessage,
              sendEvent = sendEventWhenUnidentified
            )
          case Left((Some(apikey), additionalMessage))                              =>
            sendRevokedApiKeyAlert(apikey)
            error(Results.Unauthorized, "bad apikey", "errors.bad.api.key", additionalMessage)
          case Right(apikey) if routingEnabled && !apikey.matchRouting(constraints) =>
            error(
              Results.Unauthorized,
              "invalid apikey",
              "errors.invalid.api.key",
              s"apikey '${apikey.clientId}' routing did not match".some
            )
          case Right(apikey)                                                        => {
            val (restricted, errResult) =
              apikey.restrictions.handleRestrictions(service, None, route, Some(apikey), req, attrs)
            if (restricted) {
              errResult.map(v => Left(v))
            } else {
              env.datastores.apiKeyDataStore.keyRotation(apikey.secretHolder).map { rotationInfos =>
                rotationInfos.foreach { i =>
                  attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
                }
              }
              val strategy = env.rateLimiter.getOrCreate(
                apikey.clientId,
                attrs = attrs,
                throttlingStrategy = apikey.throttlingStrategy
              )
              if (incrementQuotas) {
                strategy
                  .checkAndIncrement(
                    apikey.clientId,
                    1,
                    apikey.allowedQuota,
                    env.throttlingWindow
                  )
                  .flatMap {
                    case result if result.allowed =>
                      attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> result.quotas.legacy())
                      sendQuotasAlmostExceededError(apikey, result.quotas.legacy())
                      apikey.rightf

                    case result =>
                      // Quota exceeded - reject with 429
                      attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey           -> apikey)
                      attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> result.quotas.legacy())
                      sendQuotasExceededError(apikey, result.quotas.legacy())
                      error(
                        Results.TooManyRequests,
                        "You performed too much requests",
                        "errors.too.much.requests",
                        s"apikey '${apikey.clientId}' quotas exceeded".some
                      )
                  }
              } else {
                strategy
                  .check(
                    apikey.clientId,
                    apikey.allowedQuota
                  )
                  .flatMap { result =>
                    if (result.allowed) {
                      attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> result.quotas.legacy())
                      apikey.rightf
                    } else {
                      attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey           -> apikey)
                      attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> result.quotas.legacy())
                      error(
                        Results.TooManyRequests,
                        "You performed too much requests",
                        "errors.too.much.requests",
                        s"apikey '${apikey.clientId}' quotas exceeded".some
                      )
                    }
                  }
              }
              //            apikey.withinQuotasAndRotationQuotas().flatMap {
              //              case (true, rotationInfos, quotas) =>
              //                rotationInfos.foreach { i =>
              //                  attrs.put(otoroshi.plugins.Keys.ApiKeyRotationKey -> i)
              //                }
              //                attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> quotas)
              //                sendQuotasAlmostExceededError(apikey, quotas)
              //                if (incrementQuotas) {
              //                  apikey.updateQuotas().map { remainingQuotas =>
              //                    attrs.put(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey -> remainingQuotas)
              //                    apikey.right
              //                  }
              //                } else {
              //                  apikey.rightf
              //                }
              //              case (false, _, quotas)            =>
              //                attrs.put(otoroshi.plugins.Keys.ErrorApiKeyKey -> apikey)
              //                sendQuotasExceededError(apikey, quotas)
              //                error(
              //                  Results.TooManyRequests,
              //                  "You performed too much requests",
              //                  "errors.too.much.requests",
              //                  s"apikey '${apikey.clientId}' quotas exceeded".some
              //                )
              //            }
            }
          }
        }
    }
  }
}

object OtoroshiBearerToken {
  def extractClientId(bearer: String)(using env: Env): String = {
    bearer
      .replaceFirst(s"otoapk_${env.env}", "")
      .replaceFirst("otoapk_", "")
      .split("_")
      .init
      .mkString("_")
  }
  def extractTokenFromRequest(req: RequestHeader, descriptor: ServiceDescriptor, attrs: TypedMap)(using
      env: Env
  ): Option[String] = {
    extractTokenFromRequest(req, descriptor.apiKeyConstraints, attrs)
  }
  def extractTokenFromRequest(req: RequestHeader, constraints: ApiKeyConstraints, attrs: TypedMap)(using
      env: Env
  ): Option[String] = {
    extractTokenAndLocationFromRequest(req, constraints, attrs).map(_._1)
  }

  // the bearer with the place it was read from, the apikey plugin wipes it from the backend request
  def extractTokenAndLocationFromRequest(req: RequestHeader, constraints: ApiKeyConstraints, attrs: TypedMap)(using
      env: Env
  ): Option[(String, ApikeyLocation)] = {
    val bearerHeaderName   = constraints.otoBearerAuth.headerName.getOrElse(env.Headers.OtoroshiBearer)
    val bearerQueryName    = constraints.otoBearerAuth.queryName.getOrElse(env.Headers.OtoroshiBearerAuthorization)
    val clientIdQueryName  = constraints.otoBearerAuth.queryName.getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
    val clientIdHeaderName = constraints.otoBearerAuth.headerName.getOrElse(env.Headers.OtoroshiSimpleApiKeyClientId)
    val cookieName         = constraints.otoBearerAuth.cookieName.getOrElse("bearer")
    val pathName           = constraints.otoBearerAuth.pathName.getOrElse("apikey_bearer")
    req.headers
      .get(bearerHeaderName)
      .map(v => (v, ApikeyLocation(ApikeyLocationKind.Header, bearerHeaderName)))
      .orElse(
        req.headers
          .get("Authorization")
          .filter(_.startsWith("Bearer "))
          .map(v => (v, ApikeyLocation(ApikeyLocationKind.Header, "Authorization")))
      )
      .map { case (v, location) => (v.replace("Bearer ", ""), location) }
      .orElse(
        req.queryString
          .get(bearerQueryName)
          .flatMap(_.lastOption)
          .map(v => (v, ApikeyLocation(ApikeyLocationKind.Query, bearerQueryName)))
      )
      .orElse(
        req.queryString
          .get(clientIdQueryName)
          .flatMap(_.lastOption)
          .map(v => (v, ApikeyLocation(ApikeyLocationKind.Query, clientIdQueryName)))
      )
      .orElse(
        req.headers
          .get(clientIdHeaderName)
          .map(v => (v, ApikeyLocation(ApikeyLocationKind.Header, clientIdHeaderName)))
      )
      .orElse(
        req.cookies
          .get(cookieName)
          .map(c => (c.value, ApikeyLocation(ApikeyLocationKind.Cookie, cookieName)))
      )
      .orElse(
        attrs
          .get(otoroshi.next.plugins.Keys.MatchedRouteKey)
          .flatMap(_.pathParams.get(pathName))
          .map(v => (v, ApikeyLocation(ApikeyLocationKind.Path, pathName)))
      )
      .filter(_._1.startsWith("otoapk_"))
  }
}
