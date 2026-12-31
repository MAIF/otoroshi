package functional

import com.typesafe.config.ConfigFactory
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.headers.{Host, RawHeader}
import org.apache.pekko.http.scaladsl.model.ws.{Message as WsMessage, TextMessage, WebSocketRequest}
import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source}
import org.joda.time.DateTime
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.workflow.*
import otoroshi.plugins.workflow.WorkflowEndpoint
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.crypto.CookieSignerProvider
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.readableAsString
import play.api.libs.ws.WSBodyWritables.writeableOf_String
import play.api.mvc.{DefaultSessionCookieBaker, Session}

import java.nio.file.{Files, Path}
import scala.concurrent.duration.DurationInt

// who writes and tests the workflows that use some functions:
// sbt "testOnly functional.WorkflowFunctionsRightsSpec functional.WorkflowFunctionsSettingsSpec"
trait WorkflowFunctionsSpecBase extends PluginsTestSpecBase {

  private given otoroshi.env.Env = env

  protected val workflows = "/apis/plugins.otoroshi.io/v1/workflows"
  protected val sessions  = "/apis/extensions/otoroshi.extensions.workflows/sessions"

  protected lazy val content: String = IdGenerator.token(32)
  protected lazy val file: Path      = {
    val path = Files.createTempFile("otoroshi-workflows", ".txt")
    Files.writeString(path, content)
    path
  }

  private def admin(rights: String): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "admin",
      authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
      metadata = Map(ApiKey.accessRightsMetadataKey -> rights)
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  protected lazy val everything = admin("""[{"tenant":"*:rw","teams":["*:rw"]}]""")
  protected lazy val one        = admin("""[{"tenant":"one:rw","teams":["*:rw"]}]""")

