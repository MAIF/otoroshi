package otoroshi.next.catalogs

import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import otoroshi.actions.ApiActionContext
import otoroshi.api.{GenericResourceAccessApiWithState, Resource, ResourceVersion}
import otoroshi.env.Env
import otoroshi.models.{ApiKey, BackOfficeUser, EntityLocation, EntityLocationSupport}
import otoroshi.next.extensions.*
import otoroshi.script.{Job, JobContext, JobId, JobInstantiation, JobKind, JobStarting, JobVisibility}
import otoroshi.security.IdGenerator
import otoroshi.storage.{BasicStore, RedisLike, RedisLikeStore}
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{RequestHeader, Result, Results}

import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class RemoteCatalogScheduling(
    enabled: Boolean = false,
    kind: JobKind = JobKind.ScheduledEvery,
    instantiation: JobInstantiation = JobInstantiation.OneInstancePerOtoroshiInstance,
    initialDelay: Option[FiniteDuration] = None,
    interval: Option[FiniteDuration] = None,
    cronExpression: Option[String] = None,
    deployArgs: JsObject = Json.obj()
) {
  def json: JsValue = Json.obj(
    "enabled"         -> enabled,
    "kind"            -> kind.name,
    "instantiation"   -> instantiation.name,
    "initial_delay"   -> initialDelay.map(_.toMillis).map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull).asValue,
    "interval"        -> interval.map(_.toMillis).map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull).asValue,
    "cron_expression" -> cronExpression.map(JsString.apply).getOrElse(JsNull).asValue,
    "deploy_args"     -> deployArgs
  )
}

object RemoteCatalogScheduling {
  val default = RemoteCatalogScheduling()
  val format  = new Format[RemoteCatalogScheduling] {
    override def reads(json: JsValue): JsResult[RemoteCatalogScheduling] = Try {
      RemoteCatalogScheduling(
        enabled = (json \ "enabled").asOpt[Boolean].getOrElse(false),
        kind = json.select("kind").asOpt[String].map(JobKind.apply).getOrElse(JobKind.ScheduledEvery),
        instantiation = json
          .select("instantiation")
          .asOpt[String]
          .map(JobInstantiation.apply)
          .getOrElse(JobInstantiation.OneInstancePerOtoroshiInstance),
        initialDelay = json.select("initial_delay").asOpt[Long].map(_.millis),
        interval = json.select("interval").asOpt[Long].map(_.millis),
        cronExpression = json.select("cron_expression").asOpt[String],
        deployArgs = json.select("deploy_args").asOpt[JsObject].getOrElse(Json.obj())
      )
    } match {
      case Failure(e)   => JsError(e.getMessage)
      case Success(cfg) => JsSuccess(cfg)
    }

    override def writes(o: RemoteCatalogScheduling): JsValue = o.json
  }
}

// a rule on the kinds of entities a catalog deploys. a kind is written as the plural name of its resource (`routes`),
// its kind (`Route`), with its group (`proxy.otoroshi.io/routes`, `proxy.otoroshi.io/Route`) or as a pattern (`*`,
// `proxy.otoroshi.io/*`, `*-plugins`). a kind is deployed when it matches one of the included patterns and none of the
// excluded ones
case class RemoteCatalogKindsRule(include: Seq[String] = Seq("*"), exclude: Seq[String] = Seq.empty) {
  def allows(resource: Resource): Boolean = {
    include.exists(p => RemoteCatalogKinds.matches(p, resource)) &&
    !exclude.exists(p => RemoteCatalogKinds.matches(p, resource))
  }
  def json: JsObject = Json.obj("include" -> include, "exclude" -> exclude)
}

object RemoteCatalogKindsRule {
  val everything: RemoteCatalogKindsRule = RemoteCatalogKindsRule()
}

// the kinds of entities a catalog deploys, globally and by location: the rules of the locations (`<organization>` or
// `<organization>/<team>`, patterns too) only narrow the global one. an entity is deployed when the global rule allows
// its kind, and the rule of every location pattern matching its location allows it too. the catalog neither writes nor
// deletes (except when undeployed) the entities it does not deploy
case class RemoteCatalogKinds(
    global: RemoteCatalogKindsRule = RemoteCatalogKindsRule.everything,
    locations: Map[String, RemoteCatalogKindsRule] = Map.empty
) {
  def allowsKind(resource: Resource): Boolean                         = global.allows(resource)
  def allows(resource: Resource, location: EntityLocation): Boolean = {
    global.allows(resource) && locations.forall { case (pattern, rule) =>
      !RemoteCatalogKinds.appliesTo(pattern, location) || rule.allows(resource)
    }
  }
  def json: JsObject                                                   =
    global.json ++ Json.obj("locations" -> JsObject(locations.view.mapValues(_.json).toSeq))
}

