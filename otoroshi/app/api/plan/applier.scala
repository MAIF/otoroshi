package otoroshi.api.plan

import org.apache.pekko.util.ByteString
import otoroshi.actions.ApiActionContext
import otoroshi.api.WriteAction
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Audit}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/**
 * What an apply did
 *
 * @param status     applied (every operation was done), nothing_to_apply, rolled_back (an operation failed and the
 *                   ones done before it were undone), rollback_failed (an operation failed and some of the ones done
 *                   before it could not be undone), refused (the plan holds errors, the hash of the plan does not
 *                   match, or an apply is already writing some of its entities)
 * @param httpStatus the status of the response of the admin api
 */
case class ApplyOutcome(status: String, httpStatus: Int, operations: Seq[JsValue] = Seq.empty, reason: Option[String] = None) {
  def applied: Boolean = status == "applied" || status == "nothing_to_apply"
  def json: JsValue    = Json.obj(
    "status"     -> status,
    "operations" -> JsArray(operations)
  ) ++ reason.map(r => Json.obj("reason" -> r)).getOrElse(Json.obj())
}

object ResourcesApplier {
  // the entities an apply is writing, on this instance: two applies never write the same entity at once
  private val writing = new TrieMap[String, String]()
}

/**
 * Applies a plan with no error, all or nothing: the entities are written and deleted in the order of the plan, through
 * the same write and delete paths as the generic admin api. When an operation fails, the operations done before it
 * are undone in reverse order, by putting back the stored value of each entity as it was read just before the
 * operation. What a deletion took with it (the subscriptions and the apikeys of an api, the apikeys of a
 * subscription) and the side effects of the write checks are not undone.
 */
class ResourcesApplier(ctx: ApiActionContext[?])(using env: Env) {

  private val logger                 = Logger("otoroshi-resources-plan")
  private given ec: ExecutionContext = env.otoroshiExecutionContext

  private case class Done(entity: PlannedEntity, key: String, before: Option[ByteString])

  private def operationJson(entity: PlannedEntity, status: String, error: Option[String] = None): JsValue =
    Json.obj(
      "kind"   -> entity.kind,
      "id"     -> entity.id,
      "action" -> entity.action,
      "status" -> status
    ) ++ error.map(e => Json.obj("error" -> e)).getOrElse(Json.obj())

  private def audit(entity: PlannedEntity, written: JsValue): Unit = {
    entity.resource.foreach { resource =>
      val (action, verb) = entity.action match {
        case Some("create") => ("CREATE", "created")
        case Some("update") => ("UPDATE", "updated")
        case _              => ("DELETE", "deleted")
      }
      Audit.send(
        AdminApiEvent(
          env.snowflakeGenerator.nextIdStr(),
          env.env,
          Some(ctx.apiKey),
          ctx.user,
          s"${action}_${resource.singularName.toUpperCase()}",
          s"User $verb a ${resource.singularName} (resources apply)",
          ctx.from,
          ctx.ua,
          written
        )
      )
    }
  }

  private def errorMessage(err: JsValue): String = err match {
    case JsString(str) => str
    case obj: JsObject =>
      obj
        .select("error_description")
        .asOpt[String]
        .orElse(obj.select("error").asOpt[String])
        .getOrElse((obj - "http_status_code").stringify)
    case other         => other.stringify
  }

