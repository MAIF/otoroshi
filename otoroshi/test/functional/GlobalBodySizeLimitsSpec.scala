package functional

import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.time.{Seconds, Span}
import otoroshi.next.models.NgRoute
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{RequestBodyLengthLimiter, ResponseBodyLengthLimiter}
import play.api.libs.json.{JsArray, JsObject, Json}
import play.api.libs.ws.DefaultBodyReadables.readableAsString
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSBodyWritables.writeableOf_WsBody
import play.api.libs.ws.{SourceBody, WSAuthScheme, WSResponse}

import scala.concurrent.Promise

// the body size limits of the whole cluster, the body length limiters set as global plugins (#3011):
// sbt "testOnly functional.GlobalBodySizeLimitsSpec"
class GlobalBodySizeLimitsSpec extends PluginsTestSpecBase {

  private val requestLimiter  = NgPluginHelper.pluginId[RequestBodyLengthLimiter]
  private val responseLimiter = NgPluginHelper.pluginId[ResponseBodyLengthLimiter]

  private val bigBody = "x" * 100

  private def limiter(plugin: String, max: Long, fail: Boolean = true, enabled: Boolean = true): JsObject =
    Json.obj(
      "plugin"  -> plugin,
      "enabled" -> enabled,
      "debug"   -> false,
      "include" -> Json.arr(),
      "exclude" -> Json.arr(),
      "config"  -> Json.obj("max_length" -> max, "fail" -> fail)
    )

  // the global config is read and written through the admin api route: with a limit of a few bytes, it only works
  // because the limiters let that route through
  private def withGlobalLimiters[A](limiters: JsObject*)(f: => A): A = {
    def set(ng: Seq[JsObject]): Unit = {
      val config  = getOtoroshiConfig().futureValue
      val plugins = config.plugins.config.asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("ng" -> JsArray(ng))
      updateOtoroshiConfig(config.copy(plugins = config.plugins.copy(config = plugins))).futureValue
    }
    set(limiters)
    try f
    finally set(Seq.empty)
  }

  // a backend that keeps the body it receives
  private def recordingRoute(received: Promise[String]): NgRoute =
    createLocalRoute(
      result = req => {
        req.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).map(b => received.trySuccess(b.utf8String))
        Json.obj("ok" -> true)
      }
    ).futureValue

  private def bigResponseRoute(): NgRoute =
    createLocalRoute(jsonAPI = false, responseContentType = "text/plain", stringResult = _ => bigBody).futureValue

  private def post(route: NgRoute, body: String): WSResponse =
    ws.url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> "text/plain")
      .post(body)
      .futureValue

  private def get(route: NgRoute): WSResponse =
    ws.url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
      .get()
      .futureValue

  "the global body length limiters" should {

    "let the bodies under the limit through" in {
      val received = Promise[String]()
      val route    = recordingRoute(received)
      withGlobalLimiters(limiter(requestLimiter, 10)) {
        post(route, "small").status mustBe 200
        received.future.futureValue(Timeout(Span(10, Seconds))) mustBe "small"
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "reject a request body bigger than the limit with a 413" in {
      val received = Promise[String]()
      val route    = recordingRoute(received)
      withGlobalLimiters(limiter(requestLimiter, 10)) {
        val resp = post(route, bigBody)
        resp.status mustBe 413
        resp.body.toLowerCase must include("request entity too large")
        received.isCompleted mustBe false
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "not let a chunked request body bigger than the limit reach the backend whole" in {
      val received = Promise[String]()
      val route    = recordingRoute(received)
      withGlobalLimiters(limiter(requestLimiter, 10)) {
        val resp = ws
          .url(s"http://127.0.0.1:$port/api")
          .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> "text/plain")
          .withMethod("POST")
          .withBody(SourceBody(Source(bigBody.grouped(5).map(ByteString(_)).toList)))
          .execute()
          .futureValue
        logger.info(s"chunked request body over the limit: ${resp.status} ${resp.body.take(200)}")
        resp.status must not be 200
        await(scala.concurrent.duration.Duration(1, "second"))
        received.future.value.flatMap(_.toOption) must not be Some(bigBody)
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "truncate a request body bigger than the limit when asked to" in {
      val received = Promise[String]()
      val route    = recordingRoute(received)
      withGlobalLimiters(limiter(requestLimiter, 10, fail = false)) {
        post(route, bigBody).status mustBe 200
        received.future.futureValue(Timeout(Span(10, Seconds))) mustBe bigBody.take(10)
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "reject a response body bigger than the limit with a 413" in {
      val route = bigResponseRoute()
      get(route).body[String] mustBe bigBody
      withGlobalLimiters(limiter(responseLimiter, 10)) {
        get(route).status mustBe 413
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "truncate a response body bigger than the limit when asked to" in {
      val route = bigResponseRoute()
      withGlobalLimiters(limiter(responseLimiter, 10, fail = false)) {
        val resp = get(route)
        resp.status mustBe 200
        resp.body[String] mustBe bigBody.take(10)
      }
      deleteOtoroshiRoute(route).futureValue
    }

    "do nothing once disabled, keeping their sizes" in {
      val received = Promise[String]()
      val route    = recordingRoute(received)
      val big      = bigResponseRoute()
      withGlobalLimiters(
        limiter(requestLimiter, 10, enabled = false),
        limiter(responseLimiter, 10, enabled = false)
      ) {
        post(route, bigBody).status mustBe 200
        received.future.futureValue(Timeout(Span(10, Seconds))) mustBe bigBody
        get(big).body[String] mustBe bigBody
      }
      deleteOtoroshiRoute(route).futureValue
      deleteOtoroshiRoute(big).futureValue
    }

    "never limit the admin api" in {
      withGlobalLimiters(limiter(requestLimiter, 10), limiter(responseLimiter, 10)) {
        val resp = ws
          .url(s"http://127.0.0.1:$port/api/globalconfig")
          .withHttpHeaders("Host" -> "otoroshi-api.oto.tools")
          .withAuth("admin-api-apikey-id", "admin-api-apikey-secret", WSAuthScheme.BASIC)
          .get()
          .futureValue
        resp.status mustBe 200
        resp.body.length must be > 10
        (resp.json \ "plugins" \ "config" \ "ng").as[Seq[JsObject]].map(o => (o \ "plugin").as[String]) mustBe Seq(
          requestLimiter,
          responseLimiter
        )
      }
    }
  }
}
