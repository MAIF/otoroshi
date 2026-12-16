package plugins

import functional.PluginsTestSpecBase
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// the key of a subscription follows its metadata and its tags: what the subscription gains after its key was minted
// is recorded as its own on the key, so that the key loses it when the subscription does. What was set on the key by
// other means stays.
class ApiSubscriptionManagedMetadataTests(parent: PluginsTestSpecBase) {
  import parent.*

  private val apisPath          = "/apis/apis.otoroshi.io/v1/apis"
  private val subscriptionsPath = "/apis/apis.otoroshi.io/v1/apisubscriptions"

  private val apikeyPlan = ApiPlan(
    Json.obj(
      "id"                             -> "apikey",
      "name"                           -> "apikey",
      "status"                         -> "published",
      "access_mode_configuration_type" -> "apikey",
      "access_mode_configuration"      -> Json.obj("description" -> "a key of the plan")
    )
  )

  private val api = Api(
    location = EntityLocation.default,
    id = s"api_${IdGenerator.uuid}",
    name = "subscription managed metadata",
    description = "",
    domain = "subscription-managed-metadata.oto.tools",
    contextPath = "/v1",
    version = "0.0.1",
    debugFlow = false,
    capture = false,
    exportReporting = false,
    groups = Seq.empty,
    state = ApiStaging,
    blueprint = ApiBlueprint.REST,
    testing = ApiTesting(),
    plans = Seq(apikeyPlan)
  )

  private val template: JsObject =
    otoroshiApiCall("GET", s"$subscriptionsPath/_template").futureValue._1.as[JsObject]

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

  val (created, status) = otoroshiApiCall(
    "POST",
    subscriptionsPath,
    Some(
      template ++ Json.obj(
        "id"                -> s"api-subscription_${IdGenerator.uuid}",
        "api_ref"           -> api.id,
        "plan_ref"          -> apikeyPlan.id,
        "subscription_kind" -> "apikey",
        "status"            -> "enabled",
        "metadata"          -> Json.obj("first" -> "1"),
        "tags"              -> Json.arr("first-tag")
      )
    )
  ).futureValue
  status mustBe 201
  val id = created.select("id").asString

  // something written on the key by other means than the subscription
  val minted = apikeyOf(id)
  env.datastores.apiKeyDataStore.set(minted.copy(metadata = minted.metadata + ("by-hand" -> "kept"), tags = minted.tags :+ "by-hand-tag")).futureValue

  // gained after the key was minted: on the key, and listed as the subscription's
  update(id, Json.obj("metadata" -> Json.obj("first" -> "1", "later" -> "2"), "tags" -> Json.arr("first-tag", "later-tag")))
  val gained = apikeyOf(id)
  gained.metadata.get("later") mustBe Some("2")
  gained.tags must contain("later-tag")
  gained.metadata.get(ApiSubscription.SUBSCRIPTION_METADATA_KEY).map(_.split(" \\| ").toSet) mustBe Some(Set("first", "later"))
  gained.metadata.get(ApiSubscription.SUBSCRIPTION_TAGS_KEY).map(_.split(" \\| ").toSet) mustBe Some(Set("first-tag", "later-tag"))

  // lost by the subscription: lost by the key, the rest stays
  update(id, Json.obj("metadata" -> Json.obj("first" -> "1"), "tags" -> Json.arr("first-tag")))
  val lost = apikeyOf(id)
  lost.metadata.get("later") mustBe None
  lost.tags must not contain "later-tag"
  lost.metadata.get("first") mustBe Some("1")
  lost.tags must contain("first-tag")
  lost.metadata.get("by-hand") mustBe Some("kept")
  lost.tags must contain("by-hand-tag")
  lost.clientId mustBe minted.clientId

  otoroshiApiCall("DELETE", s"$subscriptionsPath/$id").futureValue
  otoroshiApiCall("DELETE", s"/api/apikeys/${minted.clientId}").futureValue
  otoroshiApiCall("DELETE", s"$apisPath/${api.id}").futureValue
}
