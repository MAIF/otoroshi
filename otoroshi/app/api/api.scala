package otoroshi.api

import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.{Framing, Source}
import org.apache.pekko.util.ByteString
import otoroshi.next.models.{Api, ApiSubscription, RouteTemplate}
import org.apache.commons.lang3.math.NumberUtils
import org.joda.time.DateTime
import otoroshi.actions.{ApiAction, ApiActionContext, ApiActionContextCapable}
import otoroshi.api.DeleteAction.{DeleteAll, DeleteOne}
import otoroshi.auth.AuthModuleConfig
import otoroshi.controllers.HealthController
import otoroshi.env.Env
import otoroshi.events.{AdminApiEvent, Alerts, Audit}
import otoroshi.jobs.updates.SoftwareUpdatesJobs
import otoroshi.models.*
import otoroshi.next.analytics.models.{UserAlert, UserDashboard}
import otoroshi.next.models.{NgRoute, NgRouteComposition, StoredNgBackend}
import otoroshi.next.plugins.api.{
  NgAccessValidator,
  NgBackendCall,
  NgNamedPlugin,
  NgPluginVisibility,
  NgPreRouting,
  NgRequestSink,
  NgRequestTransformer,
  NgRouteMatcher,
  NgTunnelHandler,
  NgWebsocketPlugin
}
import otoroshi.script.Script
import otoroshi.security.IdGenerator
import otoroshi.ssl.Cert
import otoroshi.tcp.TcpService
import otoroshi.utils.JsonValidator
import otoroshi.utils.controllers.GenericAlert
import otoroshi.utils.gzip.GzipConfig
import otoroshi.utils.json.{JsonOperationsHelper, JsonPatchHelpers}
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.yaml.Yaml
import play.api.http.HttpEntity
import play.api.libs.json.*
import play.api.libs.streams.Accumulator
import play.api.mvc.*
import play.core.parsers.FormUrlEncodedParser
import utils.EntityFiltering
import utils.EntityFiltering.PaginatedContent

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}
import org.mindrot.jbcrypt.BCrypt

// the json of the wrapper is the one of the global config, so is its schema
@io.swagger.v3.oas.annotations.media.Schema(implementation = classOf[GlobalConfig])
case class TweakedGlobalConfig(config: GlobalConfig) extends EntityLocationSupport {
  override def location: EntityLocation         = EntityLocation.default
  override def internalId: String               = config.internalId
  override def json: JsValue                    = TweakedGlobalConfig.fmt.writes(this)
  override def theName: String                  = config.theName
  override def theDescription: String           = config.theDescription
  override def theTags: Seq[String]             = config.theTags
  override def theMetadata: Map[String, String] = config.theMetadata
}

object TweakedGlobalConfig {
  val fmt = new Format[TweakedGlobalConfig] {
    // the generic api answers an entity with its id, the global config written alone has none
    override def writes(o: TweakedGlobalConfig): JsValue             = o.config.json.asObject ++ Json.obj("id" -> o.internalId)
    override def reads(json: JsValue): JsResult[TweakedGlobalConfig] =
      GlobalConfig._fmt.reads(json).map(c => TweakedGlobalConfig(c))
  }
}

// the access of the global config: a write that does not have the strict validation of the certificates keeps the
// stored one
class GlobalConfigResourceAccess(env: Env)
    extends GenericResourceAccessApiWithState[TweakedGlobalConfig](
      TweakedGlobalConfig.fmt,
      classOf[TweakedGlobalConfig],
      // the datastore keeps the singleton under one key whatever the id it is given: only its id, and the pattern
      // the list is read with, reach it
      id =>
        if (id == "global" || id == "*") env.datastores.globalConfigDataStore.key(id)
        else s"${env.storageRoot}:config:unknown-global-config:$id",
      c => env.datastores.globalConfigDataStore.extractId(c.config),
      _ => "global",
      () => "id",
      (_v, _p, _ctx) => env.datastores.globalConfigDataStore.template.json,
      canCreate = false,
      canDelete = false,
      canBulk = false,
      stateAll = () => env.proxyState.globalConfig().map(TweakedGlobalConfig.apply).toSeq,
      stateOne = id => if (id == "global") env.proxyState.globalConfig().map(TweakedGlobalConfig.apply) else None,
      stateUpdate = _ => throw new UnsupportedOperationException("...")
    ) {

  // the validation writes the entity again, with a value for the fields it does not have
  override def validateToJson(
      json: JsValue,
      singularName: String,
      f: => Either[String, Option[BackOfficeUser]],
      creation: Boolean = false
  )(using env: Env): JsResult[JsValue] = {
    val validated = super.validateToJson(json, singularName, f, creation)
    if (TlsSettings.hasStrictValidation(json)) validated else validated.map(TlsSettings.withoutStrictValidation)
  }

  private def withStored(version: String, body: JsValue, oldEntity: Option[JsValue])(using
      ec: ExecutionContext,
      env: Env
  ): Future[JsValue] = {
    if (TlsSettings.hasStrictValidation(body)) body.vfuture
    else {
      val stored = if (oldEntity.isDefined) oldEntity.vfuture else findOne(version, "global")
      stored.map(json => TlsSettings.withStoredStrictValidation(body, json))
    }
  }

  override def create(
      version: String,
      singularName: String,
      id: Option[String],
      body: JsValue,
      action: WriteAction,
      oldEntity: Option[JsValue]
  )(using ec: ExecutionContext, env: Env): Future[Either[JsValue, JsValue]] =
    withStored(version, body, oldEntity).flatMap(json => super.create(version, singularName, id, json, action, oldEntity))

  override def checkCreate(
      version: String,
      singularName: String,
      id: Option[String],
      body: JsValue,
      action: WriteAction,
      oldEntity: Option[JsValue]
  )(using ec: ExecutionContext, env: Env): Future[Either[JsValue, JsValue]] =
    withStored(version, body, oldEntity).flatMap(json =>
      super.checkCreate(version, singularName, id, json, action, oldEntity)
    )
}

object ResourceVersion {

  // swagger-scala-module has no scala 3 build, and swagger-core alone does not see the fields of a case class: it
  // does not fail, it silently resolves the class to an (almost) empty schema. so schemas are resolved with a swagger
  // model resolver backed by a copy of the swagger mapper that knows about scala (case class fields, Option,
  // collections). working on a copy leaves the global swagger mapper untouched.
  lazy val modelConverters: io.swagger.v3.core.converter.ModelConverters = {
    val converters = new io.swagger.v3.core.converter.ModelConverters()
    converters.addConverter(
      new io.swagger.v3.core.jackson.ModelResolver(
        io.swagger.v3.core.util.Json
          .mapper()
          .copy()
          .registerModule(com.fasterxml.jackson.module.scala.DefaultScalaModule)
          .addMixIn(classOf[scala.collection.IterableOnce[?]], classOf[IgnoredCollectionProperties])
      )
    )
    converters
  }

  // scala collections expose isEmpty and isTraversableAgain, that jackson sees as bean properties. without this,
  // swagger adds them next to the items of every array and map schema
  @com.fasterxml.jackson.annotation.JsonIgnoreProperties(Array("empty", "traversableAgain"))
  private abstract class IgnoredCollectionProperties
}

case class ResourceVersion(
    name: String,
    served: Boolean,
    deprecated: Boolean,
    storage: Boolean,
    schema: Option[JsValue] = None
) {
  def json: JsValue = Json.obj(
    "name"       -> name,
    "served"     -> served,
    "deprecated" -> deprecated,
    "storage"    -> storage,
    "schema"     -> schema
  )

  def jsonWithSchema(kind: String, clazz: Class[?])(using env: Env): JsValue = Json.obj(
    "name"       -> name,
    "served"     -> served,
    "deprecated" -> deprecated,
    "storage"    -> storage,
    "schema"     -> finalSchema(kind, clazz)
  )

  def finalSchema(kind: String, clazz: Class[?])(using env: Env): JsValue = {
    schema.getOrElse {
      Try {
        env.metrics.withTimer("generate json schema") {
          if (env.logger.isDebugEnabled) env.logger.debug("gen schema for: " + kind + " " + clazz.getName)
          val res = ResourceVersion.modelConverters.readAllAsResolvedSchema(clazz)
          Json.parse(io.swagger.v3.core.util.Json.mapper().writeValueAsString(res))
        }
        //Json.parse(
        //  org.json4s.jackson.JsonMethods.pretty(
        //    fi.oph.scalaschema.SchemaFactory.default.createSchema(clazz).toJson
        //  )
        //)
      } match {
        case Failure(e) => {
          env.logger.error(s"failing reflection on '${kind}'", e)
          Json.obj("type" -> "object", "description" -> s"A resource of kind ${kind}")
        }
        case Success(s) => s
      }
    }
  }
}

object Resource {
  val unknown = Resource(
    kind = "Unknown",
    pluralName = "unknowns",
    singularName = "unknown",
    group = "proxy.otoroshi.io",
    version = ResourceVersion("v1", true, false, true),
    access = null
  )
}

case class Resource(
    kind: String,
    pluralName: String,
    singularName: String,
    group: String,
    version: ResourceVersion,
    access: ResourceAccessApi[?]
) {
  lazy val groupKind = s"${group}/${kind}"
  def json: JsValue  = Json.obj(
    "kind"          -> kind,
    "plural_name"   -> pluralName,
    "singular_name" -> singularName,
    "group"         -> group,
    "version"       -> version.json
  )

  def jsonWithSchema(using env: Env): JsValue = Json.obj(
    "kind"          -> kind,
    "plural_name"   -> pluralName,
    "singular_name" -> singularName,
    "group"         -> group,
    "version"       -> version.jsonWithSchema(kind, access.clazz)
  )
}

sealed trait WriteAction
object WriteAction {
  case object Create extends WriteAction
  case object Update extends WriteAction
}

sealed trait DeleteAction
object DeleteAction {
  case object DeleteOne extends DeleteAction
  case object DeleteAll extends DeleteAction
}

trait ResourceAccessApi[T <: EntityLocationSupport] {

  def clazz: Class[T]
  def format: Format[T]
  def key(id: String): String
  def extractId(value: T): String
  def extractIdJson(value: JsValue): String
  def idFieldName(): String
  def template(version: String, params: Map[String, String], ctx: Option[ApiActionContext[?]] = None): JsValue =
    Json.obj()

  def canRead: Boolean
  def canCreate: Boolean
  def canUpdate: Boolean
  def canDelete: Boolean
  def canBulk: Boolean

  def writeValidation(
      entity: T,
      body: JsValue,
      oldEntity: Option[(T, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, T]] = entity.rightf

  // the checks of writeValidation without its side effects, for the callers that write nothing (dry runs)
  def writeCheck(
      entity: T,
      body: JsValue,
      oldEntity: Option[(T, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, T]] = entity.rightf

  def deleteValidation(
      entity: T,
      body: JsValue,
      singularName: String,
      id: String,
      action: DeleteAction,
      env: Env
  ): Future[Either[JsValue, Unit]] = ().rightf

  // otoroshi admins and apikeys carry the rights of their holder: a user cannot write one with more than it already
  // has, like UsersController.checkNewUserRights and the typed apikeys api, nor rewrite or delete a stored one that
  // has more than it
  def grantsMoreThan(json: JsValue, user: BackOfficeUser)(using env: Env): Boolean = format.reads(json) match {
    case JsSuccess(admin: OtoroshiAdmin, _)     => !user.rights.covers(admin.rights)
    case JsSuccess(policy: UserRightsPolicy, _) => !user.rights.covers(policy.rights)
    case JsSuccess(apikey: ApiKey, _)           => !ApiActionContext.canUserGrantApikeyRights(apikey, user)
    case _                                  => false
  }

  // grantsMoreThan when the entity is created: what the proxy state does not have yet can be left to
  // grantsMoreThanStored
  def grantsMoreThanAtCreation(json: JsValue, user: BackOfficeUser)(using env: Env): Boolean = grantsMoreThan(json, user)

  // what grantsMoreThan cannot tell from the proxy state, which is late on the datastore: read from the datastore,
  // when an entity is created
  def grantsMoreThanStored(json: JsValue, user: BackOfficeUser)(using ec: ExecutionContext, env: Env): Future[Boolean] =
    false.vfuture

  // why the author of a write is refused, whatever its rights on the entity it writes: this entity acts on another one
  // (the api of a subscription, the live entity of a draft), whose rights are checked on the datastore
  def refusesAuthor(json: JsValue, stored: Option[JsValue], user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[String]] = None.vfuture

  def validateToJson(
      json: JsValue,
      singularName: String,
      f: => Either[String, Option[BackOfficeUser]],
      creation: Boolean = false
  )(using
      env: Env
  ): JsResult[JsValue] = {
    def grantsMore(user: BackOfficeUser): Boolean =
      if (creation) grantsMoreThanAtCreation(json, user) else grantsMoreThan(json, user)
    def readEntity(): JsResult[JsValue] = format.reads(json) match {
      case e: JsError             => e
      case JsSuccess(value, path) => JsSuccess(value.json, path)
    }
    f match {
      case Left(err)         => JsError(err)
      case Right(None)       => readEntity()
      case Right(Some(user)) if grantsMore(user) => JsError("you can't grant rights you don't have yourself")
      case Right(Some(user)) if ApiActionContext.writesUnvalidatedAdminApikey(json, singularName, user) =>
        JsError(ApiActionContext.unvalidatedAdminApikeyError)
      case Right(Some(user)) => {
        val envValidators: Seq[JsonValidator]  =
          env.adminEntityValidators.getOrElse("all", Seq.empty[JsonValidator]) ++ env.adminEntityValidators
            .getOrElse(singularName.toLowerCase, Seq.empty[JsonValidator])
        val userValidators: Seq[JsonValidator] =
          user.adminEntityValidators.getOrElse("all", Seq.empty[JsonValidator]) ++ user.adminEntityValidators
            .getOrElse(singularName.toLowerCase, Seq.empty[JsonValidator])
        val validators                         = envValidators ++ userValidators
        val failedValidators                   = validators.filterNot(_.validate(json))
        if (failedValidators.isEmpty) {
          readEntity()
        } else {
          val errors = failedValidators.flatMap(_.error)
          if (errors.isEmpty) {
            JsError("entity validation failed")
          } else {
            JsError(errors.mkString(". "))
          }
        }
      }
    }
  }

  def create(
      version: String,
      singularName: String,
      id: Option[String],
      body: JsValue,
      action: WriteAction,
      oldEntity: Option[JsValue]
  )(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, JsValue]] = {
    val dev   = if (env.isDev) "_dev" else ""
    val resId = id
      .orElse(Try(extractIdJson(body)).toOption)
      .getOrElse(s"${singularName}${dev}_${IdGenerator.uuid}")
    format.reads(body) match {
      case err @ JsError(_)     => Left[JsValue, JsValue](JsError.toJson(err)).vfuture
      case JsSuccess(_value, _) => {
        writeValidation(
          _value,
          body,
          oldEntity.flatMap(oe => format.reads(oe).asOpt.map(v => (v, oe))),
          singularName,
          id,
          action,
          env
        ).flatMap {
          case Left(err)    => err.leftf
          case Right(value) => {
            val idKey     = idFieldName()
            // a creation is stamped as such, through the upsert too
            val updateKey = if (action == WriteAction.Create) "created_at" else "updated_at"
            val finalBody = format
              .writes(value)
              .asObject
              .deepMerge(
                Json.obj(
                  idKey      -> resId,
                  "metadata" -> Json.obj(updateKey -> DateTime.now().toString())
                )
              )
            env.datastores.rawDataStore
              .set(key(resId), finalBody.stringify.byteString, None)
              .map { _ =>
                Right(finalBody)
              }
          }
        }
      }
    }
  }

  // what create would refuse, without writing anything
  def checkCreate(
      version: String,
      singularName: String,
      id: Option[String],
      body: JsValue,
      action: WriteAction,
      oldEntity: Option[JsValue]
  )(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, JsValue]] = {
    format.reads(body) match {
      case err @ JsError(_)     => Left[JsValue, JsValue](JsError.toJson(err)).vfuture
      case JsSuccess(_value, _) =>
        writeCheck(
          _value,
          body,
          oldEntity.flatMap(oe => format.reads(oe).asOpt.map(v => (v, oe))),
          singularName,
          id,
          action,
          env
        ).map(_.map(value => format.writes(value)))
    }
  }

