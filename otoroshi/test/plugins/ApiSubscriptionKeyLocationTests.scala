package plugins

import functional.PluginsTestSpecBase
import otoroshi.models.{EntityLocation, TeamId, TenantId}
import otoroshi.next.models.*
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// the key of a subscription is located where its subscription is: the key an apikey plan mints, the key a jwt, mtls
// or oauth2-remote subscription provisions for its client id, and the key rebuilt by an update, which follows a
// subscription that moves and places a key minted elsewhere before where its subscription is
class ApiSubscriptionKeyLocationTests(parent: PluginsTestSpecBase) {
  import parent.*

  private val apisPath          = "/apis/apis.otoroshi.io/v1/apis"
  private val subscriptionsPath = "/apis/apis.otoroshi.io/v1/apisubscriptions"

  private val located = EntityLocation(TenantId("tenant-keys"), Seq(TeamId("team-keys")))
  private val moved   = EntityLocation(TenantId("tenant-keys"), Seq(TeamId("team-keys"), TeamId("team-moved")))

  private def plan(id: String, kind: String, conf: JsObject): ApiPlan = ApiPlan(
    Json.obj(
      "id"                             -> id,
      "name"                           -> id,
      "status"                         -> "published",
      "access_mode_configuration_type" -> kind,
      "access_mode_configuration"      -> conf
    )
  )

  private val apikeyPlan = plan("apikey", "apikey", Json.obj("description" -> "a key of the plan"))
  private val jwtPlan    = plan("jwt", "jwt", Json.obj("verifier" -> "none", "subscription_required" -> true))

  private val api = Api(
    location = located,
    id = s"api_${IdGenerator.uuid}",
    name = "subscription key location",
    description = "",
    domain = "subscription-key-location.oto.tools",
    contextPath = "/v1",
    version = "0.0.1",
    debugFlow = false,
    capture = false,
    exportReporting = false,
    groups = Seq.empty,
    state = ApiStaging,
    blueprint = ApiBlueprint.REST,
    testing = ApiTesting(),
    plans = Seq(apikeyPlan, jwtPlan)
  )

  private val template: JsObject =
    otoroshiApiCall("GET", s"$subscriptionsPath/_template").futureValue._1.as[JsObject]

  private def subscribe(plan: ApiPlan, kind: String, extra: JsObject = Json.obj()): String = {
    val (body, status) = otoroshiApiCall(
      "POST",
      subscriptionsPath,
      Some(
        template ++ Json.obj(
          "id"                -> s"api-subscription_${IdGenerator.uuid}",
          "api_ref"           -> api.id,
          "plan_ref"          -> plan.id,
          "subscription_kind" -> kind,
          "status"            -> "enabled"
        ) ++ located.jsonWithKey ++ extra
      )
    ).futureValue
    status mustBe 201
    body.select("id").asString
  }

  private def subscription(id: String): JsObject =
    otoroshiApiCall("GET", s"$subscriptionsPath/$id").futureValue._1.as[JsObject]

  private def update(id: String, patch: JsObject): Unit =
    otoroshiApiCall("PUT", s"$subscriptionsPath/$id", Some(subscription(id) ++ patch)).futureValue._2 mustBe 200

  private def apikeyOf(id: String): otoroshi.models.ApiKey = {
    val clientIds = subscription(id).select("token_refs").as[Seq[JsValue]].flatMap(_.select("apikey").asOpt[String])
    clientIds must have size 1
    env.datastores.apiKeyDataStore.findById(clientIds.head).futureValue.get
  }

  otoroshiApiCall("POST", apisPath, Some(api.json)).futureValue._2 mustBe 201

  // the key an apikey plan mints is where its subscription is
  val keyedId = subscribe(apikeyPlan, "apikey")
  val minted  = apikeyOf(keyedId)
  minted.location mustBe located

  // the key a jwt subscription provisions for its client id as well
  val consumerId = subscribe(jwtPlan, "jwt", Json.obj("client_id" -> s"client-${IdGenerator.uuid}"))
  val consumer   = apikeyOf(consumerId)
  consumer.location mustBe located

  // a subscription that moves takes its key with it: the same key, with its secret
  update(keyedId, moved.jsonWithKey)
  val followed = apikeyOf(keyedId)
  followed.location mustBe moved
  followed.clientId mustBe minted.clientId
  followed.clientSecret mustBe minted.clientSecret

  // a key minted elsewhere before is placed where its subscription is by the next update of the subscription
  env.datastores.apiKeyDataStore.set(followed.copy(location = EntityLocation.default)).futureValue mustBe true
  update(keyedId, Json.obj("metadata" -> Json.obj("updated" -> "yes")))
  apikeyOf(keyedId).location mustBe moved

  Seq(keyedId, consumerId).foreach(id => otoroshiApiCall("DELETE", s"$subscriptionsPath/$id").futureValue)
  Seq(minted.clientId, consumer.clientId).foreach(id => otoroshiApiCall("DELETE", s"/api/apikeys/$id").futureValue)
  otoroshiApiCall("DELETE", s"$apisPath/${api.id}").futureValue
}
