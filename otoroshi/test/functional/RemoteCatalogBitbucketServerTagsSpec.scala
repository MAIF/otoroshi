package functional

import com.sun.net.httpserver.HttpServer
import otoroshi.next.catalogs.{CatalogSourceBitbucketServer, RemoteCatalog}
import otoroshi.security.IdGenerator
import play.api.libs.json.*

import java.net.{InetSocketAddress, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.Try

// the bitbucketserver source of the remote catalogs follows a branch or a tag (#3040), against a fake Bitbucket Server:
// sbt "testOnly functional.RemoteCatalogBitbucketServerTagsSpec"
class RemoteCatalogBitbucketServerTagsSpec extends PluginsTestSpecBase {

  private val suffix       = IdGenerator.uuid.take(8)
  private val catalogsPath = "/apis/catalogs.otoroshi.io/v1/remote-catalogs"
  private val repoApi      = "/rest/api/1.0/projects/PRJ/repos/config"
  // the refs of the repository: a branch and a tag share the name `both`
  private val repoBranches = Seq("main", "both")
  private val repoTags     = Seq("v1", "both")
  // the path and the `at` of every request the fake server got
  private val requests     = new ConcurrentLinkedQueue[(String, String)]()
  private val catalogIds   = new ConcurrentLinkedQueue[String]()

  private def route(id: String, name: String): JsObject = Json.obj(
    "id"       -> id,
    "kind"     -> "Route",
    "name"     -> name,
    "frontend" -> Json.obj("domains" -> Json.arr(s"$id.oto.tools")),
    "backend"  -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
  )

  private val notFound: (Int, String) =
    (404, Json.stringify(Json.obj("errors" -> Json.arr(Json.obj("message" -> "not found")))))

  // the files hold a route named after the ref they are read at, whose id comes from the name of the file
  private def handle(path: String, params: Map[String, String]): (Int, String) = {
    val content = params.getOrElse("at", "") match {
      case "refs/heads/main" => "main"
      case "refs/tags/v1"    => "v1"
      case "refs/heads/both" => "both-branch"
      case "refs/tags/both"  => "both-tag"
      case _                 => ""
    }
    if (path.startsWith(s"$repoApi/tags/")) {
      val name = URLDecoder.decode(path.stripPrefix(s"$repoApi/tags/"), UTF_8)
      if (repoTags.contains(name)) {
        val tag = Json.obj("id" -> s"refs/tags/$name", "displayId" -> name, "type" -> "TAG", "latestCommit" -> "0123abcd")
        (200, Json.stringify(tag))
      } else notFound
    } else if (path == s"$repoApi/branches") {
      val filter = params.getOrElse("filterText", "")
      val values = repoBranches
        .filter(_.contains(filter))
        .map(b => Json.obj("id" -> s"refs/heads/$b", "displayId" -> b, "type" -> "BRANCH"))
      (200, Json.stringify(Json.obj("size" -> values.size, "isLastPage" -> true, "start" -> 0, "values" -> values)))
    } else if (path.startsWith(s"$repoApi/browse/") && content.nonEmpty) {
      val dir   = path.stripPrefix(s"$repoApi/browse/")
      val child = Json.obj("path" -> Json.obj("toString" -> s"$dir.json"), "type" -> "FILE")
      val page  = Json.obj("size" -> 1, "isLastPage" -> true, "start" -> 0, "values" -> Json.arr(child))
      (200, Json.stringify(Json.obj("children" -> page)))
    } else if (path.startsWith(s"$repoApi/raw/") && content.nonEmpty) {
      val file = path.split("/").last.stripSuffix(".json")
      (200, Json.stringify(route(s"bbs-$file-$suffix", s"bbs-$content")))
    } else notFound
  }

  private lazy val server: HttpServer = {
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.createContext(
      "/",
      exchange => {
        val path           = exchange.getRequestURI.getRawPath
        val params         = Option(exchange.getRequestURI.getRawQuery)
          .getOrElse("")
          .split("&")
          .filter(_.contains("="))
          .map { kv =>
            val parts = kv.split("=", 2)
            URLDecoder.decode(parts(0), UTF_8) -> URLDecoder.decode(parts(1), UTF_8)
          }
          .toMap
        requests.add((path, params.getOrElse("at", "")))
        val (status, body) = handle(path, params)
        val bytes          = body.getBytes(UTF_8)
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.length)
        exchange.getResponseBody.write(bytes)
        exchange.close()
      }
    )
    s.start()
    s
  }

  override def afterAll(): Unit = {
    catalogIds.asScala.foreach { id =>
      Try(
        otoroshiApiCall(
          "POST",
          "/api/extensions/remote-catalogs/_undeploy",
          Some(Json.arr(Json.obj("id" -> id)))
        ).futureValue
      )
      Try(otoroshiApiCall("DELETE", s"$catalogsPath/$id").futureValue)
    }
    Try(server.stop(0))
    super.afterAll()
  }

  private def catalog(id: String, ref: String, path: String): JsObject = Json.obj(
    "id"               -> id,
    "name"             -> id,
    "description"      -> id,
    "enabled"          -> true,
    "source_kind"      -> "bitbucketserver",
    "source_config"    -> Json.obj(
      "repo"     -> "PRJ/config",
      "base_url" -> s"http://127.0.0.1:${server.getAddress.getPort}",
      "branch"   -> ref,
      "path"     -> path
    ),
    "metadata"         -> Json.obj(),
    "tags"             -> Json.arr(),
    "scheduling"       -> Json.obj("enabled" -> false),
    "test_deploy_args" -> Json.obj()
  )

  private def errorsOf(report: JsValue): Seq[String] =
    (report \ "results").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(r => (r \ "errors").as[Seq[String]])

  // creates the catalog then deploys it, again while the states of the extension do not know it yet
  private def deploy(name: String, ref: String, path: String): JsObject = {
    val catalogId = s"remote-catalog_bbs-$name-$suffix"
    catalogIds.add(catalogId)
    otoroshiApiCall("POST", catalogsPath, Some(catalog(catalogId, ref, path))).futureValue._2 mustBe 201
    val deadline = System.currentTimeMillis() + 20000L
    var report   = Json.obj("error" -> "catalog not found")
    while ((report \ "error").asOpt[String].contains("catalog not found") && System.currentTimeMillis() < deadline) {
      await(1.second)
      val (body, status) = otoroshiApiCall(
        "POST",
        "/api/extensions/remote-catalogs/_deploy",
        Some(Json.arr(Json.obj("id" -> catalogId, "args" -> Json.obj())))
      ).futureValue
      withClue(s"deploy of $catalogId: $body ") {
        status mustBe 200
      }
      report = body.as[Seq[JsObject]].head
    }
    report
  }

  private def mustDeploy(name: String, ref: String, path: String, expectedName: String): Unit = {
    val report = deploy(name, ref, path)
    withClue(s"deploy of $name: $report ") {
      (report \ "error").toOption mustBe None
      errorsOf(report) mustBe empty
    }
    // the route is read again for a few seconds, in case its write is not visible yet
    val deadline = System.currentTimeMillis() + 5000L
    var found    = otoroshiApiCall("GET", s"/api/routes/bbs-$name-$suffix").futureValue
    while (found._2 != 200 && System.currentTimeMillis() < deadline) {
      await(500.millis)
      found = otoroshiApiCall("GET", s"/api/routes/bbs-$name-$suffix").futureValue
    }
    withClue(s"the route deployed by $name: ${found._1} ") {
      found._2 mustBe 200
      (found._1 \ "name").as[String] mustBe expectedName
    }
  }

  private def requested(path: String): Seq[String] =
    requests.asScala.toSeq.collect { case (p, at) if p == s"$repoApi/$path" => at }

  "the bitbucketserver source of a remote catalog" should {
    "follow a branch, as before" in {
      mustDeploy("branch", "main", "branch.json", "bbs-main")
      requested("raw/branch.json").distinct mustBe Seq("refs/heads/main")
    }
    "follow a tag" in {
      mustDeploy("tag", "v1", "tag.json", "bbs-v1")
      requested("raw/tag.json").distinct mustBe Seq("refs/tags/v1")
    }
    "follow a full ref without looking it up" in {
      mustDeploy("fullref", "refs/tags/v1", "fullref.json", "bbs-v1")
      requested("raw/fullref.json").distinct mustBe Seq("refs/tags/v1")
      requests.asScala.map(_._1).filter(_.startsWith(s"$repoApi/tags/refs")) mustBe empty
    }
    "read the branch when a branch and a tag share the name, as before" in {
      mustDeploy("both", "both", "both.json", "bbs-both-branch")
    }
    "list a directory at a tag" in {
      mustDeploy("dir", "v1", "dir", "bbs-v1")
      requested("browse/dir").distinct mustBe Seq("refs/tags/v1")
      requested("raw/dir/dir.json").distinct mustBe Seq("refs/tags/v1")
    }
    "report a ref that is neither a branch nor a tag" in {
      val report = deploy("unknown", "v9", "unknown.json")
      withClue(s"deploy of unknown: $report ") {
        (report \ "error" \ "status").asOpt[Int] mustBe Some(404)
      }
      requested("raw/unknown.json").distinct mustBe Seq("refs/heads/v9")
    }
    "select the catalogs of a pushed tag in the webhook" in {
      given ExecutionContext = env.otoroshiExecutionContext
      val otherRepo          = Json.obj("repo" -> "PRJ/other", "branch" -> "v1", "path" -> "x.json")
      val catalogs           = Seq(
        catalog("short", "v1", "x.json"),
        catalog("full", "refs/tags/v1", "x.json"),
        catalog("main", "main", "x.json"),
        catalog("other", "v1", "x.json") ++ Json.obj("source_config" -> otherRepo)
      ).map(json => RemoteCatalog.format.reads(json).get)
      val payload            = Json.obj(
        "eventKey"   -> "repo:refs_changed",
        "repository" -> Json.obj("slug" -> "config", "project" -> Json.obj("key" -> "PRJ")),
        "changes"    -> Json.arr(
          Json.obj(
            "ref"   -> Json.obj("id" -> "refs/tags/v1", "displayId" -> "v1", "type" -> "TAG"),
            "refId" -> "refs/tags/v1",
            "type"  -> "ADD"
          )
        )
      )
      val selected           = new CatalogSourceBitbucketServer().webhookDeploySelect(catalogs, payload).futureValue
      selected.map(_.map(_.id)) mustBe Right(Seq("short", "full"))
    }
  }
}
