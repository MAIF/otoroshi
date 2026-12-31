package otoroshi.next.plugins

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import com.arakelian.jq.*
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.utils.http.Bodies
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

case class JQConfig(request: String = ".", response: String = "") extends NgPluginConfig {
  def json: JsValue = JQConfig.format.writes(this)
}

object JQConfig {
  val format = new Format[JQConfig] {
    override def writes(o: JQConfig): JsValue             = Json.obj(
      "request"  -> o.request,
      "response" -> o.response
    )
    override def reads(json: JsValue): JsResult[JQConfig] = Try {
      JQConfig(
        request = json.select("request").asOpt[String].getOrElse("."),
        response = json.select("response").asOpt[String].getOrElse(".")
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage())
      case Success(value) => JsSuccess(value)
    }
  }
}

case class JQRequestConfig(filter: String = ".") extends NgPluginConfig {
  def json: JsValue = JQRequestConfig.format.writes(this)
}

object JQRequestConfig {
  val format = new Format[JQRequestConfig] {
    override def writes(o: JQRequestConfig): JsValue             = Json.obj(
      "filter" -> o.filter
    )
    override def reads(json: JsValue): JsResult[JQRequestConfig] = Try {
      JQRequestConfig(
        filter = json.select("filter").asOpt[String].getOrElse(".")
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage())
      case Success(value) => JsSuccess(value)
    }
  }
}

case class JQResponseConfig(filter: String = ".") extends NgPluginConfig {
  def json: JsValue = JQResponseConfig.format.writes(this)
}

object JQResponseConfig {
  val format = new Format[JQResponseConfig] {
    override def writes(o: JQResponseConfig): JsValue             = Json.obj(
      "filter" -> o.filter
    )
    override def reads(json: JsValue): JsResult[JQResponseConfig] = Try {
      JQResponseConfig(
        filter = json.select("filter").asOpt[String].getOrElse(".")
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage())
      case Success(value) => JsSuccess(value)
    }
  }
}

object JqBodies {

  /**
   * Gives a body to the jq transformation, except an empty one which goes through untouched: jq outputs
   * nothing on an empty input, and java-jq cannot even take one (it copies the input in a native buffer of its size,
   * and jna refuses to allocate 0 bytes), which failed the plugin
   */
  def transform[A](body: Future[ByteString], untouched: => A)(
      f: ByteString => A
  )(using ec: ExecutionContext): Future[A] = {
    body.map { bodyRaw =>
      if (bodyRaw.isEmpty) untouched else f(bodyRaw)
    }
  }
}

class JQ extends NgRequestTransformer {

  private val library = ImmutableJqLibrary.of()
  private val logger  = Logger("otoroshi-plugins-ng-jq")

  override def multiInstance: Boolean                      = true
  override def name: String                                = "JQ"
  override def description: Option[String]                 =
    s"""This plugin let you transform JSON bodies (in requests and responses) using [JQ filters](https://stedolan.github.io/jq/manual/#Basicfilters).""".some
  override def defaultConfigObject: Option[NgPluginConfig] = JQConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Transformations)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest, NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.ResponseBodyInMemory, NgPluginFlag.CpuIntensive)

  override def transformsError: Boolean = false

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(JQConfig.format).getOrElse(JQConfig())
    if (ctx.otoroshiRequest.hasBody) {
      JqBodies.transform(Bodies.readRequest(ctx.otoroshiRequest.body), ctx.otoroshiRequest.copy(body = Source.empty).right) { bodyRaw =>
        val bodyStr  = bodyRaw.utf8String
        val request  = ImmutableJqRequest
          .builder()
          .lib(library)
          .input(bodyStr)
          .putArgJson("context", ctx.json.stringify)
          .filter(config.request)
          .build()
        val response = request.execute()
        if (response.hasErrors) {
          logger.error(
            s"error while transforming response body:\n${response.getErrors.asScala
              .mkString("\n")}"
          )
          val errors = JsArray(response.getErrors.asScala.map(err => JsString(err)))
          Results
            .InternalServerError(Json.obj("error" -> "error while transforming response body", "details" -> errors))
            .left
        } else {
          val rawBody = response.getOutput.byteString
          val source  = Source(rawBody.grouped(16 * 1024).toList)
          ctx.otoroshiRequest
            .copy(
              body = source,
              headers = ctx.otoroshiRequest.headers.removeAndPutIgnoreCase("Content-Length" -> rawBody.size.toString)
            )
            .right
        }
      }
    } else {
      ctx.otoroshiRequest.right.vfuture
    }
  }

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val config = ctx.cachedConfig(internalName)(JQConfig.format).getOrElse(JQConfig())
    JqBodies.transform(Bodies.readResponse(ctx.otoroshiResponse.body), ctx.otoroshiResponse.copy(body = Source.empty).right) { bodyRaw =>
      val bodyStr  = bodyRaw.utf8String
      val request  = ImmutableJqRequest
        .builder()
        .lib(library)
        .input(bodyStr)
        .putArgJson("context", ctx.json.stringify)
        .filter(config.response)
        .build()
      val response = request.execute()
      if (response.hasErrors) {
        logger.error(
          s"error while transforming response body:\n${response.getErrors.asScala
            .mkString("\n")}"
        )
        val errors = JsArray(response.getErrors.asScala.map(err => JsString(err)))
        Results
          .InternalServerError(Json.obj("error" -> "error while transforming response body", "details" -> errors))
          .left
      } else {
        val rawBody = response.getOutput.byteString
        val source  = Source(rawBody.grouped(16 * 1024).toList)
        ctx.otoroshiResponse
          .copy(
            body = source,
            headers = ctx.otoroshiResponse.headers.removeAndPutIgnoreCase("Content-Length" -> rawBody.size.toString)
          )
          .right
      }
    }
  }
}

