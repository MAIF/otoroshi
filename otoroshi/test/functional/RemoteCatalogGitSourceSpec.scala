package functional

import otoroshi.security.IdGenerator
import play.api.libs.json.*

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.concurrent.duration.DurationInt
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
  private val catalogsPath    = "/apis/catalogs.otoroshi.io/v1/remote-catalogs"

  // the clones of the source, see CatalogSourceGit.repoDir
  private def cacheDir(catalogId: String): File =
    new File(new File(System.getProperty("java.io.tmpdir"), "otoroshi-remote-catalogs-git"), catalogId)

  override def afterAll(): Unit = {
    Seq(tagCatalogId, branchCatalogId).foreach { id =>
      Try(
        otoroshiApiCall(
          "POST",
          "/api/extensions/remote-catalogs/_undeploy",
          Some(Json.arr(Json.obj("id" -> id)))
        ).futureValue
      )
      Try(otoroshiApiCall("DELETE", s"$catalogsPath/$id").futureValue)
    }
    (Seq(root.toFile) ++ Seq(tagCatalogId, branchCatalogId).map(cacheDir)).foreach(dir => Try(deleteDir(dir)))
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
  }
}
