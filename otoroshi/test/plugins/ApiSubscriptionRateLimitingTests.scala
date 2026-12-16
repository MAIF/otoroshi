package plugins

import functional.PluginsTestSpecBase
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.next.plugins.{AllowedQuota, FixedWindowStrategyConfig, ThrottlingStrategyConfig}
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// a subscription may have a rate limiting of its own: its keys get its throttling strategy in place of the one of
// their plan, whether it is given when the subscription is created or by an update, and they go back to the one of
// their plan when it is removed. The api keys of the plans that build a key for each consumer (jwt, mtls,
// oauth2-remote) follow it too.
class ApiSubscriptionRateLimitingTests(parent: PluginsTestSpecBase) {
  import parent.*

  private val apisPath          = "/apis/apis.otoroshi.io/v1/apis"
  private val subscriptionsPath = "/apis/apis.otoroshi.io/v1/apisubscriptions"

  private def strategy(window: Long, daily: Long, monthly: Long): ThrottlingStrategyConfig =
    FixedWindowStrategyConfig(windowDurationMs = 1000L, quota = AllowedQuota(window = window, daily = daily, monthly = monthly))

  private val ofPlan = strategy(10L, 1000L, 10000L)
  private val own    = strategy(50L, 100000L, 1000000L)
  private val other  = strategy(5L, 50L, 500L)

  private def plan(id: String, kind: String, conf: JsObject): ApiPlan = ApiPlan(
    Json.obj(
      "id"                             -> id,
      "name"                           -> id,
      "status"                         -> "published",
      "access_mode_configuration_type" -> kind,
      "access_mode_configuration"      -> conf,
      "rate_limiting"                  -> Json.obj("strategy" -> ofPlan.json)
    )
  )

  private val apikeyPlan = plan("apikey", "apikey", Json.obj("description" -> "a key of the plan"))
  private val jwtPlan    = plan("jwt", "jwt", Json.obj("verifier" -> "none", "subscription_required" -> true))

  private val api = Api(
    location = EntityLocation.default,
    id = s"api_${IdGenerator.uuid}",
    name = "subscription rate limiting",
    description = "",
    domain = "subscription-rate-limiting.oto.tools",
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

  private def subscribe(plan: ApiPlan, kind: String, extra: JsObject = Json.obj()): JsValue = {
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
        ) ++ extra
      )
    ).futureValue
    status mustBe 201
    body
  }

  private def subscription(id: String): JsObject =
    otoroshiApiCall("GET", s"$subscriptionsPath/$id").futureValue._1.as[JsObject]

  private def update(id: String, patch: JsObject): Unit =
    otoroshiApiCall("PUT", s"$subscriptionsPath/$id", Some(subscription(id) ++ patch)).futureValue._2 mustBe 200

  private def apikeyOf(subscription: JsValue): otoroshi.models.ApiKey = {
    val clientIds = subscription.select("token_refs").as[Seq[JsValue]].flatMap(_.select("apikey").asOpt[String])
    clientIds must have size 1
    env.datastores.apiKeyDataStore.findById(clientIds.head).futureValue.get
  }

  private def throttlingOf(id: String): Option[JsValue] = apikeyOf(subscription(id)).throttlingStrategy.map(_.json)

  otoroshiApiCall("POST", apisPath, Some(api.json)).futureValue._2 mustBe 201

  // without a rate limiting of its own, the key of a subscription follows its plan, and the subscription says none
  val planned   = subscribe(apikeyPlan, "apikey")
  val plannedId = planned.select("id").asString
  throttlingOf(plannedId) mustBe Some(ofPlan.json)
  subscription(plannedId).select("rate_limiting").asOpt[JsObject] mustBe None

  // with one, its key gets it, and the subscription keeps it as given, under rate_limiting
  val owning   = subscribe(apikeyPlan, "apikey", Json.obj("rate_limiting" -> Json.obj("strategy" -> own.json)))
  val owningId = owning.select("id").asString
  throttlingOf(owningId) mustBe Some(own.json)
  subscription(owningId).select("rate_limiting").select("strategy").asOpt[JsValue] mustBe Some(own.json)

  // read from rateLimiting too
  val camel   = subscribe(apikeyPlan, "apikey", Json.obj("rateLimiting" -> Json.obj("strategy" -> other.json)))
  val camelId = camel.select("id").asString
  throttlingOf(camelId) mustBe Some(other.json)

  // given by an update, changed, then removed: the same key follows, back to the strategy of its plan
  val clientId = apikeyOf(subscription(plannedId)).clientId
  update(plannedId, Json.obj("rate_limiting" -> Json.obj("strategy" -> own.json)))
  throttlingOf(plannedId) mustBe Some(own.json)
  update(plannedId, Json.obj("rate_limiting" -> Json.obj("strategy" -> other.json)))
  throttlingOf(plannedId) mustBe Some(other.json)
  update(plannedId, Json.obj("rate_limiting" -> JsNull))
  throttlingOf(plannedId) mustBe Some(ofPlan.json)
  apikeyOf(subscription(plannedId)).clientId mustBe clientId

  // the key a jwt subscription provisions for its client id gets it as well
  val consumer = subscribe(
    jwtPlan,
    "jwt",
    Json.obj("client_id" -> s"client-${IdGenerator.uuid}", "rate_limiting" -> Json.obj("strategy" -> own.json))
  )
  throttlingOf(consumer.select("id").asString) mustBe Some(own.json)

  Seq(planned, owning, camel, consumer).foreach { sub =>
    val id = sub.select("id").asString
    val keys = subscription(id).select("token_refs").as[Seq[JsValue]].flatMap(_.select("apikey").asOpt[String])
    otoroshiApiCall("DELETE", s"$subscriptionsPath/$id").futureValue
    keys.foreach(k => otoroshiApiCall("DELETE", s"/api/apikeys/$k").futureValue)
  }
  otoroshiApiCall("DELETE", s"$apisPath/${api.id}").futureValue
}
