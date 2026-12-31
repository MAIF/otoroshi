package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.plugins.jobs.kubernetes.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

// what the crds can use besides what they made: the existing entities, and the secrets of the other namespaces. The api
// server is a fake one, its address is always given: the default one is the current cluster of the machine
// sbt "testOnly functional.KubernetesAdoptionSpec"
class KubernetesAdoptionSpec extends PluginsTestSpecBase {

  // the writes on the secrets: method, path, body
  private val writes    = new ConcurrentLinkedQueue[(String, String, JsValue)]()
  private val calls     = new ConcurrentLinkedQueue[String]()
  private val resources = new AtomicReference[Map[String, JsValue]](Map.empty)

  private val apiServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        val path   = exchange.getRequestURI.getRawPath
        val method = exchange.getRequestMethod
        val in     = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        calls.add(path)
        if (method != "GET") writes.add((method, path, if (in.isEmpty) JsNull else Json.parse(in)))
        val found  = if (method == "GET") resources.get().get(path) else Some(if (in.isEmpty) Json.obj() else Json.parse(in))
        val body   = Json.stringify(found.getOrElse(Json.obj())).getBytes(StandardCharsets.UTF_8)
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

  private def config(settings: JsObject = Json.obj()): KubernetesConfig = {
    val endpoint = s"http://127.0.0.1:${apiServer.getAddress.getPort}"
    KubernetesConfig
      .theConfig(settings ++ Json.obj("endpoint" -> endpoint, "token" -> "token", "otoroshiNamespace" -> "gateway"))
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
        restartDependantDeployments = false,
        useProxyState = false
      )
  }

  private def resource(
      namespace: String,
      name: String,
      spec: JsObject,
      annotations: Map[String, String] = Map.empty,
      createdAt: String = "2026-01-01T00:00:00Z"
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

  private def withId(id: String) = Map("otoroshi.io/id" -> id)

  private def serveSecrets(values: JsObject*): Unit = {
    val each = values.map(s =>
      s"/api/v1/namespaces/${s.at("metadata.namespace").asString}/secrets/${s.at("metadata.name").asString}" -> s
    )
    resources.updateAndGet(_ ++ each + ("/api/v1/secrets" -> Json.obj("items" -> JsArray(values))))
  }

  // the resources of one kind, and nothing else
  private def serve(kind: String, values: JsObject*): Unit =
    resources.set(Map(s"/apis/proxy.otoroshi.io/v1/$kind" -> Json.obj("items" -> JsArray(values))))

  private def sync(conf: KubernetesConfig = config()): KubernetesCRDsJob.SyncReport = {
    writes.clear()
    calls.clear()
    KubernetesCRDsJob.syncCRDs(conf, TypedMap.empty, jobRunning = true).futureValue.get
  }

  private def written: Seq[(String, String)] =
    writes.asScala.toSeq.collect { case (method, path, _) if path.contains("/secrets") => (method, path) }

  "An entity that does not come from a resource" should {

    def route(id: String): Option[NgRoute]   = env.datastores.routeDataStore.findById(id).futureValue
    def domainsOf(id: String): Seq[String]   = route(id).toSeq.flatMap(_.frontend.domains.map(_.raw))
    def madeByHand(id: String): Unit         =
      NgRoute.empty.copy(id = id, name = "made by hand").save().futureValue mustBe true
    def routeSpec(domain: String): JsObject  = Json.obj(
      "frontend" -> Json.obj("domains" -> Json.arr(domain)),
      "backend"  -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "127.0.0.1", "port" -> 8080)))
    )

    "stay as it is when a resource has its id" in {
      madeByHand("by-hand")
      val before = route("by-hand").get.json
      serve("routes", resource("apps", "shop", routeSpec("shop.oto.tools"), withId("by-hand")))
      val report = sync()
      (report.successCount, report.failureCount) mustBe (0, 1)
      report.entityResults.flatMap(_.errorMessage).mkString must (include("apps/shop") and include("crdsAdoptionNamespaces"))
      route("by-hand").get.json mustBe before
      // without the resource too
      serve("routes")
      sync()
      route("by-hand").get.json mustBe before
    }

    "be taken over from the namespaces that can do it" in {
      serve("routes", resource("apps", "shop", routeSpec("shop.oto.tools"), withId("by-hand")))
      sync(config(Json.obj("crdsAdoptionNamespaces" -> Json.arr("shops", "app*")))).successCount mustBe 1
      domainsOf("by-hand") must contain("shop.oto.tools")
      // it is the entity of the resource from now on, whatever the setting is
      serve("routes", resource("apps", "shop", routeSpec("shop2.oto.tools"), withId("by-hand")))
      sync().successCount mustBe 1
      domainsOf("by-hand") must contain("shop2.oto.tools")
      serve("routes")
      sync()
      route("by-hand") mustBe None
    }

    "be taken over from the namespace of otoroshi, also when an older resource has its id" in {
      madeByHand("by-hand")
      serve(
        "routes",
        resource("apps", "shop", routeSpec("apps.oto.tools"), withId("by-hand"), "2020-01-01T00:00:00Z"),
        resource("gateway", "shop", routeSpec("gateway.oto.tools"), withId("by-hand"))
      )
      val report = sync()
      (report.successCount, report.failureCount) mustBe (1, 1)
      domainsOf("by-hand") must contain("gateway.oto.tools")
      domainsOf("by-hand") must not contain "apps.oto.tools"
      serve("routes")
      sync()
    }

    "stay as it is when its id is not the one of an annotation" in {
      val policy = UserRightsPolicy(
        email = "by-hand@oto.tools",
        name = "by hand",
        description = "by hand",
        metadata = Map.empty,
        tags = Seq.empty,
        mode = UserRightsPolicyMode.Replace,
        rights = UserRights(Seq.empty),
        location = EntityLocation.default
      )
      env.datastores.userRightsPolicyDataStore.set(policy).futureValue mustBe true
      serve("user-rights-policies", resource("apps", "policy", Json.obj("email" -> policy.email, "description" -> "changed")))
      // these policies can be read from the namespace of otoroshi only
      sync(config(Json.obj("crdsKinds" -> Json.obj("include" -> Json.arr("*"))))).successCount mustBe 0
      env.datastores.userRightsPolicyDataStore.findById(policy.email).futureValue.map(_.description) mustBe Some("by hand")
      env.datastores.userRightsPolicyDataStore.delete(policy.email).futureValue
    }
  }

  private def apikey(clientId: String): Option[ApiKey] = env.datastores.apiKeyDataStore.findById(clientId).futureValue

  private def storeApikey(clientId: String, clientSecret: String, metadata: Map[String, String] = Map.empty): Unit =
    ApiKey(
      clientId = clientId,
      clientSecret = clientSecret,
      clientName = "stored",
      authorizedEntities = Seq.empty,
      metadata = metadata
    ).save().futureValue mustBe true

  "An existing apikey" should {

    "not be the one of a resource that knows its client id" in {
      storeApikey("stored-id", "stored-secret")
      serve(
        "apikeys",
        resource("apps", "key", Json.obj("clientId" -> "stored-id", "clientSecret" -> "other", "clientName" -> "changed"))
      )
      sync().failureCount mustBe 1
      apikey("stored-id").map(k => (k.clientSecret, k.clientName)) mustBe Some(("stored-secret", "stored"))
      // nor give something of its own to another one
      serve("apikeys", resource("apps", "key", Json.obj("clientId" -> "another-id"), withId("stored-id")))
      sync()
      apikey("another-id").map(_.clientSecret) must not be Some("stored-secret")
      serve("apikeys")
      sync()
      apikey("stored-id") mustBe defined
      apikey("stored-id").get.delete().futureValue
    }

    "still be the one of a resource that has its daikoku token" in {
      storeApikey("daikoku-id", "daikoku-secret", Map("daikoku_integration_token" -> "the-token"))
      serve("apikeys", resource("apps", "key", Json.obj("daikokuToken" -> "the-token", "clientName" -> "from kube")))
      sync().successCount mustBe 1
      apikey("daikoku-id").map(k => (k.clientSecret, k.clientName)) mustBe Some(("daikoku-secret", "from kube"))
      serve("apikeys")
      sync()
      apikey("daikoku-id") mustBe None
    }
  }

  "The secret of an apikey resource" should {

    val allowed = "otoroshi.io/allowed-namespaces"

    def secret(namespace: String, data: JsObject, annotations: Map[String, String] = Map.empty): JsObject =
      resource(namespace, "key", Json.obj(), annotations) ++ Json.obj("type" -> "otoroshi.io/apikey-secret", "data" -> data)
    val credentials = Json.obj("clientId" -> "shops-id".base64, "clientSecret" -> "shops-secret".base64)

    def key(secretName: String, exportSecret: Boolean = false): JsObject = resource(
      "apps",
      "key",
      Json.obj("clientName" -> "apps", "secretName" -> secretName, "exportSecret" -> exportSecret)
    )

    "be one of its namespace" in {
      serve("apikeys", key("shops/key"))
      serveSecrets(secret("shops", credentials))
      sync().successCount mustBe 0
      apikey("shops-id") mustBe None

      serveSecrets(secret("shops", credentials, Map(allowed -> "others, other-*")))
      sync().successCount mustBe 0

      serve("apikeys", key("apps/key"))
      serveSecrets(secret("apps", credentials))
      sync().successCount mustBe 1
      apikey("shops-id").map(_.clientSecret) mustBe Some("shops-secret")
      apikey("shops-id").get.delete().futureValue
    }

    "be one of another namespace when this secret says so" in {
      serve("apikeys", key("shops/key"))
      serveSecrets(secret("shops", credentials, Map(allowed -> "others, app*")))
      sync().successCount mustBe 1
      apikey("shops-id").map(_.clientSecret) mustBe Some("shops-secret")

      // an apikey that is already there keeps its credentials
      serveSecrets(secret("shops", credentials))
      sync()
      apikey("shops-id").map(_.clientSecret) mustBe Some("shops-secret")
      apikey("shops-id").get.delete().futureValue
    }

    "only be written in another namespace when this secret says so" in {
      def exported: Seq[(String, String)] = written.filterNot(_._1 == "DELETE")

      serve("apikeys", key("shops/key", exportSecret = true))
      sync().successCount mustBe 0
      written mustBe empty

      serveSecrets(secret("shops", credentials))
      sync()
      written mustBe empty

      serveSecrets(secret("shops", Json.obj(), Map(allowed -> "apps")))
      sync().successCount mustBe 1
      written mustBe Seq("PUT" -> "/api/v1/namespaces/shops/secrets/key")
      val body   = writes.asScala.head._3
      val stored = apikey(body.at("data.clientId").asString.fromBase64).get
      body.at("data.clientSecret").asString.fromBase64 mustBe stored.clientSecret
      // it is still allowed at the next sync
      body.select("metadata").select("annotations").as[Map[String, String]].get(allowed) mustBe Some("apps")

      // the secret of an apikey that is already there is left as it is
      serveSecrets(secret("shops", credentials, Map("otoroshi.io/id" -> stored.clientId, "otoroshi.io/kind" -> "crd/apikey")))
      sync()
      written mustBe empty
      apikey(stored.clientId).map(_.clientSecret) mustBe Some(stored.clientSecret)

      // the ones of its namespace are written as before
      serve("apikeys", key("key", exportSecret = true))
      sync()
      exported mustBe Seq("POST" -> "/api/v1/namespaces/apps/secrets")
      stored.delete().futureValue
    }

    "have the name of a secret" in {
      Seq("../../shops/secrets/key", "shops/../key", "shops/key?a=b", "../key").foreach { name =>
        serve("apikeys", key(name, exportSecret = true))
        withClue(s"$name: ") {
          sync().successCount mustBe 0
          written mustBe empty
          calls.asScala.filter(c => c.contains("..") || c.endsWith("/key")) mustBe empty
        }
      }
    }
  }

  "The certificate of a resource" should {

    def cert(namespace: String, secretName: String = "tls"): JsObject = resource(
      namespace,
      "cert",
      Json.obj(
        "exportSecret" -> true,
        "secretName"   -> secretName,
        "csr"          -> Json.obj(
          "hosts"    -> Json.arr("shared.oto.tools"),
          "key"      -> Json.obj("algo" -> "rsa", "size" -> 2048),
          "subject"  -> "CN=shared.oto.tools",
          "duration" -> 86400000L
        )
      )
    )
    def privateKeyOf(namespace: String): Option[String] =
      env.datastores.certificatesDataStore.findById(s"kubernetes-crd-import-$namespace-cert").futureValue.map(_.privateKey)

    "not be the one of another resource with the same csr" in {
      serve("certificates", cert("shops"))
      sync().successCount mustBe 1
      val first = privateKeyOf("shops")
      first mustBe defined

      serve("certificates", cert("shops"), cert("apps"))
      sync()
      privateKeyOf("shops") mustBe first
      val second = privateKeyOf("apps")
      second mustBe defined
      second must not be first

      // both are stable
      sync().totalEntities mustBe 0
      privateKeyOf("apps") mustBe second
    }

    "be exported to a secret that has the name of a secret" in {
      serve("certificates", cert("apps", "../../shops/secrets/tls"))
      sync()
      written mustBe empty
      calls.asScala.filter(_.contains("..")) mustBe empty
      serve("certificates")
      sync()
    }
  }
}
