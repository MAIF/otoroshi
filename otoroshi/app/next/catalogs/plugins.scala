package otoroshi.next.catalogs

import org.apache.pekko.stream.Materializer
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.TenantId
import otoroshi.next.models.NgRoute
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.utils.http.Bodies
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.Results
import play.core.parsers.FormUrlEncodedParser

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

object RemoteCatalogPlugins {

  val logger = Logger("otoroshi-remote-catalog-plugins")

  // a route deploys the enabled catalogs of its organization, and the ones of every organization
  def deployable(catalog: RemoteCatalog, route: NgRoute): Boolean =
    catalog.enabled &&
      (catalog.location.tenant == TenantId.all || catalog.location.tenant == route.location.tenant)

  // the event a forge sends to a webhook: the body of the call, or the `payload` field of a form (what github sends
  // unless its webhook is set to json)
  def webhookPayload(contentType: Option[String], body: ByteString): Option[JsObject] = Try {
    val isForm = contentType.exists(_.trim.toLowerCase.startsWith("application/x-www-form-urlencoded"))
    val json   =
      if (isForm) FormUrlEncodedParser.parse(body.utf8String).get("payload").flatMap(_.headOption).map(Json.parse)
      else Some(Json.parse(body.toArray))
    json.flatMap(_.asOpt[JsObject])
  }.toOption.flatten

  // a call to a route that deploys catalogs: its route, its plugin, and the api key or the user the route identified
  def trigger(ctx: NgbBackendCallContext, plugin: String)(using env: Env): RemoteCatalogTrigger =
    RemoteCatalogTrigger.webhook(
      ctx.route,
      plugin,
      ctx.apikey,
      ctx.user,
      ctx.rawRequest.theIpAddress,
      ctx.rawRequest.theUserAgent
    )
}

case class RemoteCatalogDeploySingleConfig(json: JsValue = Json.obj()) extends NgPluginConfig {
  lazy val catalogRef: String = json.select("catalog_ref").asOpt[String].getOrElse("")
}

object RemoteCatalogDeploySingleConfig {
  val configFlow: Seq[String]        = Seq("catalog_ref")
  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "catalog_ref" -> Json.obj(
        "type"  -> "select",
        "label" -> s"Remote Catalog",
        "props" -> Json.obj(
          "optionsFrom"        -> s"/bo/api/proxy/apis/catalogs.otoroshi.io/v1/remote-catalogs",
          "optionsTransformer" -> Json.obj(
            "label" -> "name",
            "value" -> "id"
          )
        )
      )
    )
  )
  val format                         = new Format[RemoteCatalogDeploySingleConfig] {
    override def reads(json: JsValue): JsResult[RemoteCatalogDeploySingleConfig] =
      JsSuccess(RemoteCatalogDeploySingleConfig(json))
    override def writes(o: RemoteCatalogDeploySingleConfig): JsValue             = o.json
  }
}

class RemoteCatalogDeploySingle extends NgBackendCall {

  override def useDelegates: Boolean                       = false
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def name: String                                = "Remote Catalog Deploy Single"
  override def description: Option[String]                 = "This plugin deploys entities from a single remote catalog".some
  override def defaultConfigObject: Option[NgPluginConfig] = RemoteCatalogDeploySingleConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Remote Catalogs"))
  override def steps: Seq[NgStep]                = Seq(NgStep.CallBackend)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess)
  override def noJsForm: Boolean                 = true
  override def configFlow: Seq[String]           = RemoteCatalogDeploySingleConfig.configFlow
  override def configSchema: Option[JsObject]    = RemoteCatalogDeploySingleConfig.configSchema

  override def callBackend(
      ctx: NgbBackendCallContext,
      delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]]
  )(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx
      .cachedConfig(internalName)(RemoteCatalogDeploySingleConfig.format)
      .getOrElse(RemoteCatalogDeploySingleConfig())
    env.adminExtensions
      .extension[RemoteCatalogAdminExtension]
      .flatMap(ext =>
        ext.states
          .catalog(config.catalogRef)
          .filter(c => RemoteCatalogPlugins.deployable(c, ctx.route))
          .map(c => (ext, c))
      ) match {
      case None                       =>
        NgProxyEngineError
          .NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "catalog not found")))
          .leftf
      case Some((extension, catalog)) =>
        ctx.jsonWithTypedBody.flatMap { case (_, bodyBytesOpt) =>
          val args = bodyBytesOpt
            .flatMap(bytes => Try(Json.parse(bytes.toArray)).toOption)
            .flatMap(_.asOpt[JsObject])
            .getOrElse(Json.obj())
          extension.engine.deploy(catalog, args, RemoteCatalogPlugins.trigger(ctx, internalName)).map {
            case Left(err)     =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(Results.InternalServerError(Json.obj("error" -> err))),
                None
              ).right
            case Right(report) =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(Results.Ok(report.json)),
                None
              ).right
          }
        }
    }
  }
}

case class RemoteCatalogDeployManyConfig(json: JsValue = Json.obj()) extends NgPluginConfig {
  lazy val catalogRefs: Seq[String] = json.select("catalog_refs").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
}

