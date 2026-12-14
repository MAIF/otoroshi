package otoroshi.next.analytics.queries

import io.vertx.sqlclient.Pool
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.{AnalyticsProjection, OtoroshiEventsProjections, UserAnalyticsExporterSettings}
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}

/**
 * The queries of the audit log, of the alert log and of the health of the routes, on the tables of
 * [[OtoroshiEventsProjections]]: the last events, their count over time, the tops of their kinds, the uptime.
 */
object OtoroshiEventsQueries {

  def all: Seq[AnalyticsQuery] = Seq(
    AuditEventsList,
    AuditEventsTs,
    AuditEventsByType,
    AuditEventsByUser,
    AlertEventsList,
    AlertEventsTs,
    AlertEventsByType,
    AlertEventsByRoute,
    HealthUptime,
    HealthUptimeTs,
    HealthByStatusTs,
    HealthResponseTimeTs,
    HealthUptimeByRoute,
    HealthChecksList
  )

  private val LimitParam = QueryParam("limit", "int", JsNumber(100), "Maximum number of events returned (1000 at most)")
  private val TopNParam  = QueryParam("top_n", "int", JsNumber(10), "Maximum number of items returned")

  // the last events, newest first. Each row carries the stored event in `_raw`, which the table does not show as a
  // column, so that a click on a row shows it whole
  private def list(projection: AnalyticsProjection, columns: Seq[(String, String)])(
      f: Filters,
      p: JsObject,
      s: UserAnalyticsExporterSettings,
      pool: Pool
  )(using ec: ExecutionContext): Future[QueryResult] = {
    val limit         = (p \ "limit").asOpt[Int].getOrElse(100).max(1).min(1000)
    val (where, vals) = FilterSql.whereClause(f)
    val selected      = columns.map(_._2).mkString(", ")
    val sql           =
      s"""SELECT id, ts, $selected, raw::text
         |FROM ${projection.table(s)}$where
         |ORDER BY ts DESC
         |LIMIT $limit""".stripMargin
    QueryHelpers.runSelect(pool, sql, vals).map { rows =>
      val items = rows.map { r =>
        val fields = columns.zipWithIndex.map { case ((label, _), i) =>
          label -> QueryHelpers.optString(r, 2 + i).map(JsString.apply).getOrElse(JsNull).as[JsValue]
        }
        val raw    = QueryHelpers
          .optString(r, 2 + columns.size)
          .flatMap(raw => scala.util.Try(Json.parse(raw)).toOption)
          .getOrElse(JsNull)
        Json.obj(
          "key"  -> QueryHelpers.optString(r, 0).map(JsString.apply).getOrElse(JsNull).as[JsValue],
          "time" -> Option(r.getOffsetDateTime(1)).map(_.toString).map(JsString.apply).getOrElse(JsNull).as[JsValue]
        ) ++ JsObject(fields) ++ Json.obj("_raw" -> raw)
      }
      QueryResult(AnalyticsShape.Table, Json.obj("items" -> JsArray(items)), JsArray())
    }
  }

  // the number of events per bucket
  private def count(projection: AnalyticsProjection)(
      f: Filters,
      bucket: Bucket,
      s: UserAnalyticsExporterSettings,
      pool: Pool
  )(using ec: ExecutionContext): Future[QueryResult] = {
    val (where, vals) = FilterSql.whereClause(f)
    val sql           = TimeseriesQueries.buildSeriesQuery("COUNT(*) AS value", bucket, where, projection.table(s))
    QueryHelpers.runSelect(pool, sql, vals).map { rows =>
      val points = rows.map { r =>
        Json.obj("ts" -> QueryHelpers.jsTs(r.getOffsetDateTime(0)), "value" -> QueryHelpers.safeLong(r, 2))
      }
      QueryResult(
        AnalyticsShape.Timeseries,
        Json.obj("bucket" -> bucket.name, "points" -> JsArray(points)),
        JsArray(points)
      )
    }
  }

