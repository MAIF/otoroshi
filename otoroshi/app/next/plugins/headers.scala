package otoroshi.next.plugins

import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.Materializer
import org.joda.time.DateTime
import otoroshi.el.{GlobalExpressionLanguage, HeadersExpressionLanguage, TargetExpressionLanguage}
import otoroshi.env.Env
import otoroshi.events.AlertEvent
import otoroshi.gateway.Errors
import otoroshi.models.{ApiKey, RemainingQuotas}
import otoroshi.next.models.{NgDomainAndPath, NgRoute}
import otoroshi.next.plugins.api.*
import otoroshi.utils.{ClientAddressHeader, IpAddresses, RegexPool}
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class NgHeaderNamesConfig(names: Seq[String] = Seq.empty) extends NgPluginConfig {
  def json: JsValue = NgHeaderNamesConfig.format.writes(this)
}

object NgHeaderNamesConfig {
  val format = new Format[NgHeaderNamesConfig] {
    override def reads(json: JsValue): JsResult[NgHeaderNamesConfig] = Try {
      NgHeaderNamesConfig(
        names = json
          .select("header_names")
          .asOpt[Seq[String]]
          .filter(_.nonEmpty)
          .orElse(json.select("headers").asOpt[Seq[String]].filter(_.nonEmpty))
          .orElse(json.select("names").asOpt[Seq[String]].filter(_.nonEmpty))
          .getOrElse(Seq.empty).toSeq
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
    override def writes(o: NgHeaderNamesConfig): JsValue             = Json.obj("header_names" -> o.names)
  }
}

case class NgHeaderValuesConfig(headers: Map[String, String] = Map.empty) extends NgPluginConfig {
  def json: JsValue = NgHeaderValuesConfig.format.writes(this)
}

object NgHeaderValuesConfig {
  val format = new Format[NgHeaderValuesConfig] {
    override def reads(json: JsValue): JsResult[NgHeaderValuesConfig] = Try {
      NgHeaderValuesConfig(
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
    override def writes(o: NgHeaderValuesConfig): JsValue             = Json.obj("headers" -> o.headers)
  }
}

class OverrideHost extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Override host header"
  override def description: Option[String]                 =
    "This plugin override the current Host header with the Host of the backend target".some
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    ctx.attrs.get(Keys.BackendKey) match {
      case None          => Right(ctx.otoroshiRequest)
      case Some(backend) =>
        val host = TargetExpressionLanguage(
          backend.hostname,
          Some(ctx.request),
          ctx.route.serviceDescriptor.some,
          ctx.route.some,
          ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
          ctx.attrs.get(otoroshi.plugins.Keys.UserKey),
          ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).get,
          ctx.attrs,
          env
        )

        val headers = ctx.otoroshiRequest.headers.-("Host").-("host").+("Host" -> host)
        val request = ctx.otoroshiRequest.copy(headers = headers)
        Right(request)
    }
  }
}

case class OverrideLocationHeaderConfig(matchingHostnames: Seq[String] = Seq.empty) extends NgPluginConfig {
  def json: JsValue = Json.obj(
    "matching_hostnames" -> matchingHostnames
  )
  def matches(hostname: String): Boolean = {
    matchingHostnames.contains(hostname)
  }
}

object OverrideLocationHeaderConfig {
  val default                        = OverrideLocationHeaderConfig()
  val format                         = new Format[OverrideLocationHeaderConfig] {
    override def reads(json: JsValue): JsResult[OverrideLocationHeaderConfig] = Try {
      OverrideLocationHeaderConfig(
        matchingHostnames = json.select("matching_hostnames").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: OverrideLocationHeaderConfig): JsValue             = o.json
  }
  val configFlow: Seq[String]        = Seq("matching_hostnames")
  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "matching_hostnames" -> Json.obj(
        "type"  -> "array",
        "label" -> "Matching hostnames",
        "props" -> Json.obj(
          "label" -> "Matching hostnames"
        )
      )
    )
  )
}

