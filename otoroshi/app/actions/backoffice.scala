package otoroshi.actions

import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.http.scaladsl.model.Uri.Path
import org.apache.pekko.http.scaladsl.util.FastFuture
import otoroshi.auth.GenericOauth2Module
import otoroshi.env.Env
import otoroshi.events.{Alerts, BlackListedBackOfficeUserAlert}
import otoroshi.gateway.Errors
import otoroshi.models.BackOfficeUser
import otoroshi.models.RightsChecker.{SuperAdminOnly, TenantAdminOnly}
import otoroshi.models.{ApiKey, EntityKind, EntityLocationSupport, PersonalAdminApikey, RightsChecker, TenantId}
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.Results.Status
import play.api.mvc.*
import otoroshi.utils.http.RequestImplicits.*

import scala.concurrent.{ExecutionContext, Future}

case class BackOfficeActionContext[A](request: Request[A], user: Option[BackOfficeUser]) {
  def connected: Boolean              = user.isDefined
  def from(using env: Env): String = request.theIpAddress
  def ua: String                      = request.theUserAgent
}

case class BackOfficeActionContextAuth[A](request: Request[A], user: BackOfficeUser) {

  lazy val forbidden  = ApiActionContext.forbidden
  lazy val fforbidden = ApiActionContext.fforbidden

  def from(using env: Env): String = request.theIpAddress
  def ua: String                      = request.theUserAgent

  lazy val currentTenant: TenantId = {
    val value = request.headers.get("Otoroshi-Tenant").getOrElse("default")
    TenantId(value)
  }

  private def rootOrTenantAdmin(user: BackOfficeUser)(f: => Boolean)(using env: Env): Boolean = {
    if (env.bypassUserRightsCheck || SuperAdminOnly.canPerform(user, currentTenant)) { // || TenantAdminOnly.canPerform(user, currentTenant)) {
      true
    } else {
      f
    }
  }

  def canUserRead[T <: EntityLocationSupport](item: T)(using env: Env): Boolean = {
    rootOrTenantAdmin(user) {
      (currentTenant.value == item.location.tenant.value || item.location.tenant == TenantId.all) && user.rights
        .canReadTenant(item.location.tenant) && user.rights.canReadTeams(currentTenant, item.location.teams) &&
      user.rights.canReadKinds(item.location.tenant, item.location.teams, EntityKind.of(item)) &&
      (item match {
        case apikey: ApiKey =>
          !PersonalAdminApikey.isPersonal(apikey) ||
          PersonalAdminApikey.canRead(apikey.metadata, PersonalAdminApikey.ownerFor(user), user)
        case _              => true
      })
    }
  }
  // whether the user sees the credentials of an apikey it can read, see ApiActionContext.canUserReadApikeySecret
  def canUserReadApikeySecret(apikey: ApiKey)(using env: Env): Boolean =
    ApiActionContext.canUserReadApikeySecret(apikey, user, PersonalAdminApikey.ownerFor(user))

  // the json of an apikey in a response of the backoffice: without its credentials when the user cannot see them
  def apikeyJson(apikey: ApiKey)(using env: Env): JsValue =
    if (canUserReadApikeySecret(apikey)) apikey.toJson else ApiKey.withoutSecrets(apikey.toJson)

  def canUserWrite[T <: EntityLocationSupport](item: T)(using env: Env): Boolean = {
    rootOrTenantAdmin(user) {
      (currentTenant.value == item.location.tenant.value || item.location.tenant == TenantId.all) && user.rights
        .canWriteTenant(item.location.tenant) && user.rights.canWriteTeams(currentTenant, item.location.teams) &&
      user.rights.canWriteKinds(item.location.tenant, item.location.teams, EntityKind.of(item)) &&
      !ApiActionContext.isAdminApiEntity(item) &&
      (item match {
        case apikey: ApiKey => !PersonalAdminApikey.isPersonal(apikey) || PersonalAdminApikey.canWrite(user)
        case _              => true
      })
    }
  }

  // by name, like ApiActionContext.checkRights: a by value block would run before the rights are checked
  def checkRights(rc: RightsChecker)(f: => Future[Result])(using ec: ExecutionContext, env: Env): Future[Result] = {
    if (env.bypassUserRightsCheck) {
      f
    } else {
      if (rc.canPerform(user, currentTenant)) {
        f
      } else {
        Results.Forbidden(Json.obj("error" -> "You're not authorized here !")).future
      }
    }
  }
}

