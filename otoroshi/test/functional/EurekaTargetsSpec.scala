package functional

import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{EurekaServerSink, EurekaTarget, ExternalEurekaTarget}
import play.api.http.Status
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSBodyReadables.given

import scala.util.Try

// the plugins that route to the instances of an eureka app (#3030): sbt "testOnly functional.EurekaTargetsSpec"
class EurekaTargetsSpec extends PluginsTestSpecBase {

  // the backend standing for the instance of the eureka app
  private lazy val instance = TargetService
    .jsonFull(None, "/", _ => (Status.OK, Json.obj("from" -> "eureka-instance"), List.empty))
    .await()

  // an external eureka server that knows FOO_APP only
  private lazy val eureka = TargetService
    .jsonFull(
      None,
      "/",
      req =>
        if (req.uri.path.toString.endsWith("/apps/FOO_APP"))
          (
            Status.OK,
            Json.obj("application" -> Json.obj("name" -> "FOO_APP", "instance" -> Json.arr(instanceJson("FOO_APP")))),
            List.empty
          )
        else (Status.NOT_FOUND, Json.obj("error" -> "unknown app"), List.empty)
    )
    .await()

  override def afterAll(): Unit = {
    Try(eureka.stop())
    Try(instance.stop())
    super.afterAll()
  }

  private def instanceJson(app: String): JsObject = Json.obj(
    "instanceId"                    -> s"${app.toLowerCase}-1",
    "hostName"                      -> "127.0.0.1",
    "app"                           -> app,
    "ipAddr"                        -> "127.0.0.1",
    "status"                        -> "UP",
    "overriddenStatus"              -> "UNKNOWN",
    "port"                          -> Json.obj("$" -> instance.port, "@enabled" -> "true"),
    "securePort"                    -> Json.obj("$" -> 443, "@enabled" -> false),
    "metadata"                      -> Json.obj(),
    "homePageUrl"                   -> s"http://127.0.0.1:${instance.port}/",
    "statusPageUrl"                 -> s"http://127.0.0.1:${instance.port}/info",
    "healthCheckUrl"                -> s"http://127.0.0.1:${instance.port}/health",
    "vipAddress"                    -> app.toLowerCase,
    "secureVipAddress"              -> app.toLowerCase,
    "isCoordinatingDiscoveryServer" -> "false",
    "lastUpdatedTimestamp"          -> "1700000000000",
    "lastDirtyTimestamp"            -> "1700000000000"
  )

  // a route whose own backend is not the instance of the eureka app
  private def targetRoute(plugin: String, config: JsObject): NgRoute =
    createLocalRoute(
      Seq(NgPluginInstance(plugin = plugin, config = NgPluginInstanceConfig(config))),
      result = _ => Json.obj("from" -> "route-backend")
    ).futureValue

  private def call(route: NgRoute): (Int, JsValue) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
      .get()
      .futureValue
    (resp.status, Try(Json.parse(resp.body[String])).getOrElse(JsNull))
  }

  "the internal eureka server plugin" should {

    "route to the instances registered on the eureka server of otoroshi" in {
      val server = createLocalRoute(Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[EurekaServerSink]))).futureValue
      val registration = ws
        .url(s"http://127.0.0.1:$port/eureka/apps/FOO_APP")
        .withHttpHeaders("Host" -> server.frontend.domains.head.domain, "Content-Type" -> "application/json")
        .post(Json.stringify(Json.obj("instance" -> instanceJson("FOO_APP"))))
        .futureValue
      registration.status mustBe Status.NO_CONTENT

      val route = targetRoute(
        NgPluginHelper.pluginId[EurekaTarget],
        Json.obj("eureka_server" -> server.id, "eureka_app" -> "FOO_APP")
      )
      call(route) mustBe (Status.OK, Json.obj("from" -> "eureka-instance"))

      deleteOtoroshiRoute(route).futureValue
      deleteOtoroshiRoute(server).futureValue
    }
  }

  "the external eureka server plugin" should {

    "route the first call to the instances of the app" in {
      val route = targetRoute(
        NgPluginHelper.pluginId[ExternalEurekaTarget],
        Json.obj("service_url_default_zone" -> s"http://127.0.0.1:${eureka.port}/eureka", "eureka_app" -> "FOO_APP")
      )
      call(route) mustBe (Status.OK, Json.obj("from" -> "eureka-instance"))

      deleteOtoroshiRoute(route).futureValue
    }

    "answer an error when the eureka server does not know the app" in {
      val route = targetRoute(
        NgPluginHelper.pluginId[ExternalEurekaTarget],
        Json.obj("service_url_default_zone" -> s"http://127.0.0.1:${eureka.port}/eureka", "eureka_app" -> "BAR_APP")
      )
      call(route)._1 mustBe Status.BAD_REQUEST

      deleteOtoroshiRoute(route).futureValue
    }
  }
}
