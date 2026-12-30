package functional

import org.apache.pekko.http.scaladsl.model.HttpRequest
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{AdditionalHeadersIn, NgHeaderValuesConfig}
import play.api.libs.json.*
import play.api.libs.ws.{WSAuthScheme, WSResponse, readableAsString, writeableOf_String}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.DurationInt

// the trial of a route and the route that answers it: sbt "testOnly functional.RouteTesterSpec"
class RouteTesterSpec extends PluginsTestSpecBase {

  private val calls = new AtomicInteger(0)
  private val seen  = new AtomicReference[HttpRequest]()

  private lazy val backend = TargetService
    .full(None, "/", "application/json", req => { calls.incrementAndGet(); seen.set(req); (200, "{}", List.empty) })
    .await()

  private def route(id: String, team: String, headers: Map[String, String] = Map.empty): NgRoute = {
    val base = NgFakeRoute.route(id)
    base.copy(
      location = EntityLocation(TenantId("default"), Seq(TeamId(team))),
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("tester-shared.oto.tools")), headers = headers),
      backend = base.backend.copy(
        targets = Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = backend.port, tls = false)),
        root = "/"
      ),
      plugins = NgPlugins(
        Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[AdditionalHeadersIn],
            config = NgPluginInstanceConfig(
              NgHeaderValuesConfig(Map("X-Seen-Address" -> "${req.ip}")).json.as[JsObject]
            )
          )
        )
      )
    )
  }

  private val teamKey = "tester-team-key"

  private def trial(id: String, body: JsObject, clientId: String, secret: String): WSResponse =
    ws.url(s"http://127.0.0.1:$port/apis/proxy.otoroshi.io/v1/routes/$id/_tryit")
      .withHttpHeaders(
        "Host"            -> "otoroshi-api.oto.tools",
        "Accept"          -> "application/json",
        "Content-Type"    -> "application/json",
        "Otoroshi-Tenant" -> "default"
      )
      .withAuth(clientId, secret, WSAuthScheme.BASIC)
      .post(Json.stringify(body))
      .futureValue

  private def asTeam(id: String, body: JsObject): WSResponse = trial(id, body, teamKey, s"$teamKey-secret")

  "The trial of a route" should {

    "only be answered by a route the caller can read" in {
      val rights = UserRights(Seq(UserRight(TenantAccess("default:rw"), Seq(TeamAccess("tester-team:rw")))))
      otoroshiApiCall(
        "POST",
        "/api/apikeys",
        Some(
          Json.obj(
            "clientId"           -> teamKey,
            "clientSecret"       -> s"$teamKey-secret",
            "clientName"         -> teamKey,
            "authorizedEntities" -> Json.arr("group_admin-api-group"),
            "metadata"           -> Json.obj(ApiKey.accessRightsMetadataKey -> Json.stringify(rights.json))
          )
        )
      ).futureValue._2 mustBe 201
      val mine   = route("tester-mine", "tester-team")
      val other  = route("tester-other", "tester-other-team", headers = Map("X-Variant" -> "other"))
      createOtoroshiRoute(mine).futureValue._2 mustBe 201
      createOtoroshiRoute(other).futureValue._2 mustBe 201
      await(1.second)
      try {
        val plain   = Json.obj("method" -> "GET", "path" -> "/")
        val variant = plain ++ Json.obj("headers" -> Json.obj("X-Variant" -> "other"))
        val ok      = asTeam(mine.id, plain)
        withClue(ok.body[String])(ok.status mustBe 200)
        (ok.json \ "status").as[Int] mustBe 200
        calls.set(0)
        val refused = asTeam(mine.id, variant)
        withClue(refused.body[String])(refused.status mustBe 404)
        calls.get() mustBe 0
        // a caller that reads both routes gets the answer
        val admin   = trial(mine.id, variant, "admin-api-apikey-id", "admin-api-apikey-secret")
        withClue(admin.body[String])(admin.status mustBe 200)
        calls.get() mustBe 1
      } finally {
        deleteOtoroshiRoute(mine).futureValue
        deleteOtoroshiRoute(other).futureValue
        otoroshiApiCall("DELETE", s"/api/apikeys/$teamKey").futureValue
      }
    }

    "come from the address of its caller" in {
      val mine = route("tester-address", "default")
      createOtoroshiRoute(mine).futureValue._2 mustBe 201
      await(1.second)
      try {
        val body = Json.obj("method" -> "GET", "path" -> "/", "headers" -> Json.obj("x-forwarded-for" -> "10.1.2.3"))
        val resp = trial(mine.id, body, "admin-api-apikey-id", "admin-api-apikey-secret")
        withClue(resp.body[String])(resp.status mustBe 200)
        val address = seen.get().headers.find(_.is("x-seen-address")).map(_.value())
        address must not be Some("10.1.2.3")
        address mustBe Some("127.0.0.1")
      } finally deleteOtoroshiRoute(mine).futureValue
    }
  }
}
