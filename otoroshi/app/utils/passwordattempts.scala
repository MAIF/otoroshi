package otoroshi.utils

import otoroshi.auth.ErrorReason
import otoroshi.env.Env
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.Json
import play.api.mvc.{RequestHeader, Result, Results}

import java.util.Locale
import scala.concurrent.{ExecutionContext, Future}

/**
 * Online guessing of passwords: once `maxFailures` checks failed for the same identifier from the same address within
 * the window, the next checks are refused without being run, which also spares the cost of a bcrypt per attempt. The
 * failures are counted per identifier and address, so that nobody can lock a user out from another address.
 */
object PasswordAttempts {

  val tooManyFailuresResult: Result =
    Results.TooManyRequests(Json.obj("error" -> "too many failed attempts, retry later"))

  val tooManyFailuresReason: ErrorReason = ErrorReason("too many failed attempts")

  // people behind a proxy that is not declared come from the same connection: it allows more failures than an address
  private val connectionFactor = 5L

  private case class Counter(key: String, maxFailures: Long)

  private def counter(scope: String, identifier: String, address: String, maxFailures: Long)(using env: Env): Counter =
    Counter(s"${env.storageRoot}:password-attempts:${s"$scope:$identifier:$address".sha256}", maxFailures)

  // the failures of the address of the caller first. Without trusted proxies, this address can come from a header the
  // caller writes: the failures of the connection are counted too
  private def counters(scope: String, identifier: String, request: RequestHeader)(using env: Env): Seq[Counter] = {
    // the same user for a ldap server
    val name       = identifier.trim.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT)
    val address    = request.theIpAddress
    val connection = request.ipFromSocket
    val max        = env.passwordAttemptsMaxFailures
    val verified   = address == connection || (env.trustedProxiesMatcher.nonEmpty && !env.useLegacyClientIpAddress)
    val ofAddress  = counter(scope, name, address, max)
    if (verified) Seq(ofAddress)
    else Seq(ofAddress, counter(scope, name, s"connection:$connection", max * connectionFactor))
  }

  private def tooManyFailures(counters: Seq[Counter])(using env: Env, ec: ExecutionContext): Future[Boolean] =
    Future
      .traverse(counters) { counter =>
        env.datastores.rawDataStore
          .get(counter.key)
          .map(_.flatMap(_.utf8String.toLongOption).exists(_ >= counter.maxFailures))
      }
      .map(_.contains(true))

  private def failed(counters: Seq[Counter])(using env: Env, ec: ExecutionContext): Future[Unit] =
    Future
      .traverse(counters) { counter =>
        env.datastores.rawDataStore.incr(counter.key).flatMap {
          case 1L => env.datastores.rawDataStore.pexpire(counter.key, env.passwordAttemptsWindowMillis).map(_ => ())
          case _  => ().vfuture
        }
      }
      .map(_ => ())

  // the failures of the connection can be the ones of somebody else: a success does not forget them
  private def succeeded(counters: Seq[Counter])(using env: Env, ec: ExecutionContext): Future[Unit] =
    env.datastores.rawDataStore.del(counters.take(1).map(_.key)).map(_ => ())

  /**
   * Runs `check` unless too many checks already failed, in which case `blocked` is returned, then records the outcome
   * of the check.
   */
  def guard[A](scope: String, identifier: String, request: RequestHeader)(blocked: => A)(isFailure: A => Boolean)(
      check: => Future[A]
  )(using env: Env, ec: ExecutionContext): Future[A] = {
    if (!env.passwordAttemptsEnabled) check
    else {
      val all = counters(scope, identifier, request)
      tooManyFailures(all).flatMap {
        case true  => blocked.vfuture
        case false => check.flatMap(result => (if (isFailure(result)) failed(all) else succeeded(all)).map(_ => result))
      }
    }
  }

  /**
   * The checks of the passwords of an auth. module, whatever the way they are asked for (form, prompt, webauthn, plugin,
   * profile page): they all count together.
   */
  def guardModule[U](moduleId: String, username: String, request: RequestHeader)(
      check: => Future[Either[ErrorReason, U]]
  )(using env: Env, ec: ExecutionContext): Future[Either[ErrorReason, U]] =
    guard[Either[ErrorReason, U]](s"auth-module:$moduleId", username, request)(Left(tooManyFailuresReason))(_.isLeft)(check)
}
