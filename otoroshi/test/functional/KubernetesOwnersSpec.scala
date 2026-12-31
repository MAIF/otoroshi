package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.plugins.jobs.kubernetes.*
import otoroshi.ssl.{Cert, FakeKeyStore}
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// the routes made from the ingresses, and the secrets made from the certificates. The api server is a fake one, its
// address is always given: the default one is the current cluster of the machine.
// sbt "testOnly functional.KubernetesOwnersSpec"
class KubernetesOwnersSpec extends PluginsTestSpecBase {

  private case class Call(method: String, path: String, body: String)

  private val calls     = new ConcurrentLinkedQueue[Call]()
  private val resources = new AtomicReference[Map[String, JsValue]](Map.empty)

  private val apiServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        val path  = exchange.getRequestURI.getPath
        val sent  = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        calls.add(Call(exchange.getRequestMethod, path, sent))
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

  override def afterAll(): Unit = {
    apiServer.stop(0)
    super.afterAll()
  }

  private def conf(settings: JsObject = Json.obj()): KubernetesConfig = {
    val endpoint = s"http://127.0.0.1:${apiServer.getAddress.getPort}"
    KubernetesConfig
      .theConfig(Json.obj("endpoint" -> endpoint, "token" -> "token") ++ settings)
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
        ingressClasses = Seq("*"),
        useProxyState = false
      )
  }

  private def items(values: JsValue*): JsObject = Json.obj("items" -> JsArray(values))

  private def resource(namespace: String, name: String, spec: JsObject, annotations: Map[String, String]): JsObject =
    Json.obj(
      "metadata" -> Json.obj(
        "name"              -> name,
        "namespace"         -> namespace,
        "uid"               -> s"uid-$namespace/$name",
        "creationTimestamp" -> "2026-01-01T00:00:00Z",
        "annotations"       -> annotations
      ),
      "spec"     -> spec
    )

  "The route of an ingress" should {

    val generated = "kubernetes-service-team-custom-shop-oto-tools"
    val one       = EntityLocation(TenantId("one"), Seq(TeamId("default")))

    def sync(annotations: Map[String, String], settings: JsObject = Json.obj()): Unit = {
      val ingress = resource(
        "team",
        "custom",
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
        annotations
      ) ++ Json.obj("status" -> Json.obj("loadBalancer" -> Json.obj("ingress" -> Json.arr())))
      val service = resource(
        "team",
        "shop",
        Json.obj(
          "type"      -> "ClusterIP",
          "clusterIP" -> "10.0.0.1",
          "ports"     -> Json.arr(Json.obj("name" -> "http", "port" -> 80))
        ),
        Map.empty
      )
      resources.set(
        Map(
          "/apis/networking.k8s.io/v1beta1/ingresses" -> items(ingress),
          "/api/v1/namespaces/team/services/shop"     -> service
        )
      )
      KubernetesIngressSyncJob.syncIngresses(conf(settings), TypedMap.empty).futureValue
    }

    def raw(route: JsObject): Map[String, String] = Map("ingress.otoroshi.io/raw" -> Json.stringify(route))

    def store(id: String, metadata: Map[String, String], location: EntityLocation): Unit =
      NgRoute.empty.copy(id = id, name = id, metadata = metadata, location = location).save().futureValue mustBe true

    def route(id: String): Option[NgRoute] = env.datastores.routeDataStore.findById(id).futureValue

    def fromIngresses: Set[String] = env.datastores.routeDataStore
      .findAll(force = true)
      .futureValue
      .filter(_.metadata.get("otoroshi-provider").contains("kubernetes-ingress"))
      .map(_.id)
      .toSet

    def dropRoutes(ids: String*): Unit = env.datastores.routeDataStore.deleteByIds(ids).futureValue

    val fromCustom = Map(
      "otoroshi-provider"     -> "kubernetes-ingress",
      "kubernetes-path"       -> "team/custom",
      "kubernetes-ingress-id" -> "team-custom-shop.oto.tools-/".slugifyWithSlash
    )

    "keep its id and its location" in {
      store("by-hand", Map.empty, EntityLocation.default)
      Seq("by-hand", "not-there").foreach { id =>
        sync(raw(Json.obj("id" -> id, "_loc" -> one.json, "description" -> "from the annotation")))
        fromIngresses mustBe Set(generated)
        route(generated).map(_.location) mustBe Some(EntityLocation.default)
        route(generated).map(_.description) mustBe Some("from the annotation")
        route("by-hand").map(r => (r.name, r.metadata)) mustBe Some(("by-hand", Map.empty))
      }
      dropRoutes("by-hand", generated)
    }

    "keep what the other annotations say" in {
      val plugin      = NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost])
      val annotations = raw(Json.obj("description" -> "from the annotation")) ++ Map(
        "ingress.otoroshi.io/groups"       -> "shops",
        "ingress.otoroshi.io/capture"      -> "true",
        "ingress.otoroshi.io/plugins-host" -> plugin.json.stringify
      )
      // once by annotation, however many syncs there are
      Seq(1, 2).foreach { _ =>
        sync(annotations)
        val synced = route(generated).get
        synced.description mustBe "from the annotation"
        synced.groups mustBe Seq("shops")
        synced.capture mustBe true
        synced.plugins.slots.count(_.plugin == plugin.plugin) mustBe 1
      }
      dropRoutes(generated)
    }

    "keep the id and the location it already has" in {
      store("former", fromCustom, one)
      val other = EntityLocation(TenantId("two"), Seq(TeamId("default")))
      sync(raw(Json.obj("id" -> "former", "_loc" -> other.json)))
      fromIngresses mustBe Set("former")
      route("former").map(_.location) mustBe Some(one)
      route("former").map(_.frontend.domains.map(_.raw)) mustBe Some(Seq("shop.oto.tools/"))
      dropRoutes("former")
    }

    "not replace a route that does not come from an ingress" in {
      store(generated, Map.empty, one)
      sync(Map.empty)
      route(generated).map(r => (r.name, r.location)) mustBe Some((generated, one))
      dropRoutes(generated)
    }

    "have the id and the location of its annotation with a setting" in {
      store("by-hand", Map.empty, EntityLocation.default)
      val setting = Json.obj("ingressRawAnnotationIdentity" -> true)
      sync(raw(Json.obj("id" -> "chosen", "_loc" -> one.json)), setting)
      fromIngresses mustBe Set("chosen")
      route("chosen").map(_.location) mustBe Some(one)
      sync(raw(Json.obj("id" -> "by-hand", "_loc" -> one.json)), setting)
      route("by-hand").map(r => (r.name, r.metadata)) mustBe Some(("by-hand", Map.empty))
      dropRoutes("by-hand", "chosen")
    }
  }

  "The secrets of the certificates of otoroshi" should {

    def certificate(id: String): Cert = {
      val generated = FakeKeyStore.createSelfSignedCertificate(s"$id.oto.tools", 1.day, None, None)
      Cert(generated.cert, generated.keyPair, None, client = false).copy(id = id, name = id)
    }

    val server    = "export-server"
    val authority = "export-authority"
    val keypair   = "export-keypair"

    // whether a certificate is an authority is read from it when it is saved
    lazy val ca: Cert = {
      val generated = FakeKeyStore.createCA(s"CN=$authority", 1.day, None, None)(using env)
      Cert(generated.cert, generated.keyPair, None, client = false).copy(id = authority, name = authority, ca = true)
    }

    def secret(namespace: String, name: String, id: String): JsObject =
      resource(namespace, name, Json.obj(), Map("otoroshi.io/kind" -> "job/cert", "otoroshi.io/id" -> id)) ++ Json.obj(
        "type" -> "kubernetes.io/tls",
        "data" -> Json.obj("tls.crt" -> "old".base64, "tls.key" -> "old".base64)
      )

    // the writes of an export for the certificates of this test: the method, the path, and the id of the certificate
    def writes(settings: JsObject, secrets: JsObject*): Set[(String, String, String)] = {
      Seq(
        certificate(server),
        ca,
        certificate(keypair).copy(keypair = true)
      ).foreach(_.save().futureValue)
      val byNamespace = secrets.groupBy(s => (s \ "metadata" \ "namespace").as[String]).map { case (namespace, seq) =>
        s"/api/v1/namespaces/$namespace/secrets" -> items(seq*)
      }
      resources.set(byNamespace + ("/api/v1/secrets" -> items(secrets*)))
      val client      = new KubernetesClient(conf(settings), env)
      // an export only runs once until it is stopped
      KubernetesCertSyncJob.syncOtoroshiCertToKubernetesSecrets(client, false).futureValue
      calls.clear()
      KubernetesCertSyncJob.syncOtoroshiCertToKubernetesSecrets(client, true).futureValue
      calls.asScala.toSeq.collect {
        case Call("DELETE", path, _)                      => ("DELETE", path, "")
        case Call(method, path, body) if method != "GET" =>
          (method, path, (Json.parse(body) \ "metadata" \ "annotations" \ "otoroshi.io/id").as[String])
      }.filter(w => w._1 == "DELETE" || Set(server, authority, keypair).contains(w._3)).toSet
    }

    val otoroshi = "/api/v1/namespaces/otoroshi/secrets"

    "only be the ones of the namespace of otoroshi" in {
      writes(Json.obj()) mustBe Set(("POST", otoroshi, server))
      writes(Json.obj(), secret("otoroshi", "mine", server)) mustBe Set(("PUT", s"$otoroshi/mine", server))
      writes(Json.obj(), secret("apps", "prepared", server)) mustBe Set(("POST", otoroshi, server))
      writes(Json.obj("otoroshiNamespace" -> "gateway"), secret("otoroshi", "former", server)) mustBe
        Set(("POST", "/api/v1/namespaces/gateway/secrets", server))
      // the namespace of otoroshi is read, even when it is not one of the synced ones
      writes(Json.obj("namespaces" -> Json.arr("apps")), secret("otoroshi", "mine", server)) mustBe
        Set(("PUT", s"$otoroshi/mine", server))
    }

    "only be deleted in this namespace" in {
      writes(Json.obj(), secret("otoroshi", "old", "gone"), secret("apps", "old", "gone")) mustBe
        Set(("POST", otoroshi, server), ("DELETE", s"$otoroshi/old", ""))
    }

    "be the ones of other namespaces with a setting" in {
      val prepared = secret("apps", "prepared", server)
      val updated  = Set(("PUT", "/api/v1/namespaces/apps/secrets/prepared", server))
      writes(Json.obj("certsExportNamespaces" -> Json.arr("apps")), prepared) mustBe updated
      writes(Json.obj("certsExportNamespaces" -> Json.arr("*")), prepared) mustBe updated
      writes(Json.obj("certsExportNamespaces" -> Json.arr("shops")), prepared) mustBe Set(("POST", otoroshi, server))
    }

    "be the ones of the authorities and of the key pairs with a setting" in {
      writes(Json.obj("certsExportAuthorities" -> true)) mustBe
        Set(("POST", otoroshi, server), ("POST", otoroshi, authority), ("POST", otoroshi, keypair))
      // a secret made before is left as it is
      writes(Json.obj(), secret("otoroshi", "authority", authority)) mustBe Set(("POST", otoroshi, server))
    }
  }
}