class OverrideLocationHeader extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Override Location header"
  override def description: Option[String]                 =
    "This plugin override the current Location header with the current frontend host if the location start with the Host of the backend target".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(OverrideLocationHeaderConfig.default)
  override def noJsForm: Boolean                           = true
  override def configFlow: Seq[String]                     = OverrideLocationHeaderConfig.configFlow
  override def configSchema: Option[JsObject]              = OverrideLocationHeaderConfig.configSchema

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    ctx.attrs.get(Keys.BackendKey) match {
      case None          => ctx.otoroshiResponse.rightf
      case Some(backend) => {
        val status = ctx.otoroshiResponse.status
        if ((status > 299 && status < 400) || status == 201) {
          ctx.otoroshiResponse.header("Location") match {
            case None                                                                                   => ctx.otoroshiResponse.rightf
            case Some(location) if !(location.startsWith("http://") || location.startsWith("https://")) =>
              ctx.otoroshiResponse.rightf
            case Some(location)                                                                         => {
              val config          = ctx
                .cachedConfig(internalName)(OverrideLocationHeaderConfig.format)
                .getOrElse(OverrideLocationHeaderConfig.default)
              val backendHost     = TargetExpressionLanguage(
                backend.hostname,
                Some(ctx.request),
                ctx.route.serviceDescriptor.some,
                ctx.route.some,
                ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyKey),
                ctx.attrs.get(otoroshi.plugins.Keys.UserKey),
                ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).get,
                ctx.attrs,
                env
              )
              val oldLocation     = Uri(location)
              val oldLocationHost = oldLocation.authority.host.toString()
              if (oldLocationHost.equalsIgnoreCase(backendHost) || config.matches(oldLocationHost)) {
                val frontendHost     =
                  Option(ctx.request.domain)
                    .filterNot(_.isBlank)
                    .getOrElse(ctx.route.frontend.domains.head.domainLowerCase)
                val currentPort: Int =
                  if (ctx.request.theHost.contains(":")) ctx.request.theHost.split(":").last.toInt else 0
                val processedPath    = if (!ctx.route.backend.rewrite && ctx.route.backend.root != "/") {
                  val newPath = oldLocation.path.toString().replaceFirst(ctx.route.backend.root, "")
                  if (newPath.startsWith("/")) Uri.Path(newPath) else Uri.Path(s"/$newPath")
                } else oldLocation.path //stripPathIfMatch(ctx.route, oldLocation.path)
                val newLocation      =
                  oldLocation
                    .copy(
                      scheme = ctx.request.theProtocol,
                      path = processedPath,
                      authority = oldLocation.authority.copy(
                        host = Uri.Host(frontendHost),
                        port = currentPort
                      )
                    )
                    .toString()
                val headers          = ctx.otoroshiResponse.headers.-("Location").-("location").+("Location" -> newLocation)
                ctx.otoroshiResponse.copy(headers = headers).rightf
              } else {
                ctx.otoroshiResponse.rightf
              }
            }
          }
        } else {
          ctx.otoroshiResponse.rightf
        }
      }
    }
  }
}

class HeadersValidation extends NgAccessValidator {

  private val configReads: Reads[NgHeaderValuesConfig] = NgHeaderValuesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean      = true
  override def core: Boolean               = true
  override def name: String                = "Headers validation"
  override def description: Option[String] = "This plugin validates the values of incoming request headers".some

  override def documentation: Option[String]               = Some(
    s"""You can use otoroshi expression languages in headers values. You can also use the following validation expressions:
       |
       |- Regex(foo[1-9]+bar)
       |- Wildcard(foo*bar)
       |- WildcardNot(foo*bar)
       |- Contains(foo)
       |- ContainsNot(foo)
       |- Not(foo)
       |- ContainedIn(a, b, c)
       |- NotContainedIn(a, b, c)
       |""".stripMargin
  )
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderValuesConfig().some
  override def isAccessAsync: Boolean                      = true

