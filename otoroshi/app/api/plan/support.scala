package otoroshi.api.plan

import com.networknt.schema.dialect.{Dialect, Dialects}
import com.networknt.schema.keyword.NonValidationKeyword
import com.networknt.schema.path.PathType
import com.networknt.schema.{InputFormat, Schema, SchemaRegistry, SchemaRegistryConfig}
import otoroshi.api.Resource
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * What a check of a plan does when it finds something: fail the plan, warn, or say nothing
 */
sealed trait IssueLevel {
  def name: String
}

object IssueLevel {
  case object Error  extends IssueLevel { val name = "error"  }
  case object Warn   extends IssueLevel { val name = "warn"   }
  case object Ignore extends IssueLevel { val name = "ignore" }

  def parse(value: String): Option[IssueLevel] = value.trim.toLowerCase match {
    case "error" | "fail"           => Some(Error)
    case "warn" | "warning"         => Some(Warn)
    case "ignore" | "off" | "none"  => Some(Ignore)
    case _                          => None
  }
}

/**
 * The options of a plan, given in the query string or in the `options` of the json envelope (the query string wins)
 *
 * @param missingRefs   a reference to an entity that is neither in the payload nor stored
 * @param danglingRefs  a reference to an entity the plan deletes, and the deletion of an entity still referenced
 * @param schema        a violation of the json schema of the entity
 * @param unknownFields a field the format of the entity ignores
 * @param takeover      writes and deletes the entities a remote catalog or an outside tool manages as code
 * @param strict        every warning fails the plan
 * @param showSecrets   shows the values of the secrets in the diffs
 * @param planHash      the hash of the plan an apply expects: the apply is refused when the plan changed since
 */
case class PlanOptions(
    missingRefs: IssueLevel = IssueLevel.Error,
    danglingRefs: IssueLevel = IssueLevel.Error,
    schema: IssueLevel = IssueLevel.Warn,
    unknownFields: IssueLevel = IssueLevel.Warn,
    takeover: Boolean = false,
    strict: Boolean = false,
    showSecrets: Boolean = false,
    planHash: Option[String] = None
) {
  def json: JsValue = Json.obj(
    "missing_refs"   -> missingRefs.name,
    "dangling_refs"  -> danglingRefs.name,
    "schema"         -> schema.name,
    "unknown_fields" -> unknownFields.name,
    "takeover"       -> takeover,
    "strict"         -> strict,
    "show_secrets"   -> showSecrets
  ) ++ planHash.map(h => Json.obj("plan_hash" -> h)).getOrElse(Json.obj())
}

object PlanOptions {

  def from(envelope: JsObject, query: Map[String, Seq[String]]): Either[String, PlanOptions] = {
    def value(key: String): Option[String] =
      query.get(key).flatMap(_.lastOption).orElse(envelope.select(key).asOpt[JsValue].collect {
        case JsString(str)   => str
        case JsBoolean(bool) => bool.toString
      })
    def level(key: String, default: IssueLevel): Either[String, IssueLevel] = value(key) match {
      case None    => Right(default)
      case Some(v) => IssueLevel.parse(v).toRight(s"'$v' is not a valid value for '$key': error, warn or ignore")
    }
    def bool(key: String): Either[String, Boolean] = value(key).map(_.trim.toLowerCase) match {
      case None          => Right(false)
      case Some("true")  => Right(true)
      case Some("false") => Right(false)
      case Some(v)       => Left(s"'$v' is not a valid value for '$key': true or false")
    }
    for {
      missingRefs   <- level("missing_refs", IssueLevel.Error)
      danglingRefs  <- level("dangling_refs", IssueLevel.Error)
      schema        <- level("schema", IssueLevel.Warn)
      unknownFields <- level("unknown_fields", IssueLevel.Warn)
      takeover      <- bool("takeover")
      strict        <- bool("strict")
      showSecrets   <- bool("show_secrets")
    } yield PlanOptions(
      missingRefs = missingRefs,
      danglingRefs = danglingRefs,
      schema = schema,
      unknownFields = unknownFields,
      takeover = takeover,
      strict = strict,
      showSecrets = showSecrets,
      planHash = value("plan_hash").map(_.trim).filter(_.nonEmpty)
    )
  }
}

/**
 * Something a check of a plan found about an entity
 *
 * @param stage the check: kind, id, duplicate, rights, ownership, schema, format, unknown_fields, validation,
 *              references, dangling, delete
 * @param path  the json pointer of what it is about in the entity
 */
case class PlanIssue(stage: String, message: String, path: Option[String] = None) {
  def json: JsValue =
    Json.obj("stage" -> stage, "message" -> message) ++ path.map(p => Json.obj("path" -> p)).getOrElse(Json.obj())
}

/**
 * The differences between the stored entity and the one of the plan, as json patch operations (RFC 6902) carrying the
 * value they replace or remove. Arrays of the same size are compared item by item, the others are replaced as a whole
 */
object PlanDiff {

  case class Operation(op: String, path: String, oldValue: Option[JsValue], value: Option[JsValue])

  private val secretKey = "(?i).*(secret|password|passwd|private_?key|privkey|bearer|passphrase).*".r

  private def isSecret(key: String): Boolean = secretKey.matches(key)

