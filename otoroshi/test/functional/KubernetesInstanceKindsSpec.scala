package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import otoroshi.models.*
import otoroshi.plugins.jobs.kubernetes.*
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

// the namespaces the kinds of entities that rule the whole instance are read from. The api server is a fake one, its
// address is always given: the default one is the current cluster of the machine
// sbt "testOnly functional.KubernetesInstanceKindsSpec"
class KubernetesInstanceKindsSpec extends PluginsTestSpecBase {

  private val resources = new AtomicReference[Map[String, JsValue]](Map.empty)

  private val apiServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        exchange.getRequestBody.readAllBytes()
        val found = resources.get().get(exchange.getRequestURI.getPath)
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

  // the configuration of a job, as it is written by the user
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
        namespacesLabels = Map.empty,
        labels = Map.empty,
        useProxyState = false
      )
  }

  private val everything = Json.obj("crdsKinds" -> Json.obj("include" -> Json.arr("*")))

  private def resource(namespace: String, name: String, spec: JsObject): JsObject = Json.obj(
    "metadata" -> Json.obj(
      "name"              -> name,
      "namespace"         -> namespace,
      "uid"               -> s"uid-$namespace/$name",
      "creationTimestamp" -> "2026-01-01T00:00:00Z"
    ),
    "spec"     -> spec
  )

  // what the api server answers for all the namespaces, and for each of them
  private def serve(kind: String, values: JsObject*): Unit = {
    def items(some: Seq[JsObject]) = Json.obj("items" -> JsArray(some))
    val byNamespace = values.groupBy(_.at("metadata.namespace").asString).map { case (namespace, some) =>
      (s"/apis/proxy.otoroshi.io/v1/namespaces/$namespace/$kind", items(some))
    }
    resources.set(byNamespace + (s"/apis/proxy.otoroshi.io/v1/$kind" -> items(values)))
  }

  private def fetch(kind: String, conf: KubernetesConfig): Set[String] =
    new KubernetesClient(conf, env)
      .fetchOtoroshiResources[JsValue](kind, Reads.JsValueReads)
      .futureValue
      .map(_.namespace)
      .toSet

  private def sync(conf: KubernetesConfig): KubernetesCRDsJob.SyncReport =
    KubernetesCRDsJob.syncCRDs(conf, TypedMap.empty, jobRunning = true).futureValue.get

  private def organization(namespace: String, description: String): JsObject =
    resource(namespace, "shops", Json.obj("name" -> "shops", "description" -> description))

  private def descriptionOf(id: String): Option[String] =
    env.datastores.tenantDataStore.findById(id).futureValue.map(_.description)

  "The kinds of entities that rule the whole instance" should {

    val kinds = Seq(
      "global-configs",
      "simple-admin-users",
      "admins",
      "user-rights-policies",
      "organizations",
      "teams",
      "scripts",
      "data-exporters",
      "workflows",
      "remote-catalogs",
      "plugins"
    )

    "only be read from the namespace of otoroshi by default" in {
      val namespaces = Seq("apps", "gateway")
      (kinds ++ Seq("routes", "apikeys", "certificates", "wasm-plugins")).foreach { kind =>
        serve(kind, namespaces.map(ns => resource(ns, "one", Json.obj()))*)
        val expected = if (kinds.contains(kind)) Set("gateway") else namespaces.toSet
        withClue(s"$kind: ") {
          fetch(kind, config()) mustBe expected
          // the namespaces are listed one by one
          fetch(kind, config().copy(namespaces = namespaces)) mustBe expected
          fetch(kind, config().copy(namespaces = Seq("apps"))) mustBe (expected - "gateway")
        }
      }
    }

    "be read from every namespace when crdsKinds says so" in {
      kinds.foreach { kind =>
        serve(kind, resource("apps", "one", Json.obj()), resource("gateway", "one", Json.obj()))
        withClue(s"$kind: ") {
          fetch(kind, config(everything)) mustBe Set("apps", "gateway")
        }
      }
    }

    "leave the entities that came from the other namespaces as they are" in {
      val id = "kubernetes-crd-import-apps-shops"
      serve("organizations", organization("apps", "first"))
      sync(config(everything)).successCount mustBe 1
      descriptionOf(id) mustBe Some("first")

      serve("organizations", organization("apps", "second"), organization("gateway", "from the namespace of otoroshi"))
      sync(config()).successCount mustBe 1
      descriptionOf(id) mustBe Some("first")
      descriptionOf("kubernetes-crd-import-gateway-shops") mustBe Some("from the namespace of otoroshi")

      // even without their resource
      serve("organizations")
      sync(config())
      descriptionOf(id) mustBe Some("first")
      descriptionOf("kubernetes-crd-import-gateway-shops") mustBe None

      sync(config(everything))
      descriptionOf(id) mustBe None
    }
  }

  "The global configuration" should {

    def globalConfig(namespace: String, lines: String*): JsObject =
      resource(namespace, "global-config", Json.obj("lines" -> lines))
    def lines: Seq[String] = env.datastores.globalConfigDataStore.findAll().futureValue.head.lines

    "be the one of the namespace of otoroshi when there are several" in {
      val before = lines
      serve("global-configs", globalConfig("apps", "from-apps"), globalConfig("gateway", "from-gateway"))
      sync(config(everything)).successCount mustBe 1
      lines mustBe Seq("from-gateway")

      // nothing says which one it is
      serve("global-configs", globalConfig("apps", "from-apps"), globalConfig("shops", "from-shops"))
      KubernetesCRDsJob
        .syncCRDs(config(everything), TypedMap.empty, jobRunning = true)
        .failed
        .futureValue
        .getMessage must include("only be one GlobalConfig")
      lines mustBe Seq("from-gateway")

      serve("global-configs", globalConfig("gateway", before*))
      sync(config())
      lines mustBe before
    }
  }
}
