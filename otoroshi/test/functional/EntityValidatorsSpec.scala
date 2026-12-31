package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import otoroshi.auth.{BasicAuthModuleConfig, BasicAuthUser, SessionCookieValues}
import otoroshi.models.*
import otoroshi.utils.{JsonPathValidator, JsonValidator}
import play.api.libs.json.*
import play.api.libs.ws.{WSAuthScheme, writeableOf_String}

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.util.Try

// the entity validators of the admins and the apikeys that write entities for them:
// sbt "testOnly functional.EntityValidatorsSpec"
class EntityValidatorsSpec extends PluginsTestSpecBase {

  private val described: Map[String, Seq[JsonValidator]] = Map(
    "backend" -> Seq(JsonPathValidator("$.description", JsString("described"), Some("a description is needed")))
  )

  private def user(validators: Map[String, Seq[JsonValidator]], rights: UserRights = UserRights.superAdmin): BackOfficeUser =
    BackOfficeUser(
      randomId = "validated@oto.tools",
      name = "validated@oto.tools",
      email = "validated@oto.tools",
      profile = Json.obj(),
      authConfigId = "validators-module",
      simpleLogin = false,
      tags = Seq.empty,
      metadata = Map.empty,
      rights = rights,
      adminEntityValidators = validators
    )

