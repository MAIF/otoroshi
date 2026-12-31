package functional

import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import org.apache.pekko.http.scaladsl.model.ws.{BinaryMessage, TextMessage}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute, NgTarget}
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.*
import otoroshi.next.tunnel.TunnelActor
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.http.{Bodies, BodyTooLargeException}
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.libs.ws.DefaultBodyReadables.readableAsString
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSBodyWritables.writeableOf_WsBody
import play.api.libs.ws.{SourceBody, WSResponse}
import play.api.mvc.{Result, Results}
import play.api.test.FakeRequest

import java.net.InetSocketAddress
import scala.concurrent.{ExecutionContext, Future}
import scala.reflect.ClassTag

// the size of the bodies the plugins read whole in memory: sbt "testOnly functional.BodiesInMemorySpec"
class BodiesInMemorySpec extends PluginsTestSpecBase {

  private val maxRequest  = 2048
  private val maxResponse = 4096

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString(s"""
      |otoroshi.options.maxRequestBodyInMemory = $maxRequest
      |otoroshi.options.maxResponseBodyInMemory = $maxResponse
      |""".stripMargin)
  )

  private def json(size: Int): String = Json.obj("data" -> "x" * size).stringify

  private def plugin[A](config: JsObject)(using ct: ClassTag[A]): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[A], config = NgPluginInstanceConfig(config))

  private def post(route: NgRoute, body: String, contentType: String = "application/json"): WSResponse =
    ws.url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> contentType)
      .post(body)
      .futureValue

  private def get(route: NgRoute): WSResponse =
    ws.url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders("Host" -> route.frontend.domains.head.domain)
      .get()
      .futureValue

  // a backend that answers with the size of what it receives
  private def withSizeRoute[A](plugins: NgPluginInstance*)(f: NgRoute => A): A = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange => {
        val size   = exchange.getRequestBody.readAllBytes().length
        val answer = Json.obj("size" -> size).stringify.getBytes
        exchange.getResponseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, answer.length)
        exchange.getResponseBody.write(answer)
        exchange.close()
      }
    )
    server.start()
    val target = NgTarget(id = "size", hostname = "127.0.0.1", port = server.getAddress.getPort, tls = false)
    val route  = createLocalRoute(plugins, target = Some(target)).futureValue
    try f(route)
    finally {
      deleteOtoroshiRoute(route).futureValue
      server.stop(0)
    }
  }

  private def withAnswer[A](answer: => String, contentType: String, plugins: NgPluginInstance*)(f: NgRoute => A): A = {
    val route = createLocalRoute(
      plugins,
      jsonAPI = false,
      responseContentType = contentType,
      stringResult = _ => answer
    ).futureValue
    try f(route)
    finally deleteOtoroshiRoute(route).futureValue
  }

  private def refused(response: WSResponse, status: Int, cause: String): Unit = {
    withClue(s"${response.body[String].take(300)}: ") {
      response.status mustBe status
      response.body[String] must include(cause)
    }
  }

  private val requestCause  = "the body of the request is too large"
  private val responseCause = "the body of the response is too large"

  "a body a plugin reads whole in memory" should {

    Seq[(String, NgPluginInstance)](
      "jq"          -> plugin[JQRequest](Json.obj("filter" -> ".")),
      "json schema" -> plugin[JsonSchemaRequestValidator](Json.obj("schema" -> """{"type":"object"}""")),
      "json to xml" -> plugin[JsonToXmlRequest](Json.obj("filter" -> ".")),
      "regex"       -> plugin[RegexRequestBodyRewriter](
        Json.obj("content_types" -> Json.arr("application/json"), "rules" -> Json.arr())
      )
    ).foreach { case (name, instance) =>
      s"have a maximum size in a request ($name)" in {
        withSizeRoute(instance) { route =>
          val small = post(route, json(100))
          withClue(s"${small.body[String]}: ") {
            small.status mustBe 200
            (small.json \ "size").as[Long] must be > 100L
          }
          refused(post(route, json(maxRequest)), 413, requestCause)
          post(route, json(100)).status mustBe 200
        }
      }
    }

    "have a maximum size when its length is not announced" in {
      withSizeRoute(plugin[JQRequest](Json.obj("filter" -> "."))) { route =>
        val body     = json(maxRequest * 4).byteString
        val response = ws
          .url(s"http://127.0.0.1:$port/api")
          .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Content-Type" -> "application/json")
          .withMethod("POST")
          .withBody(SourceBody(Source(body.grouped(512).toList)))
          .execute()
          .futureValue
        refused(response, 413, requestCause)
      }
    }

    "have the maximum size of the plugin when it has one" in {
      withSizeRoute(
        plugin[RegexRequestBodyRewriter](
          Json.obj(
            "content_types" -> Json.arr("application/json"),
            "rules"         -> Json.arr(),
            "max_body_size" -> maxRequest * 4
          )
        )
      ) { route =>
        post(route, json(maxRequest * 2)).status mustBe 200
        refused(post(route, json(maxRequest * 4)), 413, requestCause)
      }
    }

    Seq[(String, String, NgPluginInstance)](
      ("jq", "application/json", plugin[JQResponse](Json.obj("filter" -> "."))),
      ("json schema", "application/json", plugin[JsonSchemaResponseValidator](Json.obj("schema" -> """{"type":"object"}"""))),
      (
        "regex",
        "application/json",
        plugin[RegexResponseBodyRewriter](Json.obj("content_types" -> Json.arr("application/json"), "rules" -> Json.arr()))
      )
    ).foreach { case (name, contentType, instance) =>
      s"have a maximum size in a response ($name)" in {
        // a response has its own maximum size
        withAnswer(json(maxRequest + 100), contentType, instance) { route =>
          get(route).status mustBe 200
        }
        withAnswer(json(maxResponse), contentType, instance) { route =>
          refused(get(route), 502, responseCause)
        }
      }
    }

    "have a maximum size in a call to a backend plugin, without opening the circuit breaker" in {
      withSizeRoute(plugin[GraphQLBackend](Json.obj("schema" -> """type Query { name: String @json(data: "\"foo\"") }"""))) {
        route =>
          val query = Json.obj("query" -> "{ name }").stringify
          post(route, query).status mustBe 200
          (1 to 30).foreach(_ => refused(post(route, json(maxRequest)), 413, requestCause))
          post(route, query).status mustBe 200
      }
    }

    "have a maximum size in a request without route" in {
      val host                               = "bodies-in-memory.oto.tools"
      def setPlugins(ng: Seq[JsValue]): Unit = {
        val config  = getOtoroshiConfig().futureValue
        val plugins = config.plugins.config.asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj("ng" -> JsArray(ng))
        updateOtoroshiConfig(config.copy(plugins = config.plugins.copy(config = plugins))).futureValue
      }
      def send(body: String): WSResponse     = ws
        .url(s"http://127.0.0.1:$port/read")
        .withHttpHeaders("Host" -> host, "Content-Type" -> "application/json")
        .post(body)
        .futureValue
      setPlugins(Seq(plugin[BodyReaderSink](Json.obj("host" -> host)).json))
      try {
        refused(send(json(maxRequest)), 413, requestCause)
        send(json(100)).status mustBe 200
      } finally setPlugins(Seq.empty)
    }

    "have a maximum size in a request sent through a tunnel" in {
      def send(size: Int) = TunnelActor.requestToJson(
        NgPluginHttpRequest
          .fromRequest(FakeRequest("POST", "http://foo.oto.tools/"))
          .copy(body = Source.single(ByteString("x" * size))),
        "127.0.0.1",
        false,
        "1"
      )
      (send(maxRequest).futureValue \ "body").as[String].fromBase64.length mustBe maxRequest
      send(maxRequest + 1).failed.futureValue mustBe BodyTooLargeException.Request
    }

    "have a maximum size in the messages of a websocket sent in pieces" in {
      def text(size: Int)   = WebsocketMessage.AkkaMessage(TextMessage.Streamed(Source(List.fill(size)("x"))))
      def binary(size: Int) = WebsocketMessage.AkkaMessage(BinaryMessage.Streamed(Source(List.fill(size)(ByteString("x")))))
      text(maxRequest).str().futureValue.length mustBe maxRequest
      text(maxRequest).bytes().futureValue.length mustBe maxRequest
      binary(maxRequest).bytes().futureValue.length mustBe maxRequest
      Seq(text(maxRequest + 1), binary(maxRequest + 1)).foreach { message =>
        message.str().failed.futureValue mustBe BodyTooLargeException.Request
        message.bytes().failed.futureValue mustBe BodyTooLargeException.Request
        message.size().failed.futureValue mustBe BodyTooLargeException.Request
        message.asPlay.failed.futureValue mustBe BodyTooLargeException.Request
      }
    }

    "fail with the error of its side" in {
      def body = Source(List.fill(10)(ByteString("x" * 10)))
      Bodies.readRequest(body, 100L).futureValue.length mustBe 100
      Bodies.readRequest(body, Long.MaxValue).futureValue.length mustBe 100
      Bodies.readRequest(body, 99L).failed.futureValue mustBe BodyTooLargeException.Request
      Bodies.readResponse(body, 99L).failed.futureValue mustBe BodyTooLargeException.Response
    }
  }

  "a body no plugin reads whole in memory" should {
    "go through whatever its size" in {
      withSizeRoute(plugin[OverrideHost](Json.obj())) { route =>
        val body = json(500 * 1024)
        (post(route, body).json \ "size").as[Long] mustBe body.length.toLong
      }
      withAnswer("x" * (500 * 1024), "text/plain") { route =>
        get(route).body[String].length mustBe 500 * 1024
      }
    }
  }
}