  override def access(ctx: NgAccessContext)(using env: Env, ec: ExecutionContext): Future[NgAccess] = {
    val validationHeaders =
      ctx.cachedConfig(internalName)(configReads).getOrElse(NgHeaderValuesConfig()).headers.map { case (key, value) =>
        (
          key.toLowerCase,
          GlobalExpressionLanguage.apply(
            value,
            Some(ctx.request),
            ctx.route.legacy.some,
            ctx.route.some,
            ctx.apikey,
            ctx.user,
            ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
            ctx.attrs,
            env
          )
        )
      }
    val headers           = ctx.request.headers.toSimpleMap.map { case (key, value) =>
      (key.toLowerCase, value)
    }
    if (
      validationHeaders.forall { case (key, value) =>
        //headers.get(key).contains(value)
        headers.get(key).exists { v =>
          val expected        = value
          val expectedTrimmed = expected.trim
          if (expectedTrimmed.startsWith("Regex(") && expectedTrimmed.endsWith(")")) {
            val regex = expected.substring(6).init
            RegexPool.regex(regex).matches(v)
          } else if (expectedTrimmed.startsWith("Wildcard(") && expectedTrimmed.endsWith(")")) {
            val regex = expected.substring(9).init
            RegexPool.apply(regex).matches(v)
          } else if (expectedTrimmed.startsWith("RegexNot(") && expectedTrimmed.endsWith(")")) {
            val regex = expected.substring(9).init
            !RegexPool.regex(regex).matches(v)
          } else if (expectedTrimmed.startsWith("WildcardNot(") && expectedTrimmed.endsWith(")")) {
            val regex = expected.substring(12).init
            !RegexPool.apply(regex).matches(v)
          } else if (expectedTrimmed.startsWith("Contains(") && expectedTrimmed.endsWith(")")) {
            val contained = expected.substring(9).init
            v.contains(contained)
          } else if (expectedTrimmed.startsWith("ContainsNot(") && expectedTrimmed.endsWith(")")) {
            val contained = expected.substring(12).init
            !v.contains(contained)
          } else if (expectedTrimmed.startsWith("Not(") && expectedTrimmed.endsWith(")")) {
            val contained = expected.substring(4).init
            v != contained
          } else if (expectedTrimmed.startsWith("ContainedIn(") && expectedTrimmed.endsWith(")")) {
            val contained = expected.substring(12).init
            contained.split(",").map(_.trim()).contains(v)
          } else if (expectedTrimmed.startsWith("NotContainedIn(") && expectedTrimmed.endsWith(")")) {
            val contained = expected.substring(15).init
            val values    = contained.split(",").map(_.trim())
            !values.contains(v)
          } else {
            v == expected
          }
        }
      }
    ) {
      NgAccess.NgAllowed.vfuture
    } else {
      Errors
        .craftResponseResult(
          "bad request",
          Results.BadRequest,
          ctx.request,
          None,
          None,
          attrs = ctx.attrs,
          maybeRoute = ctx.route.some
        )
        .map(NgAccess.NgDenied.apply)
    }
  }
}

class OtoroshiHeadersIn extends NgRequestTransformer {

  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Otoroshi headers in"
  override def description: Option[String]                 = "This plugin adds Otoroshi specific headers to the request".some
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val additionalHeaders = Map(
      env.Headers.OtoroshiProxiedHost      -> ctx.request.theHost,
      env.Headers.OtoroshiRequestId        -> ctx.attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).get,
      env.Headers.OtoroshiRequestTimestamp -> ctx.attrs
        .get(otoroshi.plugins.Keys.RequestTimestampKey)
        .get
        .toString("yyyy-MM-dd'T'HH:mm:ss.SSSZZ")
    )
    // no expression language here: these headers are the ones of the client plus values computed above, none of them
    // is configuration. the headers a route configures go through AdditionalHeadersIn, which evaluates them
    val newHeaders        = ctx.otoroshiRequest.headers
      .removeAllArgs(
        env.Headers.OtoroshiProxiedHost,
        env.Headers.OtoroshiRequestId,
        env.Headers.OtoroshiRequestTimestamp,
        env.Headers.OtoroshiGatewayParentRequest
      )
      .appendAll(additionalHeaders)
    Right(ctx.otoroshiRequest.copy(headers = newHeaders))
  }
}

class AdditionalHeadersOut extends NgRequestTransformer {

