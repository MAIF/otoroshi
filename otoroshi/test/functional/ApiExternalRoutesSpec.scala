package functional

import com.typesafe.config.ConfigFactory
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.{WSAuthScheme, WSResponse}

// the stored routes an api adopts without owning them, written by another team or by a gitops source for the apis only
// (#3014): sbt "testOnly functional.ApiExternalRoutesSpec"
class ApiExternalRoutesSpec extends PluginsTestSpecBase {

  // the adoption happens when the proxy state is synced
  override def configurationSpec: Configuration =
    Configuration(ConfigFactory.parseString("otoroshi.next.state-sync-interval = 200"))

  private val apisPath   = "/apis/apis.otoroshi.io/v1/apis"
  private val routesPath = "/apis/proxy.otoroshi.io/v1/routes"
  private val draftsPath = "/apis/proxy.otoroshi.io/v1/drafts"

  private def waitFor(what: String)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 20000
    while (!cond && System.currentTimeMillis() < deadline) Thread.sleep(100)
    withClue(what)(cond mustBe true)
  }

  // a few syncs of the proxy state, for what must not happen
  private def afterSyncs(): Unit = Thread.sleep(1500)

  private val apikeyPlan = ApiPlan(
    Json.obj(
      "id"                             -> "plan_apikey",
      "name"                           -> "apikey",
      "status"                         -> "published",
      "access_mode_configuration_type" -> "apikey",
      "access_mode_configuration"      -> Json.obj()
    )
  )

  // written as code, so that it can be created published
  private def newApi(
      externalRoutes: ApiExternalRoutes,
      state: ApiState = ApiPublished,
      location: EntityLocation = EntityLocation.default
  ): Api =
    Api(
      location = location,
      id = s"api_${IdGenerator.uuid}",
      name = "external routes",
      description = "",
      domain = s"${IdGenerator.uuid}.oto.tools",
      contextPath = "/v1",
      version = "0.0.1",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = state,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      plans = Seq(apikeyPlan),
      metadata = Map("created_by" -> "external=spec"),
      externalRoutes = externalRoutes
    )

  private def createApi(api: Api): Unit =
    withClue(api.id)(otoroshiApiCall("POST", apisPath, Some(api.json)).futureValue._2 mustBe 201)

  private def deleteApi(api: Api): Unit = otoroshiApiCall("DELETE", s"$apisPath/${api.id}").futureValue

  // a route of another team, written for the apis only unless told otherwise
  private def teamRoute(
      apiOnly: Boolean = true,
      tags: Seq[String] = Seq.empty,
      location: EntityLocation = EntityLocation.default
  ): NgRoute = {
    val route   = createLocalRoute(result = _ => Json.obj("served" -> true)).futureValue
    val written = route.copy(apiOnly = apiOnly, tags = tags, location = location)
    otoroshiApiCall("PUT", s"$routesPath/${route.id}", Some(written.json)).futureValue._2 mustBe 200
    waitFor(s"route ${route.id} stored")(env.proxyState.rawRoute(route.id).exists(_.apiOnly == apiOnly))
    written
  }

  private def deleteRoute(route: NgRoute): Unit = otoroshiApiCall("DELETE", s"$routesPath/${route.id}").futureValue

  private def call(route: NgRoute, key: Option[ApiKey] = None, headers: Seq[(String, String)] = Seq.empty): WSResponse = {
    val req = ws
      .url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders((("Host" -> route.frontend.domains.head.domain) +: headers)*)
    key.map(k => req.withAuth(k.clientId, k.clientSecret, WSAuthScheme.BASIC)).getOrElse(req).get().futureValue
  }

  private def adoptedBy(route: NgRoute, api: Api): Boolean =
    env.proxyState.route(route.id).exists(_.apiRef.exists(_.id == api.id))

  private def served(route: NgRoute): Boolean = env.proxyState.route(route.id).isDefined

  private def storeKey(key: ApiKey): ApiKey = {
    env.datastores.apiKeyDataStore.set(key).futureValue
    waitFor(s"apikey ${key.clientId} synced")(env.proxyState.apikey(key.clientId).isDefined)
    key
  }

  private def keyAuthorizedOn(api: Api, apiRef: Option[ApiRef] = None): ApiKey = storeKey(
    ApiKey(
      clientId = s"external-routes-${IdGenerator.lowerCaseToken(8)}",
      clientSecret = IdGenerator.lowerCaseToken(32),
      clientName = "external routes",
      authorizedEntities = Seq(ApiIdentifier(api.id)),
      apiRef = apiRef
    )
  )

  "the routes adopted by an api" should {

    "not be served while written for the apis only and adopted by no api" in {
      val route = teamRoute()
      afterSyncs()
      served(route) mustBe false
      call(route).status mustBe 404
      // the admin api answers it as it is stored
      env.proxyState.rawRoute(route.id).map(_.apiOnly) mustBe Some(true)
      deleteRoute(route)
    }

    "be served with the plans of the published api that adopts them" in {
      val route = teamRoute()
      val api   = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      waitFor("the route adopted")(adoptedBy(route, api))
      call(route).status mustBe 401
      val key   = keyAuthorizedOn(api)
      call(route, Some(key)).status mustBe 200
      // the stored route is left as its team wrote it
      env.proxyState.rawRoute(route.id).flatMap(_.apiRef) mustBe None
      // and a new version of it, written by its team or its gitops source, stays adopted
      otoroshiApiCall("PUT", s"$routesPath/${route.id}", Some(route.copy(description = "v2").json)).futureValue._2 mustBe 200
      waitFor("the new version stored")(env.proxyState.rawRoute(route.id).exists(_.description == "v2"))
      waitFor("the new version adopted")(
        env.proxyState.route(route.id).exists(r => r.description == "v2" && r.apiRef.exists(_.id == api.id))
      )
      call(route).status mustBe 401
      call(route, Some(key)).status mustBe 200
      env.datastores.apiKeyDataStore.delete(key.clientId).futureValue
      deleteApi(api)
      deleteRoute(route)
    }

    "not be served while their api is not published" in {
      val route = teamRoute()
      val api   = newApi(ApiExternalRoutes(ids = Seq(route.id)), state = ApiStaging)
      createApi(api)
      afterSyncs()
      served(route) mustBe false
      call(route).status mustBe 404
      deleteApi(api)
      deleteRoute(route)
    }

    "not be served anymore once their api is deleted" in {
      val route = teamRoute()
      val api   = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      waitFor("the route adopted")(adoptedBy(route, api))
      deleteApi(api)
      waitFor("the route not served")(!served(route))
      call(route).status mustBe 404
      deleteRoute(route)
    }

    "be taken by the selector of the api" in {
      val tag   = s"users-api-${IdGenerator.lowerCaseToken(6)}"
      val route = teamRoute(tags = Seq(tag))
      val other = teamRoute(tags = Seq("another-api"))
      val api   = newApi(ApiExternalRoutes(selector = ApiRouteSelector(tags = Seq(tag))))
      createApi(api)
      waitFor("the route adopted")(adoptedBy(route, api))
      call(route).status mustBe 401
      served(other) mustBe false
      deleteApi(api)
      deleteRoute(route)
      deleteRoute(other)
    }

    "only be the routes written for the apis only" in {
      val route = teamRoute(apiOnly = false)
      val api   = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      afterSyncs()
      // served as its team wrote it, without the plans of the api
      env.proxyState.route(route.id).flatMap(_.apiRef) mustBe None
      call(route).status mustBe 200
      deleteApi(api)
      deleteRoute(route)
    }

    "only be the routes located in the tenant and the teams of the api" in {
      val elsewhere = teamRoute(location = EntityLocation(TenantId.default, Seq(TeamId("another-team"))))
      val api       = newApi(ApiExternalRoutes(ids = Seq(elsewhere.id)))
      createApi(api)
      afterSyncs()
      served(elsewhere) mustBe false
      // an api of both teams adopts it
      val both      = newApi(
        ApiExternalRoutes(ids = Seq(elsewhere.id)),
        location = EntityLocation(TenantId.default, Seq(TeamId.default, TeamId("another-team")))
      )
      deleteApi(api)
      createApi(both)
      waitFor("the route adopted")(adoptedBy(elsewhere, both))
      deleteApi(both)
      deleteRoute(elsewhere)
    }

    "be adopted by one api" in {
      val route    = teamRoute()
      val api      = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      val (body, status) =
        otoroshiApiCall("POST", apisPath, Some(newApi(ApiExternalRoutes(ids = Seq(route.id))).json)).futureValue
      status mustBe 400
      body.select("error").asString mustBe "external_route_conflict"
      body.select("error_description").asString must include(api.id)
      deleteApi(api)
      deleteRoute(route)
    }

    "turn away the apikeys of another api" in {
      val route = teamRoute()
      val api   = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      waitFor("the route adopted")(adoptedBy(route, api))
      // authorized on the api, but minted for another one
      val key   = keyAuthorizedOn(api, apiRef = Some(ApiRef("api_another_one", "plan_apikey", "subscription")))
      call(route, Some(key)).status mustBe 403
      env.datastores.apiKeyDataStore.delete(key.clientId).futureValue
      deleteApi(api)
      deleteRoute(route)
    }

    "not be adopted by the copy of their api" in {
      val route          = teamRoute()
      val api            = newApi(ApiExternalRoutes(ids = Seq(route.id)))
      createApi(api)
      val (body, status) = otoroshiApiCall("POST", s"$apisPath/${api.id}/duplicate", Some(Json.obj())).futureValue
      status mustBe 200
      val copyId         = body.select("id").asString
      val copy           = otoroshiApiCall("GET", s"$apisPath/$copyId").futureValue._1
      copy.select("external_routes").select("ids").as[Seq[String]] mustBe empty
      otoroshiApiCall("DELETE", s"$apisPath/$copyId").futureValue
      deleteApi(api)
      deleteRoute(route)
    }

    "be served as a copy behind the testing header by the draft of their api" in {
      val route   = teamRoute()
      val api     = newApi(ApiExternalRoutes.empty, state = ApiStaging)
      createApi(api)
      val testing = ApiTesting(enabled = true, headerValue = IdGenerator.lowerCaseToken(16))
      val draft   = Json.obj(
        "id"          -> api.id,
        "kind"        -> "api",
        "name"        -> api.name,
        "description" -> "",
        "content"     -> api.copy(externalRoutes = ApiExternalRoutes(ids = Seq(route.id)), testing = testing).json
      )
      otoroshiApiCall("POST", draftsPath, Some(draft)).futureValue._2 mustBe 201
      waitFor("the testing copy served")(env.proxyState.route(s"testing_route_${route.id}").isDefined)
      call(route).status mustBe 404
      call(route, headers = Seq(testing.headerKey -> testing.headerValue)).status mustBe 401
      otoroshiApiCall("DELETE", s"$draftsPath/${api.id}").futureValue
      deleteApi(api)
      deleteRoute(route)
    }
  }

  "the writer of an api adopting routes" should {

    "write in every team of the api" in {
      def user(teams: String*) = BackOfficeUser(
        randomId = "external-routes@otoroshi.io",
        name = "external-routes@otoroshi.io",
        email = "external-routes@otoroshi.io",
        profile = Json.obj(),
        authConfigId = "basic",
        simpleLogin = true,
        tags = Seq.empty,
        metadata = Map.empty,
        rights = UserRights(Seq(UserRight(TenantAccess("default:rw"), teams.map(team => TeamAccess(s"$team:rw"))))),
        adminEntityValidators = Map()
      )
      val location = EntityLocation(TenantId.default, Seq(TeamId("team-a"), TeamId("team-b")))
      val adopting = newApi(ApiExternalRoutes(selector = ApiRouteSelector(tags = Seq("any"))), location = location)
      Api.adoptsMoreThan(adopting, user("team-a")) mustBe true
      Api.adoptsMoreThan(adopting, user("team-a", "team-b")) mustBe false
      // the usual rights for an api that adopts nothing
      Api.adoptsMoreThan(adopting.copy(externalRoutes = ApiExternalRoutes.empty), user("team-a")) mustBe false
    }
  }
}
