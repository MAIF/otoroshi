package otoroshi.controllers.adminapi

import otoroshi.actions.{ApiAction, ApiActionContextCapable}
import otoroshi.env.Env
import otoroshi.models.ApiKey
import otoroshi.utils.controllers.{
  AdminApiHelper,
  ApiError,
  BulkControllerHelper,
  CrudControllerHelper,
  EntityAndContext,
  JsonApiError,
  NoEntityAndContext,
  OptionalEntityAndContext,
  SeqEntityAndContext
}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{AbstractController, ControllerComponents, RequestHeader, Result, Results}
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.json.JsonPatchHelpers.{patchJson, patchJsonSafe}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

class ApiKeysFromServiceController(val ApiAction: ApiAction, val cc: ControllerComponents)(using val env: Env)
    extends AbstractController(cc)
    with AdminApiHelper {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  lazy val logger = Logger("otoroshi-apikeys-fs-api")

  def apiKeyQuotas(serviceId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                 => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
        case Some(desc) if !ctx.canUserRead(desc) => ctx.fforbidden
        case Some(desc)                           =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                 => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserRead(apiKey)             => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnService(desc.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnService(desc.id)  => {
              sendAudit(
                "ACCESS_SERVICE_APIKEY_QUOTAS",
                s"User accessed an apikey quotas from a service descriptor",
                Json.obj("serviceId" -> serviceId, "clientId" -> clientId),
                ctx
              )
              apiKey.remainingQuotas().map(rq => Ok(rq.toJson))
            }
            case _ => ctx.fforbidden
          }
      }
    }

  def resetApiKeyQuotas(serviceId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                  => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
        case Some(desc) if !ctx.canUserWrite(desc) => ctx.fforbidden
        case Some(desc)                            =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)                                 => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups)  => {
              sendAudit(
                "RESET_SERVICE_APIKEY_QUOTAS",
                s"User reset an apikey quotas for a service descriptor",
                Json.obj("serviceId" -> serviceId, "clientId" -> clientId),
                ctx
              )
              env.datastores.apiKeyDataStore.resetQuotas(apiKey).map(rq => Ok(rq.toJson))
            }
            case _ => ctx.fforbidden
          }
      }
    }

  def createApiKey(serviceId: String) =
    ApiAction.async(parse.json) { ctx =>
      val body: JsObject = ((ctx.request.body \ "clientId").asOpt[String] match {
        case None    => ctx.request.body.as[JsObject] ++ Json.obj("clientId" -> IdGenerator.lowerCaseToken(16))
        case Some(b) => ctx.request.body.as[JsObject]
      }) ++ ((ctx.request.body \ "clientSecret").asOpt[String] match {
        case None    => Json.obj("clientSecret" -> IdGenerator.lowerCaseToken(64))
        case Some(b) => Json.obj()
      })
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                  => NotFound(Json.obj("error" -> s"Service with id $serviceId not found")).asFuture
        case Some(desc) if !ctx.canUserWrite(desc) => ctx.fforbidden
        case Some(desc)                            => {
          val oldGroup   = (body \ "authorizedGroup").asOpt[String].map(g => "group_" + g).toSeq
          val entities   = (Seq("service_" + serviceId) ++ oldGroup).distinct
          val apiKeyJson = ((body \ "authorizedEntities").asOpt[Seq[String]] match {
            case None                                                => body ++ Json.obj("authorizedEntities" -> Json.arr("service_" + serviceId))
            case Some(sid) if !sid.contains(s"service_${serviceId}") =>
              body ++ Json.obj("authorizedEntities" -> (entities ++ sid).distinct)
            case Some(sid) if sid.contains(s"service_${serviceId}")  => body
            case Some(_)                                             => body
          }) - "authorizedGroup"
          ApiKey.fromJsonSafe(apiKeyJson) match {
            case JsError(e)                                        => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
            case JsSuccess(apiKey, _) if !ctx.canUserWrite(apiKey) => ctx.fforbidden
            case JsSuccess(apiKey, _) if ApiKey.aliasWriteError(apiKey, None).isDefined =>
              BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(apiKey, None).getOrElse(""))).asFuture
            case JsSuccess(apiKey, _)                              =>
              env.datastores.apiKeyDataStore.findById(apiKey.clientId).flatMap {
                case Some(_) => BadRequest(Json.obj("error" -> "Apikey already exists")).asFuture
                case None    => {
                  apiKey.save().map {
                    case false => InternalServerError(Json.obj("error" -> "ApiKey not stored ..."))
                    case true  => {
                      sendAuditAndAlert(
                        "CREATE_APIKEY",
                        s"User created an ApiKey",
                        "ApiKeyCreatedAlert",
                        Json.obj(
                          "desc"   -> desc.toJson,
                          "apikey" -> apiKey.toJson
                        ),
                        ctx
                      )
                      env.datastores.apiKeyDataStore.addFastLookupByService(serviceId, apiKey).map { _ =>
                        env.datastores.apiKeyDataStore.findAll()
                      }
                      Created(apiKey.toJson)
                    }
                  }
                }
              }
          }
        }
      }
    }

  def updateApiKey(serviceId: String, clientId: String) =
    ApiAction.async(parse.json) { ctx =>
      env.datastores.serviceDescriptorDataStore
        .findById(serviceId)
        .flatMap {
          case None                                  => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
          case Some(desc) if !ctx.canUserWrite(desc) => ctx.fforbidden
          case Some(desc)                            =>
            env.datastores.apiKeyDataStore.findById(clientId).flatMap {
              case None                                                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
              case Some(apiKey) if !ctx.canUserWrite(apiKey)                                 => ctx.fforbidden
              case Some(apiKey) if !apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups) =>
                NotFound(
                  Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
                ).asFuture
              case Some(apiKey) if apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups)  => {
                ApiKey.fromJsonSafe(ctx.request.body) match {
                  case JsError(e)                                                => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                  case JsSuccess(newApiKey, _) if newApiKey.clientId != clientId =>
                    BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                  case JsSuccess(newApiKey, _) if !ctx.canUserWrite(newApiKey)   => ctx.fforbidden
                  case JsSuccess(newApiKey, _) if ApiKey.aliasWriteError(newApiKey, Some(apiKey)).isDefined =>
                    BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(newApiKey, Some(apiKey)).getOrElse(""))).asFuture
                  case JsSuccess(newApiKey, _) if newApiKey.clientId == clientId => {
                    env.datastores.apiKeyDataStore.findById(clientId).flatMap {
                      case None                                        => BadRequest(Json.obj("error" -> "Apikey not found")).asFuture
                      case Some(oldApik) if !ctx.canUserWrite(oldApik) =>
                        BadRequest(Json.obj("error" -> "you cannot access this resource")).asFuture
                      case Some(_)                                     => {
                        sendAuditAndAlert(
                          "UPDATE_APIKEY",
                          s"User updated an ApiKey",
                          "ApiKeyUpdatedAlert",
                          Json.obj(
                            "desc"            -> desc.toJson,
                            "apikey"          -> newApiKey.toJson,
                            "previous_apikey" -> apiKey.toJson
                          ),
                          ctx
                        )
                        newApiKey.save().map(_ => Ok(newApiKey.toJson))
                      }
                    }
                  }
                  case other => throw new IllegalStateException(s"unreachable case: $other")
                }
              }
              case other => throw new IllegalStateException(s"unreachable case: $other")
            }
        }
    }

  def patchApiKey(serviceId: String, clientId: String) =
    ApiAction.async(parse.json) { ctx =>
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                  => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
        case Some(desc) if !ctx.canUserWrite(desc) => ctx.fforbidden
        case Some(desc)                            =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)                                 => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups)  => {
              val currentApiKeyJson = apiKey.toJson
              val newApiKeyJson     = patchJson(ctx.request.body, currentApiKeyJson)
              ApiKey.fromJsonSafe(newApiKeyJson) match {
                case JsError(e)                                                => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if newApiKey.clientId != clientId =>
                  BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if !ctx.canUserWrite(newApiKey)   => ctx.fforbidden
                case JsSuccess(newApiKey, _) if ApiKey.aliasWriteError(newApiKey, Some(apiKey)).isDefined =>
                  BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(newApiKey, Some(apiKey)).getOrElse(""))).asFuture
                case JsSuccess(newApiKey, _) if newApiKey.clientId == clientId => {
                  sendAuditAndAlert(
                    "UPDATE_APIKEY",
                    s"User updated an ApiKey",
                    "ApiKeyUpdatedAlert",
                    Json.obj(
                      "desc"            -> desc.toJson,
                      "apikey"          -> newApiKey.toJson,
                      "previous_apikey" -> apiKey.toJson
                    ),
                    ctx
                  )
                  newApiKey.save().map(_ => Ok(newApiKey.toJson))
                }
                case other => throw new IllegalStateException(s"unreachable case: $other")
              }
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def deleteApiKey(serviceId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                  => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
        case Some(desc) if !ctx.canUserWrite(desc) => ctx.fforbidden
        case Some(desc)                            =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)                                 => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups)  => {
              sendAuditAndAlert(
                "DELETE_APIKEY",
                s"User deleted an ApiKey",
                "ApiKeyDeletedAlert",
                Json.obj(
                  "desc"   -> desc.toJson,
                  "apikey" -> apiKey.toJson
                ),
                ctx
              )
              env.datastores.apiKeyDataStore.deleteFastLookupByService(serviceId, apiKey)
              apiKey.delete().map(res => Ok(Json.obj("deleted" -> true)))
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def apiKeys(serviceId: String) =
    ApiAction.async { ctx =>
      val paginationPage: Int      = ctx.request.queryString.get("page").flatMap(_.headOption).map(_.toInt).getOrElse(1)
      val paginationPageSize: Int  =
        ctx.request.queryString.get("pageSize").flatMap(_.headOption).map(_.toInt).getOrElse(Int.MaxValue)
      val paginationPosition       = (paginationPage - 1) * paginationPageSize
      val clientId: Option[String] = ctx.request.queryString.get("clientId").flatMap(_.headOption)
      val name: Option[String]     = ctx.request.queryString.get("name").flatMap(_.headOption)
      val group: Option[String]    = ctx.request.queryString.get("group").flatMap(_.headOption)
      val enabled: Option[String]  = ctx.request.queryString.get("enabled").flatMap(_.headOption)
      val hasFilters               = clientId.orElse(name).orElse(group).orElse(name).orElse(enabled).isDefined
      env.datastores.apiKeyDataStore.findByService(serviceId).fold {
        case Failure(_)       => NotFound(Json.obj("error" -> s"ApiKeys for service with id: '$serviceId' does not exist"))
        case Success(apiKeys) => {
          sendAudit(
            "ACCESS_SERVICE_APIKEYS",
            s"User accessed apikeys from a service descriptor",
            Json.obj("serviceId" -> serviceId),
            ctx
          )
          if (hasFilters) {
            Ok(
              JsArray(
                apiKeys
                  .filter(ctx.canUserRead)
                  .filter {
                    case keys if group.isDefined && keys.authorizedOnGroup(group.get)       => true
                    case keys if clientId.isDefined && keys.clientId == clientId.get        => true
                    case keys if name.isDefined && keys.clientName == name.get              => true
                    case keys if enabled.isDefined && keys.enabled == enabled.get.toBoolean => true
                    case _                                                                  => false
                  }
                  .drop(paginationPosition)
                  .take(paginationPageSize)
                  .map(_.toJson)
              )
            )
          } else {
            Ok(JsArray(apiKeys.filter(ctx.canUserRead).map(_.toJson)))
          }
        }
      }
    }

  def allApiKeys() =
    ApiAction.async { ctx =>
      sendAudit(
        "ACCESS_ALL_APIKEYS",
        s"User accessed all apikeys",
        Json.obj(),
        ctx
      )
      val paginationPage: Int      = ctx.request.queryString.get("page").flatMap(_.headOption).map(_.toInt).getOrElse(1)
      val paginationPageSize: Int  =
        ctx.request.queryString.get("pageSize").flatMap(_.headOption).map(_.toInt).getOrElse(Int.MaxValue)
      val paginationPosition       = (paginationPage - 1) * paginationPageSize
      val clientId: Option[String] = ctx.request.queryString.get("clientId").flatMap(_.headOption)
      val name: Option[String]     = ctx.request.queryString.get("name").flatMap(_.headOption)
      val group: Option[String]    = ctx.request.queryString.get("group").flatMap(_.headOption)
      val enabled: Option[String]  = ctx.request.queryString.get("enabled").flatMap(_.headOption)
      val hasFilters               = clientId.orElse(name).orElse(group).orElse(name).orElse(enabled).isDefined
      env.datastores.apiKeyDataStore.streamedFindAndMat(_ => true, 50, paginationPage, paginationPageSize).map { keys =>
        if (hasFilters) {
          Ok(
            JsArray(
              keys
                .filter(ctx.canUserRead)
                .filter {
                  case keys if group.isDefined && keys.authorizedOnGroup(group.get)       => true
                  case keys if clientId.isDefined && keys.clientId == clientId.get        => true
                  case keys if name.isDefined && keys.clientName == name.get              => true
                  case keys if enabled.isDefined && keys.enabled == enabled.get.toBoolean => true
                  case _                                                                  => false
                }
                .map(_.toJson)
            )
          )
        } else {
          Ok(JsArray(keys.filter(ctx.canUserRead).map(_.toJson)))
        }
      }
    }

  def apiKey(serviceId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceDescriptorDataStore.findById(serviceId).flatMap {
        case None                                 => NotFound(Json.obj("error" -> s"Service with id: '$serviceId' not found")).asFuture
        case Some(desc) if !ctx.canUserRead(desc) => ctx.fforbidden
        case Some(desc)                           =>
          env.datastores.apiKeyDataStore.findById(clientId).map {
            case None                                                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found"))
            case Some(apiKey) if !ctx.canUserRead(apiKey)                                  => ctx.forbidden
            case Some(apiKey) if !apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for service with id: '$serviceId'")
              )
            case Some(apiKey) if apiKey.authorizedOnServiceOrGroups(desc.id, desc.groups)  => {
              sendAudit(
                "ACCESS_SERVICE_APIKEY",
                s"User accessed an apikey from a service descriptor",
                Json.obj("serviceId" -> serviceId, "clientId" -> clientId),
                ctx
              )
              Ok(apiKey.toJson)
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }
}

class ApiKeysFromGroupController(val ApiAction: ApiAction, val cc: ControllerComponents)(using val env: Env)
    extends AbstractController(cc)
    with AdminApiHelper {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  lazy val logger = Logger("otoroshi-apikeys-fg-api")

  def apiKeyFromGroupQuotas(groupId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                   => NotFound(Json.obj("error" -> s"Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserRead(group) => ctx.fforbidden
        case Some(group)                            =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserRead(apiKey)            => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              sendAudit(
                "ACCESS_SERVICE_APIKEY_QUOTAS",
                s"User accessed an apikey quotas from a service descriptor",
                Json.obj("groupId" -> groupId, "clientId" -> clientId),
                ctx
              )
              apiKey.remainingQuotas().map(rq => Ok(rq.toJson))
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def resetApiKeyFromGroupQuotas(groupId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                    => NotFound(Json.obj("error" -> s"Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserWrite(group) => ctx.fforbidden
        case Some(group)                             =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)           => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              sendAudit(
                "RESET_SERVICE_APIKEY_QUOTAS",
                s"User accessed an apikey quotas from a service descriptor",
                Json.obj("groupId" -> groupId, "clientId" -> clientId),
                ctx
              )
              env.datastores.apiKeyDataStore.resetQuotas(apiKey).map(rq => Ok(rq.toJson))
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def apiKeysFromGroup(groupId: String) =
    ApiAction.async { ctx =>
      val paginationPage: Int      = ctx.request.queryString.get("page").flatMap(_.headOption).map(_.toInt).getOrElse(1)
      val paginationPageSize: Int  =
        ctx.request.queryString.get("pageSize").flatMap(_.headOption).map(_.toInt).getOrElse(Int.MaxValue)
      val paginationPosition       = (paginationPage - 1) * paginationPageSize
      val clientId: Option[String] = ctx.request.queryString.get("clientId").flatMap(_.headOption)
      val name: Option[String]     = ctx.request.queryString.get("name").flatMap(_.headOption)
      val group: Option[String]    = ctx.request.queryString.get("group").flatMap(_.headOption)
      val enabled: Option[String]  = ctx.request.queryString.get("enabled").flatMap(_.headOption)
      val hasFilters               = clientId.orElse(name).orElse(group).orElse(name).orElse(enabled).isDefined
      env.datastores.apiKeyDataStore.findByGroup(groupId).fold {
        case Failure(_)       => NotFound(Json.obj("error" -> s"ApiKeys for group with id: '$groupId' does not exist"))
        case Success(apiKeys) => {
          sendAudit(
            "ACCESS_SERVICE_APIKEYS",
            s"User accessed apikeys from a group",
            Json.obj("groupId" -> groupId),
            ctx
          )
          if (hasFilters) {
            Ok(
              JsArray(
                apiKeys
                  .filter(ctx.canUserRead)
                  .filter {
                    case keys if group.isDefined && keys.authorizedOnGroup(group.get)       => true
                    case keys if clientId.isDefined && keys.clientId == clientId.get        => true
                    case keys if name.isDefined && keys.clientName == name.get              => true
                    case keys if enabled.isDefined && keys.enabled == enabled.get.toBoolean => true
                    case _                                                                  => false
                  }
                  .drop(paginationPosition)
                  .take(paginationPageSize)
                  .map(k => ctx.apikeyJson(k))
              )
            )
          } else {
            Ok(JsArray(apiKeys.filter(ctx.canUserRead).map(k => ctx.apikeyJson(k))))
          }
        }
      }
    }

  def apiKeyFromGroup(groupId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                   => NotFound(Json.obj("error" -> s"Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserRead(group) => ctx.fforbidden
        case Some(group)                            =>
          env.datastores.apiKeyDataStore.findById(clientId).map {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found"))
            case Some(apiKey) if !ctx.canUserRead(apiKey)            => ctx.forbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'"))
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              sendAudit(
                "ACCESS_SERVICE_APIKEY",
                s"User accessed an apikey from a service descriptor",
                Json.obj("groupId" -> groupId, "clientId" -> clientId),
                ctx
              )
              Ok(ctx.apikeyJson(apiKey))
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  // an apikey the entity validators refuse, or a patch that cannot be applied
  private def badApikey(details: Either[JsValue, JsValue]): Future[Result] =
    BadRequest(Json.obj("error" -> "Bad ApiKey format", "details" -> details.merge)).asFuture

  def createApiKeyFromGroup(groupId: String) =
    ApiAction.async(parse.json) { ctx =>
      val body: JsObject = ((ctx.request.body \ "clientId").asOpt[String] match {
        case None    => ctx.request.body.as[JsObject] ++ Json.obj("clientId" -> IdGenerator.lowerCaseToken(16))
        case Some(b) => ctx.request.body.as[JsObject]
      }) ++ ((ctx.request.body \ "clientSecret").asOpt[String] match {
        case None    => Json.obj("clientSecret" -> IdGenerator.lowerCaseToken(64))
        case Some(b) => Json.obj()
      })
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                    => NotFound(Json.obj("error" -> s"Service group not found")).asFuture
        case Some(group) if !ctx.canUserWrite(group) => ctx.fforbidden
        case Some(group)                             => {
          val oldGroup   = (body \ "authorizedGroup").asOpt[String].map(g => "group_" + g).toSeq
          val entities   = (Seq("group_" + group.id) ++ oldGroup).distinct
          val apiKeyJson = ((body \ "authorizedEntities").asOpt[Seq[String]] match {
            case Some(groupId) if !groupId.contains(s"group_${group.id}") =>
              body ++ Json.obj("authorizedEntities" -> (entities ++ groupId).distinct)
            case Some(groupId) if groupId.contains(s"group_${group.id}")  => body
            case _                                                     => body ++ Json.obj("authorizedEntities" -> Json.arr("group_" + group.id))
          }) - "authorizedGroup"
          ApiKey.fromJsonSafe(apiKeyJson) match {
            case JsError(e)                                        => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
            case JsSuccess(apiKey, _) if !ctx.canUserWrite(apiKey) => ctx.fforbidden
            case JsSuccess(apiKey, _) if ApiKey.aliasWriteError(apiKey, None).isDefined =>
              BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(apiKey, None).getOrElse(""))).asFuture
            case JsSuccess(_, _) if ctx.validateEntity(apiKeyJson, "apikey").isLeft =>
              badApikey(ctx.validateEntity(apiKeyJson, "apikey"))
            case JsSuccess(apiKey, _)                              =>
              env.datastores.apiKeyDataStore.findById(apiKey.clientId).flatMap {
                case Some(_) => BadRequest(Json.obj("error" -> "Apikey already exists")).asFuture
                case None    => {
                  apiKey.save().map {
                    case false => InternalServerError(Json.obj("error" -> "ApiKey not stored ..."))
                    case true  => {
                      sendAuditAndAlert(
                        "CREATE_APIKEY",
                        s"User created an ApiKey",
                        "ApiKeyCreatedAlert",
                        Json.obj(
                          "group"  -> group.toJson,
                          "apikey" -> apiKey.toJson
                        ),
                        ctx
                      )
                      env.datastores.apiKeyDataStore.addFastLookupByGroup(groupId, apiKey).map { _ =>
                        env.datastores.apiKeyDataStore.findAll()
                      }
                      Created(ctx.apikeyJson(apiKey))
                    }
                  }
                }
              }
          }
        }
      }
    }

  def updateApiKeyFromGroup(groupId: String, clientId: String) =
    ApiAction.async(parse.json) { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                    => NotFound(Json.obj("error" -> s"Service Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserWrite(group) => ctx.fforbidden
        case Some(group)                             =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)           => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              ApiKey.fromJsonSafe(ctx.request.body) match {
                case JsError(e)                                                => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if newApiKey.clientId != clientId =>
                  BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if !ctx.canUserWrite(newApiKey)   => ctx.fforbidden
                case JsSuccess(newApiKey, _) if ApiKey.aliasWriteError(newApiKey, Some(apiKey)).isDefined =>
                  BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(newApiKey, Some(apiKey)).getOrElse(""))).asFuture
                case JsSuccess(_, _) if ctx.validateEntity(ctx.request.body, "apikey").isLeft =>
                  badApikey(ctx.validateEntity(ctx.request.body, "apikey"))
                case JsSuccess(newApiKey, _) if newApiKey.clientId == clientId => {
                  env.datastores.apiKeyDataStore.findById(clientId).flatMap {
                    case None                                        => BadRequest(Json.obj("error" -> "Apikey not found")).asFuture
                    case Some(oldApik) if !ctx.canUserWrite(oldApik) =>
                      BadRequest(Json.obj("error" -> "you cannot access this resource")).asFuture
                    case Some(_)                                     => {
                      sendAuditAndAlert(
                        "UPDATE_APIKEY",
                        s"User updated an ApiKey",
                        "ApiKeyUpdatedAlert",
                        Json.obj(
                          "group"           -> group.toJson,
                          "apikey"          -> newApiKey.toJson,
                          "previous_apikey" -> apiKey.toJson
                        ),
                        ctx
                      )
                      // an apikey written back with the masked credentials it was read with keeps the ones it has
                      val kept = ApiKey.keepingStoredSecrets(newApiKey, Some(apiKey))
                      kept.save().map(_ => Ok(ctx.apikeyJson(kept)))
                    }
                  }
                }
                case other => throw new IllegalStateException(s"unreachable case: $other")
              }
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def patchApiKeyFromGroup(groupId: String, clientId: String) =
    ApiAction.async(parse.json) { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                    => NotFound(Json.obj("error" -> s"Service Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserWrite(group) => ctx.fforbidden
        case Some(group)                             =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)           => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              val currentApiKeyJson = apiKey.toJson
              // a body that is not a json patch, or a patch that cannot be applied, is a bad request
              val patched           = patchJsonSafe(ctx.request.body, currentApiKeyJson)
              val newApiKeyJson     = patched.getOrElse(JsNull)
              ApiKey.fromJsonSafe(newApiKeyJson) match {
                case _ if patched.isLeft                                       => badApikey(patched.left.map(JsString.apply))
                case JsError(e)                                                => BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if newApiKey.clientId != clientId =>
                  BadRequest(Json.obj("error" -> "Bad ApiKey format")).asFuture
                case JsSuccess(newApiKey, _) if !ctx.canUserWrite(newApiKey)   => ctx.fforbidden
                case JsSuccess(newApiKey, _) if ApiKey.aliasWriteError(newApiKey, Some(apiKey)).isDefined =>
                  BadRequest(Json.obj("error" -> ApiKey.aliasWriteError(newApiKey, Some(apiKey)).getOrElse(""))).asFuture
                case JsSuccess(_, _) if ctx.validateEntity(newApiKeyJson, "apikey").isLeft =>
                  badApikey(ctx.validateEntity(newApiKeyJson, "apikey"))
                case JsSuccess(newApiKey, _) if newApiKey.clientId == clientId => {
                  sendAuditAndAlert(
                    "UPDATE_APIKEY",
                    s"User updated an ApiKey",
                    "ApiKeyUpdatedAlert",
                    Json.obj(
                      "group"           -> group.toJson,
                      "apikey"          -> newApiKey.toJson,
                      "previous_apikey" -> apiKey.toJson
                    ),
                    ctx
                  )
                  // an apikey written back with the masked credentials it was read with keeps the ones it has
                  val kept = ApiKey.keepingStoredSecrets(newApiKey, Some(apiKey))
                  kept.save().map(_ => Ok(ctx.apikeyJson(kept)))
                }
                case other => throw new IllegalStateException(s"unreachable case: $other")
              }
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }

  def deleteApiKeyFromGroup(groupId: String, clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.serviceGroupDataStore.findById(groupId).flatMap {
        case None                                    => NotFound(Json.obj("error" -> s"Group with id: '$groupId' not found")).asFuture
        case Some(group) if !ctx.canUserWrite(group) => ctx.fforbidden
        case Some(group)                             =>
          env.datastores.apiKeyDataStore.findById(clientId).flatMap {
            case None                                                => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
            case Some(apiKey) if !ctx.canUserWrite(apiKey)           => ctx.fforbidden
            case Some(apiKey) if !apiKey.authorizedOnGroup(group.id) =>
              NotFound(
                Json.obj("error" -> s"ApiKey with clientId '$clientId' not found for group with id: '$groupId'")
              ).asFuture
            case Some(apiKey) if apiKey.authorizedOnGroup(group.id)  => {
              sendAuditAndAlert(
                "DELETE_APIKEY",
                s"User deleted an ApiKey",
                "ApiKeyDeletedAlert",
                Json.obj(
                  "group"  -> group.toJson,
                  "apikey" -> apiKey.toJson
                ),
                ctx
              )
              env.datastores.apiKeyDataStore.deleteFastLookupByGroup(groupId, apiKey)
              apiKey.delete().map(res => Ok(Json.obj("deleted" -> true)))
            }
            case other => throw new IllegalStateException(s"unreachable case: $other")
          }
      }
    }
}

class ApiKeysController(val ApiAction: ApiAction, val cc: ControllerComponents)(using val env: Env)
    extends AbstractController(cc)
    with BulkControllerHelper[ApiKey, JsValue]
    with CrudControllerHelper[ApiKey, JsValue]
    with AdminApiHelper {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit lazy val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  lazy val logger = Logger("otoroshi-apikeys-api")

  override def isApikey: Boolean = true

  override def singularName: String = "apikey"

  override def buildError(status: Int, message: String): ApiError[JsValue] =
    JsonApiError(status, play.api.libs.json.JsString(message))

  override def readEntity(json: JsValue): Either[JsValue, ApiKey] =
    ApiKey._fmt.reads(json).asEither match {
      case Left(e)  => Left(JsError.toJson(e))
      case Right(r) => Right(r)
    }

  override def writeEntity(entity: ApiKey): JsValue = ApiKey._fmt.writes(entity)

  // the credentials of an apikey are only answered to a caller that could have granted it
  override def writeEntityFor(entity: ApiKey, ctx: ApiActionContextCapable)(using env: Env): JsValue =
    if (ctx.canUserReadApikeySecret(entity)) writeEntity(entity) else ApiKey.withoutSecrets(writeEntity(entity))

  // an apikey written back with the masked credentials it was read with keeps the ones it has
  // nothing an alias key refuses (ApiKey.aliasWriteError), against the key as it is stored
  private def withoutAliasError(entity: ApiKey)(
      f: => Future[Either[ApiError[JsValue], EntityAndContext[ApiKey]]]
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], EntityAndContext[ApiKey]]] =
    env.datastores.apiKeyDataStore.findById(entity.clientId).flatMap { stored =>
      ApiKey.aliasWriteError(entity, stored) match {
        case Some(error) => Left(JsonApiError(400, Json.obj("error" -> error))).vfuture
        case None        => f
      }
    }

  private def withStoredSecrets(entity: ApiKey)(using env: Env, ec: ExecutionContext): Future[ApiKey] =
    if (!ApiKey.carriesMaskedSecret(entity)) entity.vfuture
    else env.datastores.apiKeyDataStore.findById(entity.clientId).map(stored => ApiKey.keepingStoredSecrets(entity, stored))

  override def findByIdOps(
      id: String,
      req: RequestHeader
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], OptionalEntityAndContext[ApiKey]]] = {
    env.datastores.apiKeyDataStore.findById(id).map { opt =>
      Right(
        OptionalEntityAndContext(
          entity = opt,
          action = "ACCESS_APIKEY",
          message = "User accessed a apikey",
          metadata = Json.obj("ApiKeyId" -> id),
          alert = "ApiKeyAccessed"
        )
      )
    }
  }

  override def findAllOps(
      req: RequestHeader
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], SeqEntityAndContext[ApiKey]]] = {
    env.datastores.apiKeyDataStore.findAll().map { seq =>
      Right(
        SeqEntityAndContext(
          entity = seq,
          action = "ACCESS_ALL_APIKEYS",
          message = "User accessed all apikeys",
          metadata = Json.obj(),
          alert = "ApiKeysAccessed"
        )
      )
    }
  }

  override def createEntityOps(
      _entity: ApiKey,
      req: RequestHeader
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], EntityAndContext[ApiKey]]] =
    withoutAliasError(_entity) { withStoredSecrets(_entity).flatMap { entity => env.datastores.apiKeyDataStore.set(entity).map {
      case true  => {
        Right(
          EntityAndContext(
            entity = entity,
            action = "CREATE_APIKEY",
            message = "User created a apikey",
            metadata = entity.toJson.as[JsObject],
            alert = "ApiKeyCreatedAlert"
          )
        )
      }
      case false => {
        Left(
          JsonApiError(
            500,
            Json.obj("error" -> "apikey not stored ...")
          )
        )
      }
    }
  } }

  override def updateEntityOps(
      _entity: ApiKey,
      req: RequestHeader
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], EntityAndContext[ApiKey]]] =
    withoutAliasError(_entity) { withStoredSecrets(_entity).flatMap { entity => env.datastores.apiKeyDataStore.set(entity).map {
      case true  => {
        Right(
          EntityAndContext(
            entity = entity,
            action = "UPDATE_APIKEY",
            message = "User updated a apikey",
            metadata = entity.toJson.as[JsObject],
            alert = "ApiKeyUpdatedAlert"
          )
        )
      }
      case false => {
        Left(
          JsonApiError(
            500,
            Json.obj("error" -> "apikey not stored ...")
          )
        )
      }
    }
  } }

  override def deleteEntityOps(
      id: String,
      req: RequestHeader
  )(using env: Env, ec: ExecutionContext): Future[Either[ApiError[JsValue], NoEntityAndContext[ApiKey]]] = {
    env.datastores.apiKeyDataStore.delete(id).map {
      case true  => {
        Right(
          NoEntityAndContext(
            action = "DELETE_APIKEY",
            message = "User deleted a apikey",
            metadata = Json.obj("ApiKeyId" -> id),
            alert = "ApiKeyDeletedAlert"
          )
        )
      }
      case false => {
        Left(
          JsonApiError(
            500,
            Json.obj("error" -> "apikey not deleted ...")
          )
        )
      }
    }
  }

  def getBearerValue(clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.apiKeyDataStore.findById(clientId).flatMap {
        case None                                     => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
        case Some(apiKey) if !ctx.canUserRead(apiKey) => ctx.fforbidden
        // a bearer is the secret of the apikey in another form
        case Some(apiKey) if !ctx.canUserReadApikeySecret(apiKey) => ctx.fforbidden
        case Some(apiKey)                             => {
          sendAudit(
            "ACCESS_SERVICE_APIKEY_SINGLE",
            s"User accessed an apikey quotas from a service descriptor",
            Json.obj("clientId" -> clientId),
            ctx
          )
          Ok(
            Json
              .obj(
                "bearer" -> apiKey.toBearer()
              )
              // the next bearer is only valid while the secret is rotating, see ApiKey.checkBearer
              .applyOnIf(apiKey.rotation.enabled && apiKey.rotation.nextSecret.isDefined) { json =>
                json ++ Json.obj("bearer_next" -> apiKey.toNextBearer())
              }
              .applyOnWithOpt(ctx.request.getQueryString("newSecret")) { case (json, newSecret) =>
                json ++ Json.obj("bearer_new" -> apiKey.copy(clientSecret = newSecret).toBearer())
              }
          ).vfuture
        }
      }
    }

  def apiKeyQuotas(clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.apiKeyDataStore.findById(clientId).flatMap {
        case None                                     => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
        case Some(apiKey) if !ctx.canUserRead(apiKey) => ctx.fforbidden
        case Some(apiKey)                             => {
          sendAudit(
            "ACCESS_SERVICE_APIKEY_QUOTAS",
            s"User accessed an apikey quotas from a service descriptor",
            Json.obj("clientId" -> clientId),
            ctx
          )
          val strategy = env.rateLimiter.getOrCreate(
            clientId,
            TypedMap.empty,
            apiKey.throttlingStrategy
          )
          strategy.quotas(clientId, apiKey.allowedQuota, env.throttlingWindow).map(rq => Ok(rq.legacy().toJson))
        }
      }
    }

  def resetApiKeyQuotas(clientId: String) =
    ApiAction.async { ctx =>
      env.datastores.apiKeyDataStore.findById(clientId).flatMap {
        case None                                      => NotFound(Json.obj("error" -> s"ApiKey with clientId '$clientId' not found")).asFuture
        case Some(apiKey) if !ctx.canUserWrite(apiKey) => ctx.fforbidden
        case Some(apiKey)                              => {
          sendAudit(
            "RESET_SERVICE_APIKEY_QUOTAS",
            s"User reset an apikey quotas for a service descriptor",
            Json.obj("clientId" -> clientId),
            ctx
          )
          val strategy = env.rateLimiter.getOrCreate(
            clientId,
            TypedMap.empty,
            apiKey.throttlingStrategy
          )
          strategy.reset(clientId, apiKey.allowedQuota, env.throttlingWindow).map(rq => Ok(rq.legacy().toJson))
        }
      }
    }

  override def extractId(entity: ApiKey): String = entity.clientId
}