  private val configReads: Reads[NgHeaderValuesConfig] = NgHeaderValuesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Additional headers out"
  override def description: Option[String]                 = "This plugin adds headers in the otoroshi response".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderValuesConfig().some

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val config = ctx.cachedConfig(internalName)(configReads).getOrElse(NgHeaderValuesConfig())
    val additionalHeaders = {
      config.headers.view.mapValues{ value =>
        HeadersExpressionLanguage(
          value,
          ctx.request.some,
          ctx.route.serviceDescriptor.some,
          ctx.route.some,
          ctx.apikey,
          ctx.user,
          ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
          ctx.attrs,
          env
        )
      }.toMap
    }
    Right(ctx.otoroshiResponse.copy(headers = ctx.otoroshiResponse.headers ++ additionalHeaders))
  }
}

class AdditionalHeadersIn extends NgRequestTransformer {

  private val configReads: Reads[NgHeaderValuesConfig] = NgHeaderValuesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Additional headers in"
  override def description: Option[String]                 = "This plugin adds headers in the incoming otoroshi request".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderValuesConfig().some

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val additionalHeaders =
      ctx.cachedConfig(internalName)(configReads).getOrElse(NgHeaderValuesConfig()).headers.view.mapValues { value =>
        HeadersExpressionLanguage(
          value,
          ctx.request.some,
          ctx.route.serviceDescriptor.some,
          ctx.route.some,
          ctx.apikey,
          ctx.user,
          ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
          ctx.attrs,
          env
        )
      }.toMap
    Right(ctx.otoroshiRequest.copy(headers = ctx.otoroshiRequest.headers ++ additionalHeaders))
  }
}

class MissingHeadersIn extends NgRequestTransformer {

  private val configReads: Reads[NgHeaderValuesConfig] = NgHeaderValuesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Missing headers in"
  override def description: Option[String]                 =
    "This plugin adds headers (if missing) in the incoming otoroshi request".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderValuesConfig().some

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val additionalHeaders = ctx
      .cachedConfig(internalName)(configReads)
      .getOrElse(NgHeaderValuesConfig())
      .headers
      .filter { case (key, _) =>
        !ctx.otoroshiRequest.headers.contains(key) && !ctx.otoroshiRequest.headers.contains(key.toLowerCase)
      }
      .view.mapValues{ value =>
        HeadersExpressionLanguage(
          value,
          ctx.request.some,
          ctx.route.serviceDescriptor.some,
          ctx.route.some,
          ctx.apikey,
          ctx.user,
          ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
          ctx.attrs,
          env
        )
      }.toMap
    Right(ctx.otoroshiRequest.copy(headers = ctx.otoroshiRequest.headers ++ additionalHeaders))
  }
}

class MissingHeadersOut extends NgRequestTransformer {

  private val configReads: Reads[NgHeaderValuesConfig] = NgHeaderValuesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = true
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Missing headers out"
  override def description: Option[String]                 = "This plugin adds headers (if missing) in the otoroshi response".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderValuesConfig().some

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val additionalHeaders = ctx
      .cachedConfig(internalName)(configReads)
      .getOrElse(NgHeaderValuesConfig())
      .headers
      .filter { case (key, _) =>
        !ctx.otoroshiResponse.headers.contains(key) && !ctx.otoroshiResponse.headers.contains(key.toLowerCase)
      }
      .view.mapValues{ value =>
        HeadersExpressionLanguage(
          value,
          ctx.request.some,
          ctx.route.serviceDescriptor.some,
          ctx.route.some,
          ctx.apikey,
          ctx.user,
          ctx.attrs.get(otoroshi.plugins.Keys.ElCtxKey).getOrElse(Map.empty),
          ctx.attrs,
          env
        )
      }.toMap
    Right(ctx.otoroshiResponse.copy(headers = ctx.otoroshiResponse.headers ++ additionalHeaders))
  }
}

class RemoveHeadersOut extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  private val configReads: Reads[NgHeaderNamesConfig] = NgHeaderNamesConfig.format

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = true
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Remove headers out"
  override def description: Option[String]                 = "This plugin removes headers in the otoroshi response".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderNamesConfig().some

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val headers = ctx.cachedConfig(internalName)(configReads).getOrElse(NgHeaderNamesConfig()).names.map(_.toLowerCase)
    Right(ctx.otoroshiResponse.copy(headers = ctx.otoroshiResponse.headers.filterNot { case (key, _) =>
      headers.contains(key.toLowerCase)
    }))
  }
}

