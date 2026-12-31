package functional

import com.typesafe.config.ConfigFactory
import otoroshi.events.ExportResult.ExportResultSuccess
import otoroshi.models.*
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.readableAsString
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import java.nio.file.{Files, Path}

// who writes the data exporters that write files:
// sbt "testOnly functional.FileExportersRightsSpec functional.FileExportersDirectoriesSpec"
trait FileExportersSpecBase extends PluginsTestSpecBase {

  private given otoroshi.env.Env = env

  protected val generic = "/apis/events.otoroshi.io/v1/data-exporters"
  protected val typed   = "/api/data-exporter-configs"

  protected lazy val temp: Path = Files.createTempDirectory("otoroshi-exporters").toRealPath()

  private def admin(rights: String): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "admin",
      authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
      metadata = Map(ApiKey.accessRightsMetadataKey -> rights)
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  protected lazy val everything = admin("""[{"tenant":"*:rw","teams":["*:rw"]}]""")
  protected lazy val one        = admin("""[{"tenant":"one:rw","teams":["*:rw"]}]""")

  // the status of the answer, and its body
  protected def call(as: ApiKey, method: String, path: String, body: String = ""): (Int, String) = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"                   -> "otoroshi-api.oto.tools",
        "Content-Type"           -> (if (path.endsWith("/_bulk")) "application/x-ndjson" else "application/json"),
        "Otoroshi-Tenant"        -> "one",
        "Otoroshi-Client-Id"     -> as.clientId,
        "Otoroshi-Client-Secret" -> as.clientSecret
      )
      .withMethod(method)
      .withBody(body)
      .execute()
      .futureValue
    (resp.status, resp.body[String])
  }

  protected def exporter(id: String, typ: String, config: JsObject): JsObject = Json.obj(
    "_loc"      -> Json.obj("tenant" -> "one", "teams" -> Json.arr("default")),
    "id"        -> id,
    "name"      -> id,
    "desc"      -> id,
    "enabled"   -> false,
    "type"      -> typ,
    "metadata"  -> Json.obj(),
    "filtering" -> Json.obj("include" -> Json.arr(), "exclude" -> Json.arr()),
    "config"    -> config
  )

  protected def console(id: String): JsObject                    = exporter(id, "console", Json.obj())
  protected def file(id: String, path: String): JsObject         = exporter(id, "file", Json.obj("path" -> path, "maxFileSize" -> 1000))
  protected def goReplayFile(id: String, path: String): JsObject = exporter(id, "goreplayfile", Json.obj("path" -> path))

  protected def stored(id: String): Option[JsValue] =
    env.datastores.dataExporterConfigDataStore.findById(id)(using env.otoroshiExecutionContext, env).futureValue.map(_.json)

  protected def created(as: ApiKey, path: String, json: JsObject): Boolean = {
    val (status, body) = call(as, "POST", path, json.stringify)
    withClue(body)(status must (be(200) or be(201) or be(400)))
    val written        = stored((json \ "id").as[String]).isDefined
    written mustBe (status != 400)
    written
  }
}

class FileExportersRightsSpec extends FileExportersSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  "the exporters that write files" should {

    "be created by the super admins" in {
      Seq(generic, typed).foreach { path =>
        created(one, path, console(IdGenerator.uuid)) mustBe true
        created(one, path, file(IdGenerator.uuid, s"$temp/one.log")) mustBe false
        created(one, path, goReplayFile(IdGenerator.uuid, s"$temp/one.gor")) mustBe false
        created(everything, path, file(IdGenerator.uuid, s"$temp/all.log")) mustBe true
        created(everything, path, goReplayFile(IdGenerator.uuid, s"$temp/all.gor")) mustBe true
      }
      call(one, "POST", generic, file("explained", s"$temp/one.log").stringify)._2 must include("app.events.exportersAllowedDirectories")
    }

