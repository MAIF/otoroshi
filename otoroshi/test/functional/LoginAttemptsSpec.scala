package functional

import otoroshi.auth.*
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.{AuthModule as NgAuthModule, NgAuthModuleConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.given
import play.api.mvc.request.RemoteConnection
import play.api.mvc.{AnyContentAsFormUrlEncoded, Cookie, RequestHeader}
import play.api.test.FakeRequest

import java.net.{URI, URLDecoder}
import java.util.Base64
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.DurationInt
import scala.util.Try

// a login ends in the browser, the module and the place it began in: sbt "testOnly functional.LoginAttemptsSpec"
class LoginAttemptsSpec extends PluginsTestSpecBase {

  private val location = EntityLocation(TenantId("default"), Seq(TeamId("default")))

  private case class Answer(status: Int, location: String, body: String)

  // keeps the cookies otoroshi sets
  private class Browser {
    val cookies: mutable.Map[String, String] = mutable.LinkedHashMap.empty
    def logins: Seq[String]                  = cookies.keys.filter(LoginAttempt.isCookie).toSeq

    def get(url: String, headers: (String, String)*): Answer = {
      val uri  = new URI(url)
      val path = uri.getRawPath + Option(uri.getRawQuery).map(q => s"?$q").getOrElse("")
      val resp = ws
        .url(s"http://127.0.0.1:$port$path")
        .withFollowRedirects(false)
        .withHttpHeaders(
          (headers ++ Seq(
            "Host"   -> s"${uri.getHost}:$port",
            "Cookie" -> cookies.map { case (name, value) => s"$name=$value" }.mkString("; ")
          )).filter(_._2.nonEmpty)*
        )
        .get()
        .futureValue
      resp.headers.collect { case (name, values) if name.equalsIgnoreCase("set-cookie") => values }.flatten.foreach { line =>
        val Array(name, value) = line.takeWhile(_ != ';').split("=", 2)
        if (value.isEmpty || line.contains("Max-Age=0") || line.contains("Max-Age=-")) cookies.remove(name)
        else cookies.put(name, value)
      }
      Answer(resp.status, resp.header("Location").getOrElse(""), resp.body[String])
    }
  }

  private def params(url: String): Map[String, String] = url
    .drop(url.indexOf('?') + 1)
    .split("&")
    .filter(_.contains("="))
    .map(_.split("=", 2))
    .map(p => (p(0), URLDecoder.decode(p(1), "UTF-8")))
    .toMap

  private def oauth(id: String, idp: Int, callback: String, sealedState: Boolean = false): GenericOauth2ModuleConfig =
    GenericOauth2ModuleConfig(
      id = id,
      name = id,
      desc = id,
      clientSideSessionEnabled = false,
      sessionCookieValues = SessionCookieValues(true),
      tags = Seq.empty,
      metadata = Map.empty,
      location = location,
      clientId = "client",
      clientSecret = "secret",
      loginUrl = s"http://127.0.0.1:$idp/login",
      tokenUrl = s"http://127.0.0.1:$idp/",
      userInfoUrl = s"http://127.0.0.1:$idp/",
      callbackUrl = callback,
      noWildcardRedirectURI = sealedState
    )

  private def basic(id: String): BasicAuthModuleConfig = BasicAuthModuleConfig(
    id = id,
    name = id,
    desc = id,
    users = Seq(
      BasicAuthUser(
        name = id,
        password = "$2a$10$RtYWagxgvorxpxNIYTi4Be2tU.n8294eHpwle1ad0Tmh7.NiVXOEq",
        email = "user@oto.tools",
        tags = Seq.empty,
        rights = UserRights(Seq.empty),
        adminEntityValidators = Map.empty
      )
    ),
    clientSideSessionEnabled = false,
    basicAuth = true,
    tags = Seq.empty,
    metadata = Map.empty,
    sessionCookieValues = SessionCookieValues(true),
    location = location
  )

  private def withProvider[A](f: Int => A): A = {
    val profile = """{"access_token":"token","name":"bob","sub":"bob","email":"bob@oto.tools"}"""
    val idp     = TargetService.full(None, "/", "application/json", _ => (200, profile, List.empty)).await()
    try f(idp.port)
    finally idp.stop()
  }

  private def withRoute[A](id: String, module: AuthModuleConfig)(f: String => A): A = {
    createAuthModule(module).futureValue
    val base  = NgFakeRoute.route(id)
    val route = base.copy(
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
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
    try f(s"http://$id.oto.tools:$port/")
    finally {
      deleteOtoroshiRoute(route).futureValue
      deleteAuthModule(module).futureValue
    }
  }

  // from the route to the provider: the url the browser is sent to
  private def begin(browser: Browser, url: String): String = {
    val login = browser.get(url)
    login.location must include("/privateapps/generic/login")
    val idp   = browser.get(login.location)
    idp.status mustBe 303
    idp.location
  }

  // what the provider sends the browser back to
  private def callbackOf(url: String, state: Option[String] = None): String = {
    val back = url.substring(url.indexOf("redirect_uri=") + 13).split("&(code_challenge|state)=").head
    val sep  = if (back.contains("?")) "&" else "?"
    s"$back${sep}code=1234" + state.orElse(params(url).get("state")).filter(_.nonEmpty).map(s => s"&state=$s").getOrElse("")
  }

  private val privateAppsCallback = s"http://privateapps.oto.tools/privateapps/generic/callback"

  "The login of a route with an identity provider" should {

    Seq(false, true).foreach { sealedState =>
      s"end in the browser that began it${if (sealedState) ", with an encrypted state" else ""}" in withProvider { idp =>
        val id = s"login-attempts-oauth-$sealedState"
        withRoute(id, oauth(id, idp, privateAppsCallback, sealedState)) { url =>
          val someone = new Browser
          val other   = new Browser
          val back    = callbackOf(begin(someone, url))
          someone.logins.size mustBe 1
          // a browser that began nothing, then one that began another login
          other.get(back).status mustBe 400
          begin(other, url)
          other.get(back).status mustBe 400
          other.logins.size mustBe 1
          val done    = someone.get(back)
          withClue(s"$done ") { done.status mustBe 303 }
          done.location must startWith(s"http://$id.oto.tools:$port/.well-known/otoroshi/login")
          someone.logins mustBe empty
          someone.get(back).status mustBe 400
        }
      }
    }

    "need the state" in withProvider { idp =>
      val id = "login-attempts-state"
      withRoute(id, oauth(id, idp, privateAppsCallback)) { url =>
        val browser = new Browser
        val sent    = begin(browser, url)
        val without = callbackOf(sent).replaceAll("&state=.*", "")
        browser.get(without).status mustBe 400
        browser.get(s"$without&state=other").status mustBe 400
        browser.get(callbackOf(sent)).status mustBe 303
      }
    }

    "go on in several tabs, up to a point" in withProvider { idp =>
      val id = "login-attempts-tabs"
      withRoute(id, oauth(id, idp, privateAppsCallback)) { url =>
        val browser = new Browser
        val sent    = (1 to 8).map(_ => begin(browser, url))
        browser.logins.size mustBe 5
        browser.get(callbackOf(sent.head)).status mustBe 400
        browser.get(callbackOf(sent.last)).status mustBe 303
        browser.get(callbackOf(sent(5))).status mustBe 303
        browser.logins.size mustBe 3
      }
    }

    "not send its cookies to the backends" in {
      env.isOtoroshiSessionCookie("otoroshi-login-abc") mustBe true
    }
  }

  "The login of the backoffice with an identity provider" should {

    "end in the browser that began it" in withProvider { idp =>
      val module = oauth("login-attempts-backoffice", idp, "http://otoroshi.oto.tools/backoffice/auth0/callback")
      createAuthModule(module).futureValue
      val config = env.datastores.globalConfigDataStore.latest()
      env.datastores.globalConfigDataStore.set(config.copy(backOfficeAuthRef = Some(module.id))).futureValue
      await(3.seconds)
      try {
        val someone = new Browser
        val other   = new Browser
        val sent    = someone.get("http://otoroshi.oto.tools/backoffice/auth0/login")
        sent.status mustBe 303
        val back    = callbackOf(sent.location)
        other.get(back).status mustBe 400
        val done    = someone.get(back)
        withClue(s"$done ") { done.status mustBe 303 }
        someone.logins mustBe empty
      } finally {
        env.datastores.globalConfigDataStore.set(config).futureValue
        deleteAuthModule(module).futureValue
      }
    }
  }

  "The login of a password prompt" should {

    "end with the module and the route it began with" in {
      val first  = basic("login-attempts-first")
      val second = basic("login-attempts-second")
      withRoute(first.id, first) { firstUrl =>
        withRoute(second.id, second) { secondUrl =>
          val auth = "Authorization" -> s"Basic ${Base64.getEncoder.encodeToString("user@oto.tools:password".getBytes)}"
          def prompt(browser: Browser, url: String): String = {
            val login = browser.get(url).location
            browser.get(login).status mustBe 401
            val sent  = browser.get(login, auth)
            withClue(s"$sent ") { sent.status mustBe 303 }
            s"http://privateapps.oto.tools${sent.location}"
          }
          val someone = new Browser
          someone.get(prompt(someone, firstUrl)).status mustBe 303
          val browser = new Browser
          val token   = params(prompt(browser, firstUrl))("token")
          val target  = prompt(browser, secondUrl)
          browser.get(target.replace(params(target)("token"), token)).status mustBe 400
        }
      }
    }

    "end at the place it began at" in {
      given ec: ExecutionContext = env.otoroshiExecutionContext
      given e: Env              = env
      val user = Json.obj("email" -> "user@oto.tools")
      def found(module: String, place: String): Option[JsValue] = {
        PromptedUser.keep("login-attempts-token", "module", "route", user).futureValue
        PromptedUser.find("login-attempts-token", module, place).futureValue
      }
      found("module", "route") mustBe Some(user)
      found("module", LoginAttempt.backoffice) mustBe None
      found("other", "route") mustBe None
      // the way the previous versions kept it
      env.datastores.authConfigsDataStore.setUserForToken("login-attempts-token", user).futureValue
      PromptedUser.find("login-attempts-token", "module", "route").futureValue mustBe None
    }
  }

  "A saml login" should {

    "end in the browser that began it" in {
      given ec: ExecutionContext = env.otoroshiExecutionContext
      given e: Env              = env
      val config  = SAMLModule.defaultConfig.copy(id = "login-attempts-saml", singleSignOnUrl = "http://idp.oto.tools/sso")
      val module  = SAMLModule(config)
      val route   = NgFakeRoute.route("login-attempts-saml").legacy
      val global  = env.datastores.globalConfigDataStore.latest()
      def request(cookies: Cookie*) =
        FakeRequest("POST", "/privateapps/generic/callback").withHeaders("Host" -> "privateapps.oto.tools").withCookies(cookies*)
      val sent    = module.paLoginPage(request(), global, route, isRoute = true).futureValue
      val cookies = sent.newCookies.filter(c => LoginAttempt.isCookie(c.name))
      cookies.size mustBe 1
      val page    = sent.header.headers.getOrElse(
        "Location",
        sent.body.consumeData(using env.otoroshiMaterializer).futureValue.utf8String
      )
      val relay   = "[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+".r.findAllIn(page).toSeq.maxBy(_.length)
      def answer(cookies: Cookie*): String = {
        val form = AnyContentAsFormUrlEncoded(Map("RelayState" -> Seq(relay), "SAMLResponse" -> Seq("bm90IHNhbWw=")))
        Try(module.paCallback(request(cookies*).withBody(form), global, route).futureValue)
          .fold(_ => "read", _.fold(_.display, _ => "logged"))
      }
      answer() must include("not started in this browser")
      answer(cookies.head.copy(value = "other")) must include("not started in this browser")
      answer(cookies*) must not include "not started in this browser"
    }

    "ask the browser for its cookie when the provider posts its answer" in {
      given e: Env = env
      def cookie(secure: Boolean, posted: Boolean, host: String = "privateapps.oto.tools"): Cookie = {
        given request: RequestHeader = FakeRequest("GET", "/")
          .withHeaders("Host" -> host)
          .withConnection(RemoteConnection("127.0.0.1", secure, None))
        LoginAttempt.start("module", "route", posted).cookie
      }
      cookie(secure = false, posted = false).sameSite mustBe Some(Cookie.SameSite.Lax)
      // a browser refuses SameSite=None without Secure
      cookie(secure = false, posted = true).sameSite mustBe None
      cookie(secure = true, posted = true).sameSite mustBe Some(Cookie.SameSite.None)
      cookie(secure = true, posted = true).secure mustBe true
      cookie(secure = false, posted = false).httpOnly mustBe true
      cookie(secure = false, posted = false).domain mustBe Some(env.sessionDomain)
      cookie(secure = false, posted = false, host = "login.example.org").domain mustBe None
    }
  }
}