// without a value in the config, or with 0: sbt "testOnly functional.BodiesInMemoryWithoutLimitSpec"
class BodiesInMemoryWithoutLimitSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString("otoroshi.options.maxRequestBodyInMemory = 0")
  )

  "the maximum size of the bodies read in memory" should {
    "be 10 Mb by default and none with 0" in {
      env.maxResponseBodyInMemory mustBe 10L * 1024L * 1024L
      env.maxRequestBodyInMemory mustBe Long.MaxValue
      val body = Source.fromIterator(() => Iterator.fill(11 * 1024)(ByteString(new Array[Byte](1024))))
      Bodies.readRequest(body).futureValue.length mustBe 11 * 1024 * 1024
      Bodies.readResponse(body).failed.futureValue mustBe BodyTooLargeException.Response
    }
  }
}

// a sink that reads the whole body of its requests
class BodyReaderSink extends NgRequestSink {
  override def steps: Seq[NgStep]                          = Seq(NgStep.Sink)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Other)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgInternal
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def matches(ctx: NgRequestSinkContext)(using env: Env, ec: ExecutionContext): Boolean =
    (ctx.config \ "host").asOpt[String].contains(ctx.request.theDomain)

  override def handle(ctx: NgRequestSinkContext)(using env: Env, ec: ExecutionContext): Future[Result] = {
    given Materializer = env.otoroshiMaterializer
    Bodies.readRequest(ctx.body).map(body => Results.Ok(Json.obj("size" -> body.size)))
  }
}
