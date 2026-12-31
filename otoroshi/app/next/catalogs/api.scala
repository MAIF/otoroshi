package otoroshi.next.catalogs

import org.apache.commons.codec.binary.Hex
import org.apache.pekko.util.ByteString
import org.joda.time.DateTime
import otoroshi.api.{Resource, WriteAction}
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Audit, AuditEvent}
import otoroshi.models.{ApiKey, BackOfficeUser, EntityLocation, PrivateAppsUser}
import otoroshi.next.models.{Api, NgRoute}
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.crypto.Signatures
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.JsError.toJson
import play.api.libs.json.*
import play.api.mvc.Results
import otoroshi.utils.yaml.Yaml

import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class RemoteEntity(id: String, kind: String, source: String, syncAt: DateTime, content: JsObject)

object RemoteEntity {

  private def isKubeStyle(json: JsObject): Boolean = {
    json.select("apiVersion").asOpt[String].isDefined &&
    json.select("kind").asOpt[String].isDefined &&
    json.select("spec").asOpt[JsObject].isDefined
  }

  private def fromKubeStyle(source: String, json: JsObject): Option[RemoteEntity] = {
    for {
      kind <- json.select("kind").asOpt[String]
      spec <- json.select("spec").asOpt[JsObject]
    } yield {
      val specKind     = spec.select("kind").asOpt[String]
      val resolvedKind = specKind match {
        case Some(sk) if sk == kind || sk.endsWith(s"/$kind") => sk
        case _                                                => kind
      }
      val content      = spec ++ Json.obj("kind" -> resolvedKind)
      val entityId     = content
        .select("id")
        .asOpt[String]
        .orElse(content.select("clientId").asOpt[String])
        .orElse(content.select("serviceId").asOpt[String])
        .getOrElse(resolvedKind + "-" + System.nanoTime())
      RemoteEntity(
        id = entityId,
        kind = resolvedKind,
        source = source,
        syncAt = DateTime.now(),
        content = content
      )
    }
  }

  private def fromFlatJson(source: String, json: JsObject): Option[RemoteEntity] = {
    for {
      entityId <- json
                    .select("id")
                    .asOpt[String]
                    .orElse(json.select("clientId").asOpt[String])
                    .orElse(json.select("serviceId").asOpt[String])
      kind     <- json.select("kind").asOpt[String]
    } yield {
      RemoteEntity(
        id = entityId,
        kind = kind,
        source = source,
        syncAt = DateTime.now(),
        content = json
      )
    }
  }

  def fromJson(source: String, json: JsObject): Option[RemoteEntity] = {
    if (isKubeStyle(json)) fromKubeStyle(source, json)
    else fromFlatJson(source, json)
  }
}

trait CatalogSource {
  def sourceKind: String
  def supportsWebhook: Boolean
  // whether a webhook was sent by somebody who knows the secret: most of the forges sign the body with it
  def webhookVerify(headers: Map[String, String], body: ByteString, secret: String): Boolean =
    WebhookSignature.verify(headers, body, secret)
  def webhookDeploySelect(possibleCatalogs: Seq[RemoteCatalog], payload: JsValue)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Seq[RemoteCatalog]]]
  def webhookDeployExtractArgs(catalog: RemoteCatalog, payload: JsValue)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, JsObject]]
  def fetch(catalog: RemoteCatalog, args: JsObject)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Seq[RemoteEntity]]]
}

object WebhookSignature {

  // github, bitbucket (cloud and server), forgejo and gitea. github also sends a sha1 signature in x-hub-signature,
  // which is not one of these
  private val headerNames = Set("x-hub-signature-256", "x-hub-signature", "x-forgejo-signature", "x-gitea-signature")

  def sign(body: ByteString, secret: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    Hex.encodeHexString(mac.doFinal(body.toArray))
  }

  def verify(headers: Map[String, String], body: ByteString, secret: String): Boolean = {
    lazy val expected = sign(body, secret)
    headers.exists { case (name, value) =>
      headerNames.contains(name.toLowerCase) &&
      Signatures.constantTimeEquals(expected, value.trim.toLowerCase.stripPrefix("sha256="))
    }
  }
}

object CatalogSources {
  private val possibleSources = new UnboundedTrieMap[String, CatalogSource]()