class BackOfficeAction(val parser: BodyParser[AnyContent])(using env: Env)
    extends ActionBuilder[BackOfficeActionContext, AnyContent]
    with ActionFunction[Request, BackOfficeActionContext] {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  override def invokeBlock[A](
      request: Request[A],
      block: (BackOfficeActionContext[A]) => Future[Result]
  ): Future[Result] = {
    val host = request.theDomain // if (request.host.contains(":")) request.host.split(":")(0) else request.host
    def perform(): Future[Result] = {
      request.session.get("bousr").map { id =>
        env.datastores.backOfficeUserDataStore.findById(id).flatMap {
          case Some(user) => user.withPolicyRights().flatMap(u => block(BackOfficeActionContext(request, Some(u))))
          case None       => block(BackOfficeActionContext(request, None))
        }
      } getOrElse {
        block(BackOfficeActionContext(request, None))
      }
    }
    host match {
      case env.backOfficeHost                     => perform()
      case h if env.backofficeDomains.contains(h) => perform()
      case _                                      => {
        Errors.craftResponseResult(
          s"Not found",
          Status(404),
          request,
          None,
          Some("errors.not.found"),
          attrs = TypedMap.empty
        )
      }
    }
  }

  override protected def executionContext: ExecutionContext = ec
}

class BackOfficeActionAuth(val parser: BodyParser[AnyContent])(using env: Env)
    extends ActionBuilder[BackOfficeActionContextAuth, AnyContent]
    with ActionFunction[Request, BackOfficeActionContextAuth] {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  // val checker = new AdminClearanceChecker()(env)

  override def invokeBlock[A](
      request: Request[A],
      block: (BackOfficeActionContextAuth[A]) => Future[Result]
  ): Future[Result] = {

    implicit val req = request

    val host = request.theDomain // if (request.host.contains(":")) request.host.split(":")(0) else request.host
    def perform(): Future[Result] = {

      def callAction() = {
        // val redirectTo = env.rootScheme + env.backOfficeHost + otoroshi.controllers.routes.Auth0Controller.backOfficeLogin(Some(s"${env.rootScheme}${request.host}${request.relativeUri}")).url
        val redirectTo =
          env.rootScheme + request.theHost + otoroshi.controllers.routes.BackOfficeController.index.url
        request.session.get("bousr").map { id =>
          env.datastores.backOfficeUserDataStore.findById(id).flatMap {
            case Some(user) => {
              env.datastores.backOfficeUserDataStore.blacklisted(user.email).flatMap {
                case true  => {
                  Alerts.send(
                    BlackListedBackOfficeUserAlert(
                      env.snowflakeGenerator.nextIdStr(),
                      env.env,
                      user,
                      request.theIpAddress,
                      request.theUserAgent
                    )
                  )
                  FastFuture.successful(
                    Results
                      .NotFound(otoroshi.views.html.oto.error("Error", env))
                      .removingFromSession("bousr")(using request)
                  )
                }
                case false =>
                  //checker.check(req, user) {
                  user.withAuthModuleConfig { auth =>
                    GenericOauth2Module.handleTokenRefresh(auth, user)
                  }
                  user.withPolicyRights().flatMap(u => block(BackOfficeActionContextAuth(request, u)))
                //}
              }
            }
            case None       =>
              FastFuture.successful(
                Results
                  .Redirect(redirectTo)
                  .addingToSession(
                    "bo-redirect-after-login" -> s"${env.rootScheme}${request.theHost}${request.relativeUri}"
                  )
              )
          }
        } getOrElse {
          FastFuture.successful(
            Results
              .Redirect(redirectTo)
              .addingToSession(
                "bo-redirect-after-login" -> s"${env.rootScheme}${request.theHost}${request.relativeUri}"
              )
          )
        }
      }

      request.headers
        .get("Origin")
        .map(Uri.apply)
        .orElse(
          request.headers.get("Referer").map(Uri.apply).map(uri => uri.copy(path = Path.Empty))
        )
        .map(u => u.authority.copy(port = 0).toString()) match {
        // the same hosts as the host check below: the backoffice can be served on its alternative domains too
        case Some(origin) if origin == env.backOfficeHost || env.backofficeDomains.contains(origin) => {
          if (
            req.thePath.startsWith("/bo/api/") && env.datastores.globalConfigDataStore
              .latest()
              .apiReadOnly && req.method != "GET"
          ) {
            Errors.craftResponseResult(
              s"You're not authorized",
              Status(401),
              request,
              None,
              Some("errors.not.authorized"),
              attrs = TypedMap.empty
            )
          } else {
            callAction()
          }
        }
        case Some(_) if request.method.toLowerCase != "get"                                         =>
          Errors.craftResponseResult(
            s"Bad origin",
            Status(417),
            request,
            None,
            Some("errors.bad.origin"),
            attrs = TypedMap.empty
          )
        case _                                                                                   => callAction()
      }
    }
    host match {
      case env.backOfficeHost                     => perform()
      case h if env.backofficeDomains.contains(h) => perform()
      case _                                      => {
        Errors.craftResponseResult(
          s"Not found",
          Status(404),
          request,
          None,
          Some("errors.not.found"),
          attrs = TypedMap.empty
        )
      }
    }
  }

  override protected def executionContext: ExecutionContext = ec
}