  def findAll(version: String)(using ec: ExecutionContext, env: Env): Future[Seq[JsValue]] = {
    env.datastores.rawDataStore
      .allMatching(key("*"))
      .map { rawItems =>
        rawItems
          .map { bytestring =>
            val json = bytestring.utf8String.parseJson
            format.reads(json)
          }
          .collect { case JsSuccess(value, _) =>
            value
          }
          // .filter { entity =>
          //   if (namespace == "any") true
          //   else if (namespace == "all") true
          //   else if (namespace == "*") true
          //   else entity.location.tenant.value == namespace
          // }
          .map { entity =>
            //entity.json
            format.writes(entity)
          }
      }
  }

  def deleteAll(version: String, singularName: String, canWrite: JsValue => Boolean)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Unit]] = {
    env.datastores.rawDataStore
      .allMatching(key("*"))
      .flatMap { rawItems =>
        val keys = rawItems
          .map { bytestring =>
            val json = bytestring.utf8String.parseJson
            (json, format.reads(json))
          }
          .collect { case (json, JsSuccess(value, _)) =>
            (json, value)
          }
          // .filter { entity =>
          //   if (namespace == "any") true
          //   else if (namespace == "all") true
          //   else if (namespace == "*") true
          //   else entity.location.tenant.value == namespace
          // }
          .filter(e => canWrite(e._1))
          .map { entity =>
            (entity._1, entity._2, key(entity._2.theId))
          }
        keys
          .mapAsync { case (json, entity, key) =>
            deleteValidation(entity, json, singularName, key, DeleteAction.DeleteAll, env).map {
              case Left(err) => Left(err)
              case Right(_)  => Right(key)
            }
          }
          .flatMap { res =>
            val hasErrors = res.exists(_.isLeft)
            if (hasErrors) {
              val errors = res.filter(_.isLeft).map(_.swap.toOption.get)
              val error  = Json.obj("errors" -> JsArray(errors))
              error.leftf
            } else {
              val keys = res.map(_.toOption.get)
              env.datastores.rawDataStore.del(keys).map(_ => ().right)
            }
          }
      }
  }

  def deleteOne(version: String, id: String, singularName: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Unit]] = {
    env.datastores.rawDataStore
      .get(key(id))
      .flatMap {
        case Some(rawItem) =>
          val json = rawItem.utf8String.parseJson
          format.reads(json) match {
            case JsSuccess(entity, _) => {
              //  if namespace == "any" || namespace == "all" || namespace == "*" || entity.location.tenant.value == namespace => {
              val k = key(entity.theId)
              deleteValidation(entity, json, singularName, id, DeleteAction.DeleteOne, env).flatMap {
                case Left(err) => err.leftf
                case Right(_)  => env.datastores.rawDataStore.del(Seq(k)).map(_ => ().right)
              }
            }
            case _                    => ().rightf
          }
        case None          => ().rightf
      }
  }

  // called by deleteMany with the entities it is about to delete, for what has to go with them. When it is not given,
  // the entities are not even read
  def beforeDeleteMany: Option[(Seq[T], Env) => Future[Unit]] = None

  // what the generic api answers of an entity the caller can read: the json as it is, unless the resource hides a part
  // of it from that caller (the credentials of an apikey). Applied before the filters and the projections of a list
  def readableJson(json: JsValue, ctx: ApiActionContextCapable)(using env: Env): JsValue = json

  // no validation as it's only used by kubernetes jobs and remote catalogs
  def deleteMany(version: String, ids: Seq[String])(using
      ec: ExecutionContext,
      env: Env
  ): Future[Unit] = {
    if (ids.nonEmpty) {
      val keys   = ids.map(id => key(id))
      val before = beforeDeleteMany match {
        case None    => ().vfuture
        case Some(f) =>
          env.datastores.rawDataStore.mget(keys).flatMap { items =>
            f(
              items.flatten.map(item => format.reads(item.utf8String.parseJson)).collect { case JsSuccess(e, _) => e },
              env
            )
          }
      }
      before.flatMap(_ => env.datastores.rawDataStore.del(keys).map(_ => ()))
    } else {
      ().vfuture
    }
  }

  def findOne(version: String, id: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[JsValue]] = {
    env.datastores.rawDataStore
      .get(key(id))
      .map {
        case None       => None
        case Some(item) =>
          val json = item.utf8String.parseJson
          format.reads(json) match {
            case JsSuccess(entity, _) =>
              //if namespace == "any" || namespace == "all" || namespace == "*" || entity.location.tenant.value == namespace =>
              //entity.json.some
              format.writes(entity).some
            case _                    => None
          }
      }
  }

  // the json of an entity as findOne answers it: read and written back by the format of the resource
  def normalized(json: JsValue): JsValue = format.reads(json).map(v => format.writes(v)).getOrElse(json)

  def allJson(): Seq[JsValue]                = all().map(v => format.writes(v))   //.map(_.json)
  def oneJson(id: String): Option[JsValue]   = one(id).map(v => format.writes(v)) //.map(_.json)
  def updateJson(values: Seq[JsValue]): Unit = update(
    values.map(v => format.reads(v)).collect { case JsSuccess(v, _) => v }
  )
  def all(): Seq[T]
  def one(id: String): Option[T]
  def update(values: Seq[T]): Unit
}

case class GenericResourceAccessApii[T <: EntityLocationSupport](
    format: Format[T],
    clazz: Class[T],
    keyf: String => String,
    extractIdf: T => String,
    extractIdJsonf: JsValue => String,
    idFieldNamef: () => String,
    tmpl: (String, Map[String, String], Option[ApiActionContext[?]]) => JsValue = (v, p, ctx) => Json.obj(),
    canRead: Boolean = true,
    canCreate: Boolean = true,
    canUpdate: Boolean = true,
    canDelete: Boolean = true,
    canBulk: Boolean = true
) extends ResourceAccessApi[T] {
  override def key(id: String): String                                                                             = keyf.apply(id)
  override def extractId(value: T): String                                                                         = value.theId
  override def extractIdJson(value: JsValue): String                                                               = extractIdJsonf(value)
  override def idFieldName(): String                                                                               = idFieldNamef()
  override def template(version: String, template: Map[String, String], ctx: Option[ApiActionContext[?]]): JsValue =
    tmpl(version, template, ctx)
  override def all(): Seq[T]                                                                                       = throw new UnsupportedOperationException()
  override def one(id: String): Option[T]                                                                          = throw new UnsupportedOperationException()
  override def update(values: Seq[T]): Unit                                                                        = throw new UnsupportedOperationException()
}

case class GenericResourceAccessApiWithState[T <: EntityLocationSupport](
    format: Format[T],
    clazz: Class[T],
    keyf: String => String,
    extractIdf: T => String,
    extractIdJsonf: JsValue => String,
    idFieldNamef: () => String,
    tmpl: (String, Map[String, String], Option[ApiActionContext[?]]) => JsValue = (v, p, ctx) => Json.obj(),
    canRead: Boolean = true,
    canCreate: Boolean = true,
    canUpdate: Boolean = true,
    canDelete: Boolean = true,
    canBulk: Boolean = true,
    stateAll: () => Seq[T],
    stateOne: (String) => Option[T],
    stateUpdate: (Seq[T]) => Unit
) extends ResourceAccessApi[T] {
  override def key(id: String): String               = keyf.apply(id)
  override def extractId(value: T): String           = value.theId
  override def extractIdJson(value: JsValue): String = extractIdJsonf(value)
  override def idFieldName(): String                 = idFieldNamef()
  override def template(
      version: String,
      template: Map[String, String],
      ctx: Option[ApiActionContext[?]] = None
  ): JsValue                                         = tmpl(version, template, ctx)
  override def all(): Seq[T]                         = stateAll()
  override def one(id: String): Option[T]            = stateOne(id)
  override def update(values: Seq[T]): Unit          = stateUpdate(values)
}

case class GenericResourceAccessApiWithStateAndWriteValidation[T <: EntityLocationSupport](
    format: Format[T],
    clazz: Class[T],
    keyf: String => String,
    extractIdf: T => String,
    extractIdJsonf: JsValue => String,
    idFieldNamef: () => String,
    tmpl: (String, Map[String, String], Option[ApiActionContext[?]]) => JsValue = (v, p, ctx) => Json.obj(),
    canRead: Boolean = true,
    canCreate: Boolean = true,
    canUpdate: Boolean = true,
    canDelete: Boolean = true,
    canBulk: Boolean = true,
    stateAll: () => Seq[T],
    stateOne: (String) => Option[T],
    stateUpdate: (Seq[T]) => Unit,
    writeValidator: Function7[T, JsValue, Option[(T, JsValue)], String, Option[String], WriteAction, Env, Future[
      Either[JsValue, T]
    ]] = (ent: T, _: JsValue, _: Option[(T, JsValue)], _: String, _: Option[String], _: WriteAction, _: Env) =>
      ent.rightf,
    deleteValidator: Function6[T, JsValue, String, String, DeleteAction, Env, Future[Either[JsValue, Unit]]] =
      (ent: T, _: JsValue, _: String, _: String, _: DeleteAction, _: Env) => ().rightf,
    // the checks of writeValidator without its side effects, nothing is checked when it is not given
    writeChecker: Function7[T, JsValue, Option[(T, JsValue)], String, Option[String], WriteAction, Env, Future[
      Either[JsValue, T]
    ]] = (ent: T, _: JsValue, _: Option[(T, JsValue)], _: String, _: Option[String], _: WriteAction, _: Env) =>
      ent.rightf
) extends ResourceAccessApi[T] {
  override def key(id: String): String               = keyf.apply(id)
  override def extractId(value: T): String           = value.theId
  override def extractIdJson(value: JsValue): String = extractIdJsonf(value)
  override def idFieldName(): String                 = idFieldNamef()
  override def template(
      version: String,
      template: Map[String, String],
      ctx: Option[ApiActionContext[?]] = None
  ): JsValue                                         = tmpl(version, template, ctx)
  override def all(): Seq[T]                         = stateAll()
  override def one(id: String): Option[T]            = stateOne(id)
  override def update(values: Seq[T]): Unit          = stateUpdate(values)
  override def writeValidation(
      entity: T,
      body: JsValue,
      oldEntity: Option[(T, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, T]] = {
    writeValidator.apply(entity, body, oldEntity, singularName, id, action, env)
  }
  override def writeCheck(
      entity: T,
      body: JsValue,
      oldEntity: Option[(T, JsValue)],
      singularName: String,
      id: Option[String],
      action: WriteAction,
      env: Env
  ): Future[Either[JsValue, T]] = {
    writeChecker.apply(entity, body, oldEntity, singularName, id, action, env)
  }
  override def deleteValidation(
      entity: T,
      body: JsValue,
      singularName: String,
      id: String,
      action: DeleteAction,
      env: Env
  ): Future[Either[JsValue, Unit]] = {
    deleteValidator.apply(entity, body, singularName, id, action, env)
  }
}

// the access of the api subscriptions: what deleteMany deletes without any validation loses its api keys too. A
// subclass rather than a new parameter of the case class, whose constructor the admin extensions are compiled against
class ApiSubscriptionsResourceAccess(env: Env)
    extends GenericResourceAccessApiWithStateAndWriteValidation[ApiSubscription](
      ApiSubscription.format,
      classOf[ApiSubscription],
      env.datastores.apiSubscriptionDataStore.key,
      env.datastores.apiSubscriptionDataStore.extractId,
      json => json.select("id").asString,
      () => "id",
      (_v, _p, _a) => env.datastores.apiSubscriptionDataStore.template(env).json,
      stateAll = () => env.proxyState.allApiSubscriptions(),
      stateOne = id => env.proxyState.apiSubscription(id),
      stateUpdate = seq => env.proxyState.updateApiSubscriptions(seq),
      writeValidator = ApiSubscription.writeValidator,
      deleteValidator = ApiSubscription.deleteValidator,
      writeChecker = ApiSubscription.writeChecker
    ) {
  override def beforeDeleteMany: Option[(Seq[ApiSubscription], Env) => Future[Unit]] =
    Some(ApiSubscription.beforeDeleteMany)

  // a subscription sharing the api key of another one (an alias key) gives the credential of that key access to the api
  // of the subscription: only the users who can write that key write such a subscription
  override def grantsMoreThan(json: JsValue, user: BackOfficeUser)(using env: Env): Boolean =
    ApiSubscription.format.reads(json) match {
      case JsSuccess(subscription, _) => ApiSubscription.sharesMoreThan(subscription, user)
      case _                          => false
    }

  // a credential written a moment ago is not in the proxy state yet: its rights are checked on the datastore
  // (grantsMoreThanStored), a subscription sharing it is not refused before
  override def grantsMoreThanAtCreation(json: JsValue, user: BackOfficeUser)(using env: Env): Boolean =
    ApiSubscription.format.reads(json) match {
      case JsSuccess(subscription, _) => ApiSubscription.sharesMoreThan(subscription, user, creating = true)
      case _                          => false
    }

  // the credential of its owner a subscription shares without naming it ({"shared": true}) is the one of the datastore,
  // the one the validation takes (ApiSubscription.withOwnerCredential): the proxy state may not have it yet
  override def grantsMoreThanStored(json: JsValue, user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Boolean] =
    ApiSubscription.format.reads(json) match {
      case JsSuccess(subscription, _) => ApiSubscription.sharesStoredCredentialMoreThan(subscription, user)
      case _                          => false.vfuture
    }

  override def refusesAuthor(json: JsValue, stored: Option[JsValue], user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[String]] =
    ApiSubscription.format.reads(json) match {
      case JsSuccess(subscription, _) =>
        ApiSubscription.refusesAuthor(
          subscription,
          stored.flatMap(old => ApiSubscription.format.reads(old).asOpt),
          user,
          isDraft = false
        )
      case _                          => None.vfuture
    }
}

// the access of the drafts: the draft of an api, or of a subscription, acts on the live one
class DraftsResourceAccess(env: Env)
    extends GenericResourceAccessApiWithStateAndWriteValidation[Draft](
      Draft.format,
      classOf[Draft],
      env.datastores.draftsDataStore.key,
      env.datastores.draftsDataStore.extractId,
      json => json.select("id").asString,
      () => "id",
      (_v, _p, _ctx) => env.datastores.draftsDataStore.template(env).json,
      stateAll = () => env.proxyState.allDrafts(),
      stateOne = id => env.proxyState.draft(id),
      stateUpdate = seq => env.proxyState.updateDrafts(seq),
      writeValidator = Draft.writeValidator,
      writeChecker = Draft.writeChecker
    ) {
  override def refusesAuthor(json: JsValue, stored: Option[JsValue], user: BackOfficeUser)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[String]] =
    Draft.format.reads(json) match {
      case JsSuccess(draft, _) => Draft.refusesAuthor(draft, stored.flatMap(old => Draft.format.reads(old).asOpt), user)
      case _                   => None.vfuture
    }
}

