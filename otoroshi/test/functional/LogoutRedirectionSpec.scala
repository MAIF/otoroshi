package functional

import com.typesafe.config.ConfigFactory
import otoroshi.auth.{BasicAuthModuleConfig, SessionCookieValues}
import otoroshi.models.EntityLocation
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgTarget}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{AuthModule, NgAuthModuleConfig}
import otoroshi.utils.http.Redirections
import play.api.Configuration
import play.api.libs.json.JsObject
import play.api.libs.ws.WSResponse

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.DurationInt

// where the logout of a route ends: sbt "testOnly functional.LogoutRedirectionSpec"
class LogoutRedirectionSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory
      .parseString("""app.logoutRedirections {
                     |  allowedDomains = ["www.allowed.tools", "*.wild.tools"]
                     |  allowedSchemes = ["myapp", "tools.allowed.App://", "https", "*"]
                     |  allowedSchemesStr = "other+app:, http"
                     |}""".stripMargin)
      .resolve()
  )

  private def get(host: String, path: String, params: (String, String)*): WSResponse = ws
    .url(s"http://127.0.0.1:$port$path")
    .withFollowRedirects(false)
    .withHttpHeaders("Host" -> host)
    .withQueryStringParameters(params*)
    .get()
    .futureValue

  private def location(resp: WSResponse): String = resp.header("Location").getOrElse(fail(s"no location: ${resp.status}"))

  private def paramsOf(url: String): Map[String, String] =
    new URI(url).getRawQuery
      .split("&")
      .map(_.split("=", 2))
      .map(p => p(0) -> URLDecoder.decode(p(1), StandardCharsets.UTF_8))
      .toMap

  private val logoutPage = "/privateapps/generic/logout"

  "The redirection of a logout" should {

    "be a path or a url of a known domain" in {
      val allowed    = Seq(
        "/",
        "/home?a=b#c",
        "https://app.oto.tools",
        "https://APP.oto.tools:8443/home",
        s"http://${env.privateAppsHost}/",
        s"https://${env.backOfficeHost}",
        "https://www.allowed.tools/home",
        "https://sub.wild.tools?a=b",
        "myapp://logout?a=b",
        "MyApp:logout",
        "tools.allowed.app://www.other.tools/logout",
        "other+app://logout"
      )
      val notAllowed = Seq(
        "",
        "home",
        "//www.other.tools",
        "/\\www.other.tools",
        "/\t/www.other.tools",
        "https://www.other.tools",
        "https://www.other.tools/app.oto.tools",
        "https://app.oto.tools@www.other.tools/",
        "https://app.oto.tools.other.tools",
        "https://www.other.tools\\.app.oto.tools",
        "https:www.other.tools",
        "http:www.other.tools",
        "javascript:alert(1)",
        "myapp",
        "myapp2://logout",
        "my://logout",
        "my\tapp://logout",
        " myapp://logout",
        "://logout",
        "*://logout",
        "ftp://app.oto.tools"
      )
      allowed.foreach(url => withClue(s"'$url' ")(Redirections.isAllowed(url, "app.oto.tools") mustBe true))
      notAllowed.foreach(url => withClue(s"'$url' ")(Redirections.isAllowed(url, "app.oto.tools") mustBe false))
    }

    "be one of a domain a route serves, a route for any domain names none" in {
      val named = createLocalRoute(rawDomain = Some("named.served.tools")).futureValue
      val any   = createLocalRoute(rawDomain = Some("*")).futureValue
      await(1.second)
      try {
        Redirections.isAllowed("https://named.served.tools/home", "app.oto.tools") mustBe true
        Redirections.isAllowed("https://other.served.tools/home", "app.oto.tools") mustBe false
      } finally {
        deleteOtoroshiRoute(named).futureValue
        deleteOtoroshiRoute(any).futureValue
      }
    }

    "end on the page of the private apps when it is not known" in {
      def logout(redirectTo: String): WSResponse =
        get(env.privateAppsHost, logoutPage, "redirectTo" -> redirectTo, "host" -> "app.oto.tools", "cp" -> "suffix")
      val refused = logout("https://www.other.tools/home")
      refused.status mustBe 303
      location(refused) must not include "other.tools"
      refused.headers.keySet.map(_.toLowerCase) must contain("set-cookie")
      location(logout("https://www.allowed.tools/home")) mustBe "https://www.allowed.tools/home"
    }

    "go from the route to the private apps, then back to the route" in {
      val module  = BasicAuthModuleConfig(
        id = "logout-redirection-module",
        name = "logout-redirection-module",
        desc = "",
        users = Seq.empty,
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
      val backend = TargetService.full(None, "/", "application/json", _ => (200, "{}", List.empty)).await()
      val route   = createRouteWithExternalTarget(
        Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[AuthModule],
            config = NgPluginInstanceConfig(NgAuthModuleConfig(module = Some(module.id)).json.as[JsObject])
          )
        ),
        target = Some(NgTarget(id = "logout-backend", hostname = "127.0.0.1", port = backend.port, tls = false))
      ).futureValue
      await(1.second)
      try {
        val host                                      = route.frontend.domains.head.domain
        def finalLocation(redirect: Option[String]): String = {
          val first  = get(host, "/.well-known/otoroshi/logout", redirect.map("redirect" -> _).toSeq*)
          val params = paramsOf(location(first))
          params("host") must startWith(host)
          val second = get(env.privateAppsHost, logoutPage, params.toSeq*)
          location(second) mustBe params("redirectTo")
          location(second)
        }
        finalLocation(None) must startWith(s"http://$host")
        finalLocation(Some("https://www.other.tools/home")) must startWith(s"http://$host")
        finalLocation(Some("https://www.allowed.tools/home?a=b&c=d")) mustBe "https://www.allowed.tools/home?a=b&c=d"
        finalLocation(Some("myapp://logout?a=b&c=d")) mustBe "myapp://logout?a=b&c=d"
        finalLocation(Some("notmyapp://logout")) must startWith(s"http://$host")
      } finally {
        deleteOtoroshiRoute(route).futureValue
        deleteAuthModule(module).futureValue
        backend.stop()
      }
    }
  }
}

// the schemes of the mobile applications are allowed one by one: sbt "testOnly functional.LogoutRedirectionDefaultsSpec"
class LogoutRedirectionDefaultsSpec extends PluginsTestSpecBase {

  "The redirection of a logout" should {
    "open no mobile application when none is configured" in {
      env.logoutRedirectionsAllowedSchemes mustBe empty
      Redirections.isAllowed("myapp://logout", "app.oto.tools") mustBe false
      Redirections.isAllowed("https://app.oto.tools/home", "app.oto.tools") mustBe true
    }
  }
}