  def initDefaults(): Unit = {
    registerSource("file", new CatalogSourceFile())
    registerSource("http", new CatalogSourceHttp())
    registerSource("github", new CatalogSourceGithub())
    registerSource("gitlab", new CatalogSourceGitlab())
    registerSource("s3", new CatalogSourceS3())
    registerSource("consulkv", new CatalogSourceConsulKv())
    registerSource("bitbucket", new CatalogSourceBitbucket())
    registerSource("bitbucketserver", new CatalogSourceBitbucketServer())
    registerSource("gitea", new CatalogSourceGitea())
    registerSource("forgejo", new CatalogSourceForgejo())
    registerSource("codeberg", new CatalogSourceCodeberg())
    registerSource("git", new CatalogSourceGit())
  }

  def registerSource(name: String, source: CatalogSource): Unit = {
    possibleSources.put(name, source)
  }

  def source(name: String): Option[CatalogSource] = possibleSources.get(name)
}

object RemoteContentParser {

  // content that cannot be parsed is an error, not an empty catalog: the deploy would delete what it holds
  def parse(content: JsValue, sourceName: String, allResources: Seq[Resource]): Either[JsValue, Seq[RemoteEntity]] = {
    content match {
      case obj: JsObject => Right(parseObject(obj, sourceName, allResources))
      case arr: JsArray  => Right(parseArray(arr, sourceName))
      case JsNull        => Right(Seq.empty)
      case _             => Left(Json.obj("error" -> s"Unsupported content format from source $sourceName"))
    }
  }

  def parseRawContent(
      rawContent: String,
      sourceName: String,
      allResources: Seq[Resource]
  ): Either[JsValue, Seq[RemoteEntity]] = {
    Try(Json.parse(rawContent)).toOption match {
      case Some(json) => parse(json, sourceName, allResources)
      case None       =>
        SourceUtils.sequence(
          splitContent(rawContent)
            .filter(_.linesIterator.exists(line => line.trim.nonEmpty && !line.trim.startsWith("#")))
            .map { doc =>
              Yaml.parse(doc) match {
                case Some(json) => parse(json, sourceName, allResources)
                case None       => Left(Json.obj("error" -> s"Cannot parse content from $sourceName as JSON or YAML"))
              }
            }
        )
    }
  }

  private def splitContent(content: String): Seq[String] = {
    var out     = Seq.empty[String]
    var current = Seq.empty[String]
    val lines   = content.split("\n")
    lines.foreach { line =>
      if (line.trim == "---") {
        out = out :+ current.mkString("\n")
        current = Seq.empty[String]
      } else {
        current = current :+ line
      }
    }
    if (current.nonEmpty)
      out = out :+ current.mkString("\n")
    out
  }

  private def parseObject(obj: JsObject, sourceName: String, allResources: Seq[Resource]): Seq[RemoteEntity] = {
    RemoteEntity.fromJson(sourceName, obj).toSeq
  }

  private def parseArray(arr: JsArray, sourceName: String): Seq[RemoteEntity] = {
    arr.value.toSeq.flatMap {
      case obj: JsObject => RemoteEntity.fromJson(sourceName, obj)
      case _             => None
    }
  }
}

// refused holds the entities the catalog does not deploy because of its kinds: they are expected, not errors
case class ReconcileResult(
    entityKind: String,
    created: Int,
    updated: Int,
    deleted: Int,
    errors: Seq[String],
    refused: Seq[String] = Seq.empty
) {
  def json: JsValue = Json.obj(
    "entity_kind" -> entityKind,
    "created"     -> created,
    "updated"     -> updated,
    "deleted"     -> deleted,
    "errors"      -> JsArray(errors.map(JsString.apply)),
    "refused"     -> JsArray(refused.map(JsString.apply))
  )
}

case class DeployReport(catalogId: String, results: Seq[ReconcileResult], timestamp: DateTime) {
  def json: JsValue = Json.obj(
    "catalog_id" -> catalogId,
    "results"    -> JsArray(results.map(_.json)),
    "timestamp"  -> timestamp.toString
  )
}

/**
 * who or what started a deploy, a dry run or an undeploy of a remote catalog, for the audit trail
 *
 * @param source  the admin api (`api`), the backoffice (`ui`), the scheduling of the catalog (`cron`) or a call to a
 *                route that deploys catalogs (`webhook`)
 * @param details what helps to find the trigger again: the job of a scheduling, the route and the plugin of a webhook
 */
case class RemoteCatalogTrigger(
    source: String,
    apiKey: Option[ApiKey] = None,
    user: Option[JsValue] = None,
    from: String = "--",
    ua: String = "--",
    details: JsObject = Json.obj()
)

object RemoteCatalogTrigger {

