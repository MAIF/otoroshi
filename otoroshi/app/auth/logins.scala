package otoroshi.auth

import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.utils.crypto.Signatures
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.BetterConfiguration
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.{Cookie, DiscardingCookie, RequestHeader, Result}

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}

// a login that goes through an identity provider ends in the browser that began it. It has an id, sent to the provider
// and given back with its answer, and a cookie of its own in the browser: logins can go on in several tabs at once
case class LoginAttempt(id: String, cookie: Cookie)

object LoginAttempt {

  val backoffice: String = "backoffice"

  val unknown: ErrorReason = ErrorReason("this login was not started in this browser, or it took too long. Please log in again")

  private val prefix     = "otoroshi-login-"
  private val maxAge     = 1.hour
  // the ones that are never finished are dropped, the oldest first: a page can ask for a login each time it polls
  private val maxPending = 5

  def isCookie(name: String): Boolean = name.startsWith(prefix)

  // the place is the route the login is for, or the backoffice. `answeredByPost` tells that the provider sends the browser
  // back with a form: a browser only sends the cookies that ask for it with a request that another site posts
  def start(moduleId: String, place: String, answeredByPost: Boolean = false)(using
      request: RequestHeader,
      env: Env
  ): LoginAttempt = {
    // an id begins with its date, and with a letter, as saml asks for
    val id      = s"z${java.lang.Long.toString(System.currentTimeMillis(), 36)}${IdGenerator.token(35)}"
    val secured = request.theSecured || env.exposedRootSchemeIsHttps
    val cookie  = Cookie(
      name = prefix + id,
      value = proof(id, moduleId, place),
      maxAge = Some(maxAge.toSeconds.toInt),
      domain = sessionDomains.find(covers(_, request.theDomain)),
      secure = secured,
      httpOnly = true,
      sameSite =
        if (!answeredByPost) Some(Cookie.SameSite.Lax)
        else if (secured) Some(Cookie.SameSite.None)
        else None
    )
    LoginAttempt(id, cookie)
  }

  // whether the browser of this request is the one that began this login, for this module and this place
  def isFromBrowser(id: Option[String], moduleId: String, place: String)(using
      request: RequestHeader,
      env: Env
  ): Boolean = id.exists { value =>
    request.cookies
      .get(prefix + value)
      .exists(cookie => Signatures.constantTimeEquals(cookie.value, proof(value, moduleId, place)))
  }

  private def proof(id: String, moduleId: String, place: String)(using env: Env): String =
    env.sign(s"login-attempt:$id:$moduleId:$place")

  // the domains of the sessions of otoroshi: the provider can send the browser back to another host of these domains
  private def sessionDomains(using env: Env): Seq[String] =
    (Seq(env.sessionDomain) ++ env.configuration.getOptionalWithFileSupport[String]("play.http.session.domain")).distinct

  private def covers(domain: String, host: String): Boolean = {
    val name = domain.stripPrefix(".").toLowerCase
    host.toLowerCase == name || host.toLowerCase.endsWith(s".$name")
  }

  extension (result: Result) {

    def startingLogin(attempt: LoginAttempt)(using request: RequestHeader, env: Env): Result = {
      val pending = request.cookies.map(_.name).filter(isCookie).toSeq.distinct.sorted
      pending
        .dropRight(maxPending - 1)
        .foldLeft(result)((res, name) => res.discardingCookies(discarding(name)*))
        .withCookies(attempt.cookie)
    }

    def endingLogin(id: Option[String])(using request: RequestHeader, env: Env): Result =
      id.map(prefix + _).filter(name => request.cookies.get(name).isDefined) match {
        case Some(name) => result.discardingCookies(discarding(name)*)
        case None       => result
      }
  }

  private def discarding(name: String)(using env: Env): Seq[DiscardingCookie] =
    DiscardingCookie(name) +: sessionDomains.map(domain => DiscardingCookie(name, domain = Some(domain)))
}

// the user whose password was checked by the prompt of a module waits for the callback of this module, at the same place:
// the route the login is for, or the backoffice
object PromptedUser {

  def keep(token: String, moduleId: String, place: String, user: JsValue)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Unit] = env.datastores.authConfigsDataStore
    .setUserForToken(token, Json.obj("module" -> moduleId, "place" -> place, "user" -> user))

  def find(token: String, moduleId: String, place: String)(using
      ec: ExecutionContext,
      env: Env
  ): Future[Option[JsValue]] = env.datastores.authConfigsDataStore.getUserForToken(token).map { found =>
    found
      .filter(kept => (kept \ "module").asOpt[String].contains(moduleId) && (kept \ "place").asOpt[String].contains(place))
      .flatMap(kept => (kept \ "user").asOpt[JsValue])
  }
}
