package functional

import otoroshi.next.models.{NgPluginInstance, NgRoute}
import otoroshi.next.plugins.EurekaServerSink
import otoroshi.next.plugins.api.NgPluginHelper
import play.api.http.Status
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSBodyReadables.given

import scala.concurrent.duration.*

// the ids the internal eureka server accepts: sbt "testOnly functional.EurekaServerSpec"
class EurekaServerSpec extends PluginsTestSpecBase {

  private lazy val server: NgRoute =
    createLocalRoute(Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[EurekaServerSink]))).futureValue

  private def call(method: String, path: String, body: Option[JsValue] = None): (Int, String) = {
    val request = ws
      .url(s"http://127.0.0.1:$port/eureka$path")
      .withHttpHeaders("Host" -> server.frontend.domains.head.domain, "Content-Type" -> "application/json")
      .withMethod(method)
    val resp    = body.fold(request)(b => request.withBody(Json.stringify(b))).execute().futureValue
    (resp.status, resp.body[String])
  }

  private def instance(id: String): JsObject =
    Json.obj("instance" -> Json.obj("instanceId" -> id, "app" -> "ORDERS", "vipAddress" -> "orders"))

  "The internal eureka server" should {

    "serve the usual ids" in {
      Seq("host.local:orders-api:8080", "i-0a1b2c3d", "ORDERS_1").foreach { id =>
        call("POST", "/apps/ORDERS", Some(instance(id)))._1 mustBe Status.NO_CONTENT
        call("GET", s"/instances/$id")._1 mustBe Status.OK
        call("PUT", s"/apps/ORDERS/$id")._1 mustBe Status.OK
        call("PUT", s"/apps/ORDERS/$id/status?value=OUT_OF_SERVICE")._1 mustBe Status.OK
        call("PUT", s"/apps/ORDERS/$id/metadata?a=b")._1 mustBe Status.OK
      }
      call("GET", "/apps/")._2 must include("host.local:orders-api:8080")
      call("GET", "/vips/orders")._1 mustBe Status.OK
      call("DELETE", "/apps/ORDERS/ORDERS_1")._1 mustBe Status.OK
      call("GET", "/instances/ORDERS_1")._1 mustBe Status.NOT_FOUND
    }

    "read the ids of a path that are url encoded" in {
      call("POST", "/apps/ORDERS", Some(instance("host:orders:1")))._1 mustBe Status.NO_CONTENT
      call("GET", "/instances/host%3Aorders%3A1")._1 mustBe Status.OK
      call("PUT", "/apps/ORDERS/host%3Aorders%3A1")._1 mustBe Status.OK
      call("GET", "/instances/unknown%3Aorders")._1 mustBe Status.NOT_FOUND
    }

    "refuse the other ones" in {
      Seq("*", "a*", "(a+)+$", "a%7Cb", "a%20b", "a%2Fb", "%2A", "a" * 257).foreach { id =>
        withClue(s"id '$id': ") {
          call("GET", s"/instances/$id")._1 mustBe Status.BAD_REQUEST
          call("GET", s"/apps/$id")._1 mustBe Status.BAD_REQUEST
          call("POST", s"/apps/$id", Some(instance("ok")))._1 mustBe Status.BAD_REQUEST
          call("PUT", s"/apps/ORDERS/$id")._1 mustBe Status.BAD_REQUEST
          call("PUT", s"/apps/$id/ok")._1 mustBe Status.BAD_REQUEST
          call("DELETE", s"/apps/ORDERS/$id")._1 mustBe Status.BAD_REQUEST
        }
      }
      Seq("", "a b", "a*", "a" * 257, "a\n").foreach { id =>
        withClue(s"id '$id': ")(call("POST", "/apps/ORDERS", Some(instance(id)))._1 mustBe Status.BAD_REQUEST)
      }
    }

    "find an instance in a short time whatever the ids" in {
      call("POST", "/apps/ORDERS", Some(instance("a" * 200)))._1 mustBe Status.NO_CONTENT
      val start = System.nanoTime()
      call("GET", "/instances/" + "a*" * 60 + "b")._1 mustBe Status.BAD_REQUEST
      (System.nanoTime() - start).nanos.toMillis must be < 3000L
    }
  }

  override def afterAll(): Unit = {
    deleteOtoroshiRoute(server).futureValue
    super.afterAll()
  }
}
