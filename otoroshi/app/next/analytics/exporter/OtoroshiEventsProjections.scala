package otoroshi.next.analytics.exporter

import io.vertx.sqlclient.{Tuple => VertxTuple}
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

/**
 * The audit events, the alerts and the health checks of otoroshi, stored by the user analytics exporter so that the
 * audit log, the alert log and the health of the routes can be read, filtered and charted like the gateway events.
 *
 * They are routed after the projections of the extensions ([[AnalyticsProjection.installed]]): an extension that
 * already stores some of these events in a table of its own keeps them. Like any projection, an exporter can leave them
 * out (`excluded_projections`).
 *
 * Their tables open with the common columns, so the filters, the queries and the dashboards work on them. These events
 * carry no tenant: they land in the `default` tenant.
 */
object OtoroshiEventsProjections {

  /** the projections, in routing order */
  val all: Seq[AnalyticsProjection] = Seq(AuditEventProjection, AlertEventProjection, HealthCheckProjection)

  private def ts(event: JsValue): java.time.OffsetDateTime =
    event
      .select("@timestamp")
      .asOpt[Long]
      .map(ms => java.time.Instant.ofEpochMilli(ms).atOffset(java.time.ZoneOffset.UTC))
      .getOrElse(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC))

  // the route of an event, when it is about one: the events about otoroshi itself say `--` or `Otoroshi`
  private def routeId(event: JsValue): Option[String] =
    event.select("@serviceId").asOptString.map(_.trim).filterNot(id => id.isEmpty || id == "--")

  private def routeName(event: JsValue): Option[String] =
    routeId(event).flatMap(_ => event.select("@service").asOptString).filterNot(_ == "Otoroshi")

  private def apikeyId(event: JsValue): Option[String] =
    event
      .select("apiKey")
      .select("clientId")
      .asOptString
      .orElse(event.select("apikey").select("clientId").asOptString)
      .orElse(event.select("apikey").asOptString)

  private def userEmail(event: JsValue): Option[String] =
    event
      .select("userEmail")
      .asOptString
      .orElse(event.select("user").select("email").asOptString)
      .orElse(event.select("user").select("name").asOptString)
      .orElse(event.select("user").asOptString.filterNot(_ == "--"))

  private def fromIp(event: JsValue): Option[String] = event.select("from").asOptString.filterNot(_ == "--")

  // the common columns, in the order of `AnalyticsProjection.commonColumns`
  private def common(event: JsValue): Seq[AnyRef] = Seq(
    event.select("@id").asOptString.getOrElse(IdGenerator.uuid),
    ts(event),
    event.select("@env").asOptString.orNull,
    "default",
    Array.empty[String],
    routeId(event).orNull,
    routeName(event).orNull,
    null,
    Array.empty[String],
    apikeyId(event).orNull,
    userEmail(event).orNull,
    fromIp(event).orNull
  )

  private val commonInsertColumns =
    "id, ts, env, tenant, teams, route_id, route_name, api_id, group_ids, apikey_id, user_email, from_ip"

  /**
   * The audit events of the runs of the jobs: every job emits them at each of its runs, and they never went to the
   * audit log. The errors of the jobs are kept
   */
  val jobRunsAudits: Set[String] = Set("JobRunEvent", "JobStartedEvent", "JobStoppedEvent")

  /** the events of the audit log: the admin api calls, the actions in the backoffice, the logins... */
  object AuditEventProjection extends AnalyticsProjection {
    override val id                                                  = "otoroshi.audit-events"
    override val name                                                = "Audit events"
    override val description                                         =
      "What the admins did: admin api calls, backoffice actions, logins. Feeds the audit log dashboard."
    override def accepts(event: JsValue): Boolean                    =
      event.select("@type").asOptString.contains("AuditEvent") &&
      !event.select("audit").asOptString.exists(jobRunsAudits.contains)
    override def table(s: UserAnalyticsExporterSettings): String     = s.prefixedTable("audit_events")
    override def createTableSql(s: UserAnalyticsExporterSettings)    =
      s"""
         |CREATE TABLE IF NOT EXISTS ${table(s)} (
         |${AnalyticsProjection.commonColumns}
         |  audit           TEXT,
         |  action          TEXT,
         |  message         TEXT,
         |  raw             JSONB       NOT NULL DEFAULT '{}'::jsonb
         |);
         |""".stripMargin
    override def indexStatements(s: UserAnalyticsExporterSettings)   = {
      val prefix = s"${s.tablePrefix}_au"
      AnalyticsProjection.commonIndexes(table(s), prefix) :+
      s"CREATE INDEX IF NOT EXISTS idx_${prefix}_audit_ts ON ${table(s)} (audit, ts DESC);"
    }
    override def insertSql(s: UserAnalyticsExporterSettings): String =
      s"""INSERT INTO ${table(s)} ($commonInsertColumns, audit, action, message, raw)
         |VALUES ($$1, $$2, $$3, $$4, $$5, $$6, $$7, $$8, $$9, $$10, $$11, $$12, $$13, $$14, $$15, $$16::jsonb)
         |ON CONFLICT (id) DO NOTHING;""".stripMargin
    override def toTuple(event: JsValue): VertxTuple                 =
      VertxTuple.from(
        (common(event) ++ Seq(
          event.select("audit").asOptString.orNull,
          event.select("action").asOptString.orNull,
          event.select("message").asOptString.orNull,
          // a json object, not its text: vert.x would store a string bound to a jsonb parameter as a json string
          new io.vertx.core.json.JsonObject(Json.stringify(event))
        )).toArray
      )
  }

  /**
   * The alerts of otoroshi: rotated api key secrets, circuit breakers, discarded sessions... The alerts of the user
   * analytics alert rules go to their own alert log ([[FiredAlertProjection]])
   */
  object AlertEventProjection extends AnalyticsProjection {
    override val id                                                  = "otoroshi.alerts"
    override val name                                                = "Alerts"
    override val description                                         =
      "The alerts raised by otoroshi: api key secrets rotation, circuit breakers, discarded sessions... Feeds the alert log dashboard."
    override def accepts(event: JsValue): Boolean                    =
      event.select("@type").asOptString.contains("AlertEvent") &&
      !event.select("alertSubcategory").asOptString.contains("user-analytics")
    override def table(s: UserAnalyticsExporterSettings): String     = s.prefixedTable("alert_events")
    override def createTableSql(s: UserAnalyticsExporterSettings)    =
      s"""
         |CREATE TABLE IF NOT EXISTS ${table(s)} (
         |${AnalyticsProjection.commonColumns}
         |  alert           TEXT,
         |  message         TEXT,
         |  raw             JSONB       NOT NULL DEFAULT '{}'::jsonb
         |);
         |""".stripMargin
    override def indexStatements(s: UserAnalyticsExporterSettings)   = {
      val prefix = s"${s.tablePrefix}_al"
      AnalyticsProjection.commonIndexes(table(s), prefix) :+
      s"CREATE INDEX IF NOT EXISTS idx_${prefix}_alert_ts ON ${table(s)} (alert, ts DESC);"
    }
    override def insertSql(s: UserAnalyticsExporterSettings): String =
      s"""INSERT INTO ${table(s)} ($commonInsertColumns, alert, message, raw)
         |VALUES ($$1, $$2, $$3, $$4, $$5, $$6, $$7, $$8, $$9, $$10, $$11, $$12, $$13, $$14, $$15::jsonb)
         |ON CONFLICT (id) DO NOTHING;""".stripMargin
    override def toTuple(event: JsValue): VertxTuple                 =
      VertxTuple.from(
        (common(event) ++ Seq(
          event.select("alert").asOptString.orNull,
          event.select("message").asOptString.orNull,
          // a json object, not its text: vert.x would store a string bound to a jsonb parameter as a json string
          new io.vertx.core.json.JsonObject(Json.stringify(event))
        )).toArray
      )
  }

  /**
   * The health checks of the routes: what the status page and the health of a route read from elasticsearch. A check is
   * up when its health is `GREEN` or `YELLOW` (`RED`: the backend answered an error, `BLACK`: the check failed), or,
   * without health, when it got no error and a status under 500
   */
  object HealthCheckProjection extends AnalyticsProjection {
    override val id                                                  = "otoroshi.health-checks"
    override val name                                                = "Health checks"
    override val description                                         =
      "The health checks of the routes. Feeds the health dashboard, the status of the routes."
    override def accepts(event: JsValue): Boolean                    =
      event.select("@type").asOptString.contains("HealthCheckEvent")
    override def table(s: UserAnalyticsExporterSettings): String     = s.prefixedTable("health_checks")
    override def createTableSql(s: UserAnalyticsExporterSettings)    =
      s"""
         |CREATE TABLE IF NOT EXISTS ${table(s)} (
         |${AnalyticsProjection.commonColumns}
         |  url             TEXT,
         |  health          TEXT,
         |  status          SMALLINT,
         |  duration_ms     INTEGER,
         |  up              BOOLEAN     NOT NULL DEFAULT false,
         |  error           TEXT,
         |  raw             JSONB       NOT NULL DEFAULT '{}'::jsonb
         |);
         |""".stripMargin
    override def indexStatements(s: UserAnalyticsExporterSettings)   =
      AnalyticsProjection.commonIndexes(table(s), s"${s.tablePrefix}_hc")
    override def insertSql(s: UserAnalyticsExporterSettings): String =
      s"""INSERT INTO ${table(s)} ($commonInsertColumns, url, health, status, duration_ms, up, error, raw)
         |VALUES ($$1, $$2, $$3, $$4, $$5, $$6, $$7, $$8, $$9, $$10, $$11, $$12, $$13, $$14, $$15, $$16, $$17, $$18, $$19::jsonb)
         |ON CONFLICT (id) DO NOTHING;""".stripMargin

    def up(event: JsValue): Boolean = event.select("health").asOptString match {
      case Some(health) => health == "GREEN" || health == "YELLOW"
      case None         =>
        event.select("error").asOptString.isEmpty && event.select("status").asOpt[Int].exists(_ < 500)
    }

    override def toTuple(event: JsValue): VertxTuple =
      VertxTuple.from(
        (common(event) ++ Seq(
          event.select("url").asOptString.orNull,
          event.select("health").asOptString.orNull,
          event.select("status").asOpt[Int].map(s => java.lang.Short.valueOf(s.toShort)).orNull,
          event.select("duration").asOpt[Long].map(d => java.lang.Integer.valueOf(d.toInt)).orNull,
          java.lang.Boolean.valueOf(up(event)),
          event.select("error").asOptString.orNull,
          new io.vertx.core.json.JsonObject(Json.stringify(event))
        )).toArray
      )
  }
}