class RemoveHeadersIn extends NgRequestTransformer {

  private val configReads: Reads[NgHeaderNamesConfig] = NgHeaderNamesConfig.format

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Remove headers in"
  override def description: Option[String]                 = "This plugin removes headers in the incoming otoroshi request".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgHeaderNamesConfig().some

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val headers = ctx.cachedConfig(internalName)(configReads).getOrElse(NgHeaderNamesConfig()).names.map(_.toLowerCase)
    Right(ctx.otoroshiRequest.copy(headers = ctx.otoroshiRequest.headers.filterNot { case (key, _) =>
      headers.contains(key.toLowerCase)
    }))
  }
}

class SendOtoroshiHeadersBack extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformResponse)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = true
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Send otoroshi headers back"
  override def description: Option[String]                 =
    "This plugin adds response header containing useful informations about the current call".some
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val headers          = ctx.otoroshiResponse.headers.toSeq
    val snowflake        = ctx.attrs.get(otoroshi.plugins.Keys.SnowFlakeKey).get
    val requestTimestamp =
      ctx.attrs.get(otoroshi.plugins.Keys.RequestTimestampKey).get.toString("yyyy-MM-dd'T'HH:mm:ss.SSSZZ")
    val remainingQuotas  = ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyRemainingQuotasKey).getOrElse(RemainingQuotas())
    val upstreamLatency  = ctx.report.getStep("call-backend").map(_.duration).getOrElse(-1L).toString
    val overhead         = ctx.report.overheadIn.toString
    val newHeaders       = headers
      .removeAllArgs(
        env.Headers.OtoroshiRequestId,
        env.Headers.OtoroshiRequestTimestamp,
        env.Headers.OtoroshiProxyLatency,
        env.Headers.OtoroshiUpstreamLatency,
        env.Headers.OtoroshiDailyCallsRemaining,
        env.Headers.OtoroshiMonthlyCallsRemaining,
        "Otoroshi-ApiKey-Rotation-At",
        "Otoroshi-ApiKey-Rotation-Remaining"
      )
      .appendAllArgs(
        env.Headers.OtoroshiRequestId        -> snowflake,
        env.Headers.OtoroshiRequestTimestamp -> requestTimestamp,
        env.Headers.OtoroshiProxyLatency     -> s"$overhead",
        env.Headers.OtoroshiUpstreamLatency  -> s"$upstreamLatency"
      )
      .appendAllArgsIf(ctx.apikey.isDefined)(
        env.Headers.OtoroshiDailyCallsRemaining   -> remainingQuotas.remainingCallsPerDay.toString,
        env.Headers.OtoroshiMonthlyCallsRemaining -> remainingQuotas.remainingCallsPerMonth.toString
      )
      .lazyAppendAllArgsIf(
        ctx.apikey.isDefined && ctx.apikey.get.rotation.enabled && ctx.attrs
          .get(otoroshi.plugins.Keys.ApiKeyRotationKey)
          .isDefined
      )(
        Seq(
          "Otoroshi-ApiKey-Rotation-At"        -> ctx.attrs
            .get(otoroshi.plugins.Keys.ApiKeyRotationKey)
            .get
            .rotationAt
            .toString(),
          "Otoroshi-ApiKey-Rotation-Remaining" -> ctx.attrs
            .get(otoroshi.plugins.Keys.ApiKeyRotationKey)
            .get
            .remaining
            .toString
        )
      )
    Right(ctx.otoroshiResponse.copy(headers = newHeaders.toMap))
  }
}

