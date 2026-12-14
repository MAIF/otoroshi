package functional

import com.dimafeng.testcontainers.{ForAllTestContainer, GenericContainer}
import io.vertx.pgclient.{PgBuilder, PgConnectOptions}
import io.vertx.sqlclient.{Pool, PoolOptions, Tuple => VertxTuple}
import org.scalatest.OptionValues
import org.scalatest.concurrent.{IntegrationPatience, ScalaFutures}
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.*
import otoroshi.next.analytics.exporter.OtoroshiEventsProjections.{
  AlertEventProjection,
  AuditEventProjection,
  HealthCheckProjection
}
import otoroshi.next.analytics.queries.{AnalyticsQuery, Bucketing, Filters, OtoroshiEventsQueries}
import otoroshi.storage.drivers.reactivepg.pgimplicits.*
import play.api.libs.json.*

import java.time.Instant
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The audit events, the alerts and the health checks of otoroshi stored by the user analytics exporter, and the queries
 * of the audit log, of the alert log and of the health of the routes, against a real postgresql.
 *
 *   sbt 'testOnly functional.UserAnalyticsOtoroshiEventsPgSpec'
 */
class UserAnalyticsOtoroshiEventsPgSpec
    extends org.scalatest.wordspec.AnyWordSpec
    with org.scalatest.matchers.must.Matchers
    with OptionValues
    with ScalaFutures
    with IntegrationPatience
    with ForAllTestContainer {

  private val pgUser     = "otoroshi"
  private val pgPassword = "otoroshi"
  private val pgDatabase = "otoroshi"
  private val pgPort     = 5432

  override val container: GenericContainer = GenericContainer(
    dockerImage = "postgres:16-alpine",
    exposedPorts = Seq(pgPort),
    env = Map(
      "POSTGRES_USER"     -> pgUser,
      "POSTGRES_PASSWORD" -> pgPassword,
      "POSTGRES_DB"       -> pgDatabase
    ),
    waitStrategy = Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2)
  )

  private given ec: ExecutionContext = ExecutionContext.global
  // the queries do not use the env of otoroshi
  private given env: Env             = null

  private lazy val settings = UserAnalyticsExporterSettings(
    host = container.host,
    port = container.mappedPort(pgPort),
    database = pgDatabase,
    user = pgUser,
    password = pgPassword,
    retentionDays = 30
  )

  private lazy val pool: Pool = PgBuilder
    .pool()
    .connectingTo(
      new PgConnectOptions()
        .setHost(settings.host)
        .setPort(settings.port)
        .setDatabase(settings.database)
        .setUser(settings.user)
        .setPassword(settings.password)
    )
    .`with`(new PoolOptions().setMaxSize(4))
    .build()

  private def await[A](f: Future[A]): A = Await.result(f, 60.seconds)

  private val now = System.currentTimeMillis()

  private def at(secondsAgo: Int): Long = now - secondsAgo * 1000L

  private def adminApiEvent(id: String, secondsAgo: Int): JsObject = Json.obj(
    "@id"        -> id,
    "@timestamp" -> at(secondsAgo),
    "@type"      -> "AuditEvent",
    "@serviceId" -> "--",
    "@service"   -> "Otoroshi",
    "@env"       -> "prod",
    "audit"      -> "AdminApiEvent",
    "user"       -> JsNull,
    "apiKey"     -> Json.obj("clientId" -> "admin-api-apikey-id", "clientName" -> "admin"),
    "action"     -> "CREATE_ROUTE",
    "from"       -> "10.0.0.1",
    "message"    -> "User created a route",
    "metadata"   -> Json.obj("id" -> "route_1")
  )

  private def backOfficeEvent(id: String, secondsAgo: Int): JsObject = Json.obj(
    "@id"        -> id,
    "@timestamp" -> at(secondsAgo),
    "@type"      -> "AuditEvent",
    "@serviceId" -> "--",
    "@service"   -> "Otoroshi",
    "@env"       -> "prod",
    "audit"      -> "BackOfficeEvent",
    "userName"   -> "Jane",
    "userEmail"  -> "jane@otoroshi.io",
    "user"       -> Json.obj("email" -> "jane@otoroshi.io"),
    "action"     -> "ACCESS_ROUTE",
    "from"       -> "10.0.0.2",
    "message"    -> "User accessed a route"
  )

  private def alert(id: String, name: String, routeId: Option[String], secondsAgo: Int): JsObject = Json.obj(
    "@id"        -> id,
    "@timestamp" -> at(secondsAgo),
    "@type"      -> "AlertEvent",
    "@serviceId" -> routeId.getOrElse("--").asInstanceOf[String],
    "@service"   -> routeId.map(r => s"the route $r").getOrElse("Otoroshi").asInstanceOf[String],
    "@env"       -> "prod",
    "alert"      -> name
  )

  private val analyticsAlert = Json.obj(
    "@id"              -> "ua_1",
    "@type"            -> "AlertEvent",
    "alertSubcategory" -> "user-analytics",
    "alertId"          -> "alert_1"
  )

  private def healthCheck(id: String, routeId: String, health: String, duration: Long, secondsAgo: Int): JsObject =
    Json.obj(
      "@type"      -> "HealthCheckEvent",
      "@id"        -> id,
      "@timestamp" -> at(secondsAgo),
      "@service"   -> s"the route $routeId",
      "@serviceId" -> routeId,
      "@product"   -> "default",
      "url"        -> s"http://$routeId.backend/health",
      "duration"   -> duration,
      "status"     -> (if (health == "RED") 502 else 200),
      "logicCheck" -> true,
      "health"     -> health
    )

  private def insert(projection: AnalyticsProjection, events: Seq[JsValue]): Unit = {
    val rows: java.util.List[VertxTuple] = events.map(e => projection.toTuple(projection.strip(e))).asJava
    await(pool.preparedQuery(projection.insertSql(settings)).executeBatch(rows).scala.map(_ => ()))
  }

  private def lastHour = Filters(from = Instant.now().minusSeconds(3600), to = Instant.now().plusSeconds(60))

  private def run(query: AnalyticsQuery, filters: Filters = lastHour, params: JsObject = Json.obj()): JsValue =
    await(query.execute(filters, params, Bucketing.autoBucket(filters.from, filters.to), settings, pool)).data

  private def items(query: AnalyticsQuery, filters: Filters = lastHour): Seq[JsObject] =
    (run(query, filters) \ "items").as[Seq[JsObject]]

  "The routing of the events" should {

    "send the audit events and the alerts of otoroshi to their own projections, after the core ones" in {
      val projections = AnalyticsProjection.ordered(Seq.empty)
      AnalyticsProjection.routeOf(projections, adminApiEvent("a", 0)).value.id mustBe "otoroshi.audit-events"
      AnalyticsProjection.routeOf(projections, alert("b", "CircuitBreakerOpenedAlert", None, 0)).value.id mustBe "otoroshi.alerts"
      AnalyticsProjection.routeOf(projections, analyticsAlert).value.id mustBe "otoroshi.fired-alerts"
      AnalyticsProjection.routeOf(projections, healthCheck("h", "route_a", "GREEN", 10, 0)).value.id mustBe "otoroshi.health-checks"
    }

    "leave out the audit events of the runs of the jobs, and keep their errors" in {
      val projections = AnalyticsProjection.ordered(Seq.empty)
      Seq("JobRunEvent", "JobStartedEvent", "JobStoppedEvent").foreach { audit =>
        AnalyticsProjection.routeOf(projections, adminApiEvent("j", 0) ++ Json.obj("audit" -> audit)) mustBe None
      }
      AnalyticsProjection
        .routeOf(projections, adminApiEvent("e", 0) ++ Json.obj("audit" -> "JobErrorEvent"))
        .value
        .id mustBe "otoroshi.audit-events"
    }

    "leave to an extension the alerts it stores itself" in {
      object ExtensionAlerts extends AnalyticsProjection {
        override val id                                                  = "test.extension-alerts"
        override def accepts(event: JsValue): Boolean                    = (event \ "alert").asOpt[String].contains("ExtensionAlert")
        override def table(s: UserAnalyticsExporterSettings): String     = s.prefixedTable("extension_alerts")
        override def createTableSql(s: UserAnalyticsExporterSettings)    = ""
        override def insertSql(s: UserAnalyticsExporterSettings): String = ""
        override def toTuple(event: JsValue): VertxTuple                 = VertxTuple.tuple()
      }
      val projections = AnalyticsProjection.ordered(Seq(ExtensionAlerts))
      AnalyticsProjection.routeOf(projections, alert("c", "ExtensionAlert", None, 0)).value.id mustBe "test.extension-alerts"
      AnalyticsProjection.routeOf(projections, alert("d", "OtherAlert", None, 0)).value.id mustBe "otoroshi.alerts"
    }
  }

  "The audit log" should {

    "store the audit events and list them, newest first" taggedAs Docker in {
      await(AnalyticsSchema.migrate(pool, settings, AnalyticsProjection.ordered(Seq.empty)))
      insert(AuditEventProjection, Seq(adminApiEvent("au_1", 30), backOfficeEvent("au_2", 20), adminApiEvent("au_3", 10)))

      val list = items(OtoroshiEventsQueries.AuditEventsList)
      list.map(i => (i \ "key").as[String]) mustBe Seq("au_3", "au_2", "au_1")
      val last = list.head
      (last \ "audit").as[String] mustBe "AdminApiEvent"
      (last \ "action").as[String] mustBe "CREATE_ROUTE"
      (last \ "message").as[String] mustBe "User created a route"
      (last \ "apikey").as[String] mustBe "admin-api-apikey-id"
      (last \ "from").as[String] mustBe "10.0.0.1"
      (last \ "_raw" \ "metadata" \ "id").as[String] mustBe "route_1"
      (list(1) \ "user").as[String] mustBe "jane@otoroshi.io"
    }

    "count them over time and rank their types and users" taggedAs Docker in {
      (run(OtoroshiEventsQueries.AuditEventsTs) \ "points").as[Seq[JsObject]].map(p => (p \ "value").as[Long]).sum mustBe 3
      items(OtoroshiEventsQueries.AuditEventsByType).map(i => ((i \ "key").as[String], (i \ "value").as[Long])) mustBe
      Seq("AdminApiEvent" -> 2L, "BackOfficeEvent" -> 1L)
      items(OtoroshiEventsQueries.AuditEventsByUser).map(i => (i \ "key").as[String]) mustBe Seq("jane@otoroshi.io")
    }
  }

  "The alert log" should {

    "store the alerts of otoroshi and list them, newest first" taggedAs Docker in {
      insert(
        AlertEventProjection,
        Seq(
          alert("al_1", "CircuitBreakerOpenedAlert", Some("route_a"), 30),
          alert("al_2", "CircuitBreakerClosedAlert", Some("route_a"), 20),
          alert("al_3", "ApiKeySecretHasRotated", None, 10)
        )
      )
      val list = items(OtoroshiEventsQueries.AlertEventsList)
      list.map(i => (i \ "key").as[String]) mustBe Seq("al_3", "al_2", "al_1")
      (list.head \ "alert").as[String] mustBe "ApiKeySecretHasRotated"
      (list.head \ "route").asOpt[String] mustBe None
      (list(1) \ "route").as[String] mustBe "the route route_a"
    }

    "rank their types and routes, and filter them on a route" taggedAs Docker in {
      items(OtoroshiEventsQueries.AlertEventsByType).map(i => (i \ "value").as[Long]).sum mustBe 3
      items(OtoroshiEventsQueries.AlertEventsByRoute).map(i => ((i \ "key").as[String], (i \ "value").as[Long])) mustBe
      Seq("route_a" -> 2L)
      items(OtoroshiEventsQueries.AlertEventsList, lastHour.copy(routeId = Some("route_a")))
        .map(i => (i \ "key").as[String]) mustBe Seq("al_2", "al_1")
    }
  }

  "The health of the routes" should {

    "count a check as up when it is GREEN or YELLOW, or without health when it got no error and a status under 500" in {
      Seq("GREEN" -> true, "YELLOW" -> true, "RED" -> false, "BLACK" -> false).foreach { case (h, up) =>
        HealthCheckProjection.up(healthCheck("h", "route_a", h, 10, 0)) mustBe up
      }
      val withoutHealth = healthCheck("h", "route_a", "GREEN", 10, 0) - "health"
      HealthCheckProjection.up(withoutHealth) mustBe true
      HealthCheckProjection.up(withoutHealth ++ Json.obj("status" -> 503)) mustBe false
      HealthCheckProjection.up(withoutHealth ++ Json.obj("error" -> "timeout")) mustBe false
    }

    "store the health checks and give the uptime, overall and by route, the least available first" taggedAs Docker in {
      insert(
        HealthCheckProjection,
        Seq(
          healthCheck("h_1", "route_a", "GREEN", 10, 50),
          healthCheck("h_2", "route_a", "GREEN", 20, 40),
          healthCheck("h_3", "route_a", "RED", 30, 30),
          healthCheck("h_4", "route_a", "YELLOW", 40, 20),
          healthCheck("h_5", "route_b", "GREEN", 10, 15),
          healthCheck("h_6", "route_b", "BLACK", 50, 10)
        )
      )
      (run(OtoroshiEventsQueries.HealthUptime) \ "value").as[Double] mustBe (4.0 / 6.0 +- 0.0001)
      (run(OtoroshiEventsQueries.HealthUptime, lastHour.copy(routeId = Some("route_a"))) \ "value").as[Double] mustBe 0.75

      val routes = items(OtoroshiEventsQueries.HealthUptimeByRoute)
      routes.map(r => (r \ "key").as[String]) mustBe Seq("route_b", "route_a")
      (routes.head \ "uptime").as[String] mustBe "50.00 %"
      (routes.head \ "checks").as[Long] mustBe 2
      (routes.head \ "last_health").as[String] mustBe "BLACK"
      (routes(1) \ "route").as[String] mustBe "the route route_a"
      (routes(1) \ "avg_ms").as[Long] mustBe 25
    }

    "count the checks by health over time, and list the last ones of a route" taggedAs Docker in {
      val series = (run(OtoroshiEventsQueries.HealthByStatusTs) \ "series").as[Seq[JsObject]].map { s =>
        (s \ "name").as[String] -> (s \ "points").as[Seq[JsObject]].map(p => (p \ "value").as[Long]).sum
      }
      series mustBe Seq("GREEN" -> 3L, "YELLOW" -> 1L, "RED" -> 1L, "BLACK" -> 1L)
      val checks = items(OtoroshiEventsQueries.HealthChecksList, lastHour.copy(routeId = Some("route_b")))
      checks.map(c => (c \ "key").as[String]) mustBe Seq("h_6", "h_5")
      (checks.head \ "health").as[String] mustBe "BLACK"
      (checks.head \ "duration_ms").as[String] mustBe "50"
    }
  }
}
