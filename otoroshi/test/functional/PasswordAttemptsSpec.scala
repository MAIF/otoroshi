package functional

import otoroshi.auth.*
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{AuthModule as NgAuthModule, NgAuthModuleConfig}
import otoroshi.utils.PasswordAttempts
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.given
import play.api.libs.ws.WSBodyWritables.*
import play.api.mvc.RequestHeader
import play.api.mvc.request.RemoteConnection
import play.api.test.FakeRequest

import java.util.Base64
import scala.concurrent.duration.DurationInt
import scala.concurrent.Future

// what is counted as a failed password check, and under what: sbt "testOnly functional.PasswordAttemptsSpec"
class PasswordAttemptsSpec extends PluginsTestSpecBase {

  private given currentEnv: Env = env

  private val privateApps = "privateapps.oto.tools"
  private val email       = "user@oto.tools"

  private def module(id: String, prompt: Boolean = false, webauthn: Boolean = false): BasicAuthModuleConfig =
    BasicAuthModuleConfig(
      id = id,
      name = id,
      desc = id,
      users = Seq(
        BasicAuthUser(
          name = id,
          password = "$2a$10$RtYWagxgvorxpxNIYTi4Be2tU.n8294eHpwle1ad0Tmh7.NiVXOEq",
          email = email,
          tags = Seq.empty,
          rights = UserRights.superAdmin,
          adminEntityValidators = Map.empty
        )
      ),
      clientSideSessionEnabled = false,
      basicAuth = prompt,
      webauthn = webauthn,
      tags = Seq.empty,
      metadata = Map.empty,
      sessionCookieValues = SessionCookieValues(true),
      location = EntityLocation(TenantId("default"), Seq(TeamId("default")))
    )

