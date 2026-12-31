package otoroshi.next.workflow

import org.apache.pekko.NotUsed
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import org.apache.pekko.util.ByteString
import io.azam.ulidj.ULID
import otoroshi.actions.{ApiAction, ApiActionContext, BackOfficeActionContext}
import otoroshi.api.{GenericResourceAccessApiWithStateAndWriteValidation, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.events.{Alerts, BlackListedBackOfficeUserAlert}
import otoroshi.models.{ApiKey, BackOfficeUser, EntityKind, EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.*
import otoroshi.next.models.NgBackend
import otoroshi.next.plugins.{WasmJob, WasmJobsConfig}
import otoroshi.script.{Job, JobInstantiation, JobKind}
import otoroshi.security.IdGenerator
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.TypedMap
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import otoroshi.wasm.WasmConfig
import play.api.Logger
import play.api.http.websocket.{Message, TextMessage}
import play.api.libs.json.*
import play.api.libs.typedmap.TypedKey
import play.api.mvc.{AbstractController, ControllerComponents, RequestHeader, Result, Results, WebSocket}
import reactor.core.publisher.{Flux, Sinks}

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class Orphans(nodes: Seq[Node] = Seq.empty, edges: Seq[JsObject] = Seq.empty)

case class Note(
    content: String,
    color: String,
    titleColor: String,
    position: JsValue,
    measured: JsValue,
    id: String,
    kind: String
)

object Note {
  val format = new Format[Note] {
    override def writes(o: Note): JsValue             = Json.obj(
      "content"    -> o.content,
      "color"      -> o.color,
      "titleColor" -> o.titleColor,
      "position"   -> o.position,
      "measured"   -> o.measured,
      "id"         -> o.id,
      "kind"       -> o.kind
    )
    override def reads(json: JsValue): JsResult[Note] = Try {
      Note(
        content = json.selectAsOptString("content").getOrElse(""),
        color = json.selectAsOptString("color").getOrElse("var(--bg-color_level3)"),
        titleColor = json.selectAsOptString("titleColor").getOrElse("#fff"),
        position = json.selectAsObject("position"),
        measured = json.selectAsObject("measured"),
        id = json.selectAsString("id"),
        kind = json.selectAsString("kind")
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

object Orphans {
  val format = new Format[Orphans] {
    override def writes(o: Orphans): JsValue             = Json.obj(
      "nodes" -> o.nodes.map(_.json),
      "edges" -> o.edges
    )
    override def reads(json: JsValue): JsResult[Orphans] = Try {
      Orphans(
        nodes = json.select("nodes").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq.map(o => Node.from(o)),
        edges = (json \ "edges").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

case class Workflow(
    location: EntityLocation,
    id: String,
    name: String,
    description: String,
    tags: Seq[String],
    metadata: Map[String, String],
    config: JsObject,
    job: WorkflowJobConfig,
    functions: Map[String, JsObject],
    testPayload: JsObject,
    orphans: Orphans,
    notes: Seq[Note] = Seq.empty
) extends EntityLocationSupport {
  override def internalId: String               = id
  override def json: JsValue                    = Workflow.format.writes(this)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata
}

object Workflow {
  def template(): Workflow = Workflow(
    location = EntityLocation.default,
    id = s"workflow_${IdGenerator.uuid}",
    name = "New Workflow",
    description = "New Workflow",
    metadata = Map.empty,
    tags = Seq.empty,
    config = Node.default,
    job = WorkflowJobConfig.default,
    functions = Map.empty,
    testPayload = Json.obj("name" -> "foo"),
    orphans = Orphans()
  )
  val format               = new Format[Workflow] {
    override def writes(o: Workflow): JsValue             = o.location.jsonWithKey ++ Json.obj(
      "id"           -> o.id,
      "name"         -> o.name,
      "description"  -> o.description,
      "metadata"     -> o.metadata,
      "tags"         -> JsArray(o.tags.map(JsString.apply)),
      "config"       -> o.config,
      "test_payload" -> o.testPayload,
      "orphans"      -> Orphans.format.writes(o.orphans),
      "job"          -> o.job.json,
      "functions"    -> o.functions,
      "notes"        -> o.notes.map(Note.format.writes)
    )
    override def reads(json: JsValue): JsResult[Workflow] = Try {
      Workflow(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").as[String],
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
        config = (json \ "config").asOpt[JsObject].getOrElse(Json.obj()),
        job = (json \ "job")
          .asOpt[JsObject]
          .flatMap(o => WorkflowJobConfig.format.reads(o).asOpt)
          .getOrElse(WorkflowJobConfig.default),
        functions = (json \ "functions").asOpt[Map[String, JsObject]].getOrElse(Map.empty),
        testPayload = (json \ "test_payload").asOpt[JsObject].getOrElse(Json.obj("name" -> "foo")),
        orphans = (json \ "orphans").asOpt[Orphans](using Orphans.format).getOrElse(Orphans()),
        notes = (json \ "notes").asOpt(using Reads.seq(using Note.format)).getOrElse(Seq.empty).toSeq
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

trait WorkflowConfigDataStore extends BasicStore[Workflow]

class KvWorkflowConfigDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
    extends WorkflowConfigDataStore
    with RedisLikeStore[Workflow] {
  override def fmt: Format[Workflow]                   = Workflow.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:workflows:$id"
  override def extractId(value: Workflow): String      = value.id
}

class KvPausedWorkflowSessionDatastore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env) {

  implicit val ec: scala.concurrent.ExecutionContext = _env.otoroshiExecutionContext
  implicit val mat: org.apache.pekko.stream.Materializer = _env.otoroshiMaterializer
  implicit val env: otoroshi.env.Env = _env

  def fromJsonSafe(value: JsValue): JsResult[PausedWorkflowSession] = fmt.reads(value)
  def fmt: Format[PausedWorkflowSession]                            = PausedWorkflowSession.format
  def redisLike(using env: Env): RedisLike                       = redisCli
  def keyAll(): String                                              = s"${_env.storageRoot}:extensions:${extensionId.cleanup}:workflow-sessions:*"
  def key(wfId: String, id: String): String                         =
    s"${_env.storageRoot}:extensions:${extensionId.cleanup}:workflow-sessions:$wfId:$id"
  def extractId(value: PausedWorkflowSession): String               = value.id

  def all(): Future[Seq[PausedWorkflowSession]] = {
    redisLike
      .keys(keyAll())
      .flatMap(keys =>
        if (keys.isEmpty) FastFuture.successful(Seq.empty[Option[ByteString]])
        else redisLike.mget(keys*)
      )
      .map(seq =>
        seq.filter(_.isDefined).map(_.get).map(v => fromJsonSafe(Json.parse(v.utf8String))).collect {
          case JsSuccess(i, _) => i
        }
      )
  }
  def allForWorkflow(wfId: String): Future[Seq[PausedWorkflowSession]] = {
    redisLike
      .keys(key(wfId, "*"))
      .flatMap(keys =>
        if (keys.isEmpty) FastFuture.successful(Seq.empty[Option[ByteString]])
        else redisLike.mget(keys*)
      )
      .map(seq =>
        seq.filter(_.isDefined).map(_.get).map(v => fromJsonSafe(Json.parse(v.utf8String))).collect {
          case JsSuccess(i, _) => i
        }
      )
  }
  def one(wfId: String, id: String): Future[Option[PausedWorkflowSession]] = {
    redisLike.get(key(wfId, id)).map(_.flatMap(v => fromJsonSafe(Json.parse(v.utf8String)).asOpt))
  }
  def delete(wfId: String, id: String): Future[Boolean] = {
    redisLike.del(key(wfId, id)).map(_ > 0)
  }
  def save(wfId: String, id: String, session: PausedWorkflowSession): Future[Boolean] = {
    redisLike.set(
      key(wfId, id),
      session.json.stringify
    )
  }
}

class WorkflowConfigAdminExtensionDatastores(env: Env, extensionId: AdminExtensionId) {
  val workflowsDatastore: WorkflowConfigDataStore             =
    new KvWorkflowConfigDataStore(extensionId, env.datastores.redis, env)
  val pausedWorkflowSession: KvPausedWorkflowSessionDatastore =
    new KvPausedWorkflowSessionDatastore(extensionId, env.datastores.redis, env)
}

class WorkflowConfigAdminExtensionState(env: Env) {

  private val configs = new UnboundedTrieMap[String, Workflow]()

  def workflow(id: String): Option[Workflow] = configs.get(id)
  def allWorkflows(): Seq[Workflow]          = configs.values.toSeq

  private[workflow] def updateWorkflows(values: Seq[Workflow]): Unit = {
    configs.addAll(values.map(v => (v.id, v))).remAll(configs.keySet.toSeq.diff(values.map(_.id)))
  }
}

// the access of the workflows: some functions are left to the super admins, others are denied to everyone
class WorkflowsResourceAccess(
    datastores: WorkflowConfigAdminExtensionDatastores,
    states: WorkflowConfigAdminExtensionState
) extends GenericResourceAccessApiWithStateAndWriteValidation[Workflow](
      Workflow.format,
      classOf[Workflow],
      id => datastores.workflowsDatastore.key(id),
      c => datastores.workflowsDatastore.extractId(c),
      json => json.select("id").asString,
      () => "id",
      tmpl = (v, p, _ctx) => Workflow.template().json,
      stateAll = () => states.allWorkflows(),
      stateOne = id => states.workflow(id),
      stateUpdate = values => states.updateWorkflows(values),
      writeValidator = (entity, _, _, _, _, _, env) => WorkflowsResourceAccess.validate(entity, env),
      writeChecker = (entity, _, _, _, _, _, env) => WorkflowsResourceAccess.validate(entity, env)
    ) {
  override def refusesAuthor(json: JsValue, stored: Option[JsValue], user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[String]] =
    WorkflowFunctionsRights
      .refusal(user, (json +: stored.toSeq).flatMap(WorkflowFunctionsRights.partsOf)*)
      .vfuture
}

object WorkflowsResourceAccess {
  def validate(workflow: Workflow, env: Env): Future[Either[JsValue, Workflow]] =
    WorkflowFunctionsRights.denial(WorkflowFunctionsRights.partsOf(workflow.json)*)(using env) match {
      case Some(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
      case None        => workflow.rightf
    }
}

object WorkflowAdminExtension {
  val liveUpdatesSourceKey = TypedKey[Sinks.Many[JsObject]]("otoroshi.extensions.workflows.LiveUpdatesSourceKey")
  val workflowDebuggerKey  = TypedKey[WorkflowDebugger]("otoroshi.extensions.workflows.WorkflowDebuggerKey")
}

class WorkflowAdminExtension(val env: Env) extends CoreAdminExtension {

  private[workflow] lazy val datastores = new WorkflowConfigAdminExtensionDatastores(env, id)
  private[workflow] lazy val states     = new WorkflowConfigAdminExtensionState(env)
  private[workflow] val handledJobs     = new UnboundedTrieMap[String, Job]()
  private val warned                    = ConcurrentHashMap.newKeySet[String]()
  private val logger                    = Logger("otoroshi-workflows")

  val engine = new WorkflowEngine(env)

  override def id: AdminExtensionId = AdminExtensionId("otoroshi.extensions.Workflows")

  override def name: String = "Otoroshi Workflows extension"

  override def description: Option[String] = "Otoroshi Workflows extension".some

  override def enabled: Boolean = true

  override def start(): Unit = {
    WorkflowFunctionsInitializer.initDefaults()
    WorkflowOperatorsInitializer.initDefaults()
    NodesInitializer.initDefaults()
    CategoriesInitializer.initDefaults()
  }

  override def stop(): Unit = ()

  override def syncStates(): Future[Unit] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val ev: otoroshi.env.Env = env
    for {
      configs <- datastores.workflowsDatastore.findAllAndFillSecrets()
    } yield {
      states.updateWorkflows(configs)
      startJobsIfNeeded(configs)
      warnSuperAdminOnly(configs)
      ()
    }
  }

  // once by workflow, for the ones who could change it until now
  private def warnSuperAdminOnly(workflows: Seq[Workflow])(using env: Env): Unit =
    if (env.workflowFunctions.superAdminOnly.nonEmpty) {
      workflows.filter(w => warned.add(w.id)).foreach { w =>
        val functions = WorkflowFunctionsRights.superAdminOnly((w.config +: w.functions.values.toSeq)*)
        if (functions.nonEmpty)
          logger.warn(
            s"the workflow '${w.id}' of the organization '${w.location.tenant.value}' uses ${functions.mkString(", ")}: it still works, but only a super admin can change it or test it"
          )
      }
    }

  override def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/workflows/_test",
      wantsBody = true,
      handle = handleWorkflowTest
    )
  )

  // a paused session runs the workflow stored in it (system calls included), it takes the rights of the workflow it
  // belongs to: read to look at it, write to create, resume or delete it. without the workflow, only super admins
  private def canAccessSessions(apiCtx: ApiActionContext[?], wfId: String, write: Boolean): Boolean = {
    workflow(wfId) match {
      case Some(wf) => if (write) apiCtx.canUserWrite(wf)(using env) else apiCtx.canUserRead(wf)(using env)
      case None     => apiCtx.userIsSuperAdmin(using env)
    }
  }

  // the workflow of a session is written with it, and runs when the session is resumed
  private def refusedSession(apiCtx: ApiActionContext[?], session: PausedWorkflowSession): Option[String] =
    apiCtx.backOfficeUser(using env) match {
      case Right(Some(user)) =>
        WorkflowFunctionsRights.refusal(
          user,
          (Seq(session.workflow) ++ session.functions.values ++ session.wfr.functions.values)*
        )(using env)
      case _                 => None
    }

  private def sessionsForbidden: Future[Result] =
    Results.Forbidden(Json.obj("error" -> "You're not authorized here !")).vfuture

  override def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = {
    Seq(
      AdminExtensionAdminApiRoute(
        method = "POST",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions/:wfId/:id/_resume",
        wantsBody = true,
        handle = (ctx, req, apikey, optBody) => {
          val wfId = ctx.named("wfId").getOrElse("--")
          val id   = ctx.named("id").getOrElse("--")
          optBody match {
            case _ if !canAccessSessions(ApiActionContext(apikey, req.withBody(())), wfId, write = true) =>
              sessionsForbidden
            case None       => Results.BadRequest(Json.obj("error" -> "no body")).vfuture
            case Some(body) =>
              body
                .runFold(ByteString(""))(_ ++ _)(using env.otoroshiMaterializer)
                .flatMap { bodyRaw =>
                  bodyRaw.utf8String.parseJson match {
                    case data @ JsObject(_) => {
                      datastores.pausedWorkflowSession
                        .one(wfId, id)
                        .flatMap {
                          case Some(session) if session.expired =>
                            Results.NotFound(Json.obj("error" -> "session expired")).vfuture
                          case Some(session) => {
                            val async = req.getQueryString("async").contains("true")
                            val attrs = TypedMap.empty
                            session
                              .take(env)
                              .flatMap {
                                case false         => Results.NotFound(Json.obj("error" -> "resource not found")).vfuture
                                case true if async =>
                                  session.resume(data, attrs, env)
                                  Results.Ok(Json.obj("ack" -> true)).vfuture
                                case true          =>
                                  session
                                    .resume(data, attrs, env)
                                    .map { r =>
                                      Results.Ok(r.json)
                                    }(using env.otoroshiExecutionContext)
                              }(using env.otoroshiExecutionContext)
                          }
                          case None          => Results.NotFound(Json.obj("error" -> "resource not found")).vfuture
                        }(using env.otoroshiExecutionContext)
                    }
                    case _                  => Results.BadRequest(Json.obj("error" -> "bad data format")).vfuture
                  }
                }(using env.otoroshiExecutionContext)
          }
        }
      ),
      AdminExtensionAdminApiRoute(
        method = "GET",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions/:wfId/:id",
        wantsBody = false,
        handle = (ctx, req, apikey, optBody) => {
          val wfId = ctx.named("wfId").getOrElse("--")
          val id   = ctx.named("id").getOrElse("--")
          if (!canAccessSessions(ApiActionContext(apikey, req.withBody(())), wfId, write = false)) sessionsForbidden
          else datastores.pausedWorkflowSession
            .one(wfId, id)
            .map {
              case Some(session) => Results.Ok(session.json)
              case None          => Results.NotFound(Json.obj("error" -> "resource not found"))
            }(using env.otoroshiExecutionContext)
        }
      ),
      AdminExtensionAdminApiRoute(
        method = "DELETE",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions/:wfId/:id",
        wantsBody = false,
        handle = (ctx, req, apikey, optBody) => {
          val wfId = ctx.named("wfId").getOrElse("--")
          val id   = ctx.named("id").getOrElse("--")
          if (!canAccessSessions(ApiActionContext(apikey, req.withBody(())), wfId, write = true)) sessionsForbidden
          else datastores.pausedWorkflowSession
            .delete(wfId, id)
            .map {
              case true  => Results.Ok(Json.obj("done" -> true))
              case false => Results.NotFound(Json.obj("error" -> "resource not found"))
            }(using env.otoroshiExecutionContext)
        }
      ),
      AdminExtensionAdminApiRoute(
        method = "GET",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions/:wfId",
        wantsBody = false,
        handle = (ctx, req, apikey, optBody) => {
          val wfId = ctx.named("wfId").getOrElse("--")
          if (!canAccessSessions(ApiActionContext(apikey, req.withBody(())), wfId, write = false)) sessionsForbidden
          else datastores.pausedWorkflowSession
            .allForWorkflow(wfId)
            .map { sessions =>
              Results.Ok(JsArray(sessions.map(_.json)))
            }(using env.otoroshiExecutionContext)
        }
      ),
      AdminExtensionAdminApiRoute(
        method = "POST",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions",
        wantsBody = true,
        handle = (ctx, req, apikey, optBody) => {
          optBody match {
            case None       => Results.BadRequest(Json.obj("error" -> "no body")).vfuture
            case Some(body) =>
              body
                .runFold(ByteString(""))(_ ++ _)(using env.otoroshiMaterializer)
                .flatMap { bodyRaw =>
                  val json = bodyRaw.utf8String.parseJson
                  PausedWorkflowSession.format.reads(json) match {
                    case JsError(errors)       => Results.BadRequest(Json.obj("error" -> errors.mkString("\n"))).vfuture
                    case JsSuccess(session, _)
                        if !canAccessSessions(ApiActionContext(apikey, req.withBody(())), session.workflowRef, write = true) =>
                      sessionsForbidden
                    case JsSuccess(session, _)
                        if refusedSession(ApiActionContext(apikey, req.withBody(())), session).isDefined =>
                      Results
                        .BadRequest(
                          Json.obj("error" -> refusedSession(ApiActionContext(apikey, req.withBody(())), session))
                        )
                        .vfuture
                    case JsSuccess(session, _) => {
                      val wfId = session.workflowRef
                      val id   = session.id
                      datastores.pausedWorkflowSession
                        .one(wfId, id)
                        .flatMap {
                          case Some(s) => Results.Conflict(Json.obj("error" -> "resource already exists")).vfuture
                          case None    => {
                            datastores.pausedWorkflowSession
                              .save(wfId, id, session)
                              .map { _ =>
                                Results.Ok(session.json)
                              }(using env.otoroshiExecutionContext)
                          }
                        }(using env.otoroshiExecutionContext)
                    }
                  }
                }(using env.otoroshiExecutionContext)
          }
        }
      ),
      AdminExtensionAdminApiRoute(
        method = "GET",
        path = "/apis/extensions/otoroshi.extensions.workflows/sessions",
        wantsBody = false,
        handle = (ctx, req, apikey, optBody) => {
          val apiCtx = ApiActionContext(apikey, req.withBody(()))
          datastores.pausedWorkflowSession
            .all()
            .map { sessions =>
              Results.Ok(
                JsArray(sessions.filter(s => canAccessSessions(apiCtx, s.workflowRef, write = false)).map(_.json))
              )
            }(using env.otoroshiExecutionContext)
        }
      )
    )
  }

  override def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = {
    Seq(
      AdminExtensionEntity(
        Resource(
          "Workflow",
          "workflows",
          "workflow",
          "plugins.otoroshi.io",
          ResourceVersion("v1", true, false, true),
          new WorkflowsResourceAccess(datastores, states)
        )
      )
    )
  }

  def workflows(): Seq[Workflow] = states.allWorkflows()

  def workflow(id: String): Option[Workflow] = states.workflow(id)

  // running a workflow from the backoffice is as powerful as writing it (system calls, files, vault secrets)
  def canRunWorkflow(user: BackOfficeUser, payload: JsValue): Boolean = {
    val location = payload.select("workflow_id").asOptString.flatMap(id => workflow(id)) match {
      case Some(wf) => wf.location
      case None     => EntityLocation.readFromKey(payload)
    }
    user.rights.canWriteTenant(location.tenant)(using env) && user.rights
      .canWriteTeams(location.tenant, location.teams)(using env) && user.rights
      .canWriteKinds(location.tenant, location.teams, EntityKind.ofClass(classOf[Workflow])(using env))(using env)
  }

  def handleWorkflowDebug(user: BackOfficeUser): Flow[Message, Message, NotUsed] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    val hotSource: Sinks.Many[JsObject] = Sinks.many().unicast().onBackpressureBuffer[JsObject]()
    val hotFlux: Flux[JsObject]         = hotSource.asFlux()
    val debugger                        = new WorkflowDebugger()

    def refuse(error: String): Unit = {
      hotSource.tryEmitNext(
        Json.obj(
          "kind" -> "result",
          "data" -> Json.obj(
            "returned" -> JsNull,
            "error"    -> WorkflowError(error).json,
            "run"      -> Json.obj("log" -> Json.arr(), "memory" -> Json.obj())
          )
        )
      )
      hotSource.tryEmitComplete()
    }

    def start(body: JsObject): Unit = {
      val payload_raw      = body.stringify
      val secretFillFuture =
        if (payload_raw.contains("${vault://")) env.vaults.fillSecretsAsync("workflow-test", payload_raw)
        else payload_raw.vfuture
      secretFillFuture.flatMap { payload_filled =>
        val payload     = payload_filled.parseJson
        val input       = payload.select("input").asString.parseJson.asObject
        val functions   = payload.select("functions").asOpt[Map[String, JsObject]].getOrElse(Map.empty)
        val workflow_id = payload.select("workflow_id").asString
        val workflow    = payload.select("workflow").asObject
        val stepByStep  = payload.select("step_by_step").asOptBoolean.getOrElse(false)
        val node        = Node.from(workflow)
        val attrs       = TypedMap.empty
        attrs.put(WorkflowAdminExtension.workflowDebuggerKey  -> debugger)
        attrs.put(WorkflowAdminExtension.liveUpdatesSourceKey -> hotSource)
        WorkflowFunctionsRights.refusal(user, (workflow +: functions.values.toSeq)*)(using env) match {
          case Some(error) => refuse(error).vfuture
          case None        =>
            if (stepByStep) {
              debugger.pause()
            }
            engine.run(workflow_id, node, input, attrs, functions).map { res =>
              hotSource.tryEmitNext(Json.obj("kind" -> "result", "data" -> res.json))
              hotSource.tryEmitComplete()
            }
        }
      }
    }

    Flow.fromSinkAndSource[Message, Message](
      Sink.foreach[Message] {
        case tm: TextMessage => {
          val json = tm.data.parseJson
          val kind = json.select("kind").asOptString.getOrElse("noop")
          val data = json.select("data").asOpt[JsObject].getOrElse(Json.obj())

          kind match {
            case "start" if !canRunWorkflow(user, data) =>
              refuse("You're not authorized here !")
            case "start"  =>
              start(data)
            case "next"   =>
              // TODO: if new memory in data, update memory
              debugger.next()
            case "resume" =>
              // TODO: if new memory in data, update memory
              debugger.resume()
            case "stop"   => debugger.shutdown()
            case _        => println(s"unknown message: '${kind}'")
          }
        }
        case m               => println(s"unknown ws message: '${m.getClass.getName}'")
      },
      Source.fromPublisher[Message](hotFlux.map(o => TextMessage(o.stringify)))
    )
  }

  def handleWorkflowTest(
      ctx: AdminExtensionRouterContext[AdminExtensionBackofficeAuthRoute],
      req: RequestHeader,
      user: Option[BackOfficeUser],
      body: Option[Source[ByteString, ?]]
  ): Future[Result] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    implicit val ev: otoroshi.env.Env = env
    (body match {
      case None             => Results.Ok(Json.obj("done" -> false, "error" -> "no body")).vfuture
      case Some(bodySource) =>
        bodySource.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
          val payload_raw      = bodyRaw.utf8String
          val authorized       = user.exists(u => canRunWorkflow(u, payload_raw.parseJson))
          val secretFillFuture =
            if (!authorized) payload_raw.vfuture
            else if (payload_raw.contains("${vault://")) env.vaults.fillSecretsAsync("workflow-test", payload_raw)
            else payload_raw.vfuture
          secretFillFuture.flatMap { payload_filled =>
            val payload     = payload_filled.parseJson
            val input       = payload.select("input").asString.parseJson.asObject
            val functions   = payload.select("functions").asOpt[Map[String, JsObject]].getOrElse(Map.empty)
            val workflow_id = payload.select("workflow_id").asString
            val workflow    = payload.select("workflow").asObject
            val live        = req.getQueryString("live").contains("true")
            val node        = Node.from(workflow)
            val refusal     = user.flatMap(u => WorkflowFunctionsRights.refusal(u, (workflow +: functions.values.toSeq)*))
            if (!authorized) {
              Results.Forbidden(Json.obj("error" -> "You're not authorized here !")).vfuture
            } else if (refusal.isDefined) {
              Results.Forbidden(Json.obj("error" -> refusal)).vfuture
            } else if (live) {
              val hotSource: Sinks.Many[JsObject] = Sinks.many().unicast().onBackpressureBuffer[JsObject]()
              val hotFlux: Flux[JsObject]         = hotSource.asFlux()
              //val debugger = new WorkflowDebugger()
              val attrs                           = TypedMap.empty
              //attrs.put(WorkflowAdminExtension.workflowDebuggerKey -> debugger)
              attrs.put(WorkflowAdminExtension.liveUpdatesSourceKey -> hotSource)
              engine.run(workflow_id, node, input, attrs, functions).map { res =>
                hotSource.tryEmitNext(Json.obj("kind" -> "result", "data" -> res.json))
                hotSource.tryEmitComplete()
              }
              val source = Source.fromPublisher(hotFlux)
              Results.Ok.chunked(source.map(obj => s"data: ${obj.stringify}\n\n")).as("text/event-stream").future
            } else {
              engine.run(workflow_id, node, input, TypedMap.empty, functions).map { res =>
                Results.Ok(res.json)
              }
            }
          }
        }
    }).recover {
      case e: Throwable => {
        Results.Ok(Json.obj("done" -> false, "error" -> e.getMessage))
      }
    }
  }

  def startJobsIfNeeded(workflows: Seq[Workflow]): Unit = {
    val currentIds: Seq[String] = workflows.filter(_.job.enabled).map { workflow =>
      val actualJob        = new WorkflowJob(workflow.id, workflow.job)
      val uniqueId: String = actualJob.uniqueId.id
      handledJobs.get(uniqueId) match {
        case None                                                   =>
          handledJobs.put(uniqueId, actualJob)
          env.jobManager.registerJob(actualJob)
        // the job of the workflow changed: it is scheduled again with its new settings
        case Some(job: WorkflowJob) if job.settings != workflow.job =>
          handledJobs.put(uniqueId, actualJob)
          env.jobManager.replaceJob(actualJob)
        case _                                                      => ()
      }
      uniqueId
    }
    handledJobs.values.toSeq.foreach { job =>
      val id: String = job.uniqueId.id
      if (!currentIds.contains(id)) {
        handledJobs.remove(id)
        env.jobManager.unregisterJob(job)
      }
    }
  }
}

class WorkflowsController(ApiAction: ApiAction, cc: ControllerComponents)(using env: Env)
    extends AbstractController(cc) {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  // same origin check as BackOfficeActionAuth, the session cookie is sent by same-site pages too
  private def badOrigin(request: RequestHeader): Boolean = {
    request.headers.get("Origin") match {
      case None         => false
      case Some(origin) =>
        Try(Uri(origin).authority.copy(port = 0).toString()).toOption
          .forall(o => o != env.backOfficeHost && !env.backofficeDomains.contains(o))
    }
  }

  def handleWorkflowDebug() = WebSocket.acceptOrResult[Message, Message] { request =>
    request.session.get("bousr") match {
      case _ if badOrigin(request) => Results.Forbidden(Json.obj("error" -> "bad origin")).leftf
      case None     => Results.Unauthorized(Json.obj("error" -> "unauthorized")).leftf
      case Some(id) => {
        env.datastores.backOfficeUserDataStore.findById(id).flatMap {
          case None       => Results.Unauthorized(Json.obj("error" -> "unauthorized")).leftf
          // same blacklist check as BackOfficeActionAuth: the session of a blacklisted user can still be alive
          case Some(user) => {
            env.datastores.backOfficeUserDataStore.blacklisted(user.email).flatMap {
              case true  =>
                Alerts.send(
                  BlackListedBackOfficeUserAlert(
                    env.snowflakeGenerator.nextIdStr(),
                    env.env,
                    user,
                    request.theIpAddress,
                    request.theUserAgent
                  )
                )
                Results.Forbidden(Json.obj("error" -> "forbidden")).leftf
              case false =>
                env.adminExtensions.extension[WorkflowAdminExtension] match {
                  case None      => Results.NotFound(Json.obj("error" -> "extension not found")).leftf
                  case Some(ext) => {
                    // the rights policy of the user applies here like on every backoffice call
                    user.withPolicyRights().map(u => Right(ext.handleWorkflowDebug(u)))
                  }
                }
            }
          }
        }
      }
    }
  }
}
