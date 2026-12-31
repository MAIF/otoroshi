package otoroshi.models

import otoroshi.next.models.{Api, ApiSubscription}
import otoroshi.actions.{ApiAction, ApiActionContext}
import otoroshi.api.{DeleteAction, WriteAction}
import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.{AbstractController, ControllerComponents}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class Draft(
    id: String,
    kind: String,
    content: JsValue,
    name: String,
    description: String,
    tags: Seq[String] = Seq.empty,
    metadata: Map[String, String] = Map.empty,
    location: otoroshi.models.EntityLocation = otoroshi.models.EntityLocation()
) extends otoroshi.models.EntityLocationSupport {
  def save()(using ec: ExecutionContext, env: Env) = env.datastores.draftsDataStore.set(this)
  override def internalId: String                     = id
  override def json: JsValue                          = Draft.format.writes(this)
  override def theName: String                        = name
  override def theDescription: String                 = description
  override def theTags: Seq[String]                   = tags
  override def theMetadata: Map[String, String]       = metadata
}

object Draft {
  def fromJsons(value: JsValue): Draft =
    try {
      format.reads(value).get
    } catch {
      case e: Throwable => throw e
    }
  val format                           = new Format[Draft] {
    override def writes(o: Draft): JsValue             = o.location.jsonWithKey ++ Json.obj(
      "id"          -> o.id,
      "name"        -> o.name,
      "description" -> o.description,
      "content"     -> o.content,
      "kind"        -> o.kind,
      "metadata"    -> o.metadata,
      "tags"        -> JsArray(o.tags.map(JsString.apply))
    )
    override def reads(json: JsValue): JsResult[Draft] = Try {
      Draft(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").as[String],
        content = (json \ "content").asOpt[JsValue].getOrElse(Json.obj()),
        kind = (json \ "kind").asOpt[String].getOrElse(""),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq
      )
    } match {
      case Failure(ex)    =>
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }

  def writeValidator(
      entity: Draft,
      body: JsValue,
      oldEntity: Option[(Draft, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, Draft]] = {
    validateSubscriptionDraft(entity, env) { subscription =>
      ApiSubscription.validate(subscription.apiRef, subscription, action, isDraft = true)(using env)
    }
  }

  // the checks of writeValidator, without the changes it applies to the apikeys
  def writeChecker(
      entity: Draft,
      body: JsValue,
      oldEntity: Option[(Draft, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, Draft]] = {
    validateSubscriptionDraft(entity, env) { subscription =>
      ApiSubscription.check(subscription.apiRef, subscription, action, isDraft = true)(using env)
    }
  }

  private def isSubscriptionDraft(draft: Draft): Boolean = draft.id.split("_").headOption.contains("api-subscription")

  // the draft of an api and the one of a subscription are found by their id, the one of the live entity: the testing
  // routes, the deployments and the api keys come from them. They are written by the ones who can write the live entity
  def refusesAuthor(draft: Draft, stored: Option[Draft], user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[String]] = {
    for {
      api          <- env.datastores.apiDataStore.findById(draft.id)
      subscription <- env.datastores.apiSubscriptionDataStore.findById(draft.id)
      writesLive    = api.forall(a => ApiActionContext.canUserWriteAt(a.location, Seq(ApiActionContext.apisKind), user)) &&
                      subscription.forall(s =>
                        ApiActionContext.canUserWriteAt(s.location, Seq(ApiActionContext.apiSubscriptionsKind), user)
                      )
      refused      <- if (!writesLive) Some("you cannot write the draft of an entity you cannot write").vfuture
                      else if (!isSubscriptionDraft(draft)) None.vfuture
                      else
                        ApiSubscription.format.reads(draft.content).asOpt match {
                          // refused by the validation
                          case None          => None.vfuture
                          case Some(content) =>
                            ApiSubscription.refusesAuthor(
                              content,
                              stored.flatMap(old => ApiSubscription.format.reads(old.content).asOpt),
                              user,
                              isDraft = true
                            )
                        }
    } yield refused
  }

  private def validateSubscriptionDraft(entity: Draft, env: Env)(
      validate: ApiSubscription => Future[Either[String, ?]]
  ): Future[Either[JsValue, Draft]] = {

    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

    // a refusal of the generic api: the error, and the status it answers with, like ApiSubscription.writeValidator
    def refused(error: String): JsValue = Json.obj("error" -> error, "http_status_code" -> 400)

    entity.id
      .split("_")
      .headOption
      .map {
        case "api-subscription" =>
          ApiSubscription.format.reads(entity.content) match {
            // the api keys are the ones of the subscription of the content
            case JsSuccess(value, _) if value.id != entity.id =>
              refused("the subscription of a draft has the id of the draft").leftf
            case JsSuccess(value, _) =>
              validate(value).map {
                case Left(r)  => refused(r).left
                case Right(_) => entity.right
              }
            case JsError(errors)     => refused(errors.toString()).leftf
          }
        case _                  => entity.rightf
      }
      .getOrElse(entity.rightf)
  }
}

trait DraftDataStore extends BasicStore[Draft] {
  def template(env: Env): Draft = {
    val defaultDraft = Draft(
      id = IdGenerator.namedId("draft", env),
      kind = "kind",
      name = "New draft",
      description = "New draft",
      tags = Seq.empty,
      metadata = Map.empty,
      content = Json.obj()
    )
    env.datastores.globalConfigDataStore
      .latest()(using env.otoroshiExecutionContext, env)
      .templates
      .draft
      .map { template =>
        Draft.format.reads(defaultDraft.json.asObject.deepMerge(template)).get
      }
      .getOrElse {
        defaultDraft
      }
  }
}

class KvDraftDataStore(redisCli: RedisLike, _env: Env) extends DraftDataStore with RedisLikeStore[Draft] {
  override def fmt: Format[Draft]                      = Draft.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:drafts:$id"
  override def extractId(value: Draft): String         = value.id
}