object RemoteCatalogKinds {

  val everything: RemoteCatalogKinds = RemoteCatalogKinds()

  private def names(resource: Resource): Seq[String] = Seq(
    resource.pluralName,
    resource.kind,
    s"${resource.group}/${resource.pluralName}",
    s"${resource.group}/${resource.kind}"
  ).map(_.toLowerCase)

  def matches(pattern: String, resource: Resource): Boolean = {
    val p = pattern.toLowerCase.trim
    p == "*" || names(resource).exists(n => otoroshi.utils.RegexPool(p).matches(n))
  }

  // an entity located in every organization or every team (`*`) is in all of them: every rule naming one applies to it,
  // applying more rules only narrows what is deployed
  private def valueMatches(pattern: String, value: String): Boolean = {
    val p = pattern.toLowerCase.trim
    value == "*" || p == "*" || otoroshi.utils.RegexPool(p).matches(value.toLowerCase.trim)
  }

  def appliesTo(pattern: String, location: EntityLocation): Boolean = {
    pattern.split("/", 2).toSeq match {
      case Seq(tenant)       => valueMatches(tenant, location.tenant.value)
      case Seq(tenant, team) =>
        valueMatches(tenant, location.tenant.value) &&
        (location.teams.isEmpty || location.teams.exists(t => valueMatches(team, t.value)))
      case _                 => false
    }
  }

  // a pattern that cannot be compiled is refused when the catalog is read, rather than failing every deploy
  private def checked(pattern: String): String = {
    Try(otoroshi.utils.RegexPool(pattern.toLowerCase.trim)) match {
      case Failure(_) => throw new IllegalArgumentException(s"'$pattern' is not a valid pattern")
      case Success(_) => pattern
    }
  }

  // a list is an array of strings, or a single string
  private def list(json: JsValue, name: String): Option[Seq[String]] = (json \ name).toOption match {
    case None | Some(JsNull) => None
    case Some(JsString(one)) => Some(Seq(one))
    case Some(arr: JsArray)  => Some(arr.value.toSeq.map(_.as[String]))
    case Some(_)             => throw new IllegalArgumentException(s"'$name' must be an array of kinds of entities")
  }

  private def readRule(json: JsValue): RemoteCatalogKindsRule = {
    if (!json.isInstanceOf[JsObject]) throw new IllegalArgumentException("a rule of kinds must be an object")
    RemoteCatalogKindsRule(
      include = list(json, "include").getOrElse(Seq("*")).map(checked),
      exclude = list(json, "exclude").getOrElse(Seq.empty).map(checked)
    )
  }

  // a catalog whose kinds cannot be read is refused: it is not deployed rather than deploying every kind
  val format: Format[RemoteCatalogKinds] = new Format[RemoteCatalogKinds] {
    override def writes(o: RemoteCatalogKinds): JsValue             = o.json
    override def reads(json: JsValue): JsResult[RemoteCatalogKinds] = Try {
      RemoteCatalogKinds(
        global = readRule(json),
        locations = (json \ "locations").toOption match {
          case None | Some(JsNull) => Map.empty
          case Some(obj: JsObject) =>
            obj.value.toMap.map { case (location, rule) =>
              location.split("/", 2).foreach(checked)
              (location, readRule(rule))
            }
          case Some(_)             => throw new IllegalArgumentException("'locations' must be an object")
        }
      )
    } match {
      case Failure(e)     => JsError(s"bad kinds of entities: ${e.getMessage}")
      case Success(kinds) => JsSuccess(kinds)
    }
  }
}

case class RemoteCatalog(
    location: EntityLocation,
    id: String,
    name: String,
    description: String,
    tags: Seq[String],
    metadata: Map[String, String],
    enabled: Boolean,
    sourceKind: String,
    sourceConfig: JsObject,
    scheduling: RemoteCatalogScheduling,
    testDeployArgs: JsObject,
    kinds: RemoteCatalogKinds = RemoteCatalogKinds.everything
) extends EntityLocationSupport {
  override def internalId: String               = id
  override def json: JsValue                    = RemoteCatalog.format.writes(this)
  override def theName: String                  = name
  override def theDescription: String           = description
  override def theTags: Seq[String]             = tags
  override def theMetadata: Map[String, String] = metadata
}

