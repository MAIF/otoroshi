package otoroshi.next.controllers.adminapi

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import otoroshi.next.models.{
  Api,
  ApiDeployment,
  ApiDeprecated,
  ApiExternalRoutes,
  ApiPlan,
  ApiPlanStatus,
  ApiPublished,
  ApiRemoved,
  ApiStaging,
  ApiSubscription,
  ApiSubscriptionDisabled,
  ApiSubscriptionEnabled,
  ApiSubscriptionPending
}
import org.joda.time.DateTime
import otoroshi.actions.{ApiAction, ApiActionContext}
import otoroshi.api.WriteAction
import otoroshi.api.WriteAction.Create
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, ApiDeploymentEvent, Audit}
import otoroshi.models.{ApiKey, Draft, EntityKind, FakeEntityLocationSupport}
import otoroshi.next.models.{NgClientConfig, NgRoute}
import otoroshi.next.services.ApiConsistencyService
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.{JsArray, JsError, JsObject, JsSuccess, JsValue, Json, Reads}
import play.api.mvc.*

import java.util.concurrent.TimeUnit
import scala.+:
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration

class ApisController(ApiAction: ApiAction, cc: ControllerComponents)(using env: Env) extends AbstractController(cc) {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  lazy val logger = Logger("otoroshi-apis-controller")

  case class RouteStats(
      calls: Long = 0,
      dataIn: Long = 0,
      dataOut: Long = 0,
      rate: Double = 0.0,
      duration: Double = 0.0,
      overhead: Double = 0.0
  ) {
    def json = Json.obj(
      "calls"    -> calls,
      "dataIn"   -> dataIn,
      "dataOut"  -> dataOut,
      "rate"     -> round(rate),
      "duration" -> round(duration),
      "overhead" -> round(overhead)
    )

    private def round(value: Double): Double = {
      if (value == 0 || value.toString == "Infinity") {
        0
      } else {
        (value * 100).round / 100.toDouble
      }
    }
  }

