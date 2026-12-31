package functional

import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*

// what the apikeys made for the callers of a route are authorized on: sbt "testOnly functional.ApikeysMadeOnTheFlySpec"
class ApikeysMadeOnTheFlySpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val here  = EntityLocation(TenantId("one"), Seq(TeamId("default")))
  private val other = EntityLocation(TenantId("two"), Seq(TeamId("default")))

  private def fakeRoute(id: String, location: EntityLocation, plugins: NgPlugins = NgPlugins.empty, port: Int = 1): NgRoute =
    NgFakeRoute.route(id).copy(
      location = location,
      groups = Seq("a-group-here", "a-group-there"),
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
      backend = NgBackend.empty.copy(targets = Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = port, tls = false))),
      plugins = plugins
    )

  // the apikey made for a caller of a route, with a template
  private def made(id: String, template: JsObject, config: JsObject = Json.obj()): ApiKey = {
    val backend = TargetService.full(None, "/", "application/json", _ => (200, "{}", List.empty)).await()
    val slot    = NgPluginInstance(
      plugin = NgPluginHelper.pluginId[NgExpressionApikeyExtractor],
      config = NgPluginInstanceConfig(
        Json.obj("expression" -> id, "client_id_prefix" -> "made_", "create_if_missing" -> true, "apikey" -> template) ++ config
      )
    )
    val route   = fakeRoute(id, here, NgPlugins(Seq(slot)), backend.port)
    createOtoroshiRoute(route).futureValue._2 mustBe 201
    try {
      ws.url(s"http://127.0.0.1:$port/").withHttpHeaders("Host" -> s"$id.oto.tools").get().futureValue.status mustBe 200
      await(scala.concurrent.duration.DurationInt(500).millis)
      env.datastores.apiKeyDataStore
        .findAll()(using env.otoroshiExecutionContext, env)
        .futureValue
        .find(_.clientId.endsWith(s"made_$id"))
        .get
    } finally {
      deleteOtoroshiRoute(route).futureValue
      backend.stop()
    }
  }

  private def template(entities: EntityIdentifier*): JsObject =
    Json.obj("authorizedEntities" -> JsArray(entities.map(_.json)))

  "an apikey made for a caller" should {
    "be authorized on the route by default" in {
      made("by-default", Json.obj()).authorizedEntities mustBe Seq(RouteIdentifier("by-default"))
    }
    "be authorized on the entities of the organization of the route" in {
      val near = fakeRoute("a-route-here", here)
      // the id of an api here, and of a route there
      val api  = Api.format
        .reads(env.datastores.apiDataStore.template(env).json.asObject ++ here.jsonWithKey ++ Json.obj("id" -> "a-route-there"))
        .get
      val far  = fakeRoute("a-route-there", other)
      val groups = Seq(
        ServiceGroup("a-group-here", "a-group-here", location = here),
        ServiceGroup("a-group-there", "a-group-there", location = other),
        ServiceGroup("a-group-everywhere", "a-group-everywhere", location = here.copy(tenant = TenantId.all))
      )
      Seq(near, far).foreach(r => createOtoroshiRoute(r).futureValue._2 mustBe 201)
      env.datastores.apiDataStore.set(api)(using env.otoroshiExecutionContext, env).futureValue
      groups.foreach(g => env.datastores.serviceGroupDataStore.set(g)(using env.otoroshiExecutionContext, env).futureValue)
      await(scala.concurrent.duration.DurationInt(2).seconds)
      made(
        "named",
        template(
          RouteIdentifier(near.id),
          RouteIdentifier(far.id),
          ServiceDescriptorIdentifier(far.id),
          ApiIdentifier(far.id),
          ServiceGroupIdentifier("a-group-here"),
          ServiceGroupIdentifier("a-group-there"),
          ServiceGroupIdentifier("a-group-everywhere"),
          ServiceGroupIdentifier("default"),
          RouteIdentifier("an-unknown-route"),
          ApiIdentifier("an-unknown-api")
        )
      ).authorizedEntities mustBe Seq(
        RouteIdentifier(near.id),
        ServiceGroupIdentifier("a-group-here"),
        ServiceGroupIdentifier("a-group-everywhere")
      )
      env.datastores.apiDataStore.delete(api.id)(using env.otoroshiExecutionContext, env).futureValue
      groups.foreach(g => env.datastores.serviceGroupDataStore.delete(g.id)(using env.otoroshiExecutionContext, env).futureValue)
      Seq(near, far).foreach(r => deleteOtoroshiRoute(r).futureValue)
    }
    "not be an apikey of the admin api" in {
      val metadata = Json.obj(
        ApiKey.accessRightsMetadataKey       -> """[{"tenant":"*:rw","teams":["*:rw"]}]""",
        PersonalAdminApikey.ownerMetadataKey -> "admin@otoroshi.io",
        "foo"                                -> "bar"
      )
      val apikey   = made(
        "admin-api",
        template(
          ServiceGroupIdentifier(env.backOfficeGroupId),
          RouteIdentifier(env.backOfficeServiceId),
          ServiceDescriptorIdentifier(env.backOfficeServiceId)
        ) ++ Json.obj("metadata" -> metadata, "allowClientIdOnly" -> true)
      )
      apikey.authorizedEntities mustBe Seq(RouteIdentifier("admin-api"))
      apikey.metadata.get("foo") mustBe Some("bar")
      apikey.metadata.keySet.intersect(Set(ApiKey.accessRightsMetadataKey, PersonalAdminApikey.ownerMetadataKey)) mustBe empty
      ws.url(s"http://127.0.0.1:$port/api/routes")
        .withHttpHeaders("Host" -> "otoroshi-api.oto.tools", "Otoroshi-Client-Id" -> apikey.clientId, "Otoroshi-Client-Secret" -> apikey.clientSecret)
        .get()
        .futureValue
        .status must not be 200
    }
    "not be a consumer of an api of another organization" in {
      val apikey = made("another-api", Json.obj(), Json.obj("api_id" -> "an-api-there", "plan_id" -> "a-plan"))
      apikey.authorizedEntities mustBe Seq(RouteIdentifier("another-api"))
      apikey.apiRef mustBe None
    }
  }
}
