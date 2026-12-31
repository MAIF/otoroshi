package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import java.time.Instant
import scala.concurrent.duration.DurationInt
import scala.util.Try

// who subscribes to an api, writes its draft, and what stays of the api keys of a subscription:
// sbt "testOnly functional.ApiSubscriptionsRightsSpec"
class ApiSubscriptionsRightsSpec extends PluginsTestSpecBase {

  private given currentEnv: Env = env

  private val apisPath          = "/apis/apis.otoroshi.io/v1/apis"
  private val subscriptionsPath = "/apis/apis.otoroshi.io/v1/apisubscriptions"
  private val draftsPath        = "/apis/proxy.otoroshi.io/v1/drafts"

  private def user(rights: (String, Seq[String])*): BackOfficeUser = BackOfficeUser(
    randomId = "subscriptions",
    name = "subscriptions",
    email = "subscriptions@otoroshi.io",
    profile = Json.obj(),
    authConfigId = "basic",
    simpleLogin = true,
    tags = Seq.empty,
    metadata = Map.empty,
    rights = UserRights(rights.map { case (tenant, teams) =>
      UserRight(TenantAccess(tenant), teams.map(t => TeamAccess(t)))
    }),
    adminEntityValidators = Map.empty
  )

  // the api is in the team "apis" of the organization "orga"
  private val owner    = user("orga:rw" -> Seq("apis:rw"))
  private val consumer = user("orga:rw" -> Seq("apis:r", "consumers:rw"))
  private val stranger = user("other:rw" -> Seq("*:rw"))
  private val root     = user("*:rw" -> Seq("*:rw"))

  private val apiLocation = EntityLocation(TenantId("orga"), Seq(TeamId("apis")))
  private val consumers   = EntityLocation(TenantId("orga"), Seq(TeamId("consumers")))
  private val others      = EntityLocation(TenantId("other"), Seq(TeamId("others")))