  // one operation of the plan, and the stored value of its entity just before it
  private def operate(entity: PlannedEntity): Future[Either[String, Done]] = {
    (entity.resource, entity.id) match {
      case (Some(resource), Some(id)) =>
        val key     = resource.access.key(id)
        val version = resource.version.name
        env.datastores.rawDataStore.get(key).flatMap { before =>
          val result: Future[Either[String, JsValue]] = entity.action match {
            case Some("delete") =>
              resource.access.deleteOne(version, id, resource.singularName).map {
                case Left(err) => Left(errorMessage(err))
                case Right(_)  => Right(Json.obj("id" -> id))
              }
            case _              =>
              val action = if (entity.action.contains("create")) WriteAction.Create else WriteAction.Update
              resource.access
                .create(version, resource.singularName, id.some, entity.content.getOrElse(Json.obj()), action, entity.stored)
                .map(_.left.map(errorMessage))
          }
          result.map {
            case Left(error)    => Left(error)
            case Right(written) =>
              audit(entity, written)
              Right(Done(entity, key, before))
          }
        }
      case _                          => Left("the entity has no kind or no id").vfuture
    }
  }.recover { case e: Throwable => Left(e.getMessage) }

  // puts back the stored value of an entity as it was before its operation
  private def undo(done: Done): Future[Either[String, Unit]] = {
    (done.before match {
      case None        => env.datastores.rawDataStore.del(Seq(done.key)).map(_ => Right(()))
      case Some(value) => env.datastores.rawDataStore.set(done.key, value, None).map(_ => Right(()))
    }).recover { case e: Throwable => Left(e.getMessage) }
  }

  private def rollback(done: Seq[Done]): Future[Seq[(Done, Either[String, Unit])]] = {
    done.reverse.foldLeft(Seq.empty[(Done, Either[String, Unit])].vfuture) { (acc, d) =>
      acc.flatMap(results => undo(d).map(r => results :+ (d, r)))
    }
  }

  def apply(plan: ResourcesPlan): Future[ApplyOutcome] = {
    val operations = plan.order.filter(_.writes)
    val keys       = operations.flatMap(_.key).map { case (k, i) => s"$k:$i" }
    val owner      = env.snowflakeGenerator.nextIdStr()
    if (operations.isEmpty) {
      ApplyOutcome("nothing_to_apply", 200).vfuture
    } else {
      val busy = ResourcesApplier.writing.synchronized {
        val taken = keys.filter(ResourcesApplier.writing.contains)
        if (taken.isEmpty) keys.foreach(k => ResourcesApplier.writing.put(k, owner))
        taken
      }
      if (busy.nonEmpty) {
        ApplyOutcome(
          "refused",
          409,
          reason = s"another apply is writing ${busy.mkString(", ")}: nothing was written".some
        ).vfuture
      } else {
        // one operation after the other, the first failure stops them
        def run(remaining: Seq[PlannedEntity], done: Seq[Done]): Future[(Seq[Done], Option[(PlannedEntity, String)])] =
          remaining match {
            case Seq()           => (done, None).vfuture
            case entity +: rest  =>
              operate(entity).flatMap {
                case Left(error) => (done, Some((entity, error))).vfuture
                case Right(d)    => run(rest, done :+ d)
              }
          }
        run(operations, Seq.empty)
          .flatMap {
            case (done, None)                  =>
              ApplyOutcome("applied", 200, done.map(d => operationJson(d.entity, "done"))).vfuture
            case (done, Some((failed, error))) =>
              logger.warn(s"resources apply failed on ${failed.label}: $error, rolling back ${done.size} operations")
              rollback(done).map { undone =>
                val failedRollback = undone.exists(_._2.isLeft)
                val notRun         = operations.dropWhile(_ != failed).drop(1)
                ApplyOutcome(
                  if (failedRollback) "rollback_failed" else "rolled_back",
                  500,
                  undone.reverse.map {
                    case (d, Right(_))  => operationJson(d.entity, "rolled_back")
                    case (d, Left(err)) => operationJson(d.entity, "rollback_failed", err.some)
                  } ++ Seq(operationJson(failed, "failed", error.some)) ++ notRun.map(e => operationJson(e, "not_run")),
                  s"the ${failed.action.getOrElse("write")} of ${failed.label} failed: $error".some
                )
              }
          }
          .andThen { case _ =>
            ResourcesApplier.writing.synchronized {
              keys.foreach(k => ResourcesApplier.writing.remove(k, owner))
            }
          }
      }
    }
  }
}
