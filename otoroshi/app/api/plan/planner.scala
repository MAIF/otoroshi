package otoroshi.api.plan

import otoroshi.actions.ApiActionContext
import otoroshi.api.{GenericApiController, Resource, WriteAction}
import otoroshi.env.Env
import otoroshi.models.{ApiKey, EntityKind, EntityLocation}
import otoroshi.next.extensions.HttpListenerNames
import otoroshi.next.models.Api
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

import java.security.MessageDigest
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * A reference of an entity of a plan, resolved against the entities of the payload and the stored ones
 *
 * @param status stored (exists, untouched by the plan), planned (written by the plan), deleted (deleted by the plan),
 *               missing (exists nowhere), inner (a part of the entity itself), builtin (provided by otoroshi),
 *               available (a plugin found on the classpath), unchecked (computed at runtime, or a pattern),
 *               unavailable (the kind is not served by this instance)
 * @param action the action of the plan on the entity it points to, when the plan writes it
 */
case class ResolvedReference(
    ref: EntityReference,
    status: String,
    action: Option[String] = None,
    message: Option[String] = None
) {
  def json: JsValue = Json.obj("path" -> ref.path, "id" -> ref.id, "status" -> status) ++
    ref.target.json.asObject ++
    action.map(a => Json.obj("action" -> a)).getOrElse(Json.obj()) ++
    message.map(m => Json.obj("message" -> m)).getOrElse(Json.obj())
}

/**
 * An entry of the payload, and what the plan does with it
 *
 * @param kind     the `<group>/<kind>` of its resource, or the kind as written when it is unknown
 * @param action   create, update, unchanged or delete: what the plan does when the entry holds no error
 * @param content  the entity of the entry, with its id
 * @param planned  the entity as it would be written (read by its format, through its write checks)
 * @param stored   the stored entity, as the admin api answers it
 * @param diff     the differences between the stored entity and the planned one
 */
case class PlannedEntity(
    origin: JsObject,
    resource: Option[Resource] = None,
    kind: Option[String] = None,
    id: Option[String] = None,
    delete: Boolean = false,
    action: Option[String] = None,
    content: Option[JsObject] = None,
    planned: Option[JsValue] = None,
    stored: Option[JsValue] = None,
    diff: Seq[PlanDiff.Operation] = Seq.empty,
    references: Seq[ResolvedReference] = Seq.empty,
    referencedBy: Seq[JsValue] = Seq.empty,
    errors: Seq[PlanIssue] = Seq.empty,
    warnings: Seq[PlanIssue] = Seq.empty,
    secretsReadable: Boolean = true
) {

  lazy val canonicalKind: Option[String] = kind.map(ReferenceKinds.canonical)
  lazy val key: Option[(String, String)] = for { k <- canonicalKind; i <- id } yield (k, i)
  lazy val label: String                 = s"${kind.getOrElse("?")}:${id.getOrElse("?")}"

  def error(issue: PlanIssue): PlannedEntity   = copy(errors = errors :+ issue)
  def warning(issue: PlanIssue): PlannedEntity = copy(warnings = warnings :+ issue)
  def at(level: IssueLevel, issue: PlanIssue): PlannedEntity = level match {
    case IssueLevel.Error  => error(issue)
    case IssueLevel.Warn   => warning(issue)
    case IssueLevel.Ignore => this
  }

  // the entity as best known: the planned one, the one of the entry, the stored one
  lazy val bestJson: Option[JsValue] = planned.orElse(content).orElse(stored)

  lazy val refused: Boolean = errors.exists(e => e.stage == "rights" || e.stage == "ownership")

  lazy val status: String =
    if (refused) "refused"
    else if (errors.nonEmpty) "invalid"
    else if (warnings.nonEmpty) "warning"
    else "ok"

  // written or deleted by an apply
  lazy val writes: Boolean = errors.isEmpty && action.exists(a => a == "create" || a == "update" || a == "delete")

  def json(options: PlanOptions): JsValue = {
    val located = bestJson.map(j => EntityLocation.readFromKey(j).json)
    val name    = bestJson.flatMap(j =>
      j.select("name").asOpt[String].orElse(j.select("clientName").asOpt[String]).orElse(j.select("username").asOpt[String])
    )
    def owner(json: Option[JsValue]): JsValue =
      json.flatMap(_.select("metadata").select("created_by").asOpt[String]).map(JsString.apply).getOrElse(JsNull)
    origin ++ Json.obj(
      "kind"     -> kind.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "id"       -> id.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "name"     -> name.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "action"   -> action.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "status"   -> status,
      "location" -> located.getOrElse(JsNull).as[JsValue],
      "owner"    -> Json.obj("stored" -> owner(stored), "planned" -> owner(planned.orElse(content))),
      "diff"     -> JsArray(PlanDiff.json(diff, options.showSecrets && secretsReadable)),
      "references"    -> JsArray(references.map(_.json)),
      "referenced_by" -> JsArray(referencedBy),
      "errors"        -> JsArray(errors.map(_.json)),
      "warnings"      -> JsArray(warnings.map(_.json))
    )
  }
}