class XForwardedHeaders extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "X-Forwarded-* headers"
  override def description: Option[String]                 =
    "This plugin adds all the X-Forwarded-* headers to the request for the backend target".some
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val request           = ctx.request
    // the chain is forwarded when otoroshi trusts it for itself, read from the client address header:
    // with Forwarded chosen, the X-Forwarded-For sent by the client is not kept
    val chain             =
      if (request.forwardedHeadersTrusted) ForwardedHeader.incomingChain(request, env.clientAddressHeader)
      else Seq.empty
    val additionalHeaders = Seq(
      "X-Forwarded-For"   -> (chain :+ request.remoteAddress).mkString(", "),
      "X-Forwarded-Host"  -> request.theHost,
      "X-Forwarded-Proto" -> request.theProtocol
    ).applyOnWithOpt(ctx.attrs.get(otoroshi.next.plugins.Keys.MatchedRouteKey)) {
      case (hdrs, route) if route.route.frontend.stripPath && !route.path.isBlank =>
        hdrs ++ Seq(
          "X-Forwarded-Prefix" -> route.path
        )
      case (hdrs, _)                                                              => hdrs
    }
    // the headers sent by the client are still there, under whatever case they used
    val names             = additionalHeaders.map(_._1.toLowerCase)
    Right(
      ctx.otoroshiRequest.copy(
        headers = ctx.otoroshiRequest.headers.filterNot(h => names.contains(h._1.toLowerCase)) ++ additionalHeaders
      )
    )
  }
}

class ForwardedHeader extends NgRequestTransformer {

  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers, NgPluginCategory.Classic)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Forwarded header"
  override def description: Option[String]                 =
    "This plugin adds all the Forwarded header to the request for the backend target".some
  override def defaultConfigObject: Option[NgPluginConfig] = None

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val request   = ctx.request
    val forwarded = ForwardedHeader.value(
      request,
      request.theHost,
      request.theProtocol,
      request.forwardedHeadersTrusted,
      env.clientAddressHeader
    )
    // the header sent by the client is still there, under whatever case it used, and is either
    // already part of the new value or not to be trusted
    Right(
      ctx.otoroshiRequest.copy(
        headers = ctx.otoroshiRequest.headers.filterNot(_._1.equalsIgnoreCase("Forwarded")) + ("Forwarded" -> forwarded)
      )
    )
  }
}

object ForwardedHeader {

  private val tokenSymbols = "!#$%&'*+-.^_`|~"

  // a value made of anything else than rfc 7230 token characters has to be sent as a quoted-string
  def quoted(value: String): String = {
    val isToken = value.nonEmpty && value.forall { c =>
      (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || tokenSymbols.indexOf(c) >= 0
    }
    if (isToken) value else "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  }

  // rfc 7239 section 6: an ipv6 node is enclosed in brackets, and like an ipv4 node carrying a port,
  // the colons it holds make it a quoted-string. `unknown` and obfuscated identifiers stay tokens
  def node(address: String): String = {
    val trimmed = address.trim
    if (!trimmed.startsWith("[") && trimmed.indexOf(':') != trimmed.lastIndexOf(':')) {
      quoted(s"[$trimmed]")
    } else {
      quoted(trimmed)
    }
  }

  // host and proto are left out when they are not known, rather than sent with an empty value. by
  // is never sent: the play request does not say on which interface otoroshi accepted it
  def element(forNode: String, host: String = "", proto: String = ""): String = {
    val builder = new StringBuilder("for=").append(node(forNode))
    if (host.nonEmpty) builder.append(";host=").append(quoted(host))
    if (proto.nonEmpty) builder.append(";proto=").append(quoted(proto))
    builder.toString
  }

  // the entries of the chain written by the proxies in front of otoroshi, leftmost (closest to the
  // client) first, read from the client address header only: the other headers can be written by
  // the client
  def incomingChain(request: RequestHeader, header: ClientAddressHeader): Seq[String] = {
    if (header.isForwarded) {
      IpAddresses.parseForwardedElements(request.headers.getAll("Forwarded").toSeq).map(_.address)
    } else {
      request.headers.getAll(header.name).toSeq.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)
    }
  }

  // the proxy chain as rfc 7239 elements, leftmost (closest to the client) first, ending with the
  // peer of the connection otoroshi accepted. it carries what the X-Forwarded-* headers plugin sends,
  // the host and the protocol of the original request going on the element of the client, which is
  // the one backends read them from. when otoroshi does not trust the forwarded headers, the peer is
  // the client. when it does, a Forwarded chain is kept as is when Forwarded is the client address
  // header, and the chain of any other one is rewritten element by element
  def value(
      request: RequestHeader,
      host: String,
      proto: String,
      trusted: Boolean,
      header: ClientAddressHeader
  ): String = {
    val peer = request.remoteAddress
    if (!trusted) {
      element(peer, host, proto)
    } else if (header.isForwarded) {
      val forwarded = request.headers.getAll("Forwarded").map(_.trim).filter(_.nonEmpty)
      if (forwarded.isEmpty) element(peer, host, proto) else (forwarded :+ element(peer)).mkString(", ")
    } else {
      incomingChain(request, header) match {
        case Seq()             => element(peer, host, proto)
        case client +: proxies =>
          ((element(client, host, proto) +: proxies.map(proxy => element(proxy))) :+ element(peer)).mkString(", ")
      }
    }
  }
}

case class RejectHeaderConfig(value: Long = 8 * 1024) extends NgPluginConfig {
  def json: JsValue = RejectHeaderConfig.format.writes(this)
}

object RejectHeaderConfig {
  val default                        = RejectHeaderConfig()
  val configFlow: Seq[String]        = Seq("value")
  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "value" -> Json.obj(
        "type"  -> "number",
        "label" -> "Max length",
        "props" -> Json.obj(
          "label"  -> "Max Length",
          "suffix" -> "bytes"
        )
      )
    )
  )
  val format                         = new Format[RejectHeaderConfig] {

    override def reads(json: JsValue): JsResult[RejectHeaderConfig] = Try {
      RejectHeaderConfig(
        value = json.select("value").asOpt[Long].getOrElse(8 * 1024)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }

    override def writes(o: RejectHeaderConfig): JsValue = Json.obj(
      "value" -> o.value
    )
  }
}