object RemoteCatalog {
  def template(): RemoteCatalog = RemoteCatalog(
    location = EntityLocation.default,
    id = s"remote-catalog_${IdGenerator.uuid}",
    name = "New Remote Catalog",
    description = "New Remote Catalog",
    metadata = Map.empty,
    tags = Seq.empty,
    enabled = true,
    sourceKind = "http",
    sourceConfig = Json.obj(),
    scheduling = RemoteCatalogScheduling.default,
    testDeployArgs = Json.obj()
  )
  val format                    = new Format[RemoteCatalog] {
    override def writes(o: RemoteCatalog): JsValue             = o.location.jsonWithKey ++ Json.obj(
      "id"               -> o.id,
      "name"             -> o.name,
      "description"      -> o.description,
      "metadata"         -> o.metadata,
      "tags"             -> JsArray(o.tags.map(JsString.apply)),
      "enabled"          -> o.enabled,
      "source_kind"      -> o.sourceKind,
      "source_config"    -> o.sourceConfig,
      "scheduling"       -> o.scheduling.json,
      "test_deploy_args" -> o.testDeployArgs,
      "kinds"            -> o.kinds.json
    )
    override def reads(json: JsValue): JsResult[RemoteCatalog] = Try {
      RemoteCatalog(
        location = otoroshi.models.EntityLocation.readFromKey(json),
        id = (json \ "id").as[String],
        name = (json \ "name").as[String],
        description = (json \ "description").asOpt[String].getOrElse("--"),
        metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
        enabled = (json \ "enabled").asOpt[Boolean].getOrElse(true),
        sourceKind = (json \ "source_kind").asOpt[String].getOrElse("http"),
        sourceConfig = (json \ "source_config").asOpt[JsObject].getOrElse(Json.obj()),
        scheduling = (json \ "scheduling")
          .asOpt[JsObject]
          .flatMap(o => RemoteCatalogScheduling.format.reads(o).asOpt)
          .getOrElse(RemoteCatalogScheduling.default),
        testDeployArgs = (json \ "test_deploy_args").asOpt[JsObject].getOrElse(Json.obj()),
        // every kind without kinds, like before. kinds that cannot be read fail the whole catalog
        kinds = (json \ "kinds").toOption match {
          case None | Some(JsNull) => RemoteCatalogKinds.everything
          case Some(value)         => RemoteCatalogKinds.format.reads(value).get
        }
      )
    } match {
      case Failure(ex)    => JsError(ex.getMessage)
      case Success(value) => JsSuccess(value)
    }
  }
}

trait RemoteCatalogDataStore extends BasicStore[RemoteCatalog]

class KvRemoteCatalogDataStore(extensionId: AdminExtensionId, redisCli: RedisLike, _env: Env)
    extends RemoteCatalogDataStore
    with RedisLikeStore[RemoteCatalog] {
  override def fmt: Format[RemoteCatalog]              = RemoteCatalog.format
  override def redisLike(using env: Env): RedisLike = redisCli
  override def key(id: String): String                 =
    s"${_env.storageRoot}:extensions:${extensionId.cleanup}:remote-catalogs:$id"
  override def extractId(value: RemoteCatalog): String = value.id
}

class RemoteCatalogAdminExtensionDatastores(env: Env, extensionId: AdminExtensionId) {
  val remoteCatalogsDatastore: RemoteCatalogDataStore =
    new KvRemoteCatalogDataStore(extensionId, env.datastores.redis, env)

  // the host keys a git catalog got from the ssh servers it connected to, as the lines of a known_hosts file. They are
  // in the datastore to outlive the files of the instance
  private def knownHostsKey(catalogId: String): String =
    s"${env.storageRoot}:extensions:${extensionId.cleanup}:remote-catalogs-known-hosts:$catalogId"

  def knownHosts(catalogId: String)(using ec: ExecutionContext): Future[Option[String]] =
    env.datastores.rawDataStore.get(knownHostsKey(catalogId))(using ec, env).map(_.map(_.utf8String))

  def setKnownHosts(catalogId: String, hosts: String)(using ec: ExecutionContext): Future[Boolean] =
    env.datastores.rawDataStore.set(knownHostsKey(catalogId), ByteString(hosts), None)(using ec, env)
}

class RemoteCatalogAdminExtensionState(env: Env) {

  private val catalogs = new UnboundedTrieMap[String, RemoteCatalog]()

