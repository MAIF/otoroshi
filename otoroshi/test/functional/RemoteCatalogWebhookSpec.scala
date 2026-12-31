package functional

import org.apache.pekko.util.ByteString
import otoroshi.next.catalogs.*
import otoroshi.next.extensions.AdminExtensionId
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.OverrideHost
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.BetterSyntax
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.given
import play.api.libs.ws.WSResponse

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

// the routes that deploy remote catalogs: their webhook, and the catalogs they can deploy
// sbt "testOnly functional.RemoteCatalogWebhookSpec"
class RemoteCatalogWebhookSpec extends PluginsTestSpecBase {

  private val suffix          = IdGenerator.uuid.take(8)
  private val catalogsPath    = "/apis/catalogs.otoroshi.io/v1/remote-catalogs"
  private val tempRoot: Path  = Files.createTempDirectory("remoteCatalogWebhook")
  private val giteaCatalog    = s"remote-catalog_gitea-$suffix"
  private val gitlabCatalog   = s"remote-catalog_gitlab-$suffix"
  private val enabledCatalog  = s"remote-catalog_enabled-$suffix"
  private val disabledCatalog = s"remote-catalog_disabled-$suffix"
  private val otherOrgCatalog = s"remote-catalog_other-org-$suffix"
  private val everyOrgCatalog = s"remote-catalog_every-org-$suffix"
  private val fileCatalogs    = Seq(enabledCatalog, disabledCatalog, otherOrgCatalog, everyOrgCatalog)
  private val secret          = "It's a Secret to Everybody"

  // a gitea with one file at most, on one branch
  private val giteaFile = new AtomicReference[Option[String]](None)
  private val gitea     = TargetService
    .full(
      None,
      "/",
      "application/json",
      req =>
        giteaFile.get() match {
          case Some(content)
              if req.uri.path.toString == "/api/v1/repos/acme/entities/raw/entity.json" &&
                req.uri.query().get("ref").contains("main") =>
            (200, content, List.empty)
          case _ => (404, "{}", List.empty)
        }
    )
    .await()

  private def catalog(id: String, kind: String, config: JsObject, enabled: Boolean, tenant: String): JsObject = Json.obj(
    "_loc"             -> Json.obj("tenant" -> tenant, "teams" -> Json.arr("default")),
    "id"               -> id,
    "name"             -> id,
    "description"      -> "",
    "enabled"          -> enabled,
    "source_kind"      -> kind,
    "source_config"    -> config,
    "metadata"         -> Json.obj(),
    "tags"             -> Json.arr(),
    "scheduling"       -> Json.obj("enabled" -> false),
    "test_deploy_args" -> Json.obj()
  )

  private def fileCatalog(id: String, enabled: Boolean, tenant: String): JsObject =
    catalog(id, "file", Json.obj("path" -> tempRoot.toAbsolutePath.toString), enabled, tenant)

  private def routeWith(domain: String, plugin: String, config: JsObject): Unit =
    createRouteWithExternalTarget(
      Seq(
        NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
        NgPluginInstance(plugin = plugin, config = NgPluginInstanceConfig(config))
      ),
      domain = domain.some
    ).futureValue

  private def post(domain: String, body: JsValue, headers: (String, String)*): WSResponse =
    postRaw(domain, Json.stringify(body), "application/json", headers*)

  private def postRaw(domain: String, body: String, contentType: String, headers: (String, String)*): WSResponse = ws
    .url(s"http://127.0.0.1:$port/")
    .withHttpHeaders((Seq("Host" -> domain, "Content-Type" -> contentType) ++ headers)*)
    .post(ByteString(body))
    .futureValue

  private def deployed(resp: WSResponse): Seq[String] = {
    withClue(resp.body)(resp.status mustBe 200)
    resp.json.as[Seq[JsObject]].map(r => (r \ "catalog_id").as[String])
  }

  private def signatureOf(body: JsValue, secret: String): String =
    WebhookSignature.sign(ByteString(Json.stringify(body)), secret)

  private val push = Json.obj("ref" -> "refs/heads/main", "repository" -> Json.obj("full_name" -> "acme/entities"))

  private val webhookId = NgPluginHelper.pluginId[RemoteCatalogDeployWebhook]
  private val signed    = s"webhook-signed-$suffix.oto.tools"
  private val open      = s"webhook-open-$suffix.oto.tools"
  private val gitlab    = s"webhook-gitlab-$suffix.oto.tools"
  private val many      = s"webhook-many-$suffix.oto.tools"

  private def single(id: String): String = s"single-${id.replace("_", "-")}.oto.tools"

