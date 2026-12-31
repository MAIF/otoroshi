package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import otoroshi.next.catalogs.GitRepository
import otoroshi.security.IdGenerator
import play.api.libs.json.*

import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.sys.process.*
import scala.util.Try

// the generic git source of the remote catalogs follows a branch or a tag, sync after sync (#3038):
// sbt "testOnly functional.RemoteCatalogGitSourceSpec"
class RemoteCatalogGitSourceSpec extends PluginsTestSpecBase {

  private val root: Path      = Files.createTempDirectory("remoteCatalogGit")
  private val origin          = root.resolve("origin.git").toFile
  private val work            = root.resolve("work").toFile
  private val originUrl       = s"file://${origin.getAbsolutePath}"
  private val suffix          = IdGenerator.uuid.take(8)
  private val tagRouteId      = s"git-tag-route-$suffix"
  private val branchRouteId   = s"git-branch-route-$suffix"
  private val tagCatalogId    = s"remote-catalog_git-tag-$suffix"
  private val branchCatalogId = s"remote-catalog_git-branch-$suffix"
  private val linksCatalogId  = s"remote-catalog_git-links-$suffix"
  private val httpCatalogId   = s"remote-catalog_git-http-$suffix"
  private val catalogIds      = Seq(tagCatalogId, branchCatalogId, linksCatalogId, httpCatalogId)
  private val catalogsPath    = "/apis/catalogs.otoroshi.io/v1/remote-catalogs"

  // the clones of the source, see CatalogSourceGit.repoDir
  private def cacheDir(catalogId: String): File =
    new File(new File(System.getProperty("java.io.tmpdir"), "otoroshi-remote-catalogs-git"), catalogId)

  override def afterAll(): Unit = {
    catalogIds.foreach { id =>
      Try(
        otoroshiApiCall(
          "POST",
          "/api/extensions/remote-catalogs/_undeploy",
          Some(Json.arr(Json.obj("id" -> id)))
        ).futureValue
      )
      Try(otoroshiApiCall("DELETE", s"$catalogsPath/$id").futureValue)
    }
    (Seq(root.toFile) ++ catalogIds.map(cacheDir)).foreach(dir => Try(deleteDir(dir)))
    super.afterAll()
  }

  private def deleteDir(dir: File): Unit = {
    if (dir.exists()) {
      Files
        .walk(dir.toPath)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(Files.delete)
    }
  }

  // the repository is written apart from the git config of the user running the tests
  private def git(dir: File, args: String*): Unit = {
    val err  = new StringBuilder
    val code = Process(
      Seq("git") ++ args,
      dir,
      "GIT_CONFIG_GLOBAL"   -> "/dev/null",
      "GIT_CONFIG_NOSYSTEM" -> "1",
      "GIT_AUTHOR_NAME"     -> "otoroshi",
      "GIT_AUTHOR_EMAIL"    -> "otoroshi@oto.tools",
      "GIT_COMMITTER_NAME"  -> "otoroshi",
      "GIT_COMMITTER_EMAIL" -> "otoroshi@oto.tools"
    ).!(ProcessLogger(_ => (), line => err.append(line).append("\n")))
    withClue(s"git ${args.mkString(" ")}: $err ") {
      code mustBe 0
    }
  }

  private def writeRoute(dir: String, id: String, name: String): Unit = {
    val file = new File(work, s"$dir/route.json")
    file.getParentFile.mkdirs()
    val json = Json.obj(
      "id"       -> id,
      "kind"     -> "Route",
      "name"     -> name,
      "frontend" -> Json.obj("domains" -> Json.arr(s"$id.oto.tools")),
      "backend"  -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
    )
    Files.write(file.toPath, Json.stringify(json).getBytes(StandardCharsets.UTF_8))
  }

  // every commit renames the routes of both directories after its number, and is pushed on main
  private def commit(n: Int): Unit = {
    writeRoute("tagged", tagRouteId, s"tagged-$n")
    writeRoute("branch", branchRouteId, s"branch-$n")
    git(work, "add", "-A")
    git(work, "commit", "--quiet", "-m", s"commit $n")
    git(work, "push", "--quiet", "origin", "main")
  }

  private def catalog(id: String, ref: String, path: String): JsObject = Json.obj(
    "id"               -> id,
    "name"             -> id,
    "description"      -> id,
    "enabled"          -> true,
    "source_kind"      -> "git",
    "source_config"    -> Json.obj("repo" -> originUrl, "branch" -> ref, "path" -> path),
    "metadata"         -> Json.obj(),
    "tags"             -> Json.arr(),
    "scheduling"       -> Json.obj("enabled" -> false),
    "test_deploy_args" -> Json.obj()
  )

  private def routeName(id: String): String = {
    val (body, status) = otoroshiApiCall("GET", s"/api/routes/$id").futureValue
    if (status == 200) (body \ "name").asOpt[String].getOrElse("") else ""
  }

