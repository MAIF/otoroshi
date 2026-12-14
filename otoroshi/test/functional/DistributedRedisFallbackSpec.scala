package functional

import com.dimafeng.testcontainers.FixedHostPortGenericContainer
import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.time.{Millis, Seconds, Span}
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.models.{ApiKey, RouteIdentifier}
import otoroshi.next.models.{NgPluginInstance, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{ApikeyCalls, LuaDistributedRedisThrottlingStrategyConfig}
import otoroshi.security.IdGenerator
import play.api.Configuration
import play.api.http.Status
import play.api.libs.json.Json

import scala.util.Try

// otoroshi with a dedicated redis for its distributed rate limiter, started in a container that a test can stop
trait DistributedRedisSpec extends PluginsTestSpecBase {

  def fallbackConfig: String

  val redisPort = TargetService.freePort

  // a new container each time: a stopped one is removed
  def redis(): FixedHostPortGenericContainer = FixedHostPortGenericContainer(
    imageName = "redis:7-alpine",
    waitStrategy = Wait.forLogMessage(".*Ready to accept connections.*\\n", 1),
    portBindings = Seq(redisPort -> 6379)
  )

  var container = redis()

  override def configurationSpec: Configuration = Configuration(
    ConfigFactory
      .parseString(s"""
         |otoroshi.rate-limiter.distributed-redis.enabled = true
         |otoroshi.rate-limiter.distributed-redis.uris = ["redis://127.0.0.1:$redisPort"]
         |otoroshi.rate-limiter.distributed-redis.command-timeout = 500
         |$fallbackConfig
         |""".stripMargin)
      .resolve()
  )

  override def beforeAll(): Unit = {
    container.start()
    super.beforeAll()
  }

  override def afterAll(): Unit = {
    super.afterAll()
    Try(container.stop())
  }

  def apikeyRoute(): NgRoute =
    createLocalRoute(
      Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[ApikeyCalls])),
      result = _ => Json.obj("ok" -> true)
    ).futureValue

  def apikeyOf(route: NgRoute, lua: Boolean = false): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "distributed-redis-fallback",
      authorizedEntities = Seq(RouteIdentifier(route.id)),
      throttlingStrategy = if (lua) Some(LuaDistributedRedisThrottlingStrategyConfig()) else None
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  def call(route: NgRoute, apikey: ApiKey): Int =
    ws.url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders(
        "Host"                   -> route.frontend.domains.head.domain,
        "Otoroshi-Client-Id"     -> apikey.clientId,
        "Otoroshi-Client-Secret" -> apikey.clientSecret
      )
      .get()
      .futureValue
      .status

  // the calls the dedicated redis counted for a client id
  def distributedCount(clientId: String): Long =
    Try(
      container
        .execInContainer("redis-cli", "GET", s"${env.storageRoot}:ratelimiter:quotas:global:$clientId")
        .getStdout
        .trim
        .toLong
    ).getOrElse(0L)

  // the calls the legacy counters of the datastore counted for a client id
  def legacyCount(clientId: String): Long =
    env.datastores.redis
      .get(s"${env.storageRoot}:apikey:quotas:global:$clientId")
      .futureValue
      .map(_.utf8String.toLong)
      .getOrElse(0L)
}

// the dedicated redis of the distributed rate limiter going down and coming back (#3009):
// sbt "testOnly functional.DistributedRedisFallbackSpec"
class DistributedRedisFallbackSpec extends DistributedRedisSpec with Eventually {

  override def fallbackConfig: String =
    """otoroshi.rate-limiter.distributed-redis.fallback.retry-every = 1000
      |otoroshi.rate-limiter.distributed-redis.fallback.after-failures = 3""".stripMargin

  "the distributed rate limiter" should {

    "count on the legacy counters while its redis is down, and on its redis again once it is back" in {
      val route  = apikeyRoute()
      val apikey = apikeyOf(route)
      val lua    = apikeyOf(route, lua = true)

      // the dedicated redis is up
      call(route, apikey) mustBe Status.OK
      call(route, lua) mustBe Status.OK
      distributedCount(apikey.clientId) mustBe 1
      legacyCount(apikey.clientId) mustBe 0

      // it goes down: the calls go on, counted on the legacy counters
      container.stop()
      (1 to 5).map(_ => call(route, apikey)) mustBe Seq.fill(5)(Status.OK)
      (1 to 5).map(_ => call(route, lua)) mustBe Seq.fill(5)(Status.OK)
      legacyCount(apikey.clientId) mustBe 5
      legacyCount(lua.clientId) mustBe 5

      // it comes back, empty: the calls are counted on it again, and on it only
      container = redis()
      container.start()
      eventually(timeout(Span(60, Seconds)), interval(Span(500, Millis))) {
        call(route, apikey) mustBe Status.OK
        distributedCount(apikey.clientId) must be > 0L
      }
      val legacy = legacyCount(apikey.clientId)
      call(route, apikey) mustBe Status.OK
      call(route, lua) mustBe Status.OK
      legacyCount(apikey.clientId) mustBe legacy

      deleteOtoroshiApiKey(apikey).futureValue
      deleteOtoroshiApiKey(lua).futureValue
      deleteOtoroshiRoute(route).futureValue
    }

    "switch to the legacy counters only after the failures in a row of the settings" in {
      val route  = apikeyRoute()
      val apikey = apikeyOf(route)
      call(route, apikey) mustBe Status.OK
      env.rateLimiter.distributedRedisDown mustBe false

      // the calls before the third failure in a row are counted on the legacy counters, without the switch
      container.stop()
      call(route, apikey) mustBe Status.OK
      env.rateLimiter.distributedRedisDown mustBe false
      call(route, apikey) mustBe Status.OK
      env.rateLimiter.distributedRedisDown mustBe false
      call(route, apikey) mustBe Status.OK
      env.rateLimiter.distributedRedisDown mustBe true
      legacyCount(apikey.clientId) mustBe 3

      container = redis()
      container.start()
      eventually(timeout(Span(60, Seconds)), interval(Span(500, Millis))) {
        call(route, apikey) mustBe Status.OK
        env.rateLimiter.distributedRedisDown mustBe false
      }

      deleteOtoroshiApiKey(apikey).futureValue
      deleteOtoroshiRoute(route).futureValue
    }
  }
}

// the dedicated redis of the distributed rate limiter going down, without fallback:
// sbt "testOnly functional.DistributedRedisWithoutFallbackSpec"
class DistributedRedisWithoutFallbackSpec extends DistributedRedisSpec {

  override def fallbackConfig: String = "otoroshi.rate-limiter.distributed-redis.fallback.enabled = false"

  "the distributed rate limiter" should {

    "fail the calls counted on its redis when it cannot be reached" in {
      val route  = apikeyRoute()
      val apikey = apikeyOf(route)
      call(route, apikey) mustBe Status.OK

      container.stop()
      call(route, apikey) must be >= 500
      legacyCount(apikey.clientId) mustBe 0
    }
  }
}
