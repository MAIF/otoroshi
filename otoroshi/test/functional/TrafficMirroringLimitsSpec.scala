package functional

import com.sun.net.httpserver.HttpServer
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.wrappers.RequestTransformerWrapper
import otoroshi.next.plugins.{NgTrafficMirroring, OverrideHost}
import otoroshi.plugins.mirror.{MirrorCalls, MirroringPlugin}
import play.api.http.Status
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt

// what the mirrored requests of a route can hold while the mirror is slow
class TrafficMirroringLimitsSpec extends PluginsTestSpecBase {

  // a mirror that only answers once released
  private class SlowMirror {
    val received         = new AtomicInteger(0)
    private val latch    = new CountDownLatch(1)
    private val executor = Executors.newCachedThreadPool()
    private val server   = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.setExecutor(executor)
    server.createContext(
      "/",
      exchange => {
        exchange.getRequestBody.readAllBytes()
        received.incrementAndGet()
        latch.await(60, TimeUnit.SECONDS)
        exchange.sendResponseHeaders(200, 2)
        exchange.getResponseBody.write("ok".getBytes)
        exchange.close()
      }
    )
    server.start()
    val url: String           = s"http://127.0.0.1:${server.getAddress.getPort}"
    def release(): Unit       = latch.countDown()
    def stop(): Unit          = {
      release()
      server.stop(0)
      executor.shutdownNow()
    }
  }

  private def withMirror(config: JsObject, legacy: Boolean = false)(f: (SlowMirror, NgRoute) => Any): Unit = {
    val mirror = new SlowMirror()
    val full   = Json.obj("to" -> mirror.url) ++ config
    val plugin = if (legacy) {
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[RequestTransformerWrapper],
        config = NgPluginInstanceConfig(
          Json.obj("plugin" -> s"cp:${classOf[MirroringPlugin].getName}", "MirroringPlugin" -> full)
        )
      )
    } else {
      NgPluginInstance(
        plugin = NgPluginHelper.pluginId[NgTrafficMirroring],
        config = NgPluginInstanceConfig(full)
      )
    }
    val route  = createLocalRoute(
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]), plugin),
      result = _ => Json.obj("backend" -> true)
    ).futureValue
    try f(mirror, route)
    finally {
      mirror.stop()
      deleteOtoroshiRoute(route).futureValue
    }
  }

  private def call(route: NgRoute, body: Option[String]): Future[Int] = {
    val request = ws
      .url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> "text/plain")
    body.fold(request.get())(b => request.post(b)).map(_.status)
  }

  private def eventually(what: String)(check: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 15000
    while (!check && System.currentTimeMillis() < deadline) await(100.millis)
    withClue(s"$what: ")(check mustBe true)
  }

  Seq(false, true).foreach { legacy =>
    val name = if (legacy) "the former mirroring plugin" else "the traffic mirroring plugin"

    name should {

      Seq(Some("mirror me"), None).foreach { body =>
        s"make a limited number of calls at the same time, ${if (body.isDefined) "with" else "without"} a body" in {
          withMirror(Json.obj("max_concurrent_calls" -> 2), legacy) { (mirror, route) =>
            Future.sequence((1 to 6).map(_ => call(route, body))).futureValue.toSet mustBe Set(Status.OK)
            eventually("the mirror is called")(mirror.received.get() == 2)
            await(1.second)
            mirror.received.get() mustBe 2
            MirrorCalls.runningFor(route.id) mustBe 2

            // the calls are given back once the mirror has answered
            mirror.release()
            eventually("the calls are over")(MirrorCalls.runningFor(route.id) == 0)
            call(route, body).futureValue mustBe Status.OK
            eventually("the mirror is called again")(mirror.received.get() == 3)
            eventually("the last call is over")(MirrorCalls.runningFor(route.id) == 0)
          }
        }
      }

      "not mirror a request with a body that is too large" in {
        withMirror(Json.obj("max_body_size" -> 1024), legacy) { (mirror, route) =>
          mirror.release()
          call(route, Some("x" * 200000)).futureValue mustBe Status.OK
          call(route, Some("x" * 1024)).futureValue mustBe Status.OK
          eventually("the small one is mirrored")(mirror.received.get() == 1)
          await(1.second)
          mirror.received.get() mustBe 1
          MirrorCalls.runningFor(route.id) mustBe 0
        }
      }

      "stop waiting for a mirror that does not answer" in {
        withMirror(Json.obj("timeout" -> 500), legacy) { (mirror, route) =>
          call(route, Some("mirror me")).futureValue mustBe Status.OK
          eventually("the mirror is called")(mirror.received.get() == 1)
          eventually("the call is over")(MirrorCalls.runningFor(route.id) == 0)
        }
      }
    }
  }
}
