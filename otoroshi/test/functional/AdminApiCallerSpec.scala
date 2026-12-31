package functional

import com.auth0.jwt.JWT
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.utils.infotoken.{AddFieldsSettings, InfoTokenHelper}
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*

import scala.concurrent.duration.*

// who calls the admin api, and what an info token says of its caller: sbt "testOnly functional.AdminApiCallerSpec"
class AdminApiCallerSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val adminClientId = "admin-api-apikey-id"

  // an apikey of the admin api that only reads one organization
  private def limited(name: String = "limited", metadata: Map[String, String] = Map.empty): ApiKey = {
    val rights = """[{"tenant":"other:r","teams":["*:r"]}]"""
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = name,
      authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
      metadata = Map(ApiKey.accessRightsMetadataKey -> rights) ++ metadata
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  // 200 for the super admins only
  private def globalConfig(host: String, headers: (String, String)*): Int = ws
    .url(s"http://127.0.0.1:$port/api/globalconfig")
    .withHttpHeaders((("Host" -> host) +: headers)*)
    .get()
    .futureValue
    .status

  private def through(apikey: ApiKey): Int = globalConfig(
    env.adminApiExposedHost,
    "Otoroshi-Client-Id"     -> apikey.clientId,
    "Otoroshi-Client-Secret" -> apikey.clientSecret
  )

  private def token(
      version: SecComInfoTokenVersion,
      apikey: Option[ApiKey],
      addFields: Map[String, String] = Map.empty,
      metadata: JsObject = Json.obj()
  ): String = {
    given otoroshi.env.Env = env
    val claim = InfoTokenHelper.generateInfoToken(
      "a route",
      version,
      30.seconds,
      apikey,
      None,
      None,
      addFields = Some(AddFieldsSettings(addFields))
    )
    claim.copy(metadata = claim.metadata ++ metadata).serialize(HSAlgoSettings(512, env.sharedKey))
  }

  private def direct(token: String): Int = globalConfig(env.adminApiHost, env.Headers.OtoroshiClaim -> token)

  private def payload(token: String): JsObject =
    Json.parse(java.util.Base64.getUrlDecoder.decode(JWT.decode(token).getPayload)).as[JsObject]

  private val versions = Seq(SecComInfoTokenVersion.Legacy, SecComInfoTokenVersion.Latest)

  "the admin api" should {
    "know the apikey that calls it" in {
      otoroshiApiCall("GET", "/api/globalconfig").futureValue._2 mustBe 200
      val apikey = limited()
      through(apikey) must not be 200
      val admin  = env.datastores.apiKeyDataStore
        .findById(adminClientId)(using env.otoroshiExecutionContext, env)
        .futureValue
      versions.foreach { version =>
        withClue(s"${version.version}: ") {
          direct(token(version, admin)) mustBe 200
          direct(token(version, Some(apikey))) must not be 200
        }
      }
    }
    "know an apikey whatever its name and its metadata" in {
      val sub     = s"apikey:$adminClientId"
      val apikeys = Seq(
        limited(metadata = Map("sub" -> sub)),
        limited(name = sub),
        limited(metadata = Map("otoroshi_caller" -> sub, "apikey" -> adminClientId, "access_type" -> "apikey"))
      )
      apikeys.foreach { apikey =>
        through(apikey) must not be 200
        versions.foreach(version => direct(token(version, Some(apikey))) must not be 200)
      }
    }
    "know its caller whatever the fields added to the token" in {
      val named  = Json.obj("clientId" -> adminClientId)
      val fields = Json.obj("sub" -> s"apikey:$adminClientId", "access_type" -> "apikey", "apikey" -> named)
      versions.foreach { version =>
        direct(token(version, None, addFields = Map("sub" -> s"apikey:$adminClientId"))) mustBe 401
        direct(token(version, None, metadata = fields)) mustBe 401
        direct(token(version, None, metadata = fields ++ Json.obj("otoroshi_caller" -> adminClientId))) mustBe 401
        direct(token(version, Some(limited()), metadata = fields ++ Json.obj("otoroshi_caller" -> JsNull))) must not be 200
      }
    }
  }

  "an info token" should {
    "only carry the signed caller for the apikeys of the admin api" in {
      val apikey = limited().copy(authorizedEntities = Seq(RouteIdentifier("a-route")))
      versions.foreach { version =>
        payload(token(version, Some(apikey))).keys must not contain "otoroshi_caller"
        payload(token(version, None)).keys must not contain "otoroshi_caller"
        payload(token(version, Some(limited()))).keys must contain("otoroshi_caller")
      }
    }
    "not have its own claims replaced by the metadata of an apikey" in {
      val apikey = ApiKey(
        clientId = "a-consumer",
        clientSecret = "secret",
        clientName = "a consumer",
        authorizedEntities = Seq(RouteIdentifier("a-route")),
        metadata = Map("sub" -> "pa:someone", "exp" -> "1", "name" -> "someone", "user_id" -> "someone", "plan" -> "gold")
      )
      val claims = payload(token(SecComInfoTokenVersion.Legacy, Some(apikey)))
      claims.selectAsString("sub") mustBe "apikey:a-consumer"
      claims.selectAsString("name") mustBe "a consumer"
      claims.selectAsString("user_id") mustBe "a-consumer"
      (claims \ "exp").asOpt[Long].exists(_ > 1L) mustBe true
      // the other ones are still there, and all of them in their own claim
      claims.selectAsString("plan") mustBe "gold"
      Json.parse(claims.selectAsString("metadata")).selectAsString("sub") mustBe "pa:someone"
    }
    "still carry the fields a route adds" in {
      val claims = payload(token(SecComInfoTokenVersion.Latest, None, addFields = Map("sub" -> "me", "foo" -> "bar")))
      claims.selectAsString("sub") mustBe "me"
      claims.selectAsString("foo") mustBe "bar"
    }
  }
}
