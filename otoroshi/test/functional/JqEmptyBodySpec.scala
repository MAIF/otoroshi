package functional

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.apache.pekko.http.scaladsl.model.{HttpHeader, HttpRequest}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.slf4j.LoggerFactory
import otoroshi.next.models.*
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import play.api.http.Status
import play.api.libs.json.{JsNull, JsObject, Json}
import play.api.libs.ws.WSBodyReadables.given
import play.api.libs.ws.WSBodyWritables.given

import scala.jdk.CollectionConverters.*

// java-jq cannot take an empty input (jna refuses to allocate its 0 bytes native buffer), and jq outputs nothing on it
// anyway: the jq plugins let an empty body through untouched instead of failing the request with the generic error of
// the engine, which now logs the failures of the response transformers. sbt "testOnly functional.JqEmptyBodySpec"
class JqEmptyBodySpec extends PluginsTestSpecBase {

  private val usernameFilter = "{username: .user.name}"

  private def backend(status: Int, contentType: String, body: String, chunked: Boolean = false): TargetService = {
    new TargetService(
      TargetService.freePort,
      None,
      "/",
      contentType,
      (_: HttpRequest) =>
        (status, body, if (chunked) Some(Source.empty[ByteString]) else None, List.empty[HttpHeader])
    ).await()
  }

  private def localRoute(target: TargetService, plugins: Seq[NgPluginInstance]): NgRoute = {
    createLocalRoute(
      plugins,
      target = Some(NgTarget(id = "local.target", hostname = "127.0.0.1", port = target.port, tls = false))
    ).futureValue
  }

  private def jqResponse(filter: String): NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[JQResponse],
    config = NgPluginInstanceConfig(JQResponseConfig(filter = filter).json.as[JsObject])
  )

  private def get(route: NgRoute) = ws
    .url(s"http://127.0.0.1:$port/api")
    .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
    .get()
    .futureValue

  private def postWithoutBody(route: NgRoute) = ws
    .url(s"http://127.0.0.1:$port/api")
    .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
    .post("")
    .futureValue

  "The JQResponse plugin" should {

    "let an empty response body through untouched" in {
      val target = backend(Status.BAD_REQUEST, "application/json", "")
      val route  = localRoute(target, Seq(jqResponse(usernameFilter)))
      val resp   = get(route)
      resp.status mustBe Status.BAD_REQUEST
      resp.body[String] mustBe ""
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }

    "let an empty chunked response body through untouched" in {
      val target = backend(Status.BAD_REQUEST, "application/json", "", chunked = true)
      val route  = localRoute(target, Seq(jqResponse(usernameFilter)))
      val resp   = get(route)
      resp.status mustBe Status.BAD_REQUEST
      resp.body[String] mustBe ""
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }

    "answer its own error on a non json response body" in {
      val target = backend(Status.BAD_REQUEST, "text/plain", "The request content was malformed")
      val route  = localRoute(target, Seq(jqResponse(usernameFilter)))
      val resp   = get(route)
      resp.status mustBe Status.INTERNAL_SERVER_ERROR
      (resp.json \ "error").as[String] mustBe "error while transforming response body"
      (resp.json \ "details").as[Seq[String]] must not be empty
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }

    "transform a json response body" in {
      val target = backend(Status.OK, "application/json", Json.obj("user" -> Json.obj("name" -> "Julien")).toString)
      val route  = localRoute(target, Seq(jqResponse(usernameFilter)))
      val resp   = get(route)
      resp.status mustBe Status.OK
      resp.json mustBe Json.obj("username" -> "Julien")
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }
  }

  "The JQRequest plugin" should {

    "let an empty request body through untouched" in {
      val route = createRouteWithExternalTarget(
        Seq(
          NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[JQRequest],
            config = NgPluginInstanceConfig(JQRequestConfig(filter = usernameFilter).json.as[JsObject])
          )
        )
      ).futureValue
      val resp  = postWithoutBody(route)
      resp.status mustBe Status.OK
      (resp.json \ "method").as[String] mustBe "POST"
      (resp.json \ "body").get mustBe JsNull
      deleteOtoroshiRoute(route).futureValue
    }
  }

  "The JQ plugin" should {

    "let an empty response body through untouched" in {
      val target = backend(Status.BAD_REQUEST, "application/json", "")
      val route  = localRoute(
        target,
        Seq(
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[JQ],
            config = NgPluginInstanceConfig(JQConfig(request = ".", response = usernameFilter).json.as[JsObject])
          )
        )
      )
      val resp   = get(route)
      resp.status mustBe Status.BAD_REQUEST
      resp.body[String] mustBe ""
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }

    "let an empty request body through untouched" in {
      val route = createRouteWithExternalTarget(
        Seq(
          NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[JQ],
            config = NgPluginInstanceConfig(JQConfig(request = usernameFilter, response = ".").json.as[JsObject])
          )
        )
      ).futureValue
      val resp  = postWithoutBody(route)
      resp.status mustBe Status.OK
      (resp.json \ "method").as[String] mustBe "POST"
      (resp.json \ "body").get mustBe JsNull
      deleteOtoroshiRoute(route).futureValue
    }
  }

  "The proxy engine" should {

    "log the failure of a response transformer" in {
      val engineLogger = LoggerFactory.getLogger("otoroshi-next-gen-proxy-engine").asInstanceOf[ch.qos.logback.classic.Logger]
      val logs         = new ListAppender[ILoggingEvent]()
      logs.start()
      engineLogger.addAppender(logs)
      val target       = backend(Status.OK, "application/json", Json.obj("foo" -> "bar").toString)
      def transformer(throws: Boolean) = NgPluginInstance(
        plugin = NgPluginHelper.pluginId[ThrowingTransformer],
        config = NgPluginInstanceConfig(Json.obj("throws" -> (if (throws) "transform-response" else "none")))
      )
      // a single response transformer and a chain of them are run by two different paths of the engine
      val chains       = Seq(Seq(transformer(true)), Seq(transformer(false), transformer(true)))
      try {
        chains.foreach { chain =>
          logs.list.clear()
          val route = localRoute(target, chain)
          val resp  = get(route)
          resp.status mustBe Status.INTERNAL_SERVER_ERROR
          resp.body[String] must include("an error happened during response-transformation plugins phase")
          val failures = logs.list.asScala.toList.filter { event =>
            event.getLevel == ch.qos.logback.classic.Level.ERROR &&
            event.getFormattedMessage.startsWith(
              s"plugin '${NgPluginHelper.pluginId[ThrowingTransformer]}' failed during the response-transformation phase on route '${route.name}' (${route.id})"
            )
          }
          failures must have size 1
          Option(failures.head.getThrowableProxy).map(_.getMessage) mustBe Some("plugin throwing in transform-response")
          deleteOtoroshiRoute(route).futureValue
        }
      } finally {
        engineLogger.detachAppender(logs)
        target.stop()
      }
    }
  }
}