  val Api     = "api"
  val Ui      = "ui"
  val Cron    = "cron"
  val Webhook = "webhook"

  private def userJson(name: String, email: String, profile: JsValue): JsValue =
    Json.obj("name" -> name, "email" -> email, "profile" -> profile)

  def api(apiKey: ApiKey, user: Option[JsValue], from: String, ua: String): RemoteCatalogTrigger =
    RemoteCatalogTrigger(Api, apiKey.some, user, from, ua)

  def ui(user: Option[BackOfficeUser], from: String, ua: String): RemoteCatalogTrigger =
    RemoteCatalogTrigger(Ui, None, user.map(u => userJson(u.name, u.email, u.profile)), from, ua)

  def cron(jobId: String): RemoteCatalogTrigger =
    RemoteCatalogTrigger(Cron, details = Json.obj("job_id" -> jobId))

  def webhook(
      route: NgRoute,
      plugin: String,
      apiKey: Option[ApiKey],
      user: Option[PrivateAppsUser],
      from: String,
      ua: String
  ): RemoteCatalogTrigger =
    RemoteCatalogTrigger(
      Webhook,
      apiKey,
      user.map(u => userJson(u.name, u.email, u.profile)),
      from,
      ua,
      Json.obj("route_id" -> route.id, "route_name" -> route.name, "plugin" -> plugin)
    )
}

/**
 * a deploy, a dry run or an undeploy of a remote catalog: who started it, from where, and what it did to each kind of
 * entity, or why it failed
 */
case class RemoteCatalogDeployEvent(
    `@id`: String,
    `@env`: String,
    action: String,
    dryRun: Boolean,
    catalog: RemoteCatalog,
    trigger: RemoteCatalogTrigger,
    args: JsObject,
    outcome: Either[JsValue, DeployReport],
    `@timestamp`: DateTime = DateTime.now()
) extends AuditEvent {

  override def `@service`: String   = "Otoroshi"
  override def `@serviceId`: String = "--"

  override def fromOrigin: Option[String]    = Some(trigger.from)
  override def fromUserAgent: Option[String] = Some(trigger.ua)

  override def toJson(using _env: Env): JsValue = {
    val results = outcome.toOption.map(_.results).getOrElse(Seq.empty)
    Json.obj(
      "@id"             -> `@id`,
      "@timestamp"      -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"           -> `@type`,
      "@product"        -> _env.eventsName,
      "@serviceId"      -> `@serviceId`,
      "@service"        -> `@service`,
      "@env"            -> `@env`,
      "audit"           -> "RemoteCatalogDeployEvent",
      "action"          -> action,
      "dry_run"         -> dryRun,
      "trigger"         -> trigger.source,
      "trigger_details" -> trigger.details,
      "user"            -> trigger.user.getOrElse(JsNull).as[JsValue],
      "apiKey"          -> trigger.apiKey.map(_.toJson).getOrElse(JsNull).as[JsValue],
      "from"            -> trigger.from,
      "catalog"         -> Json.obj(
        "id"          -> catalog.id,
        "name"        -> catalog.name,
        "source_kind" -> catalog.sourceKind
      ),
      "args"            -> args,
      "success"         -> outcome.isRight,
      "error"           -> outcome.left.toOption.getOrElse(JsNull).as[JsValue],
      "report"          -> outcome.toOption.map(_.json).getOrElse(JsNull).as[JsValue],
      "created"         -> results.map(_.created).sum,
      "updated"         -> results.map(_.updated).sum,
      "deleted"         -> results.map(_.deleted).sum
    )
  }
}

object RemoteCatalogDeployEvent {
  val Deploy   = "DEPLOY"
  val Undeploy = "UNDEPLOY"
}

class RemoteCatalogEngine(env: Env) {

  private val logger            = Logger("otoroshi-remote-catalog-engine")
  private val deployingCatalogs = new UnboundedTrieMap[String, Boolean]()

  private def findAllResources(): Seq[Resource] = {
    env.allResources.resources ++ env.adminExtensions.resources()
  }

  def deploy(catalog: RemoteCatalog, args: JsObject, trigger: RemoteCatalogTrigger)(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] = audited(RemoteCatalogDeployEvent.Deploy, dryRun = false, catalog, args, trigger) {
    if (deployingCatalogs.contains(catalog.id)) {
      Json.obj("error" -> s"Catalog ${catalog.id} is already being deployed").leftf
    } else {
      deployingCatalogs.put(catalog.id, true)
      logger.info(s"deploying catalog ${catalog.id} / ${catalog.sourceKind}")
      doFetchAndReconcile(catalog, args, dryRun = false, trigger).andThen { case _ =>
        deployingCatalogs.remove(catalog.id)
      }
    }
  }

