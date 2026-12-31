package functional

import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.given
import play.api.libs.ws.WSBodyWritables.given

import java.util.concurrent.atomic.AtomicInteger

// the permissions of the fields of the graphql composer: sbt "testOnly functional.GraphqlComposerPermissionsSpec"
class GraphqlComposerPermissionsSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private val calls = new AtomicInteger(0)

  private lazy val backend = TargetService
    .full(
      None,
      "/",
      "application/json",
      { req =>
        calls.incrementAndGet()
        val body =
          if (req.uri.path.toString().contains("graphql")) """{"data":{"field":[{"name":"the-data"}]}}"""
          else if (req.uri.path.toString().contains("list")) """[{"name":"the-data"}]"""
          else if (req.uri.path.toString().contains("names")) """["the-data"]"""
          else """{"name":"the-data"}"""
        (200, body, List.empty)
      }
    )
    .await()

  private def plugin(id: String, config: JsValue): NgPluginInstance =
    NgPluginInstance(plugin = id, config = NgPluginInstanceConfig(config.as[JsObject]))

  private def withSchema[A](schema: String)(f: NgRoute => A): A = {
    val id    = IdGenerator.uuid
    val route = createRouteWithExternalTarget(
      Seq(
        plugin(
          NgPluginHelper.pluginId[GraphQLBackend],
          GraphQLBackendConfig(
            schema = schema,
            permissions = Seq("$.raw_request.headers.role", "$.raw_request.headers.other"),
            initialData = Json.obj("plain" -> "the-data").some
          ).json
        ),
        plugin(
          NgPluginHelper.pluginId[MockResponses],
          MockResponsesConfig(
            responses = Seq(
              MockResponse(path = "/user", method = "GET", status = 200, headers = Map.empty, body = """{"name":"the-data"}""")
            )
          ).json
        )
      ),
      domain = s"$id.oto.tools".some,
      id
    ).futureValue
    try f(route)
    finally deleteOtoroshiRoute(route).futureValue
  }

  private def query(route: NgRoute, query: String, headers: (String, String)*): JsValue = {
    val resp = ws
      .url(s"http://127.0.0.1:$port/")
      .withHttpHeaders((headers :+ ("Host" -> route.frontend.domains.head.domain))*)
      .post(Json.obj("query" -> query))
      .futureValue
    withClue(resp.body[String])(resp.status mustBe 200)
    resp.json
  }

  private val admin = "role" -> "ADMIN"

  // the caller with the header `role: ADMIN` has the permission of each of them
  private def permissions(unauthorized: String): Seq[String] = Seq(
    s"""@permission(value: "ADMIN"$unauthorized)""",
    s"""@allpermissions(values: ["ADMIN"]$unauthorized)""",
    s"""@onePermissionsOf(values: ["ADMIN", "ROOT"]$unauthorized)""",
    s"""@authorize(path: "$$.raw_request.headers.role", value: "ADMIN"$unauthorized)"""
  )

  // each directive that gives a value to a field, with the type of this field and what is read in it
  private def sources: Seq[(String, String, String)] = Seq(
    ("User", "{ name }", s"""@rest(url: "http://127.0.0.1:${backend.port}/user")"""),
    ("[User]", "{ name }", s"""@rest(url: "http://127.0.0.1:${backend.port}/list")"""),
    ("[String]", "", s"""@rest(url: "http://127.0.0.1:${backend.port}/names")"""),
    ("[User]", "{ name }", s"""@graphql(url: "http://127.0.0.1:${backend.port}/graphql", query: "{ field { name } }")"""),
    ("String", "", s"""@soap(url: "http://127.0.0.1:${backend.port}/soap", envelope: "<a></a>", jq_response_filter: ".")"""),
    ("User", "{ name }", """@json(data: "{\"name\":\"the-data\"}")"""),
    ("[User]", "{ name }", """@json(data: "[{\"name\":\"the-data\"}]")"""),
    ("User", "{ name }", """@mock(url: "/user")""")
  )

  private case class Field(name: String, tpe: String, selection: String, directives: String)

  // each source with each permission, before and after it
  private def fields(sources: Seq[(String, String, String)], unauthorized: String): Seq[Field] = {
    val all = for {
      (tpe, selection, source) <- sources
      permission               <- permissions(unauthorized)
      directives               <- Seq(s"$source $permission", s"$permission $source")
    } yield (tpe, selection, directives)
    all.zipWithIndex.map { case ((tpe, selection, directives), idx) => Field(s"field$idx", tpe, selection, directives) }
  }

  private def schema(fields: Seq[Field]): String =
    s"""type Query {
       |${fields.map(f => s"  ${f.name}: ${f.tpe} ${f.directives}").mkString("\n")}
       |  plain: String
       |}
       |
       |type User {
       |  name: String
       |}
       |""".stripMargin

  "the permissions of a field" should {

    "give the value of the field to the callers that have them" in {
      Seq("", """, unauthorized_value: "nope"""").foreach { unauthorized =>
        // the name of the field is the one the backend knows
        val all = fields(sources.filterNot(s => s._3.startsWith("@soap") || s._3.startsWith("@graphql")), unauthorized)
        withSchema(schema(all)) { route =>
          all.foreach { field =>
            withClue(field.directives) {
              query(route, s"{ ${field.name} ${field.selection} }", admin).select("data").select(field.name).asValue.stringify must include("the-data")
            }
          }
        }
      }
    }

    "never give it to the others" in {
      Seq("", """, unauthorized_value: "nope"""").foreach { unauthorized =>
        val all = fields(sources, unauthorized)
        withSchema(schema(all)) { route =>
          all.foreach { field =>
            withClue(field.directives) {
              val before = calls.get()
              val answer = query(route, s"{ ${field.name} ${field.selection} plain }")
              answer.select("data").select(field.name).asOpt[JsValue].getOrElse(JsNull).stringify must not include "the-data"
              calls.get() mustBe before
              // the other fields are not concerned
              answer.select("data").select("plain").asOpt[String] mustBe Some("the-data")
            }
          }
        }
      }
    }

    "give the unauthorized value when there is one, and an error otherwise" in {
      val names = sources.filter(_._1 == "[String]")
      val all   = fields(names, """, unauthorized_value: "nope"""")
      withSchema(schema(all)) { route =>
        all.foreach { field =>
          withClue(field.directives)(query(route, s"{ ${field.name} }").select("data").select(field.name).asValue mustBe Json.arr("nope"))
        }
      }
      val none  = fields(names, "")
      withSchema(schema(none)) { route =>
        none.foreach { field =>
          withClue(field.directives)(query(route, s"{ ${field.name} }").stringify must include("You're not authorized"))
        }
      }
    }

    "all be needed" in {
      val first  = """@permission(value: "ADMIN", unauthorized_value: "nope")"""
      val second = """@authorize(path: "$.raw_request.headers.other", value: "YES", unauthorized_value: "nope")"""
      val source = s"""@rest(url: "http://127.0.0.1:${backend.port}/names")"""
      val other  = "other" -> "YES"
      val all    = Seq(s"$first $second $source", s"$second $first $source", s"$source $first $second").zipWithIndex.map {
        case (directives, idx) => Field(s"field$idx", "[String]", "", directives)
      }
      // without another directive, the value is the one of the parent
      val alone  = schema(all).replace("plain: String", s"plain: String $first $second")
      withSchema(alone) { route =>
        (all.map(f => (f.name, f.directives, Json.arr("the-data"), Json.arr("nope"))) :+
        ("plain", "plain", JsString("the-data"), JsString("nope"))).foreach { case (name, clue, value, unauthorized) =>
          withClue(clue) {
            def read(headers: (String, String)*): JsValue = query(route, s"{ $name }", headers*).select("data").select(name).asValue
            read(admin, other) mustBe value
            read(admin) mustBe unauthorized
            read(other) mustBe unauthorized
            read() mustBe unauthorized
          }
        }
      }
    }
  }
}