class JQRequest extends NgRequestTransformer {

  private val library = ImmutableJqLibrary.of()
  private val logger  = Logger("otoroshi-plugins-ng-jq-request")

  override def multiInstance: Boolean                      = true
  override def name: String                                = "JQ transform request"
  override def description: Option[String]                 =
    s"""This plugin let you transform request JSON body using [JQ filters](https://stedolan.github.io/jq/manual/#Basicfilters).""".some
  override def defaultConfigObject: Option[NgPluginConfig] = JQRequestConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Transformations)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.CpuIntensive)

  override def transformsRequest: Boolean  = true
  override def transformsResponse: Boolean = false
  override def transformsError: Boolean    = false

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx.cachedConfig(internalName)(JQRequestConfig.format).getOrElse(JQRequestConfig())
    if (ctx.otoroshiRequest.hasBody) {
      JqBodies.transform(Bodies.readRequest(ctx.otoroshiRequest.body), ctx.otoroshiRequest.copy(body = Source.empty).right) { bodyRaw =>
        val bodyStr  = bodyRaw.utf8String
        val request  = ImmutableJqRequest
          .builder()
          .lib(library)
          .input(bodyStr)
          .putArgJson("context", ctx.json.stringify)
          .filter(config.filter)
          .build()
        val response = request.execute()
        if (response.hasErrors) {
          logger.error(
            s"error while transforming response body:\n${response.getErrors.asScala
              .mkString("\n")}"
          )
          val errors = JsArray(response.getErrors.asScala.map(err => JsString(err)))
          Results
            .InternalServerError(Json.obj("error" -> "error while transforming response body", "details" -> errors))
            .left
        } else {
          val rawBody = response.getOutput.byteString
          val source  = Source(rawBody.grouped(16 * 1024).toList)
          ctx.otoroshiRequest
            .copy(
              body = source,
              headers = ctx.otoroshiRequest.headers.removeAndPutIgnoreCase("Content-Length" -> rawBody.size.toString)
            )
            .right
        }
      }
    } else {
      ctx.otoroshiRequest.right.vfuture
    }
  }
}

class JQResponse extends NgRequestTransformer {

  private val library = ImmutableJqLibrary.of()
  private val logger  = Logger("otoroshi-plugins-ng-jq-response")

  override def multiInstance: Boolean                      = true
  override def name: String                                = "JQ transform response"
  override def description: Option[String]                 =
    s"""This plugin let you transform JSON response using [JQ filters](https://stedolan.github.io/jq/manual/#Basicfilters).""".some
  override def defaultConfigObject: Option[NgPluginConfig] = JQResponseConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Transformations)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ResponseBodyInMemory, NgPluginFlag.CpuIntensive)

  override def transformsError: Boolean    = false
  override def transformsRequest: Boolean  = false
  override def transformsResponse: Boolean = true

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val config = ctx.cachedConfig(internalName)(JQResponseConfig.format).getOrElse(JQResponseConfig())
    JqBodies.transform(Bodies.readResponse(ctx.otoroshiResponse.body), ctx.otoroshiResponse.copy(body = Source.empty).right) { bodyRaw =>
      val bodyStr  = bodyRaw.utf8String
      val request  = ImmutableJqRequest
        .builder()
        .lib(library)
        .input(bodyStr)
        .putArgJson("context", ctx.json.stringify)
        .filter(config.filter)
        .build()
      val response = request.execute()
      if (response.hasErrors) {
        logger.error(
          s"error while transforming response body:\n${response.getErrors.asScala
            .mkString("\n")}"
        )
        val errors = JsArray(response.getErrors.asScala.map(err => JsString(err)))
        Results
          .InternalServerError(Json.obj("error" -> "error while transforming response body", "details" -> errors))
          .left
      } else {
        val rawBody = response.getOutput.byteString
        val source  = Source(rawBody.grouped(16 * 1024).toList)
        ctx.otoroshiResponse
          .copy(
            body = source,
            headers = ctx.otoroshiResponse.headers.removeAndPutIgnoreCase("Content-Length" -> rawBody.size.toString)
          )
          .right
      }
    }
  }
}