  def catalog(id: String): Option[RemoteCatalog] = catalogs.get(id)
  def allCatalogs(): Seq[RemoteCatalog]          = catalogs.values.toSeq

  private[catalogs] def updateCatalogs(values: Seq[RemoteCatalog]): Unit = {
    catalogs.addAll(values.map(v => (v.id, v))).remAll(catalogs.keySet.toSeq.diff(values.map(_.id)))
  }
}

class RemoteCatalogAdminExtension(val env: Env) extends CoreAdminExtension {

  private lazy val logger = Logger("otoroshi-remote-catalogs-extension")

  private[catalogs] lazy val datastores = new RemoteCatalogAdminExtensionDatastores(env, id)
  private[catalogs] lazy val states     = new RemoteCatalogAdminExtensionState(env)
  private[catalogs] val handledJobs     = new UnboundedTrieMap[String, Job]()

  val engine = new RemoteCatalogEngine(env)

  override def id: AdminExtensionId = AdminExtensionId("otoroshi.extensions.RemoteCatalogs")

  override def name: String = "Otoroshi Remote Catalogs extension"

  override def description: Option[String] = "Otoroshi Remote Catalogs extension".some

  override def enabled: Boolean = true

  override def start(): Unit = {
    CatalogSources.initDefaults()
  }

  override def stop(): Unit = ()

