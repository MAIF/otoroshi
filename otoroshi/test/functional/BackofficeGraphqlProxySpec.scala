package functional

import otoroshi.models.*
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.crypto.CookieSignerProvider
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.readableAsString
import play.api.libs.ws.WSBodyWritables.writeableOf_String
import play.api.libs.ws.WSResponse
import play.api.mvc.{DefaultSessionCookieBaker, Session}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

// the graphql proxy of the backoffice: sbt "testOnly functional.BackofficeGraphqlProxySpec"
class BackofficeGraphqlProxySpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val calls = new AtomicInteger(0)

  private lazy val target = TargetService
    .full(
      None,
      "/graphql",
      "text/html",
      { _ =>
        calls.incrementAndGet()
        (
          200,
          """{"data":{"name":"bob"}}""",
          List(
            org.apache.pekko.http.scaladsl.model.headers.RawHeader("Set-Cookie", "a=b; Path=/"),
            org.apache.pekko.http.scaladsl.model.headers.RawHeader("X-Backend", "yes")
          )
        )
      }
    )
    .await()

  private lazy val cookie = {
    val user  = BackOfficeUser(
      randomId = "graphql-proxy",
      name = "graphql-proxy",
      email = "graphql-proxy@otoroshi.io",
      profile = Json.obj(),
      authConfigId = "basic",
      simpleLogin = true,
      tags = Seq.empty,
      metadata = Map.empty,
      rights = UserRights.superAdmin,
      adminEntityValidators = Map()
    )
    user.save(5.minutes)(using env.otoroshiExecutionContext, env).futureValue
    val baker = new DefaultSessionCookieBaker(
      env.httpConfiguration.session,
      env.httpConfiguration.secret,
      new CookieSignerProvider(env.httpConfiguration.secret).get
    )
    baker.encodeAsCookie(Session(Map("bousr" -> user.randomId)))
  }

  private def call(method: String, headers: (String, String)*): WSResponse = {
    val request = ws
      .url(s"http://127.0.0.1:$port/bo/api/graphqlproxy?url=http://127.0.0.1:${target.port}/graphql")
      .withFollowRedirects(false)
      .withHttpHeaders((headers ++ Seq("Host" -> env.backOfficeHost, "Cookie" -> s"${cookie.name}=${cookie.value}", "Content-Type" -> "application/json"))*)
      .withMethod(method)
    (if (method == "GET" || method == "DELETE") request else request.withBody("""{"query":"{ name }"}""")).execute().futureValue
  }

  "The graphql proxy of the backoffice" should {

    "give data to the backoffice" in {
      val resp = call("POST", "Origin" -> s"http://${env.backOfficeHost}")
      resp.status mustBe 200
      (resp.json \ "data" \ "name").as[String] mustBe "bob"
      resp.contentType mustBe "application/json"
      resp.header("X-Content-Type-Options") mustBe Some("nosniff")
      resp.header("Content-Security-Policy") mustBe Some("sandbox")
      resp.headerValues("Set-Cookie").exists(_.startsWith("a=b")) mustBe false
      resp.header("X-Backend") mustBe None
    }

    "only take the queries of the backoffice" in {
      val before = calls.get()
      call("POST", "Origin" -> "https://www.oto.tools").status mustBe 417
      Seq("GET", "PUT", "PATCH", "DELETE").foreach { method =>
        withClue(method)(call(method, "Origin" -> s"http://${env.backOfficeHost}").body[String] must not include "bob")
      }
      calls.get() mustBe before
    }
  }
}
