package functional

import org.scalatest.BeforeAndAfterAll
import otoroshi.api.Resource
import otoroshi.utils.yaml.Yaml
import play.api.Configuration
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.libs.ws.{readableAsString, WSAuthScheme, WSResponse}

import scala.util.Try

/**
 * The template operation of the generic admin api (`GET /apis/:group/:version/:plural/_template`) always answered
 * json, whatever the `Accept` header asked for, while the other read operations of the generic api answer yaml, or a
 * kubernetes manifest, when asked (#2999).
 *
 * Run it alone with:
 *   sbt 'testOnly functional.GenericApiTemplateYamlSpec'
 */
class GenericApiTemplateYamlSpec extends OtoroshiSpec with BeforeAndAfterAll {

  override def getTestConfiguration(configuration: Configuration): Configuration = configuration

  override def beforeAll(): Unit = startOtoroshi()

  override def afterAll(): Unit = stopAll()

  // the resources that answer a template, as the openapi document of the admin api lists them
  private lazy val resources: Seq[Resource] = {
    val env = otoroshiComponents.env
    (env.allResources.resources ++ env.adminExtensions.resources()).filter { resource =>
      resource.access.canRead && Try(resource.access.template(resource.version.name, Map.empty, None)).toOption
        .exists(_ != Json.obj())
    }
  }

  private def template(resource: Resource, accept: String): WSResponse = ws
    .url(s"http://127.0.0.1:$port/apis/${resource.group}/${resource.version.name}/${resource.pluralName}/_template")
    .withHttpHeaders("Host" -> "otoroshi-api.oto.tools", "Accept" -> accept)
    .withAuth("admin-api-apikey-id", "admin-api-apikey-secret", WSAuthScheme.BASIC)
    .get()
    .futureValue

  private def contentType(resp: WSResponse): String = resp.header("Content-Type").getOrElse("--")

  /** checks every resource, and lists the ones that answer wrong instead of stopping at the first one */
  private def checkAll(accept: String)(check: (Resource, WSResponse) => Option[String]): Unit = {
    resources must not be empty
    val failures = resources.flatMap { resource =>
      val resp = template(resource, accept)
      if (resp.status != 200) Some(s"${resource.groupKind}: status ${resp.status}")
      else check(resource, resp).map(failure => s"${resource.groupKind}: $failure")
    }
    withClue(s"${failures.size} of ${resources.size} templates are wrong:\n${failures.mkString("\n")}\n") {
      failures mustBe empty
    }
  }

  private def yamlObject(resp: WSResponse): Option[JsObject] =
    Yaml.parse(resp.body[String]).collect { case obj: JsObject => obj }

  "The template operation of the generic admin api" should {

    "answer json by default" in {
      checkAll("application/json") { (_, resp) =>
        if (!contentType(resp).startsWith("application/json")) Some(s"content type ${contentType(resp)}")
        else if (Try(Json.parse(resp.body[String])).toOption.collect { case o: JsObject => o }.isEmpty)
          Some("not a json object")
        else None
      }
    }

    "answer yaml when asked" in {
      checkAll("application/yaml") { (resource, resp) =>
        if (!contentType(resp).startsWith("application/yaml")) Some(s"content type ${contentType(resp)}")
        else
          yamlObject(resp) match {
            case None                                                                   => Some("not a yaml object")
            case Some(obj) if (obj \ "kind").asOpt[String].contains(resource.groupKind) => None
            case Some(obj)                                                              =>
              Some(s"kind ${(obj \ "kind").asOpt[JsValue]}")
          }
      }
    }

    "answer a kubernetes manifest when asked" in {
      checkAll("application/yaml+k8s") { (resource, resp) =>
        if (!contentType(resp).startsWith("application/yaml")) Some(s"content type ${contentType(resp)}")
        else
          yamlObject(resp) match {
            case None                                                                   => Some("not a yaml object")
            case Some(obj) if (obj \ "kind").asOpt[String].contains(resource.kind) &&
                (obj \ "spec").asOpt[JsObject].isDefined => None
            case Some(obj)                                                              =>
              Some(s"kind ${(obj \ "kind").asOpt[JsValue]}, spec ${(obj \ "spec").asOpt[JsValue].map(_ => "present")}")
          }
      }
    }
  }
}