// the access of the apis: an api deleted without any validation by deleteMany loses what was minted for it too
class ApisResourceAccess(env: Env)
    extends GenericResourceAccessApiWithStateAndWriteValidation[Api](
      Api.format,
      classOf[Api],
      env.datastores.apiDataStore.key,
      env.datastores.apiDataStore.extractId,
      json => json.select("id").asString,
      () => "id",
      (_v, _p, _a) => env.datastores.apiDataStore.template(env).json,
      stateAll = () => env.proxyState.allApis(),
      stateOne = id => env.proxyState.api(id),
      stateUpdate = seq => env.proxyState.updateApis(seq),
      writeValidator = Api.writeValidator,
      deleteValidator = Api.deleteValidator,
      writeChecker = Api.writeChecker
    ) {
  override def beforeDeleteMany: Option[(Seq[Api], Env) => Future[Unit]] = Some(Api.beforeDeleteMany)
}

// the access of the apikeys: the credentials of an apikey are only answered to a caller that could have granted it, and
// an apikey written back with the masked credentials it was read with keeps the ones it has. A subclass rather than a
// new parameter of the case class, whose constructor the admin extensions are compiled against
class ApiKeysResourceAccess(env: Env)
    extends GenericResourceAccessApiWithStateAndWriteValidation[ApiKey](
      ApiKeysResourceAccess.format,
      classOf[ApiKey],
      env.datastores.apiKeyDataStore.key,
      env.datastores.apiKeyDataStore.extractId,
      json => json.select("clientId").asString,
      () => "clientId",
      (v, p, ctx) => env.datastores.apiKeyDataStore.template(env, ctx).json,
      stateAll = () => env.proxyState.allApikeys(),
      stateOne = id => env.proxyState.apikey(id),
      stateUpdate = seq => env.proxyState.updateApikeys(seq),
      writeValidator = (entity, _, oldEntity, _, _, _, env) =>
        ApiKeysResourceAccess.validated(entity, oldEntity.map(_._1))(using env),
      writeChecker = (entity, _, oldEntity, _, _, _, env) =>
        ApiKeysResourceAccess.validated(entity, oldEntity.map(_._1))(using env)
    ) {

  // the generic api deletes the apikeys straight from the datastore: the aliases of the deleted keys go with them, as
  // with the apikeys datastore (KvApiKeyDataStore.deleteByIds)
  override def deleteOne(version: String, id: String, singularName: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Unit]] =
    super.deleteOne(version, id, singularName).flatMap {
      case Right(_) => env.datastores.apiKeyDataStore.deleteAliasesOf(Seq(id)).map(_ => Right(()))
      case left     => left.vfuture
    }

  override def deleteMany(version: String, ids: Seq[String])(using ec: ExecutionContext, env: Env): Future[Unit] =
    super.deleteMany(version, ids).flatMap(_ => env.datastores.apiKeyDataStore.deleteAliasesOf(ids))

  // the deleted keys are not told here: they are the ones that are gone afterwards, and their aliases go with them.
  // An alias whose credential was not there before (an alias restored before its credential) is not one of them: it
  // stays, whoever deletes the keys it can write
  override def deleteAll(version: String, singularName: String, canWrite: JsValue => Boolean)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Either[JsValue, Unit]] =
    env.datastores.apiKeyDataStore.findAll(force = true).flatMap { before =>
      super.deleteAll(version, singularName, canWrite).flatMap {
        case Right(_) =>
          env.datastores.apiKeyDataStore.findAll(force = true).flatMap { after =>
            val remaining = after.map(_.clientId).toSet
            val deleted   = before.map(_.clientId).filterNot(remaining.contains)
            env.datastores.apiKeyDataStore.deleteAliasesOf(deleted).map(_ => Right(()))
          }
        case left     => left.vfuture
      }
    }

  override def readableJson(json: JsValue, ctx: ApiActionContextCapable)(using env: Env): JsValue =
    ApiKey._fmt.reads(json) match {
      case JsSuccess(apikey, _) if ctx.canUserReadApikeySecret(apikey) => json
      // an apikey that cannot be read is answered without anything that could be a credential
      case _                                                            => ApiKey.withoutSecrets(json)
    }
}

object ApiKeysResourceAccess {
  // what the generic api writes: the stored secrets of a key written back masked, and nothing an alias key refuses
  def validated(entity: ApiKey, stored: Option[ApiKey])(using env: Env): Future[Either[JsValue, ApiKey]] =
    ApiKey.aliasWriteError(entity, stored) match {
      case Some(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
      case None        => ApiKey.keepingStoredSecrets(entity, stored).rightf
    }

  // the bearers of an apikey are part of its json in the generic api
  val format: Format[ApiKey] = new Format[ApiKey] {
    override def reads(json: JsValue): JsResult[ApiKey] = ApiKey._fmt.reads(json)
    override def writes(o: ApiKey): JsValue             = o.jsonWithBearer
  }
}

class OtoroshiResources(env: Env) {
  // the resources of otoroshi itself, without any admin extension
  private lazy val nativeResources = Seq(
    ///////
    Resource(
      "Route",
      "routes",
      "route",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[NgRoute](
        NgRoute.fmt,
        classOf[NgRoute],
        env.datastores.routeDataStore.key,
        env.datastores.routeDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        tmpl = (v, p, ctx) => {
          env.datastores.routeDataStore.template(ctx)(using env).json
        },
        stateAll = () => env.proxyState.allRawRoutes(),
        stateOne = id => env.proxyState.rawRoute(id),
        stateUpdate = seq => env.proxyState.updateRawRoutes(seq)
      )
    ),
    Resource(
      "Backend",
      "backends",
      "backend",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[StoredNgBackend](
        StoredNgBackend.format,
        classOf[StoredNgBackend],
        env.datastores.backendsDataStore.key,
        env.datastores.backendsDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.backendsDataStore.template(env, ctx).json,
        stateAll = () => env.proxyState.allStoredBackends(),
        stateOne = id => env.proxyState.storedBackend(id),
        stateUpdate = seq => env.proxyState.updateBackends(seq)
      )
    ),
    Resource(
      "RouteComposition",
      "route-compositions",
      "route-composition",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[NgRouteComposition](
        NgRouteComposition.fmt,
        classOf[NgRouteComposition],
        env.datastores.routeCompositionDataStore.key,
        env.datastores.routeCompositionDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.routeCompositionDataStore.template(env, ctx).json,
        stateAll = () => env.proxyState.allRouteCompositions(),
        stateOne = id => env.proxyState.routeComposition(id),
        stateUpdate = seq => env.proxyState.updateNgSRouteCompositions(seq)
      )
    ),
    //[REMOVE SERVICEDESC] Resource(
    //[REMOVE SERVICEDESC]   "ServiceDescriptor",
    //[REMOVE SERVICEDESC]   "service-descriptors",
    //[REMOVE SERVICEDESC]   "service-descriptor",
    //[REMOVE SERVICEDESC]   "proxy.otoroshi.io",
    //[REMOVE SERVICEDESC]   ResourceVersion("v1", true, false, true),
    //[REMOVE SERVICEDESC]   GenericResourceAccessApiWithState[ServiceDescriptor](
    //[REMOVE SERVICEDESC]     ServiceDescriptor._fmt,
    //[REMOVE SERVICEDESC]     classOf[ServiceDescriptor],
    //[REMOVE SERVICEDESC]     env.datastores.serviceDescriptorDataStore.key,
    //[REMOVE SERVICEDESC]     env.datastores.serviceDescriptorDataStore.extractId,
    //[REMOVE SERVICEDESC]     json => json.select("id").asString,
    //[REMOVE SERVICEDESC]     () => "id",
    //[REMOVE SERVICEDESC]     (v, p, ctx) => env.datastores.serviceDescriptorDataStore.template(env, ctx).json,
    //[REMOVE SERVICEDESC]     stateAll = () => env.proxyState.allServices(),
    //[REMOVE SERVICEDESC]     stateOne = id => env.proxyState.service(id),
    //[REMOVE SERVICEDESC]     stateUpdate = seq => env.proxyState.updateServices(seq)
    //[REMOVE SERVICEDESC]   )
    //[REMOVE SERVICEDESC] ),
    Resource(
      "TcpService",
      "tcp-services",
      "tcp-service",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[TcpService](
        TcpService.fmt,
        classOf[TcpService],
        env.datastores.tcpServiceDataStore.key,
        env.datastores.tcpServiceDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.tcpServiceDataStore.template(env, ctx).json,
        stateAll = () => env.proxyState.allTcpServices(),
        stateOne = id => env.proxyState.tcpService(id),
        stateUpdate = seq => env.proxyState.updateTcpServices(seq)
      )
    ),
    Resource(
      "ErrorTemplate",
      "error-templates",
      "error-templates",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[ErrorTemplate](
        ErrorTemplate.fmt,
        classOf[ErrorTemplate],
        env.datastores.errorTemplateDataStore.key,
        env.datastores.errorTemplateDataStore.extractId,
        json => json.select("serviceId").asString,
        () => "serviceId",
        (v, p, ctx) => env.datastores.errorTemplateDataStore.template(env).json,
        stateAll = () => Seq.empty,
        stateOne = id => env.proxyState.errorTemplate(id),
        stateUpdate = seq => env.proxyState.updateErrorTemplates(seq)
      )
    ),
    //////
    Resource(
      "Apikey",
      "apikeys",
      "apikey",
      "apim.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      new ApiKeysResourceAccess(env)
    ),
    //////
    Resource(
      "Certificate",
      "certificates",
      "certificate",
      "pki.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      // the fields read from the chain are stored as /api/certificates stores them, whatever the write
      GenericResourceAccessApiWithStateAndWriteValidation[Cert](
        Cert._fmt,
        classOf[Cert],
        env.datastores.certificatesDataStore.key,
        env.datastores.certificatesDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) =>
          env.datastores.certificatesDataStore
            .template(ctx)(using env.otoroshiExecutionContext, env)
            .awaitf(10.seconds)(using env.otoroshiExecutionContext)
            .json,
        stateAll = () => env.proxyState.allCertificates(),
        stateOne = id => env.proxyState.certificate(id),
        stateUpdate = seq => env.proxyState.updateCertificates(seq),
        writeValidator = (entity, _, _, _, _, _, _) => Cert.enrichedWhenReadable(entity).rightf,
        writeChecker = (entity, _, _, _, _, _, _) => Cert.enrichedWhenReadable(entity).rightf
      )
    ),
    //////
    Resource(
      "JwtVerifier",
      "jwt-verifiers",
      "jwt-verifier",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[GlobalJwtVerifier](
        GlobalJwtVerifier._fmt,
        classOf[GlobalJwtVerifier],
        env.datastores.globalJwtVerifierDataStore.key,
        env.datastores.globalJwtVerifierDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.globalJwtVerifierDataStore.template(env).json,
        stateAll = () => env.proxyState.allJwtVerifiers(),
        stateOne = id => env.proxyState.jwtVerifier(id),
        stateUpdate = seq => env.proxyState.updateJwtVerifiers(seq)
      )
    ),
    Resource(
      "AuthModule",
      "auth-modules",
      "auth-module",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[AuthModuleConfig](
        AuthModuleConfig._fmt(env),
        classOf[AuthModuleConfig],
        env.datastores.authConfigsDataStore.key,
        env.datastores.authConfigsDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) =>
          env.datastores.authConfigsDataStore.template(p.get("type"), env, ctx)(using env.otoroshiExecutionContext).json,
        stateAll = () => env.proxyState.allAuthModules(),
        stateOne = id => env.proxyState.authModule(id),
        stateUpdate = seq => env.proxyState.updateAuthModules(seq)
      )
    ),
    Resource(
      "AdminSession",
      "admin-sessions",
      "admin-session",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[BackOfficeUser](
        BackOfficeUser.fmt,
        classOf[BackOfficeUser],
        env.datastores.backOfficeUserDataStore.key,
        env.datastores.backOfficeUserDataStore.extractId,
        json => json.select("randomId").asString,
        () => "randomId",
        canCreate = false,
        canUpdate = false,
        stateAll = () => env.proxyState.allBackofficeSessions(),
        stateOne = id => env.proxyState.backofficeSession(id),
        stateUpdate = seq => throw new UnsupportedOperationException("...")
      )
    ),
    Resource(
      "SimpleAdminUser",
      "admins", //"simple-admin-users",
      "admins", //"simple-admin-user",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[SimpleOtoroshiAdmin](
        SimpleOtoroshiAdmin.fmt,
        classOf[SimpleOtoroshiAdmin],
        env.datastores.simpleAdminDataStore.key,
        env.datastores.simpleAdminDataStore.extractId,
        json => json.select("username").asString,
        () => "username",
        // no default password: the admin created from the template as it is would be refused until one is set.
        // rawPassword gives one, hashed, like the template of the legacy api
        tmpl = (v, p, ctx) =>
          env.datastores.simpleAdminDataStore
            .template(env)
            .copy(password = p.get("rawPassword").map(raw => BCrypt.hashpw(raw, BCrypt.gensalt())).getOrElse(""))
            .json,
        canCreate = true,
        canUpdate = false,
        canDelete = true,
        stateAll = () =>
          env.proxyState.allOtoroshiAdmins().collect { case u: SimpleOtoroshiAdmin =>
            u
          },
        stateOne = id =>
          env.proxyState.otoroshiAdmin(id).collect { case u: SimpleOtoroshiAdmin =>
            u
          },
        stateUpdate = seq => throw new UnsupportedOperationException("..."),
        writeValidator = SimpleOtoroshiAdmin.writeValidator
      )
    ),
    Resource(
      "AuthModuleUser",
      "auth-module-users",
      "auth-module-user",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[PrivateAppsUser](
        PrivateAppsUser.fmt,
        classOf[PrivateAppsUser],
        env.datastores.privateAppsUserDataStore.key,
        env.datastores.privateAppsUserDataStore.extractId,
        json => json.select("randomId").asString,
        () => "randomId",
        canCreate = false,
        canUpdate = false,
        stateAll = () => env.proxyState.allPrivateAppsSessions(),
        stateOne = id => env.proxyState.privateAppsSession(id),
        stateUpdate = seq => throw new UnsupportedOperationException("...")
      )
    ),
    Resource(
      "UserRightsPolicy",
      "user-rights-policies",
      "user-rights-policy",
      "security.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithStateAndWriteValidation[UserRightsPolicy](
        UserRightsPolicy.format,
        classOf[UserRightsPolicy],
        env.datastores.userRightsPolicyDataStore.key,
        env.datastores.userRightsPolicyDataStore.extractId,
        // a policy is identified by the email of its user, compared without case
        json => UserRightsPolicy.normalizeEmail(json.select("email").asString),
        () => "email",
        tmpl = (v, p, ctx) => env.datastores.userRightsPolicyDataStore.template(env).json,
        stateAll = () => env.proxyState.allUserRightsPolicies(),
        stateOne = id => env.proxyState.userRightsPolicy(id),
        stateUpdate = seq => env.proxyState.updateUserRightsPolicies(seq),
        writeValidator = UserRightsPolicy.writeValidator,
        deleteValidator = UserRightsPolicy.deleteValidator
      )
    ),
    //////
    Resource(
      "ServiceGroup",
      "service-groups",
      "service-group",
      "organize.otoroshi.io",
      ResourceVersion(
        "v1",
        true,
        false,
        true,
        None
      ),
      GenericResourceAccessApiWithState[ServiceGroup](
        ServiceGroup._fmt,
        classOf[ServiceGroup],
        env.datastores.serviceGroupDataStore.key,
        env.datastores.serviceGroupDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.serviceGroupDataStore.template(env, ctx).json,
        stateAll = () => env.proxyState.allServiceGroups(),
        stateOne = id => env.proxyState.serviceGroup(id),
        stateUpdate = seq => env.proxyState.updateServiceGroups(seq)
      )
    ),
    Resource(
      "Organization",
      "organizations",
      "organization",
      "organize.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[Tenant](
        Tenant.format,
        classOf[Tenant],
        env.datastores.tenantDataStore.key,
        env.datastores.tenantDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.tenantDataStore.template(env).json,
        stateAll = () => env.proxyState.allTenants(),
        stateOne = id => env.proxyState.tenant(id),
        stateUpdate = seq => env.proxyState.updateTenants(seq)
      )
    ),
    Resource(
      "Tenant",
      "tenants",
      "tenant",
      "organize.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[Tenant](
        Tenant.format,
        classOf[Tenant],
        env.datastores.tenantDataStore.key,
        env.datastores.tenantDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.tenantDataStore.template(env).json,
        stateAll = () => env.proxyState.allTenants(),
        stateOne = id => env.proxyState.tenant(id),
        stateUpdate = seq => env.proxyState.updateTenants(seq)
      )
    ),
    Resource(
      "Team",
      "teams",
      "team",
      "organize.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[Team](
        Team.format,
        classOf[Team],
        env.datastores.teamDataStore.key,
        env.datastores.teamDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.teamDataStore.template(TenantId.default).json,
        stateAll = () => env.proxyState.allTeams(),
        stateOne = id => env.proxyState.team(id),
        stateUpdate = seq => env.proxyState.updateTeams(seq)
      )
    ),
    //////
    Resource(
      "DataExporter",
      "data-exporters",
      "data-exporter",
      "events.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[DataExporterConfig](
        DataExporterConfig.format,
        classOf[DataExporterConfig],
        env.datastores.dataExporterConfigDataStore.key,
        env.datastores.dataExporterConfigDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.dataExporterConfigDataStore.template(p.get("type"), ctx).json,
        stateAll = () => env.proxyState.allDataExporters(),
        stateOne = id => env.proxyState.dataExporter(id),
        stateUpdate = seq => env.proxyState.updateDataExporters(seq)
      )
    ),
    //////
    Resource(
      "Script",
      "scripts",
      "script",
      "plugins.otoroshi.io",
      ResourceVersion("v1", served = true, deprecated = true, storage = true),
      GenericResourceAccessApiWithState[Script](
        Script._fmt,
        classOf[Script],
        env.datastores.scriptDataStore.key,
        env.datastores.scriptDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.scriptDataStore.template(env).json,
        stateAll = () => env.proxyState.allScripts(),
        stateOne = id => env.proxyState.script(id),
        stateUpdate = seq => env.proxyState.updateScripts(seq)
      )
    ),
    Resource(
      "WasmPlugin",
      "wasm-plugins",
      "wasm-plugin",
      "plugins.otoroshi.io",
      ResourceVersion("v1", served = true, deprecated = false, storage = true),
      GenericResourceAccessApiWithState[WasmPlugin](
        WasmPlugin.format,
        classOf[WasmPlugin],
        env.datastores.wasmPluginsDataStore.key,
        env.datastores.wasmPluginsDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.wasmPluginsDataStore.template(env, ctx).json,
        stateAll = () => env.proxyState.allWasmPlugins(),
        stateOne = id => env.proxyState.wasmPlugin(id),
        stateUpdate = seq => env.proxyState.updateWasmPlugins(seq)
      )
    ),
    //////
    Resource(
      "GlobalConfig",
      "global-configs",
      "global-config",
      "config.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      new GlobalConfigResourceAccess(env)
    ),
    //////
    Resource(
      "Draft",
      "drafts",
      "draft",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      new DraftsResourceAccess(env)
    ),
    //////
    Resource(
      "Api",
      "apis",
      "api",
      "apis.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      new ApisResourceAccess(env)
    ),
    //////
    Resource(
      "ApiSubscription",
      "apisubscriptions",
      "apisubscription",
      "apis.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      new ApiSubscriptionsResourceAccess(env)
    ),
    //////
    Resource(
      "RouteTemplate",
      "route-templates",
      "route-template",
      "proxy.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[RouteTemplate](
        RouteTemplate.format,
        classOf[RouteTemplate],
        env.datastores.routeTemplateDataStore.key,
        env.datastores.routeTemplateDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.routeTemplateDataStore.template(env).json,
        stateAll = () => env.proxyState.allRouteTemplates(),
        stateOne = id => env.proxyState.routeTemplate(id),
        stateUpdate = seq => env.proxyState.updateRouteTemplates(seq)
      )
    ),
    Resource(
      "UserDashboard",
      "user-dashboards",
      "user-dashboard",
      "analytics.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[UserDashboard](
        UserDashboard.format,
        classOf[UserDashboard],
        env.datastores.userDashboardDataStore.key,
        env.datastores.userDashboardDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.userDashboardDataStore.template(env).json,
        stateAll = () => env.proxyState.allUserDashboards(),
        stateOne = id => env.proxyState.userDashboard(id),
        stateUpdate = seq => env.proxyState.updateUserDashboards(seq)
      )
    ),
    Resource(
      "UserAlert",
      "user-alerts",
      "user-alert",
      "analytics.otoroshi.io",
      ResourceVersion("v1", true, false, true),
      GenericResourceAccessApiWithState[UserAlert](
        UserAlert.format,
        classOf[UserAlert],
        env.datastores.userAlertDataStore.key,
        env.datastores.userAlertDataStore.extractId,
        json => json.select("id").asString,
        () => "id",
        (v, p, ctx) => env.datastores.userAlertDataStore.template(env).json,
        stateAll = () => env.proxyState.allUserAlerts(),
        stateOne = id => env.proxyState.userAlert(id),
        stateUpdate = seq => env.proxyState.updateUserAlerts(seq)
      )
    )
  )

  // every resource carries its hand written schema when it has one (conf/schemas/openapi), read once
  lazy val resources = (nativeResources ++ env.adminExtensions.resources()).map(r => OpenApiSchemas.carriedBy(env, r))

  // the resources of otoroshi and of the admin extensions shipped with it, leaving out the third party extensions
  lazy val coreResources =
    (nativeResources ++ env.adminExtensions.coreResources()).map(r => OpenApiSchemas.carriedBy(env, r))

}