object RemoteCatalogDeployManyConfig {
  val configFlow: Seq[String]        = Seq("catalog_refs")
  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "catalog_refs" -> Json.obj(
        "type"  -> "array-select",
        "label" -> s"Remote Catalogs",
        "props" -> Json.obj(
          "optionsFrom"        -> s"/bo/api/proxy/apis/catalogs.otoroshi.io/v1/remote-catalogs",
          "optionsTransformer" -> Json.obj(
            "label" -> "name",
            "value" -> "id"
          )
        )
      )
    )
  )
  val format                         = new Format[RemoteCatalogDeployManyConfig] {
    override def reads(json: JsValue): JsResult[RemoteCatalogDeployManyConfig] =
      JsSuccess(RemoteCatalogDeployManyConfig(json))
    override def writes(o: RemoteCatalogDeployManyConfig): JsValue             = o.json
  }
}

class RemoteCatalogDeployMany extends NgBackendCall {

  override def useDelegates: Boolean                       = false
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def name: String                                = "Remote Catalog Deploy Many"
  override def description: Option[String]                 = "This plugin deploys entities from multiple remote catalogs".some
  override def defaultConfigObject: Option[NgPluginConfig] = RemoteCatalogDeployManyConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Remote Catalogs"))
  override def steps: Seq[NgStep]                = Seq(NgStep.CallBackend)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess)
  override def noJsForm: Boolean                 = true
  override def configFlow: Seq[String]           = RemoteCatalogDeployManyConfig.configFlow
  override def configSchema: Option[JsObject]    = RemoteCatalogDeployManyConfig.configSchema

  override def callBackend(
      ctx: NgbBackendCallContext,
      delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]]
  )(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx
      .cachedConfig(internalName)(RemoteCatalogDeployManyConfig.format)
      .getOrElse(RemoteCatalogDeployManyConfig())
    env.adminExtensions
      .extension[RemoteCatalogAdminExtension] match {
      case None      =>
        NgProxyEngineError
          .NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "extension not found")))
          .leftf
      case Some(ext) =>
        ctx.jsonWithTypedBody.flatMap { case (_, bodyBytesOpt) =>
          val items = bodyBytesOpt
            .flatMap(bytes => Try(Json.parse(bytes.toArray)).toOption)
            .flatMap(_.asOpt[Seq[JsObject]])
            .getOrElse(Seq.empty).toSeq
          items
            .filter(item => config.catalogRefs.contains(item.select("id").asOpt[String].getOrElse("")))
            .mapAsync { item =>
              val catalogId = item.select("id").asString
              val args      = item.select("args").asOpt[JsObject].getOrElse(Json.obj())
              ext.states.catalog(catalogId).filter(c => RemoteCatalogPlugins.deployable(c, ctx.route)) match {
                case None          =>
                  Json.obj("catalog_id" -> catalogId, "error" -> "catalog not found").vfuture
                case Some(catalog) =>
                  ext.engine.deploy(catalog, args, RemoteCatalogPlugins.trigger(ctx, internalName)).map {
                    case Left(err)     => Json.obj("catalog_id" -> catalogId, "error" -> err)
                    case Right(report) => report.json
                  }
              }
            }
            .map { results =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(Results.Ok(JsArray(results))),
                None
              ).right
            }
        }
    }
  }
}

case class RemoteCatalogDeployWebhookConfig(json: JsValue = Json.obj()) extends NgPluginConfig {
  lazy val catalogRefs: Seq[String] = json.select("catalog_refs").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
  lazy val sourceType: String       = json.select("source_type").asOpt[String].getOrElse("github")
  // the secret of the webhook, given to the forge too
  lazy val secret: Option[String]   = json.select("secret").asOpt[String].filter(_.trim.nonEmpty)
}

object RemoteCatalogDeployWebhookConfig {
  val configFlow: Seq[String]        = Seq("catalog_refs", "source_type", "secret")
  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "catalog_refs" -> Json.obj(
        "type"  -> "array-select",
        "label" -> s"Remote Catalogs",
        "props" -> Json.obj(
          "optionsFrom"        -> s"/bo/api/proxy/apis/catalogs.otoroshi.io/v1/remote-catalogs",
          "optionsTransformer" -> Json.obj(
            "label" -> "name",
            "value" -> "id"
          )
        )
      ),
      "source_type"  -> Json.obj(
        "type"  -> "select",
        "label" -> "Source type",
        "props" -> Json.obj(
          "options" -> Json.arr(
            Json.obj("label" -> "GitHub", "value"    -> "github"),
            Json.obj("label" -> "GitLab", "value"    -> "gitlab"),
            Json.obj("label" -> "Bitbucket Cloud", "value" -> "bitbucket"),
            Json.obj("label" -> "Bitbucket Server / Data Center", "value" -> "bitbucketserver"),
            Json.obj("label" -> "Gitea", "value"     -> "gitea"),
            Json.obj("label" -> "Forgejo", "value"   -> "forgejo"),
            Json.obj("label" -> "Codeberg", "value"  -> "codeberg")
          )
        )
      ),
      "secret"       -> Json.obj(
        "type"  -> "password",
        "label" -> "Secret",
        "props" -> Json.obj(
          "help" -> "The secret of the webhook, as set in the git provider. The calls that do not prove they know it are refused"
        )
      )
    )
  )
  val format                         = new Format[RemoteCatalogDeployWebhookConfig] {
    override def reads(json: JsValue): JsResult[RemoteCatalogDeployWebhookConfig] =
      JsSuccess(RemoteCatalogDeployWebhookConfig(json))
    override def writes(o: RemoteCatalogDeployWebhookConfig): JsValue             = o.json
  }
}

