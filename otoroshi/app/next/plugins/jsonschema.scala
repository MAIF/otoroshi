package otoroshi.next.plugins

import com.networknt.schema.{InputFormat, SchemaRegistry, SchemaRegistryConfig, SpecificationVersion}
import com.networknt.schema.path.PathType
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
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

case class JsonSchemaValidatorConfig(
    schema: Option[String] = None,
    specification: String = SpecificationVersion.DRAFT_2020_12.getDialectId,
    failOnValidationError: Boolean = true
) extends NgPluginConfig {
  override def json: JsValue = JsonSchemaValidatorConfig.format.writes(this)
}

object JsonSchemaValidatorConfig {
  val default = JsonSchemaValidatorConfig(
    schema = "{ \"type\": \"object\", \"required\": [\"name\"] }".some
  )
  val format  = new Format[JsonSchemaValidatorConfig] {
    override def writes(o: JsonSchemaValidatorConfig): JsValue             = Json.obj(
      "schema"                   -> o.schema,
      "specification"            -> o.specification,
      "fail_on_validation_error" -> o.failOnValidationError
    )
    override def reads(json: JsValue): JsResult[JsonSchemaValidatorConfig] = Try {
      JsonSchemaValidatorConfig(
        schema = json.select("schema").asOpt[String],
        specification = json.select("specification").asOpt[String].getOrElse(SpecificationVersion.DRAFT_2020_12.getDialectId),
        failOnValidationError = json.select("fail_on_validation_error").asOpt[Boolean].getOrElse(true)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }
  }

  val configFlow: Seq[String] = Seq(
    "schema",
    "specification",
    "fail_on_validation_error"
  )

  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "schema"                   -> Json.obj(
        "type"  -> "any",
        "label" -> "JSON Schema",
        "help"  -> "The JSON Schema used to validate the body. If empty, validation is skipped.",
        "props" -> Json.obj(
          "editorOnly" -> true,
          "language"   -> "json",
          "height"     -> "300px"
        )
      ),
      "specification"            -> Json.obj(
        "type"  -> "select",
        "label" -> "Specification",
        "help"  -> "The JSON Schema draft version used to parse and validate.",
        "props" -> Json.obj(
          "options" -> Json.arr(
            Json.obj("label" -> "Draft 2020-12", "value" -> SpecificationVersion.DRAFT_2020_12.getDialectId),
            Json.obj("label" -> "Draft 2019-09", "value" -> SpecificationVersion.DRAFT_2019_09.getDialectId),
            Json.obj("label" -> "Draft 07", "value"      -> SpecificationVersion.DRAFT_7.getDialectId),
            Json.obj("label" -> "Draft 06", "value"      -> SpecificationVersion.DRAFT_6.getDialectId),
            Json.obj("label" -> "Draft 04", "value"      -> SpecificationVersion.DRAFT_4.getDialectId)
          )
        )
      ),
      "fail_on_validation_error" -> Json.obj(
        "type"  -> "bool",
        "label" -> "Fail on validation error",
        "help"  -> "When true, the plugin rejects non-conforming bodies. When false, errors are only logged and the body passes through."
      )
    )
  )
}

object JsonSchemaValidator {

  val logger = Logger("otoroshi-plugins-ng-jsonschema-validator")

  def isJsonContentType(ct: Option[String]): Boolean =
    ct.exists(c => c.toLowerCase.contains("json"))

  def validate(bodyStr: String, config: JsonSchemaValidatorConfig): Either[Seq[String], Unit] = {
    val userSchema = config.schema.getOrElse("")
    if (userSchema.trim.isEmpty) {
      Right(())
    } else {
      Try {
        val versionFlag = Option(SpecificationVersion.fromDialectId(config.specification).orElse(null))
          .getOrElse(SpecificationVersion.DRAFT_2020_12)
        val schemaConfig = SchemaRegistryConfig
          .builder()
          .pathType(PathType.JSON_POINTER)
          .formatAssertionsEnabled(true)
          .build()
        val registry = SchemaRegistry.withDefaultDialect(versionFlag, b => b.schemaRegistryConfig(schemaConfig))
        val schema = registry.getSchema(userSchema, InputFormat.JSON)
        val results = schema.validate(bodyStr, InputFormat.JSON)
        if (results.isEmpty) Right(())
        // since json-schema-validator 2.x the message no longer carries the instance location, so it is
        // prepended again to keep pointing at the failing field (eg. '/user/email: ...', ': ...' at the root)
        else Left(results.asScala.toSeq.map(e => s"${e.getInstanceLocation}: ${e.getMessage}"))
      } match {
        case Success(v) => v
        case Failure(t) => Left(Seq(s"validation error: ${t.getMessage}"))
      }
    }
  }
}

