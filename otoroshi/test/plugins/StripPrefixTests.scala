package plugins

import functional.{PluginsTestSpecBase, TargetService}
import otoroshi.models.EntityLocation
import otoroshi.next.models.*
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.concurrent.duration.DurationInt

// the path a backend receives once the strip prefix of a route, or the context path of an api that strips it, is
// removed from the request, whatever the way the route matched it (an exact path, named params)
class StripPrefixTests(parent: PluginsTestSpecBase) {
  import parent.*

  private val apisPath = "/apis/apis.otoroshi.io/v1/apis"

  // the backend answers the path and the query string it received
  private val backendServer = TargetService
    .full(
      None,
      "/",
      "application/json",
      request => {
        val uri = request.uri.path.toString + request.uri.rawQueryString.map(q => s"?$q").getOrElse("")
        (200, Json.obj("uri" -> uri).stringify, List.empty)
      }
    )
    .await()

  private val target =
    NgTarget(id = "strip_prefix_target", hostname = "127.0.0.1", port = backendServer.port, tls = false)

  private def received(host: String, path: String): String = {
    val response = ws.url(s"http://127.0.0.1:$port$path").withHttpHeaders("Host" -> host).get().futureValue
    withClue(s"$host$path answered ${response.status} ${response.body}")(response.status mustBe 200)
    response.json.select("uri").asString
  }

  // routes of the engine, whose frontend strips the path they matched by default: the prefix wins over it

  private val routeDomain = s"strip-prefix-${IdGenerator.uuid}.oto.tools"

  private def route(path: String, stripPrefix: String): NgRoute = NgRoute.empty.copy(
    id = s"route_${IdGenerator.uuid}",
    frontend = NgFrontend.empty.copy(
      domains = Seq(NgDomainAndPath(s"$routeDomain$path")),
      exact = true,
      stripPrefix = stripPrefix
    ),
    backend = NgBackend.empty.copy(targets = Seq(target), root = "/api/v3"),
    plugins = NgPlugins(Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost])))
  )

  private val routes = Seq(
    route("/v1/pet/findByStatus", "/v1"),
    route("/v1/store/order/:orderId", "v1/"),
    route("/v10/user/:username", "/v1")
  )

  // apis exposed under the context path /v1, with one route

  private val keyless = ApiPlan(
    Json.obj(
      "id"                             -> "keyless",
      "name"                           -> "keyless",
      "status"                         -> "published",
      "access_mode_configuration_type" -> "keyless",
      "access_mode_configuration"      -> Json.obj()
    )
  )

  private def api(stripContextPath: Boolean, frontend: NgFrontend): Api = {
    given otoroshi.env.Env = env
    val backend            = ApiBackend.empty.copy(backend = NgBackend.empty.copy(targets = Seq(target), root = "/api/v3"))
    val flow               = ApiFlows.empty
    val id                 = s"api_${IdGenerator.uuid}"
    Api(
      location = EntityLocation.default,
      id = id,
      name = id,
      description = "",
      domain = s"$id.oto.tools",
      contextPath = "/v1",
      stripContextPath = stripContextPath,
      version = "0.0.1",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = ApiPublished,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      backends = Seq(backend),
      flows = Seq(flow),
      plans = Seq(keyless),
      routes = Seq(
        ApiRoute(id = s"apiroute_${IdGenerator.uuid}", frontend = frontend, flowRef = flow.id, backend = backend.id)
      )
    )
  }

  private val exactPet  = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("/pet/:petId")), exact = true, stripPath = false)
  private val keeping   = api(stripContextPath = false, exactPet)
  private val stripping = api(stripContextPath = true, exactPet)
  // a route stripping the path it matched removes the context path with it
  private val matched   = api(stripContextPath = true, NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("/pet"))))
  // the strip prefix of a route of an api is relative to the context path
  private val relative  = api(stripContextPath = false, exactPet.copy(stripPrefix = "/pet"))
  private val apis      = Seq(keeping, stripping, matched, relative)

  routes.foreach(r => env.datastores.routeDataStore.set(r).futureValue)
  apis.foreach(a => env.datastores.apiDataStore.set(a).futureValue)
  await(4.seconds)

  try {
    received(routeDomain, "/v1/pet/findByStatus?status=available") mustBe "/api/v3/pet/findByStatus?status=available"
    received(routeDomain, "/v1/store/order/42") mustBe "/api/v3/store/order/42"
    // on a segment boundary only: /v1 is not a prefix of /v10
    received(routeDomain, "/v10/user/john") mustBe "/api/v3/v10/user/john"

    received(keeping.domain, "/v1/pet/42?x=1") mustBe "/api/v3/v1/pet/42?x=1"
    received(stripping.domain, "/v1/pet/42?x=1") mustBe "/api/v3/pet/42?x=1"
    received(matched.domain, "/v1/pet/42") mustBe "/api/v3/42"
    received(relative.domain, "/v1/pet/42") mustBe "/api/v3/42"

    // locked in production, like the context path
    val (body, status) =
      otoroshiApiCall("PUT", s"$apisPath/${keeping.id}", Some(keeping.copy(stripContextPath = true).json)).futureValue
    withClue(body.stringify)(status mustBe 400)
    body.select("fields").as[Seq[String]] mustBe Seq("strip_context_path")
  } finally {
    routes.foreach(r => env.datastores.routeDataStore.delete(r.id).futureValue)
    apis.foreach(a => env.datastores.apiDataStore.delete(a).futureValue)
    backendServer.stop()
  }
}