    "be changed by the super admins" in {
      Seq(generic, typed).foreach { path =>
        val id    = IdGenerator.uuid
        val other = IdGenerator.uuid
        created(everything, path, file(id, s"$temp/first.log")) mustBe true
        created(one, path, console(other)) mustBe true
        def pathOf(id: String): Option[String] = stored(id).flatMap(j => (j \ "config" \ "path").asOpt[String])

        val renamed = file(id, s"$temp/first.log") ++ Json.obj("name" -> "renamed")
        val patch   = Json.arr(Json.obj("op" -> "replace", "path" -> "/name", "value" -> "renamed")).stringify
        Seq(id, other).foreach { target =>
          call(one, "PUT", s"$path/$target", (file(target, s"$temp/second.log")).stringify)._1 mustBe 400
          call(one, "PUT", s"$path/$target", (goReplayFile(target, s"$temp/second.log")).stringify)._1 mustBe 400
        }
        val (status, answer) = call(one, "PUT", s"$path/$id", renamed.stringify)
        status mustBe 400
        answer must include("app.events.exportersAllowedDirectories")
        call(one, "PATCH", s"$path/$id", patch)._1 mustBe 400
        call(one, "POST", s"$path/_bulk", file("bulk", s"$temp/bulk.log").stringify)
        call(one, "PUT", s"$path/_bulk", file(other, s"$temp/bulk.log").stringify)
        call(one, "PATCH", s"$path/_bulk", Json.obj("id" -> id, "patch" -> Json.parse(patch)).stringify)
        if (path == generic) call(one, "POST", s"$path/$id", renamed.stringify)._1 mustBe 400

        stored("bulk") mustBe None
        pathOf(id) mustBe Some(s"$temp/first.log")
        pathOf(other) mustBe None
        stored(id).map(j => (j \ "name").as[String]) mustBe Some(id)

        call(everything, "PUT", s"$path/$id", renamed.stringify)._1 mustBe 200
        stored(id).map(j => (j \ "name").as[String]) mustBe Some("renamed")
        // its organization can still get rid of it
        call(one, "DELETE", s"$path/$id")._1 must (be(200) or be(204))
        stored(id) mustBe None
      }
    }

    "still work" in {
      Seq(file("still-file", s"$temp/still/{year}/events.log")).foreach { json =>
        val config = DataExporterConfig.format.reads(json).get
        config
          .exporter()(using env.analyticsExecutionContext, env)
          .send(Seq(Json.obj("hello" -> "world")))
          .futureValue mustBe ExportResultSuccess
      }
      val year = java.time.Year.now().toString
      Files.readString(temp.resolve("still").resolve(year).resolve("events.log")) must include("world")
    }
  }
}

class FileExportersDirectoriesSpec extends FileExportersSpecBase {

  private lazy val allowed = Files.createDirectories(temp.resolve("allowed"))
  private lazy val link    = Files.createSymbolicLink(temp.resolve("link"), allowed)

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory
      .parseString(s"""app.events.exportersAllowedDirectories = ["$link"]
           |app.events.exportersAllowedDirectoriesStr = "${temp.resolve("not-there-yet")}, relative/logs"
           |""".stripMargin)
      .resolve()
  )

  "the exporters that write files in the allowed directories" should {

    "be written by the admins of the organizations" in {
      Files.createSymbolicLink(allowed.resolve("outside"), temp)
      Seq(generic, typed).foreach { path =>
        Seq(
          s"$allowed/events.log"                              -> true,
          s"$allowed/{date}/some/where/events-{time}.log"     -> true,
          s"$link/events.log"                                 -> true,
          s"$temp/not-there-yet/events.log"                   -> true,
          "relative/logs/events.log"                          -> true,
          s"$allowed"                                         -> false,
          s"$allowed/"                                        -> false,
          s"$allowed-too/events.log"                          -> false,
          s"$temp/events.log"                                 -> false,
          s"$allowed/../events.log"                           -> false,
          s"$allowed/sub/../../events.log"                    -> false,
          s"$allowed/outside/events.log"                      -> false,
          "relative/events.log"                               -> false,
          "events.log"                                        -> false,
          ""                                                  -> false,
          "relative/logs/${vault://env/SOMEWHERE}/events.log" -> false,
          "/etc/events.log"                                   -> false
        ).foreach { case (file, ok) =>
          withClue(s"$path '$file' ") {
            created(one, path, this.file(IdGenerator.uuid, file)) mustBe ok
            created(one, path, goReplayFile(IdGenerator.uuid, file)) mustBe ok
          }
        }
      }
    }
  }
}
