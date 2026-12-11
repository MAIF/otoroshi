package plugins

import functional.{PluginsTestSpecBase, TargetService}
import otoroshi.models.EntityLocation
import otoroshi.next.catalogs.{DeployReport, RemoteCatalog, RemoteCatalogAdminExtension, RemoteCatalogTrigger}
import otoroshi.next.models.*
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import java.nio.file.{Files, Path}
import scala.concurrent.ExecutionContext

// an api written as code by a remote catalog: its source plays the role of the draft, so a deploy of the
// catalog deploys the api, and a change of what is live is recorded in its deployment history
class RemoteCatalogsApisTests(parent: PluginsTestSpecBase) {
  import parent.*

  private given ec: ExecutionContext = env.otoroshiExecutionContext

  private val target = TargetService(None, "/", "application/json", _ => Json.obj("ok" -> true).stringify).await()

  private val apiId   = s"api_${IdGenerator.uuid}"
  private val routeId = s"apiroute_${IdGenerator.uuid}"
  private val domain  = s"$apiId.oto.tools"

  // the api as a source writes it: without the testing block, so the reads give it a new secret each time
  private def source(state: ApiState, path: String): JsObject = {
    given otoroshi.env.Env = env
    val backend            = ApiBackend.empty.copy(
      id = "backend",
      backend = NgBackend.empty.copy(
        targets = Seq(NgTarget(id = "target", hostname = "127.0.0.1", port = target.port, tls = false))
      )
    )
    val flow               = ApiFlows.empty
    Api(
      location = EntityLocation.default,
      id = apiId,
      name = apiId,
      description = "",
      domain = domain,
      contextPath = "",
      version = "1.0.0",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = state,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      backends = Seq(backend),
      flows = Seq(flow),
      // an api without a published plan refuses anonymous callers: this one serves them through a keyless plan
      plans = Seq(
        ApiPlan(
          Json.obj(
            "id"                             -> "plan-public",
            "name"                           -> "public",
            "status"                         -> "published",
            "access_mode_configuration_type" -> "keyless",
            "access_mode_configuration"      -> Json.obj("create_if_missing" -> false)
          )
        )
      ),
      routes = Seq(
        ApiRoute(
          id = routeId,
          frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(path))),
          flowRef = flow.id,
          backend = backend.id
        )
      )
    ).json.as[JsObject] - "testing" ++ Json.obj("kind" -> "apis.otoroshi.io/Api")
  }

  private val tempRoot: Path = Files.createTempDirectory("remoteCatalogApisTest")
  private val apiFile: Path  = tempRoot.resolve("api.json")

  private def writeSource(state: ApiState, path: String): Unit =
    Files.write(apiFile, source(state, path).stringify.getBytes)

  private val catalog   = RemoteCatalog.format
    .reads(
      Json.obj(
        "id"               -> s"remote-catalog_${IdGenerator.uuid}",
        "name"             -> "Apis catalog",
        "description"      -> "",
        "enabled"          -> true,
        "source_kind"      -> "file",
        "source_config"    -> Json.obj("path" -> tempRoot.toAbsolutePath.toString),
        "metadata"         -> Json.obj(),
        "tags"             -> Json.arr(),
        "scheduling"       -> Json.obj("enabled" -> false),
        "test_deploy_args" -> Json.obj()
      )
    )
    .get
  private val createdBy = s"remote_catalog=${catalog.id}"
  private val engine    = env.adminExtensions.extension[RemoteCatalogAdminExtension].get.engine
  private val trigger = RemoteCatalogTrigger(RemoteCatalogTrigger.Api)

  private def apiResult(report: DeployReport) =
    report.results
      .find(_.entityKind == "apis.otoroshi.io/Api")
      .getOrElse(fail(s"no result for apis in ${report.json.stringify}"))

  private def dryRun(): DeployReport = engine.dryRun(catalog, Json.obj(), trigger).futureValue.toOption.get

  // the proxy state is synced after the deploy: the catalog finds the api it updates there, and the
  // router serves the routes of the api from it
  private def deploy(): DeployReport = {
    val report = engine.deploy(catalog, Json.obj(), trigger).futureValue.toOption.get
    env.proxyState.sync().futureValue
    report
  }

  private def storedApi(): Option[Api] = env.datastores.apiDataStore.findById(apiId).futureValue

  private def call(path: String): Int = ws
    .url(s"http://127.0.0.1:$port$path")
    .withHttpHeaders("Host" -> domain)
    .get()
    .futureValue
    .status

  private def deployedPaths(deployment: ApiDeployment): Seq[String] =
    deployment.apiDefinition
      .select("routes")
      .as[Seq[JsObject]]
      .flatMap(_.select("frontend").select("domains").as[Seq[String]])

  try {
    // a published api in the source: the dry run accepts it without writing it
    writeSource(ApiPublished, "/v1")
    val checked = dryRun()
    apiResult(checked).created mustBe 1
    apiResult(checked).errors mustBe empty
    storedApi() mustBe None

    // the deploy publishes it, its routes answer, and the deploy is the first of its history
    val created = deploy()
    apiResult(created).created mustBe 1
    apiResult(created).errors mustBe empty
    val published = storedApi().get
    published.state mustBe ApiPublished
    published.metadata.get("created_by") mustBe Some(createdBy)
    published.deployments.map(_.owner) mustBe Seq(createdBy)
    deployedPaths(published.deployments.head) mustBe Seq("/v1")
    call("/v1") mustBe 200
    call("/v2") mustBe 404

    // an unchanged source changes nothing: no deploy recorded, the routes and the testing secret stay
    val unchanged = deploy()
    apiResult(unchanged).updated mustBe 1
    apiResult(unchanged).errors mustBe empty
    val same      = storedApi().get
    same.deployments mustBe published.deployments
    same.testing mustBe published.testing
    same.routes mustBe published.routes
    call("/v1") mustBe 200

    // a change of the routes: the dry run accepts it without deploying it
    writeSource(ApiPublished, "/v2")
    val checkedChange = dryRun()
    apiResult(checkedChange).updated mustBe 1
    apiResult(checkedChange).errors mustBe empty
    storedApi().get.deployments mustBe published.deployments
    call("/v1") mustBe 200

    // the deploy puts it live, with a new entry in the history, and keeps the ids of the routes
    val changed    = deploy()
    apiResult(changed).updated mustBe 1
    apiResult(changed).errors mustBe empty
    val redeployed = storedApi().get
    redeployed.deployments.size mustBe 2
    redeployed.deployments.tail mustBe published.deployments
    deployedPaths(redeployed.deployments.head) mustBe Seq("/v2")
    redeployed.routes.map(_.id) mustBe Seq(routeId)
    redeployed.testing mustBe published.testing
    call("/v2") mustBe 200
    call("/v1") mustBe 404

    // a published api does not go back to staging, the catalog reports it and the api stays live
    writeSource(ApiStaging, "/v2")
    apiResult(deploy()).errors.mkString must include("invalid_state_transition")
    storedApi().get.state mustBe ApiPublished
    call("/v2") mustBe 200

    // an api removed from the source is removed, and its routes with it
    Files.delete(apiFile)
    apiResult(dryRun()).deleted mustBe 1
    storedApi().isDefined mustBe true
    apiResult(deploy()).deleted mustBe 1
    storedApi() mustBe None
    call("/v2") mustBe 404
  } finally {
    engine.undeploy(catalog, trigger).futureValue
    target.stop()
    Files.walk(tempRoot).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete)
  }

  // a subscription written as code is given an api key, and removed from its source, it is deleted with that key
  private val subsRoot: Path = Files.createTempDirectory("remoteCatalogSubscriptionsTest")
  private val subsApiId      = s"api_${IdGenerator.uuid}"
  private val subId          = s"api-subscription_${IdGenerator.uuid}"
  private val subFile: Path  = subsRoot.resolve("subscription.json")
  private val subsCatalog    = catalog.copy(
    id = s"remote-catalog_${IdGenerator.uuid}",
    sourceConfig = Json.obj("path" -> subsRoot.toAbsolutePath.toString)
  )

  private def deploySubs(): DeployReport = {
    val report = engine.deploy(subsCatalog, Json.obj(), trigger).futureValue.toOption.get
    env.proxyState.sync().futureValue
    report
  }

  private def subResult(report: DeployReport) =
    report.results
      .find(_.entityKind == "apis.otoroshi.io/ApiSubscription")
      .getOrElse(fail(s"no result for subscriptions in ${report.json.stringify}"))

  try {
    given otoroshi.env.Env = env
    val subsApi            = Api(
      location = EntityLocation.default,
      id = subsApiId,
      name = subsApiId,
      description = "",
      domain = s"$subsApiId.oto.tools",
      contextPath = "",
      version = "1.0.0",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = ApiPublished,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      plans = Seq(
        ApiPlan(
          Json.obj(
            "id"                             -> "plan-gold",
            "name"                           -> "gold",
            "status"                         -> "published",
            "access_mode_configuration_type" -> "apikey",
            "access_mode_configuration"      -> Json.obj("enabled" -> true)
          )
        )
      )
    )
    Files.write(
      subsRoot.resolve("api.json"),
      (subsApi.json.as[JsObject] - "testing" ++ Json.obj("kind" -> "apis.otoroshi.io/Api")).stringify.getBytes
    )
    val template = otoroshiApiCall("GET", "/apis/apis.otoroshi.io/v1/apisubscriptions/_template").futureValue._1.as[JsObject]
    Files.write(
      subFile,
      (template ++ Json.obj(
        "kind"              -> "apis.otoroshi.io/ApiSubscription",
        "id"                -> subId,
        "name"              -> subId,
        "api_ref"           -> subsApiId,
        "plan_ref"          -> "plan-gold",
        "owner_ref"         -> "client-1",
        "subscription_kind" -> "apikey",
        "status"            -> "enabled"
      )).stringify.getBytes
    )

    val deployed = deploySubs()
    subResult(deployed).created mustBe 1
    subResult(deployed).errors mustBe empty
    val clientId = env.datastores.apiSubscriptionDataStore
      .findById(subId)
      .futureValue
      .get
      .tokenRefs
      .flatMap(_.select("apikey").asOpt[String])
      .head
    env.datastores.apiKeyDataStore.findById(clientId).futureValue.map(_.enabled) mustBe Some(true)

    Files.delete(subFile)
    val removed = deploySubs()
    subResult(removed).deleted mustBe 1
    env.datastores.apiSubscriptionDataStore.findById(subId).futureValue mustBe None
    env.datastores.apiKeyDataStore.findById(clientId).futureValue mustBe None
  } finally {
    engine.undeploy(subsCatalog, trigger).futureValue
    Files.walk(subsRoot).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete)
  }

  // the deployments of an api written as code: the ref of the version of the source, the plans, and the last five kept
  private val refsRoot: Path = Files.createTempDirectory("remoteCatalogDeploymentRefsTest")
  private val refsApiId      = s"api_${IdGenerator.uuid}"
  private val refsCatalog    = catalog.copy(
    id = s"remote-catalog_${IdGenerator.uuid}",
    sourceConfig = Json.obj("path" -> refsRoot.toAbsolutePath.toString)
  )

  private def writeRefsSource(ref: String, quota: Long, path: String = "/v1"): Unit = {
    given otoroshi.env.Env = env
    val flow               = ApiFlows.empty
    val backend            = ApiBackend.empty.copy(id = "backend")
    val api                = Api(
      location = EntityLocation.default,
      id = refsApiId,
      name = refsApiId,
      description = "",
      domain = s"$refsApiId.oto.tools",
      contextPath = "",
      version = "1.0.0",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = ApiPublished,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting(),
      backends = Seq(backend),
      flows = Seq(flow),
      plans = Seq(
        ApiPlan(
          Json.obj(
            "id"                             -> "plan-public",
            "name"                           -> "public",
            "status"                         -> "published",
            "access_mode_configuration_type" -> "keyless",
            "access_mode_configuration"      -> Json.obj("create_if_missing" -> false),
            "rateLimiting"                   -> Json.obj(
              "strategy" -> otoroshi.next.plugins
                .FixedWindowStrategyConfig(quota = otoroshi.next.plugins.AllowedQuota(window = quota))
                .json
            )
          )
        )
      ),
      routes = Seq(
        ApiRoute(
          id = s"apiroute_$refsApiId",
          frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(path))),
          flowRef = flow.id,
          backend = backend.id
        )
      ),
      metadata = Map("deployment_ref" -> ref)
    )
    Files.write(
      refsRoot.resolve("api.json"),
      (api.json.as[JsObject] - "testing" ++ Json.obj("kind" -> "apis.otoroshi.io/Api")).stringify.getBytes
    )
  }

  private def deployRefs(): Seq[ApiDeployment] = {
    val report = engine.deploy(refsCatalog, Json.obj(), trigger).futureValue.toOption.get
    apiResult(report).errors mustBe empty
    env.proxyState.sync().futureValue
    env.datastores.apiDataStore.findById(refsApiId).futureValue.get.deployments
  }

  private def quotaOf(deployment: ApiDeployment): Long =
    deployment.apiDefinition
      .select("plans")
      .as[Seq[JsObject]]
      .head
      .select("rateLimiting")
      .select("strategy")
      .select("quota")
      .select("window")
      .as[Long]

  try {
    writeRefsSource("r1", 10)
    val first = deployRefs()
    first.map(_.ref) mustBe Seq(Some("r1"))
    quotaOf(first.head) mustBe 10

    // the same source deployed again adds nothing
    deployRefs() mustBe first

    // a new version of the source, with no other change, is a deployment
    writeRefsSource("r2", 10)
    deployRefs().map(_.ref) mustBe Seq(Some("r2"), Some("r1"))

    // a change of the quota of a plan only is a deployment, with the new quota
    writeRefsSource("r2", 20)
    val quotaChanged = deployRefs()
    quotaChanged.map(_.ref) mustBe Seq(Some("r2"), Some("r2"), Some("r1"))
    quotaOf(quotaChanged.head) mustBe 20

    // without the setting, the last five are kept
    Seq("r3", "r4", "r5").foreach { ref =>
      writeRefsSource(ref, 20)
      deployRefs()
    }
    deployRefs().map(_.ref) mustBe Seq(Some("r5"), Some("r4"), Some("r3"), Some("r2"), Some("r2"))
  } finally {
    engine.undeploy(refsCatalog, trigger).futureValue
    Files.walk(refsRoot).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete)
  }
}
