package functional

import otoroshi.next.catalogs.{RemoteCatalogDeploySingle, RemoteCatalogJob, RemoteCatalogScheduling}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.script.JobContext
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.BetterSyntax
import play.api.libs.json.*
import play.api.libs.ws.{readableAsString, WSAuthScheme, WSResponse}
import play.api.libs.ws.WSBodyWritables.given

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Base64
import scala.concurrent.duration.DurationInt

/**
 * The deploys, dry runs and undeploys of a remote catalog left no audit event, and neither did the entities they
 * created, updated and deleted (#3015). Each one now ends with a `RemoteCatalogDeployEvent` (who started it, from
 * where, whether it is a dry run, its report or its error), and each entity a catalog writes gets the audit event the
 * admin api gives it (`CREATE_BACKEND`, `UPDATE_BACKEND`, `DELETE_BACKEND`...).
 *
 * Run it alone with:
 *   sbt 'testOnly functional.RemoteCatalogAuditSpec'
 */
class RemoteCatalogAuditSpec extends PluginsTestSpecBase {

  private val tempRoot: Path    = Files.createTempDirectory("remoteCatalogAuditTest")
  private val catalogId: String = s"remote-catalog_${IdGenerator.uuid}"
  private val backendA: String  = s"audit-backend-a-${IdGenerator.uuid}"
  private val backendB: String  = s"audit-backend-b-${IdGenerator.uuid}"
  private val adminProfile      = Json.obj("name" -> "Jane Admin", "email" -> "jane@oto.tools")

  private def writeBackend(id: String, name: String): Unit = {
    val json = Json.obj(
      "id"      -> id,
      "kind"    -> "Backend",
      "name"    -> name,
      "backend" -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
    )
    Files.write(tempRoot.resolve(s"$id.json"), Json.stringify(json).getBytes(StandardCharsets.UTF_8))
  }

  private def catalogJson(id: String, path: String): JsObject = Json.obj(
    "id"               -> id,
    "name"             -> s"Audit catalog $id",
    "description"      -> "",
    "enabled"          -> true,
    "source_kind"      -> "file",
    "source_config"    -> Json.obj("path" -> path),
    "metadata"         -> Json.obj(),
    "tags"             -> Json.arr(),
    "scheduling"       -> Json.obj("enabled" -> false),
    "test_deploy_args" -> Json.obj()
  )

  /** a call to the remote catalogs admin api, made for an admin like the backoffice does */
  private def extensionCall(operation: String, body: JsValue): WSResponse = ws
    .url(s"http://127.0.0.1:$port/api/extensions/remote-catalogs/$operation")
    .withHttpHeaders(
      "Host"                                          -> "otoroshi-api.oto.tools",
      "Content-Type"                                  -> "application/json",
      otoroshiComponents.env.Headers.OtoroshiAdminProfile ->
      Base64.getEncoder.encodeToString(Json.stringify(adminProfile).getBytes(StandardCharsets.UTF_8))
    )
    .withAuth("admin-api-apikey-id", "admin-api-apikey-secret", WSAuthScheme.BASIC)
    .post(Json.stringify(body))
    .futureValue

  private def audits(): Seq[JsObject] = env.datastores.auditDataStore
    .findAllRaw(0, 100000)
    .futureValue
    .flatMap(bytes => Json.parse(bytes.utf8String).asOpt[JsObject])

  // the audit events are pushed to the store asynchronously
  private def eventually[A](what: String)(find: Seq[JsObject] => Option[A]): A = {
    val deadline = System.currentTimeMillis() + 10000L
    var found    = find(audits())
    while (found.isEmpty && System.currentTimeMillis() < deadline) {
      Thread.sleep(200)
      found = find(audits())
    }
    withClue(s"no $what in the audit events: ") {
      found.isDefined mustBe true
    }
    found.get
  }