class RemoteCatalogDeployWebhook extends NgBackendCall {

  override def useDelegates: Boolean                       = false
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def name: String                                = "Remote Catalog Deploy Webhook"
  override def description: Option[String]                 =
    "This plugin handles webhooks from Git providers to deploy entities from remote catalogs".some
  override def defaultConfigObject: Option[NgPluginConfig] = RemoteCatalogDeployWebhookConfig().some

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Custom("Remote Catalogs"))
  override def steps: Seq[NgStep]                = Seq(NgStep.CallBackend)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.RequestBodyInMemory, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess)
  override def noJsForm: Boolean                 = true
  override def configFlow: Seq[String]           = RemoteCatalogDeployWebhookConfig.configFlow
  override def configSchema: Option[JsObject]    = RemoteCatalogDeployWebhookConfig.configSchema

  private def acknowledgement(result: JsValue): JsValue = Json.obj(
    "catalog_id" -> result.select("catalog_id").asOpt[String],
    "received"   -> true
  )

  override def callBackend(
      ctx: NgbBackendCallContext,
      delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]]
  )(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val config = ctx
      .cachedConfig(internalName)(RemoteCatalogDeployWebhookConfig.format)
      .getOrElse(RemoteCatalogDeployWebhookConfig())
    env.adminExtensions
      .extension[RemoteCatalogAdminExtension] match {
      case None      =>
        NgProxyEngineError
          .NgResultProxyEngineError(Results.NotFound(Json.obj("error" -> "extension not found")))
          .leftf
      case Some(ext) =>
        Bodies.readRequest(ctx.request.body).flatMap { body =>
          lazy val event = RemoteCatalogPlugins.webhookPayload(ctx.request.contentType, body)
          CatalogSources.source(config.sourceType) match {
            case None                                    =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(
                  Results.BadRequest(Json.obj("error" -> s"Unknown source type: ${config.sourceType}"))
                ),
                None
              ).rightf
            case Some(source) if !source.supportsWebhook =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(
                  Results.BadRequest(Json.obj("error" -> s"Source ${config.sourceType} does not support webhooks"))
                ),
                None
              ).rightf
            case Some(source)
                if config.secret.exists(secret =>
                  !source.webhookVerify(ctx.request.headers, body, secret)
                ) =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(Results.Unauthorized(Json.obj("error" -> "bad webhook signature"))),
                None
              ).rightf
            case Some(_) if event.isEmpty                =>
              BackendCallResponse(
                NgPluginHttpResponse.fromResult(
                  Results.BadRequest(Json.obj("error" -> "the body of the webhook is not a json object"))
                ),
                None
              ).rightf
            case Some(source)                            =>
              val payload          = event.getOrElse(Json.obj())
              if (config.secret.isEmpty) {
                RemoteCatalogPlugins.logger.warn(
                  s"the catalog webhook of the route '${ctx.route.name}' (${ctx.route.id}) has no secret: anybody who can call it starts a deployment"
                )
              }
              val possibleCatalogs = ext.states.allCatalogs().filter { c =>
                config.catalogRefs.contains(c.id) && RemoteCatalogPlugins.deployable(c, ctx.route)
              }
              source.webhookDeploySelect(possibleCatalogs, payload).flatMap {
                case Left(err)       =>
                  BackendCallResponse(
                    NgPluginHttpResponse.fromResult(Results.BadRequest(Json.obj("error" -> err))),
                    None
                  ).rightf
                case Right(catalogs) =>
                  catalogs
                    .mapAsync { catalog =>
                      source.webhookDeployExtractArgs(catalog, payload).flatMap {
                        case Left(err)   =>
                          Json.obj("catalog_id" -> catalog.id, "error" -> err).vfuture
                        case Right(args) =>
                          ext.engine.deploy(catalog, args, RemoteCatalogPlugins.trigger(ctx, internalName)).map {
                            case Left(err)     => Json.obj("catalog_id" -> catalog.id, "error" -> err)
                            case Right(report) => report.json
                          }
                      }
                    }
                    .map { results =>
                      // the reports, which are in the audit events too, are only for a caller who knows the secret
                      val answer = if (config.secret.isDefined) results else results.map(acknowledgement)
                      BackendCallResponse(
                        NgPluginHttpResponse.fromResult(Results.Ok(JsArray(answer))),
                        None
                      ).right
                    }
              }
          }
        }
    }
  }
}
