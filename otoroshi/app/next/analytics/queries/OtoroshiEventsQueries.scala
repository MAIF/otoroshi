package otoroshi.next.analytics.queries

import io.vertx.sqlclient.Pool
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.{AnalyticsProjection, OtoroshiEventsProjections, UserAnalyticsExporterSettings}
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}

/**
 * The queries of the audit log and of the alert log, on the tables of [[OtoroshiEventsProjections]]: the last events,
 * their count over time, and the tops of their kinds.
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
    AlertEventsByRoute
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
}