/**
 * The plan of a payload: what an apply would do with each of its entries, in which order, and what prevents it
 */
case class ResourcesPlan(
    options: PlanOptions,
    inputErrors: Seq[PlanInputError],
    entities: Seq[PlannedEntity],
    order: Seq[PlannedEntity],
    hash: String
) {

  lazy val valid: Boolean = inputErrors.isEmpty && entities.forall(_.errors.isEmpty)

  def summary: JsValue = {
    val healthy = entities.filter(_.errors.isEmpty)
    def count(action: String): Int = healthy.count(_.action.contains(action))
    Json.obj(
      "documents" -> (entities.map(_.origin.select("document").asOpt[Int]).flatten ++ inputErrors.map(_.document)).distinct.size,
      "entities"  -> entities.size,
      "create"    -> count("create"),
      "update"    -> count("update"),
      "unchanged" -> count("unchanged"),
      "delete"    -> count("delete"),
      "invalid"   -> entities.count(_.status == "invalid"),
      "refused"   -> entities.count(_.status == "refused"),
      "errors"    -> (inputErrors.size + entities.map(_.errors.size).sum),
      "warnings"  -> entities.map(_.warnings.size).sum
    )
  }

  def json(mode: String, applied: Boolean, apply: Option[JsValue]): JsValue = Json.obj(
    "mode"      -> mode,
    "valid"     -> valid,
    "applied"   -> applied,
    "plan_hash" -> hash,
    "options"   -> options.json,
    "summary"   -> summary,
    "errors"    -> JsArray(inputErrors.map(_.json)),
    "entities"  -> JsArray(entities.map(_.json(options))),
    "order"     -> JsArray(order.map(e => JsString(s"${e.action.getOrElse("?")} ${e.label}")))
  ) ++ apply.map(a => Json.obj("apply" -> a)).getOrElse(Json.obj())
}

/**
 * Computes the plan of a payload of entities for the caller of the admin api: nothing is written. Each entry goes
 * through the same checks as a write of the generic admin api (rights, format, write checks), plus the json schema of
 * its entity, the fields its format ignores, and its references to other entities. The stored entities are read from
 * the datastore, the proxy state lagging behind it.
 */
class ResourcesPlanner(ctx: ApiActionContext[?], options: PlanOptions)(using env: Env) {

  private given ec: ExecutionContext = env.otoroshiExecutionContext

  private lazy val resources: Seq[Resource] =
    env.allResources.resources.filter(r => r.version.served && r.access != null)

  private val storedCache = new TrieMap[String, Future[Map[String, JsValue]]]()

  private def resourceOf(kind: String): Option[Resource] = {
    val canonical = ReferenceKinds.canonical(kind)
    resources.find(_.groupKind == canonical).orElse(resources.find(_.groupKind == kind))
  }

  // the stored entities of a kind, by id
  private def storedOf(resource: Resource): Future[Map[String, JsValue]] = {
    storedCache.getOrElseUpdate(
      ReferenceKinds.canonical(resource.groupKind),
      resource.access
        .findAll(resource.version.name)
        .map { all =>
          all.flatMap { json =>
            Try(resource.access.extractIdJson(json)).toOption.filter(_.nonEmpty).map(id => (id, json))
          }.toMap
        }
        .recover { case _ => Map.empty[String, JsValue] }
    )
  }

  private def storedOfKind(kind: String): Future[Map[String, JsValue]] =
    resourceOf(kind).map(storedOf).getOrElse(Map.empty[String, JsValue].vfuture)

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // rights, the same as the generic admin api

  private def roleAllowed(resource: Resource): Boolean = {
    GenericApiController.resourcesRole.get((resource.group, resource.pluralName)) match {
      case None                                => true
      case Some(_) if env.bypassUserRightsCheck => true
      case Some(checker)                       =>
        ctx.backOfficeUser match {
          case Left(_)           => false
          case Right(None)       => true
          case Right(Some(user)) => checker.canPerform(user, ctx.currentTenant)
        }
    }
  }

  private def canWriteStored(resource: Resource, stored: JsValue): Boolean = {
    ctx.canUserWriteJson(stored, EntityKind.of(resource)) && (ctx.backOfficeUser match {
      case Right(Some(user)) => user.rights.superAdmin || !resource.access.grantsMoreThan(stored, user)
      case _                 => true
    })
  }

  private def canRead(resource: Resource, json: JsValue): Boolean = ctx.canUserReadJson(json, EntityKind.of(resource))

