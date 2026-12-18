package otoroshi.api.plan

import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.yaml.Yaml
import play.api.libs.json.*

import scala.util.{Failure, Success, Try}

/**
 * An entry of the payload of a plan, where it comes from
 *
 * @param index    its position among all the entries of the payload
 * @param document the document it comes from: the yaml document, the line of a ndjson payload, the item of a json array
 * @param position its position in its document, when the document is an array of entries
 * @param line     the line where its yaml document starts
 */
case class PlanInputEntry(index: Int, document: Int, position: Option[Int], line: Option[Int], raw: JsValue) {
  def origin: JsObject = Json.obj("index" -> index, "document" -> document) ++
    position.map(p => Json.obj("position" -> p)).getOrElse(Json.obj()) ++
    line.map(l => Json.obj("line" -> l)).getOrElse(Json.obj())
}

/**
 * A document of the payload that cannot be read
 */
case class PlanInputError(document: Int, line: Option[Int], message: String) {
  def json: JsValue = Json.obj("document" -> document, "stage" -> "parse", "message" -> message) ++
    line.map(l => Json.obj("line" -> l)).getOrElse(Json.obj())
}

/**
 * The payload of a plan: its entries, the documents that cannot be read, and the options given in the json envelope
 * (`{"options": {...}, "resources": [...]}`)
 */
case class PlanInput(entries: Seq[PlanInputEntry], errors: Seq[PlanInputError], options: JsObject)

object PlanInput {

  private def isJson(contentType: Option[String]): Boolean =
    contentType.exists(ct => ct.contains("json") && !ct.contains("ndjson"))

  private def isNdJson(contentType: Option[String]): Boolean = contentType.exists(_.contains("ndjson"))

  private def isYaml(contentType: Option[String]): Boolean = contentType.exists(_.contains("yaml"))

  /**
   * reads the payload: a json array of entities, a json object (an entity, or an envelope with its options), a ndjson
   * payload, or yaml documents separated by `---`. Without a content type, a payload starting like json is read as
   * json, as yaml otherwise
   */
  def parse(body: String, contentType: Option[String]): PlanInput = {
    val ct = contentType.map(_.toLowerCase)
    if (isNdJson(ct)) parseNdJson(body)
    else if (isJson(ct)) parseJson(body)
    else if (isYaml(ct)) parseYaml(body)
    else {
      val trimmed = body.trim
      if (trimmed.startsWith("[") || trimmed.startsWith("{")) parseJson(body) else parseYaml(body)
    }
  }

  private def parseJson(body: String): PlanInput = {
    Try(Json.parse(body)) match {
      case Failure(e)                                                                       =>
        PlanInput(Seq.empty, Seq(PlanInputError(0, None, s"the payload is not valid json: ${e.getMessage}")), Json.obj())
      case Success(arr: JsArray)                                                            =>
        fromValues(arr.value.toSeq.zipWithIndex.map { case (v, idx) => (idx, None, v) }, Json.obj())
      case Success(obj: JsObject) if obj.select("resources").asOpt[JsArray].isDefined       =>
        val options = obj.select("options").asOpt[JsObject].getOrElse(Json.obj())
        fromValues(
          obj.select("resources").as[JsArray].value.toSeq.zipWithIndex.map { case (v, idx) => (idx, None, v) },
          options
        )
      case Success(obj: JsObject)                                                           =>
        fromValues(Seq((0, None, obj)), Json.obj())
      case Success(_)                                                                       =>
        PlanInput(
          Seq.empty,
          Seq(PlanInputError(0, None, "the payload must be a json array of entities, an entity or an envelope")),
          Json.obj()
        )
    }
  }

  private def parseNdJson(body: String): PlanInput = {
    val lines   = body.split("\n").toSeq.zipWithIndex.filter(_._1.trim.nonEmpty)
    val results = lines.map { case (line, idx) =>
      Try(Json.parse(line)) match {
        case Success(value) => Right((idx, Some(idx + 1), value))
        case Failure(e)     => Left(PlanInputError(idx, Some(idx + 1), s"the line is not valid json: ${e.getMessage}"))
      }
    }
    val input   = fromValues(results.collect { case Right(v) => v }, Json.obj())
    input.copy(errors = results.collect { case Left(e) => e } ++ input.errors)
  }