  // TODO: compute the dry run of a catalog with the plans of the admin api (otoroshi.api.plan.ResourcesPlanner, #3053):
  //  its report would give the diff of each entity, the fields its format ignores, the violations of its json schema and
  //  its references to other entities, instead of counts per kind
  def dryRun(catalog: RemoteCatalog, args: JsObject, trigger: RemoteCatalogTrigger)(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] = audited(RemoteCatalogDeployEvent.Deploy, dryRun = true, catalog, args, trigger) {
    doFetchAndReconcile(catalog, args, dryRun = true, trigger)
  }

  def undeploy(catalog: RemoteCatalog, trigger: RemoteCatalogTrigger)(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] =
    audited(RemoteCatalogDeployEvent.Undeploy, dryRun = false, catalog, Json.obj(), trigger) {
      if (deployingCatalogs.contains(catalog.id)) {
        Json.obj("error" -> s"Catalog ${catalog.id} is currently being deployed").leftf
      } else {
        deployingCatalogs.put(catalog.id, true)
        logger.info(s"undeploying catalog ${catalog.id}")
        doUndeploy(catalog, trigger).andThen { case _ =>
          deployingCatalogs.remove(catalog.id)
        }
      }
    }

  // every deploy, dry run and undeploy ends with an audit event, whatever its outcome
  private def audited(
      action: String,
      dryRun: Boolean,
      catalog: RemoteCatalog,
      args: JsObject,
      trigger: RemoteCatalogTrigger
  )(outcome: => Future[Either[JsValue, DeployReport]])(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] = {
    def send(result: Either[JsValue, DeployReport]): Unit = Audit.send(
      RemoteCatalogDeployEvent(ev.snowflakeGenerator.nextIdStr(), ev.env, action, dryRun, catalog, trigger, args, result)
    )
    Try(outcome) match {
      case Failure(e)      =>
        send(Left(Json.obj("error" -> e.getMessage)))
        Future.failed(e)
      case Success(future) =>
        future.andThen {
          case Success(result) => send(result)
          case Failure(e)      => send(Left(Json.obj("error" -> e.getMessage)))
        }
    }
  }

  // the entities a catalog writes get the audit events of the ones written through the admin api, with the trigger of
  // the deploy as their author
  private def entityAudit(
      catalog: RemoteCatalog,
      trigger: RemoteCatalogTrigger,
      resource: Resource,
      action: String,
      verb: String,
      metadata: JsValue
  )(using ev: Env): Unit = {
    Audit.send(
      AdminApiEvent(
        ev.snowflakeGenerator.nextIdStr(),
        ev.env,
        trigger.apiKey,
        trigger.user,
        s"${action}_${resource.singularName.toUpperCase()}",
        s"Remote catalog ${catalog.id} $verb a ${resource.singularName} (${trigger.source})",
        trigger.from,
        trigger.ua,
        metadata
      )
    )
  }

  private def deletedAudit(catalog: RemoteCatalog, trigger: RemoteCatalogTrigger, resource: Resource, ids: Seq[String])(
      using ev: Env
  ): Unit = {
    ids.foreach { id =>
      entityAudit(catalog, trigger, resource, "DELETE", "deleted", Json.obj("id" -> id, "remote_catalog" -> catalog.id))
    }
  }

  private def doUndeploy(catalog: RemoteCatalog, trigger: RemoteCatalogTrigger)(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] = {
    val metadataKey  = s"remote_catalog=${catalog.id}"
    val allResources = findAllResources()
    allResources
      .mapAsync { resource =>
        Try {
          val allEntities     = resource.access.allJson()
          val managedEntities = allEntities.filter { json =>
            json
              .select("metadata")
              .asOpt[Map[String, String]]
              .exists(_.get("created_by").contains(metadataKey))
          }
          if (managedEntities.isEmpty) {
            ReconcileResult(resource.groupKind, 0, 0, 0, Seq.empty).vfuture
          } else {
            val idsToDelete = managedEntities.map { json =>
              json
                .select("id")
                .asOpt[String]
                .orElse(json.select("clientId").asOpt[String])
                .orElse(json.select("serviceId").asOpt[String])
                .getOrElse("")
            }
            resource.access.deleteMany(resource.version.name, idsToDelete).map { _ =>
              deletedAudit(catalog, trigger, resource, idsToDelete)
              ReconcileResult(resource.groupKind, 0, 0, managedEntities.size, Seq.empty)
            }
          }
        }.getOrElse {
          ReconcileResult(resource.groupKind, 0, 0, 0, Seq(s"Failed to undeploy ${resource.groupKind}")).vfuture
        }
      }
      .map { results =>
        val nonEmpty = results.filter(r => r.deleted > 0 || r.errors.nonEmpty)
        Right(
          DeployReport(
            catalogId = catalog.id,
            results = nonEmpty,
            timestamp = DateTime.now()
          )
        ): Either[JsValue, DeployReport]
      }
  }