  // the secrets of a stored apikey are shown to the callers that can read them only, like the generic admin api does
  private def secretsReadable(resource: Resource, stored: Option[JsValue]): Boolean = stored match {
    case Some(old) if resource.groupKind == ReferenceKinds.Apikey =>
      ApiKey._fmt.reads(old).asOpt.forall(apikey => ctx.canUserReadApikeySecret(apikey))
    case _                                                        => true
  }

  // an entity stored where the caller cannot read it: the plan tells nothing about it
  private def unreadable(entity: PlannedEntity): PlannedEntity =
    entity.error(PlanIssue("rights", "an entity with this id is stored where the caller cannot read it"))

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // ownership: an entity a remote catalog or an outside tool manages as code is not taken over

  private def owner(json: JsValue): Option[String] =
    json
      .select("metadata")
      .select("created_by")
      .asOpt[String]
      .filter(o => o.startsWith("remote_catalog=") || o.startsWith(Api.externalToolPrefix))

  private def ownership(entity: PlannedEntity, stored: JsValue, written: Option[JsValue]): PlannedEntity = {
    owner(stored) match {
      case Some(o) if !options.takeover && written.flatMap(_.select("metadata").select("created_by").asOpt[String]) != Some(o) =>
        entity.error(
          PlanIssue(
            "ownership",
            s"the stored entity is managed as code by '$o': use takeover=true to ${if (written.isEmpty) "delete" else "write"} it anyway"
          )
        )
      case _ => entity
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // comparisons

  // what the comparisons leave aside: the timestamps every write stamps, and the inline backend of a route that uses a
  // stored one (its format fills it with the stored backend)
  private def comparable(kind: String, json: JsValue): JsValue = {
    val noStamps = GenericApiController.withoutStamps(json)
    def withoutInlineBackend(route: JsValue): JsValue = route match {
      case obj: JsObject if obj.select("backend_ref").asOpt[String].exists(_.nonEmpty) => obj - "backend"
      case other                                                                     => other
    }
    kind match {
      case ReferenceKinds.Route         => withoutInlineBackend(noStamps)
      case ReferenceKinds.RouteTemplate =>
        noStamps match {
          case obj: JsObject if obj.select("route").isDefined =>
            obj ++ Json.obj("route" -> withoutInlineBackend(obj.select("route").as[JsValue]))
          case other                                          => other
        }
      case _                            => noStamps
    }
  }

  private val topLevelMarkers = Set("kind", "apiVersion")

  // the fields of the entry its format ignores: missing from the entity read and written back by the format
  private def ignoredFields(raw: JsValue, normalized: JsValue, pointer: String): Seq[PlanIssue] = (raw, normalized) match {
    case (r: JsObject, n: JsObject) =>
      r.fields.toSeq.flatMap {
        case (k, _) if pointer.isEmpty && topLevelMarkers.contains(k) => Seq.empty
        case (_, JsNull)                                             => Seq.empty
        case (k, v)                                                  =>
          val path = s"$pointer/${ReferencePath.escape(k)}"
          n.value.get(k) match {
            case None     =>
              Seq(
                PlanIssue(
                  "unknown_fields",
                  s"the field '$k' is not part of the entity: its format ignores it, or reads it under another name",
                  Some(path)
                )
              )
            case Some(nv) => ignoredFields(v, nv, path)
          }
      }
    case (r: JsArray, n: JsArray)   =>
      if (n.value.size < r.value.size) {
        Seq(
          PlanIssue(
            "unknown_fields",
            s"${r.value.size - n.value.size} of the ${r.value.size} items are dropped by the format of the entity",
            Some(pointer)
          )
        )
      } else if (n.value.size == r.value.size) {
        r.value.zip(n.value).zipWithIndex.flatMap { case ((rv, nv), idx) => ignoredFields(rv, nv, s"$pointer/$idx") }.toSeq
      } else Seq.empty
    case _                          => Seq.empty
  }

  private def ignoredBackend(kind: String, raw: JsValue): Seq[PlanIssue] = {
    def check(route: JsValue, pointer: String): Seq[PlanIssue] =
      if (
        route.select("backend_ref").asOpt[String].exists(_.nonEmpty) &&
        route.select("backend").select("targets").asOpt[JsArray].exists(_.value.nonEmpty)
      )
        Seq(
          PlanIssue(
            "unknown_fields",
            "the backend of the route is ignored: the route uses the stored backend of its backend_ref",
            Some(s"$pointer/backend")
          )
        )
      else Seq.empty
    kind match {
      case ReferenceKinds.Route         => check(raw, "")
      case ReferenceKinds.RouteTemplate => check(raw.select("route").asOpt[JsValue].getOrElse(JsNull), "/route")
      case _                            => Seq.empty
    }
  }

  private def errorMessage(err: JsValue): String = err match {
    case JsString(str) => str
    case obj: JsObject =>
      obj
        .select("error_description")
        .asOpt[String]
        .orElse(obj.select("error").asOpt[String])
        .orElse(obj.select("message").asOpt[String])
        .getOrElse((obj - "http_status_code").stringify)
    case other         => other.stringify
  }

  private def formatIssues(error: JsError): Seq[PlanIssue] = error.errors.toSeq.flatMap { case (path, errors) =>
    val pointer = path.toString
    errors.map(e =>
      PlanIssue("format", (e.message +: e.args.map(_.toString)).mkString(" ").trim, Some(pointer).filter(_.nonEmpty))
    )
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // entries

  private def resolveKind(entry: ResourceEntry): Either[String, Resource] = {
    entry.kind.map(_.trim).filter(_.nonEmpty) match {
      case None       => Left("the entry has no kind")
      case Some(kind) =>
        val (group, name) =
          if (kind.contains("/")) (kind.split("/").headOption, kind.split("/").last) else (entry.group, kind)
        val candidates    = resources
          .filter(r => group.forall(_ == r.group))
          .filter(r => r.kind == name || r.pluralName == name || r.singularName == name)
          .distinctBy(_.groupKind)
        candidates match {
          case Seq()    => Left(s"unknown kind '$kind'")
          case Seq(one) => Right(one)
          case many     =>
            many.filter(_.kind == name) match {
              case Seq(one) => Right(one)
              case _        =>
                Left(s"the kind '$kind' is ambiguous: use one of ${many.map(_.groupKind).mkString(", ")}")
            }
        }
    }
  }

  private def idOf(resource: Resource, entry: ResourceEntry): Option[String] =
    Try(resource.access.extractIdJson(entry.content)).toOption
      .flatMap(Option.apply)
      .map(_.trim)
      .filter(_.nonEmpty)
      .orElse(entry.kubeName.map(_.trim))

  // the kind and the id of an entry
  private def identify(input: PlanInputEntry): PlannedEntity = {
    val base = PlannedEntity(origin = input.origin)
    ResourceEntry.from(input) match {
      case Left(error)  => base.error(PlanIssue("kind", error))
      case Right(entry) =>
        resolveKind(entry) match {
          case Left(error)     => base.copy(kind = entry.kind, delete = entry.delete).error(PlanIssue("kind", error))
          case Right(resource) =>
            val withKind = base.copy(resource = resource.some, kind = resource.groupKind.some, delete = entry.delete)
            idOf(resource, entry) match {
              case None     =>
                withKind.error(
                  PlanIssue(
                    "id",
                    s"the entity has no id (field '${resource.access.idFieldName()}'): a plan only handles entities with an id, so that applying it twice does the same"
                  )
                )
              case Some(id) =>
                withKind.copy(
                  id = id.some,
                  content = (entry.content ++ Json.obj(resource.access.idFieldName() -> id)).some
                )
            }
        }
    }
  }

  private def planDelete(entity: PlannedEntity, resource: Resource, id: String): Future[PlannedEntity] = {
    storedOf(resource).map { stored =>
      stored.get(id) match {
        case None                                         =>
          entity
            .copy(action = "unchanged".some)
            .warning(PlanIssue("delete", s"there is no ${resource.singularName} '$id' to delete"))
        case Some(old) if !canRead(resource, old)         => unreadable(entity)
        case Some(old)                                    =>
          val withStored = entity.copy(stored = old.some, action = "delete".some)
          val checked    = Seq[PlannedEntity => PlannedEntity](
            e => if (resource.access.canDelete) e else e.error(PlanIssue("rights", s"the ${resource.kind} entities cannot be deleted")),
            e => if (roleAllowed(resource)) e else e.error(PlanIssue("rights", s"deleting a ${resource.singularName} needs a role the caller does not have")),
            e => if (canWriteStored(resource, old)) e else e.error(PlanIssue("rights", "the caller cannot write the stored entity")),
            e => ownership(e, old, None),
            e =>
              resource.groupKind match {
                case ReferenceKinds.Api             =>
                  e.warning(PlanIssue("delete", "deleting an api also deletes its subscriptions and the apikeys minted for them"))
                case ReferenceKinds.ApiSubscription =>
                  e.warning(PlanIssue("delete", "deleting a subscription also revokes its apikeys"))
                case _                              => e
              }
          )
          checked.foldLeft(withStored)((e, f) => f(e))
      }
    }
  }

  private def planWrite(entity: PlannedEntity, resource: Resource, id: String, content: JsObject): Future[PlannedEntity] = {
    storedOf(resource).flatMap {
      case storedMap if storedMap.get(id).exists(old => !canRead(resource, old)) => unreadable(entity).vfuture
      case storedMap => planReadableWrite(entity, resource, id, content, storedMap.get(id))
    }
  }

  private def planReadableWrite(
      entity: PlannedEntity,
      resource: Resource,
      id: String,
      content: JsObject,
      stored: Option[JsValue]
  ): Future[PlannedEntity] = {
    val kind    = resource.groupKind
    val version = resource.version.name
    locally {
      val action = if (stored.isDefined) WriteAction.Update else WriteAction.Create
      val rights = Seq[PlannedEntity => PlannedEntity](
        e => ctx.backOfficeUser match {
          case Left(error) => e.error(PlanIssue("rights", error))
          case Right(_)    => e
        },
        e => if (roleAllowed(resource)) e else e.error(PlanIssue("rights", s"writing a ${resource.singularName} needs a role the caller does not have")),
        e => if (stored.isDefined || resource.access.canCreate) e else e.error(PlanIssue("rights", s"the ${resource.kind} entities cannot be created")),
        e => if (stored.isEmpty || resource.access.canUpdate) e else e.error(PlanIssue("rights", s"the ${resource.kind} entities cannot be updated")),
        e =>
          if (ctx.canUserWriteJson(content, EntityKind.of(resource))) e
          else e.error(PlanIssue("rights", "the caller cannot write the entity at its location", "/_loc".some)),
        e => stored match {
          case Some(old) if !canWriteStored(resource, old) => e.error(PlanIssue("rights", "the caller cannot write the stored entity"))
          case _                                           => e
        },
        e => stored.map(old => ownership(e, old, content.some)).getOrElse(e)
      )
      val checked = rights.foldLeft(entity.copy(stored = stored, secretsReadable = secretsReadable(resource, stored)))((e, f) => f(e))
      val schemaChecked =
        if (options.schema == IssueLevel.Ignore) checked
        else PlanSchemas.validate(resource, content).foldLeft(checked)((e, issue) => e.at(options.schema, issue))
      resource.access.validateToJson(content, resource.singularName, ctx.backOfficeUser, creation = stored.isEmpty) match {
        case error: JsError =>
          schemaChecked.copy(errors = schemaChecked.errors ++ formatIssues(error)).vfuture
        case JsSuccess(_, _) =>
          val normalized    = resource.access.normalized(content)
          val ignored       = ignoredBackend(kind, content) ++ ignoredFields(comparable(kind, content), comparable(kind, normalized), "")
          val fieldsChecked = ignored.foldLeft(schemaChecked)((e, issue) => e.at(options.unknownFields, issue))
          val grantsMore    = (ctx.backOfficeUser, stored) match {
            case (Right(Some(user)), None) if !user.rights.superAdmin => resource.access.grantsMoreThanStored(content, user)
            case _                                                    => false.vfuture
          }
          val refused       = ctx.backOfficeUser match {
            case Right(Some(user)) if !user.rights.superAdmin => resource.access.refusesAuthor(content, stored, user)
            case _                                            => None.vfuture
          }
          grantsMore.zip(refused).flatMap { case (more, refusal) =>
            val allowed = refusal.fold(fieldsChecked)(error => fieldsChecked.error(PlanIssue("rights", error)))
            val granted =
              if (more) allowed.error(PlanIssue("rights", "you can't grant rights you don't have yourself"))
              else allowed
            resource.access
              .checkCreate(version, resource.singularName, id.some, content, action, stored)
              .map {
                case Left(err)      => granted.error(PlanIssue("validation", errorMessage(err)))
                case Right(planned) =>
                  val diff = stored.map(old => PlanDiff.diff(comparable(kind, old), comparable(kind, planned))).getOrElse(Seq.empty)
                  granted.copy(
                    planned = planned.some,
                    diff = diff,
                    action = (if (stored.isEmpty) "create" else if (diff.isEmpty) "unchanged" else "update").some
                  )
              }
              .recover { case e: Throwable =>
                granted.error(PlanIssue("validation", s"the write checks of the entity failed: ${e.getMessage}"))
              }
          }
      }
    }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // references

  private val pluginsCache = new TrieMap[String, Boolean]()

  private def pluginAvailable(id: String): Boolean = pluginsCache.getOrElseUpdate(
    id,
    !env.blacklistedPlugins.contains(id) && Try(env.environment.classLoader.loadClass(id.stripPrefix("cp:"))).isSuccess
  )

  // the listeners otoroshi provides: the standard and experimental ones, and the static ones of its configuration
  private lazy val builtinListeners: Set[String] = {
    val root = env.configurationJson
      .select("otoroshi")
      .select("admin-extensions")
      .select("configurations")
      .select("otoroshi_extensions_httplisteners")
    val fromJson = root
      .select("listeners_json")
      .asOpt[String]
      .flatMap(str => Try(Json.parse(str)).toOption)
      .flatMap(_.asOpt[Seq[JsObject]])
      .getOrElse(Seq.empty)
    val listeners = root.select("listeners").asOpt[Seq[JsObject]].getOrElse(Seq.empty)
    Set(HttpListenerNames.Standard, HttpListenerNames.Experimental) ++
    (fromJson ++ listeners).flatMap(_.select("id").asOpt[String]).map(_.toLowerCase)
  }

  // a value computed at runtime, or a pattern, is not a reference that can be checked
  private def unchecked(id: String): Boolean = id.contains("${") || id == "*"

  private def resolve(
      ref: EntityReference,
      planned: Map[(String, String), PlannedEntity],
      deleted: Map[(String, String), PlannedEntity],
      stored: Map[String, Map[String, JsValue]]
  ): ResolvedReference = {
    def entityStatus(kind: String, id: String, byDn: Boolean): ResolvedReference = {
      val canonical = ReferenceKinds.canonical(kind)
      if (unchecked(id)) ResolvedReference(ref, "unchecked", message = "a value computed at runtime or a pattern".some)
      else if (canonical == ReferenceKinds.HttpListener && builtinListeners.contains(id.toLowerCase))
        ResolvedReference(ref, "builtin")
      else if (resourceOf(canonical).isEmpty)
        ResolvedReference(ref, "unavailable", message = s"the kind $kind is not available on this otoroshi instance".some)
      else if (deleted.contains((canonical, id))) ResolvedReference(ref, "deleted", "delete".some)
      else if (planned.contains((canonical, id))) ResolvedReference(ref, "planned", planned((canonical, id)).action)
      else if (stored.getOrElse(canonical, Map.empty).contains(id)) ResolvedReference(ref, "stored")
      else if (byDn) {
        val plannedCert = planned.collectFirst {
          case ((`canonical`, _), e) if e.bestJson.flatMap(_.select("subject").asOpt[String]).contains(id) => e
        }
        val storedCert  = stored.getOrElse(canonical, Map.empty).values.find(_.select("subject").asOpt[String].contains(id))
        plannedCert
          .map(e => ResolvedReference(ref, "planned", e.action, "found by its subject DN".some))
          .orElse(storedCert.map(_ => ResolvedReference(ref, "stored", message = "found by its subject DN".some)))
          .getOrElse(ResolvedReference(ref, "missing"))
      } else ResolvedReference(ref, "missing")
    }
    ref.target match {
      case ReferenceTarget.Entity(kind, byDn)                      => entityStatus(kind, ref.id, byDn)
      case ReferenceTarget.Plugin if ref.id.startsWith("cp:")      =>
        if (pluginAvailable(ref.id)) ResolvedReference(ref, "available")
        else ResolvedReference(ref, "missing", message = "no plugin with this id on the classpath".some)
      case ReferenceTarget.Plugin                                  => entityStatus(ReferenceKinds.Script, ref.id, byDn = false)
      case ReferenceTarget.Inner(what, ids)                        =>
        if (ids.contains(ref.id)) ResolvedReference(ref, "inner")
        else ResolvedReference(ref, "missing", message = s"not one of the $what".some)
      case ReferenceTarget.ApiPlan(apiId)                          =>
        val key = (ReferenceKinds.Api, apiId)
        val api = planned.get(key).flatMap(_.bestJson).orElse(stored.getOrElse(ReferenceKinds.Api, Map.empty).get(apiId))
        if (unchecked(apiId) || unchecked(ref.id)) ResolvedReference(ref, "unchecked")
        else if (deleted.contains(key)) ResolvedReference(ref, "deleted", "delete".some, s"the api $apiId is deleted by the plan".some)
        else
          api match {
            case None                                                                                     =>
              ResolvedReference(ref, "missing", message = s"the api $apiId does not exist".some)
            case Some(json) if json.select("plans").asOpt[Seq[JsObject]].getOrElse(Seq.empty).exists(_.select("id").asOpt[String].contains(ref.id)) =>
              ResolvedReference(ref, if (planned.contains(key)) "planned" else "stored", planned.get(key).flatMap(_.action))
            case Some(_)                                                                                  =>
              ResolvedReference(ref, "missing", message = s"the api $apiId has no plan '${ref.id}'".some)
          }
    }
  }

  private def describe(ref: ResolvedReference): String = {
    val what = ref.ref.target match {
      case ReferenceTarget.Entity(kind, _) => s"$kind '${ref.ref.id}'"
      case ReferenceTarget.Plugin          => s"plugin '${ref.ref.id}'"
      case ReferenceTarget.ApiPlan(api)    => s"plan '${ref.ref.id}' of the api '$api'"
      case ReferenceTarget.Inner(what, _)  => s"'${ref.ref.id}' (one of the $what)"
    }
    ref.message.map(m => s"$what: $m").getOrElse(what)
  }

  // the issues of the references of an entity
  private def referenceIssues(entity: PlannedEntity): PlannedEntity = entity.references.foldLeft(entity) { (e, ref) =>
    ref.status match {
      case "missing" if ref.ref.fallback.isDefined =>
        e.warning(PlanIssue("references", s"${describe(ref)} does not exist: ${ref.ref.fallback.get}", ref.ref.path.some))
      case "missing"                               =>
        e.at(options.missingRefs, PlanIssue("references", s"${describe(ref)} does not exist and is not in the plan", ref.ref.path.some))
      case "deleted"                               =>
        e.at(options.danglingRefs, PlanIssue("references", s"${describe(ref)} is deleted by the plan", ref.ref.path.some))
      case "unavailable"                           =>
        e.warning(PlanIssue("references", describe(ref), ref.ref.path.some))
      case _                                       => e
    }
  }

  private def targetsOf(refs: Seq[EntityReference]): Set[String] = refs.flatMap {
    case EntityReference(_, ReferenceTarget.Entity(kind, _), _, _)  => Seq(ReferenceKinds.canonical(kind))
    case EntityReference(_, ReferenceTarget.Plugin, id, _) if !id.startsWith("cp:") => Seq(ReferenceKinds.Script)
    case EntityReference(_, ReferenceTarget.ApiPlan(_), _, _)       => Seq(ReferenceKinds.Api)
    case _                                                          => Seq.empty
  }.toSet

  private def withReferences(entities: Seq[PlannedEntity]): Future[Seq[PlannedEntity]] = {
    val planned  = entities.filter(e => !e.delete && e.key.isDefined).flatMap(e => e.key.map(_ -> e)).toMap
    val deleted  = entities.filter(e => e.delete && e.action.contains("delete")).flatMap(e => e.key.map(_ -> e)).toMap
    val found    = entities.map { e =>
      (e, if (e.delete) Seq.empty else (for { k <- e.kind; json <- e.bestJson } yield EntityReferences.of(k, json)).getOrElse(Seq.empty))
    }
    val kinds    = targetsOf(found.flatMap(_._2))
    Future
      .sequence(kinds.toSeq.map(k => storedOfKind(k).map(m => (k, m))))
      .map(_.toMap)
      .flatMap { stored =>
        val resolved = found.map { case (e, refs) =>
          referenceIssues(e.copy(references = refs.map(r => resolve(r, planned, deleted, stored))))
        }
        if (deleted.isEmpty) resolved.vfuture else withReferencedBy(resolved, deleted)
      }
  }

  // the entities left in place that still point to the entities the plan deletes
  private def withReferencedBy(
      entities: Seq[PlannedEntity],
      deleted: Map[(String, String), PlannedEntity]
  ): Future[Seq[PlannedEntity]] = {
    val inPlan = entities.flatMap(_.key).toSet
    Future
      .sequence(resources.distinctBy(r => ReferenceKinds.canonical(r.groupKind)).map(r => storedOf(r).map(m => (r, m))))
      .map { all =>
        // the stored entities the plan neither writes nor deletes
        val fromStore   = all.flatMap { case (resource, byId) =>
          val kind = ReferenceKinds.canonical(resource.groupKind)
          byId.toSeq.filterNot { case (id, _) => inPlan.contains((kind, id)) }.flatMap { case (id, json) =>
            EntityReferences.of(resource.groupKind, json).flatMap { ref =>
              ref.target match {
                case ReferenceTarget.Entity(k, _) if deleted.contains((ReferenceKinds.canonical(k), ref.id)) =>
                  val readable = canRead(resource, json)
                  Seq(
                    (ReferenceKinds.canonical(k), ref.id) -> (Json.obj(
                      "kind"   -> resource.groupKind,
                      "path"   -> ref.path,
                      "stored" -> true
                    ) ++ (if (readable) Json.obj("id" -> id) else Json.obj("id" -> JsNull, "hidden" -> true)))
                  )
                case _                                                                                    => Seq.empty
              }
            }
          }
        }
        // the entities of the plan that point to them
        val fromPlan    = entities.filterNot(_.delete).flatMap { e =>
          e.references.filter(_.status == "deleted").collect { case ResolvedReference(EntityReference(path, ReferenceTarget.Entity(k, _), id, _), _, _, _) =>
            (ReferenceKinds.canonical(k), id) -> Json.obj("kind" -> e.kind, "id" -> e.id, "path" -> path, "stored" -> false)
          }
        }
        val referencing = (fromStore ++ fromPlan).groupBy(_._1).view.mapValues(_.map(_._2)).toMap
        entities.map { e =>
          e.key.filter(_ => e.delete).flatMap(referencing.get) match {
            case Some(refs) if refs.nonEmpty =>
              val left = refs.count(_.select("stored").asOpt[Boolean].contains(true))
              val e2   = e.copy(referencedBy = refs)
              if (left > 0)
                e2.at(options.danglingRefs, PlanIssue("dangling", s"the entity is still referenced by $left stored entit${if (left > 1) "ies" else "y"} the plan leaves in place"))
              else e2
            case _                           => e
          }
        }
      }
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // order

  // the writes first, each after the entities of the plan it points to, then the deletions, each before the entities of
  // the plan it points to. A cycle is broken in the order of the payload
  private def ordered(entities: Seq[PlannedEntity]): Seq[PlannedEntity] = {
    def sort(items: Seq[PlannedEntity], dependencies: PlannedEntity => Set[(String, String)]): Seq[PlannedEntity] = {
      val keys                                = items.flatMap(_.key).toSet
      var remaining                           = items
      var done                                = Set.empty[(String, String)]
      var out                                 = Seq.empty[PlannedEntity]
      while (remaining.nonEmpty) {
        val ready = remaining.filter(e => (dependencies(e).intersect(keys) -- e.key.toSet).subsetOf(done))
        val next  = if (ready.nonEmpty) ready else Seq(remaining.head)
        out = out ++ next
        done = done ++ next.flatMap(_.key)
        remaining = remaining.filterNot(e => next.contains(e))
      }
      out
    }
    def pointsTo(e: PlannedEntity): Set[(String, String)] = e.references.collect {
      case ResolvedReference(EntityReference(_, ReferenceTarget.Entity(k, _), id, _), _, _, _) => (ReferenceKinds.canonical(k), id)
    }.toSet
    val writes    = entities.filter(e => e.writes && !e.delete)
    val deletions = entities.filter(e => e.writes && e.delete)
    // a deletion goes before the deletions of what it points to
    val storedRefs: Map[(String, String), Set[(String, String)]] = deletions.flatMap { e =>
      for { k <- e.kind; json <- e.stored; key <- e.key } yield key -> EntityReferences
        .of(k, json)
        .collect { case EntityReference(_, ReferenceTarget.Entity(t, _), id, _) => (ReferenceKinds.canonical(t), id) }
        .toSet
    }.toMap
    val pointedBy: Map[(String, String), Set[(String, String)]] =
      storedRefs.toSeq.flatMap { case (from, tos) => tos.map(to => (to, from)) }.groupBy(_._1).view.mapValues(_.map(_._2).toSet).toMap
    sort(writes, pointsTo) ++ sort(deletions, e => e.key.flatMap(pointedBy.get).getOrElse(Set.empty))
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // hash

  // what the plan depends on: the entries, the stored entities they replace, and what their references point to
  private def hashOf(entities: Seq[PlannedEntity], inputErrors: Seq[PlanInputError]): String = {
    val canonical = Json.obj(
      "errors"   -> JsArray(inputErrors.map(_.json)),
      "entities" -> JsArray(entities.map { e =>
        Json.obj(
          "kind"       -> e.kind,
          "id"         -> e.id,
          "delete"     -> e.delete,
          "action"     -> e.action,
          "content"    -> e.content,
          "stored"     -> e.stored.map(s => comparable(e.kind.getOrElse(""), s)),
          "references" -> JsArray(e.references.map(r => Json.obj("path" -> r.ref.path, "id" -> r.ref.id, "status" -> r.status))),
          "errors"     -> e.errors.size
        )
      })
    )
    val digest    = MessageDigest.getInstance("SHA-256").digest(canonical.stringify.getBytes("UTF-8"))
    "sha256:" + digest.map("%02x".format(_)).mkString
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  def plan(input: PlanInput): Future[ResourcesPlan] = {
    val identified = input.entries.map(identify)
    // an entity given twice is a mistake: the first one wins
    val deduplicated = identified.foldLeft((Map.empty[(String, String), PlannedEntity], Seq.empty[PlannedEntity])) {
      case ((seen, acc), e) =>
        e.key match {
          case Some(key) if seen.contains(key) =>
            val first = seen(key).origin.select("index").asOpt[Int].getOrElse(0)
            (seen, acc :+ e.error(PlanIssue("duplicate", s"the entity is already given by the entry $first of the payload")))
          case Some(key)                       => (seen + (key -> e), acc :+ e)
          case None                            => (seen, acc :+ e)
        }
    }._2
    Future
      .sequence(deduplicated.map { e =>
        (e.resource, e.id, e.content) match {
          case _ if e.errors.nonEmpty                                => e.vfuture
          case (Some(resource), Some(id), _) if e.delete             => planDelete(e, resource, id)
          case (Some(resource), Some(id), Some(content))             => planWrite(e, resource, id, content)
          case _                                                     => e.vfuture
        }
      })
      .flatMap(withReferences)
      .map { entities =>
        val strict = if (options.strict) entities.map(e => e.copy(errors = e.errors ++ e.warnings, warnings = Seq.empty)) else entities
        ResourcesPlan(options, input.errors, strict, ordered(strict), hashOf(strict, input.errors))
      }
  }
}