  override def syncStates(): Future[Unit] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val ev: otoroshi.env.Env = env
    for {
      configs <- datastores.remoteCatalogsDatastore.findAllAndFillSecrets()
    } yield {
      states.updateCatalogs(configs)
      startJobsIfNeeded(configs)
      ()
    }
  }

  override def frontendExtensions(): Seq[AdminExtensionFrontendExtension] = Seq(
    AdminExtensionFrontendExtension("/__otoroshi_assets/javascripts/extensions/catalogs.js")
  )

  override def entities(): Seq[AdminExtensionEntity[EntityLocationSupport]] = {
    Seq(
      AdminExtensionEntity(
        Resource(
          "RemoteCatalog",
          "remote-catalogs",
          "remote-catalog",
          "catalogs.otoroshi.io",
          ResourceVersion("v1", true, false, true),
          GenericResourceAccessApiWithState[RemoteCatalog](
            RemoteCatalog.format,
            classOf[RemoteCatalog],
            id => datastores.remoteCatalogsDatastore.key(id),
            c => datastores.remoteCatalogsDatastore.extractId(c),
            json => json.select("id").asString,
            () => "id",
            tmpl = (v, p, _ctx) => RemoteCatalog.template().json,
            stateAll = () => states.allCatalogs(),
            stateOne = id => states.catalog(id),
            stateUpdate = values => states.updateCatalogs(values)
          )
        )
      )
    )
  }

  override def adminApiRoutes(): Seq[AdminExtensionAdminApiRoute] = {
    Seq(
      AdminExtensionAdminApiRoute(
        method = "POST",
        path = "/api/extensions/remote-catalogs/_deploy",
        wantsBody = true,
        handle = (ctx, req, apikey, optBody) =>
          handleDeploy(optBody, canApiWriteCatalog(req, apikey), apiTrigger(req, apikey))
      ),
      AdminExtensionAdminApiRoute(
        method = "POST",
        path = "/api/extensions/remote-catalogs/_test",
        wantsBody = true,
        handle = (ctx, req, apikey, optBody) =>
          handleTest(optBody, canApiWriteCatalog(req, apikey), apiTrigger(req, apikey))
      ),
      AdminExtensionAdminApiRoute(
        method = "POST",
        path = "/api/extensions/remote-catalogs/_undeploy",
        wantsBody = true,
        handle = (ctx, req, apikey, optBody) =>
          handleUndeploy(optBody, canApiWriteCatalog(req, apikey), apiTrigger(req, apikey))
      )
    )
  }

  override def backofficeAuthRoutes(): Seq[AdminExtensionBackofficeAuthRoute] = Seq(
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/remote-catalogs/_deploy",
      wantsBody = true,
      handle = (ctx, req, user, body) => handleDeploy(body, canUserWriteCatalog(user), uiTrigger(req, user))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/remote-catalogs/_test",
      wantsBody = true,
      handle = (ctx, req, user, body) => handleTest(body, canUserWriteCatalog(user), uiTrigger(req, user))
    ),
    AdminExtensionBackofficeAuthRoute(
      method = "POST",
      path = "/extensions/remote-catalogs/_undeploy",
      wantsBody = true,
      handle = (ctx, req, user, body) => handleUndeploy(body, canUserWriteCatalog(user), uiTrigger(req, user))
    )
  )

  // deploying a catalog creates and deletes any entity it describes, and its sources can run commands: super admins
  // only, for now
  private def canUserWriteCatalog(user: Option[BackOfficeUser])(catalog: RemoteCatalog): Boolean = {
    user.exists(_.rights.superAdmin(using env))
  }

  private def canApiWriteCatalog(req: RequestHeader, apikey: ApiKey)(catalog: RemoteCatalog): Boolean = {
    ApiActionContext(apikey, req.withBody(())).userIsSuperAdmin(using env)
  }

  // the admin api call, its api key and the admin it was made for (the backoffice calls the admin api for its users)
  private def apiTrigger(req: RequestHeader, apikey: ApiKey): RemoteCatalogTrigger = {
    val ctx = ApiActionContext(apikey, req.withBody(()))
    RemoteCatalogTrigger.api(apikey, ctx.user(using env), ctx.from(using env), ctx.ua)
  }

  private def uiTrigger(req: RequestHeader, user: Option[BackOfficeUser]): RemoteCatalogTrigger =
    RemoteCatalogTrigger.ui(user, req.theIpAddress(using env), req.theUserAgent)

  private def handleDeploy(
      optBody: Option[Source[ByteString, ?]],
      canWrite: RemoteCatalog => Boolean,
      trigger: RemoteCatalogTrigger
  ): Future[Result] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    implicit val ev: otoroshi.env.Env = env
    optBody match {
      case None       => Results.BadRequest(Json.obj("error" -> "no body")).vfuture
      case Some(body) =>
        body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
          val payload  = bodyRaw.utf8String.parseJson
          val catalogs = payload.asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq
          catalogs
            .mapAsync { item =>
              val catalogId = item.select("id").asString
              val args      = item.select("args").asOpt[JsObject].getOrElse(Json.obj())
              states.catalog(catalogId) match {
                case None          =>
                  Json.obj("catalog_id" -> catalogId, "error" -> "catalog not found").vfuture
                case Some(catalog) if !canWrite(catalog) =>
                  Json.obj("catalog_id" -> catalogId, "error" -> "You're not authorized here !").vfuture
                case Some(catalog) =>
                  engine.deploy(catalog, args, trigger).map {
                    case Left(err)     => Json.obj("catalog_id" -> catalogId, "error" -> err)
                    case Right(report) => report.json
                  }
              }
            }
            .map(results => Results.Ok(JsArray(results)))
        }
    }
  }

  private def handleTest(
      optBody: Option[Source[ByteString, ?]],
      canWrite: RemoteCatalog => Boolean,
      trigger: RemoteCatalogTrigger
  ): Future[Result] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    implicit val ev: otoroshi.env.Env = env
    optBody match {
      case None       => Results.BadRequest(Json.obj("error" -> "no body")).vfuture
      case Some(body) =>
        body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
          val payload   = bodyRaw.utf8String.parseJson
          val catalogId = payload.select("id").asString
          val args      = payload.select("args").asOpt[JsObject].getOrElse(Json.obj())
          states.catalog(catalogId) match {
            case None          =>
              Results.NotFound(Json.obj("error" -> "catalog not found")).vfuture
            case Some(catalog) if !canWrite(catalog) =>
              Results.Forbidden(Json.obj("error" -> "You're not authorized here !")).vfuture
            case Some(catalog) =>
              engine.dryRun(catalog, args, trigger).map {
                case Left(err)     => Results.InternalServerError(Json.obj("error" -> err))
                case Right(report) => Results.Ok(report.json)
              }
          }
        }
    }
  }

  private def handleUndeploy(
      optBody: Option[Source[ByteString, ?]],
      canWrite: RemoteCatalog => Boolean,
      trigger: RemoteCatalogTrigger
  ): Future[Result] = {
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    implicit val ev: otoroshi.env.Env = env
    optBody match {
      case None       => Results.BadRequest(Json.obj("error" -> "no body")).vfuture
      case Some(body) =>
        body.runFold(ByteString.empty)(_ ++ _).flatMap { bodyRaw =>
          val payload  = bodyRaw.utf8String.parseJson
          val catalogs = payload.asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq
          catalogs
            .mapAsync { item =>
              val catalogId = item.select("id").asString
              states.catalog(catalogId) match {
                case None          =>
                  Json.obj("catalog_id" -> catalogId, "error" -> "catalog not found").vfuture
                case Some(catalog) if !canWrite(catalog) =>
                  Json.obj("catalog_id" -> catalogId, "error" -> "You're not authorized here !").vfuture
                case Some(catalog) =>
                  engine.undeploy(catalog, trigger).map {
                    case Left(err)     => Json.obj("catalog_id" -> catalogId, "error" -> err)
                    case Right(report) => report.json
                  }
              }
            }
            .map(results => Results.Ok(JsArray(results)))
        }
    }
  }

  def startJobsIfNeeded(catalogs: Seq[RemoteCatalog]): Unit = {
    val currentIds: Seq[String] = catalogs.filter(c => c.enabled && c.scheduling.enabled).map { catalog =>
      val actualJob        = new RemoteCatalogJob(catalog.id, catalog.scheduling)
      val uniqueId: String = actualJob.uniqueId.id
      handledJobs.get(uniqueId) match {
        case None                                                             =>
          handledJobs.put(uniqueId, actualJob)
          env.jobManager.registerJob(actualJob)
        // the scheduling of the catalog changed: it is scheduled again with its new settings
        case Some(job: RemoteCatalogJob) if job.settings != catalog.scheduling =>
          handledJobs.put(uniqueId, actualJob)
          env.jobManager.replaceJob(actualJob)
        case _                                                                => ()
      }
      uniqueId
    }
    handledJobs.values.toSeq.foreach { job =>
      val jobId: String = job.uniqueId.id
      if (!currentIds.contains(jobId)) {
        handledJobs.remove(jobId)
        env.jobManager.unregisterJob(job)
      }
    }
  }
}