  // the documents of a yaml payload, with the line where each starts. The documents holding only comments or blank
  // lines are not documents
  private def yamlDocuments(body: String): Seq[(String, Int)] = {
    val lines                        = body.split("\n", -1).toSeq
    var docs: Seq[(String, Int)]     = Seq.empty
    var current: Seq[String]         = Seq.empty
    var start                        = 1
    lines.zipWithIndex.foreach { case (line, idx) =>
      if (line.trim == "---") {
        docs = docs :+ (current.mkString("\n"), start)
        current = Seq.empty
        start = idx + 2
      } else {
        current = current :+ line
      }
    }
    docs = docs :+ (current.mkString("\n"), start)
    docs.filter { case (doc, _) =>
      doc.linesIterator.exists(line => line.trim.nonEmpty && !line.trim.startsWith("#"))
    }
  }

  private def parseYaml(body: String): PlanInput = {
    val docs    = yamlDocuments(body).zipWithIndex
    val results = docs.map { case ((doc, line), idx) =>
      Yaml.parseSafe(doc) match {
        case Left(e)                => Left(PlanInputError(idx, Some(line), s"the document is not valid yaml: ${e.getMessage}"))
        case Right(arr: JsArray)    =>
          Right(arr.value.toSeq.zipWithIndex.map { case (v, pos) => (idx, Some(line), Some(pos), v) })
        case Right(value)           => Right(Seq((idx, Some(line), None, value)))
      }
    }
    val values  = results.collect { case Right(v) => v }.flatten
    val entries = values.zipWithIndex.map { case ((doc, line, pos, value), index) =>
      PlanInputEntry(index, doc, pos, line, value)
    }
    PlanInput(entries, results.collect { case Left(e) => e }, Json.obj())
  }

  private def fromValues(values: Seq[(Int, Option[Int], JsValue)], options: JsObject): PlanInput = {
    PlanInput(
      values.zipWithIndex.map { case ((doc, line, value), index) => PlanInputEntry(index, doc, None, line, value) },
      Seq.empty,
      options
    )
  }
}

/**
 * An entry of the payload read as a resource: flat (`{"kind": "Route", "id": ..., ...}`) or kubernetes style
 * (`{"apiVersion": "proxy.otoroshi.io/v1", "kind": "Route", "metadata": {"name": ...}, "spec": {...}}`). An entry
 * marked with `"$delete": true` asks for the deletion of the entity
 *
 * @param kind     the kind of the entry, as written
 * @param group    the group of its `apiVersion`, for a kubernetes style entry
 * @param content  the entity
 * @param delete   whether the entry asks for the deletion of the entity
 * @param kubeName the `metadata.name` of a kubernetes style entry, its id when the entity has none
 */
case class ResourceEntry(
    input: PlanInputEntry,
    kind: Option[String],
    group: Option[String],
    content: JsObject,
    delete: Boolean,
    kubeName: Option[String]
)

object ResourceEntry {

  val DeleteMarker = "$delete"

  private def isKubeStyle(obj: JsObject): Boolean =
    obj.select("apiVersion").asOpt[String].isDefined && obj.select("kind").asOpt[String].isDefined &&
    (obj.select("spec").asOpt[JsObject].isDefined || obj.select("metadata").select("name").asOpt[String].isDefined)

  private def deleteMarker(obj: JsObject): Boolean = obj.select(DeleteMarker).asOpt[Boolean].contains(true)

  def from(entry: PlanInputEntry): Either[String, ResourceEntry] = entry.raw match {
    case obj: JsObject if isKubeStyle(obj) =>
      val spec = obj.select("spec").asOpt[JsObject].getOrElse(Json.obj())
      Right(
        ResourceEntry(
          input = entry,
          kind = obj.select("kind").asOpt[String],
          group = obj.select("apiVersion").asOpt[String].map(_.split("/").head).filter(_.nonEmpty),
          content = spec - DeleteMarker,
          delete = deleteMarker(obj) || deleteMarker(spec),
          kubeName = obj.select("metadata").select("name").asOpt[String].filter(_.trim.nonEmpty)
        )
      )
    case obj: JsObject                     =>
      Right(
        ResourceEntry(
          input = entry,
          kind = obj.select("kind").asOpt[String],
          group = None,
          content = obj - DeleteMarker,
          delete = deleteMarker(obj),
          kubeName = None
        )
      )
    case _                                 => Left("an entry must be a json object")
  }
}