  private def errorsOf(report: JsValue): Seq[String] =
    (report \ "results").asOpt[Seq[JsObject]].getOrElse(Seq.empty).flatMap(r => (r \ "errors").as[Seq[String]])

  // the states of the extension take a new or updated catalog a few seconds after: the deploy is retried while the
  // catalog is unknown or still has its former config, but a deploy that fails fails the test at once
  private def sync(catalogId: String, routeId: String, expectedName: String): Unit = {
    val deadline = System.currentTimeMillis() + 20000L
    var name     = ""
    while (name != expectedName && System.currentTimeMillis() < deadline) {
      val (body, status) = otoroshiApiCall(
        "POST",
        "/api/extensions/remote-catalogs/_deploy",
        Some(Json.arr(Json.obj("id" -> catalogId, "args" -> Json.obj())))
      ).futureValue
      withClue(s"deploy of $catalogId: $body ") {
        status mustBe 200
      }
      val report = body.as[Seq[JsObject]].head
      if ((report \ "error").asOpt[String].contains("catalog not found")) {
        await(1.second)
      } else {
        withClue(s"deploy of $catalogId: $report ") {
          (report \ "error").toOption mustBe None
          errorsOf(report) mustBe empty
        }
        name = routeName(routeId)
        if (name != expectedName) await(1.second)
      }
    }
    withClue(s"the route deployed by $catalogId ") {
      name mustBe expectedName
    }
  }

