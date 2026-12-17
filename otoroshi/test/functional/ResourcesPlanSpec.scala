package functional

import otoroshi.actions.ApiActionContext
import otoroshi.api.plan.*
import otoroshi.security.IdGenerator
import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyWritables.writeableOf_String
import play.api.libs.ws.WSAuthScheme
import play.api.test.FakeRequest

import scala.concurrent.duration.DurationInt
import scala.util.Try

// plans and applies of sets of entities through the admin api (#3053). sbt "testOnly functional.ResourcesPlanSpec"
class ResourcesPlanSpec extends PluginsTestSpecBase {

  private def call(
      path: String,
      body: String,
      contentType: String,
      credentials: (String, String) = ("admin-api-apikey-id", "admin-api-apikey-secret")
  ): (JsValue, Int) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"         -> "otoroshi-api.oto.tools",
        "Accept"       -> "application/json",
        "Content-Type" -> contentType
      )
      .withAuth(credentials._1, credentials._2, WSAuthScheme.BASIC)
      .post(body)
      .futureValue
    (Try(resp.json).getOrElse(JsString(resp.body)), resp.status)
  }

  private def plan(entities: Seq[JsValue], query: String = ""): (JsValue, Int) =
    call(s"/api/resources/_plan$query", Json.stringify(JsArray(entities)), "application/json")

  private def applyPlan(entities: Seq[JsValue], query: String = ""): (JsValue, Int) =
    call(s"/api/resources/_apply$query", Json.stringify(JsArray(entities)), "application/json")

  private def entity(report: JsValue, id: String): JsValue =
    (report \ "entities").as[Seq[JsValue]].find(e => (e \ "id").asOpt[String].contains(id)).getOrElse(JsNull)

  private def issues(report: JsValue, id: String, kind: String): Seq[JsValue] =
    (entity(report, id) \ kind).asOpt[Seq[JsValue]].getOrElse(Seq.empty)

  private def stages(report: JsValue, id: String, kind: String): Seq[String] =
    issues(report, id, kind).map(i => (i \ "stage").as[String])

  private def reference(report: JsValue, id: String, path: String): JsValue =
    (entity(report, id) \ "references").as[Seq[JsValue]].find(r => (r \ "path").asOpt[String].contains(path)).getOrElse(JsNull)

  private def status(path: String): Int = otoroshiApiCall("GET", path).futureValue._2

  private def uid(prefix: String): String = s"$prefix-${IdGenerator.lowerCaseToken(8)}"

  private def backend(id: String, name: String = "plan backend"): JsObject = Json.obj(
    "kind"    -> "proxy.otoroshi.io/Backend",
    "id"      -> id,
    "name"    -> name,
    "backend" -> Json.obj(
      "root"    -> "/",
      "targets" -> Json.arr(Json.obj("id" -> "target-1", "hostname" -> "127.0.0.1", "port" -> 8080))
    )
  )

  private def route(id: String, backendRef: String, extra: JsObject = Json.obj()): JsObject = Json.obj(
    "kind"        -> "Route",
    "id"          -> id,
    "name"        -> s"route $id",
    "frontend"    -> Json.obj("domains" -> Json.arr(s"$id.oto.tools")),
    "backend_ref" -> backendRef
  ) ++ extra

  private def apikey(id: String, routeId: String): JsObject = Json.obj(
    "kind"               -> "apim.otoroshi.io/Apikey",
    "clientId"           -> id,
    "clientSecret"       -> "the-secret-of-the-key",
    "clientName"         -> "plan key",
    "authorizedEntities" -> Json.arr(s"route_$routeId")
  )

  private def clue(report: JsValue): String = s"report: ${Json.prettyPrint(report)} "

  "Resources plans" should {

    "plan the creation of linked entities without writing them" in {
      val (b, r, k)        = (uid("plan-backend"), uid("plan-route"), uid("plan-key"))
      val (report, status) = plan(Seq(apikey(k, r), route(r, b), backend(b)))
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe true
        (report \ "applied").as[Boolean] mustBe false
        (report \ "summary" \ "create").as[Int] mustBe 3
        (entity(report, r) \ "action").as[String] mustBe "create"
        (reference(report, r, "/backend_ref") \ "status").as[String] mustBe "planned"
        (reference(report, r, "/backend_ref") \ "kind").as[String] mustBe "proxy.otoroshi.io/Backend"
        val authorized = (entity(report, k) \ "references").as[Seq[JsValue]].filter(ref => (ref \ "id").as[String] == r)
        authorized.map(ref => (ref \ "status").as[String]) mustBe Seq("planned")
        // a backend before the route that uses it, a route before the apikey that is authorized on it
        val order = (report \ "order").as[Seq[String]]
        order.indexWhere(_.endsWith(s":$b")) must be < order.indexWhere(_.endsWith(s":$r"))
        order.indexWhere(_.endsWith(s":$r")) must be < order.indexWhere(_.endsWith(s":$k"))
      }
      this.status(s"/apis/proxy.otoroshi.io/v1/routes/$r") mustBe 404
      this.status(s"/apis/proxy.otoroshi.io/v1/backends/$b") mustBe 404
    }

    "report the references to entities that exist nowhere" in {
      val r      = uid("plan-route")
      val plugins = Json.obj(
        "plugins" -> Json.arr(
          Json.obj(
            "plugin" -> "cp:otoroshi.next.plugins.JwtVerification",
            "config" -> Json.obj("verifiers" -> Json.arr("plan-missing-verifier"))
          ),
          Json.obj("plugin" -> "cp:otoroshi.next.plugins.NotAPluginAtAll", "config" -> Json.obj())
        )
      )
      val (report, status) = plan(Seq(route(r, "plan-missing-backend", plugins)))
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe false
        (entity(report, r) \ "status").as[String] mustBe "invalid"
        val paths = issues(report, r, "errors").filter(i => (i \ "stage").as[String] == "references").map(i => (i \ "path").as[String])
        paths must contain("/backend_ref")
        paths must contain("/plugins/0/config/verifiers/0")
        paths must contain("/plugins/1/plugin")
        (reference(report, r, "/plugins/0/config/verifiers/0") \ "kind").as[String] mustBe "security.otoroshi.io/JwtVerifier"
      }
      val (lenient, _) = plan(Seq(route(r, "plan-missing-backend", plugins)), "?missing_refs=warn")
      withClue(clue(lenient)) {
        (lenient \ "valid").as[Boolean] mustBe true
        stages(lenient, r, "warnings").count(_ == "references") mustBe 3
      }
    }

    "read yaml documents, flat and kubernetes style, and report the ones it cannot read" in {
      val (b, r) = (uid("plan-backend"), uid("plan-route"))
      val yaml   =
        s"""apiVersion: proxy.otoroshi.io/v1
           |kind: Backend
           |metadata:
           |  name: $b
           |spec:
           |  name: yaml backend
           |  backend:
           |    root: /
           |    targets:
           |      - id: target-1
           |        hostname: 127.0.0.1
           |        port: 8080
           |---
           |# a flat route
           |kind: Route
           |id: $r
           |name: yaml route
           |frontend:
           |  domains:
           |    - $r.oto.tools
           |backend_ref: $b
           |---
           |kind: Route
           |name: a route without id
           |---
           |kind: NotAKind
           |id: foo
           |---
           |foo: [bar
           |""".stripMargin
      val (report, status) = call("/api/resources/_plan", yaml, "application/yaml")
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe false
        (report \ "summary" \ "documents").as[Int] mustBe 5
        (entity(report, b) \ "action").as[String] mustBe "create"
        (entity(report, r) \ "action").as[String] mustBe "create"
        (reference(report, r, "/backend_ref") \ "status").as[String] mustBe "planned"
        val all = (report \ "entities").as[Seq[JsValue]]
        all.find(e => (e \ "document").as[Int] == 2).map(e => (e \ "errors" \ 0 \ "stage").as[String]) mustBe Some("id")
        all.find(e => (e \ "document").as[Int] == 3).map(e => (e \ "errors" \ 0 \ "stage").as[String]) mustBe Some("kind")
        (report \ "errors").as[Seq[JsValue]].map(e => (e \ "document").as[Int]) mustBe Seq(4)
      }
    }

    "read ndjson, one entity per line, flat and kubernetes style, and report the lines it cannot read" in {
      val (b, r, k)        = (uid("plan-backend"), uid("plan-route"), uid("plan-backend"))
      val kube             = Json.obj(
        "apiVersion" -> "proxy.otoroshi.io/v1",
        "kind"       -> "Backend",
        "metadata"   -> Json.obj("name" -> k),
        "spec"       -> ((backend(k) - "kind") - "id")
      )
      val ndjson           = Seq(
        Json.stringify(backend(b)),
        "",
        Json.stringify(route(r, b)),
        Json.stringify(kube),
        """{"kind":"Route", "id": broken"""
      ).mkString("\n")
      val (report, status) = call("/api/resources/_plan", ndjson, "application/x-ndjson")
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe false
        (report \ "summary" \ "create").as[Int] mustBe 3
        // the blank line is no entity, but it counts in the lines
        (report \ "entities").as[Seq[JsValue]].map(e => ((e \ "id").as[String], (e \ "document").as[Int], (e \ "line").as[Int])) mustBe Seq(
          (b, 0, 1),
          (r, 2, 3),
          (k, 3, 4)
        )
        (reference(report, r, "/backend_ref") \ "status").as[String] mustBe "planned"
        (report \ "errors").as[Seq[JsValue]].map(e => ((e \ "document").as[Int], (e \ "line").as[Int], (e \ "stage").as[String])) mustBe Seq(
          (4, 5, "parse")
        )
      }
      this.status(s"/apis/proxy.otoroshi.io/v1/backends/$b") mustBe 404
    }

    "report an entity given twice, and refuse bad options" in {
      val b                = uid("plan-backend")
      val (report, status) = plan(Seq(backend(b), backend(b, "again")))
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe false
        (report \ "entities" \ 1 \ "errors" \ 0 \ "stage").as[String] mustBe "duplicate"
      }
      plan(Seq(backend(b)), "?missing_refs=maybe")._2 mustBe 400
    }

    "warn about the fields the format ignores and the schema violations" in {
      val (b, r)           = (uid("plan-backend"), uid("plan-route"))
      val typo             = Json.obj(
        "frontend" -> Json.obj("domains" -> Json.arr(s"$r.oto.tools"), "domian" -> "typo.oto.tools"),
        "enabled"  -> "yes"
      )
      val (report, status) = plan(Seq(backend(b), route(r, b, typo)))
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe true
        val warnings = issues(report, r, "warnings")
        warnings.exists(w => (w \ "stage").as[String] == "unknown_fields" && (w \ "path").as[String] == "/frontend/domian") mustBe true
        warnings.exists(w => (w \ "stage").as[String] == "schema" && (w \ "path").asOpt[String].contains("/enabled")) mustBe true
      }
      val (failing, _) = plan(Seq(backend(b), route(r, b, typo)), "?unknown_fields=error")
      withClue(clue(failing)) {
        (failing \ "valid").as[Boolean] mustBe false
        stages(failing, r, "errors") must contain("unknown_fields")
      }
      val (strict, _) = plan(Seq(backend(b), route(r, b, typo)), "?strict=true")
      withClue(clue(strict)) {
        (strict \ "valid").as[Boolean] mustBe false
        stages(strict, r, "errors") must contain("schema")
      }
    }

    "apply a plan, then plan the same entities as unchanged, then an update with its diff" in {
      val (b, r, k)        = (uid("plan-backend"), uid("plan-route"), uid("plan-key"))
      val (applied, code)  = applyPlan(Seq(backend(b), route(r, b), apikey(k, r)))
      withClue(clue(applied)) {
        code mustBe 200
        (applied \ "applied").as[Boolean] mustBe true
        (applied \ "apply" \ "status").as[String] mustBe "applied"
        (applied \ "apply" \ "operations").as[Seq[JsValue]].map(o => (o \ "status").as[String]).distinct mustBe Seq("done")
      }
      status(s"/apis/proxy.otoroshi.io/v1/backends/$b") mustBe 200
      status(s"/apis/proxy.otoroshi.io/v1/routes/$r") mustBe 200
      status(s"/apis/apim.otoroshi.io/v1/apikeys/$k") mustBe 200

      val (again, _) = plan(Seq(backend(b), route(r, b), apikey(k, r)))
      withClue(clue(again)) {
        (again \ "summary" \ "unchanged").as[Int] mustBe 3
        (again \ "order").as[Seq[String]] mustBe empty
      }

      val renamed       = route(r, b) ++ Json.obj("name" -> "renamed route")
      val (update, _)   = plan(Seq(backend(b), renamed, apikey(k, r) ++ Json.obj("clientSecret" -> "another-secret")))
      withClue(clue(update)) {
        (entity(update, r) \ "action").as[String] mustBe "update"
        (entity(update, r) \ "diff").as[Seq[JsValue]] mustBe Seq(
          Json.obj("op" -> "replace", "path" -> "/name", "old_value" -> s"route $r", "value" -> "renamed route")
        )
        // the secrets are masked in the diffs
        val secretOps = (entity(update, k) \ "diff").as[Seq[JsValue]].filter(op => (op \ "path").as[String] == "/clientSecret")
        secretOps.map(op => (op \ "value").as[String]) mustBe Seq("********")
      }
      val hash = (update \ "plan_hash").as[String]

      val (stale, staleCode) = applyPlan(Seq(backend(b), renamed), "?plan_hash=sha256:not-the-hash")
      withClue(clue(stale)) {
        staleCode mustBe 409
        (stale \ "applied").as[Boolean] mustBe false
      }
      val (fresh, freshCode) =
        applyPlan(Seq(backend(b), renamed, apikey(k, r) ++ Json.obj("clientSecret" -> "another-secret")), s"?plan_hash=$hash")
      withClue(clue(fresh)) {
        freshCode mustBe 200
        (fresh \ "applied").as[Boolean] mustBe true
      }
      (otoroshiApiCall("GET", s"/apis/proxy.otoroshi.io/v1/routes/$r").futureValue._1 \ "name").as[String] mustBe "renamed route"

      val (cleaned, cleanCode) = applyPlan(
        Seq(
          Json.obj("kind" -> "Backend", "id" -> b, "$delete" -> true),
          Json.obj("kind" -> "Route", "id" -> r, "$delete" -> true),
          Json.obj("kind" -> "Apikey", "clientId" -> k, "$delete" -> true)
        )
      )
      withClue(clue(cleaned)) {
        cleanCode mustBe 200
      }
    }

    "refuse the deletion of an entity still referenced, and order the deletions" in {
      val (b, r) = (uid("plan-backend"), uid("plan-route"))
      applyPlan(Seq(backend(b), route(r, b)))._2 mustBe 200

      val (dangling, _) = plan(Seq(Json.obj("kind" -> "proxy.otoroshi.io/Backend", "id" -> b, "$delete" -> true)))
      withClue(clue(dangling)) {
        (dangling \ "valid").as[Boolean] mustBe false
        (entity(dangling, b) \ "action").as[String] mustBe "delete"
        stages(dangling, b, "errors") must contain("dangling")
        val referencedBy = (entity(dangling, b) \ "referenced_by").as[Seq[JsValue]]
        referencedBy.map(x => ((x \ "id").as[String], (x \ "path").as[String])) mustBe Seq((r, "/backend_ref"))
      }

      val deletions        = Seq(
        Json.obj("kind" -> "proxy.otoroshi.io/Backend", "id" -> b, "$delete" -> true),
        Json.obj("kind" -> "proxy.otoroshi.io/Route", "id" -> r, "$delete" -> true),
        Json.obj("kind" -> "proxy.otoroshi.io/Route", "id" -> uid("plan-nothing"), "$delete" -> true)
      )
      val (ordered, _)     = plan(deletions)
      withClue(clue(ordered)) {
        (ordered \ "valid").as[Boolean] mustBe true
        (ordered \ "order").as[Seq[String]] mustBe Seq(s"delete proxy.otoroshi.io/Route:$r", s"delete proxy.otoroshi.io/Backend:$b")
        (ordered \ "summary" \ "delete").as[Int] mustBe 2
        (ordered \ "summary" \ "unchanged").as[Int] mustBe 1
      }
      applyPlan(deletions)._2 mustBe 200
      status(s"/apis/proxy.otoroshi.io/v1/routes/$r") mustBe 404
      status(s"/apis/proxy.otoroshi.io/v1/backends/$b") mustBe 404
    }

    "refuse to take over an entity an outside tool manages as code" in {
      val b       = uid("plan-backend")
      val managed = backend(b) ++ Json.obj("metadata" -> Json.obj("created_by" -> "external=gitops"))
      applyPlan(Seq(managed))._2 mustBe 200

      val (refused, _) = plan(Seq(backend(b, "changed")))
      withClue(clue(refused)) {
        (refused \ "valid").as[Boolean] mustBe false
        (entity(refused, b) \ "status").as[String] mustBe "refused"
        stages(refused, b, "errors") must contain("ownership")
      }
      val (same, _) = plan(Seq(managed ++ Json.obj("name" -> "changed")))
      withClue(clue(same)) {
        (same \ "valid").as[Boolean] mustBe true
      }
      val (takeover, _) = plan(Seq(backend(b, "changed")), "?takeover=true")
      withClue(clue(takeover)) {
        (takeover \ "valid").as[Boolean] mustBe true
      }
      applyPlan(Seq(Json.obj("kind" -> "Backend", "id" -> b, "$delete" -> true)), "?takeover=true")._2 mustBe 200
    }

    "check the references inside an api" in {
      val apiId    = uid("plan-api")
      val template = otoroshiApiCall("GET", "/apis/apis.otoroshi.io/v1/apis/_template").futureValue._1.as[JsObject]
      val backends = (template \ "backends").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
      val route    = Json.obj(
        "id"       -> "plan-api-route",
        "enabled"  -> true,
        "name"     -> "plan api route",
        "frontend" -> Json.obj("domains" -> Json.arr(s"$apiId.oto.tools")),
        "backend"  -> backends.headOption.flatMap(b => (b \ "id").asOpt[String]).getOrElse("plan-missing-backend"),
        "flow_ref" -> "plan-missing-flow"
      )
      val api      = template ++ Json.obj("kind" -> "apis.otoroshi.io/Api", "id" -> apiId, "routes" -> Json.arr(route))
      val (report, _) = plan(Seq(api))
      withClue(clue(report)) {
        val flowRef = reference(report, apiId, "/routes/0/flow_ref")
        (flowRef \ "status").as[String] mustBe "missing"
        (flowRef \ "type").as[String] mustBe "inner"
        issues(report, apiId, "errors").exists(i => (i \ "path").asOpt[String].contains("/routes/0/flow_ref")) mustBe true
      }
    }

    "tell nothing about a stored entity the caller cannot read" in {
      val (b, own, other, key) = (uid("plan-backend"), uid("plan-team"), uid("plan-team"), uid("plan-scoped-key"))
      def team(id: String): JsObject = Json.obj("kind" -> "Team", "id" -> id, "name" -> id, "tenant" -> "default")
      def located(entity: JsObject, team: String): JsObject =
        entity ++ Json.obj("_loc" -> Json.obj("tenant" -> "default", "teams" -> Json.arr(team)))
      val scoped                       = located(
        Json.obj(
          "kind"               -> "Apikey",
          "clientId"           -> key,
          "clientSecret"       -> s"$key-secret",
          "clientName"         -> key,
          "authorizedEntities" -> Json.arr("group_admin-api-group"),
          "metadata"           -> Json.obj("otoroshi-access-rights" -> s"""[{"tenant":"default:rw","teams":["$own:rw"]}]""")
        ),
        own
      )
      val (setup, setupCode)           = applyPlan(Seq(team(own), team(other), located(backend(b, "secret name"), other), scoped))
      withClue(clue(setup)) {
        setupCode mustBe 200
      }
      // the apikey authenticates through the gateway, which reads it from the proxy state
      await(2.seconds)
      val (report, status) = call(
        "/api/resources/_plan",
        Json.stringify(Json.arr(located(backend(b, "changed"), own))),
        "application/json",
        (key, s"$key-secret")
      )
      withClue(clue(report)) {
        status mustBe 200
        (report \ "valid").as[Boolean] mustBe false
        (entity(report, b) \ "status").as[String] mustBe "refused"
        (entity(report, b) \ "diff").as[Seq[JsValue]] mustBe empty
        (entity(report, b) \ "owner" \ "stored").asOpt[String] mustBe None
        Json.stringify(report).contains("secret name") mustBe false
      }
      applyPlan(
        Seq(
          Json.obj("kind" -> "Backend", "id" -> b, "$delete" -> true),
          Json.obj("kind" -> "Apikey", "clientId" -> key, "$delete" -> true),
          Json.obj("kind" -> "Team", "id" -> own, "$delete" -> true),
          Json.obj("kind" -> "Team", "id" -> other, "$delete" -> true)
        )
      )._2 mustBe 200
    }

    "undo the operations done before a failing one" in {
      val (b1, b2, r) = (uid("plan-backend"), uid("plan-backend"), uid("plan-route"))
      applyPlan(Seq(backend(b1, "before")))._2 mustBe 200
      val resources   = env.allResources.resources
      val backends    = resources.find(_.groupKind == "proxy.otoroshi.io/Backend").get
      val routes      = resources.find(_.groupKind == "proxy.otoroshi.io/Route").get
      val stored      = otoroshiApiCall("GET", s"/apis/proxy.otoroshi.io/v1/backends/$b1").futureValue._1
      val update      = PlannedEntity(
        origin = Json.obj("index" -> 0),
        resource = Some(backends),
        kind = Some(backends.groupKind),
        id = Some(b1),
        action = Some("update"),
        content = Some(backend(b1, "after")),
        stored = Some(stored)
      )
      val create      = PlannedEntity(
        origin = Json.obj("index" -> 1),
        resource = Some(backends),
        kind = Some(backends.groupKind),
        id = Some(b2),
        action = Some("create"),
        content = Some(backend(b2))
      )
      // a route without a name: its format refuses it when it is written
      val failing     = PlannedEntity(
        origin = Json.obj("index" -> 2),
        resource = Some(routes),
        kind = Some(routes.groupKind),
        id = Some(r),
        action = Some("create"),
        content = Some(Json.obj("id" -> r))
      )
      val crafted     = ResourcesPlan(PlanOptions(), Seq.empty, Seq(update, create, failing), Seq(update, create, failing), "test")
      val adminKey    = env.datastores.apiKeyDataStore.findById("admin-api-apikey-id").futureValue.get
      val outcome     = new ResourcesApplier(ApiActionContext(adminKey, FakeRequest())).apply(crafted).futureValue
      withClue(s"outcome: ${Json.prettyPrint(outcome.json)} ") {
        outcome.status mustBe "rolled_back"
        outcome.operations.map(o => ((o \ "id").as[String], (o \ "status").as[String])) mustBe Seq(
          (b1, "rolled_back"),
          (b2, "rolled_back"),
          (r, "failed")
        )
      }
      (otoroshiApiCall("GET", s"/apis/proxy.otoroshi.io/v1/backends/$b1").futureValue._1 \ "name").as[String] mustBe "before"
      status(s"/apis/proxy.otoroshi.io/v1/backends/$b2") mustBe 404
      status(s"/apis/proxy.otoroshi.io/v1/routes/$r") mustBe 404
      applyPlan(Seq(Json.obj("kind" -> "Backend", "id" -> b1, "$delete" -> true)))._2 mustBe 200
    }
  }
}