  // the status of the answer, and its body
  protected def call(as: ApiKey, method: String, path: String, body: String = ""): (Int, String) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"                   -> "otoroshi-api.oto.tools",
        "Content-Type"           -> (if (path.endsWith("/_bulk")) "application/x-ndjson" else "application/json"),
        "Otoroshi-Tenant"        -> "one",
        "Otoroshi-Client-Id"     -> as.clientId,
        "Otoroshi-Client-Secret" -> as.clientSecret
      )
      .withMethod(method)
      .withBody(body)
      .execute()
      .futureValue
    (resp.status, resp.body[String])
  }

  protected def user(id: String, tenant: String): BackOfficeUser = {
    val user = BackOfficeUser(
      randomId = id,
      name = id,
      email = s"$id@otoroshi.io",
      profile = Json.obj(),
      authConfigId = "basic",
      simpleLogin = true,
      tags = Seq.empty,
      metadata = Map.empty,
      rights = UserRights(Seq(UserRight(TenantAccess(tenant), Seq(TeamAccess("*:rw"))))),
      adminEntityValidators = Map()
    )
    user.save(5.minutes)(using env.otoroshiExecutionContext, env).futureValue
    user
  }

  protected lazy val userOfAll = user("workflows-all", "*:rw")
  protected lazy val userOfOne = user("workflows-one", "one:rw")

  private lazy val sessionCookieBaker = new DefaultSessionCookieBaker(
    env.httpConfiguration.session,
    env.httpConfiguration.secret,
    new CookieSignerProvider(env.httpConfiguration.secret).get
  )

  private def cookie(user: BackOfficeUser): String = {
    val cookie = sessionCookieBaker.encodeAsCookie(Session(Map("bousr" -> user.randomId)))
    s"${cookie.name}=${cookie.value}"
  }

  private def testPayload(node: JsObject, functions: JsObject): JsObject = Json.obj(
    "input"       -> "{}",
    "workflow_id" -> "workflow-not-saved",
    "_loc"        -> Json.obj("tenant" -> "one", "teams" -> Json.arr("default")),
    "workflow"    -> node,
    "functions"   -> functions
  )

  // the two ways to run a workflow from the backoffice
  protected def tested(user: BackOfficeUser, node: JsObject, functions: JsObject = Json.obj()): Seq[String] = {
    val payload      = testPayload(node, functions)
    val http         = ws
      .url(s"http://127.0.0.1:$port/extensions/workflows/_test")
      .withHttpHeaders("Host" -> env.backOfficeHost, "Content-Type" -> "application/json", "Cookie" -> cookie(user))
      .post(payload.stringify)
      .futureValue
      .body[String]
    val (_, message) = Http()(using system).singleWebSocketRequest(
      WebSocketRequest(
        s"ws://127.0.0.1:$port/extensions/workflows/_debugger",
        extraHeaders = Seq(Host(env.backOfficeHost), RawHeader("Cookie", cookie(user)))
      ),
      Flow.fromSinkAndSourceMat(
        Flow[WsMessage]
          .collect { case TextMessage.Strict(text) => text }
          .filter(text => (Json.parse(text) \ "kind").as[String] == "result")
          .toMat(Sink.head)(Keep.right),
        Source
          .single[WsMessage](TextMessage(Json.obj("kind" -> "start", "data" -> payload).stringify))
          .concat(Source.maybe[WsMessage])
      )(Keep.left)
    )
    Seq(http, message.futureValue)
  }

  protected def fn(name: String, args: JsObject = Json.obj()): JsObject =
    Json.obj("kind" -> "call", "function" -> name, "args" -> args)

  protected lazy val readFile: JsObject  = fn("core.file_read", Json.obj("path" -> file.toString))
  protected lazy val hello: JsObject     = fn("core.hello", Json.obj("name" -> "you"))
  protected def flow(steps: JsObject*)   = Json.obj("kind" -> "workflow", "steps" -> steps)

  protected def workflow(id: String, config: JsObject, functions: JsObject = Json.obj()): JsObject =
    Workflow.template().json.asObject ++ Json.obj(
      "_loc"      -> Json.obj("tenant" -> "one", "teams" -> Json.arr("default")),
      "id"        -> id,
      "name"      -> id,
      "config"    -> config,
      "functions" -> functions
    )

  protected lazy val extension = env.adminExtensions.extension[WorkflowAdminExtension].get
  private lazy val store       = new KvWorkflowConfigDataStore(extension.id, env.datastores.redis, env)

  protected def stored(id: String): Option[Workflow] =
    store.findById(id)(using env.otoroshiExecutionContext, env).futureValue

  // written without the admin api, like before
  protected def save(json: JsObject): Workflow = {
    val workflow = Workflow.format.reads(json).get
    store.set(workflow)(using env.otoroshiExecutionContext, env).futureValue
    workflow
  }

  protected def run(workflow: Workflow): WorkflowResult = extension.engine
    .run(workflow.id, Node.from(workflow.config), Json.obj(), TypedMap.empty, workflow.functions)
    .futureValue

  protected def created(as: ApiKey, config: JsObject, functions: JsObject = Json.obj()): Boolean = {
    val id             = IdGenerator.uuid
    val (status, body) = call(as, "POST", workflows, workflow(id, config, functions).stringify)
    withClue(body)(status must (be(201) or be(400)))
    stored(id).isDefined mustBe (status != 400)
    status != 400
  }

  // a route with an old workflow that answers with a value
  protected def oldWorkflowRoute(id: String, value: JsValue): NgRoute = NgRoute.fake.copy(
    location = EntityLocation(TenantId("one"), Seq(TeamId("default"))),
    id = id,
    name = id,
    enabled = true,
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
    plugins = NgPlugins(
      Seq(
        NgPluginInstance(
          plugin = "cp:otoroshi.next.plugins.wrappers.RequestTransformerWrapper",
          config = NgPluginInstanceConfig(
            Json.obj(
              "plugin"           -> s"cp:${classOf[WorkflowEndpoint].getName}",
              "WorkflowEndpoint" -> Json.obj(
                "workflow" -> Json.obj(
                  "name"  -> "old",
                  "tasks" -> Json.arr(
                    Json.obj(
                      "name"     -> "respond",
                      "type"     -> "compose-response",
                      "response" -> Json.obj("status" -> 200, "headers" -> Json.obj(), "body" -> Json.obj("value" -> value))
                    )
                  )
                )
              )
            )
          )
        )
      )
    )
  )

  protected def callOldWorkflow(value: JsValue, message: String = ""): String = {
    val route = oldWorkflowRoute(IdGenerator.uuid, value)
    env.datastores.routeDataStore.set(route)(using env.otoroshiExecutionContext, env).futureValue
    env.proxyState.sync()(using env.otoroshiExecutionContext).futureValue
    try
      ws.url(s"http://127.0.0.1:$port/")
        .withHttpHeaders("Host" -> s"${route.id}.oto.tools", "Content-Type" -> "application/json")
        .post(Json.obj("message" -> message).stringify)
        .futureValue
        .body[String]
    finally env.datastores.routeDataStore.delete(route)(using env.otoroshiExecutionContext, env).futureValue
  }

  protected lazy val fileExpression = s"$${file://$file}"
}

