package functional

import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgPlugins, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.wrappers.{PreRoutingWrapper, RequestSinkWrapper}
import otoroshi.next.plugins.{NgDiscoverySelfRegistrationSink, NgDiscoveryTargetsSelector}
import otoroshi.plugins.discovery.*
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSBodyReadables.given

import scala.concurrent.duration.*
import scala.util.Try

// who can register a target through the global endpoints, and for which routes:
// sbt "testOnly functional.DiscoveryEndpointsSpec"
class DiscoveryEndpointsSpec extends PluginsTestSpecBase {

  private val host   = "discovery-endpoints.oto.tools"
  private val secret = "discovery-secret"

  override def afterAll(): Unit = {
    set(Seq.empty)
    super.afterAll()
  }

  private def set(plugins: Seq[NgPluginInstance]): Unit = {
    val current = env.datastores.globalConfigDataStore.latest()
    val config  = current.plugins.copy(enabled = true, config = Json.obj("ng" -> NgPlugins(plugins).json))
    env.datastores.globalConfigDataStore.set(current.copy(plugins = config)).futureValue
    await(3.seconds)
  }

  private def current(config: JsObject): NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[NgDiscoverySelfRegistrationSink],
    config = NgPluginInstanceConfig(Json.obj("hosts" -> Json.arr(host)) ++ config)
  )

  private def former(config: JsObject): NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[RequestSinkWrapper],
    config = NgPluginInstanceConfig(
      Json.obj(
        "plugin"                    -> NgPluginHelper.pluginId[DiscoverySelfRegistrationSink],
        "DiscoverySelfRegistration" -> (Json.obj("hosts" -> Json.arr(host)) ++ config)
      )
    )
  )

  private def newRoute(plugins: NgPluginInstance*): NgRoute =
    createLocalRoute(plugins).futureValue

  private def selector: NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[NgDiscoveryTargetsSelector])

  private def formerSelector: NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[PreRoutingWrapper],
    config = NgPluginInstanceConfig(Json.obj("plugin" -> NgPluginHelper.pluginId[DiscoveryTargetsSelector]))
  )

  private def call(method: String, path: String, body: String = "", credentials: Option[String] = None): (Int, JsValue) = {
    val headers = Seq("Host" -> host, "Content-Type" -> "application/json") ++ credentials.map("Authorization" -> _)
    val resp    = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(headers*)
      .withMethod(method)
      .withBody(body)
      .execute()
      .futureValue
    (resp.status, Try(Json.parse(resp.body[String])).getOrElse(JsNull))
  }

  private def target(serviceId: String): String =
    Json.stringify(Json.obj("serviceId" -> serviceId, "host" -> "127.0.0.1:1234", "scheme" -> "http"))

  private def targetsOf(route: NgRoute): Seq[String] =
    DiscoveryHelper.getTargetsFor(route.id, SelfRegistrationConfig(Json.obj())).futureValue.map(_._2.host)

  private val bearer = Some(s"Bearer $secret")

  Seq[(String, JsObject => NgPluginInstance)]("current" -> current, "former" -> former).foreach { case (name, sink) =>
    s"The $name global self registration endpoints" should {

      "ask for their secret" in {
        set(Seq(sink(Json.obj("secret" -> secret))))
        val route = newRoute(selector)
        await(1.second)
        Seq(None, Some("Bearer other"), Some(secret), Some(s"Basic $secret"), Some("Bearer ")).foreach { credentials =>
          withClue(s"$credentials: ") {
            call("POST", "/discovery/_register", target(route.id), credentials)._1 mustBe 401
            call("POST", "/discovery/registration_a/_heartbeat", "", credentials)._1 mustBe 401
            call("DELETE", "/discovery/registration_a/_unregister", "", credentials)._1 mustBe 401
          }
        }
        targetsOf(route) mustBe empty

        val (status, body) = call("POST", "/discovery/_register", target(route.id), bearer)
        status mustBe 200
        (body \ "serviceId").as[String] mustBe route.id
        val id             = (body \ "registrationId").as[String]
        targetsOf(route) mustBe Seq("127.0.0.1:1234")
        call("POST", s"/discovery/$id/_heartbeat", "", bearer)._1 mustBe 200
        call("DELETE", s"/discovery/$id/_unregister", "", bearer)._1 mustBe 200
        targetsOf(route) mustBe empty
        deleteOtoroshiRoute(route).futureValue
      }

      "only register for the routes that use the service discovery" in {
        set(Seq(sink(Json.obj("secret" -> secret))))
        val routes = Seq(newRoute(selector), newRoute(formerSelector), newRoute(), newRoute(selector.copy(enabled = false)))
        await(1.second)
        routes.map(r => call("POST", "/discovery/_register", target(r.id), bearer)._1) mustBe Seq(200, 200, 403, 403)
        call("POST", "/discovery/_register", target("unknown"), bearer)._1 mustBe 403
        call("POST", "/discovery/_register", target("*"), bearer)._1 mustBe 403
        call("POST", "/discovery/_register", "{}", bearer)._1 mustBe 400
        call("POST", "/discovery/_register", "not json", bearer)._1 mustBe 400
        routes.foreach(r => deleteOtoroshiRoute(r).futureValue)
      }

      "only register for the routes of its settings when there are some" in {
        val routes = Seq(newRoute(selector), newRoute(selector))
        set(Seq(sink(Json.obj("secret" -> secret, "routes" -> Json.arr(routes.head.id)))))
        routes.map(r => call("POST", "/discovery/_register", target(r.id), bearer)._1) mustBe Seq(200, 403)
        routes.foreach(r => deleteOtoroshiRoute(r).futureValue)
      }

      "limit the size and the number of the registrations" in {
        val route = newRoute(selector)
        set(Seq(sink(Json.obj("secret" -> secret, "registrationTtl" -> 60000))))
        val large = Json.stringify(Json.obj("serviceId" -> route.id, "host" -> "a" * (70 * 1024)))
        call("POST", "/discovery/_register", large, bearer)._1 mustBe 413
        val key   = s"${env.storageRoot}:service-discovery:registrations:${route.id}"
        val value = Json.stringify(Json.obj("serviceId" -> route.id, "registrationId" -> "registration_a"))
        (1 to 999).foreach(i => env.datastores.redis.set(s"$key:registration_$i", value, pxMilliseconds = Some(60000L)).futureValue)
        call("POST", "/discovery/_register", target(route.id), bearer)._1 mustBe 200
        call("POST", "/discovery/_register", target(route.id), bearer)._1 mustBe 429
        deleteOtoroshiRoute(route).futureValue
      }

      "still work without a secret" in {
        set(Seq(sink(Json.obj())))
        val route = newRoute(selector)
        await(1.second)
        call("POST", "/discovery/_register", target(route.id))._1 mustBe 200
        call("POST", "/discovery/_unknown")._1 mustBe 404
        deleteOtoroshiRoute(route).futureValue
      }
    }
  }
}
