package functional

import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import scala.concurrent.duration.*
import scala.util.Try

// who writes the entities of all the organizations, and the ones of the admin api:
// sbt "testOnly functional.SharedEntitiesRightsSpec"
class SharedEntitiesRightsSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private given otoroshi.env.Env = env

  private val routes = "/apis/proxy.otoroshi.io/v1/routes"
  private val groups = "/apis/organize.otoroshi.io/v1/service-groups"
  private val apis   = "/apis/apis.otoroshi.io/v1/apis"

  // an apikey of the admin api with some rights
  private def admin(rights: String): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "admin",
      authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
      metadata = Map(ApiKey.accessRightsMetadataKey -> rights)
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  private def call(as: ApiKey, tenant: String, method: String, path: String, body: JsValue = JsNull): (Int, JsValue) = {
    val base = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"                   -> "otoroshi-api.oto.tools",
        "Content-Type"           -> "application/json",
        "Otoroshi-Tenant"        -> tenant,
        "Otoroshi-Client-Id"     -> as.clientId,
        "Otoroshi-Client-Secret" -> as.clientSecret
      )
      .withMethod(method)
    val resp = (if (body == JsNull) base else base.withBody(body.stringify)).execute().futureValue
    (resp.status, Try(resp.json).getOrElse(JsNull))
  }

  private lazy val everything   = admin("""[{"tenant":"*:rw","teams":["*:rw"]}]""")
  // writes in all the organizations, for one team
  private lazy val oneTeam      = admin("""[{"tenant":"*:rw","teams":["default:rw"]}]""")
  private lazy val organization = admin("""[{"tenant":"default:rw","teams":["*:rw"]}]""")
  private lazy val team         = admin("""[{"tenant":"default:rw","teams":["default:rw"]}]""")

  private def route(id: String, tenant: String, team: String = "*"): NgRoute = NgFakeRoute.route(id).copy(
    location = EntityLocation(TenantId(tenant), Seq(TeamId(team))),
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools")))
  )

  "an entity shared with all the organizations" should {
    "be read from each organization and written with a right on all of them" in {
      val shared = route("shared-route", "*")
      call(everything, "default", "POST", routes, shared.json)._1 mustBe 201
      Seq(organization, team).foreach { caller =>
        call(caller, "default", "GET", s"$routes/${shared.id}")._1 mustBe 200
        call(caller, "default", "PUT", s"$routes/${shared.id}", shared.copy(name = "changed").json)._1 must (be(401) or be(403))
        call(caller, "default", "PATCH", s"$routes/${shared.id}", Json.arr(Json.obj("op" -> "replace", "path" -> "/name", "value" -> "changed")))._1 must (be(401) or be(403))
        call(caller, "default", "DELETE", s"$routes/${shared.id}")._1 must (be(401) or be(403))
        call(caller, "default", "POST", routes, route("other-shared-route", "*").json)._1 must (be(401) or be(403))
      }
      call(everything, "default", "GET", s"$routes/${shared.id}")._2.select("name").asString mustBe shared.name
      call(oneTeam, "default", "PUT", s"$routes/${shared.id}", shared.copy(name = "changed").json)._1 mustBe 200
      call(everything, "default", "DELETE", s"$routes/${shared.id}")._1 mustBe 200
    }
    "not be given to an organization by one of its admins" in {
      val shared = route("shared-route-2", "*")
      call(everything, "default", "POST", routes, shared.json)._1 mustBe 201
      call(organization, "default", "PUT", s"$routes/${shared.id}", route(shared.id, "default").json)._1 must (be(401) or be(403))
      // nor the other way
      val own    = route("own-route", "default")
      call(organization, "default", "POST", routes, own.json)._1 mustBe 201
      call(organization, "default", "PUT", s"$routes/${own.id}", route(own.id, "*").json)._1 must (be(401) or be(403))
      call(organization, "default", "PUT", s"$routes/${own.id}", own.copy(name = "changed").json)._1 mustBe 200
      call(everything, "default", "DELETE", s"$routes/${shared.id}")._1 mustBe 200
      call(organization, "default", "DELETE", s"$routes/${own.id}")._1 mustBe 200
    }
    "still be written in an organization for all its teams" in {
      val own = route("all-teams-route", "default")
      call(team, "default", "POST", routes, own.json)._1 mustBe 201
      call(team, "default", "DELETE", s"$routes/${own.id}")._1 mustBe 200
    }
  }

  "the rights" should {
    "tell a read from a write on all the organizations" in {
      val rights = (json: String) => UserRights.readFromArray(Json.parse(json).as[JsArray])
      val one    = rights("""[{"tenant":"default:rw","teams":["*:rw"]}]""")
      one.canReadTenant(TenantId.all) mustBe true
      one.canWriteTenant(TenantId.all) mustBe false
      one.tenantAdmin(TenantId.all) mustBe false
      one.tenantAdmin(TenantId("default")) mustBe true
      val prefix = rights("""[{"tenant":"def*:rw","teams":["*:rw"]}]""")
      prefix.canWriteTenant(TenantId("default")) mustBe true
      prefix.canWriteTenant(TenantId.all) mustBe false
      val all    = rights("""[{"tenant":"*:rw","teams":["default:rw"]}]""")
      all.canWriteTenant(TenantId.all) mustBe true
      all.tenantAdmin(TenantId.all) mustBe false
      rights("""[{"tenant":"*:r","teams":["*:r"]}]""").canWriteTenant(TenantId.all) mustBe false
    }
  }

  "the route and the group of the admin api" should {
    "only be written by the super admins" in {
      Seq(s"$routes/${env.backOfficeServiceId}", s"$groups/${env.backOfficeGroupId}").foreach { path =>
        withClue(s"$path: ") {
          val (status, entity) = call(everything, "default", "GET", path)
          status mustBe 200
          Seq(organization, team, oneTeam).foreach { caller =>
            call(caller, "default", "GET", path)._1 mustBe 200
            call(caller, "default", "PUT", path, entity)._1 must (be(401) or be(403))
            call(caller, "default", "DELETE", path)._1 must (be(401) or be(403))
          }
          call(everything, "default", "PUT", path, entity)._1 mustBe 200
        }
      }
      // the typed api of the routes
      val (_, entity) = call(everything, "default", "GET", s"/api/routes/${env.backOfficeServiceId}")
      call(organization, "default", "PUT", s"/api/routes/${env.backOfficeServiceId}", entity)._1 must (be(401) or be(403))
      call(organization, "default", "DELETE", s"/api/routes/${env.backOfficeServiceId}")._1 must (be(401) or be(403))
      call(everything, "default", "GET", routes)._1 mustBe 200
    }
    "keep their id when an api uses it" in {
      val stored = route("one-route", "default")
      createOtoroshiRoute(stored).futureValue._2 mustBe 201
      def api(id: String, tenant: String): JsObject = {
        val endpoints = Seq(env.backOfficeServiceId, stored.id, s"$id-endpoint").map { endpoint =>
          Json.obj(
            "id"       -> endpoint,
            "enabled"  -> true,
            "frontend" -> NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"/$endpoint"))).json,
            "flow_ref" -> "default_plugin_chain",
            "backend"  -> "a-backend"
          )
        }
        val template  = call(everything, tenant, "GET", s"$apis/_template")._2.as[JsObject]
        template ++ Json.obj(
          "id"           -> id,
          "_loc"         -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default")),
          "domain"       -> s"$id.oto.tools",
          "context_path" -> "",
          "state"        -> "published",
          "enabled"      -> true,
          "backends"     -> Json.arr(
            Json.obj("id" -> "a-backend", "name" -> "a-backend", "client" -> "default_backend_client", "backend" -> NgBackend.empty.json)
          ),
          "routes"       -> JsArray(endpoints)
        )
      }
      env.datastores.apiDataStore.set(Api.format.reads(api("api-here", "default")).get)(using env.otoroshiExecutionContext, env).futureValue
      env.datastores.apiDataStore.set(Api.format.reads(api("api-there", "other")).get)(using env.otoroshiExecutionContext, env).futureValue
      await(4.seconds)
      env.proxyState.route(env.backOfficeServiceId).flatMap(_.apiRef) mustBe None
      // the ones of the apis are still there, but do not replace the ones of another organization
      env.proxyState.route("api-here-endpoint").map(_.location.tenant.value) mustBe Some("default")
      env.proxyState.route("api-there-endpoint").map(_.location.tenant.value) mustBe Some("other")
      env.proxyState.route(stored.id).map(_.location.tenant.value) mustBe Some("default")
      env.proxyState.allRoutes().filter(_.id == stored.id).map(_.location.tenant.value).toSet mustBe Set("default")
      Seq("api-here", "api-there").foreach(id => env.datastores.apiDataStore.delete(id)(using env.otoroshiExecutionContext, env).futureValue)
      deleteOtoroshiRoute(stored).futureValue
    }
  }
}
