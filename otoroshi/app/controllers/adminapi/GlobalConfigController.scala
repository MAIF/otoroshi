package otoroshi.controllers.adminapi

import otoroshi.actions.ApiAction
import org.apache.pekko.http.scaladsl.util.FastFuture
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Alerts, Audit, GlobalConfigModification}
import otoroshi.models.GlobalConfig
import otoroshi.models.RightsChecker
import otoroshi.models.TlsSettings
import otoroshi.utils.json.JsonOperationsHelper
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{AbstractController, ControllerComponents}
import otoroshi.utils.json.JsonPatchHelpers.patchJsonSafe
import otoroshi.utils.syntax.implicits.*

class GlobalConfigController(ApiAction: ApiAction, cc: ControllerComponents)(using env: Env)
    extends AbstractController(cc) {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  lazy val logger = Logger("otoroshi-global-config-api")

  def globalConfig(fields: Option[String]) = {
    val expectedFields = fields.map(_.split(",").toSeq).getOrElse(Seq.empty[String]).toSeq
    val hasFields      = expectedFields.nonEmpty
    ApiAction.async { ctx =>
      ctx.checkRights(RightsChecker.SuperAdminOnly) {
        env.datastores.globalConfigDataStore.findById("global").map {
          case None     => NotFound(Json.obj("error" -> "GlobalConfig not found"))
          case Some(ak) => {
            Audit.send(
              AdminApiEvent(
                env.snowflakeGenerator.nextIdStr(),
                env.env,
                Some(ctx.apiKey),
                ctx.user,
                "ACCESS_GLOBAL_CONFIG",
                s"User accessed global Otoroshi config",
                ctx.from,
                ctx.ua
              )
            )

            if (hasFields) {
              Ok(JsonOperationsHelper.filterJson(ak.toJson.as[JsObject], expectedFields))
            } else {
              Ok(ak.toJson)
            }
          }
        }
      }
    }
  }

  def updateGlobalConfig() =
    ApiAction.async(parse.json) { ctx =>
      ctx.checkRights(RightsChecker.SuperAdminOnly) {
        val user = ctx.user.getOrElse(ctx.apiKey.toJson)
        val body = ctx.request.body
        GlobalConfig.fromJsonSafe(body) match {
          case JsError(e)      => FastFuture.successful(BadRequest(Json.obj("error" -> "Bad GlobalConfig format")))
          case JsSuccess(_, _) => {
            ctx.validateEntity(body, "global-config") match {
              case Left(errs) =>
                FastFuture.successful(BadRequest(Json.obj("error" -> "Bad GlobalConfig format", "details" -> errs)))
              case Right(_)   => {
                env.datastores.globalConfigDataStore.findById("global").map(_.get).flatMap { conf =>
                  val ak     = GlobalConfig.fromJsons(TlsSettings.withStoredStrictValidation(body, conf.toJson.some))
                  val admEvt = AdminApiEvent(
                    env.snowflakeGenerator.nextIdStr(),
                    env.env,
                    Some(ctx.apiKey),
                    ctx.user,
                    "UPDATE_GLOBAL_CONFIG",
                    s"User updated global Otoroshi config",
                    ctx.from,
                    ctx.ua,
                    ctx.request.body
                  )
                  Audit.send(admEvt)
                  Alerts.send(
                    GlobalConfigModification(
                      env.snowflakeGenerator.nextIdStr(),
                      env.env,
                      user,
                      conf.toJson,
                      ak.toJson,
                      admEvt,
                      ctx.from,
                      ctx.ua
                    )
                  )
                  ak.save().map(_ => Ok(ak.json))
                }
              }
            }
          }
        }
      }
    }

  def patchGlobalConfig() =
    ApiAction.async(parse.json) { ctx =>
      ctx.checkRights(RightsChecker.SuperAdminOnly) {
        val user = ctx.user.getOrElse(ctx.apiKey.toJson)
        env.datastores.globalConfigDataStore.findById("global").map(_.get).flatMap { conf =>
          val currentConfigJson = conf.toJson
          val patched           = patchJsonSafe(ctx.request.body, currentConfigJson)
          val newConfigJson     =
            patched.map(TlsSettings.withStoredStrictValidation(_, currentConfigJson.some)).getOrElse(JsNull)
          // a patch that cannot be applied must not save the defaults of the global config
          patched.fold[Either[JsValue, JsValue]](error => Left(JsString(error)), ctx.validateEntity(_, "global-config")) match {
            case Left(errs) =>
              FastFuture.successful(BadRequest(Json.obj("error" -> "Bad GlobalConfig format", "details" -> errs)))
            case Right(_)   => {
              GlobalConfig.fromJsonSafe(newConfigJson) match {
                case JsError(e)       => FastFuture.successful(BadRequest(Json.obj("error" -> "Bad GlobalConfig format")))
                case JsSuccess(ak, _) => {
                  val admEvt = AdminApiEvent(
                    env.snowflakeGenerator.nextIdStr(),
                    env.env,
                    Some(ctx.apiKey),
                    ctx.user,
                    "UPDATE_GLOBAL_CONFIG",
                    s"User updated global Otoroshi config",
                    ctx.from,
                    ctx.ua,
                    ctx.request.body
                  )
                  Audit.send(admEvt)
                  Alerts.send(
                    GlobalConfigModification(
                      env.snowflakeGenerator.nextIdStr(),
                      env.env,
                      user,
                      conf.toJson,
                      ak.toJson,
                      admEvt,
                      ctx.from,
                      ctx.ua
                    )
                  )
                  ak.save().map(_ => Ok(ak.json))
                }
              }
            }
          }
        }
      }
    }
}