class WorkflowFunctionsRightsSpec extends WorkflowFunctionsSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val restricted = Seq(
    "core.system_call",
    "core.file_read",
    "core.file_write",
    "core.file_del",
    "core.store_keys",
    "core.store_mget",
    "core.store_get_all",
    "core.store_match",
    "core.store_get",
    "core.store_set",
    "core.store_del"
  )

  "the workflows that use the host or the datastore" should {

    "be created by the super admins" in {
      created(one, flow(hello)) mustBe true
      // the name of a function of a wasm plugin is not the one of a function of the workflows
      created(one, flow(fn("core.wasm_call", Json.obj("function" -> "${input.name}")))) mustBe true
      restricted.foreach { name =>
        withClue(name) {
          created(one, flow(hello, fn(name))) mustBe false
          created(everything, flow(hello, fn(name))) mustBe true
        }
      }
      call(one, "POST", workflows, workflow("explained", readFile).stringify)._2 must include("core.file_read")
    }

    "be found wherever the function is" in {
      val yes = Json.obj("$eq" -> Json.obj("a" -> 1, "b" -> 1))
      Seq(
        readFile,
        Json.obj("kind" -> "if", "predicate"     -> yes, "then" -> hello, "else" -> flow(readFile)),
        Json.obj("kind" -> "try", "node"         -> hello, "catch" -> readFile),
        Json.obj("kind" -> "foreach", "values"   -> Json.arr(1), "node" -> readFile),
        Json.obj("kind" -> "switch", "paths"     -> Json.arr(Json.obj("predicate" -> yes, "node" -> readFile))),
        Json.obj("kind" -> "switch", "paths"     -> Json.arr(readFile ++ Json.obj("predicate" -> yes))),
        Json.obj("kind" -> "parallel", "paths"   -> Json.arr(Json.obj("node" -> readFile))),
        // read when the workflow is loaded
        fn("core.${vault://env/SOME_FUNCTION}")
      ).foreach { node =>
        withClue(node.stringify) {
          created(one, flow(node)) mustBe false
          created(everything, flow(node)) mustBe true
        }
      }
      created(one, flow(fn("self.read")), Json.obj("read" -> readFile)) mustBe false
      created(everything, flow(fn("self.read")), Json.obj("read" -> readFile)) mustBe true
    }

    "be changed by the super admins" in {
      val id    = IdGenerator.uuid
      val other = IdGenerator.uuid
      call(everything, "POST", workflows, workflow(id, readFile).stringify)._1 mustBe 201
      call(one, "POST", workflows, workflow(other, hello).stringify)._1 mustBe 201
      val renamed = workflow(id, readFile) ++ Json.obj("name" -> "renamed")
      val patch   = Json.arr(Json.obj("op" -> "replace", "path" -> "/name", "value" -> "renamed"))

      call(one, "PUT", s"$workflows/$id", renamed.stringify)._1 mustBe 400
      call(one, "POST", s"$workflows/$id", renamed.stringify)._1 mustBe 400
      call(one, "PATCH", s"$workflows/$id", patch.stringify)._1 mustBe 400
      call(one, "PUT", s"$workflows/$id", workflow(id, hello).stringify)._1 mustBe 400
      call(one, "PUT", s"$workflows/$other", workflow(other, readFile).stringify)._1 mustBe 400
      call(one, "POST", s"$workflows/$other", workflow(other, readFile).stringify)._1 mustBe 400
      call(one, "POST", s"$workflows/_bulk", workflow("workflow-bulk", readFile).stringify)
      call(one, "PUT", s"$workflows/_bulk", workflow(other, readFile).stringify)
      call(one, "PATCH", s"$workflows/_bulk", Json.obj("id" -> id, "patch" -> patch).stringify)

      stored("workflow-bulk") mustBe None
      stored(id).map(_.name) mustBe Some(id)
      stored(id).map(_.config) mustBe Some(readFile)
      stored(other).map(_.config) mustBe Some(hello)

      call(one, "PUT", s"$workflows/$other", (workflow(other, hello) ++ Json.obj("name" -> "renamed")).stringify)._1 mustBe 200
      call(everything, "PUT", s"$workflows/$id", renamed.stringify)._1 mustBe 200
      stored(id).map(_.name) mustBe Some("renamed")
      // its organization can still get rid of it
      call(one, "DELETE", s"$workflows/$id")._1 must (be(200) or be(204))
      stored(id) mustBe None
    }

    "be tested by the super admins" in {
      tested(userOfOne, hello).foreach(_ must include("Hello"))
      tested(userOfOne, readFile).foreach(_ must not include content)
      tested(userOfOne, fn("self.read"), Json.obj("read" -> readFile)).foreach(_ must not include content)
      tested(userOfAll, readFile).foreach(_ must include(content))
      tested(userOfAll, fn("self.read"), Json.obj("read" -> readFile)).foreach(_ must include(content))
    }

    "be paused by the super admins" in {
      val owner = save(workflow(IdGenerator.uuid, hello))
      env.adminExtensions.syncStates().futureValue
      def session(node: JsObject, functions: Map[String, JsObject], ofRun: Map[String, JsObject]): JsValue =
        PausedWorkflowSession(
          id = IdGenerator.uuid,
          workflowRef = owner.id,
          workflow = node,
          functions = functions,
          wfr = WorkflowRun("run", TypedMap.empty, env, ofRun, workflow_ref = owner.id, workflow = node),
          from = Seq(0),
          createdAt = DateTime.now(),
          validUntil = None
        ).json
      val read  = Map("read" -> readFile)
      Seq(
        session(flow(hello), Map.empty, Map.empty)              -> true,
        session(flow(hello, readFile), Map.empty, Map.empty)    -> false,
        session(flow(hello, fn("self.read")), read, Map.empty)  -> false,
        session(flow(hello, fn("self.read")), Map.empty, read)  -> false
      ).foreach { case (json, ok) =>
        withClue(json.stringify) {
          (call(one, "POST", sessions, json.stringify)._1 == 200) mustBe ok
          if (!ok) call(everything, "POST", sessions, json.stringify)._1 mustBe 200
        }
      }
    }

    "still work" in {
      run(save(workflow(IdGenerator.uuid, readFile))).returned.map(_.stringify).getOrElse("") must include(content)
    }
  }

  "the old workflows that read files" should {

    val groups = "/apis/proxy.otoroshi.io/v1"

    "be written by the super admins" in {
      def written(as: ApiKey, path: String, json: JsObject): Boolean = {
        val (status, body) = call(as, "POST", path, json.stringify)
        withClue(s"$path: $status $body")(status must (be(200) or be(201) or be(400)))
        status != 400
      }
      def route(value: JsValue): JsObject = oldWorkflowRoute(IdGenerator.uuid, value).json.asObject
      val reads                           = JsString(s"it is $fileExpression")
      val name                            = JsString("${input.body.message}")
      Seq(s"$groups/routes", "/api/routes").foreach { path =>
        written(one, path, route(name)) mustBe true
        written(one, path, route(reads)) mustBe false
        written(everything, path, route(reads)) mustBe true
        val id = IdGenerator.uuid
        written(one, path, oldWorkflowRoute(id, name).json.asObject) mustBe true
        call(one, "PUT", s"$path/$id", oldWorkflowRoute(id, reads).json.stringify)._1 mustBe 400
        call(everything, "PUT", s"$path/$id", oldWorkflowRoute(id, reads).json.stringify)._1 mustBe 200
      }
      def draft(value: JsValue): JsObject = Draft(
        location = EntityLocation(TenantId("one"), Seq(TeamId("default"))),
        kind = "proxy.otoroshi.io/Route",
        id = IdGenerator.uuid,
        name = "draft",
        description = "draft",
        content = route(value)
      ).json.asObject
      written(one, s"$groups/drafts", draft(name)) mustBe true
      written(one, s"$groups/drafts", draft(reads)) mustBe false
    }

    "still work" in {
      callOldWorkflow(JsString(s"it is $fileExpression")) must include(content)
    }

    "not read the expressions of a request" in {
      Seq(JsString("${input.body.message}"), Json.obj("$path" -> "$.input.body.message")).foreach { value =>
        callOldWorkflow(value, "hello you") must include("hello you")
        callOldWorkflow(value, fileExpression) must not include content
      }
    }
  }
}