  private def doFetchAndReconcile(
      catalog: RemoteCatalog,
      args: JsObject,
      dryRun: Boolean,
      trigger: RemoteCatalogTrigger
  )(using
      ec: ExecutionContext,
      ev: Env
  ): Future[Either[JsValue, DeployReport]] = {
    CatalogSources.source(catalog.sourceKind) match {
      case None         =>
        Json.obj("error" -> s"Unknown source kind: ${catalog.sourceKind}").leftf
      case Some(source) =>
        source.fetch(catalog, args).flatMap {
          case Left(err)       => err.leftf
          case Right(entities) => reconcile(catalog, entities, dryRun, trigger).map(_.right)
        }
    }
  }

  private def reconcile(
      catalog: RemoteCatalog,
      remoteEntities: Seq[RemoteEntity],
      dryRun: Boolean,
      trigger: RemoteCatalogTrigger
  )(using
      ec: ExecutionContext,
      ev: Env
  ): Future[DeployReport] = {
    def matches(entity: RemoteEntity, resource: Resource): Boolean =
      entity.kind == resource.groupKind || entity.kind == resource.kind
    val resources    = findAllResources()
    // kinds without any entity in the source are reconciled too, so the entities the catalog created
    // earlier for those kinds are deleted
    val grouped      = resources.map(resource => (resource, remoteEntities.filter(re => matches(re, resource))))
    val unknownKinds = remoteEntities.filterNot(re => resources.exists(r => matches(re, r))).map(_.kind).distinct
    grouped
      .mapAsync { case (resource, entities) =>
        // the entities of a kind the catalog does not deploy at their location are refused, and reported
        val (allowed, refused) =
          entities.partition(e => catalog.kinds.allows(resource, EntityLocation.readFromKey(e.content)))
        reconcileResource(
          catalog,
          resource.groupKind,
          resource,
          allowed,
          entities.map(_.id).toSet,
          refused,
          dryRun,
          trigger
        ).map(result => (entities, result))
      }
      .map { results =>
        DeployReport(
          catalogId = catalog.id,
          results = results.collect {
            case (entities, result) if entities.nonEmpty || result.deleted > 0 || result.errors.nonEmpty => result
          } ++ unknownKinds.map(kind => ReconcileResult(kind, 0, 0, 0, Seq(s"Unknown resource kind: $kind"))),
          timestamp = DateTime.now()
        )
      }
  }