object GenericApiController {

  // resources whose typed controllers require a role on top of the location rights: the generic api requires the same,
  // and so do the plans of the admin api (otoroshi.api.plan)
  val resourcesRole: Map[(String, String), RightsChecker] = Map(
    ("security.otoroshi.io", "admins")            -> RightsChecker.TenantAdminOnly,
    ("security.otoroshi.io", "admin-sessions")    -> RightsChecker.TenantAdminOnly,
    ("security.otoroshi.io", "auth-module-users") -> RightsChecker.TenantAdminOnly,
    // a policy can take rights away from any user, a super admin included: only a super admin writes them
    ("security.otoroshi.io", "user-rights-policies") -> RightsChecker.SuperAdminOnly,
    ("config.otoroshi.io", "global-configs")      -> RightsChecker.SuperAdminOnly,
    // a remote catalog writes any entity it describes, and its sources can run commands
    ("catalogs.otoroshi.io", "remote-catalogs")   -> RightsChecker.SuperAdminOnly
  )

  // whether a write changed the stored entity: the json stored before it and the one it stored, without the timestamps
  // every write stamps. The defaults and the normalisations of the format and of the write validators are covered
  def changed(before: JsValue, after: JsValue): Boolean = withoutStamps(before) != withoutStamps(after)

  def withoutStamps(json: JsValue): JsValue = json match {
    case obj: JsObject =>
      obj.value.get("metadata") match {
        case Some(metadata: JsObject) =>
          val rest = metadata - "created_at" - "updated_at"
          if (rest.value.isEmpty) obj - "metadata" else obj ++ Json.obj("metadata" -> rest)
        case _                        => obj
      }
    case other         => other
  }
}

class GenericApiController(ApiAction: ApiAction, DocAction: DocAction, cc: ControllerComponents)(using env: Env)
    extends AbstractController(cc) {

  private val sourceBodyParser = BodyParser("GenericApiController BodyParser") { _ =>
    Accumulator.source[ByteString].map(Right.apply)(using env.otoroshiExecutionContext)
  }

  private implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  private implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  private lazy val commitVersion = Option(System.getenv("COMMIT_ID")).getOrElse(env.otoroshiVersion)

  //private def filterPrefix: Option[String] = "filter.".some

  private def adminApiEvent(
      ctx: ApiActionContext[?],
      action: String,
      message: String,
      meta: JsValue,
      alert: Option[String]
  )(using env: Env): Unit = {
    val event: AdminApiEvent = AdminApiEvent(
      env.snowflakeGenerator.nextIdStr(),
      env.env,
      Some(ctx.apiKey),
      ctx.user,
      action,
      message,
      ctx.from,
      ctx.ua,
      meta
    )
    Audit.send(event)
    alert.foreach { a =>
      Alerts.send(
        GenericAlert(
          env.snowflakeGenerator.nextIdStr(),
          env.env,
          ctx.user.getOrElse(ctx.apiKey.toJson),
          a,
          event,
          ctx.from,
          ctx.ua
        )
      )
    }
  }

  private def notFoundBody: JsValue = Json.obj("error" -> "not_found", "error_description" -> "resource not found")

  // the body of the creation or the update of an entity, which has to be a json object
  private def entityBodyIn(
      ctx: ApiActionContext[?],
      request: Request[Source[ByteString, ?]],
      resource: Resource,
      version: String
  ): Future[Either[JsValue, JsValue]] = bodyIn(ctx, request, resource, version).map {
    case Right(body: JsObject) => Right(body)
    case Right(_)              =>
      Left(Json.obj("error" -> "bad_request", "error_description" -> "the body of an entity must be a json object"))
    case left                  => left
  }

  private def bodyIn(
      ctx: ApiActionContext[?],
      request: Request[Source[ByteString, ?]],
      resource: Resource,
      version: String,
      defaultEntity: Option[JsObject] = None
  ): Future[Either[JsValue, JsValue]] = {
    Option(request.body) match {
      case Some(body) if request.contentType.contains("application/yaml")                  => {
        body.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          Yaml.parse(bodyRaw.utf8String) match {
            case None      => Left(Json.obj("error" -> "bad_request", "error_description" -> "error while parsing yaml"))
            case Some(yml) => {
              val isKubeArmored = yml.select("apiVersion").isDefined && yml.select("spec").isDefined
              if (isKubeArmored) {
                val specName     = yml.select("spec").select("name").asOpt[String]
                val metaName     = yml.select("metadata").select("name").asOpt[String]
                val name: String = specName.orElse(metaName).getOrElse("no name")
                val kind         = yml.select("kind").asOpt[String].getOrElse("nokind")
                Right(
                  yml.select("spec").asObject ++ Json.obj(
                    "name" -> name,
                    "kind" -> kind
                  )
                )
              } else {
                Right(yml)
              }
            }
          }
        }
      }
      case Some(body) if request.contentType.contains("application/json")                  => {
        body.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          Right(Json.parse(bodyRaw.utf8String))
        }
      }
      case Some(body) if request.contentType.contains("application/json+oto-patch")        => {
        body.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          val values: Seq[JsObject]            = Json.parse(bodyRaw.utf8String).asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq
          val default                          =
            defaultEntity
              .orElse(resource.access.template(version, Map.empty, ctx.some).asOpt[JsObject])
              .getOrElse(Json.obj())
          val jsonValues: Map[String, JsValue] = values
            .map(obj => (obj.select("path").asString, obj.select("value").asValue))
            .map {
              case (key, JsString(str)) =>
                (
                  key,
                  str match {
                    case str if str == "null"                                     => JsNull
                    case str if str == "true"                                     => JsBoolean(true)
                    case str if str == "false"                                    => JsBoolean(false)
                    case str if str.startsWith("{") && str.endsWith("}")          => Json.parse(str).asObject
                    case str if str.startsWith("[") && str.endsWith("]")          => Json.parse(str).asArray
                    case str if NumberUtils.isCreatable(str) && str.contains(".") => JsNumber(BigDecimal(str))
                    case str if NumberUtils.isCreatable(str)                      => JsNumber(BigDecimal(str))
                    case str                                                      => JsString(str)
                  }
                )
              case (key, value)         => (key, value)
            }
            .toMap
          Right(jsonValues.toSeq.foldLeft(default) {
            case (obj, (key, value)) if key.contains(".") => {
              val pointer = if (key.startsWith("/")) s"${key.replace(".", "/")}" else s"/${key.replace(".", "/")}"
              val parts   = key.split("\\.").toSeq
              val newObj  = JsonOperationsHelper.genericInsertAtPath(obj, parts, Json.obj())
              val ops     =
                if (obj.atPointer(pointer).isDefined)
                  Seq(
                    Json.obj("op" -> "remove", "path" -> pointer),
                    Json.obj("op" -> "add", "path"    -> pointer, "value" -> value)
                  )
                else
                  Seq(
                    Json.obj("op" -> "add", "path" -> pointer, "value" -> value)
                  )
              JsonPatchHelpers.patchJson(JsArray(ops), newObj).asObject
            }
            case (obj, (key, value))                      => obj ++ Json.obj(key -> value)
          })
        }
      }
      case Some(body) if request.contentType.contains("application/x-www-form-urlencoded") => {
        body.runFold(ByteString.empty)(_ ++ _).map { bodyRaw =>
          val values: Map[String, String]      = FormUrlEncodedParser.parse(bodyRaw.utf8String).view.mapValues(_.last).toMap
          val default                          =
            defaultEntity
              .orElse(resource.access.template(version, Map.empty, ctx.some).asOpt[JsObject])
              .getOrElse(Json.obj())
          val jsonValues: Map[String, JsValue] = values.view.mapValues{
            case str if str == "null"                                     => JsNull
            case str if str == "true"                                     => JsBoolean(true)
            case str if str == "false"                                    => JsBoolean(false)
            case str if str.startsWith("{") && str.endsWith("}")          => Json.parse(str).asObject
            case str if str.startsWith("[") && str.endsWith("]")          => Json.parse(str).asArray
            case str if NumberUtils.isCreatable(str) && str.contains(".") => JsNumber(BigDecimal(str))
            case str if NumberUtils.isCreatable(str)                      => JsNumber(BigDecimal(str))
            case str                                                      => JsString(str)
          }.toMap
          Right(jsonValues.toSeq.foldLeft(default) {
            case (obj, (key, value)) if key.contains(".") => {
              val pointer = if (key.startsWith("/")) s"${key.replace(".", "/")}" else s"/${key.replace(".", "/")}"
              val parts   = key.split("\\.").toSeq
              val newObj  = JsonOperationsHelper.genericInsertAtPath(obj, parts, Json.obj())
              val ops     =
                if (obj.atPointer(pointer).isDefined)
                  Seq(
                    Json.obj("op" -> "remove", "path" -> pointer),
                    Json.obj("op" -> "add", "path"    -> pointer, "value" -> value)
                  )
                else
                  Seq(
                    Json.obj("op" -> "add", "path" -> pointer, "value" -> value)
                  )
              JsonPatchHelpers.patchJson(JsArray(ops), newObj).asObject
            }
            case (obj, (key, value))                      => obj ++ Json.obj(key -> value)
          })
        }
      }
      case _                                                                               => Left(Json.obj("error" -> "bad_request", "error_description" -> "bad content type")).vfuture
    }
  }