class RejectHeaderInTooLong extends NgRequestTransformer {

  private val logger                             = Logger("otoroshi-plugin-reject-headers-in-too-long")
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Reject headers in too long"
  override def description: Option[String]                 =
    "This plugin remove all headers to backend with a length above a max".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(RejectHeaderConfig())

  override def noJsForm: Boolean = true

  override def configFlow: Seq[String] = RejectHeaderConfig.configFlow

  override def configSchema: Option[JsObject] = RejectHeaderConfig.configSchema

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val config = ctx.cachedConfig(internalName)(RejectHeaderConfig.format).getOrElse(RejectHeaderConfig())
    Right(
      ctx.otoroshiRequest.copy(
        headers = ctx.otoroshiRequest.headers.filter {
          case (key, value) if value.length > config.value => {
            HeaderTooLongAlert(key, value, "", "remove", "client", "plugin", ctx.otoroshiRequest, ctx.route, env)
              .toAnalytics()
            logger.error(
              s"removing header '${key}' from request to backend because it's too long. route is ${ctx.route.name} / ${ctx.route.id}. header value length is '${value.length}'"
            )
            false
          }
          case _                                           => true
        }
      )
    )
  }
}

class RejectHeaderOutTooLong extends NgRequestTransformer {

  private val logger                             = Logger("otoroshi-plugin-reject-headers-out-too-long")
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Reject headers out too long"
  override def description: Option[String]                 =
    "This plugin remove all headers from backend with a length above a max".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(RejectHeaderConfig())

  override def noJsForm: Boolean = true

  override def configFlow: Seq[String] = RejectHeaderConfig.configFlow

  override def configSchema: Option[JsObject] = RejectHeaderConfig.configSchema

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val config = ctx.cachedConfig(internalName)(RejectHeaderConfig.format).getOrElse(RejectHeaderConfig())
    Right(
      ctx.otoroshiResponse.copy(
        headers = ctx.otoroshiResponse.headers.filter {
          case (key, value) if value.length > config.value => {
            HeaderTooLongAlert(
              key,
              value,
              "",
              "remove",
              "client",
              "plugin",
              NgPluginHttpRequest.fromRequest(ctx.request),
              ctx.route,
              env
            ).toAnalytics()
            logger.error(
              s"removing header '${key}' from response to client because it's too long. route is ${ctx.route.name} / ${ctx.route.id}. header value length is '${value.length}'"
            )
            false
          }
          case _                                           => true
        }
      )
    )
  }
}

