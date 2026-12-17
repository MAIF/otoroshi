package otoroshi.controllers.adminapi

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.actions.{ApiAction, ApiActionContext}
import otoroshi.api.plan.*
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Audit}
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.streams.Accumulator
import play.api.mvc.*

import scala.concurrent.{ExecutionContext, Future}

/**
 * Plans and applies a set of entities of the admin api:
 * - POST /api/resources/_plan answers what an apply would do with each entity (create, update with a diff, delete,
 *   unchanged), and what prevents it: nothing is written
 * - POST /api/resources/_apply applies the plan when it holds no error, all or nothing
 * The payload is a json array of entities (or a json envelope `{"options": {...}, "resources": [...]}`), a ndjson
 * payload, or yaml documents separated by `---`. An entity is flat (`kind`, then its fields) or kubernetes style
 * (`apiVersion`, `kind`, `metadata`, `spec`). An entry with `"$delete": true` deletes the entity.
 */
class ResourcesPlanController(ApiAction: ApiAction, cc: ControllerComponents)(using env: Env)
    extends AbstractController(cc) {

  private given ec: ExecutionContext = env.otoroshiExecutionContext
  private given mat: Materializer    = env.otoroshiMaterializer

  private val sourceBodyParser = BodyParser("ResourcesPlanController BodyParser") { _ =>
    Accumulator.source[ByteString].map(Right.apply)(using env.otoroshiExecutionContext)
  }

  private def computePlan(
      ctx: ApiActionContext[Source[ByteString, ?]]
  ): Future[Either[Result, ResourcesPlan]] = {
    ctx.request.body.runFold(ByteString.empty)(_ ++ _).flatMap { bytes =>
      val input = PlanInput.parse(bytes.utf8String, ctx.request.contentType)
      PlanOptions.from(input.options, ctx.request.queryString) match {
        case Left(error)    =>
          Left(BadRequest(Json.obj("error" -> "bad_request", "error_description" -> error))).vfuture
        case Right(options) => new ResourcesPlanner(ctx, options).plan(input).map(Right.apply)
      }
    }
  }

  private def audit(ctx: ApiActionContext[?], plan: ResourcesPlan, outcome: ApplyOutcome): Unit = {
    Audit.send(
      AdminApiEvent(
        env.snowflakeGenerator.nextIdStr(),
        env.env,
        Some(ctx.apiKey),
        ctx.user,
        "RESOURCES_APPLY",
        s"User applied a plan of ${plan.entities.size} entities (${outcome.status})",
        ctx.from,
        ctx.ua,
        Json.obj("plan_hash" -> plan.hash, "summary" -> plan.summary, "apply" -> outcome.json)
      )
    )
  }

  // POST /api/resources/_plan
  def planResources() = ApiAction.async(sourceBodyParser) { ctx =>
    computePlan(ctx).map {
      case Left(result) => result
      case Right(plan)  => Ok(plan.json("plan", applied = false, None))
    }
  }

  // POST /api/resources/_apply
  def applyResources() = ApiAction.async(sourceBodyParser) { ctx =>
    computePlan(ctx).flatMap {
      case Left(result)                                            => result.vfuture
      case Right(plan) if !plan.valid                              =>
        val outcome = ApplyOutcome("refused", 400, reason = "the plan holds errors: nothing was written".some)
        BadRequest(plan.json("apply", applied = false, outcome.json.some)).vfuture
      case Right(plan) if plan.options.planHash.exists(_ != plan.hash) =>
        val outcome = ApplyOutcome(
          "refused",
          409,
          reason = s"the plan changed since the plan ${plan.options.planHash.get} was computed: nothing was written".some
        )
        Conflict(plan.json("apply", applied = false, outcome.json.some)).vfuture
      case Right(plan)                                             =>
        new ResourcesApplier(ctx).apply(plan).map { outcome =>
          audit(ctx, plan, outcome)
          Status(outcome.httpStatus)(plan.json("apply", applied = outcome.applied, outcome.json.some))
        }
    }
  }
}