  "the git source of a remote catalog" should {
    "follow a tag, and take it again when it moves" in {
      git(root.toFile, "init", "--quiet", "--bare", "--initial-branch=main", origin.getAbsolutePath)
      git(root.toFile, "init", "--quiet", "--initial-branch=main", work.getAbsolutePath)
      git(work, "remote", "add", "origin", originUrl)
      commit(1)
      git(work, "tag", "--annotate", "v1", "-m", "v1")
      git(work, "push", "--quiet", "origin", "v1")

      otoroshiApiCall("POST", catalogsPath, Some(catalog(tagCatalogId, "v1", "tagged"))).futureValue._2 mustBe 201
      // the first sync clones the repository
      sync(tagCatalogId, tagRouteId, "tagged-1")

      commit(2)
      git(work, "tag", "--annotate", "--force", "v1", "-m", "v1")
      git(work, "push", "--quiet", "--force", "origin", "v1")
      // the later ones reuse the clone
      sync(tagCatalogId, tagRouteId, "tagged-2")
    }
    "follow the tag it is pointed at" in {
      commit(3)
      git(work, "tag", "v2")
      git(work, "push", "--quiet", "origin", "v2")
      otoroshiApiCall("PUT", s"$catalogsPath/$tagCatalogId", Some(catalog(tagCatalogId, "v2", "tagged")))
        .futureValue
        ._2 mustBe 200
      sync(tagCatalogId, tagRouteId, "tagged-3")
    }
    "follow a branch, and take its new commits" in {
      otoroshiApiCall("POST", catalogsPath, Some(catalog(branchCatalogId, "main", "branch"))).futureValue._2 mustBe 201
      sync(branchCatalogId, branchRouteId, "branch-3")
      commit(4)
      sync(branchCatalogId, branchRouteId, "branch-4")
      // nothing new on the branch
      sync(branchCatalogId, branchRouteId, "branch-4")
    }
    "not take the new commits of the branch when it follows a tag" in {
      sync(tagCatalogId, tagRouteId, "tagged-3")
    }
    "make again a clone that has a remote" in {
      val clone  = cacheDir(tagCatalogId)
      val config = new File(clone, ".git/config").toPath
      git(clone, "remote", "add", "origin", "https://user:password@git.oto.tools/repo.git")
      Files.readString(config) must include("password")
      sync(tagCatalogId, tagRouteId, "tagged-3")
      Files.readString(config) must not include "remote"
    }
    "only read the files of the repository" in {
      val routeId = s"git-links-route-$suffix"
      val outside = root.resolve("outside")
      Files.createDirectories(outside)
      val route   = Json.obj(
        "id"       -> routeId,
        "kind"     -> "Route",
        "name"     -> "outside",
        "frontend" -> Json.obj("domains" -> Json.arr(s"$routeId.oto.tools")),
        "backend"  -> Json.obj("targets" -> Json.arr(Json.obj("hostname" -> "localhost", "port" -> 8080)))
      )
      Files.writeString(outside.resolve("route.json"), Json.stringify(route))
      Files.writeString(outside.resolve("inside.json"), Json.stringify(route ++ Json.obj("name" -> "inside")))
      val links   = Files.createDirectories(work.toPath.resolve("links"))
      def write(name: String, listing: String*): Unit =
        Files.writeString(links.resolve(name), Json.stringify(Json.toJson(listing)))
      Files.createDirectories(links.resolve("files"))
      Files.createSymbolicLink(links.resolve("files/route.json"), outside.resolve("route.json"))
      Files.createSymbolicLink(links.resolve("dir"), outside)
      Files.move(outside.resolve("inside.json"), links.resolve("inside.json"))
      Files.createSymbolicLink(links.resolve("inside-link.json"), Path.of("inside.json"))
      write("listing-link.json", "./files/route.json")
      write("listing-path.json", s"${"../" * 40}${outside.toRealPath().toString.stripPrefix("/")}/route.json")
      write("listing-glob.json", "./dir/*.json")
      git(work, "add", "-A")
      git(work, "commit", "--quiet", "-m", "links")
      git(work, "push", "--quiet", "origin", "main")

      def deployed(path: String): (JsObject, String) = {
        otoroshiApiCall("DELETE", s"/api/routes/$routeId").futureValue
        val json     = catalog(linksCatalogId, "main", path)
        otoroshiApiCall("DELETE", s"$catalogsPath/$linksCatalogId").futureValue
        otoroshiApiCall("POST", catalogsPath, Some(json)).futureValue._2 mustBe 201
        env.adminExtensions.syncStates().futureValue
        val (body, _) = otoroshiApiCall(
          "POST",
          "/api/extensions/remote-catalogs/_deploy",
          Some(Json.arr(Json.obj("id" -> linksCatalogId, "args" -> Json.obj())))
        ).futureValue
        (body.as[Seq[JsObject]].head, routeName(routeId))
      }
      Seq(
        "links/files",
        "links/files/route.json",
        "links/dir",
        "links/dir/route.json",
        "links/listing-link.json",
        "links/listing-path.json",
        "links/listing-glob.json",
        s"${"../" * 40}${outside.toRealPath().toString.stripPrefix("/")}/route.json"
      ).foreach { path =>
        val (report, name) = deployed(path)
        withClue(s"$path: $report ") {
          name mustBe ""
          (report \ "error").asOpt[String] must not be Some("catalog not found")
        }
      }
      // a link to another file of the repository is one of its files
      deployed("links/inside-link.json")._2 mustBe "inside"
      otoroshiApiCall("DELETE", s"/api/routes/$routeId").futureValue
    }
    "give its credentials to the repository only" in {
      val authorizations = new ConcurrentLinkedQueue[String]()
      val server         = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext(
        "/",
        (exchange: HttpExchange) => {
          authorizations.add(Option(exchange.getRequestHeaders.getFirst("Authorization")).getOrElse("--"))
          exchange.sendResponseHeaders(404, -1)
          exchange.close()
        }
      )
      server.start()
      try {
        val repo      = s"http://git-user:git-password@127.0.0.1:${server.getAddress.getPort}/repo.git"
        val json      = catalog(httpCatalogId, "main", "") ++
          Json.obj("source_config" -> Json.obj("repo" -> repo, "branch" -> "main", "path" -> ""))
        otoroshiApiCall("POST", catalogsPath, Some(json)).futureValue._2 mustBe 201
        env.adminExtensions.syncStates().futureValue
        val (body, _) = otoroshiApiCall(
          "POST",
          "/api/extensions/remote-catalogs/_deploy",
          Some(Json.arr(Json.obj("id" -> httpCatalogId, "args" -> Json.obj())))
        ).futureValue
        val expected  = Base64.getEncoder.encodeToString("git-user:git-password".getBytes(StandardCharsets.UTF_8))
        authorizations.asScala.toSet mustBe Set(s"Basic $expected")
        Json.stringify(body) must include("git fetch failed")
        Json.stringify(body) must not include "git-password"
        Files.readString(new File(cacheDir(httpCatalogId), ".git/config").toPath) must not include "git-password"
      } finally {
        server.stop(0)
      }
    }
    "keep the credentials apart from the url of the repository" in {
      def repository(repo: String, more: (String, String)*): GitRepository = GitRepository.from(
        JsObject((Seq("repo" -> repo) ++ more).map { case (key, value) => key -> JsString(value) })
      )
      val url                                                              = "https://git.oto.tools/acme/repo.git"
      repository(url) mustBe GitRepository(url, None)
      repository(url, "token" -> "abc") mustBe GitRepository(url, Some("abc:"))
      repository(url, "token" -> "abc", "username" -> "oauth2") mustBe GitRepository(url, Some("oauth2:abc"))
      repository("https://jane:p%40ss+word@git.oto.tools/acme/repo.git") mustBe GitRepository(url, Some("jane:p@ss+word"))
      repository("https://abc@git.oto.tools/acme/repo.git") mustBe GitRepository(url, Some("abc:"))
      repository("https://old@git.oto.tools/acme/repo.git", "token" -> "abc") mustBe GitRepository(url, Some("abc:"))
      repository("git@git.oto.tools:acme/repo.git", "token" -> "abc") mustBe
        GitRepository("git@git.oto.tools:acme/repo.git", None)
      repository("ssh://git@git.oto.tools/acme/repo.git") mustBe
        GitRepository("ssh://git@git.oto.tools/acme/repo.git", None)
    }
  }
}