class RemoteCatalogJob(ref: String, config: RemoteCatalogScheduling) extends Job {

  private val logger = Logger("otoroshi-remote-catalog-job")

  // the settings the job is scheduled with
  def settings: RemoteCatalogScheduling = config

  override def core: Boolean                                               = true
  override def name: String                                                = "Remote Catalog Job"
  override def description: Option[String]                                 = "This job deploys entities from a remote catalog".some
  override def defaultConfig: Option[JsObject]                             = None
  override def visibility: otoroshi.next.plugins.api.NgPluginVisibility    =
    otoroshi.next.plugins.api.NgPluginVisibility.NgUserLand
  override def categories: Seq[otoroshi.next.plugins.api.NgPluginCategory] =
    Seq(otoroshi.next.plugins.api.NgPluginCategory.Custom("Remote Catalogs"))
  override def steps: Seq[otoroshi.next.plugins.api.NgStep]                = Seq(otoroshi.next.plugins.api.NgStep.Job)
  override def jobVisibility: JobVisibility                                = JobVisibility.UserLand
  override def starting: JobStarting                                       = JobStarting.Automatically

  override def uniqueId: JobId                                                 = JobId(s"io.otoroshi.next.catalogs.RemoteCatalogJob#${ref}")
  override def kind: JobKind                                                   = config.kind
  override def instantiation(ctx: JobContext, env: Env): JobInstantiation      = config.instantiation
  override def initialDelay(ctx: JobContext, env: Env): Option[FiniteDuration] = config.initialDelay
  override def interval(ctx: JobContext, env: Env): Option[FiniteDuration]     = config.interval
  override def cronExpression(ctx: JobContext, env: Env): Option[String]       = config.cronExpression
  override def predicate(ctx: JobContext, env: Env): Option[Boolean]           = None

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = Try {
    env.adminExtensions
      .extension[RemoteCatalogAdminExtension]
      .map { ext =>
        ext.states.catalog(ref) match {
          case None          =>
            logger.error(s"No remote catalog found for ${ref}")
            Future.successful(())
          case Some(catalog) =>
            ext.engine.deploy(catalog, config.deployArgs, RemoteCatalogTrigger.cron(uniqueId.id)).map {
              case Left(err)     => logger.error(s"Error deploying remote catalog ${ref}: ${err.stringify}")
              case Right(report) =>
                if (report.results.exists(_.errors.nonEmpty)) {
                  logger.warn(s"Remote catalog ${ref} deployed with some errors: ${report.json.stringify}")
                } else {
                  logger.info(s"Remote catalog ${ref} deployed successfully")
                }
            }
        }
      }
      .getOrElse(Future.successful(()))
  } match {
    case Failure(e) =>
      logger.error("error during remote catalog job run", e)
      FastFuture.successful(())
    case Success(s) => s
  }
}
