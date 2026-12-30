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
