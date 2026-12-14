package functional

import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.util.ByteString
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.time.{Seconds, Span}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{NgTrafficMirroring, NgTrafficMirroringConfig, OverrideHost}
import otoroshi.plugins.mirror.MirroringPluginConfig
import play.api.http.Status
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Promise
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// the bodies the traffic mirroring plugin sends to the mirror target (#3029): sbt "testOnly functional.TrafficMirroringBodySpec"
class TrafficMirroringBodySpec extends PluginsTestSpecBase {

  // a backend that keeps the bodies it receives
  private class Recorder {
    val bodies = new ConcurrentLinkedQueue[String]()
    val first  = Promise[String]()
    def record(req: HttpRequest): Unit =
      req.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map { body =>
        bodies.add(body.utf8String)
        first.trySuccess(body.utf8String)
      }
  }

  private def mirroredRoute(backend: Recorder, mirror: NgRoute): NgRoute =
    createLocalRoute(
      Seq(
        NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
        NgPluginInstance(
          plugin = NgPluginHelper.pluginId[NgTrafficMirroring],
          config = NgPluginInstanceConfig(
            NgTrafficMirroringConfig(
              legacy = MirroringPluginConfig(
                Json.obj(
                  "to"               -> s"http://127.0.0.1:$port",
                  "headers"          -> Map("Host" -> mirror.frontend.domains.head.domain),
                  "enabled"          -> true,
                  "capture_response" -> false,
                  "generate_events"  -> false
                )
              )
            ).json.as[JsObject]
          )
        )
      ),
      result = req => {
        backend.record(req)
        Json.obj("backend" -> true)
      }
    ).futureValue

  private def mirrorRoute(target: Recorder): NgRoute =
    createLocalRoute(
      result = req => {
        target.record(req)
        Json.obj("mirror" -> true)
      }
    ).futureValue

  "the traffic mirroring plugin" should {

    "send the body of the request to the mirror target, once" in {
      val backend = new Recorder()
      val target  = new Recorder()
      val mirror  = mirrorRoute(target)
      val route   = mirroredRoute(backend, mirror)
      val body    = Json.stringify(Json.obj("message" -> "mirror me", "padding" -> ("x" * 64 * 1024)))

      val resp = ws
        .url(s"http://127.0.0.1:$port/api")
        .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> "application/json")
        .post(body)
        .futureValue

      resp.status mustBe Status.OK
      backend.first.future.futureValue(Timeout(Span(20, Seconds))) mustBe body
      target.first.future.futureValue(Timeout(Span(20, Seconds))) mustBe body
      await(2.seconds)
      target.bodies.asScala.toSeq mustBe Seq(body)

      deleteOtoroshiRoute(route).futureValue
      deleteOtoroshiRoute(mirror).futureValue
    }

    "mirror a request without body, once" in {
      val backend = new Recorder()
      val target  = new Recorder()
      val mirror  = mirrorRoute(target)
      val route   = mirroredRoute(backend, mirror)

      val resp = ws
        .url(s"http://127.0.0.1:$port/api")
        .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
        .get()
        .futureValue

      resp.status mustBe Status.OK
      target.first.future.futureValue(Timeout(Span(20, Seconds))) mustBe ""
      await(2.seconds)
      target.bodies.asScala.toSeq mustBe Seq("")

      deleteOtoroshiRoute(route).futureValue
      deleteOtoroshiRoute(mirror).futureValue
    }
  }
}