  override def beforeAll(): Unit = {
    super.beforeAll()
    val backend = Json.obj(
      "id"      -> s"webhook-backend-$suffix",
      "kind"    -> "Backend",
      "name"    -> "backend",
      "backend" -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
    )
    Files.write(tempRoot.resolve("backend.json"), Json.stringify(backend).getBytes(StandardCharsets.UTF_8))
    val giteaConfig = Json.obj(
      "repo"     -> "acme/entities",
      "branch"   -> "main",
      "path"     -> "entity.json",
      "base_url" -> s"http://127.0.0.1:${gitea.port}"
    )
    Seq(
      catalog(giteaCatalog, "gitea", giteaConfig, enabled = true, "default"),
      catalog(gitlabCatalog, "gitlab", giteaConfig, enabled = true, "default"),
      fileCatalog(enabledCatalog, enabled = true, "default"),
      fileCatalog(disabledCatalog, enabled = false, "default"),
      fileCatalog(otherOrgCatalog, enabled = true, "other-org"),
      fileCatalog(everyOrgCatalog, enabled = true, "*")
    ).foreach { json =>
      // written as it is: the admin api puts an entity in the organization of its caller
      env.datastores.rawDataStore
        .set(
          s"${env.storageRoot}:extensions:${AdminExtensionId("otoroshi.extensions.RemoteCatalogs").cleanup}:remote-catalogs:${(json \ "id").as[String]}",
          ByteString(Json.stringify(json)),
          None
        )
        .futureValue
    }
    val refs = Json.arr(giteaCatalog)
    routeWith(signed, webhookId, Json.obj("catalog_refs" -> refs, "source_type" -> "gitea", "secret" -> secret))
    routeWith(open, webhookId, Json.obj("catalog_refs" -> refs, "source_type" -> "gitea"))
    routeWith(
      gitlab,
      webhookId,
      Json.obj("catalog_refs" -> Json.arr(gitlabCatalog), "source_type" -> "gitlab", "secret" -> secret)
    )
    routeWith(
      many,
      NgPluginHelper.pluginId[RemoteCatalogDeployMany],
      Json.obj("catalog_refs" -> JsArray(fileCatalogs.map(JsString.apply)))
    )
    fileCatalogs.foreach { id =>
      routeWith(single(id), NgPluginHelper.pluginId[RemoteCatalogDeploySingle], Json.obj("catalog_ref" -> id))
    }
    env.adminExtensions.syncStates().futureValue
    await(2.seconds)
  }

  override def afterAll(): Unit = {
    (Seq(giteaCatalog, gitlabCatalog) ++ fileCatalogs).foreach(id => otoroshiApiCall("DELETE", s"$catalogsPath/$id").futureValue)
    gitea.stop()
    Files.walk(tempRoot).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
    super.afterAll()
  }

  "The signature of a webhook" should {

    val body = ByteString("Hello, World!")
    // the example of the documentation of github
    val sign = "757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17"

    "be the one of its body" in {
      WebhookSignature.sign(body, secret) mustBe sign
      Seq(
        "X-Hub-Signature-256" -> s"sha256=$sign",
        "x-hub-signature"     -> s"sha256=$sign",
        "X-Gitea-Signature"   -> sign,
        "X-Forgejo-Signature" -> sign
      ).foreach { header =>
        withClue(s"$header ")(WebhookSignature.verify(Map(header), body, secret) mustBe true)
      }
    }

    "be refused otherwise" in {
      WebhookSignature.verify(Map.empty, body, secret) mustBe false
      WebhookSignature.verify(Map("X-Gitea-Signature" -> ""), body, secret) mustBe false
      WebhookSignature.verify(Map("X-Other" -> sign), body, secret) mustBe false
      WebhookSignature.verify(Map("X-Gitea-Signature" -> sign), body, "another secret") mustBe false
      WebhookSignature.verify(Map("X-Gitea-Signature" -> sign), ByteString("Hello"), secret) mustBe false
    }

    "be the secret itself for gitlab" in {
      val source = new CatalogSourceGitlab()
      source.webhookVerify(Map("x-gitlab-token" -> secret), body, secret) mustBe true
      source.webhookVerify(Map("X-Gitlab-Token" -> "another secret"), body, secret) mustBe false
      source.webhookVerify(Map("X-Hub-Signature-256" -> s"sha256=$sign"), body, secret) mustBe false
    }
  }