  // remoteIds are the ids of every entity of the kind in the source, refused ones included: an entity still in the
  // source is never deleted
  private def reconcileResource(
      catalog: RemoteCatalog,
      kind: String,
      resource: Resource,
      entities: Seq[RemoteEntity],
      remoteIds: Set[String],
      refused: Seq[RemoteEntity],
      dryRun: Boolean,
      trigger: RemoteCatalogTrigger
  )(using ec: ExecutionContext, ev: Env): Future[ReconcileResult] = {
    val metadataKey = s"remote_catalog=${catalog.id}"
    var created     = 0
    var updated     = 0
    var errors      = Seq.empty[String]
    var refusals    = refused.map { e =>
      val loc = EntityLocation.readFromKey(e.content)
      s"Entity ${e.id} of kind $kind refused: the catalog does not deploy this kind in ${loc.tenant.value}/${loc.teams.map(_.value).mkString(",")}"
    }
    entities
      .mapAsync { entity =>
        val entityId = entity.id
        val key      = resource.access.key(entityId)
        resource.access.validateToJson(entity.content, resource.singularName, None.right) match {
          case err @ JsError(_)   =>
            errors = errors :+ s"Error upserting entity $entityId of kind $kind: ${Json.stringify(toJson(err))}"
            ().vfuture
          case JsSuccess(body, _) => {
            val enrichedJson = enrichWithMetadata(body.asObject, metadataKey)
            val oldEntity    = resource.access.oneJson(entityId)
            val action       = if (oldEntity.isDefined) WriteAction.Update else WriteAction.Create
            val version      = resource.version.name
            // the location the source gives to an entity is not enough: an entity that already exists where the
            // catalog does not deploy its kind is neither overwritten nor moved
            val oldRefused   =
              oldEntity.exists(old => !catalog.kinds.allows(resource, EntityLocation.readFromKey(old)))
            // an entity an outside tool manages as code is not taken over by a catalog
            val managedBy    = oldEntity
              .flatMap(_.select("metadata").select("created_by").asOpt[String])
              .filter(_.startsWith(Api.externalToolPrefix))
            // a dry run goes through the same checks as a deploy, without writing anything
            val result       =
              if (oldRefused || managedBy.isDefined) Json.obj("error" -> "refused").leftf[JsValue]
              else if (dryRun)
                resource.access.checkCreate(version, resource.singularName, entityId.some, enrichedJson, action, oldEntity)
              else resource.access.create(version, resource.singularName, entityId.some, enrichedJson, action, oldEntity)
            result.map {
              case Left(_) if managedBy.isDefined  =>
                refusals = refusals :+ s"Entity $entityId of kind $kind refused: it is managed by ${managedBy.get}"
              case Left(_) if oldRefused           =>
                val loc = EntityLocation.readFromKey(oldEntity.get)
                refusals =
                  refusals :+ s"Entity $entityId of kind $kind refused: it already exists in ${loc.tenant.value}/${loc.teams.map(_.value).mkString(",")}, where the catalog does not deploy this kind"
              case Left(err)                       =>
                errors = errors :+ s"Error upserting entity $entityId of kind $kind: ${err.stringify}"
              case Right(_) if oldEntity.isDefined =>
                updated += 1
                if (!dryRun) entityAudit(catalog, trigger, resource, "UPDATE", "updated", enrichedJson)
              case Right(_)                        =>
                created += 1
                if (!dryRun) entityAudit(catalog, trigger, resource, "CREATE", "created", enrichedJson)
            }.recover { case e: Throwable =>
              errors = errors :+ s"Error upserting entity $entityId of kind $kind: ${e.getMessage}"
            }
          }
        }
      }
      .flatMap { _ =>
        handleDeletions(catalog, kind, resource, remoteIds, metadataKey, dryRun, trigger).map { deletedCount =>
          ReconcileResult(kind, created, updated, deletedCount, errors, refusals)
        }
      }
  }

  private def handleDeletions(
      catalog: RemoteCatalog,
      kind: String,
      resource: Resource,
      remoteIds: Set[String],
      metadataKey: String,
      dryRun: Boolean,
      trigger: RemoteCatalogTrigger
  )(using ec: ExecutionContext, ev: Env): Future[Int] = {
    Try {
      val allEntities     = resource.access.allJson()
      // the entities of a kind the catalog does not deploy anymore at their location are left as they are
      val managedEntities = allEntities.filter { json =>
        json
          .select("metadata")
          .asOpt[Map[String, String]]
          .exists(_.get("created_by").contains(metadataKey)) &&
        catalog.kinds.allows(resource, EntityLocation.readFromKey(json))
      }
      val toDelete        = managedEntities.filter { json =>
        val entityId = json
          .select("id")
          .asOpt[String]
          .orElse(json.select("clientId").asOpt[String])
          .orElse(json.select("serviceId").asOpt[String])
          .getOrElse("")
        !remoteIds.contains(entityId)
      }
      if (toDelete.isEmpty) {
        0.vfuture
      } else if (dryRun) {
        toDelete.size.vfuture
      } else {
        val idsToDelete = toDelete.map { json =>
          json
            .select("id")
            .asOpt[String]
            .orElse(json.select("clientId").asOpt[String])
            .orElse(json.select("serviceId").asOpt[String])
            .getOrElse("")
        }
        resource.access.deleteMany(resource.version.name, idsToDelete).map { _ =>
          deletedAudit(catalog, trigger, resource, idsToDelete)
          toDelete.size
        }
      }
    }.getOrElse {
      logger.warn(s"Failed to handle deletions for kind $kind, catalog ${catalog.id}")
      0.vfuture
    }
  }

  private def enrichWithMetadata(json: JsObject, metadataKey: String): JsObject = {
    val currentMetadata  = json.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty)
    val enrichedMetadata = currentMetadata + ("created_by" -> metadataKey)
    json ++ Json.obj("metadata" -> enrichedMetadata)
  }
}