  private def call(as: BackOfficeUser, method: String, path: String, body: Option[JsValue] = None): (Int, JsValue) = {
    val token = JWT
      .create()
      .withClaim("user", Json.stringify(as.toJson))
      .withExpiresAt(Instant.now().plusSeconds(60))
      .sign(Algorithm.HMAC512(env.otoroshiSecret))
    val base  = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"                     -> "otoroshi-api.oto.tools",
        "Content-Type"             -> "application/json",
        "Otoroshi-Tenant"          -> as.rights.rights.head.tenant.value.replace("*", "orga"),
        "Otoroshi-BackOffice-User" -> token
      )
      .withAuth(env.backOfficeApiKey.clientId, env.backOfficeApiKey.clientSecret, WSAuthScheme.BASIC)
      .withMethod(method)
    val resp  = body.fold(base)(b => base.withBody(Json.stringify(b))).execute().futureValue
    (resp.status, Try(resp.json).getOrElse(JsNull))
  }

  private def plan(id: String): ApiPlan = ApiPlan(
    Json.obj(
      "id"                             -> id,
      "name"                           -> id,
      "status"                         -> "published",
      "access_mode_configuration_type" -> "apikey",
      "access_mode_configuration"      -> Json.obj()
    )
  )

  private def api(id: String): Api = Api(
    location = apiLocation,
    id = id,
    name = id,
    description = "",
    domain = s"$id.oto.tools",
    contextPath = "/v1",
    version = "0.0.1",
    debugFlow = false,
    capture = false,
    exportReporting = false,
    groups = Seq.empty,
    state = ApiStaging,
    blueprint = ApiBlueprint.REST,
    testing = ApiTesting(),
    plans = Seq(plan("silver"), plan("gold"))
  )

  private def withApi[A](id: String)(f: => A): A = {
    otoroshiApiCall("POST", apisPath, Some(api(id).json)).futureValue._2 mustBe 201
    await(1.second)
    try f
    finally otoroshiApiCall("DELETE", s"$apisPath/$id").futureValue
  }

  private def subscription(
      id: String,
      api: String,
      status: String,
      location: EntityLocation = consumers,
      plan: String = "silver"
  ): JsObject =
    env.datastores.apiSubscriptionDataStore.template(env).json.as[JsObject] ++ Json.obj(
      "id"        -> id,
      "name"      -> id,
      "api_ref"   -> api,
      "plan_ref"  -> plan,
      "owner_ref" -> "consumer",
      "status"    -> status
    ) ++ location.jsonWithKey

  private def draft(id: String, content: JsObject, location: EntityLocation): JsObject =
    Json.obj("id" -> id, "name" -> id, "description" -> id, "kind" -> id.split("_").head, "content" -> content) ++
    location.jsonWithKey

  private def stored(id: String): ApiSubscription = env.datastores.apiSubscriptionDataStore.findById(id).futureValue.get

  private def keysNaming(subscription: String): Seq[ApiKey] =
    env.datastores.apiKeyDataStore.findAll(force = true).futureValue.filter(_.apiRef.exists(_.subscription == subscription))

  private def keyOf(subscription: String): ApiKey = {
    val keys = keysNaming(subscription)
    keys must have size 1
    keys.head
  }

  "A subscription" should {

    "be enabled by the ones who can write its api" in {
      withApi("api_rights") {
        val id   = "api-subscription_rights"
        val path = s"$subscriptionsPath/$id"
        def write(as: BackOfficeUser, method: String, status: String, location: EntityLocation = consumers, plan: String = "silver") =
          call(as, method, if (method == "POST") subscriptionsPath else path, subscription(id, "api_rights", status, location, plan).some)._1

        // somebody who cannot read the api, whatever the status
        write(stranger, "POST", "enabled", others) mustBe 400
        write(stranger, "POST", "pending", others) mustBe 400
        call(stranger, "POST", path, subscription(id, "api_rights", "enabled", others).some)._1 mustBe 400
        keysNaming(id) mustBe empty

        // a consumer who can read it subscribes, and does not enable the subscription
        write(consumer, "POST", "enabled") mustBe 400
        keysNaming(id) mustBe empty
        write(consumer, "POST", "pending") mustBe 201
        keyOf(id).enabled mustBe false
        write(consumer, "PUT", "enabled") mustBe 400
        call(consumer, "PATCH", path, Json.arr(Json.obj("op" -> "replace", "path" -> "/status", "value" -> "enabled")).some)._1 mustBe 400
        keyOf(id).enabled mustBe false

        // the owner of the api does
        call(owner, "POST", s"$apisPath/api_rights/subscriptions/$id/confirm", Json.obj().some)._1 mustBe 204
        keyOf(id).enabled mustBe true

        // the consumer still updates the subscription, that stays enabled, and does not change its plan alone
        call(consumer, "PUT", path, (stored(id).json.as[JsObject] ++ Json.obj("name" -> "renamed")).some)._1 mustBe 200
        keyOf(id).enabled mustBe true
        write(consumer, "PUT", "enabled", plan = "gold") mustBe 400
        stored(id).planRef mustBe "silver"
        write(consumer, "PUT", "pending", plan = "gold") mustBe 200
        keyOf(id).enabled mustBe false
        call(consumer, "DELETE", path)._1 mustBe 200
        keysNaming(id) mustBe empty

        // a super admin does everything
        write(root, "POST", "enabled") mustBe 201
        keyOf(id).enabled mustBe true
        call(root, "DELETE", path)._1 mustBe 200
      }
    }

    "keep its api keys when an update leaves them out" in {
      withApi("api_kept") {
        val id     = "api-subscription_kept"
        val path   = s"$subscriptionsPath/$id"
        val body   = subscription(id, "api_kept", "enabled")
        otoroshiApiCall("POST", subscriptionsPath, body.some).futureValue._2 mustBe 201
        val key    = keyOf(id)
        val listed = Seq(Json.obj("apikey" -> key.clientId))
        stored(id).tokenRefs mustBe listed
        otoroshiApiCall("PUT", path, body.some).futureValue._2 mustBe 200
        stored(id).tokenRefs mustBe listed
        otoroshiApiCall("PUT", path, (body ++ Json.obj("token_refs" -> Json.arr())).some).futureValue._2 mustBe 200
        stored(id).tokenRefs mustBe listed
        // the key follows the subscription
        otoroshiApiCall("PUT", path, (body ++ Json.obj("status" -> "disabled")).some).futureValue._2 mustBe 200
        keyOf(id).enabled mustBe false
        // a key that does not exist any more is not kept
        env.datastores.apiKeyDataStore.delete(key.clientId).futureValue
        otoroshiApiCall("PUT", path, body.some).futureValue._2 mustBe 200
        stored(id).tokenRefs mustBe empty
        otoroshiApiCall("DELETE", path).futureValue._2 mustBe 200
      }
    }

    "take with it the api keys it does not list any more" in {
      withApi("api_lost") {
        val id  = "api-subscription_lost"
        otoroshiApiCall("POST", subscriptionsPath, subscription(id, "api_lost", "enabled").some).futureValue._2 mustBe 201
        val key = keyOf(id)
        env.datastores.apiSubscriptionDataStore.set(stored(id).copy(tokenRefs = Seq.empty)).futureValue mustBe true
        await(3.seconds)
        otoroshiApiCall("DELETE", s"$subscriptionsPath/$id").futureValue._2 mustBe 200
        env.datastores.apiKeyDataStore.findById(key.clientId).futureValue mustBe None
      }
    }
  }

  "A draft" should {

    "be written by the ones who can write the live api" in {
      withApi("api_live") {
        val content = api("api_live").json.as[JsObject]
        call(stranger, "POST", draftsPath, draft("api_live", content, others).some)._1 mustBe 400
        call(stranger, "POST", s"$draftsPath/api_live", draft("api_live", content, others).some)._1 mustBe 400
        env.datastores.draftsDataStore.findById("api_live").futureValue mustBe None
        call(owner, "POST", draftsPath, draft("api_live", content, apiLocation).some)._1 mustBe 201
        call(owner, "PUT", s"$draftsPath/api_live", draft("api_live", content, apiLocation).some)._1 mustBe 200
        otoroshiApiCall("DELETE", s"$draftsPath/api_live").futureValue
        // the draft of an api that is not there yet
        call(stranger, "POST", draftsPath, draft("api_later", content ++ Json.obj("id" -> "api_later"), others).some)._1 mustBe 201
        otoroshiApiCall("DELETE", s"$draftsPath/api_later").futureValue
      }
    }

    "not subscribe to another api than the one it names" in {
      withApi("api_target") {
        val id = "api-subscription_target"
        def subscribe(as: BackOfficeUser, api: String, status: String, location: EntityLocation, content: String = id): Int =
          call(as, "POST", draftsPath, draft(id, subscription(content, api, status, location), location).some)._1

        subscribe(stranger, "api_target", "enabled", others) mustBe 400
        subscribe(stranger, "api_target", "pending", others) mustBe 400

        // the draft of an api of the author, whose content is the one of the api of somebody else
        call(stranger, "POST", draftsPath, draft("api_mine", api("api_target").json.as[JsObject], others).some)._1 mustBe 201
        await(3.seconds)
        subscribe(stranger, "api_mine", "enabled", others, "api-subscription_other") mustBe 400
        subscribe(stranger, "api_mine", "enabled", others) mustBe 201
        val key = keyOf(id)
        key.authorizedEntities mustBe Seq(ApiIdentifier("api_mine"))
        key.apiRef.map(_.api) mustBe Some("api_mine")

        otoroshiApiCall("DELETE", s"$draftsPath/$id").futureValue
        otoroshiApiCall("DELETE", s"$draftsPath/api_mine").futureValue
        env.datastores.apiKeyDataStore.delete(key.clientId).futureValue
      }
    }
  }
}