//  private def filterEntity(_entity: JsValue, request: RequestHeader): Option[JsValue] = {
//    _entity match {
//      case arr @ JsArray(_) => {
//        val prefix     = filterPrefix
//        val filters    = request.queryString
//          .mapValues(_.last).toMap
//          .collect {
//            case v if prefix.isEmpty                                  => v
//            case v if prefix.isDefined && v._1.startsWith(prefix.get) => (v._1.replace(prefix.get, ""), v._2)
//          }
//          .filterNot(a => a._1 == "page" || a._1 == "pageSize" || a._1 == "fields")
//        val filtered   = request
//          .getQueryString("filtered")
//          .map(
//            _.split(",")
//              .map(r => {
//                val field = r.split(":")
//                (field.head, field.last)
//              })
//              .toSeq
//          )
//          .getOrElse(Seq.empty[(String, String)]).toSeq
//        val hasFilters = filters.nonEmpty
//
//        val reducedItems = if (hasFilters) {
//          val items: Seq[JsValue] = arr.value.filter { elem =>
//            filters.forall {
//              case (key, value) if key.startsWith("$") && key.contains(".") => {
//                elem.atPath(key).as[JsValue] match {
//                  case JsString(v)     => v == value
//                  case JsBoolean(v)    => v == value.toBoolean
//                  case JsNumber(v)     => v.toDouble == value.toDouble
//                  case JsArray(values) => values.contains(JsString(value))
//                  case _               => false
//                }
//              }
//              case (key, value) if key.contains(".")                        => {
//                elem.at(key).as[JsValue] match {
//                  case JsString(v)     => v == value
//                  case JsBoolean(v)    => v == value.toBoolean
//                  case JsNumber(v)     => v.toDouble == value.toDouble
//                  case JsArray(values) => values.contains(JsString(value))
//                  case _               => false
//                }
//              }
//              case (key, value) if key.contains("/")                        => {
//                elem.atPointer(key).as[JsValue] match {
//                  case JsString(v)     => v == value
//                  case JsBoolean(v)    => v == value.toBoolean
//                  case JsNumber(v)     => v.toDouble == value.toDouble
//                  case JsArray(values) => values.contains(JsString(value))
//                  case _               => false
//                }
//              }
//              case (key, value)                                             => {
//                (elem \ key).as[JsValue] match {
//                  case JsString(v)     => v == value
//                  case JsBoolean(v)    => v == value.toBoolean
//                  case JsNumber(v)     => v.toDouble == value.toDouble
//                  case JsArray(values) => values.contains(JsString(value))
//                  case _               => false
//                }
//              }
//            }
//          }
//          items
//        } else {
//          arr.value.toSeq
//        }
//
//        val filteredItems = if (filtered.nonEmpty) {
//          val items: Seq[JsValue] = reducedItems.filter { elem =>
//            filtered.forall { case (key, value) =>
//              JsonOperationsHelper.getValueAtPath(key.toLowerCase(), elem)._2.asOpt[JsValue] match {
//                case Some(v) =>
//                  v match {
//                    case JsString(v)              => v.toLowerCase().indexOf(value) != -1
//                    case JsBoolean(v)             => v == value.toBoolean
//                    case JsNumber(v)              => v.toDouble == value.toDouble
//                    case JsArray(values)          => values.contains(JsString(value))
//                    case JsObject(v) if v.isEmpty =>
//                      JsonOperationsHelper.getValueAtPath(key, elem)._2.asOpt[JsValue] match {
//                        case Some(v) =>
//                          v match {
//                            case JsString(v)     => v.toLowerCase().indexOf(value) != -1
//                            case JsBoolean(v)    => v == value.toBoolean
//                            case JsNumber(v)     => v.toDouble == value.toDouble
//                            case JsArray(values) => values.contains(JsString(value))
//                            case _               => false
//                          }
//                        case _       => false
//                      }
//                    case _                        => false
//                  }
//                case _       =>
//                  false
//              }
//            }
//          }
//          items
//        } else {
//          reducedItems
//        }
//        JsArray(filteredItems).some
//      }
//      case _                => _entity.some
//    }
//  }
//
//  private def sortEntity(_entity: JsValue, request: RequestHeader): Option[JsValue] = {
//    _entity match {
//      case arr @ JsArray(_) => {
//        val sorted    = request
//          .getQueryString("sorted")
//          .map(
//            _.split(",")
//              .map(r => {
//                val field = r.split(":")
//                (field.head, field.last.toBoolean)
//              })
//              .toSeq
//          )
//          .getOrElse(Seq.empty[(String, Boolean)]).toSeq
//        val hasSorted = sorted.nonEmpty
//        if (hasSorted) {
//          JsArray(sorted.foldLeft(arr.value.toSeq) {
//            case (sortedArray, sort) => {
//              val out = sortedArray
//                .sortBy { r => String.valueOf(JsonOperationsHelper.getValueAtPath(sort._1.toLowerCase(), r)._2) }(
//                  Ordering[String].reverse
//                )
//
//              if (sort._2) {
//                out.reverse
//              } else {
//                out
//              }
//            }
//          }).some
//        } else {
//          arr.some
//        }
//      }
//      case _                => _entity.some
//    }
//  }
//
//  case class PaginatedContent(pages: Int = -1, content: JsValue)
//
//  private def paginateEntity(_entity: JsValue, request: RequestHeader): Option[PaginatedContent] = {
//    _entity match {
//      case arr @ JsArray(_) => {
//        val paginationPage: Int     =
//          request.queryString
//            .get("page")
//            .flatMap(_.headOption)
//            .map(_.toInt)
//            .getOrElse(1)
//        val paginationPageSize: Int =
//          request.queryString
//            .get("pageSize")
//            .flatMap(_.headOption)
//            .map(_.toInt)
//            .getOrElse(Int.MaxValue)
//        val paginationPosition      = (paginationPage - 1) * paginationPageSize
//
//        val content = arr.value.toSeq.slice(paginationPosition, paginationPosition + paginationPageSize)
//        PaginatedContent(
//          pages = Math.ceil(arr.value.size.toFloat / paginationPageSize).toInt,
//          content = JsArray(content)
//        ).some
//      }
//      case _                =>
//        PaginatedContent(
//          content = _entity
//        ).some
//    }
//  }
//
//  private def projectedEntity(_entity: PaginatedContent, request: RequestHeader): Option[PaginatedContent] = {
//    val fields    = request.getQueryString("fields").map(_.split(",").toSeq).getOrElse(Seq.empty[String]).toSeq
//    val hasFields = fields.nonEmpty
//    if (hasFields) {
//      val content = _entity.content match {
//        case arr @ JsArray(_)  =>
//          JsArray(arr.value.map { item =>
//            JsonOperationsHelper.filterJson(item.asObject, fields)
//          })
//        case obj @ JsObject(_) => JsonOperationsHelper.filterJson(obj, fields)
//        case _                 => return _entity.some
//      }
//      _entity.copy(content = content).some
//    } else {
//      _entity.some
//    }
//  }

  private def result(
      res: Results.Status,
      _entity: JsValue,
      request: RequestHeader,
      _resEntity: Option[Resource],
      addHeaders: Map[String, String] = Map.empty
  ): Future[Result] = {
    val resEntity  = _resEntity match {
      case Some(r) => Some(r)
      case None    => Resource.unknown.some
    }
    val gzipConfig = GzipConfig(
      enabled = true,
      whiteList =
        Seq("application/json", "application/yaml", "application/yml", "application/yaml+k8s", "application/yml+k8s"),
      blackList = Seq("application/x-ndjson"),
      compressionLevel = 5
    )
    val entity     = if (request.method == "GET") {
      EntityFiltering.process(_entity, request)
//      (for {
//        filtered  <- filterEntity(_entity, request)
//        sorted    <- sortEntity(filtered, request)
//        paginated <- paginateEntity(sorted, request)
//        projected <- projectedEntity(paginated, request)
//      } yield projected).get
    } else {
      PaginatedContent(content = _entity)
    }
    entity.content match {
      case JsArray(seq) if !request.accepts("application/json") && request.accepts("application/x-ndjson") => {
        res
          .sendEntity(
            HttpEntity.Streamed(
              data = Source(
                seq
                  .map(o => o.asObject ++ Json.obj("kind" -> resEntity.get.groupKind))
                  .toList
                  .map(_.stringify.byteString)
              ),
              contentLength = None,
              contentType = "application/x-ndjson".some
            )
          )
          .withHeaders("X-Pages" -> entity.pages.toString)
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      }
      case JsArray(arr)
          if !request.accepts("application/json") && (request
            .accepts("application/yaml") || request.accepts("application/yml")) =>
        res(Yaml.write(JsArray(arr.map(o => o.asObject ++ Json.obj("kind" -> resEntity.get.groupKind)))))
          .as("application/yaml")
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      case _
          if !request.accepts("application/json") && (request
            .accepts("application/yaml") || request.accepts("application/yml")) =>
        res(Yaml.write(entity.content.asObject ++ Json.obj("kind" -> resEntity.get.groupKind)))
          .as("application/yaml")
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      case JsArray(arr)
          if !request.accepts("application/json") && (request
            .accepts("application/yaml+k8s") || request.accepts("application/yml+k8s")) =>
        res(
          Yaml.write(
            JsArray(
              arr.map(o =>
                Json.obj(
                  "apiVersion" -> "proxy.otoroshi.io/v1",
                  "kind"       -> resEntity.get.kind,
                  "metadata"   -> Json.obj(
                    "name" -> o.select("name").asOpt[String].getOrElse("no name").asInstanceOf[String]
                  ),
                  "spec"       -> (o.asObject ++ Json.obj("kind" -> resEntity.get.groupKind))
                )
              )
            )
          )
        )
          .as("application/yaml")
          .withHeaders("X-Pages" -> entity.pages.toString)
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      case _
          if !request.accepts("application/json") && (request
            .accepts("application/yaml+k8s") || request.accepts("application/yml+k8s")) =>
        res(
          Yaml.write(
            Json.obj(
              "apiVersion" -> "proxy.otoroshi.io/v1",
              "kind"       -> resEntity.get.kind,
              "metadata"   -> Json.obj(
                "name" -> entity.content.select("name").asOpt[String].getOrElse("no name").asInstanceOf[String]
              ),
              "spec"       -> (entity.content.asObject ++ Json.obj("kind" -> resEntity.get.groupKind))
            )
          )
        )
          .as("application/yaml")
          .withHeaders("X-Pages" -> entity.pages.toString)
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      case JsArray(arr)                                                                                    =>
        val envelope       = request.getQueryString("envelope").map(_.toLowerCase()).contains("true")
        val prettyQuery    = request.getQueryString("pretty").map(_.toLowerCase())
        val pretty         = prettyQuery match {
          case Some("true")  => true
          case Some("false") => false
          case _             => env.defaultPrettyAdminApi
        }
        val entityWithKind = JsArray(arr.map(o => o.asObject ++ Json.obj("kind" -> resEntity.get.groupKind)))
        val finalEntity    = if (envelope) Json.obj("data" -> entityWithKind) else entityWithKind
        val entityStr      = if (pretty) finalEntity.prettify else finalEntity.stringify
        res(entityStr)
          .as("application/json")
          .withHeaders("X-Pages" -> entity.pages.toString)
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
      case _                                                                                               =>
        val envelope       = request.getQueryString("envelope").map(_.toLowerCase()).contains("true")
        val prettyQuery    = request.getQueryString("pretty").map(_.toLowerCase())
        val pretty         = prettyQuery match {
          case Some("true")  => true
          case Some("false") => false
          case _             => env.defaultPrettyAdminApi
        }
        val entityWithKind = entity.content.asObject ++ Json.obj("kind" -> resEntity.get.groupKind)
        val finalEntity    = if (envelope) Json.obj("data" -> entityWithKind) else entityWithKind
        val entityStr      = if (pretty) finalEntity.prettify else finalEntity.stringify
        res(entityStr)
          .as("application/json")
          .withHeaders("X-Pages" -> entity.pages.toString)
          .applyOnIf(addHeaders.nonEmpty) { r =>
            r.withHeaders(addHeaders.toSeq*)
          }
          .applyOnIf(resEntity.nonEmpty && resEntity.get.version.deprecated) { r =>
            r.withHeaders("Otoroshi-Api-Deprecated" -> "yes")
          }
          .applyOn(rez => gzipConfig.handleResult(request, rez))
    }
  }

  private def resourcesRole: Map[(String, String), RightsChecker] = GenericApiController.resourcesRole

  // the location of a stored entity is not enough for the ones that carry the rights of their holder (admins,
  // apikeys): rewriting or deleting one that has more rights than the caller would let it take over, or lock out, a
  // stronger account located where it can write. same check as ApiActionContext.canUserWrite on the typed apis
  private def canUserWriteStored(ctx: ApiActionContext[?], resource: Resource, entity: JsValue): Boolean = {
    ctx.canUserWriteJson(entity, EntityKind.of(resource)) && (ctx.backOfficeUser match {
      case Right(Some(user)) => user.rights.superAdmin || !resource.access.grantsMoreThan(entity, user)
      case _                 => true
    })
  }

  private def withResource(
      group: String,
      version: String,
      entity: String,
      ctx: ApiActionContext[?],
      bulk: Boolean = false
  )(f: Resource => Future[Result]): Future[Result] = {
    val request = ctx.request
    env.allResources.resources
      .filter(_.version.served)
      .find(r =>
        (group == "any" || group == "all" || r.group == group) && (version == "any" || version == "all" || r.version.name == version) && (r.pluralName == entity || r.kind == entity)
      ) match {
      case None                                               => result(Results.NotFound, notFoundBody, request, None)
      case Some(resource) if !resource.access.canBulk && bulk =>
        result(
          Results.Unauthorized,
          Json.obj("error" -> "unauthorized", "error_description" -> "you cannot do that"),
          request,
          resource.some
        )
      case Some(resource)                                     => {
        val read   = request.method == "GET"
        val create = request.method == "POST"
        val update = request.method == "PUT" || request.method == "PATCH"
        val delete = request.method == "DELETE"
        if (read && !resource.access.canRead) {
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot do that"),
            request,
            resource.some
          )
        } else if (create && !resource.access.canCreate) {
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot do that"),
            request,
            resource.some
          )
        } else if (update && !resource.access.canUpdate) {
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot do that"),
            request,
            resource.some
          )
        } else if (delete && !resource.access.canDelete) {
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot do that"),
            request,
            resource.some
          )
        } else {
          resourcesRole.get((resource.group, resource.pluralName)) match {
            case Some(role) => ctx.checkRights(role)(f(resource))
            case None       => f(resource)
          }
        }
      }
    }
  }

  // GET /apis/health
  def health() = ApiAction.async {
    HealthController.fetchHealth().map {
      case Left(payload)  => ServiceUnavailable(payload)
      case Right(payload) => Ok(payload)
    }
  }

  // GET /apis/metrics
  def metrics() = ApiAction { (ctx: otoroshi.actions.ApiActionContext[play.api.mvc.AnyContent]) =>
    val format      = ctx.request.getQueryString("format")
    val filter      = ctx.request.getQueryString("filter")
    val acceptsJson = ctx.request.accepts("application/json")
    val acceptsProm = ctx.request.accepts("application/prometheus")
    if (env.metricsEnabled) {
      HealthController.fetchMetrics(format, acceptsJson, acceptsProm, filter)
    } else {
      NotFound(Json.obj("error" -> "metrics not enabled"))
    }
  }

  // GET /apis/entities
  def entities() = ApiAction { (ctx: otoroshi.actions.ApiActionContext[play.api.mvc.AnyContent]) =>
    if (ctx.request.getQueryString("schema").contains("false")) {
      Ok(
        Json.obj(
          "version"   -> env.otoroshiVersion,
          "resources" -> JsArray(env.allResources.resources.map(_.json))
        )
      )
    } else {
      Ok(
        Json.obj(
          "version"   -> env.otoroshiVersion,
          "resources" -> JsArray(env.allResources.resources.map(_.jsonWithSchema))
        )
      )
    }
  }

  // PATCH /apis/:group/:version/:entity/_bulk
  def bulkPatch(group: String, version: String, entity: String) = ApiAction.async(sourceBodyParser) {
    (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      import otoroshi.utils.json.JsonPatchHelpers.patchJsonSafe
      ctx.request.headers.get("Content-Type") match {
        case Some("application/x-ndjson") =>
          withResource(group, version, entity, ctx, bulk = true) { resource =>
            val grouping = ctx.request.getQueryString("_group").map(_.toInt).filter(_ < 10).getOrElse(1)
            val src      = ctx.request.body
              .via(Framing.delimiter(ByteString("\n"), Int.MaxValue, true))
              .map(bs => Try(Json.parse(bs.utf8String)))
              .collect { case Success(e) => e }
              .mapAsync(1) { e =>
                resource.access
                  .findOne(version, resource.access.extractIdJson(e))
                  .map(ee => (e.select("patch").asValue, ee))
              }
              .map {
                case (e, None)            => Left((Json.obj("error" -> "entity not found"), e))
                case (patchBody, Some(e)) => Right((patchBody, e))
              }
              .filter {
                case Left(_)            => true
                case Right((_, entity)) => canUserWriteStored(ctx, resource, entity)
              }
              .mapAsync(grouping) {
                case Left((error, json))        =>
                  Json
                    .obj("status" -> 400, "error" -> "bad_entity", "error_description" -> error, "entity" -> json)
                    .stringify
                    .byteString
                    .future
                case Right((patchBody, entity)) => {
                  // a patch that cannot be applied is an error line, it must not end the whole stream
                  val patched       = patchJsonSafe(patchBody, entity)
                  val patchedEntity = patched.getOrElse(JsNull)
                  patched.fold[JsResult[JsValue]](
                    JsError(_),
                    resource.access.validateToJson(_, resource.singularName, ctx.backOfficeUser)
                  ) match {
                    case JsError(errs)   =>
                      Json
                        .obj(
                          "status"            -> 400,
                          "error"             -> "bad_request",
                          "error_description" -> JsArray(errs.flatMap(_._2).flatMap(_.messages).map(JsString.apply)),
                          "entity"            -> entity
                        )
                        .stringify
                        .byteString
                        .vfuture
                    // like the single patch: the stored entity is checked above, the patched one has
                    // to be checked too or its location can be rewritten
                    case JsSuccess(_, _) if !ctx.canUserWriteJson(patchedEntity, EntityKind.of(resource)) =>
                      Json
                        .obj(
                          "status"            -> 400,
                          "error"             -> "bad_entity",
                          "error_description" -> "you cannot access this resource",
                          "entity"            -> entity
                        )
                        .stringify
                        .byteString
                        .vfuture
                    case JsSuccess(_, _) =>
                      writeGranted(
                        ctx,
                        resource,
                        version,
                        resource.access.extractIdJson(patchedEntity).some,
                        patchedEntity,
                        WriteAction.Update,
                        entity.some
                      )
                        .map {
                          case Left(error)          =>
                            refusedBulkLine(error, entity)
                          case Right(createdEntity) =>
                            adminApiEvent(
                              ctx,
                              s"BULK_PATCH_${resource.singularName.toUpperCase()}",
                              s"User bulk patched a ${resource.singularName}",
                              createdEntity,
                              s"${resource.singularName}Patched".some
                            )
                            Json
                              .obj(
                                "status"   -> 200,
                                "updated"  -> true,
                                "id"       -> resource.access.extractIdJson(createdEntity),
                                "id_field" -> resource.access.idFieldName()
                              )
                              .stringify
                              .byteString
                        }
                  }
                }
              }
            Ok.sendEntity(
              HttpEntity.Streamed.apply(
                data = src.filterNot(_.isEmpty).intersperse(ByteString.empty, ByteString("\n"), ByteString.empty),
                contentLength = None,
                contentType = Some("application/x-ndjson")
              )
            ).future
          }
        case _                            =>
          result(
            Results.BadRequest,
            Json.obj("error" -> "bad_content_type", "error_description" -> "Unsupported content type"),
            ctx.request,
            None
          )
      }
  }

  // POST /apis/:group/:version/:entity/_bulk
  def bulkCreate(group: String, version: String, entity: String) =
    ApiAction.async(sourceBodyParser) { (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      ctx.request.headers.get("Content-Type") match {
        case Some("application/x-ndjson") =>
          withResource(group, version, entity, ctx, bulk = true) { resource =>
            val grouping = ctx.request.getQueryString("_group").map(_.toInt).filter(_ < 10).getOrElse(1)
            val src      = ctx.request.body
              .via(Framing.delimiter(ByteString("\n"), Int.MaxValue, true))
              .map(bs => Try(Json.parse(bs.utf8String)))
              .collect { case Success(e) => e }
              .map(e =>
                resource.access.format.reads(e) match {
                  case JsError(err)    => Left((JsError.toJson(err), e))
                  case JsSuccess(_, _) => Right(("--", e))
                }
              )
              .filter {
                case Left(_)            => true
                case Right((_, entity)) => ctx.canUserWriteJson(entity, EntityKind.of(resource))
              }
              .mapAsync(grouping) {
                case Left((error, json)) =>
                  Json
                    .obj("status" -> 400, "error" -> "bad_entity", "error_description" -> error, "entity" -> json)
                    .stringify
                    .byteString
                    .future
                case Right((_, _entity)) => {
                  val id     = resource.access.extractIdJson(_entity)
                  val entity = _entity.asObject ++ Json.obj(resource.access.idFieldName() -> id)
                  resource.access.findOne(version, id).flatMap {
                    case Some(_) =>
                      Json
                        .obj(
                          "status"            -> 409,
                          "error"             -> "bad_entity",
                          "error_description" -> "entity already exists",
                          "entity"            -> entity
                        )
                        .stringify
                        .byteString
                        .future
                    case None    => {
                      resource.access.validateToJson(entity, resource.singularName, ctx.backOfficeUser, creation = true) match {
                        case JsError(errs)   =>
                          Json
                            .obj(
                              "status"            -> 400,
                              "error"             -> "bad_request",
                              "error_description" -> JsArray(
                                errs.flatMap(_._2).flatMap(_.messages).map(JsString.apply)
                              ),
                              "entity"            -> entity
                            )
                            .stringify
                            .byteString
                            .vfuture
                        case JsSuccess(_, _) =>
                          createGranted(ctx, resource, version, None, entity)
                            .map {
                              case Left(error)          =>
                                refusedBulkLine(error, entity)
                              case Right(createdEntity) =>
                                adminApiEvent(
                                  ctx,
                                  s"BULK_CREATE_${resource.singularName.toUpperCase()}",
                                  s"User bulk created a ${resource.singularName}",
                                  createdEntity,
                                  s"${resource.singularName}Created".some
                                )
                                Json
                                  .obj(
                                    "status"   -> 201,
                                    "created"  -> true,
                                    "id"       -> resource.access.extractIdJson(createdEntity),
                                    "id_field" -> resource.access.idFieldName()
                                  )
                                  .stringify
                                  .byteString
                            }
                      }
                    }
                  }
                }
              }
            Ok.sendEntity(
              HttpEntity.Streamed.apply(
                data = src.filterNot(_.isEmpty).intersperse(ByteString.empty, ByteString("\n"), ByteString.empty),
                contentLength = None,
                contentType = Some("application/x-ndjson")
              )
            ).future
          }
        case _                            =>
          result(
            Results.BadRequest,
            Json.obj("error" -> "bad_content_type", "error_description" -> "Unsupported content type"),
            ctx.request,
            None
          )
      }
    }

  // PUT /apis/:group/:version/:entity/_bulk
  def bulkUpdate(group: String, version: String, entity: String) =
    ApiAction.async(sourceBodyParser) { (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      ctx.request.headers.get("Content-Type") match {
        case Some("application/x-ndjson") =>
          withResource(group, version, entity, ctx, bulk = true) { resource =>
            val grouping                   = ctx.request.getQueryString("_group").map(_.toInt).filter(_ < 10).getOrElse(1)
            val src: Source[ByteString, ?] = ctx.request.body
              .via(Framing.delimiter(ByteString("\n"), Int.MaxValue, true))
              .map(bs => Try(Json.parse(bs.utf8String)))
              .collect { case Success(e) => e }
              .map(e =>
                resource.access.format.reads(e) match {
                  case JsError(err)    => Left((JsError.toJson(err), e))
                  case JsSuccess(_, _) => Right(("--", e))
                }
              )
              .filter {
                case Left(_)            => true
                case Right((_, entity)) => ctx.canUserWriteJson(entity, EntityKind.of(resource))
              }
              .mapAsync(grouping) {
                case Left((error, json)) =>
                  Json
                    .obj("status" -> 400, "error" -> "bad_entity", "error_description" -> error, "entity" -> json)
                    .stringify
                    .byteString
                    .future
                case Right((_, entity))  => {
                  val id = resource.access.extractIdJson(entity)
                  resource.access.findOne(version, id).flatMap {
                    case None                                                             =>
                      Json
                        .obj(
                          "status"            -> 404,
                          "error"             -> "bad_entity",
                          "error_description" -> "entity does not exists",
                          "entity"            -> entity
                        )
                        .stringify
                        .byteString
                        .future
                    case Some(oldEntity) if !canUserWriteStored(ctx, resource, oldEntity) =>
                      Json
                        .obj(
                          "status"            -> 400,
                          "error"             -> "bad_entity",
                          "error_description" -> "you cannot access this resource",
                          "entity"            -> entity
                        )
                        .stringify
                        .byteString
                        .future
                    case Some(oldEntity)                                                  => {
                      resource.access.validateToJson(entity, resource.singularName, ctx.backOfficeUser) match {
                        case JsError(errs)   =>
                          Json
                            .obj(
                              "status"            -> 400,
                              "error"             -> "bad_request",
                              "error_description" -> JsArray(
                                errs.flatMap(_._2).flatMap(_.messages).map(JsString.apply)
                              ),
                              "entity"            -> entity
                            )
                            .stringify
                            .byteString
                            .vfuture
                        case JsSuccess(_, _) =>
                          writeGranted(
                            ctx,
                            resource,
                            version,
                            resource.access.extractIdJson(entity).some,
                            entity,
                            WriteAction.Update,
                            oldEntity.some
                          )
                            .map {
                              case Left(error)          =>
                                refusedBulkLine(error, entity)
                              case Right(createdEntity) =>
                                adminApiEvent(
                                  ctx,
                                  s"BULK_UPDATE_${resource.singularName.toUpperCase()}",
                                  s"User bulk updated a ${resource.singularName}",
                                  createdEntity,
                                  s"${resource.singularName}Updated".some
                                )
                                Json
                                  .obj(
                                    "status"   -> 200,
                                    "updated"  -> true,
                                    "id"       -> resource.access.extractIdJson(createdEntity),
                                    "id_field" -> resource.access.idFieldName()
                                  )
                                  .stringify
                                  .byteString
                            }

                      }
                    }
                  }
                }
              }
            Ok.sendEntity(
              HttpEntity.Streamed.apply(
                data = src.filterNot(_.isEmpty).intersperse(ByteString.empty, ByteString("\n"), ByteString.empty),
                contentLength = None,
                contentType = Some("application/x-ndjson")
              )
            ).future
          }
        case _                            =>
          result(
            Results.BadRequest,
            Json.obj("error" -> "bad_content_type", "error_description" -> "Unsupported content type"),
            ctx.request,
            None
          )
      }
    }

  // DELETE /apis/:group/:version/:entity/_bulk
  def bulkDelete(group: String, version: String, entity: String) =
    ApiAction.async(sourceBodyParser) { (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      ctx.request.headers.get("Content-Type") match {
        case Some("application/x-ndjson") =>
          withResource(group, version, entity, ctx, bulk = true) { resource =>
            val grouping = ctx.request.getQueryString("_group").map(_.toInt).filter(_ < 10).getOrElse(1)
            val src      = ctx.request.body
              .via(Framing.delimiter(ByteString("\n"), Int.MaxValue, true))
              .map(bs => Try(Json.parse(bs.utf8String)))
              .collect { case Success(e) => e }
              .mapAsync(1) { e =>
                resource.access.findOne(version, resource.access.extractIdJson(e)).map(ee => (e, ee))
              }
              .map {
                case (e, None)    => Left((Json.obj("error" -> "entity not found"), e))
                case (_, Some(e)) => Right(("--", e))
              }
              .filter {
                case Left(_)            => true
                case Right((_, entity)) => canUserWriteStored(ctx, resource, entity)
              }
              .mapAsync(grouping) {
                case Left((error, json)) =>
                  Json
                    .obj("status" -> 400, "error" -> "bad_entity", "error_description" -> error, "entity" -> json)
                    .stringify
                    .byteString
                    .future
                case Right((_, entity))  => {
                  adminApiEvent(
                    ctx,
                    s"BULK_DELETED_${resource.singularName.toUpperCase()}",
                    s"User bulk deleted a ${resource.singularName}",
                    Json.obj("id" -> resource.access.extractIdJson(entity)),
                    s"${resource.singularName}Deleted".some
                  )
                  resource.access.deleteOne(version, resource.access.extractIdJson(entity), resource.singularName).map {
                    case Left(err) =>
                      Json
                        .obj(
                          "status"   -> err.select("http_status_code").asOpt[Int].getOrElse(400).json,
                          "deleted"  -> false,
                          "id"       -> resource.access.extractIdJson(entity),
                          "id_field" -> resource.access.idFieldName(),
                          "error"    -> err
                        )
                        .stringify
                        .byteString
                    case Right(_)  => {
                      Json
                        .obj(
                          "status"   -> 200,
                          "deleted"  -> true,
                          "id"       -> resource.access.extractIdJson(entity),
                          "id_field" -> resource.access.idFieldName()
                        )
                        .stringify
                        .byteString
                    }
                  }
                }
              }
            Ok.sendEntity(
              HttpEntity.Streamed.apply(
                data = src.filterNot(_.isEmpty).intersperse(ByteString.empty, ByteString("\n"), ByteString.empty),
                contentLength = None,
                contentType = Some("application/x-ndjson")
              )
            ).future
          }
        case _                            =>
          result(
            Results.BadRequest,
            Json.obj("error" -> "bad_content_type", "error_description" -> "Unsupported content type"),
            ctx.request,
            None
          )
      }
    }

  // GET /apis/:group/:version/:entity/_count
  def countAll(group: String, version: String, entity: String) = ApiAction.async { ctx =>
    withResource(group, version, entity, ctx) { resource =>
      val fuEntities = if (ctx.request.getQueryString("in_mem").contains("true")) {
        resource.access.allJson().vfuture
      } else {
        resource.access.findAll(version)
      }
      fuEntities.flatMap { entities =>
        adminApiEvent(
          ctx,
          s"COUNT_ALL_${resource.pluralName.toUpperCase()}",
          s"User count all ${resource.pluralName}",
          Json.obj(),
          None
        )
        result(Results.Ok, Json.obj("count" -> entities.count(e => ctx.canUserReadJson(e, EntityKind.of(resource)))), ctx.request, resource.some)
      }
    }
  }

  // the entities of the in memory state are the ones the proxy uses, with the values of the vaults in place of their
  // references: in_mem only shows them to the super admins
  private def withReadableResource(group: String, version: String, entity: String, ctx: ApiActionContext[?])(
      f: Resource => Future[Result]
  ): Future[Result] =
    withResource(group, version, entity, ctx) { resource =>
      if (ctx.request.getQueryString("in_mem").contains("true") && !ctx.userIsSuperAdmin) {
        result(
          Results.Forbidden,
          Json.obj("error" -> "forbidden", "error_description" -> "only a super admin can read the entities with in_mem"),
          ctx.request,
          resource.some
        )
      } else {
        f(resource)
      }
    }

  // GET /apis/:group/:version/:entity
  def findAll(group: String, version: String, entity: String) = ApiAction.async { ctx =>
    withReadableResource(group, version, entity, ctx) { resource =>
      val fuEntities = if (ctx.request.getQueryString("in_mem").contains("true")) {
        resource.access.allJson().vfuture
      } else {
        resource.access.findAll(version)
      }
      fuEntities.flatMap { entities =>
        adminApiEvent(
          ctx,
          s"READ_ALL_${resource.pluralName.toUpperCase()}",
          s"User read all ${resource.pluralName}",
          Json.obj(),
          None
        )
        result(Results.Ok, JsArray(entities.filter(e => ctx.canUserReadJson(e, EntityKind.of(resource))).map(e => resource.access.readableJson(e, ctx))), ctx.request, resource.some)
      }
    }
  }

  // creates an entity, unless it grants its author more than it has according to the datastore
  // (ResourceAccessApi.grantsMoreThanStored), refused like validateToJson refuses what grantsMoreThan tells
  private def createGranted(
      ctx: ApiActionContext[?],
      resource: Resource,
      version: String,
      id: Option[String],
      body: JsValue
  ): Future[Either[JsValue, JsValue]] = {
    def create() = writeGranted(ctx, resource, version, id, body, WriteAction.Create, None)
    ctx.backOfficeUser match {
      case Right(Some(user)) if !user.rights.superAdmin =>
        resource.access.grantsMoreThanStored(body, user).flatMap {
          case true  =>
            Json.obj("error" -> "you can't grant rights you don't have yourself", "http_status_code" -> 400).leftf
          case false => create()
        }
      case _                                            => create()
    }
  }

  // writes an entity, unless its author is refused because of another entity it acts on (ResourceAccessApi.refusesAuthor)
  private def writeGranted(
      ctx: ApiActionContext[?],
      resource: Resource,
      version: String,
      id: Option[String],
      body: JsValue,
      action: WriteAction,
      stored: Option[JsValue]
  ): Future[Either[JsValue, JsValue]] = {
    def write() = resource.access.create(version, resource.singularName, id, body, action, stored)
    ctx.backOfficeUser match {
      case Right(Some(user)) if !user.rights.superAdmin =>
        resource.access.refusesAuthor(body, stored, user).flatMap {
          case Some(error) => Json.obj("error" -> error, "http_status_code" -> 400).leftf
          case None        => write()
        }
      case _                                            => write()
    }
  }

  private def getStatus(err: JsValue): Results.Status = {
    err.select("http_status_code").asOptInt match {
      case None       => Results.InternalServerError
      case Some(code) => Results.Status(code)
    }
  }

  // a bulk line refused by the validation of its entity, written like the other refused lines
  private def refusedBulkLine(error: JsValue, entity: JsValue): ByteString =
    Json
      .obj(
        "status"            -> error.select("http_status_code").asOpt[Int].getOrElse(400),
        "error"             -> "bad_request",
        "error_description" -> error.select("error").asOpt[JsValue].getOrElse(cleanError(error)),
        "entity"            -> entity
      )
      .stringify
      .byteString

  private def cleanError(err: JsValue): JsValue = {
    err match {
      case obj: JsObject => obj - "http_status_code"
      case _             => err
    }
  }

  // POST /apis/:group/:version/:entity
  def create(group: String, version: String, entity: String) = ApiAction.async(sourceBodyParser) {
    (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      withResource(group, version, entity, ctx) { resource =>
        entityBodyIn(ctx, ctx.request, resource, version) flatMap {
          case Left(err)                                  => result(Results.BadRequest, err, ctx.request, resource.some)
          case Right(body) if !ctx.canUserWriteJson(body, EntityKind.of(resource)) =>
            result(
              Results.Unauthorized,
              Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
              ctx.request,
              resource.some
            )
          case Right(_body)                               => {
            val dev  = if (env.isDev) "_dev" else ""
            val id   = Try(resource.access.extractIdJson(_body))
              .getOrElse(s"${resource.singularName}${dev}_${IdGenerator.uuid}")
            val body = _body.asObject ++ Json.obj(resource.access.idFieldName() -> id)
            resource.access.findOne(version, id).flatMap {
              case Some(oldEntity) =>
                result(
                  Results.Conflict,
                  Json.obj("error" -> "conflict", "error_description" -> "resource already exists"),
                  ctx.request,
                  resource.some
                )
              case None            => {
                resource.access.validateToJson(body, resource.singularName, ctx.backOfficeUser, creation = true) match {
                  case JsError(errs)   =>
                    result(
                      Results.BadRequest,
                      Json.obj(
                        "error"             -> "bad_request",
                        "error_description" -> JsArray(errs.flatMap(_._2).flatMap(_.messages).map(JsString.apply))
                      ),
                      ctx.request,
                      resource.some
                    )
                  case JsSuccess(_, _) =>
                    createGranted(ctx, resource, version, None, body)
                      .flatMap {
                        case Left(err)  => result(getStatus(err), cleanError(err), ctx.request, resource.some)
                        case Right(res) =>
                          adminApiEvent(
                            ctx,
                            s"CREATE_${resource.singularName.toUpperCase()}",
                            s"User created a ${resource.singularName}",
                            body,
                            s"${resource.singularName}Created".some
                          )
                          result(Results.Created, resource.access.readableJson(res, ctx), ctx.request, resource.some)
                      }
                }
              }
            }
          }
        }
      }
  }

  // DELETE /apis/:group/:version/:entity
  def deleteAll(group: String, version: String, entity: String) = ApiAction.async { ctx =>
    withResource(group, version, entity, ctx) { resource =>
      resource.access.deleteAll(version, resource.singularName, e => canUserWriteStored(ctx, resource, e)).flatMap {
        case Left(err) => result(getStatus(err), cleanError(err), ctx.request, resource.some)
        case Right(_)  => {
          adminApiEvent(
            ctx,
            s"DELETE_ALL_${resource.pluralName.toUpperCase()}",
            s"User deleted all ${resource.pluralName}",
            Json.obj(),
            s"All${resource.singularName}Deleted".some
          )
          NoContent.vfuture
        }
      }
    }
  }

  // GET /apis/:group/:version/:entity/_template
  def template(group: String, version: String, entity: String) = ApiAction.async { ctx =>
    withResource(group, version, entity, ctx) { resource =>
      val templ = resource.access.template(version, ctx.request.queryString.view.mapValues(_.last).toMap, ctx.some)
      if (templ == Json.obj()) {
        NotFound(Json.obj("error" -> "template not found !")).vfuture
      } else {
        // answered like the other read operations: in yaml, or as a kubernetes manifest, when asked
        result(Results.Ok, templ, ctx.request, resource.some)
      }
    }
  }

  // GET /apis/:group/:version/:entity/:id/_template
  def schema(group: String, version: String, entity: String) = ApiAction.async { ctx =>
    withResource(group, version, entity, ctx) { resource =>
      Ok(resource.version.finalSchema(resource.kind, resource.access.clazz)).vfuture
    }
  }

  // GET /apis/:group/:version/:entity/:id
  def findOne(group: String, version: String, entity: String, id: String) = ApiAction.async { ctx =>
    withReadableResource(group, version, entity, ctx) { resource =>
      val fuOptEntity = if (ctx.request.getQueryString("in_mem").contains("true")) {
        resource.access.oneJson(id).vfuture
      } else {
        resource.access.findOne(version, id)
      }
      fuOptEntity.flatMap {
        case None                                         => result(Results.NotFound, notFoundBody, ctx.request, resource.some)
        case Some(entity) if !ctx.canUserReadJson(entity, EntityKind.of(resource)) =>
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
            ctx.request,
            resource.some
          )
        case Some(entity)                                 =>
          adminApiEvent(
            ctx,
            s"READ_${resource.singularName.toUpperCase()}",
            s"User bulk read a ${resource.singularName}",
            Json.obj("id" -> id),
            None
          )
          result(Results.Ok, resource.access.readableJson(entity, ctx), ctx.request, resource.some)
      }
    }
  }

  // DELETE /apis/:group/:version/:entity/:id
  def delete(group: String, version: String, entity: String, id: String) = ApiAction.async { ctx =>
    withResource(group, version, entity, ctx) { resource =>
      resource.access.findOne(version, id).flatMap {
        case None                                                       => result(Results.NotFound, notFoundBody, ctx.request, resource.some)
        case Some(entity) if !canUserWriteStored(ctx, resource, entity) =>
          result(
            Results.Unauthorized,
            Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
            ctx.request,
            resource.some
          )
        case Some(entity)                                               =>
          adminApiEvent(
            ctx,
            s"DELETE_${resource.singularName.toUpperCase()}",
            s"User deleted a ${resource.singularName}",
            Json.obj("id" -> id),
            s"${resource.singularName}Deleted".some
          )
          resource.access.deleteOne(version, id, resource.singularName).flatMap {
            case Left(err) => result(getStatus(err), cleanError(err), ctx.request, resource.some)
            case Right(_)  => result(Results.Ok, resource.access.readableJson(entity, ctx), ctx.request, resource.some)
          }
      }
    }
  }

  // POST /apis/:group/:version/:entity/:id
  def upsert(group: String, version: String, entity: String, id: String) = ApiAction.async(sourceBodyParser) {
    (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      withResource(group, version, entity, ctx) { resource =>
        entityBodyIn(ctx, ctx.request, resource, version) flatMap {
          case Left(err)     => result(Results.BadRequest, err, ctx.request, resource.some)
          case Right(__body) => {
            val _body = __body.asObject ++ Json.obj(resource.access.idFieldName() -> id)
            resource.access.validateToJson(_body, resource.singularName, ctx.backOfficeUser) match {
              case err @ JsError(_)                                =>
                result(Results.BadRequest, JsError.toJson(err), ctx.request, resource.some)
              case JsSuccess(_, _) if !ctx.canUserWriteJson(_body, EntityKind.of(resource)) =>
                result(
                  Results.Unauthorized,
                  Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
                  ctx.request,
                  resource.some
                )
              case JsSuccess(body, _)                              => {
                resource.access.findOne(version, id).flatMap {
                  case None      =>
                    createGranted(ctx, resource, version, Some(id), body)
                      .flatMap {
                        case Left(err)  => result(getStatus(err), cleanError(err), ctx.request, resource.some)
                        case Right(res) =>
                          adminApiEvent(
                            ctx,
                            s"CREATE_${resource.singularName.toUpperCase()}",
                            s"User created a ${resource.singularName}",
                            body,
                            s"${resource.singularName}Created".some
                          )
                          result(
                            Results.Created,
                            resource.access.readableJson(res, ctx),
                            ctx.request,
                            resource.some,
                            Map("Otoroshi-Entity-Updated" -> "true")
                          )
                      }
                  case Some(old) if !canUserWriteStored(ctx, resource, old) =>
                    result(
                      Results.Unauthorized,
                      Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
                      ctx.request,
                      resource.some
                    )
                  case Some(old) =>
                    writeGranted(ctx, resource, version, id.some, body, WriteAction.Update, old.some)
                      .flatMap {
                        case Left(err)  => result(getStatus(err), cleanError(err), ctx.request, resource.some)
                        case Right(res) =>
                          adminApiEvent(
                            ctx,
                            s"UPDATE_${resource.singularName.toUpperCase()}",
                            s"User updated a ${resource.singularName}",
                            body,
                            s"${resource.singularName}Updated".some
                          )
                          result(
                            Results.Ok,
                            resource.access.readableJson(res, ctx),
                            ctx.request,
                            resource.some,
                            Map("Otoroshi-Entity-Updated" -> GenericApiController.changed(old, resource.access.normalized(res)).toString)
                          )
                      }
                }
              }
            }
          }
        }
      }
  }

  // PUT /apis/:group/:version/:entity/:id
  def update(group: String, version: String, entity: String, id: String) = ApiAction.async(sourceBodyParser) {
    (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      withResource(group, version, entity, ctx) { resource =>
        entityBodyIn(ctx, ctx.request, resource, version) flatMap {
          case Left(err)     => result(Results.BadRequest, err, ctx.request, resource.some)
          case Right(__body) => {
            val _body = __body.asObject ++ Json.obj(resource.access.idFieldName() -> id)
            resource.access.findOne(version, id).flatMap {
              // a PUT never creates, creating with an id is the job of the upsert. Nothing exists, so answering before
              // the rights check discloses nothing
              case None                                                             =>
                result(Results.NotFound, notFoundBody, ctx.request, resource.some)
              case Some(oldEntity) if !canUserWriteStored(ctx, resource, oldEntity) =>
                result(
                  Results.Unauthorized,
                  Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
                  ctx.request,
                  resource.some
                )
              case Some(oldEntity)                                                  => {
                resource.access.validateToJson(_body, resource.singularName, ctx.backOfficeUser) match {
                  case err @ JsError(_)                                =>
                    result(Results.BadRequest, JsError.toJson(err), ctx.request, resource.some)
                  case JsSuccess(_, _) if !ctx.canUserWriteJson(_body, EntityKind.of(resource)) =>
                    result(
                      Results.Unauthorized,
                      Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
                      ctx.request,
                      resource.some
                    )
                  case JsSuccess(body, _)                              => {
                    resource.access.findOne(version, id).flatMap {
                      case None    => result(Results.NotFound, notFoundBody, ctx.request, resource.some)
                      case Some(_) =>
                        writeGranted(ctx, resource, version, id.some, body, WriteAction.Update, oldEntity.some)
                          .flatMap {
                            case Left(err)  => result(getStatus(err), cleanError(err), ctx.request, resource.some)
                            case Right(res) =>
                              adminApiEvent(
                                ctx,
                                s"UPDATE_${resource.singularName.toUpperCase()}",
                                s"User updated a ${resource.singularName}",
                                body,
                                s"${resource.singularName}Updated".some
                              )
                              result(Results.Ok, resource.access.readableJson(res, ctx), ctx.request, resource.some)
                          }
                    }
                  }
                }
              }
            }
          }
        }
      }
  }

  // PATCH /apis/:group/:version/:entity/:id
  def patch(group: String, version: String, entity: String, id: String) = ApiAction.async(sourceBodyParser) {
    (ctx: ApiActionContext[Source[ByteString, ?]]) =>
      import otoroshi.utils.json.JsonPatchHelpers.patchJsonSafe
      withResource(group, version, entity, ctx) { resource =>
        resource.access.findOne(version, id).flatMap {
          case None                                                         => result(Results.NotFound, notFoundBody, ctx.request, resource.some)
          case Some(current) if !canUserWriteStored(ctx, resource, current) =>
            result(
              Results.Unauthorized,
              Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
              ctx.request,
              resource.some
            )
          case Some(current)                                                => {
            val isFormDataBody                  = ctx.request.contentType.contains(
              "application/x-www-form-urlencoded"
            ) || ctx.request.contentType.contains("application/json+oto-patch")
            val defaultEntity: Option[JsObject] = if (isFormDataBody) Some(current.asObject) else None
            bodyIn(ctx, ctx.request, resource, version, defaultEntity) flatMap {
              case Left(err)   => result(Results.BadRequest, err, ctx.request, resource.some)
              case Right(body) => {
                // a body that is not a json patch, or a patch that cannot be applied, is a bad request
                val patched     = (if (isFormDataBody) Right(body) else patchJsonSafe(body, current)).flatMap {
                  case obj: JsObject => Right(obj ++ Json.obj(resource.access.idFieldName() -> id))
                  case _             => Left("the patched entity is not a json object")
                }
                val patchedBody = patched.getOrElse(Json.obj())
                patched.fold[JsResult[JsValue]](
                  JsError(_),
                  resource.access.validateToJson(_, resource.singularName, ctx.backOfficeUser)
                ) match {
                  case JsError(errs)   =>
                    result(
                      Results.BadRequest,
                      Json.obj(
                        "error"             -> "bad_request",
                        "error_description" -> JsArray(errs.flatMap(_._2).flatMap(_.messages).map(JsString.apply))
                      ),
                      ctx.request,
                      resource.some
                    )
                  case JsSuccess(_, _) if !ctx.canUserWriteJson(patchedBody, EntityKind.of(resource)) =>
                    result(
                      Results.Unauthorized,
                      Json.obj("error" -> "unauthorized", "error_description" -> "you cannot access this resource"),
                      ctx.request,
                      resource.some
                    )
                  case JsSuccess(_, _) =>
                    writeGranted(ctx, resource, version, id.some, patchedBody, WriteAction.Update, current.some)
                      .flatMap {
                        case Left(err)  => result(getStatus(err), cleanError(err), ctx.request, resource.some)
                        case Right(res) =>
                          adminApiEvent(
                            ctx,
                            s"PATCHED_${resource.singularName.toUpperCase()}",
                            s"User patched a ${resource.singularName}",
                            body,
                            s"${resource.singularName}Patched".some
                          )
                          result(Results.Ok, resource.access.readableJson(res, ctx), ctx.request, resource.some)
                      }
                }
              }
            }
          }
        }
      }
  }

  // Documentation resources

  // every format of the openapi document is generated from the same query parameters
  private def openapiDocument(request: play.api.mvc.RequestHeader): String = otoroshi.api.OpenApi.generate(
    env,
    request.getQueryString("version"),
    request.getQueryString("extension_group"),
    request.getQueryString("core").contains("true")
  )

  // an extension group that no path of the document can match gets a 404 without computing anything: the
  // documentation is public unless its secret is set
  private lazy val OpenApiDocAction = DocAction.andThen(new ActionFilter[DocActionCtx] {
    override protected def executionContext: ExecutionContext = env.otoroshiExecutionContext
    override protected def filter[A](ctx: DocActionCtx[A]): Future[Option[Result]] = {
      val unknownGroup = ctx.request.getQueryString("extension_group").exists { group =>
        !otoroshi.api.OpenApi.mayKnowExtensionGroup(env, group, ctx.request.getQueryString("core").contains("true"))
      }
      if (unknownGroup)
        Some(NotFound(Json.obj("error" -> "unknown extension group")).withHeaders("Access-Control-Allow-Origin" -> "*")).vfuture
      else None.vfuture
    }
  })

  def openapiJson() = OpenApiDocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    val body = openapiDocument(ctx.request)
    Ok(body).as("application/json").withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def openapiYaml() = OpenApiDocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    val body = openapiDocument(ctx.request)
    Ok(Yaml.write(Json.parse(body))).as("application/yaml").withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def openapi() = OpenApiDocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    val body     = openapiDocument(ctx.request)
    val accepted = ctx.request.acceptedTypes
      .map(v => (s"${v.mediaType}/${v.mediaSubType}", v.qValue.getOrElse(BigDecimal(1.0))))
      .filter {
        case ("application/json", _) => true
        case ("application/yaml", _) => true
        case ("text/yaml", _)        => true
        case _                       => false
      }
      .sortWith((a, b) => a._2.compareTo(b._2) > 0)
      .map(_._1)
      .headOption
    accepted match {
      case Some("application/yaml") =>
        Ok(Yaml.write(Json.parse(body))).as("application/yaml").withHeaders("Access-Control-Allow-Origin" -> "*")
      case Some("text/yaml")        =>
        Ok(Yaml.write(Json.parse(body))).as("text/yaml").withHeaders("Access-Control-Allow-Origin" -> "*")
      case _                        => Ok(body).as("application/json").withHeaders("Access-Control-Allow-Origin" -> "*")
    }
  }

  def workflowDescriptorJson() = DocAction {
    val body = otoroshi.next.workflow.WorkflowGenerators.generateJsonDescriptor().prettify
    Ok(body).as("application/json").withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def workflowDescriptorYaml() = DocAction {
    val body = otoroshi.next.workflow.WorkflowGenerators.generateJsonDescriptor()
    Ok(Yaml.write(body)).as("text/yaml").withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def workflowDescriptorMarkdown() = DocAction {
    val body = otoroshi.next.workflow.WorkflowGenerators.generateMarkdownDescriptor()
    Ok(body).as("text/plain").withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def workflowDescriptorWeb() = DocAction {
    val body =
      s"""<html>
         |  <head>
         |    <title>Workflow doc</title>
         |    <link href="https://cdn.jsdelivr.net/npm/bootstrap@5.3.7/dist/css/bootstrap.min.css" rel="stylesheet" integrity="sha384-LN+7fdVzj6u52u30Kp6M/trliBMCMKTyK833zpbD+pXdCLuTusPj697FH4R/5mcr" crossorigin="anonymous">
         |    <link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.11.1/styles/default.min.css">
         |    <link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/font-awesome/5.15.4/css/all.min.css" integrity="sha512-1ycn6IcaQQ40/MKBW2W4Rhis/DbILU74C1vSrLJxCq57o941Ym01SwNsOMqvEBFlcgUa6xLiPY/NS5R+E6ztJQ==" crossorigin="anonymous" referrerpolicy="no-referrer" />         |    <script src="https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.11.1/languages/javascript.min.js"></script>
         |    <script src="https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.11.1/languages/json.min.js"></script>
         |    <script src="https://cdnjs.cloudflare.com/ajax/libs/showdown/2.1.0/showdown.min.js" integrity="sha512-LhccdVNGe2QMEfI3x4DVV3ckMRe36TfydKss6mJpdHjNFiV07dFpS2xzeZedptKZrwxfICJpez09iNioiSZ3hA==" crossorigin="anonymous" referrerpolicy="no-referrer"></script>
         |    <style>
         |      h2, h4 {
         |        margin-bottom: 30px;
         |      }
         |      h1 {
         |        margin-bottom: 40px;
         |      }
         |      h3 {
         |        margin-top: 60px;
         |        margin-bottom: 40px;
         |      }
         |      .fas {
         |        margin-right: 10px;
         |      }
         |    </style>
         |  </head>
         |  <body>
         |    <div id="root" style="margin: 10"></div>
         |    <script>
         |      var converter = new showdown.Converter();
         |      fetch('/apis/workflows/doc.md').then(r => r.text()).then(md => {
         |        var html = converter.makeHtml(md);
         |        document.getElementById("root").innerHTML = html;
         |        hljs.highlightAll();
         |      });
         |    </script>
         |  </body>
         |</html>
         |""".stripMargin

    Ok(body).as("text/html")
  }

  def openapiUi = DocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    Ok(
      otoroshi.views.html.oto.openapiFrame(
        s"${env.exposedRootScheme}://${env.backOfficeHost}${env.privateAppsPort}/apis/openapi?core=${ctx.request.getQueryString("core").contains("true")}&doc_secret=${ctx.sec}"
      )
    )
  }

  def pluginsRaw(): JsValue = {
    val plugins = env.scriptManager.ngNames.distinct
      .filterNot(_.contains(".NgMerged"))
      .flatMap(name => env.scriptManager.getAnyScript[NgNamedPlugin](s"cp:$name").toOption.map(o => (name, o)))
    JsArray(plugins.filter(_._2.visibility == NgPluginVisibility.NgUserLand).map { case (name, plugin) =>
      val onRequest  = plugin match {
        case a: NgRequestTransformer => a.transformsRequest
        case _: NgPreRouting         => true
        case _: NgTunnelHandler      => true
        case _: NgAccessValidator    => true
        case _: NgRequestSink        => true
        case _: NgRouteMatcher       => true
        case p: NgWebsocketPlugin    => p.onRequestFlow
        case _                       => false
      }
      val onResponse = plugin match {
        case a: NgRequestTransformer => a.transformsResponse || a.transformsError
        case p: NgWebsocketPlugin    => p.onResponseFlow
        case _: NgPreRouting         => false
        case _: NgTunnelHandler      => false
        case _: NgAccessValidator    => false
        case _: NgRequestSink        => false
        case _: NgRouteMatcher       => false
        case _                       => true
      }

      val form                      = env.openApiSchema.asForms.get(name)
      val pluginSchema: JsObject    = form.map(_.schema).getOrElse(Json.obj())
      val overridedSchema: JsObject = plugin.configSchema.getOrElse(Json.obj()).as[JsObject]

      Json.obj(
        "id"                            -> s"cp:$name",
        "name"                          -> plugin.name,
        "description"                   -> plugin.description
          .map(_.trim)
          .filter(_.nonEmpty)
          .map(JsString.apply)
          .getOrElse(JsNull)
          .as[JsValue],
        "default_config"                -> plugin.defaultConfig.getOrElse(JsNull).as[JsValue],
        "config_schema"                 -> pluginSchema.deepMerge(overridedSchema),
        "config_flow"                   -> JsArray((plugin.configFlow ++ form.map(_.flow).getOrElse(Set.empty)).map(JsString.apply)),
        "no_js_form"                    -> plugin.noJsForm,
        "plugin_type"                   -> "ng",
        "plugin_visibility"             -> plugin.visibility.json,
        "plugin_categories"             -> JsArray(plugin.categories.map(_.json)),
        "plugin_steps"                  -> JsArray(plugin.steps.map(_.json)),
        "plugin_flags"                  -> JsArray(plugin.flags.map(_.json)),
        "plugin_tags"                   -> JsArray(plugin.tags.map(JsString.apply)),
        "plugin_multi_inst"             -> plugin.multiInstance,
        "plugin_backend_call_delegates" -> (plugin match {
          case call: NgBackendCall => call.useDelegates
          case _                   => false
        }),
        "on_request"                    -> onRequest,
        "on_response"                   -> onResponse
      )
    })
  }

  def pluginsJson = DocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    Ok(pluginsRaw()).withHeaders("Access-Control-Allow-Origin" -> "*")
  }

  def pluginsYaml = DocAction { (ctx: otoroshi.api.DocActionCtx[play.api.mvc.AnyContent]) =>
    Ok(Yaml.write(pluginsRaw())).as("text/yaml").withHeaders("Access-Control-Allow-Origin" -> "*")
  }
}

case class DocActionCtx[A](request: Request[A], sec: String)

class DocAction(val parser: BodyParser[AnyContent])(using env: Env)
    extends ActionBuilder[DocActionCtx, AnyContent]
    with ActionFunction[Request, DocActionCtx] {

  lazy val secretOpt = env.docResourcesSecret

  override protected def executionContext: ExecutionContext = env.otoroshiExecutionContext

  // the admin api route sends the state challenge of otoroshi to its backend, answered here like ApiAction does, so
  // that the documentation is served through the admin api host too, with the credentials checked by that route
  override def invokeBlock[A](request: Request[A], block: DocActionCtx[A] => Future[Result]): Future[Result] =
    checkSecret(request, block).map(
      _.withHeaders(env.Headers.OtoroshiStateResp -> request.headers.get(env.Headers.OtoroshiState).getOrElse("--"))
    )(using executionContext)

  private def checkSecret[A](request: Request[A], block: DocActionCtx[A] => Future[Result]): Future[Result] = {
    if (env.isDev) {
      block(DocActionCtx(request, ""))
    } else {
      secretOpt match {
        case None         => block(DocActionCtx(request, ""))
        case Some(secret) => {
          val basicAuthSecret = Base64.getEncoder.encodeToString(s"doc:${secret}".getBytes(StandardCharsets.UTF_8))
          request.headers.get("Authorization") match {
            case Some(auth) if auth.trim == s"Basic ${basicAuthSecret}" => block(DocActionCtx(request, basicAuthSecret))
            case _                                                      =>
              request.getQueryString("doc_secret") match {
                case Some(sec) if sec == basicAuthSecret => block(DocActionCtx(request, basicAuthSecret))
                case Some(sec) if sec == secret          => block(DocActionCtx(request, basicAuthSecret))
                case _                                   =>
                  Results
                    .Unauthorized(Json.obj("error" -> "unauthorized"))
                    .withHeaders(
                      "WWW-Authenticate" -> s"""Basic realm="otoroshi-doc-${env.datastores.globalConfigDataStore
                        .latest()(using env.otoroshiExecutionContext, env)
                        .otoroshiId}""""
                    )
                    .vfuture
              }
          }
        }
      }
    }
  }
}