  def diff(before: JsValue, after: JsValue, pointer: String = ""): Seq[Operation] = (before, after) match {
    case (b, a) if b == a                                          => Seq.empty
    case (b: JsObject, a: JsObject)                                =>
      val removed = b.keys.toSeq.filterNot(a.keys.contains).map { k =>
        Operation("remove", s"$pointer/${ReferencePath.escape(k)}", b.value.get(k), None)
      }
      val added   = a.keys.toSeq.filterNot(b.keys.contains).map { k =>
        Operation("add", s"$pointer/${ReferencePath.escape(k)}", None, a.value.get(k))
      }
      val changed = a.keys.toSeq.filter(b.keys.contains).flatMap { k =>
        diff(b.value(k), a.value(k), s"$pointer/${ReferencePath.escape(k)}")
      }
      removed ++ changed ++ added
    case (b: JsArray, a: JsArray) if b.value.size == a.value.size =>
      b.value.zip(a.value).zipWithIndex.flatMap { case ((bv, av), idx) => diff(bv, av, s"$pointer/$idx") }.toSeq
    case (b, a)                                                    => Seq(Operation("replace", pointer, Some(b), Some(a)))
  }

  // the values under a key that looks like a secret are masked, at any depth
  private def mask(value: JsValue, secret: Boolean): JsValue = value match {
    case obj: JsObject                        => JsObject(obj.fields.map { case (k, v) => (k, mask(v, secret || isSecret(k))) })
    case arr: JsArray                         => JsArray(arr.value.map(v => mask(v, secret)))
    case JsNull                               => JsNull
    case _ if secret                          => JsString("********")
    case other                                => other
  }

  def json(operations: Seq[Operation], showSecrets: Boolean): Seq[JsValue] = operations.map { op =>
    val secret                     = !showSecrets && op.path.split("/").exists(isSecret)
    def shown(v: JsValue): JsValue = if (showSecrets) v else mask(v, secret)
    Json.obj("op" -> op.op, "path" -> op.path) ++
    op.oldValue.map(v => Json.obj("old_value" -> shown(v))).getOrElse(Json.obj()) ++
    op.value.map(v => Json.obj("value" -> shown(v))).getOrElse(Json.obj())
  }
}

/**
 * The json schemas of the entities (the hand written schemas of the admin api, see OpenApiSchemas), compiled once per
 * resource. They are openapi 3.0 schemas: `nullable` is turned into what a json schema says (a null type, or an anyOf
 * with null), then they are compiled as json schemas (draft 2020-12), the keywords of openapi that do not validate
 * anything left aside
 */
object PlanSchemas {

  private val cache = new TrieMap[String, Option[Schema]]()

  private lazy val dialect: Dialect = Dialect
    .builder(Dialects.getDraft202012)
    .keyword(new NonValidationKeyword("components"))
    .keyword(new NonValidationKeyword("discriminator"))
    .keyword(new NonValidationKeyword("example"))
    .keyword(new NonValidationKeyword("nullable"))
    .keyword(new NonValidationKeyword("xml"))
    .keyword(new NonValidationKeyword("externalDocs"))
    .build()

  // the keywords whose value is not a schema, and the ones whose value maps names to schemas
  private val values     = Set("example", "default", "enum", "const", "required")
  private val schemaMaps = Set("properties", "patternProperties", "$defs", "definitions", "schemas")

  private[plan] def toJsonSchema(schema: JsValue): JsValue = schema match {
    case obj: JsObject =>
      val converted = JsObject(obj.fields.map {
        case (k, v: JsObject) if schemaMaps.contains(k) => (k, JsObject(v.fields.map { case (n, s) => (n, toJsonSchema(s)) }))
        case (k, v) if values.contains(k)               => (k, v)
        case (k, v)                                     => (k, toJsonSchema(v))
      })
      if (converted.value.get("nullable").contains(JsBoolean(true))) {
        val base = converted - "nullable"
        base.value.get("type") match {
          case Some(JsString(tpe)) if base.value.get("$ref").isEmpty =>
            val withNull = base.value.get("enum") match {
              case Some(JsArray(items)) => base ++ Json.obj("enum" -> JsArray(items :+ JsNull))
              case _                    => base
            }
            withNull ++ Json.obj("type" -> Json.arr(tpe, "null"))
          case _                                                   =>
            Json.obj("anyOf" -> Json.arr(Json.obj("type" -> "null"), base))
        }
      } else converted
    case arr: JsArray  => JsArray(arr.value.map(toJsonSchema))
    case other         => other
  }

  private def compile(schema: JsValue): Option[Schema] = Try {
    val config   = SchemaRegistryConfig
      .builder()
      .pathType(PathType.JSON_POINTER)
      .locale(java.util.Locale.ENGLISH)
      .build()
    val registry = SchemaRegistry.withDefaultDialect(dialect, b => b.schemaRegistryConfig(config))
    registry.getSchema(toJsonSchema(schema).stringify, InputFormat.JSON)
  }.toOption

  /**
   * the violations of the schema of the resource by the entity, with their json pointer. A resource without a hand
   * written schema is not checked
   */
  def validate(resource: Resource, json: JsValue): Seq[PlanIssue] = {
    resource.version.schema match {
      case None         => Seq.empty
      case Some(schema) =>
        cache.getOrElseUpdate(s"${resource.groupKind}:${resource.version.name}", compile(schema)) match {
          case None           => Seq.empty
          case Some(compiled) =>
            Try(compiled.validate(json.stringify, InputFormat.JSON).asScala.toSeq).toOption
              .getOrElse(Seq.empty)
              .map { error =>
                val location = Option(error.getInstanceLocation).map(_.toString).getOrElse("")
                PlanIssue("schema", error.getMessage, Some(location).filter(l => l.nonEmpty && l != "/"))
              }
              .distinct
        }
    }
  }
}