  // the store answers the last events first: the events of a catalog in the order they happened
  private def catalogEvents(events: Seq[JsObject], id: String): Seq[JsObject] = events
    .filter { e =>
      (e \ "audit").asOpt[String].contains("RemoteCatalogDeployEvent") && (e \ "catalog" \ "id").asOpt[String].contains(id)
    }
    .sortBy(e => BigInt((e \ "@id").as[String]))

  /** waits for the count-th catalog event of a catalog, in the order they were pushed */
  private def catalogEvent(id: String, count: Int): JsObject =
    eventually(s"catalog event #$count of $id")(events => catalogEvents(events, id).lift(count - 1))

  private def entityEvents(action: String, entityId: String): Seq[JsObject] = audits().filter { e =>
    (e \ "audit").asOpt[String].contains("AdminApiEvent") &&
    (e \ "action").asOpt[String].contains(action) &&
    (e \ "metadata" \ "id").asOpt[String].contains(entityId)
  }

  private def entityEvent(action: String, entityId: String): JsObject =
    eventually(s"$action event of $entityId")(_ =>
      entityEvents(action, entityId).headOption
    )

  private def reportOf(event: JsObject, field: String): Int =
    (event \ "report" \ "results").as[Seq[JsObject]].map(r => (r \ field).as[Int]).sum

  private var route: NgRoute = scala.compiletime.uninitialized

  override def beforeAll(): Unit = {
    super.beforeAll()
    writeBackend(backendA, "Backend A")
    writeBackend(backendB, "Backend B")
    otoroshiApiCall(
      "POST",
      "/apis/catalogs.otoroshi.io/v1/remote-catalogs",
      Some(catalogJson(catalogId, tempRoot.toAbsolutePath.toString))
    ).futureValue._2 mustBe 201
    await(2.seconds) // the catalog reaches the state of the extension
  }

  override def afterAll(): Unit = {
    if (route != null) deleteOtoroshiRoute(route).futureValue
    otoroshiApiCall("DELETE", s"/apis/catalogs.otoroshi.io/v1/remote-catalogs/$catalogId").futureValue
    Files.walk(tempRoot).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
    super.afterAll()
  }

  "A remote catalog" should {

    "audit a dry run, with who asked for it and what it would do, without writing any entity" in {
      extensionCall("_test", Json.obj("id" -> catalogId, "args" -> Json.obj("ref" -> "main"))).status mustBe 200
      val event = catalogEvent(catalogId, 1)
      (event \ "action").as[String] mustBe "DEPLOY"
      (event \ "dry_run").as[Boolean] mustBe true
      (event \ "trigger").as[String] mustBe "api"
      (event \ "apiKey" \ "clientId").as[String] mustBe "admin-api-apikey-id"
      (event \ "user").as[JsObject] mustBe adminProfile
      (event \ "args").as[JsObject] mustBe Json.obj("ref" -> "main")
      (event \ "success").as[Boolean] mustBe true
      (event \ "created").as[Int] mustBe 2
      reportOf(event, "created") mustBe 2
      entityEvents("CREATE_BACKEND", backendA) mustBe empty
      entityEvents("CREATE_BACKEND", backendB) mustBe empty
    }

    "audit a deploy, and give each entity it creates the audit event of the admin api" in {
      extensionCall("_deploy", Json.arr(Json.obj("id" -> catalogId))).status mustBe 200
      val event = catalogEvent(catalogId, 2)
      (event \ "action").as[String] mustBe "DEPLOY"
      (event \ "dry_run").as[Boolean] mustBe false
      (event \ "trigger").as[String] mustBe "api"
      (event \ "success").as[Boolean] mustBe true
      (event \ "created").as[Int] mustBe 2
      Seq(backendA, backendB).foreach { id =>
        val created = entityEvent("CREATE_BACKEND", id)
        (created \ "apiKey" \ "clientId").as[String] mustBe "admin-api-apikey-id"
        (created \ "user").as[JsObject] mustBe adminProfile
        (created \ "message").as[String] must include(catalogId)
        (created \ "metadata" \ "metadata" \ "created_by").as[String] mustBe s"remote_catalog=$catalogId"
      }
    }

    "audit the entities a deploy updates and deletes" in {
      writeBackend(backendA, "Backend A, renamed")
      Files.delete(tempRoot.resolve(s"$backendB.json"))
      // a deploy finds the entities it created earlier in the proxy state
      env.proxyState.sync().futureValue
      extensionCall("_deploy", Json.arr(Json.obj("id" -> catalogId))).status mustBe 200
      val event = catalogEvent(catalogId, 3)
      (event \ "updated").as[Int] mustBe 1
      (event \ "deleted").as[Int] mustBe 1
      (entityEvent("UPDATE_BACKEND", backendA) \ "metadata" \ "name").as[String] mustBe "Backend A, renamed"
      (entityEvent("DELETE_BACKEND", backendB) \ "metadata" \ "remote_catalog").as[String] mustBe catalogId
    }

    "tell a deploy started by a call to a route" in {
      route = createRouteWithExternalTarget(
        Seq(
          NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
          NgPluginInstance(
            plugin = NgPluginHelper.pluginId[RemoteCatalogDeploySingle],
            config = NgPluginInstanceConfig(Json.obj("catalog_ref" -> catalogId))
          )
        ),
        domain = s"remote-catalog-audit-${IdGenerator.uuid}.oto.tools".some
      ).futureValue
      await(2.seconds) // the route reaches the router
      ws.url(s"http://127.0.0.1:$port/")
        .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "User-Agent" -> "git-provider-hook")
        .post(Json.stringify(Json.obj()))
        .futureValue
        .status mustBe 200
      val event = catalogEvent(catalogId, 4)
      (event \ "trigger").as[String] mustBe "webhook"
      (event \ "trigger_details" \ "route_id").as[String] mustBe route.id
      (event \ "trigger_details" \ "plugin").as[String] must include("RemoteCatalogDeploySingle")
      (event \ "success").as[Boolean] mustBe true
    }

