package otoroshi.next.workflow

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.DecodedJWT
import org.joda.time.DateTime
import otoroshi.api.OtoroshiEnvHolder
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.crypto.Signatures
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class PausedWorkflowSession(
    id: String,
    workflowRef: String,
    workflow: JsObject,
    functions: Map[String, JsObject],
    wfr: WorkflowRun,
    from: Seq[Int],
    createdAt: DateTime,
    validUntil: Option[DateTime],
    // the pause this session is about, a run can have several of them (none for a session saved before 18.4.0)
    pauseId: Option[String] = None
) {

  lazy val token = PausedWorkflowSession.computeToken(workflowRef, id, pauseId, OtoroshiEnvHolder.get())

  def expired: Boolean = validUntil.exists(_.isBeforeNow)

  // a token of another pause of the run does not resume this one
  def accepts(token: DecodedJWT): Boolean =
    token.getClaim("wi").asString() == workflowRef &&
      token.getClaim("i").asString() == id &&
      pauseId.forall(_ == token.getClaim("p").asString())

  def json: JsValue = PausedWorkflowSession.format.writes(this)

  // a session is resumed once, by the caller that takes it out of the datastore. The sessions of the pauses of a run
  // are saved under the same id: the run may have reached another pause since this one was read
  def take(env: Env): Future[Boolean] = {
    given ExecutionContext = env.otoroshiExecutionContext
    val sessions           = env.adminExtensions.extension[WorkflowAdminExtension].get.datastores.pausedWorkflowSession
    sessions.one(workflowRef, id).flatMap {
      case Some(session) if session.pauseId == pauseId =>
        if (env.clusterConfig.mode.isWorker) {
          env.clusterAgent.deleteWorkflowSession(this)
        }
        sessions.delete(workflowRef, id)
      case _                                           => false.vfuture
    }
  }

  // the session has to be taken first
  def resume(data: JsObject, attrs: TypedMap, env: Env): Future[WorkflowResult] = {
    val ext         = env.adminExtensions.extension[WorkflowAdminExtension].get
    val wfrHydrated = wfr.hydrate(workflowRef, workflow, attrs, env)
    wfrHydrated.memory.set("resume_data", data)
    val node        = Node.from(workflow)
    ext.engine.resume(node, wfrHydrated, from, attrs)
  }

  def save(env: Env): Future[Boolean] = {
    val ext = env.adminExtensions.extension[WorkflowAdminExtension].get
    val fu  = ext.datastores.pausedWorkflowSession.save(workflowRef, id, this)
    if (env.clusterConfig.mode.isWorker) {
      env.clusterAgent.saveWorkflowSession(this)
    }
    fu
  }
}

object PausedWorkflowSession {

  // a key of its own for the resume tokens
  private def algorithm(env: Env): Algorithm =
    Algorithm.HMAC512(Signatures.hmacSha512SignBytes("workflow-resume", env.otoroshiSecret))

  def computeToken(workflowRef: String, id: String, pauseId: Option[String], env: Env): String = {
    val token = JWT
      .create()
      .withClaim("wi", workflowRef)
      .withClaim("i", id)
      .withClaim("k", "resume-token")
    pauseId match {
      case Some(pause) => token.withClaim("p", pause).sign(algorithm(env))
      case None        => token.sign(env.sha512Alg)
    }
  }

  // the tokens made before 18.4.0 are still read, for the sessions of that time
  def decodeToken(token: String, env: Env): Try[DecodedJWT] = {
    def verify(alg: Algorithm): Try[DecodedJWT] = Try(
      JWT.require(alg).withClaim("k", "resume-token").build().verify(token)
    )
    verify(algorithm(env)).orElse(verify(env.sha512Alg).filter(_.getClaim("p").isMissing))
  }

  val format = new Format[PausedWorkflowSession] {
    override def writes(o: PausedWorkflowSession): JsValue             = Json.obj(
      "id"           -> o.id,
      "workflow_ref" -> o.workflowRef,
      "workflow"     -> o.workflow,
      "functions"    -> o.functions,
      "wfr"          -> WorkflowRun.format.writes(o.wfr),
      "from"         -> o.from,
      "created_at"   -> o.createdAt.toString,
      "valid_until"  -> o.validUntil.map(_.toString.json).getOrElse(JsNull).asValue,
      "pause_id"     -> o.pauseId.map(_.json).getOrElse(JsNull).asValue,
      "access_token" -> o.token
    )
    override def reads(json: JsValue): JsResult[PausedWorkflowSession] = Try {
      PausedWorkflowSession(
        id = json.select("id").as[String],
        workflowRef = json.select("workflow_ref").as[String],
        workflow = json.select("workflow").as[JsObject],
        functions = json.select("functions").asOpt[Map[String, JsObject]].getOrElse(Map.empty),
        wfr = WorkflowRun.format.reads(json.select("wfr").as[JsObject]).get,
        from = json.select("from").as[Seq[Int]],
        createdAt = DateTime.parse(json.select("created_at").asString),
        validUntil = json.select("valid_until").asOptString.map(v => DateTime.parse(v)),
        pauseId = json.select("pause_id").asOptString
      )
    } match {
      case Failure(exception) => JsError(exception.getMessage)
      case Success(r)         => JsSuccess(r)
    }
  }
}