case class HeaderTooLongAlert(
    headerName: String,
    headerValue: String,
    newHeaderValue: String,
    action: String,
    to: String,
    from: String,
    request: NgPluginHttpRequest,
    route: NgRoute,
    env: Env
) extends AlertEvent {

  val `@id`: String          = env.snowflakeGenerator.nextIdStr()
  val `@timestamp`: DateTime = DateTime.now()

  override def `@service`: String   = "Otoroshi"
  override def `@serviceId`: String = "--"

  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  override def toJson(using _env: Env): JsValue =
    Json.obj(
      "@id"                 -> `@id`,
      "@timestamp"          -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"               -> `@type`,
      "@product"            -> _env.eventsName,
      "@serviceId"          -> `@serviceId`,
      "@service"            -> `@service`,
      "@env"                -> env.env,
      "alert"               -> "HeaderTooLongAlert",
      "action"              -> action,
      "to"                  -> to,
      "from"                -> from,
      "header_name"         -> headerName,
      "header_value"        -> headerValue,
      "header_value_length" -> headerValue,
      "new_header_value"    -> headerValue,
      "request"             -> request.json
    )
}

class LimitHeaderInTooLong extends NgRequestTransformer {

  private val logger                             = Logger("otoroshi-plugin-limit-headers-in-too-long")
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = true
  override def name: String                                = "Limit headers in too long"
  override def description: Option[String]                 =
    "This plugin limit all headers to backend with a length above a max".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(RejectHeaderConfig())

  override def noJsForm: Boolean = true

  override def configFlow: Seq[String] = RejectHeaderConfig.configFlow

  override def configSchema: Option[JsObject] = RejectHeaderConfig.configSchema

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val config = ctx.cachedConfig(internalName)(RejectHeaderConfig.format).getOrElse(RejectHeaderConfig())
    Right(
      ctx.otoroshiRequest.copy(
        headers = ctx.otoroshiRequest.headers.map {
          case (key, value) if value.length > config.value => {
            val newValue = value.substring(0, config.value.toInt - 1)
            HeaderTooLongAlert(key, value, newValue, "limit", "backend", "plugin", ctx.otoroshiRequest, ctx.route, env)
              .toAnalytics()
            logger.error(
              s"limiting header '${key}' from request to backend because it's too long. route is ${ctx.route.name} / ${ctx.route.id}. header value length is '${value.length}'"
            )
            (key, newValue)
          }
          case (key, value)                                => (key, value)
        }
      )
    )
  }
}

class LimitHeaderOutTooLong extends NgRequestTransformer {

  private val logger                             = Logger("otoroshi-plugin-limit-headers-out-too-long")
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Headers)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand

  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = false
  override def transformsResponse: Boolean                 = true
  override def transformsError: Boolean                    = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = false
  override def name: String                                = "Limit headers out too long"
  override def description: Option[String]                 =
    "This plugin limit all headers from backend with a length above a max".some
  override def defaultConfigObject: Option[NgPluginConfig] = Some(RejectHeaderConfig())

  override def noJsForm: Boolean = true

  override def configFlow: Seq[String] = RejectHeaderConfig.configFlow

  override def configSchema: Option[JsObject] = RejectHeaderConfig.configSchema

  override def transformResponseSync(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpResponse] = {
    val config = ctx.cachedConfig(internalName)(RejectHeaderConfig.format).getOrElse(RejectHeaderConfig())
    Right(
      ctx.otoroshiResponse.copy(
        headers = ctx.otoroshiResponse.headers.map {
          case (key, value) if value.length > config.value => {
            val newValue = value.substring(0, config.value.toInt - 1)
            HeaderTooLongAlert(
              key,
              value,
              newValue,
              "limit",
              "client",
              "plugin",
              NgPluginHttpRequest.fromRequest(ctx.request),
              ctx.route,
              env
            ).toAnalytics()
            logger.error(
              s"limiting header '${key}' from response to client because it's too long. route is ${ctx.route.name} / ${ctx.route.id}. header value length is '${value.length}' and value is '${value}', new value is '${newValue}'"
            )
            (key, newValue)
          }
          case (key, value)                                => (key, value)
        }
      )
    )
  }
}