  "The webhook of the remote catalogs" should {

    "refuse a call that does not know its secret" in {
      post(signed, push).status mustBe 401
      post(signed, push, "X-Gitea-Signature" -> signatureOf(push, "another secret")).status mustBe 401
      post(signed, push, "X-Gitea-Signature" -> signatureOf(Json.obj(), secret)).status mustBe 401
      post(gitlab, push, "X-Gitlab-Token" -> "another secret").status mustBe 401
    }

    "answer the report of the deployment to a call that knows it" in {
      val resp   = post(signed, push, "X-Gitea-Signature" -> signatureOf(push, secret))
      deployed(resp) mustBe Seq(giteaCatalog)
      // the deployment was tried: the forge has no file yet
      (resp.json.as[Seq[JsObject]].head \ "error").toOption mustBe defined
    }

    "only acknowledge the call without a secret" in {
      val resp = post(open, push)
      deployed(resp) mustBe Seq(giteaCatalog)
      resp.json mustBe Json.arr(Json.obj("catalog_id" -> giteaCatalog, "received" -> true))
    }

    "deploy the entities of the repository" in {
      val id                           = s"webhook-deployed-$suffix"
      def description(): Option[String] = {
        val (json, status) = otoroshiApiCall("GET", s"/apis/proxy.otoroshi.io/v1/backends/$id").futureValue
        if (status == 200) (json \ "description").asOpt[String] else None
      }
      def pushed(content: Option[String]): JsObject = {
        giteaFile.set(content.map { value =>
          Json.stringify(
            Json.obj(
              "id"          -> id,
              "kind"        -> "Backend",
              "name"        -> id,
              "description" -> value,
              "backend"     -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
            )
          )
        })
        val resp = post(signed, push, "X-Gitea-Signature" -> signatureOf(push, secret))
        deployed(resp) mustBe Seq(giteaCatalog)
        env.adminExtensions.syncStates().futureValue
        await(2.seconds)
        resp.json.as[Seq[JsObject]].head
      }
      try {
        description() mustBe None
        (pushed(Some("first")) \ "error").toOption mustBe None
        description() mustBe Some("first")
        pushed(Some("second"))
        description() mustBe Some("second")
        // the branch cannot be read anymore: the entities stay
        (pushed(None) \ "error").toOption mustBe defined
        description() mustBe Some("second")
      } finally {
        giteaFile.set(None)
        otoroshiApiCall("DELETE", s"/apis/proxy.otoroshi.io/v1/backends/$id").futureValue
      }
    }

    "deploy nothing for another repository, another branch or another event" in {
      Seq(
        push ++ Json.obj("ref" -> "refs/heads/other"),
        push ++ Json.obj("repository" -> Json.obj("full_name" -> "acme/other")),
        Json.obj("zen" -> "Keep it logically awesome.")
      ).foreach(event => withClue(event)(deployed(post(open, event)) mustBe empty))
    }

    "read the event of a form too, whose whole body is signed" in {
      val form = s"payload=${URLEncoder.encode(Json.stringify(push), StandardCharsets.UTF_8)}"
      val sign = WebhookSignature.sign(ByteString(form), secret)
      val ct   = "application/x-www-form-urlencoded"
      deployed(postRaw(signed, form, ct, "X-Hub-Signature-256" -> s"sha256=$sign")) mustBe Seq(giteaCatalog)
      postRaw(signed, form, ct, "X-Hub-Signature-256" -> s"sha256=${signatureOf(push, secret)}").status mustBe 401
      deployed(postRaw(open, Json.stringify(push), "application/json; charset=utf-8")) mustBe Seq(giteaCatalog)
    }

    "refuse a body that is not an event" in {
      Seq("", "not json", "[]", "\"text\"").foreach { body =>
        withClue(s"'$body' ")(postRaw(open, body, "application/json").status mustBe 400)
      }
      postRaw(open, "a=b", "application/x-www-form-urlencoded").status mustBe 400
      postRaw(signed, "not json", "application/json").status mustBe 401
    }

    "know a project of gitlab by its path or by its url" in {
      def event(project: JsObject): JsObject = Json.obj("ref" -> "refs/heads/main", "project" -> project)
      val path                               = "path_with_namespace"
      val url                                = "https://gitlab.com/acme/entities"
      deployed(
        post(gitlab, event(Json.obj(path -> "acme/entities", "web_url" -> url)), "X-Gitlab-Token" -> secret)
      ) mustBe Seq(gitlabCatalog)
      deployed(
        post(gitlab, event(Json.obj(path -> "other/acme/entities", "web_url" -> url)), "X-Gitlab-Token" -> secret)
      ) mustBe empty
      val byUrl                              = RemoteCatalog.format
        .reads(catalog("by-url", "gitlab", Json.obj("repo" -> s"$url.git"), enabled = true, "default"))
        .get
      new CatalogSourceGitlab().webhookDeploySelect(Seq(byUrl), event(Json.obj("web_url" -> url)))(using
        env.otoroshiExecutionContext,
        env
      ).futureValue.map(_.map(_.id)) mustBe Right(Seq("by-url"))
    }
  }

  "A route" should {

    "only deploy an enabled catalog of its organization, or of every one" in {
      post(single(enabledCatalog), Json.obj()).status mustBe 200
      post(single(everyOrgCatalog), Json.obj()).status mustBe 200
      post(single(disabledCatalog), Json.obj()).status mustBe 404
      post(single(otherOrgCatalog), Json.obj()).status mustBe 404
    }

    "do the same when it deploys several of them" in {
      val resp   = post(many, JsArray(fileCatalogs.map(id => Json.obj("id" -> id))))
      resp.status mustBe 200
      val errors = resp.json.as[Seq[JsObject]].map(r => (r \ "catalog_id").as[String] -> (r \ "error").asOpt[String]).toMap
      errors mustBe Map(
        enabledCatalog  -> None,
        everyOrgCatalog -> None,
        disabledCatalog -> Some("catalog not found"),
        otherOrgCatalog -> Some("catalog not found")
      )
    }
  }
}