  def draftLiveStats(id: String, every: Option[Int]) =
    ApiAction.async { ctx =>
      ctx.canReadService(id) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_LIVESTATS_OF_DRAFT",
            "User accessed draft livestats",
            ctx.from,
            ctx.ua,
            Json.obj("draftId" -> id)
          )
        )

        def fetch(): Future[JsObject] = {
          env.datastores.draftsDataStore.findById(id) flatMap {
            case None      => Json.obj().vfuture
            case Some(api) =>
              Api.format
                .reads(api.content)
                .get
                .toRoutes
                .flatMap(routes => Future.sequence(routes.map(getStatsOfRoute)))
                .map(stats => foldStats(stats).json)
          }
        }

        every match {
          case Some(millis) =>
            Ok.chunked(
              Source
                .tick(FiniteDuration(0, TimeUnit.MILLISECONDS), FiniteDuration(millis, TimeUnit.MILLISECONDS), NotUsed)
                .flatMapConcat(_ => Source.future(fetch()))
                .map(json => s"data: ${Json.stringify(json)}\n\n")
            ).as("text/event-stream")
              .future
          case None         =>
            Ok.chunked(Source.single(1).flatMapConcat(_ => Source.future(fetch()))).as("application/json").future
        }
      }
    }

  def findAllByKind(kind: String) =
    ApiAction.async { ctx =>
      env.datastores.draftsDataStore.findAll().map { drafts =>
        // a draft carries the whole entity it drafts, it is only visible to whoever can read that entity
        Results.Ok(JsArray(drafts.filter(d => d.id.startsWith(kind) && ctx.canUserReadJson(d.content, Seq(EntityKind("proxy.otoroshi.io", "drafts")))).map(_.json)))
      }
    }

  // the calls, the data and the rates of the routes add up. their duration and overhead are averages per call: the
  // ones of the api are their averages weighted by the calls of each route
  def foldStats(stats: Seq[RouteStats]) = {
    val summed = stats.foldLeft(RouteStats()) { case (acc, item) =>
      acc.copy(
        calls = acc.calls + item.calls,
        dataIn = acc.dataIn + item.dataIn,
        dataOut = acc.dataOut + item.dataOut,
        rate = acc.rate + item.rate,
        duration = acc.duration + item.duration * item.calls,
        overhead = acc.overhead + item.overhead * item.calls
      )
    }
    if (summed.calls == 0) summed.copy(duration = 0.0, overhead = 0.0)
    else summed.copy(duration = summed.duration / summed.calls, overhead = summed.overhead / summed.calls)
  }

  def getStatsOfRoute(route: NgRoute) = {
    for {
      calls    <- env.datastores.serviceDescriptorDataStore.calls(route.id)
      dataIn   <- env.datastores.serviceDescriptorDataStore.dataInFor(route.id)
      dataOut  <- env.datastores.serviceDescriptorDataStore.dataOutFor(route.id)
      rate     <- env.datastores.serviceDescriptorDataStore.callsPerSec(route.id)
      duration <- env.datastores.serviceDescriptorDataStore.callsDuration(route.id)
      overhead <- env.datastores.serviceDescriptorDataStore.callsOverhead(route.id)
    } yield {
      RouteStats(
        calls = calls,
        dataIn = dataIn,
        dataOut = dataOut,
        rate = rate,
        duration = duration,
        overhead = overhead
      )
    }
  }

  def liveStats(id: String, every: Option[Int]) =
    ApiAction.async { ctx =>
      ctx.canReadService(id) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_LIVESTATS",
            "User accessed api livestats",
            ctx.from,
            ctx.ua,
            Json.obj("apiId" -> id)
          )
        )

        def fetch(): Future[JsObject] = {
          env.datastores.apiDataStore.findById(id) flatMap {
            case None      => Json.obj().vfuture
            case Some(api) =>
              api.toRoutes
                .flatMap(routes => Future.sequence(routes.map(getStatsOfRoute)))
                .map(stats => foldStats(stats).json)
          }
        }

        every match {
          case Some(millis) =>
            Ok.chunked(
              Source
                .tick(FiniteDuration(0, TimeUnit.MILLISECONDS), FiniteDuration(millis, TimeUnit.MILLISECONDS), NotUsed)
                .flatMapConcat(_ => Source.future(fetch()))
                .map(json => s"data: ${Json.stringify(json)}\n\n")
            ).as("text/event-stream")
              .future
          case None         =>
            Ok.chunked(Source.single(1).flatMapConcat(_ => Source.future(fetch()))).as("application/json").future
        }
      }
    }

  def start(id: String) = {
    ApiAction.async { ctx =>
      ctx.canWriteService(id) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_APIS",
            "User started the api",
            ctx.from,
            ctx.ua,
            Json.obj("apiId" -> id)
          )
        )

        toggleApiRoutesStatus(id, newStatus = true)
      }
    }
  }

  def toggleApiRoutesStatus(apiId: String, newStatus: Boolean): Future[Result] = {
    env.datastores.apiDataStore.findById(apiId).flatMap {
      case Some(api) =>
        env.datastores.apiDataStore
          // starting an api publishes it, stopping it only disables its routes: a staging api stays in staging
          .set(
            api.copy(
              state = if (newStatus) ApiPublished else api.state,
              routes = api.routes.map(route => route.copy(enabled = newStatus))
            )
          )
          .flatMap(_ => Results.Ok.future)
      case None      => Results.NotFound(Json.obj("error" -> "api not found")).future
    }
  }

  def stop(id: String) = {
    ApiAction.async { ctx =>
      ctx.canWriteService(id) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_APIS",
            "User stopped the api",
            ctx.from,
            ctx.ua,
            Json.obj("apiId" -> id)
          )
        )

        toggleApiRoutesStatus(id, newStatus = false)
      }
    }
  }

  def getRoute(apiId: String, routeId: String) = {
    ApiAction.async { ctx =>
      ctx.canReadService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_APIS",
            "User get route of api",
            ctx.from,
            ctx.ua,
            Json.obj("apiId" -> apiId, "routeId" -> routeId)
          )
        )

        val notFoundMessage = Json.obj("error" -> "route not found")

        env.datastores.apiDataStore
          .findById(apiId)
          .flatMap {
            // a route the api does not have is not found, like an api that does not exist
            case Some(api) =>
              api.routes.find(_.id == routeId) match {
                case None        => Results.NotFound(notFoundMessage).vfuture
                case Some(route) =>
                  api.routeToNgRoute(route).map {
                    case Some(route) => Ok(route.json)
                    case None        => Results.NotFound(notFoundMessage)
                  }
              }
            case None      => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
          }
      }
    }
  }

  // the trial of the backoffice tester, on the route the proxy state serves for a route of the api: the routes of an
  // api that is not published or deprecated are not served, so they are not found
  def tryItRoute(apiId: String, routeId: String) = ApiAction.async(parse.byteString) { ctx =>
    ctx.canReadService(apiId) {
      env.proxyState.route(routeId).filter(_.apiRef.exists(_.id == apiId)) match {
        case None        => AdminApiTryIt.notFound.vfuture
        case Some(route) => AdminApiTryIt.run(ctx, route)
      }
    }
  }

  // the default settings of a client: the api is not read, only the access to it is checked
  def getHttpClientSettings(apiId: String) = ApiAction.async { ctx =>
    ctx.canReadService(apiId) {
      Ok(NgClientConfig.default.json).future
    }
  }

  private def validateApi(api: Api): Either[Result, Api] = {
    if (!api.enabled)
      Left(BadRequest(Json.obj("error" -> "api is disabled")))
    else if (api.state == ApiDeprecated || api.state == ApiRemoved)
      Left(BadRequest(Json.obj("error" -> s"api is ${api.state.name}")))
    else
      Right(api)
  }

  private def validatePlan(api: Api, planId: String): Either[Result, ApiPlan] =
    api.plans.find(_.id == planId) match {
      case None                                                 => Left(BadRequest(Json.obj("error" -> "plan not found")))
      case Some(plan) if plan.status != ApiPlanStatus.Published =>
        Left(BadRequest(Json.obj("error" -> "plan is not published")))
      case Some(plan)                                           => Right(plan)
    }

  private def validateBody(ctx: ApiActionContext[JsValue]): Either[Result, ApiSubscription] =
    ctx.request.body
      .asOpt(using ApiSubscription.format)
      .toRight(BadRequest(Json.obj("error" -> "wrong subscription format")))

  // the subscription of the body is one to the plan of the path, in the api of the path: the rights are the ones on
  // that api, and that plan is the one that was validated. Naming another api or another plan in the body would
  // subscribe to it with them
  private def validateTarget(subscription: ApiSubscription, apiId: String, planId: String): Either[Result, Unit] =
    if (subscription.apiRef != apiId)
      Left(BadRequest(Json.obj("error" -> "the api of the subscription is not the api of the path")))
    else if (subscription.planRef != planId)
      Left(BadRequest(Json.obj("error" -> "the plan of the subscription is not the plan of the path")))
    else Right(())

  def closePlan(apiId: String, planId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User closed API plan",
            ctx.from,
            ctx.ua,
            Json.obj(
              "apiId"  -> apiId,
              "planId" -> planId
            )
          )
        )

        // Read the draft straight from the datastore (not proxyState, whose
        // cache lags behind writes) so a draft is visible right after it is
        // POSTed — keeping draft mode consistent with the non-draft path.
        def findDraft[A](id: String, fmt: Reads[A]): Future[Option[A]] =
          env.datastores.draftsDataStore
            .findById(id)
            .map(_.flatMap(draft => fmt.reads(draft.content).asOpt))

        val isDraft = ctx.request.getQueryString("version").contains("Draft")

        def findApi(): Future[Option[Api]] =
          if (isDraft) findDraft(apiId, Api.format)
          else env.datastores.apiDataStore.findById(apiId)

        findApi().flatMap {
          case None      => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
          case Some(api) =>
            val result = for {
              _ <- validateApi(api)
              _ <- api.plans.find(_.id == planId) match {
                     case None       => Left(BadRequest(Json.obj("error" -> "plan not found")))
                     case Some(plan) => Right(plan)
                   }
            } yield ()

            result match {
              case Left(err) => err.vfuture
              case Right(_)  =>
                // the plan is closed, not removed: the api is saved with the plan closed, as the backoffice does, and
                // the save deletes the subscriptions of the plan and their api keys
                val newApi = api.copy(plans = api.plans.map { plan =>
                  if (plan.id == planId) plan.copy(raw = plan.raw ++ Json.obj("status" -> "closed")) else plan
                })
                if (isDraft) {
                  ApiConsistencyService.applyApiChanges(api, newApi, isDraft = true).flatMap { saved =>
                    env.datastores.draftsDataStore.findById(apiId).flatMap {
                      case None        => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
                      case Some(draft) =>
                        env.datastores.draftsDataStore
                          .set(draft.copy(content = saved.json))
                          .map(_ => Ok(Json.obj("done" -> true)))
                    }
                  }
                } else {
                  Api.writeValidator(newApi, newApi.json, Some((api, api.json)), "api", Some(apiId), WriteAction.Update, env)
                    .flatMap {
                      case Left(err)    =>
                        Results
                          .Status(err.select("http_status_code").asOpt[Int].getOrElse(400))(err.asObject - "http_status_code")
                          .vfuture
                      case Right(saved) => env.datastores.apiDataStore.set(saved).map(_ => Ok(Json.obj("done" -> true)))
                    }
                }
            }
        }
      }
    }
  }

  def listImpactedSubscriptions(apiId: String, planId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User checked the impact of the changes on the plan",
            ctx.from,
            ctx.ua,
            Json.obj(
              "apiId"  -> apiId,
              "planId" -> planId
            )
          )
        )

        val isDraft = ctx.request.getQueryString("version").contains("Draft")

        def getPlanDraftSubscriptions(page: Int, plan: ApiPlan)(using
                                                                env: Env
        ): Future[Seq[JsValue]] = {
          implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

          env.datastores.draftsDataStore
            .streamedFindAndMat(
              draft =>
                draft.content.selectAsOptString("plan_ref").getOrElse("") == plan.id &&
                draft.content.selectAsOptString("api_ref").getOrElse("") == apiId,
              fetchSize = 50,
              page = page
            )(using ec, env.otoroshiMaterializer, env)
            .flatMap { subscriptions =>
              if (subscriptions.isEmpty || subscriptions.size < 50) {
                subscriptions.map(_.content).vfuture
              } else {
                getPlanDraftSubscriptions(page + 1, plan)
                  .map(subs => subscriptions.map(_.content) ++ subs)
              }
            }
        }

        def getPlanSubscriptions(page: Int, plan: ApiPlan)(using
                                                           env: Env
        ): Future[Seq[ApiSubscription]] = {
          implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

          env.datastores.apiSubscriptionDataStore
            .streamedFindAndMat(sub => sub.planRef == plan.id && sub.apiRef == apiId, fetchSize = 50, page = page)(using
              ec,
              env.otoroshiMaterializer,
              env
            )
            .flatMap { subscriptions =>
              if (subscriptions.isEmpty) {
                subscriptions.vfuture
              } else {
                if (subscriptions.size < 50) {
                  subscriptions.vfuture
                } else {
                  getPlanSubscriptions(page + 1, plan).map(subs => subscriptions ++ subs)
                }
              }
            }
        }

        // the body is the plan as it would be changed, the subscriptions are the ones of the plan of the path in the api
        ctx.request.body
          .asOpt[JsObject]
          .map(body => ApiPlan(body ++ Json.obj("id" -> planId)))
          .toRight(BadRequest(Json.obj("error" -> "wrong plan format"))) match {
          case Left(err)              => err.vfuture
          case Right(plan) if isDraft =>
            getPlanDraftSubscriptions(0, plan).map(subscriptions => Ok(JsArray(subscriptions)))
          case Right(plan)            => getPlanSubscriptions(0, plan).map(subscriptions => Ok(JsArray(subscriptions.map(_.json))))
        }
      }
    }
  }

  def subscribe(apiId: String, planId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User tried to subscribe to a plan of an API",
            ctx.from,
            ctx.ua,
            Json.obj(
              "apiId"  -> apiId,
              "planId" -> planId
            )
          )
        )

        val isDraft = ctx.request.getQueryString("version").contains("Draft")

        // Read the draft straight from the datastore (not proxyState, whose
        // cache lags behind writes) so a draft is visible right after it is
        // POSTed — keeping draft mode consistent with the non-draft path.
        def findDraft[A](id: String, fmt: Reads[A]): Future[Option[A]] =
          env.datastores.draftsDataStore
            .findById(id)
            .map(_.flatMap(draft => fmt.reads(draft.content).asOpt))

        def findApi(): Future[Option[Api]] =
          if (isDraft) findDraft(apiId, Api.format)
          else env.datastores.apiDataStore.findById(apiId)

        def saveSubscription(sub: ApiSubscription): Future[Boolean] =
          if (isDraft) {
            val draft = Draft(
              id = sub.id,
              content = ApiSubscription.format.writes(sub).as[JsObject],
              name = sub.name,
              description = sub.description,
              kind = "api-subscription"
            )
            env.datastores.draftsDataStore.set(draft)
          } else {
            env.datastores.apiSubscriptionDataStore.set(sub)
          }

        findApi().flatMap {
          case None      => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
          case Some(api) =>
            val result = for {
              validApi     <- validateApi(api)
              _validPlan   <- validatePlan(validApi, planId)
              subscription <- validateBody(ctx)
              _            <- validateTarget(subscription, apiId, planId)
            } yield subscription

            // the credential a subscription shares (an alias key) is shared by the ones who can write it: the one it
            // names, or the one of its owner when it names none ({"shared": true})
            def canShare(subscription: ApiSubscription): Future[Boolean] = {
              val named = ApiSubscription
                .sharedCredentials(subscription)
                .mapAsync(clientId => env.datastores.apiKeyDataStore.findById(clientId))
                .map(_.flatten)
              val owned =
                if (!ApiSubscription.sharesOwnerCredential(subscription)) Seq.empty[ApiKey].vfuture
                else
                  env.datastores.apiKeyDataStore
                    .findAll(force = true)
                    .map(apikeys => ApiSubscription.ownerCredentials(apikeys, subscription))
              // the credential it does not name is located where the subscription is, created there when there is
              // none. The one a subscription created at once writes after this check is not read here: the author has
              // to be allowed to write an api key there, whether the credential exists or not
              val there =
                !ApiSubscription.sharesOwnerCredential(subscription) ||
                ctx.canUserWrite(FakeEntityLocationSupport(subscription.location, Seq(ApiActionContext.apikeysKind)))
              for {
                namedKeys <- named
                ownedKeys <- owned
                // read from the datastore as they are: a credential that was just minted is not refused because the
                // proxy state does not have it as such yet (ApiActionContext.canUserGrantApikeyRights)
              } yield there && (namedKeys ++ ownedKeys).forall(apikey =>
                ctx.canUserWrite(apikey.copy(sharedCredential = apikey.sharedCredential.map(_.copy(minted = false))))
              )
            }

            result match {
              case Left(errorResult)   => errorResult.vfuture
              case Right(subscription) =>
                // pending before the validation, which mints the api key from the status: whatever the body says,
                // the key is created disabled, and confirm enables it
                val pending = subscription.copy(status = ApiSubscriptionPending)
                canShare(pending).flatMap {
                  case false =>
                    Forbidden(Json.obj("error" -> "you cannot share an api key you cannot write")).vfuture
                  case true  =>
                    ApiSubscription
                      .validate(pending.apiRef, pending, Create, isDraft = isDraft)
                      .flatMap {
                        case Left(error) => BadRequest(Json.obj("error" -> error)).vfuture
                        case Right(sub)  =>
                          saveSubscription(sub).map {
                            case true  => Ok(Json.obj("done" -> true))
                            case false => BadRequest(Json.obj("error" -> "something bad happened"))
                          }
                      }
                }
            }
        }
      }
    }
  }

  def confirmSubscription(apiId: String, subscriptionId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User tried to confirm a subscription",
            ctx.from,
            ctx.ua,
            Json.obj(
              "apiId"          -> apiId,
              "subscriptionId" -> subscriptionId
            )
          )
        )

        val isDraft = ctx.request.getQueryString("version").contains("Draft")

        // Read the draft straight from the datastore (not proxyState, whose
        // cache lags behind writes) so a draft is visible right after it is
        // POSTed — keeping draft mode consistent with the non-draft path.
        def findDraft[A](id: String, fmt: Reads[A]): Future[Option[A]] =
          env.datastores.draftsDataStore
            .findById(id)
            .map(_.flatMap(draft => fmt.reads(draft.content).asOpt))

        def findApi(): Future[Option[Api]] =
          if (isDraft) findDraft(apiId, Api.format)
          else env.datastores.apiDataStore.findById(apiId)

        def findSubscription(): Future[Option[ApiSubscription]] =
          if (isDraft) findDraft(subscriptionId, ApiSubscription.format)
          else env.datastores.apiSubscriptionDataStore.findById(subscriptionId)

        def enableSubscription(subscription: ApiSubscription): Future[Boolean] =
          if (isDraft) {
            env.datastores.draftsDataStore.findById(subscriptionId).flatMap {
              case None        => false.future
              case Some(draft) =>
                val updated = draft.copy(
                  content = draft.content.as[JsObject].deepMerge(Json.obj("status" -> ApiSubscriptionEnabled.name))
                )
                env.datastores.draftsDataStore.set(updated)
            }
          } else {
            // through the validation of an update, like the admin api: the api keys of the subscription follow its
            // status, a key created disabled is enabled with it
            val enabled = subscription.copy(status = ApiSubscriptionEnabled)
            ApiSubscription.validate(enabled.apiRef, enabled, WriteAction.Update, isDraft = false).flatMap {
              case Left(_)    => false.future
              case Right(sub) => env.datastores.apiSubscriptionDataStore.set(sub)
            }
          }

        findApi().flatMap {
          case None      => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
          case Some(api) =>
            validateApi(api) match {
              case Left(errorResult) => errorResult.vfuture
              case Right(_)          =>
                findSubscription().flatMap {
                  case None               =>
                    NotFound(Json.obj("error" -> "subscription not found")).future
                  // the rights are the ones on the api of the path: the subscription of another api is not one of its
                  // own, even when both apis have a plan with the same id
                  case Some(subscription) if subscription.apiRef != apiId =>
                    NotFound(Json.obj("error" -> "subscription not found")).future
                  case Some(subscription) =>
                    validatePlan(api, subscription.planRef) match {
                      case Left(_)  => BadRequest(Json.obj("error" -> "invalid plan")).future
                      case Right(_) =>
                        enableSubscription(subscription).map {
                          case true  => NoContent
                          case false => BadRequest(Json.obj("error" -> "something bad happened"))
                        }
                    }
                }
            }
        }
      }
    }
  }

  def duplicate(apiId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User tried to duplicate an API",
            ctx.from,
            ctx.ua,
            Json.obj("apiId" -> apiId)
          )
        )

        env.datastores.apiDataStore.findById(apiId) flatMap {
          case None      => Results.NotFound(Json.obj("error" -> "api not found")).vfuture
          case Some(api) =>
            val newApiId = s"api_${IdGenerator.uuid}"
            env.datastores.apiDataStore
              .set(
                api.copy(
                  id = newApiId,
                  state = ApiStaging,
                  deployments = Seq.empty,
                  // a route is adopted by one api, and adopting routes asks for rights on every team of the api that
                  // duplicating it does not check: the copy adopts no route
                  externalRoutes = ApiExternalRoutes.empty,
                  contextPath = ctx.request.body.selectAsOptString("contextPath").getOrElse("/vnew"),
                  version = ctx.request.body.selectAsOptString("version").getOrElse("vnew"),
                  metadata = api.metadata + ("copy_from_api" -> apiId)
                )
              )
              .map {
                case false => BadRequest(Json.obj("error" -> "failed to duplicate API"))
                case true  => Ok(Json.obj("id" -> newApiId))
              }
        }
      }
    }
  }

  def createNewVersion(apiId: String) = {
    ApiAction.async(parse.json) { ctx =>
      ctx.canWriteService(apiId) {
        Audit.send(
          AdminApiEvent(
            env.snowflakeGenerator.nextIdStr(),
            env.env,
            Some(ctx.apiKey),
            ctx.user,
            "ACCESS_SERVICE_API",
            "User tried to create a new API",
            ctx.from,
            ctx.ua,
            Json.obj(
              "apiId" -> apiId
            )
          )
        )

        env.datastores.apiDataStore.findById(apiId) flatMap {
          case None      => Results.NotFound(Json.obj("error" -> "api not found")).future
          case Some(api) =>
            ApiDeployment._fmt.reads(ctx.request.body) match {
              case JsError(_)               => Results.BadRequest(Json.obj("error" -> "bad entity")).future
              case JsSuccess(deployment, _) if ApiDeployment.refTooLong(deployment.ref) =>
                Results.BadRequest(ApiDeployment.refTooLongError).future
              case JsSuccess(deployment, _) =>
                env.datastores.draftsDataStore.findById(apiId) flatMap {
                  case None               => Results.NotFound(Json.obj("error" -> "the api has no draft to deploy")).future
                  case Some(draftWrapper) =>
                    Api.format.reads(draftWrapper.content) match {
                      case JsError(_)             => Results.NotFound(Json.obj("error" -> "the draft of the api cannot be read")).future
                      case JsSuccess(apiDraft, _) =>
                        val targetState = if (apiDraft.state == ApiStaging) ApiPublished else api.state
                        // the routes the draft adopts (external_routes), checked as Api.writeChecker and the
                        // write rights of the apis do: a route adopted by one api, by a writer of every team of the api
                        val conflicts   = Api.externalRouteConflicts(apiDraft.copy(id = api.id))
                        if (conflicts.nonEmpty) {
                          Results.BadRequest(Api.externalRouteConflictError(conflicts)).future
                        } else if (ctx.backOfficeUser.toOption.flatten.exists(user => Api.adoptsMoreThan(apiDraft, user))) {
                          Results.Forbidden(Api.adoptsMoreThanError).future
                        } else
                        // Redundant with Api.writeValidator (which apiDataStore.set bypasses):
                        // guards against deploying e.g. a `removed` API back to published.
                        if (!Api.isValidStateTransition(api.state, targetState, viaDeploy = true)) {
                          Results
                            .BadRequest(
                              Json.obj(
                                "error"             -> "invalid_deploy_transition",
                                "error_description" -> s"cannot deploy from '${api.state.name}' to '${targetState.name}'",
                                "from"              -> api.state.name,
                                "to"                -> targetState.name
                              )
                            )
                            .future
                        } else {
                          // Slim "design" snapshot of the deployed draft, shared with the deploys of the
                          // remote catalogs
                          val slimApiDefinition: JsValue = Api.deploymentDefinition(apiDraft)
                          val slimDeployment            = deployment.copy(apiDefinition = slimApiDefinition)
                          val updatedApi                 = apiDraft.copy(
                            deployments = (Seq(slimDeployment) ++ api.deployments).slice(0, ApiDeployment.historySize(env)),
                            id = api.id,
                            routes = apiDraft.routes.map(route => route.copy(id = s"${route.id}_prod")),
                            state = targetState,
                            documentation = api.documentation,
                            clients = api.clients
                          )

                          env.datastores.apiDataStore
                            .set(updatedApi)
                            .map(result => {
                              ApiDeploymentEvent(
                                `@id` = env.snowflakeGenerator.nextIdStr(),
                                `@timestamp` = DateTime.now(),
                                apiRef = slimDeployment.apiRef,
                                owner =
                                  if (slimDeployment.owner.isEmpty)
                                    ctx.user.map(user => Json.stringify(user)).getOrElse(slimDeployment.owner)
                                  else slimDeployment.owner,
                                at = slimDeployment.at,
                                apiDefinition = slimDeployment.apiDefinition,
                                version = api.version,
                                `@service` = api.name,
                                `@serviceId` = apiId,
                                deploymentId = slimDeployment.id,
                                ref = slimDeployment.ref
                              ).toAnalytics()

                              if (result) {
                                Results.Created(updatedApi.json)
                              } else
                                Results.BadRequest(Json.obj("error" -> "something wrong happened"))
                            })
                        }
                    }
                }
            }
        }
      }
    }
  }

  // the openapi document is fetched by otoroshi from a url chosen by the caller: only for someone who could create the api
  def fromOpenapi() = ApiAction.async(parse.json) { ctx =>
    if (!ctx.canUserWriteJson(ctx.request.body, Seq(EntityKind("apis.otoroshi.io", "apis")))) {
      ctx.fforbidden
    } else {
      val body = ctx.request.body
      (
        body.selectAsOptString("domain"),
        body.selectAsOptString("openapi"),
        body.selectAsOptString("contextPath"),
        body.selectAsOptString("backendHostname"),
        body.selectAsOptString("backendPath")
      ) match {
        case (Some(domain), Some(openapi), Some(contextPath), Some(backendHostname), Some(backendPath)) =>
          // an openapi that cannot be fetched (an url that is not valid or cannot be reached) or read is a bad request
          scala.util
            .Try(Api.fromOpenApi(domain, openapi, contextPath, backendHostname, backendPath))
            .fold(Future.failed, identity)
            .map(service => Ok(service.json))
            .recover { case scala.util.control.NonFatal(e) =>
              BadRequest(Json.obj("error" -> s"cannot read the openapi: ${e.getMessage}"))
            }
        case _                                                                                          => BadRequest(Json.obj("error" -> "missing values")).vfuture
      }
    }
  }
}