class JsonSchemaRequestValidator extends NgRequestTransformer {

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def name: String                                = "Json schema request validator"
  override def description: Option[String]                 =
    "Validates the body of incoming HTTP requests against a JSON schema".some
  override def defaultConfigObject: Option[NgPluginConfig] = JsonSchemaValidatorConfig.default.some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Security)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.CpuIntensive)

  override def transformsResponse: Boolean = false
  override def transformsError: Boolean    = false

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = JsonSchemaValidatorConfig.configFlow
  override def configSchema: Option[JsObject] = JsonSchemaValidatorConfig.configSchema

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config = ctx
      .cachedConfig(internalName)(JsonSchemaValidatorConfig.format)
      .getOrElse(JsonSchemaValidatorConfig())
    if (!ctx.otoroshiRequest.hasBody || !JsonSchemaValidator.isJsonContentType(ctx.otoroshiRequest.contentType)) {
      ctx.otoroshiRequest.right.vfuture
    } else {
      Bodies.readRequest(ctx.otoroshiRequest.body).map { rawBody =>
        val bodyStr = rawBody.utf8String
        JsonSchemaValidator.validate(bodyStr, config) match {
          case Right(_)     =>
            ctx.otoroshiRequest.copy(body = Source.single(rawBody)).right
          case Left(errors) =>
            if (config.failOnValidationError) {
              JsonSchemaValidator.logger.warn(
                s"request body schema validation failed on route '${ctx.route.id}': ${errors.mkString(", ")}"
              )
              Results
                .UnprocessableEntity(
                  Json.obj(
                    "error"             -> "request body does not match the json schema",
                    "validation_errors" -> JsArray(errors.map(JsString.apply))
                  )
                )
                .left
            } else {
              JsonSchemaValidator.logger.warn(
                s"request body schema validation failed on route '${ctx.route.id}' but fail_on_validation_error is disabled, letting request through: ${errors
                  .mkString(", ")}"
              )
              ctx.otoroshiRequest.copy(body = Source.single(rawBody)).right
            }
        }
      }
    }
  }
}

class JsonSchemaResponseValidator extends NgRequestTransformer {

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def name: String                                = "Json schema response validator"
  override def description: Option[String]                 =
    "Validates the body of outgoing HTTP responses against a JSON schema".some
  override def defaultConfigObject: Option[NgPluginConfig] = JsonSchemaValidatorConfig.default.some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Security)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ResponseBodyInMemory, NgPluginFlag.CpuIntensive)

  override def transformsRequest: Boolean = false
  override def transformsError: Boolean   = false

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = JsonSchemaValidatorConfig.configFlow
  override def configSchema: Option[JsObject] = JsonSchemaValidatorConfig.configSchema

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val config = ctx
      .cachedConfig(internalName)(JsonSchemaValidatorConfig.format)
      .getOrElse(JsonSchemaValidatorConfig())
    val ct     = ctx.otoroshiResponse.headers
      .getIgnoreCase("Content-Type")
    if (!JsonSchemaValidator.isJsonContentType(ct)) {
      ctx.otoroshiResponse.right.vfuture
    } else {
      Bodies.readResponse(ctx.otoroshiResponse.body).map { rawBody =>
        val bodyStr = rawBody.utf8String
        JsonSchemaValidator.validate(bodyStr, config) match {
          case Right(_)     =>
            ctx.otoroshiResponse.copy(body = Source.single(rawBody)).right
          case Left(errors) =>
            if (config.failOnValidationError) {
              JsonSchemaValidator.logger.warn(
                s"response body schema validation failed on route '${ctx.route.id}': ${errors.mkString(", ")}"
              )
              Results
                .BadGateway(
                  Json.obj(
                    "error"             -> "response body does not match the json schema",
                    "validation_errors" -> JsArray(errors.map(JsString.apply))
                  )
                )
                .left
            } else {
              JsonSchemaValidator.logger.warn(
                s"response body schema validation failed on route '${ctx.route.id}' but fail_on_validation_error is disabled, letting response through: ${errors
                  .mkString(", ")}"
              )
              ctx.otoroshiResponse.copy(body = Source.single(rawBody)).right
            }
        }
      }
    }
  }
}
