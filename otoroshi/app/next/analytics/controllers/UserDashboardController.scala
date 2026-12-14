package otoroshi.next.analytics.controllers

import otoroshi.actions.{ApiAction, ApiActionContext}
import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{AbstractController, Action, AnyContent, ControllerComponents}

import scala.concurrent.Future

class UserDashboardController(ApiAction: ApiAction, cc: ControllerComponents)(using env: Env)
    extends AbstractController(cc) {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  private val logger = Logger("otoroshi-user-dashboard-api")

  private def requireSuperAdmin(
      ctx: ApiActionContext[?]
  )(f: => Future[play.api.mvc.Result]): Future[play.api.mvc.Result] = {
    if (ctx.userIsSuperAdmin) f
    else Forbidden(Json.obj("error" -> "super admin only")).future
  }

  // ----- POST /api/analytics/dashboards/_restore-defaults --------------------

  def restoreDefaults: Action[AnyContent] = ApiAction.async { ctx =>
    requireSuperAdmin(ctx) {
      // the default dashboards to restore, all the missing ones without it
      val defaultIds = ctx.request.queryString
        .getOrElse("default_id", Seq.empty)
        .flatMap(_.split(","))
        .map(_.trim)
        .filter(_.nonEmpty)
      otoroshi.next.analytics.defaults.DefaultDashboards
        .restore(defaultIds)
        .map { created =>
          Ok(Json.obj("created" -> JsArray(created.map(JsString.apply)), "count" -> created.size))
        }
        .recover { case e: Throwable =>
          logger.error("[user-dashboard-api] error while restoring default dashboards", e)
          InternalServerError(Json.obj("error" -> e.getMessage))
        }
    }
  }
}