    "tell a deploy started by the scheduling of the catalog" in {
      val job = new RemoteCatalogJob(catalogId, RemoteCatalogScheduling())
      job
        .jobRun(JobContext(IdGenerator.uuid, TypedMap.empty, Json.obj(), system, system.scheduler))(using
          env,
          env.otoroshiExecutionContext
        )
        .futureValue
      val event = catalogEvent(catalogId, 5)
      (event \ "trigger").as[String] mustBe "cron"
      (event \ "trigger_details" \ "job_id").as[String] mustBe job.uniqueId.id
      (event \ "user").toOption mustBe Some(JsNull)
      (event \ "success").as[Boolean] mustBe true
    }

    "audit an undeploy, and the entities it deletes" in {
      env.proxyState.sync().futureValue
      extensionCall("_undeploy", Json.arr(Json.obj("id" -> catalogId))).status mustBe 200
      val event = catalogEvent(catalogId, 6)
      (event \ "action").as[String] mustBe "UNDEPLOY"
      (event \ "trigger").as[String] mustBe "api"
      (event \ "deleted").as[Int] mustBe 1
      entityEvent("DELETE_BACKEND", backendA)
    }

    "audit a deploy that fails, with its error" in {
      val brokenId = s"remote-catalog_${IdGenerator.uuid}"
      otoroshiApiCall(
        "POST",
        "/apis/catalogs.otoroshi.io/v1/remote-catalogs",
        Some(catalogJson(brokenId, tempRoot.resolve("does-not-exist").toAbsolutePath.toString))
      ).futureValue._2 mustBe 201
      await(2.seconds)
      extensionCall("_deploy", Json.arr(Json.obj("id" -> brokenId))).status mustBe 200
      val event = catalogEvent(brokenId, 1)
      (event \ "success").as[Boolean] mustBe false
      (event \ "error").toOption.filterNot(_ == JsNull) mustBe defined
      (event \ "report").toOption mustBe Some(JsNull)
      otoroshiApiCall("DELETE", s"/apis/catalogs.otoroshi.io/v1/remote-catalogs/$brokenId").futureValue
    }
  }
}
