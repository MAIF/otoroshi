package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.mindrot.jbcrypt.BCrypt
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.plugins.jobs.kubernetes.*
import otoroshi.ssl.{Cert, FakeKeyStore}
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.{Configuration, Logger}

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// what the kubernetes jobs write from the resources, and in the secrets. the api server is a fake one
class KubernetesSyncSpec(name: String, configurationSpec: => Configuration) extends OtoroshiSpec {

  override def getTestConfiguration(configuration: Configuration) =
    Configuration.from(Map.empty[String, Any]).withFallback(configurationSpec).withFallback(configuration)

  startOtoroshi()

  implicit lazy val env: Env = otoroshiComponents.env

  private val calls     = new ConcurrentLinkedQueue[(String, String)]()
  private val resources = new AtomicReference[Map[String, JsValue]](Map.empty)

  // answers the resources by path, and keeps the calls it gets
  private val apiServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        val path  = exchange.getRequestURI.getPath
        calls.add((exchange.getRequestMethod, path))
        exchange.getRequestBody.readAllBytes()
        val found = resources.get().get(path)
        val body  = Json.stringify(found.getOrElse(Json.obj())).getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(if (found.isDefined || exchange.getRequestMethod != "GET") 200 else 404, body.length)
        exchange.getResponseBody.write(body)
        exchange.close()
      }
    )
    server.start()
    server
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
        namespaces = Seq("*")
      )
  }

  private lazy val support = new ClientSupport(new KubernetesClient(conf, env), Logger("kubernetes-sync-spec"))

  private val emptyKube = KubernetesResourcesContext(
    Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty,
    Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Map.empty
  )
  private val emptyOto  = OtoroshiResourcesContext(
    Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty,
    Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Map.empty
  )

  private def resource(kind: String, name: String, spec: JsObject, annotations: JsObject = Json.obj()): JsObject =
    Json.obj(
      "apiVersion" -> "proxy.otoroshi.io/v1",
      "kind"       -> kind,
      "metadata"   -> Json.obj("name" -> name, "namespace" -> "apps", "uid" -> s"uid-$name", "annotations" -> annotations),
      "spec"       -> spec
    )

  private def secret(name: String, typ: String, data: JsObject, annotations: JsObject = Json.obj()): JsObject =
    resource("Secret", name, Json.obj(), annotations) ++ Json.obj("type" -> typ, "data" -> data)

  s"[$name] An apikey resource with a secret name" should {

    val apikeysPath = "/apis/proxy.otoroshi.io/v1/apikeys"
    val kubeSecret  = KubernetesSecret(
      secret(
        "orders-secret",
        "otoroshi.io/apikey-secret",
        Json.obj("clientId" -> "orders-id".base64, "clientSecret" -> "orders-secret-value".base64)
      )
    )

    def stored(clientId: String, clientSecret: String): ApiKey = ApiKey(
      clientId = clientId,
      clientSecret = clientSecret,
      clientName = "orders",
      authorizedEntities = Seq.empty,
      metadata = Map(
        "otoroshi-provider"    -> "kubernetes-crds",
        "kubernetes-namespace" -> "apps",
        "kubernetes-path"      -> "apps/orders"
      )
    )

    def fetch(secrets: Seq[KubernetesSecret], apikeys: Seq[ApiKey], exportSecret: Boolean = false): Seq[OtoResHolder[ApiKey]] = {
      val spec = Json.obj(
        "clientName"         -> "orders",
        "authorizedEntities" -> Json.arr("group_default"),
        "secretName"         -> "orders-secret",
        "exportSecret"       -> exportSecret
      )
      resources.set(Map(apikeysPath -> Json.obj("items" -> Json.arr(resource("ApiKey", "orders", spec)))))
      support.crdsFetchApiKeys(secrets, apikeys, (_, _, _) => (), conf).futureValue
    }

    def credentials(apikeys: Seq[OtoResHolder[ApiKey]]): Seq[(String, String)] =
      apikeys.map(a => (a.typed.clientId, a.typed.clientSecret))

    "not be synced until this secret exists" in {
      fetch(Seq.empty, Seq.empty) mustBe empty
      val withoutCredentials = KubernetesSecret(secret("orders-secret", "otoroshi.io/apikey-secret", Json.obj()))
      fetch(Seq(withoutCredentials), Seq.empty) mustBe empty
      credentials(fetch(Seq(kubeSecret), Seq.empty)) mustBe Seq("orders-id" -> "orders-secret-value")
    }

    "keep its credentials once it is synced" in {
      credentials(fetch(Seq.empty, Seq(stored("orders-id", "the-stored-one")))) mustBe Seq("orders-id" -> "the-stored-one")
    }

    "get credentials of its own when it exports them" in {
      val exported = credentials(fetch(Seq.empty, Seq.empty, exportSecret = true))
      exported.size mustBe 1
      exported.head._2.length must be >= 128
    }

    "leave the credentials a previous version gave it without its secret" in {
      val old    = stored("old-id", ClientSupport.missingApikeySecret)
      fetch(Seq.empty, Seq(old)) mustBe empty
      val synced = fetch(Seq(kubeSecret), Seq(old))
      credentials(synced) mustBe Seq("orders-id" -> "orders-secret-value")

      val current = stored("orders-id", "orders-secret-value")
      Seq(old, current).foreach(_.save().futureValue)
      KubernetesCRDsJob
        .deleteOutDatedEntities(
          conf,
          TypedMap.empty,
          CRDContext(emptyKube.copy(apiKeys = synced), emptyOto.copy(apiKeys = Seq(old, current)))
        )
        .futureValue
      env.datastores.apiKeyDataStore.findById("old-id").futureValue mustBe None
      env.datastores.apiKeyDataStore.findById("orders-id").futureValue mustBe defined
      current.delete().futureValue
    }
  }

  s"[$name] An admin resource" should {

    val username = "kube-admin@oto.tools"

    def admin(password: String): OtoResHolder[SimpleOtoroshiAdmin] = {
      val spec = Json.obj(
        "username"  -> username,
        "password"  -> password,
        "label"     -> "kube admin",
        "createdAt" -> 0,
        "metadata"  -> Json.obj("otoroshi-provider" -> "kubernetes-crds", "kubernetes-path" -> "apps/kube-admin")
      )
      OtoResHolder(resource("Admin", "kube-admin", spec), SimpleOtoroshiAdmin.reads(spec).get)
    }

    def sync(password: String, stored: Seq[SimpleOtoroshiAdmin]): KubernetesCRDsJob.SyncReport =
      KubernetesCRDsJob
        .importCRDEntities(
          conf,
          TypedMap.empty,
          support,
          CRDContext(emptyKube.copy(simpleAdmins = Seq(admin(password))), emptyOto.copy(simpleAdmins = stored))
        )
        .futureValue

    def stored(): Option[SimpleOtoroshiAdmin] =
      env.datastores.simpleAdminDataStore.findAll().futureValue.find(_.username == username)

    "be saved with the hash of its password" in {
      sync("a password", Seq.empty).successCount mustBe 1
      val hash = stored().get.password
      hash must not be "a password"
      BCrypt.checkpw("a password", hash) mustBe true
    }

    "not be saved again while its password is the same" in {
      val before = stored().get
      sync("a password", Seq(before)).totalEntities mustBe 0
      sync("another password", Seq(before)).successCount mustBe 1
      BCrypt.checkpw("another password", stored().get.password) mustBe true
    }

    "be saved as it is with a hash" in {
      val hash = BCrypt.hashpw("a third one", BCrypt.gensalt())
      sync(hash, stored().toSeq).successCount mustBe 1
      stored().get.password mustBe hash
    }

    "not be saved without a password" in {
      val before = stored().get.password
      val report = sync(" ", stored().toSeq)
      report.successCount mustBe 0
      report.failureCount mustBe 1
      stored().get.password mustBe before
      env.datastores.simpleAdminDataStore.deleteUser(username).futureValue
    }
  }

  s"[$name] The export of a certificate" should {

    val secretsPath = "/api/v1/namespaces/apps/secrets"

    def cert(id: String): Cert = {
      val generated = FakeKeyStore.createSelfSignedCertificate(s"$id.oto.tools", 1.day, None, None)
      Cert(generated.cert, generated.keyPair, None, client = false).copy(id = id)
    }

    lazy val first  = cert("first")
    lazy val second = cert("second")

    def exported(id: String, kind: String = "crd/cert"): JsObject =
      Json.obj("otoroshi.io/kind" -> kind, "otoroshi.io/id" -> id)

    // the writes made on the api server by an export of both certificates, when the secret of the first one exists
    def writesOf(existing: JsObject): Seq[(String, String)] = {
      resources.set(Map(s"$secretsPath/first-secret" -> existing))
      calls.clear()
      KubernetesCRDsJob
        .exportCerts(
          conf,
          TypedMap.empty,
          support,
          CRDContext(emptyKube, emptyOto.copy(certificates = Seq(first, second))),
          Seq(("apps", "first-secret", first), ("apps", "second-secret", second)),
          new AtomicReference(Seq.empty)
        )
        .futureValue
      calls.asScala.toSeq.filterNot(_._1 == "GET")
    }

    val created = "POST" -> secretsPath
    val updated = "PUT"  -> s"$secretsPath/first-secret"
    val data    = Json.obj("tls.crt" -> "old".base64, "tls.key" -> "old".base64)

    "update the secret it made" in {
      writesOf(secret("first-secret", "kubernetes.io/tls", data, exported("first"))) mustBe Seq(updated, created)
      // the certificate had another id then
      writesOf(secret("first-secret", "kubernetes.io/tls", data, exported("former"))) mustBe Seq(updated, created)
      // without what the export writes in it
      writesOf(secret("first-secret", "kubernetes.io/tls", Json.obj(), exported("first"))) mustBe Seq(updated, created)
    }

    "leave the other secrets as they are, and go on with the next certificate" in {
      writesOf(secret("first-secret", "Opaque", Json.obj("password" -> "value".base64))) mustBe Seq(created)
      writesOf(secret("first-secret", "kubernetes.io/tls", data)) mustBe Seq(created)
      writesOf(secret("first-secret", "kubernetes.io/tls", data, exported("second"))) mustBe Seq(created)
      writesOf(secret("first-secret", "otoroshi.io/apikey-secret", data, exported("first", "crd/apikey"))) mustBe Seq(created)
    }
  }

  s"[$name] The metadata of a route of the gateway api" should {

    "be completed by its annotation, without the ones the sync writes" in {
      val gateway  = KubernetesGateway(
        resource(
          "Gateway",
          "gateway",
          Json.obj(
            "gatewayClassName" -> "otoroshi",
            "listeners"        -> Json.arr(Json.obj("name" -> "http", "protocol" -> "HTTP", "port" -> 80))
          )
        )
      )
      val metadata = Json.obj(
        "team"                 -> "orders",
        "otoroshi-provider"    -> "another",
        "kubernetes-name"      -> "another",
        "kubernetes-namespace" -> "another",
        "kubernetes-path"      -> "another/another",
        "kubernetes-uid"       -> "another",
        "gateway-api-kind"     -> "another"
      )
      val spec     = Json.obj(
        "parentRefs" -> Json.arr(Json.obj("name" -> "gateway")),
        "hostnames"  -> Json.arr("orders.oto.tools"),
        "rules"      -> Json.arr(Json.obj())
      )
      val raw      = resource(
        "HTTPRoute",
        "orders",
        spec,
        Json.obj("proxy.otoroshi.io/route-metadata" -> Json.stringify(metadata))
      )
      val http     = GatewayApiConverter
        .httpRouteToNgRoutes(
          KubernetesHTTPRoute(raw), Seq(gateway), Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Map.empty,
          Seq.empty, Seq.empty, conf
        )
        .routes
      val grpc     = GatewayApiConverter
        .grpcRouteToNgRoutes(
          KubernetesGRPCRoute(raw), Seq(gateway), Seq.empty, Seq.empty, Seq.empty, Seq.empty, Seq.empty, Map.empty,
          Seq.empty, Seq.empty, conf
        )
        .routes
      def expected(kind: String) = Map(
        "team"                 -> "orders",
        "otoroshi-provider"    -> "kubernetes-gateway-api",
        "kubernetes-name"      -> "orders",
        "kubernetes-namespace" -> "apps",
        "kubernetes-path"      -> "apps/orders",
        "kubernetes-uid"       -> "uid-orders",
        "gateway-api-kind"     -> kind
      )
      http.map(_.metadata) mustBe Seq(expected("HTTPRoute"))
      grpc.map(_.metadata) mustBe Seq(expected("GRPCRoute"))
    }
  }

  s"[$name] shutdown" should {
    "stop everything" in {
      apiServer.stop(0)
      stopAll()
    }
  }
}