class WorkflowFunctionsSettingsSpec extends WorkflowFunctionsSpecBase {

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory
      .parseString("""otoroshi.workflows.functions.superAdminOnly = ""
          |otoroshi.workflows.functions.denied = ["core.file_*", "core.hello"]
          |""".stripMargin)
      .resolve()
  )

  "the functions of the workflows" should {

    "be left to everyone" in {
      created(one, flow(fn("core.store_keys", Json.obj("pattern" -> "nothing:*")))) mustBe true
      created(one, flow(fn("core.system_call"))) mustBe true
    }

    "be denied to everyone" in {
      Seq(one, everything).foreach { as =>
        created(as, flow(readFile)) mustBe false
        created(as, flow(hello)) mustBe false
        created(as, flow(fn("self.read")), Json.obj("read" -> readFile)) mustBe false
      }
      call(everything, "POST", workflows, workflow("explained", readFile).stringify)._2 must include("core.file_read")
    }

    "not run when they are denied" in {
      Seq(
        workflow(IdGenerator.uuid, readFile),
        workflow(IdGenerator.uuid, fn("self.read"), Json.obj("read" -> readFile)),
        workflow(IdGenerator.uuid, hello)
      ).foreach { json =>
        val result = run(save(json))
        result.returned mustBe None
        result.error.map(_.message).getOrElse("") must include("denied")
      }
      tested(userOfAll, readFile).foreach(_ must not include content)
      callOldWorkflow(JsString(s"it is $fileExpression")) must include("it is null")
    }
  }
}