  // the values of a column with the most events
  private def top(projection: AnalyticsProjection, column: String)(
      f: Filters,
      p: JsObject,
      s: UserAnalyticsExporterSettings,
      pool: Pool
  )(using ec: ExecutionContext): Future[QueryResult] = {
    val topN          = (p \ "top_n").asOpt[Int].getOrElse(10).max(1).min(1000)
    val (where, vals) = FilterSql.whereClause(f)
    val whereFull     = (if (where.isEmpty) " WHERE " else where + " AND ") + s"$column IS NOT NULL"
    val sql           =
      s"""SELECT $column AS key, COUNT(*) AS value
         |FROM ${projection.table(s)}$whereFull
         |GROUP BY $column
         |ORDER BY value DESC
         |LIMIT $topN""".stripMargin
    QueryHelpers.runSelect(pool, sql, vals).map { rows =>
      val items = rows.map { r =>
        val key = QueryHelpers.optString(r, 0).getOrElse("(unknown)")
        Json.obj("key" -> key, "label" -> key, "value" -> QueryHelpers.safeLong(r, 1))
      }
      QueryResult(AnalyticsShape.TopN, Json.obj("items" -> JsArray(items)), JsArray(items))
    }
  }

  abstract class EventsList(projection: AnalyticsProjection, columns: Seq[(String, String)]) extends AnalyticsQuery {
    val shape                            = AnalyticsShape.Table
    val defaultWidget                    = "table"
    override val params: Seq[QueryParam] = Seq(LimitParam)
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult]               = list(projection, columns)(f, p, s, pool)
  }

  abstract class EventsCount(projection: AnalyticsProjection) extends AnalyticsQuery {
    val shape                    = AnalyticsShape.Timeseries
    val defaultWidget            = "line"
    override val supportsCompare = true
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult]       = count(projection)(f, b, s, pool)
  }

  abstract class EventsTop(projection: AnalyticsProjection, column: String) extends AnalyticsQuery {
    val shape                            = AnalyticsShape.TopN
    val defaultWidget                    = "bar"
    override val params: Seq[QueryParam] = Seq(TopNParam)
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult]               = top(projection, column)(f, p, s, pool)
  }

  private val audit = OtoroshiEventsProjections.AuditEventProjection
  private val alert = OtoroshiEventsProjections.AlertEventProjection

  object AuditEventsList
      extends EventsList(
        audit,
        Seq(
          "audit"   -> "audit",
          "action"  -> "action",
          "message" -> "message",
          "user"    -> "user_email",
          "apikey"  -> "apikey_id",
          "from"    -> "from_ip"
        )
      ) {
    val id          = "audit_events_list"
    val name        = "Audit events"
    val description = "The last audit events, newest first. A click on one shows it whole."
  }

  object AuditEventsTs extends EventsCount(audit) {
    val id          = "audit_events_ts"
    val name        = "Audit events over time"
    val description = "Number of audit events per bucket."
  }

  object AuditEventsByType extends EventsTop(audit, "audit") {
    val id          = "audit_events_by_type"
    val name        = "Top audit event types"
    val description = "Top N kinds of audit events (AdminApiEvent, BackOfficeEvent...)."
  }

  object AuditEventsByUser extends EventsTop(audit, "user_email") {
    val id          = "audit_events_by_user"
    val name        = "Top audited users"
    val description = "Top N users by audit event count."
  }

  object AlertEventsList
      extends EventsList(
        alert,
        Seq(
          "alert"   -> "alert",
          "message" -> "message",
          "route"   -> "route_name",
          "apikey"  -> "apikey_id",
          "user"    -> "user_email"
        )
      ) {
    val id          = "alert_events_list"
    val name        = "Alerts"
    val description = "The last alerts of otoroshi, newest first. A click on one shows it whole."
  }

  object AlertEventsTs extends EventsCount(alert) {
    val id          = "alert_events_ts"
    val name        = "Alerts over time"
    val description = "Number of alerts per bucket."
  }

  object AlertEventsByType extends EventsTop(alert, "alert") {
    val id          = "alert_events_by_type"
    val name        = "Top alert types"
    val description = "Top N kinds of alerts."
  }

  object AlertEventsByRoute extends EventsTop(alert, "route_id") {
    val id          = "alert_events_by_route"
    val name        = "Top routes by alerts"
    val description = "Top N routes by alert count."
  }

  private val health = OtoroshiEventsProjections.HealthCheckProjection

  // the share of the checks that were up, from 0 to 1
  private val UptimeSql = "COUNT(*) FILTER (WHERE up)::float / NULLIF(COUNT(*), 0)"

  object HealthUptime extends AnalyticsQuery {
    val id            = "health_uptime"
    val name          = "Uptime"
    val description   = "Share of the health checks that were up (GREEN or YELLOW)."
    val shape         = AnalyticsShape.Scalar
    val defaultWidget = "metric"
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult] = {
      val (where, vals) = FilterSql.whereClause(f)
      val sql           = s"SELECT $UptimeSql AS value FROM ${health.table(s)}$where"
      QueryHelpers.runSelect(pool, sql, vals).map { rows =>
        val value = rows.headOption.flatMap(r => Option(r.getValue(0))).map(_ => QueryHelpers.safeDouble(rows.head, 0))
        val js    = value.map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull)
        QueryResult(AnalyticsShape.Scalar, Json.obj("value" -> js, "label" -> "uptime"), JsArray(Seq(Json.obj("value" -> js))))
      }
    }
  }

  // one series per bucket of the health checks
  private def healthSeries(aggs: Seq[(String, String)])(
      f: Filters,
      bucket: Bucket,
      s: UserAnalyticsExporterSettings,
      pool: Pool,
      asDouble: Boolean
  )(using ec: ExecutionContext): Future[QueryResult] = {
    val (where, vals) = FilterSql.whereClause(f)
    val agg           = aggs.zipWithIndex.map { case ((_, expr), i) => s"$expr AS v$i" }.mkString(",\n")
    val sql           = TimeseriesQueries.buildSeriesQuery(agg, bucket, where, health.table(s))
    QueryHelpers.runSelect(pool, sql, vals).map { rows =>
      // a count is 0 in a bucket without checks, an uptime or a response time is not known there
      def value(r: io.vertx.sqlclient.Row, i: Int): JsValue =
        if (!asDouble) JsNumber(QueryHelpers.safeLong(r, 2 + i))
        else if (r.getValue(2 + i) == null) JsNull
        else JsNumber(BigDecimal(QueryHelpers.safeDouble(r, 2 + i)))
      if (aggs.size == 1) {
        val points = rows.map(r => Json.obj("ts" -> QueryHelpers.jsTs(r.getOffsetDateTime(0)), "value" -> value(r, 0)))
        QueryResult(
          AnalyticsShape.Timeseries,
          Json.obj("bucket" -> bucket.name, "points" -> JsArray(points)),
          JsArray(points)
        )
      } else {
        val series = aggs.zipWithIndex.map { case ((name, _), i) =>
          Json.obj(
            "name"   -> name,
            "points" -> JsArray(rows.map(r => Json.obj("ts" -> QueryHelpers.jsTs(r.getOffsetDateTime(0)), "value" -> value(r, i))))
          )
        }
        QueryResult(AnalyticsShape.Timeseries, Json.obj("bucket" -> bucket.name, "series" -> JsArray(series)), JsArray())
      }
    }
  }

  object HealthUptimeTs extends AnalyticsQuery {
    val id            = "health_uptime_ts"
    val name          = "Uptime over time"
    val description   = "Share of the health checks that were up, per bucket."
    val shape         = AnalyticsShape.Timeseries
    val defaultWidget = "line"
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult] = healthSeries(Seq("uptime" -> UptimeSql))(f, b, s, pool, asDouble = true)
  }

  object HealthByStatusTs extends AnalyticsQuery {
    val id            = "health_by_status_ts"
    val name          = "Health over time"
    val description   = "GREEN / YELLOW / RED / BLACK health checks per bucket."
    val shape         = AnalyticsShape.Timeseries
    val defaultWidget = "area"
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult] = healthSeries(
      Seq("GREEN", "YELLOW", "RED", "BLACK").map(h => h -> s"COUNT(*) FILTER (WHERE health = '$h')")
    )(f, b, s, pool, asDouble = false)
  }

  object HealthResponseTimeTs extends AnalyticsQuery {
    val id            = "health_response_time_ts"
    val name          = "Health check response time"
    val description   = "Average response time of the health checks per bucket."
    val shape         = AnalyticsShape.Timeseries
    val defaultWidget = "line"
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult] =
      healthSeries(Seq("response time" -> "AVG(duration_ms)::float"))(f, b, s, pool, asDouble = true)
  }

  /** the uptime of each route, the least available first: what the status page shows */
  object HealthUptimeByRoute extends AnalyticsQuery {
    val id                               = "health_uptime_by_route"
    val name                             = "Uptime by route"
    val description                      =
      "The uptime, the number of checks, the average response time and the last health of each route, the least available first."
    val shape                            = AnalyticsShape.Table
    val defaultWidget                    = "table"
    override val params: Seq[QueryParam] = Seq(TopNParam)
    def execute(f: Filters, p: JsObject, b: Bucket, s: UserAnalyticsExporterSettings, pool: Pool)(using
        ec: ExecutionContext,
        env: Env
    ): Future[QueryResult] = {
      val topN          = (p \ "top_n").asOpt[Int].getOrElse(100).max(1).min(1000)
      val (where, vals) = FilterSql.whereClause(f)
      val whereFull     = (if (where.isEmpty) " WHERE " else where + " AND ") + "route_id IS NOT NULL"
      val sql           =
        s"""SELECT route_id, MAX(route_name), $UptimeSql AS uptime, COUNT(*), AVG(duration_ms)::float,
           |       (ARRAY_AGG(health ORDER BY ts DESC))[1], MAX(ts)
           |FROM ${health.table(s)}$whereFull
           |GROUP BY route_id
           |ORDER BY uptime ASC, route_id
           |LIMIT $topN""".stripMargin
      QueryHelpers.runSelect(pool, sql, vals).map { rows =>
        val items = rows.map { r =>
          Json.obj(
            "key"         -> QueryHelpers.optString(r, 0).getOrElse("(unknown)").asInstanceOf[String],
            "route"       -> QueryHelpers.optString(r, 1).orElse(QueryHelpers.optString(r, 0)).getOrElse("(unknown)").asInstanceOf[String],
            "uptime"      -> s"${BigDecimal(QueryHelpers.safeDouble(r, 2) * 100).setScale(2, BigDecimal.RoundingMode.HALF_UP)} %",
            "checks"      -> QueryHelpers.safeLong(r, 3),
            "avg_ms"      -> Math.round(QueryHelpers.safeDouble(r, 4)),
            "last_health" -> QueryHelpers.optString(r, 5).map(JsString.apply).getOrElse(JsNull).as[JsValue],
            "last_check"  -> Option(r.getOffsetDateTime(6)).map(_.toString).map(JsString.apply).getOrElse(JsNull).as[JsValue]
          )
        }
        QueryResult(AnalyticsShape.Table, Json.obj("items" -> JsArray(items)), JsArray())
      }
    }
  }

  object HealthChecksList
      extends EventsList(
        health,
        Seq(
          "route"       -> "route_name",
          "url"         -> "url",
          "health"      -> "health",
          "status"      -> "status::text",
          "duration_ms" -> "duration_ms::text",
          "error"       -> "error"
        )
      ) {
    val id          = "health_checks_list"
    val name        = "Health checks"
    val description = "The last health checks, newest first. A click on one shows it whole."
  }
}
