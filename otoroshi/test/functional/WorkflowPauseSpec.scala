package functional

import com.auth0.jwt.JWT
import org.joda.time.DateTime
import otoroshi.models.EntityLocation
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.workflow.*
import otoroshi.security.IdGenerator
import play.api.libs.json.*
import play.api.libs.ws.WSResponse

import scala.concurrent.duration.DurationInt

// the pauses of a workflow, and the tokens that resume them: sbt "testOnly functional.WorkflowPauseSpec"
class WorkflowPauseSpec extends PluginsTestSpecBase {

  private val computeToken = Json.obj("kind" -> "call", "function" -> "core.compute_resume_token", "args" -> Json.obj())

  private def workflowOf(steps: JsObject*): Workflow = Workflow(
    location = EntityLocation.default,
    id = IdGenerator.uuid,
    name = "pauses",
    description = "pauses",
    tags = Seq.empty,
    metadata = Map.empty,
    config = Json.obj("kind" -> "workflow", "id" -> "start", "steps" -> steps, "returned" -> Json.obj("done" -> true)),
    job = WorkflowJobConfig.default,
    functions = Map.empty,
    testPayload = Json.obj(),
    orphans = Orphans(),
    notes = Seq.empty
  )

  private lazy val extension = env.adminExtensions.extension[WorkflowAdminExtension].get
  private lazy val sessions  = new KvPausedWorkflowSessionDatastore(extension.id, env.datastores.redis, env)

  private def withWorkflow(steps: JsObject*)(f: (Workflow, NgRoute) => Any): Unit = {
    val workflow = workflowOf(steps*)
    createOtoroshiWorkflow(workflow).futureValue
    val route    = createRouteWithExternalTarget(
      Seq(
        NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
        NgPluginInstance(
          plugin = NgPluginHelper.pluginId[WorkflowResumeBackend],
          config = NgPluginInstanceConfig(Json.obj("ref" -> workflow.id))
        )
      )
    ).futureValue
    env.adminExtensions.syncStates().futureValue
    try f(workflow, route)
    finally {
      sessions.allForWorkflow(workflow.id).futureValue.foreach(s => sessions.delete(workflow.id, s.id).futureValue)
      deleteOtoroshiWorkflow(workflow).futureValue
      deleteOtoroshiRoute(route).futureValue
    }
  }

  private def start(workflow: Workflow): WorkflowResult = extension.engine
    .run(workflow.id, Node.from(workflow.config), Json.obj(), otoroshi.utils.TypedMap.empty, workflow.functions)
    .futureValue

  // what a paused run returns: the token that resumes it
  private def tokenOf(result: WorkflowResult): String = result.returned.get.as[String]

  private def resume(route: NgRoute, token: String): WSResponse = ws
    .url(s"http://127.0.0.1:$port/")
    .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "resume-token" -> token)
    .get()
    .futureValue

  private def memory(resp: WSResponse, name: String): Option[String] =
    (resp.json \ "run" \ "memory" \ name).asOpt[String]

  private val pause = Json.obj("kind" -> "pause")

  "A paused workflow" should {

    "have a resume token for each of its pauses" in withWorkflow(pause, pause) { (workflow, route) =>
      val first  = tokenOf(start(workflow))
      val paused = resume(route, first)
      paused.status mustBe 200
      val second = (paused.json \ "returned").as[String]
      second must not be first
      // the run is at its second pause, the token of the first one does not resume it
      resume(route, first).status mustBe 404
      val ended  = resume(route, second)
      ended.status mustBe 200
      (ended.json \ "returned").as[JsValue] mustBe Json.obj("done" -> true)
      resume(route, second).status mustBe 404
    }

    "give the token of a pause before it" in withWorkflow(
      computeToken ++ Json.obj("result" -> "before"),
      Json.obj("kind" -> "assign", "values" -> Json.arr(Json.obj("name" -> "link", "value" -> "token=${resume_token}"))),
      pause,
      computeToken ++ Json.obj("result" -> "after"),
      pause
    ) { (workflow, route) =>
      val result = start(workflow)
      val first  = tokenOf(result)
      result.run.memory.get("before").map(_.as[String]) mustBe Some(first)
      result.run.memory.get("link").map(_.as[String]) mustBe Some(s"token=$first")
      val paused = resume(route, first)
      memory(paused, "after") mustBe Some((paused.json \ "returned").as[String])
      memory(paused, "after") must not be Some(first)
    }

    "give it before a jump too" in withWorkflow(
      computeToken ++ Json.obj("result" -> "before"),
      Json.obj("kind" -> "jump", "to" -> "the-pause", "predicate" -> true),
      Json.obj("kind" -> "error", "message" -> "not here"),
      pause ++ Json.obj("id" -> "the-pause")
    ) { (workflow, route) =>
      val result = start(workflow)
      result.run.memory.get("before").map(_.as[String]) mustBe Some(tokenOf(result))
      resume(route, tokenOf(result)).status mustBe 200
    }

    "be resumed once" in withWorkflow(pause) { (workflow, route) =>
      val token   = tokenOf(start(workflow))
      val session = sessions.allForWorkflow(workflow.id).futureValue.head
      session.take(env).futureValue mustBe true
      session.take(env).futureValue mustBe false
      resume(route, token).status mustBe 404
    }

    "not be resumed after its duration" in withWorkflow(pause ++ Json.obj("duration" -> 60000)) { (workflow, route) =>
      val token   = tokenOf(start(workflow))
      val session = sessions.allForWorkflow(workflow.id).futureValue.head
      session.validUntil.map(_.getMillis - session.createdAt.getMillis) mustBe Some(60000L)
      sessions.save(workflow.id, session.id, session.copy(validUntil = Some(DateTime.now().minusSeconds(1)))).futureValue
      resume(route, token).status mustBe 404
      val path    = s"/apis/extensions/otoroshi.extensions.workflows/sessions/${workflow.id}/${session.id}/_resume"
      otoroshiApiCall("POST", path, Some(Json.obj())).futureValue._2 mustBe 404
      sessions.save(workflow.id, session.id, session).futureValue
      otoroshiApiCall("POST", path, Some(Json.obj())).futureValue._2 mustBe 200
      otoroshiApiCall("POST", path, Some(Json.obj())).futureValue._2 mustBe 404
    }

    "still be resumed when it was saved by a previous version" in withWorkflow(pause) { (workflow, route) =>
      start(workflow)
      val session = sessions.allForWorkflow(workflow.id).futureValue.head
      val old     = JWT
        .create()
        .withClaim("wi", workflow.id)
        .withClaim("i", session.id)
        .withClaim("k", "resume-token")
        .sign(env.sha512Alg)
      // a token of that time is only for a session of that time
      resume(route, old).status mustBe 404
      val former  = PausedWorkflowSession.format.reads(session.json.as[JsObject] - "pause_id").get
      former.token mustBe old
      sessions.save(workflow.id, session.id, former).futureValue
      resume(route, old).status mustBe 200
    }
  }
}
