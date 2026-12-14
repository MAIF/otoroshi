package otoroshi.next.plugins

import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.next.plugins.api.*
import otoroshi.plugins.log4j.Log4jExpressionParser
import otoroshi.utils.body.BodyUtils
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{Result, Results}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.*

case class NgLog4ShellFilterConfig(
    status: Int = 200,
    body: String = "",
    parseBody: Boolean = false,
    maxBodySize: Long = NgLog4ShellFilterConfig.defaultMaxBodySize
) extends NgPluginConfig {
  override def json: JsValue = Json.obj(
    "status"        -> status,
    "body"          -> body,
    "parse_body"    -> parseBody,
    "max_body_size" -> maxBodySize
  )
}

object NgLog4ShellFilterConfig {
  // the parsed body is held in memory, a bigger one is rejected
  val defaultMaxBodySize: Long = 10L * 1024L * 1024L
  val format = new Format[NgLog4ShellFilterConfig] {
    override def writes(o: NgLog4ShellFilterConfig): JsValue             = o.json
    override def reads(json: JsValue): JsResult[NgLog4ShellFilterConfig] = Try {
      NgLog4ShellFilterConfig(
        status = json.select("status").asOpt[Int].getOrElse(200),
        body = json.select("body").asOpt[String].getOrElse(""),
        parseBody = json.select("parse_body").asOpt[Boolean].getOrElse(false),
        maxBodySize = json.select("max_body_size").asOpt[Long].getOrElse(defaultMaxBodySize)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(c) => JsSuccess(c)
    }
  }
}

class NgLog4ShellFilter extends NgRequestTransformer {

  private val logger = Logger("otoroshi-plugins-log4shell")

  override def name: String                                = "Log4Shell mitigation plugin"
  override def description: Option[String]                 =
    "This plugin try to detect Log4Shell attacks in request and block them".some
  override def defaultConfigObject: Option[NgPluginConfig] = NgLog4ShellFilterConfig().some
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Security)
  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.CpuIntensive)

  def containsBadValue(value: String): Boolean = {
    if (value.contains("${")) {
      value.toLowerCase().contains("${jndi:rmi://") ||
      value.toLowerCase().contains("${jndi:http://") ||
      value.toLowerCase().contains("${jndi:ldap://") ||
      value.toLowerCase().contains("${jndi:") ||
      Log4jExpressionParser.parseAsExp(value).hasJndi
    } else {
      false
    }
  }

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val config           = ctx.cachedConfig(internalName)(NgLog4ShellFilterConfig.format).getOrElse(NgLog4ShellFilterConfig())
    val hasBadHeaders    = ctx.request.headers.toMap.values.flatten.exists(containsBadValue)
    val hasBadMethod     = containsBadValue(ctx.request.method)
    val hasBadPath       = containsBadValue(ctx.request.thePath)
    val hasBadQueryParam = containsBadValue(ctx.request.rawQueryString)
    if (logger.isDebugEnabled)
      logger.debug(
        s"hasBadHeaders: $hasBadHeaders, hasBadMethod: $hasBadMethod, hasBadPath: $hasBadPath, hasBadQueryParam: $hasBadQueryParam"
      )
    if (hasBadHeaders || hasBadMethod || hasBadPath || hasBadQueryParam) {
      Results.Status(config.status)(config.body).as("text/plain").leftf
    } else {
      if (config.parseBody && BodyUtils.hasBody(ctx.request)) {
        ctx.otoroshiRequest.body.limitWeighted(config.maxBodySize)(_.size).runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          val bodyStr = bodyRaw.utf8String
          if (containsBadValue(bodyStr)) {
            Results.Status(config.status)(config.body).as("text/plain").left
          } else {
            val source = Source(bodyRaw.grouped(32 * 1024).toList)
            ctx.otoroshiRequest.copy(body = source).right
          }
        }.recover { case _: StreamLimitReachedException =>
          Results.EntityTooLarge(Json.obj("error" -> "request body too large")).left
        }
      } else {
        ctx.otoroshiRequest.rightf
      }
    }
  }
}