  private def call(
      method: String,
      path: String,
      payload: Option[JsValue],
      auth: (String, String),
      headers: (String, String)*
  ): (JsValue, Int) = {
    val base     = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        (Seq("Host" -> "otoroshi-api.oto.tools", "Accept" -> "application/json", "Otoroshi-Tenant" -> "default") ++ headers)*
      )
      .withAuth(auth._1, auth._2, WSAuthScheme.BASIC)
      .withMethod(method)
    val response = payload
      .fold(base)(p => base.addHttpHeaders("Content-Type" -> "application/json").withBody(Json.stringify(p)))
      .execute()
      .futureValue
    (Try(response.json).getOrElse(JsNull), response.status)
  }

  private def callAs(user: BackOfficeUser)(method: String, path: String, payload: Option[JsValue] = None): (JsValue, Int) =
    call(
      method,
      path,
      payload,
      ("admin-api-apikey-id", "admin-api-apikey-secret"),
      "Otoroshi-Admin-Profile"   -> Base64.getUrlEncoder.encodeToString("{}".getBytes(StandardCharsets.UTF_8)),
      "Otoroshi-BackOffice-User" -> JWT
        .create()
        .withClaim("user", Json.stringify(user.toJson))
        .withExpiresAt(java.time.Instant.now().plusSeconds(30L))
        .sign(Algorithm.HMAC512(env.otoroshiSecret))
    )

  private val apikeys  = "/apis/apim.otoroshi.io/v1/apikeys"
  private val backends = "/apis/proxy.otoroshi.io/v1/backends"

  private def apikey(id: String, entities: String*): JsObject = Json.obj(
    "clientId"           -> id,
    "clientSecret"       -> s"$id-secret",
    "clientName"         -> id,
    "authorizedEntities" -> entities,
    "_loc"               -> Json.obj("tenant" -> "default", "teams" -> Json.arr("default"))
  )

  private def backend(id: String, description: String): JsObject =
    otoroshiApiCall("GET", s"$backends/_template").futureValue._1.as[JsObject] ++
      Json.obj("id" -> id, "description" -> description)

  "The entity validators of a user" should {

    "keep the user from writing an apikey they would not apply to" in {
      val admin    = callAs(user(described))
      val consumer = apikey("validators-consumer", "group_default")
      admin("POST", apikeys, Some(consumer))._2 mustBe 201
      val refused  = Seq(400, 403)
      Seq("group_admin-api-group", s"route_${env.backOfficeDescriptor.id}").zipWithIndex.foreach { case (entity, idx) =>
        val key = apikey(s"validators-admin-$idx", entity)
        withClue(s"$entity ") {
          Seq(apikeys, "/api/apikeys").foreach { path =>
            val (body, status) = admin("POST", path, Some(key))
            withClue(s"$path ${Json.stringify(body)} ")(refused must contain(status))
            otoroshiApiCall("GET", s"/api/apikeys/validators-admin-$idx").futureValue._2 mustBe 404
          }
          val widened = consumer ++ Json.obj("authorizedEntities" -> Json.arr("group_default", entity))
          Seq(s"$apikeys/validators-consumer", "/api/apikeys/validators-consumer").foreach { path =>
            withClue(s"PUT $path ")(refused must contain(admin("PUT", path, Some(widened))._2))
            val patch = Json.arr(Json.obj("op" -> "add", "path" -> "/authorizedEntities/-", "value" -> entity))
            withClue(s"PATCH $path ")(refused must contain(admin("PATCH", path, Some(patch))._2))
          }
          otoroshiApiCall("GET", "/api/apikeys/validators-consumer").futureValue._1
            .\("authorizedEntities")
            .as[Seq[String]] mustBe Seq("group_default")
        }
      }
      // without validators, nothing changes
      callAs(user(Map.empty))("POST", apikeys, Some(apikey("validators-admin-free", "group_admin-api-group")))._2 mustBe 201
      callAs(user(Map("backend" -> Seq.empty)))(
        "POST",
        apikeys,
        Some(apikey("validators-admin-empty", "group_admin-api-group"))
      )._2 mustBe 201
    }

    "apply to the apikeys written from a group, a route or a template" in {
      val described = Map("apikey" -> Seq(JsonPathValidator("$.description", JsString("described"), Some("a description is needed"))))
      val admin     = callAs(user(described))
      def key(id: String): JsObject      = apikey(id, "group_default")
      def exists(id: String): Boolean    = otoroshiApiCall("GET", s"/api/apikeys/$id").futureValue._2 == 200
      def describe(id: String): JsValue  = otoroshiApiCall("GET", s"/api/apikeys/$id").futureValue._1.\("description").as[JsValue]
      val ok                             = Json.obj("description" -> "described")
      val route                          = env.backOfficeDescriptor.id
      Seq("/api/groups/default/apikeys", "/api/apikeys/_template").zipWithIndex.foreach { case (path, idx) =>
        withClue(s"POST $path ") {
          val id = s"validators-written-$idx"
          admin("POST", path, Some(key(id)))._2 mustBe 400
          exists(id) mustBe false
          admin("POST", path, Some(key(id) ++ ok))._2 mustBe 201
          exists(id) mustBe true
          // and never one that gives access to the admin api
          admin("POST", path, Some(apikey(s"$id-admin", "group_default", "group_admin-api-group") ++ ok))._2 mustBe 400
          exists(s"$id-admin") mustBe false
        }
      }
      // the entity a route or a group adds to the apikey is seen by the validators
      Seq(s"/api/routes/$route/apikeys", "/api/groups/admin-api-group/apikeys").foreach { path =>
        withClue(s"POST $path ") {
          val (_, status) = admin("POST", path, Some((key("validators-written-in") - "authorizedEntities") ++ ok))
          Seq(400, 403, 404) must contain(status)
          exists("validators-written-in") mustBe false
        }
      }
      val path = "/api/groups/default/apikeys/validators-written-0"
      admin("PUT", path, Some(key("validators-written-0") ++ Json.obj("description" -> "other")))._2 mustBe 400
      admin("PATCH", path, Some(Json.arr(Json.obj("op" -> "replace", "path" -> "/description", "value" -> "other"))))._2 mustBe 400
      admin("PATCH", path, Some(Json.obj("description" -> "other")))._2 mustBe 400
      describe("validators-written-0") mustBe JsString("described")
      admin("PUT", path, Some(key("validators-written-0") ++ ok ++ Json.obj("clientName" -> "put")))._2 mustBe 200
      admin("PATCH", path, Some(Json.arr(Json.obj("op" -> "replace", "path" -> "/clientName", "value" -> "patched"))))._2 mustBe 200
      describe("validators-written-0") mustBe JsString("described")
    }

    "apply to every kind of entity written from a template" in {
      val kinds = Seq(
        "groups"       -> "service-group",
        "apikeys"      -> "apikey",
        "tenants"      -> "organization",
        "teams"        -> "team",
        "certificates" -> "certificate",
        "globalconfig" -> "global-config",
        "verifiers"    -> "jwt-verifier",
        "auths"        -> "auth-module",
        "scripts"      -> "script",
        "tcp/services" -> "tcp-service"
      )
      kinds.foreach { case (path, singularName) =>
        withClue(s"$path ") {
          val refusing       = Map(singularName -> Seq(JsonPathValidator("$.never", JsString("there"), Some("never there"))))
          val (body, status) = callAs(user(refusing))("POST", s"/api/$path/_template", Some(Json.obj()))
          status mustBe 400
          Json.stringify(body) must include("never there")
        }
      }
      // the ones that are not concerned are written, and read back
      val (group, status) = callAs(user(described))("POST", "/api/groups/_template", Some(Json.obj("name" -> "validators-group")))
      status mustBe 201
      val id              = (group \ "id").as[String]
      otoroshiApiCall("GET", s"/api/groups/$id").futureValue._1.\("name").as[String] mustBe "validators-group"
    }

    "come with the audit events of the ordinary writes for the entities written from a template" in {
      def actions(id: String): Seq[String] = env.datastores.auditDataStore
        .findAllRaw(0, 100000)
        .futureValue
        .flatMap(bytes => Json.parse(bytes.utf8String).asOpt[JsObject])
        .filter(e => (e \ "metadata" \ "id").asOpt[String].orElse((e \ "metadata" \ "clientId").asOpt[String]).contains(id))
        .flatMap(e => (e \ "action").asOpt[String])
      // the audit events are pushed to the store asynchronously
      def wrote(id: String, action: String): Unit = {
        val deadline = System.currentTimeMillis() + 10000L
        while (!actions(id).contains(action) && System.currentTimeMillis() < deadline) Thread.sleep(200)
        actions(id) must contain(action)
      }
      val admin = callAs(user(Map.empty))
      val group = Json.obj("id" -> "validators-audited", "name" -> "validators-audited")
      admin("POST", "/api/groups/_template", Some(group))._2 mustBe 201
      wrote("validators-audited", "CREATE_SERVICE_GROUP")
      admin("POST", "/api/groups/_template", Some(group ++ Json.obj("name" -> "again")))._2 mustBe 201
      wrote("validators-audited", "UPDATE_SERVICE_GROUP")
      admin("POST", "/api/apikeys/_template", Some(apikey("validators-audited-key", "group_default")))._2 mustBe 201
      wrote("validators-audited-key", "CREATE_APIKEY")
    }

    "apply to what the personal apikey of the user writes" in {
      val module = BasicAuthModuleConfig(
        id = "validators-module",
        name = "validators-module",
        desc = "",
        users = Seq(
          BasicAuthUser(
            name = "validated",
            password = "unused",
            email = "Validated@oto.tools",
            tags = Seq.empty,
            rights = UserRights.superAdmin,
            adminEntityValidators = described
          )
        ),
        clientSideSessionEnabled = false,
        userValidators = Seq.empty,
        remoteValidators = Seq.empty,
        tags = Seq.empty,
        metadata = Map.empty,
        sessionCookieValues = SessionCookieValues(httpOnly = true, secure = false),
        location = EntityLocation(),
        allowedUsers = Seq.empty,
        deniedUsers = Seq.empty
      )
      createAuthModule(module).futureValue
      val policy = Json.obj(
        "name"            -> "validated@oto.tools",
        "email"           -> "validated@oto.tools",
        "mode"            -> "replace",
        "auth_module_ref" -> module.id,
        "rights"          -> UserRights.superAdmin.json
      )
      otoroshiApiCall("POST", "/apis/security.otoroshi.io/v1/user-rights-policies", Some(policy)).futureValue._2 mustBe 201
      val key    = PersonalAdminApikey
        .create(PersonalAdminApikeyOwner.AuthModuleUser("validated@oto.tools", module.id), EntityLocation())(using env, env.otoroshiExecutionContext)
        .futureValue
      await(scala.concurrent.duration.DurationInt(2).seconds)
      def write(json: JsObject): Int = call("POST", backends, Some(json), (key.clientId, key.clientSecret))._2
      Seq(400, 403) must contain(write(backend("validators-backend-1", "nothing")))
      otoroshiApiCall("GET", s"$backends/validators-backend-1").futureValue._2 mustBe 404
      write(backend("validators-backend-2", "described")) mustBe 201
    }
  }
}
