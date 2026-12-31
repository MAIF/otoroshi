package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.apache.pekko.util.ByteString
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.plugins.KubernetesNamespaceScanBackend
import otoroshi.plugins.jobs.kubernetes.*
import otoroshi.script.JobContext
import otoroshi.ssl.{Cert, FakeKeyStore}
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// the namespaces the kubernetes jobs read, and the entities of two of them. The api server is a fake one, its address
// is always given: the default one is the current cluster of the machine. sbt "testOnly functional.KubernetesNamespacesSpec"
class KubernetesNamespacesSpec extends PluginsTestSpecBase {

  private val calls     = new ConcurrentLinkedQueue[String]()
  private val resources = new AtomicReference[Map[String, JsValue]](Map.empty)

  private val apiServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        val path  = exchange.getRequestURI.getPath
        calls.add(path)
        exchange.getRequestBody.readAllBytes()
        val found = resources.get().get(path)
        val body  = Json.stringify(found.getOrElse(Json.obj())).getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(if (found.isDefined) 200 else 404, body.length)
        exchange.getResponseBody.write(body)
        exchange.close()
      }
    )
    server.start()
    server
  }

  override def afterAll(): Unit = {
    apiServer.stop(0)
    super.afterAll()
  }

  private lazy val conf: KubernetesConfig = {
    val endpoint = s"http://127.0.0.1:${apiServer.getAddress.getPort}"
    KubernetesConfig
      .theConfig(Json.obj("endpoint" -> endpoint, "token" -> "token"))
      .copy(
        endpoint = endpoint,
        token = Some("token"),
        userPassword = None,
        caCert = None,
        clientCert = None,
        clientCertKey = None,
        trust = false,
        namespaces = Seq("*"),
        namespacesLabels = Map.empty,
        labels = Map.empty,
        ingressClasses = Seq("*"),
        useProxyState = false
      )
  }

  private def items(values: JsValue*): JsObject = Json.obj("items" -> JsArray(values))

  private def resource(
      namespace: String,
      name: String,
      spec: JsObject,
      createdAt: String = "2026-01-01T00:00:00Z",
      annotations: Map[String, String] = Map.empty
  ): JsObject = Json.obj(
    "metadata" -> Json.obj(
      "name"              -> name,
      "namespace"         -> namespace,
      "uid"               -> s"uid-$namespace/$name",
      "creationTimestamp" -> createdAt,
      "annotations"       -> annotations
    ),
    "spec"     -> spec
  )

  private def routeSpec(domain: String): JsObject = Json.obj(
    "frontend" -> Json.obj("domains" -> Json.arr(domain)),
    "backend"  -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "127.0.0.1", "port" -> 8080)))
  )

  private def fromKube(namespace: String, name: String, provider: String = "kubernetes-crds"): Map[String, String] = Map(
    "otoroshi-provider"    -> provider,
    "kubernetes-name"      -> name,
    "kubernetes-namespace" -> namespace,
    "kubernetes-path"      -> s"$namespace/$name"
  )

  private def storeRoute(id: String, metadata: Map[String, String]): NgRoute = {
    val route = NgRoute.empty.copy(id = id, name = id, metadata = metadata)
    route.save().futureValue mustBe true
    route
  }

  private def route(id: String): Option[NgRoute]         = env.datastores.routeDataStore.findById(id).futureValue
  private def holderOf(id: String): Option[String]       = route(id).flatMap(_.metadata.get("kubernetes-path"))
  private def domainsOf(id: String): Seq[String]         = route(id).toSeq.flatMap(_.frontend.domains.map(_.raw))
  private def dropRoutes(ids: String*): Unit             = env.datastores.routeDataStore.deleteByIds(ids).futureValue
  private def idOf(namespace: String, name: String)      = s"kubernetes-crd-import-$namespace-$name"

  private def certificate(id: String): Cert = {
    val generated = FakeKeyStore.createSelfSignedCertificate(s"$id.oto.tools", 1.day, None, None)
    Cert(generated.cert, generated.keyPair, None, client = false).copy(id = id)
  }

  private def certSecret(namespace: String, name: String, cert: Cert, createdAt: String): KubernetesCertSecret =
    KubernetesCertSecret(
      resource(namespace, name, Json.obj(), createdAt) ++ Json.obj(
        "type" -> "kubernetes.io/tls",
        "data" -> Json.obj("tls.crt" -> cert.chain.base64, "tls.key" -> cert.privateKey.base64)
      )
    )

  private def sync(config: KubernetesConfig = conf): KubernetesCRDsJob.SyncReport =
    KubernetesCRDsJob.syncCRDs(config, TypedMap.empty, jobRunning = true).futureValue.get

  private def scan(config: KubernetesConfig, namespaces: String*): (Int, JsValue) = {
    val ctx      = JobContext(
      snowflake = "scan",
      attrs = TypedMap.empty,
      globalConfig = Json.obj(),
      actorSystem = env.otoroshiActorSystem,
      scheduler = env.otoroshiActorSystem.scheduler
    )
    val response = new KubernetesNamespaceScanBackend().scan(config, ctx, namespaces).futureValue.toOption.get.response
    (response.status, response.body.runFold(ByteString.empty)(_ ++ _).futureValue.utf8String.parseJson)
  }

  "The namespaces of the kubernetes jobs" should {

    "be the ones of the list that have the labels" in {
      def namespace(name: String, labels: (String, String)*): JsObject =
        Json.obj("metadata" -> Json.obj("name" -> name, "uid" -> name, "labels" -> labels.toMap))
      resources.set(
        Map(
          "/api/v1/namespaces" -> items(
            namespace("apps", "otoroshi" -> "true"),
            namespace("shops", "otoroshi" -> "true", "env" -> "dev"),
            namespace("others", "env" -> "dev")
          )
        )
      )
      def names(namespaces: Seq[String], labels: Map[String, String], entities: Map[String, String] = Map.empty) =
        new KubernetesClient(conf.copy(namespaces = namespaces, namespacesLabels = labels, labels = entities), env)
          .fetchSyncedNamespaces()
          .futureValue
      val synced = Map("otoroshi" -> "true")
      names(Seq("*"), Map.empty) mustBe Seq("*")
      names(Seq("apps", "others"), Map.empty) mustBe Seq("apps", "others")
      names(Seq("*"), synced) mustBe Seq("apps", "shops")
      names(Seq("*"), synced ++ Map("env" -> "dev")) mustBe Seq("shops")
      names(Seq("apps", "others"), synced) mustBe Seq("apps")
      names(Seq("*"), Map("otoroshi" -> "false")) mustBe empty
      // the labels of the resources are not the ones of the namespaces
      names(Seq("*"), synced, Map("team" -> "orders")) mustBe Seq("apps", "shops")
      // the gateways select among all the namespaces
      new KubernetesClient(conf.copy(namespacesLabels = synced), env).fetchNamespaces().futureValue.map(_.name) mustBe
        Seq("apps", "shops", "others")
    }
  }

  "The scan of some namespaces" should {

    "only read, and delete in, the ones of the configuration" in {
      val limited = conf.copy(namespaces = Seq("apps", "shops"))
      storeRoute("apps-gone", fromKube("apps", "gone"))
      storeRoute("shops-route", fromKube("shops", "route"))
      storeRoute("by-hand", Map.empty)
      val policy  = UserRightsPolicy(
        email = "shops@oto.tools",
        name = "shops",
        description = "",
        metadata = fromKube("shops", "policy"),
        tags = Seq.empty,
        mode = UserRightsPolicyMode.Replace,
        rights = UserRights(Seq.empty),
        location = EntityLocation.default
      )
      env.datastores.userRightsPolicyDataStore.set(policy).futureValue mustBe true
      certificate("shops-cert").copy(entityMetadata = fromKube("shops", "tls", "kubernetes-certs")).save().futureValue
      certificate("apps-cert").copy(entityMetadata = fromKube("apps", "tls", "kubernetes-certs")).save().futureValue
      resources.set(
        Map(
          "/apis/proxy.otoroshi.io/v1/namespaces/apps/routes"        ->
            items(resource("apps", "orders", routeSpec("orders.oto.tools"))),
          "/apis/proxy.otoroshi.io/v1/namespaces/apps/apikeys"       -> items(
            resource("apps", "orders", Json.obj("clientId" -> "orders-id", "clientSecret" -> "the-orders-secret"))
          ),
          "/apis/proxy.otoroshi.io/v1/namespaces/kube-system/routes" ->
            items(resource("kube-system", "left-out", routeSpec("left-out.oto.tools")))
        )
      )

      calls.clear()
      val (refused, error) = scan(limited, "kube-system")
      refused mustBe 400
      error.select("error").asString must include("in the kubernetes configuration of otoroshi")
      calls.asScala.toSeq mustBe empty
      route("apps-gone") mustBe defined

      val (status, report) = scan(limited, "apps", "kube-system")
      status mustBe 200
      calls.asScala.filter(c => c.contains("/namespaces/kube-system/") && c.contains("proxy.otoroshi.io")) mustBe empty
      domainsOf(idOf("apps", "orders")) must contain("orders.oto.tools")
      route(idOf("kube-system", "left-out")) mustBe None
      // the entities of the scanned namespace follow their resources, the other ones stay
      route("apps-gone") mustBe None
      env.datastores.certificatesDataStore.findById("apps-cert").futureValue mustBe None
      route("shops-route") mustBe defined
      route("by-hand") mustBe defined
      env.datastores.userRightsPolicyDataStore.findById(policy.email).futureValue mustBe defined
      env.datastores.certificatesDataStore.findById("shops-cert").futureValue mustBe defined

      // the report names the entities, and nothing else
      report.select("ignored_namespaces").as[Seq[String]] mustBe Seq("kube-system")
      report.select("results").as[Seq[JsObject]].map(_.select("entity_name").asString).toSet mustBe
        Set("orders-id", idOf("apps", "orders"))
      Json.stringify(report) must not include "the-orders-secret"

      // all of them, for a scan of everything: the ones of the configuration
      calls.clear()
      scan(limited, "*")._2.select("ignored_namespaces").asOpt[JsValue] mustBe None
      calls.asScala.filter(_.endsWith("/routes")).toSet mustBe
        Set("apps", "shops").map(ns => s"/apis/proxy.otoroshi.io/v1/namespaces/$ns/routes")
      route("shops-route") mustBe None

      // the sync of the job deletes the entities of the namespaces that are not in the configuration anymore
      storeRoute("former", fromKube("former", "route"))
      sync(limited)
      route("former") mustBe None

      dropRoutes("by-hand", idOf("apps", "orders"))
      env.datastores.apiKeyDataStore.delete("orders-id").futureValue
      env.datastores.userRightsPolicyDataStore.delete(policy.email).futureValue
    }
  }

  "The id of an entity" should {

    val shared = "kubernetes-crd-import-team-prod-api"
    val path   = "/apis/proxy.otoroshi.io/v1/routes"

    def theirs(createdAt: String = "2026-02-01T00:00:00Z") =
      resource("team-prod", "api", routeSpec("theirs.oto.tools"), createdAt)
    def other(createdAt: String = "2026-03-01T00:00:00Z")  =
      resource("team", "prod-api", routeSpec("other.oto.tools"), createdAt)

    "belong to the resource its entity comes from" in {
      resources.set(Map(path -> items(theirs())))
      sync().successCount mustBe 1
      holderOf(shared) mustBe Some("team-prod/api")

      // whatever the other resource says of its age
      resources.set(Map(path -> items(other("2025-01-01T00:00:00Z"), theirs())))
      val report = sync()
      report.successCount mustBe 0
      report.failureCount mustBe 1
      report.entityResults.map(r => (r.entityName, r.status)) mustBe Seq(shared -> KubernetesCRDsJob.SyncStatus.Failed)
      report.entityResults.flatMap(_.errorMessage).mkString must include("team/prod-api is not synced")
      holderOf(shared) mustBe Some("team-prod/api")
      domainsOf(shared) must contain("theirs.oto.tools")
      domainsOf(shared) must not contain "other.oto.tools"

      // once the resource is gone, its entity goes, and its id is free
      resources.set(Map(path -> items(other())))
      sync()
      route(shared) mustBe None
      sync().successCount mustBe 1
      holderOf(shared) mustBe Some("team/prod-api")
      dropRoutes(shared)
    }

    "belong to the oldest resource when there is no entity" in {
      resources.set(Map(path -> items(other(), theirs())))
      val report = sync()
      (report.successCount, report.failureCount) mustBe (1, 1)
      holderOf(shared) mustBe Some("team-prod/api")
      dropRoutes(shared)
    }

    "be the one of an annotation, unless it belongs to another resource" in {
      def annotated(id: String) =
        resource("team", "annotated", routeSpec("annotated.oto.tools"), annotations = Map("otoroshi.io/id" -> id))
      resources.set(Map(path -> items(theirs())))
      sync()
      resources.set(Map(path -> items(theirs(), annotated(shared))))
      sync().failureCount mustBe 1
      holderOf(shared) mustBe Some("team-prod/api")
      // a route made by hand is taken over from the namespaces that can do it
      storeRoute("made-by-hand", Map.empty)
      resources.set(Map(path -> items(theirs(), annotated("made-by-hand"))))
      sync().failureCount mustBe 1
      holderOf("made-by-hand") mustBe None
      sync(conf.copy(crdsAdoptionNamespaces = Seq("team"))).successCount mustBe 1
      holderOf("made-by-hand") mustBe Some("team/annotated")
      dropRoutes(shared, "made-by-hand")
    }

    "be kept by the certificate of the first secret" in {
      val certId = "kubernetes-certs-import-team-prod-tls"
      val first  = certSecret("team-prod", "tls", certificate("first"), "2026-02-01T00:00:00Z")
      val second = certSecret("team", "prod-tls", certificate("second"), "2026-03-01T00:00:00Z")
      def stored = env.datastores.certificatesDataStore.findById(certId).futureValue
      KubernetesCertSyncJob.importCerts(Seq(second, first)).futureValue
      stored.flatMap(_.entityMetadata.get("kubernetes-path")) mustBe Some("team-prod/tls")
      val chain  = stored.get.chain
      KubernetesCertSyncJob.importCerts(Seq(second)).futureValue
      stored.map(_.chain) mustBe Some(chain)
      // the secret is renewed
      KubernetesCertSyncJob
        .importCerts(Seq(certSecret("team-prod", "tls", certificate("renewed"), "2026-02-01T00:00:00Z")))
        .futureValue
      stored.map(_.chain) must not be Some(chain)
      KubernetesCertSyncJob.deleteOutOfSyncCerts(Seq(second)).futureValue
      stored mustBe None
    }

    "be kept by the first route of the gateway api" in {
      def generated(namespace: String, name: String) = NgRoute.empty.copy(
        id = "kubernetes-gateway-api-team-prod-api-rule-0-match-0",
        metadata = fromKube(namespace, name, "kubernetes-gateway-api")
      )
      def http(raw: JsObject)                        = KubernetesHTTPRoute(raw)
      val (first, second)                            = (generated("team-prod", "api"), generated("team", "prod-api"))
      val both                                       = Seq(second, first)
      KubernetesGatewayApiJob.keepOwnRoutes(both, Seq.empty, Seq(http(other()), http(theirs()))) mustBe Seq(first)
      KubernetesGatewayApiJob.keepOwnRoutes(both, Seq(second), Seq(http(other()), http(theirs()))) mustBe Seq(second)
      KubernetesGatewayApiJob.keepOwnRoutes(Seq(second), Seq(first), Seq(http(other()))) mustBe empty
    }

    "be kept by the route of the first ingress" in {
      def ingress(namespace: String, name: String, createdAt: String, annotations: Map[String, String] = Map.empty) =
        resource(
          namespace,
          name,
          Json.obj(
            "rules" -> Json.arr(
              Json.obj(
                "host" -> "shop.oto.tools",
                "http" -> Json.obj(
                  "paths" -> Json.arr(
                    Json.obj("path" -> "/", "backend" -> Json.obj("serviceName" -> "shop", "servicePort" -> 80))
                  )
                )
              )
            )
          ),
          createdAt,
          annotations ++ Map("kubernetes.io/ingress.class" -> "otoroshi")
        ) ++ Json.obj("status" -> Json.obj("loadBalancer" -> Json.obj("ingress" -> Json.arr())))
      def service(namespace: String)                                                                                =
        resource(
          namespace,
          "shop",
          Json.obj(
            "type"      -> "ClusterIP",
            "clusterIP" -> "10.0.0.1",
            "ports"     -> Json.arr(Json.obj("name" -> "http", "port" -> 80))
          )
        )
      def syncIngresses(ingresses: JsObject*): Unit                                                                 = {
        resources.set(
          Map(
            "/apis/networking.k8s.io/v1beta1/ingresses"    -> items(ingresses*),
            "/api/v1/namespaces/team/services/shop"        -> service("team"),
            "/api/v1/namespaces/team-prod/services/shop"   -> service("team-prod")
          )
        )
        KubernetesIngressSyncJob.syncIngresses(conf, TypedMap.empty).futureValue
      }
      def fromIngresses: Map[String, String]                                                                        =
        env.datastores.routeDataStore
          .findAll(force = true)
          .futureValue
          .filter(_.metadata.get("otoroshi-provider").contains("kubernetes-ingress"))
          .map(r => (r.id, r.metadata("kubernetes-path")))
          .toMap
      val id                                                                                                        =
        "kubernetes-service-team-prod-api-shop-oto-tools"
      val first                                                                                                     =
        ingress("team-prod", "api", "2026-02-01T00:00:00Z")
      val second                                                                                                    =
        ingress("team", "prod-api", "2026-03-01T00:00:00Z")

      syncIngresses(second, first)
      fromIngresses.values.toSeq mustBe Seq("team-prod/api")
      val generatedId = fromIngresses.keys.head
      syncIngresses(second)
      fromIngresses mustBe empty
      syncIngresses(second)
      fromIngresses mustBe Map(generatedId -> "team/prod-api")

      // an annotation gives an id, but not the one of a route of something else, nor the metadata of the sync
      storeRoute("made-by-hand", Map.empty)
      def raw(route: JsObject) = Map("ingress.otoroshi.io/raw" -> Json.stringify(route))
      def custom(id: String)   = ingress(
        "team",
        "custom",
        "2026-04-01T00:00:00Z",
        raw(Json.obj("id" -> id, "metadata" -> Json.obj("team" -> "shop", "kubernetes-path" -> "team/prod-api")))
      )
      syncIngresses(second, custom(generatedId))
      fromIngresses mustBe Map(generatedId -> "team/prod-api")
      syncIngresses(second, custom("made-by-hand"))
      route("made-by-hand").map(_.metadata) mustBe Some(Map.empty)
      syncIngresses(second, custom("my-route"))
      fromIngresses mustBe Map(generatedId -> "team/prod-api", "my-route" -> "team/custom")
      route("my-route").flatMap(_.metadata.get("team")) mustBe Some("shop")
      syncIngresses(second, custom("my-route"))
      fromIngresses mustBe Map(generatedId -> "team/prod-api", "my-route" -> "team/custom")
      syncIngresses()
      fromIngresses mustBe empty
      dropRoutes("made-by-hand")
    }
  }

  "An entity" should {
    "not show its secrets when it is printed" in {
      val apikey = ApiKey("the-id", "the-secret", "the name", authorizedEntities = Seq.empty)
      s"$apikey" mustBe "ApiKey(the-id, the name)"
      val cert   = certificate("printed")
      s"$cert" must not include cert.privateKey
      val admin  = env.datastores.simpleAdminDataStore.template(env).copy(username = "admin@oto.tools", password = "the-hash")
      s"$admin" must not include "the-hash"
    }
  }
}
