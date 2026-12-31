package functional

import org.apache.pekko.util.ByteString
import otoroshi.auth.*
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.utils.http.Redirections
import play.api.Configuration
import play.api.libs.crypto.CookieSignerProvider
import play.api.libs.json.*
import play.api.mvc.{DefaultSessionCookieBaker, RequestHeader, Session}
import play.api.test.FakeRequest

import scala.concurrent.duration.DurationInt

// who enters the backoffice and where its login and its logout lead: sbt "testOnly functional.BackofficeAccessSpec"
class BackofficeAccessSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration(
    "app.backoffice.domainsStr"                -> "admin.example.tools",
    "app.logoutRedirections.allowedDomainsStr" -> "www.allowed.tools"
  )

  private given currentEnv: Env = env

  private lazy val sessionCookieBaker = new DefaultSessionCookieBaker(
    env.httpConfiguration.session,
    env.httpConfiguration.secret,
    new CookieSignerProvider(env.httpConfiguration.secret).get
  )

  private val inBackoffice = Seq(
    "/",
    "/bo/dashboard/routes?a=b",
    "http://otoroshi.oto.tools:9999/bo/dashboard",
    "https://OTOROSHI.oto.tools",
    "https://admin.example.tools/bo/dashboard"
  )

  private val elsewhere = Seq(
    "",
    "bo/dashboard",
    "//www.other.tools",
    "/\\www.other.tools",
    "/\t/www.other.tools",
    "https://www.other.tools",
    "https://otoroshi.oto.tools@www.other.tools",
    "https://otoroshi.oto.tools.other.tools",
    "https://privateapps.oto.tools",
    "javascript:alert(1)"
  )

  private def request(redirect: String): RequestHeader =
    FakeRequest("GET", s"/?redirect=${java.net.URLEncoder.encode(redirect, "UTF-8")}")

  private def module(id: String): JsObject = GenericOauth2ModuleConfig(
    id = id,
    name = id,
    desc = id,
    clientSideSessionEnabled = false,
    sessionCookieValues = SessionCookieValues(true),
    tags = Seq.empty,
    metadata = Map.empty,
    loginUrl = "http://idp.oto.tools/login"
  ).asJson.as[JsObject]

  private def withBackofficeModule[A](id: String, json: JsObject)(f: => A): A = {
    val config = env.datastores.globalConfigDataStore.latest()
    env.datastores.rawDataStore
      .set(env.datastores.authConfigsDataStore.key(id), ByteString(Json.stringify(json)), None)
      .futureValue
    env.datastores.globalConfigDataStore.set(config.copy(backOfficeAuthRef = Some(id))).futureValue
    await(3.seconds)
    try f
    finally {
      env.datastores.globalConfigDataStore.set(config).futureValue
      env.datastores.rawDataStore.del(Seq(env.datastores.authConfigsDataStore.key(id))).futureValue
    }
  }

  "The login and the logout of the backoffice" should {

    "lead to the backoffice" in {
      inBackoffice.foreach { url =>
        withClue(s"'$url' ") {
          Redirections.isInBackoffice(url) mustBe true
          Redirections.afterBackofficeLogin(request(url)) mustBe Some(url)
          Redirections.afterBackofficeLogout(request(url)) mustBe Some(url)
        }
      }
      elsewhere.foreach { url =>
        withClue(s"'$url' ") {
          Redirections.isInBackoffice(url) mustBe false
          Redirections.afterBackofficeLogin(request(url)) mustBe None
          Redirections.afterBackofficeLogout(request(url)) mustBe None
        }
      }
      Redirections.afterBackofficeLogin(FakeRequest("GET", "/")) mustBe None
      // only the logout can lead to the domains listed in the configuration
      Redirections.afterBackofficeLogin(request("https://www.allowed.tools/bye")) mustBe None
      Redirections.afterBackofficeLogout(request("https://www.allowed.tools/bye")) mustBe Some("https://www.allowed.tools/bye")
    }

    "not follow the address of a link" in {
      def logout(redirect: String): Option[String] = {
        val user = BackOfficeUser(
          randomId = "backoffice-access",
          name = "backoffice-access",
          email = "backoffice-access@otoroshi.io",
          profile = Json.obj(),
          authConfigId = "basic",
          simpleLogin = true,
          tags = Seq.empty,
          metadata = Map.empty,
          rights = UserRights.superAdmin,
          adminEntityValidators = Map()
        )
        user.save(5.minutes).futureValue
        call(s"/backoffice/auth0/logout?redirect=$redirect", Map("bousr" -> user.randomId))
      }
      logout("https://www.other.tools/bo") mustBe Some("/")
      logout("/bo/dashboard") mustBe Some("/bo/dashboard")
      withBackofficeModule("backoffice-access-login", module("backoffice-access-login")) {
        def login(redirect: String): String = {
          val resp = ws
            .url(s"http://127.0.0.1:$port/backoffice/auth0/login?redirect=$redirect")
            .withFollowRedirects(false)
            .withHttpHeaders("Host" -> env.backOfficeHost)
            .get()
            .futureValue
          resp.status mustBe 303
          val session = resp.cookie(sessionCookieBaker.COOKIE_NAME).get.value
          sessionCookieBaker.decode(session).getOrElse("bo-redirect-after-login", "--")
        }
        login("https://www.other.tools/bo") must startWith("http://otoroshi.oto.tools")
        login("/bo/dashboard/routes") mustBe "/bo/dashboard/routes"
      }
    }
  }

  "An OAuth2 module" should {

    "only give super admin rights when it says so" in {
      def superAdmins(json: JsObject): Boolean =
        AuthModuleConfig._fmt(env).reads(json).get.asInstanceOf[GenericOauth2ModuleConfig].superAdmins
      superAdmins(module("backoffice-access") ++ Json.obj("superAdmins" -> true)) mustBe true
      superAdmins(module("backoffice-access") ++ Json.obj("superAdmins" -> false)) mustBe false
      superAdmins(module("backoffice-access") - "superAdmins") mustBe false
    }

    "be told at startup when the backoffice uses it without saying so" in {
      def warned(json: JsObject): Boolean = withBackofficeModule("backoffice-access-rights", json) {
        GenericOauth2ModuleConfig.warnBackofficeWithoutSuperAdmins().futureValue
      }
      warned(module("backoffice-access-rights") - "superAdmins") mustBe true
      warned(module("backoffice-access-rights")) mustBe false
      GenericOauth2ModuleConfig.warnBackofficeWithoutSuperAdmins().futureValue mustBe false
    }
  }

  private def call(path: String, session: Map[String, String]): Option[String] = {
    val cookie = sessionCookieBaker.encodeAsCookie(Session(session))
    ws.url(s"http://127.0.0.1:$port$path")
      .withFollowRedirects(false)
      .withHttpHeaders("Host" -> env.backOfficeHost, "Cookie" -> s"${cookie.name}=${cookie.value}")
      .get()
      .futureValue
      .header("Location")
  }
}