  private def withRoute[A](module: AuthModuleConfig)(f: NgRoute => A): A = {
    createAuthModule(module).futureValue
    val base  = NgFakeRoute.route(module.id)
    val route = base.copy(
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"${module.id}.oto.tools"))),
      plugins = NgPlugins(
        Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[NgAuthModule],
            config = NgPluginInstanceConfig(NgAuthModuleConfig(module = Some(module.id)).json.as[JsObject])
          )
        )
      )
    )
    createOtoroshiRoute(route).futureValue._2 mustBe 201
    await(2.seconds)
    try f(route)
    finally {
      deleteOtoroshiRoute(route).futureValue
      deleteAuthModule(module).futureValue
    }
  }

  private def prompt(host: String, path: String, password: String): Int = ws
    .url(s"http://127.0.0.1:$port$path")
    .withFollowRedirects(false)
    .withHttpHeaders(
      "Host"          -> host,
      "Authorization" -> s"Basic ${Base64.getEncoder.encodeToString(s"$email:$password".getBytes)}"
    )
    .get()
    .futureValue
    .status

  private def post(host: String, path: String, body: JsValue, headers: (String, String)*): (Int, String) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withFollowRedirects(false)
      .withHttpHeaders((headers ++ Seq("Host" -> host, "Content-Type" -> "application/json"))*)
      .post(Json.stringify(body))
      .futureValue
    (resp.status, resp.body[String])
  }

  "The basic prompt of an auth. module" should {

    "be limited on a route, with the form" in {
      withRoute(module("attempts-prompt", prompt = true)) { route =>
        val login = s"/privateapps/generic/login?desc=${route.id}"
        prompt(privateApps, login, "password") mustBe 303
        (1 to 10).foreach(_ => prompt(privateApps, login, "wrong") mustBe 403)
        prompt(privateApps, login, "wrong") mustBe 429
        prompt(privateApps, login, "password") mustBe 429
        val form = ws
          .url(
            s"http://127.0.0.1:$port/privateapps/generic/callback?route=true&desc=${route.id}&hash=${env.sign(s"attempts-prompt:::${route.id}")}"
          )
          .withFollowRedirects(false)
          .withHttpHeaders("Host" -> privateApps)
          .post(Map("username" -> email, "password" -> "password", "token" -> "token"))
          .futureValue
        form.body[String] must include(PasswordAttempts.tooManyFailuresReason.display)
      }
    }

    "be limited on the backoffice" in {
      val auth   = module("attempts-backoffice", prompt = true)
      createAuthModule(auth).futureValue
      val config = env.datastores.globalConfigDataStore.latest()
      env.datastores.globalConfigDataStore.set(config.copy(backOfficeAuthRef = Some(auth.id))).futureValue
      await(3.seconds)
      try {
        val login = "/backoffice/auth0/login"
        prompt(env.backOfficeHost, login, "password") mustBe 303
        (1 to 10).foreach(_ => prompt(env.backOfficeHost, login, "wrong") mustBe 403)
        prompt(env.backOfficeHost, login, "password") mustBe 429
      } finally {
        env.datastores.globalConfigDataStore.set(config).futureValue
        deleteAuthModule(auth).futureValue
      }
    }
  }

  "A webauthn login" should {

    "count the user whose password is checked" in {
      withRoute(module("attempts-webauthn", webauthn = true)) { route =>
        val callback =
          s"/privateapps/generic/callback?route=true&desc=${route.id}&hash=${env.sign(s"attempts-webauthn:::${route.id}")}"
        def finish(password: String, other: String): String = post(
          privateApps,
          callback,
          Json.obj("username" -> other, "otoroshi" -> Json.obj("username" -> email, "password" -> password)),
          "WebAuthn-Login-Step" -> "finish"
        )._2
        (1 to 10).foreach(n => finish("wrong", s"other-$n") must not include PasswordAttempts.tooManyFailuresReason.display)
        finish("password", "other") must include(PasswordAttempts.tooManyFailuresReason.display)
        def start(password: String, other: String): String = post(
          privateApps,
          callback,
          Json.obj(
            "username" -> email,
            "password" -> password,
            "origin"   -> "http://privateapps.oto.tools",
            "otoroshi" -> Json.obj("username" -> other)
          ),
          "WebAuthn-Login-Step" -> "start"
        )._2
        start("password", "other") must include(PasswordAttempts.tooManyFailuresReason.display)
      }
    }
  }

  "The profile page" should {

    "be limited" in {
      val auth    = module("attempts-profile", webauthn = true)
      createAuthModule(auth).futureValue
      await(2.seconds)
      val session = (otoroshiApiCall("POST", s"/api/privateapps/sessions/${auth.id}/$email").futureValue._1 \ "sessionId").as[String]
      def update(password: String): Int = post(
        privateApps,
        s"/privateapps/profile?session=$session",
        Json.obj("name" -> "user", "password" -> password)
      )._1
      update("password") mustBe 200
      (1 to 10).foreach(_ => update("wrong") mustBe 400)
      update("password") mustBe 429
      deleteAuthModule(auth).futureValue
    }
  }

  "The failures" should {

    def from(address: String, connection: String = "172.16.0.1"): RequestHeader = FakeRequest("GET", "/")
      .withHeaders("X-Forwarded-For" -> address)
      .withConnection(RemoteConnection(connection, false, None))

    def check(scope: String, user: String, request: RequestHeader, good: Boolean = false): String =
      PasswordAttempts
        .guard[String](scope, user, request)("blocked")(_ == "bad")(Future.successful(if (good) "good" else "bad"))
        .futureValue

    "count for a user, however the name is written" in {
      Seq("John Doe", "john doe", "JOHN DOE", " john doe ", "john  doe", "John Doe", "john doe", "john doe", "John doe", "john Doe")
        .foreach(user => check("attempts-name", user, from("10.0.0.1")) mustBe "bad")
      check("attempts-name", "john doe", from("10.0.0.1"), good = true) mustBe "blocked"
      check("attempts-name", "johndoe", from("10.0.0.1"), good = true) mustBe "good"
      check("attempts-name", "john doe", from("10.0.0.2"), good = true) mustBe "good"
    }

    "count for the connection when the caller can choose the address" in {
      (1 to 50).foreach(n => check("attempts-connection", "john", from(s"10.0.1.$n")) mustBe "bad")
      check("attempts-connection", "john", from("10.0.2.1"), good = true) mustBe "blocked"
      check("attempts-connection", "jane", from("10.0.2.1"), good = true) mustBe "good"
      check("attempts-connection", "john", from("10.0.2.1", "172.16.0.2"), good = true) mustBe "good"
    }

    "still count for the connection after a good password" in {
      (1 to 49).foreach(n => check("attempts-success", "john", from(s"10.0.3.$n")) mustBe "bad")
      check("attempts-success", "john", from("10.0.4.1"), good = true) mustBe "good"
      check("attempts-success", "john", from("10.0.4.2")) mustBe "bad"
      check("attempts-success", "john", from("10.0.4.1"), good = true) mustBe "blocked"
    }

    "only count for the address behind a trusted proxy" in {
      val config = env.datastores.globalConfigDataStore.latest()
      env.datastores.globalConfigDataStore.set(config.copy(trustedProxies = Seq("172.16.0.1"))).futureValue
      await(3.seconds)
      try {
        (1 to 60).foreach(n => check("attempts-proxy", "john", from(s"10.0.5.$n")) mustBe "bad")
        check("attempts-proxy", "john", from("10.0.6.1"), good = true) mustBe "good"
      } finally {
        env.datastores.globalConfigDataStore.set(config).futureValue
      }
    }
  }
}
