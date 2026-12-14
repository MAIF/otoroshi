package otoroshi.next.analytics.defaults

import otoroshi.env.Env
import otoroshi.models.EntityLocation
import otoroshi.next.analytics.models.{UserDashboard, Widget}
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import scala.concurrent.{ExecutionContext, Future}

/**
 * Default user-analytics dashboards installed on first activation of a
 * user-analytics exporter. Each default carries a stable
 * `otoroshi-default-id` in its metadata so that:
 *   - subsequent boots don't recreate dashboards already present (seedIfMissing)
 *   - the "Restore default dashboards" button only recreates the missing ones
 *     without overwriting user customisations.
 */
object DefaultDashboards {

  private val logger = Logger("otoroshi-user-analytics-defaults")

  val DefaultIdMetaKey: String      = "otoroshi-default-id"
  val DefaultVersionMetaKey: String = "otoroshi-default-version"
  val DefaultVersion: String        = "1"

  // ---------------------------------------------------------------------------
  // Widgets builders
  // ---------------------------------------------------------------------------

  private def w(
      id: String,
      title: String,
      query: String,
      `type`: String,
      width: Int,
      height: Int,
      params: JsObject = Json.obj(),
      options: JsObject = Json.obj()
  ): Widget = Widget(id, title, query, params, `type`, width, height, options)

  // ---------------------------------------------------------------------------
  // Default dashboards definitions
  // ---------------------------------------------------------------------------

  private case class Spec(
      defaultId: String,
      name: String,
      description: String,
      widgets: Seq[Widget]
  )

  private val specs: Seq[Spec] = Seq(
    Spec(
      "analytics-default-overview",
      "Global Overview",
      "Default global traffic dashboard",
      Seq(
        w(
          "requests-total",
          "Total requests",
          "requests_total",
          "metric",
          1,
          1,
          options = Json.obj("format" -> "count")
        ),
        w("errors-total", "Total errors", "errors_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("rps", "Requests per second", "requests_per_second", "line", 4, 2, options = Json.obj("format" -> "rps")),
        w(
          "avg-duration",
          "Average response time",
          "duration_avg_ts",
          "line",
          2,
          2,
          options = Json.obj("format" -> "ms")
        ),
        w("status-pie", "Status code distribution", "requests_by_status", "pie", 2, 2),
        w(
          "status-classes",
          "Status classes over time",
          "requests_by_status_class_ts",
          "area",
          4,
          2,
          options = Json.obj("stacked" -> true)
        )
      )
    ),
    Spec(
      "analytics-default-performance",
      "Performance",
      "Latency, overhead and response time distribution",
      Seq(
        w(
          "latency-p",
          "Latency percentiles",
          "duration_percentiles_ts",
          "line",
          4,
          2,
          options = Json.obj("format" -> "ms")
        ),
        w("avg-overhead", "Average overhead", "overhead_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w(
          "avg-duration",
          "Average response time",
          "duration_avg_ts",
          "line",
          2,
          2,
          options = Json.obj("format" -> "ms")
        ),
        w("heatmap", "Latency × time heatmap", "response_time_heatmap", "heatmap", 4, 3)
      )
    ),
    Spec(
      "analytics-default-errors",
      "Errors",
      "Error rate, top error routes, status classes",
      Seq(
        w("err-rate", "Error rate over time", "error_rate_ts", "line", 4, 2, options = Json.obj("format" -> "percent")),
        w("err-total", "Total errors", "errors_total", "metric", 1, 1),
        w("top-err-routes", "Top error routes", "top_error_routes", "bar", 3, 2, params = Json.obj("top_n" -> 10)),
        w(
          "status-classes",
          "Status classes over time",
          "requests_by_status_class_ts",
          "area",
          4,
          2,
          options = Json.obj("stacked" -> true)
        )
      )
    ),
    Spec(
      "analytics-default-apis-routes",
      "APIs & Routes",
      "Top routes, top APIs, traffic per API and domain",
      Seq(
        w("top-routes", "Top routes", "requests_by_route", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-apis", "Top APIs", "requests_by_api", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-domains", "Top domains", "requests_by_domain", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w(
          "traffic-io",
          "Data in / out over time",
          "traffic_in_out_ts",
          "area",
          2,
          2,
          options = Json.obj("format" -> "bytes")
        )
      )
    ),
    Spec(
      "analytics-default-consumers",
      "Consumers",
      "API key usage, users, geo and HTTP methods",
      Seq(
        w("top-apikeys", "Top API keys", "requests_by_apikey", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-users", "Top users", "requests_by_user", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-countries", "Top countries", "requests_by_country", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("methods-pie", "Requests by method", "requests_by_method", "pie", 2, 2)
      )
    ),
    // the dashboards the backoffice shows instead of the pages that read elasticsearch, when there is no elasticsearch to
    // read from: each one is opened with the filter of the route, api key or group of the page
    Spec(
      "analytics-default-route",
      "Route analytics",
      "The traffic of the route of the route filter",
      Seq(
        w("requests-total", "Total requests", "requests_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("errors-total", "Total errors", "errors_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("rps", "Requests per second", "requests_per_second", "line", 4, 2, options = Json.obj("format" -> "rps")),
        w("avg-duration", "Average response time", "duration_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w("avg-overhead", "Average overhead", "overhead_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w("latency-p", "Latency percentiles", "duration_percentiles_ts", "line", 4, 2, options = Json.obj("format" -> "ms")),
        w("status-pie", "Status code distribution", "requests_by_status", "pie", 2, 2),
        w(
          "status-classes",
          "Status classes over time",
          "requests_by_status_class_ts",
          "area",
          2,
          2,
          options = Json.obj("stacked" -> true)
        ),
        w("top-apikeys", "Top API keys", "requests_by_apikey", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-users", "Top users", "requests_by_user", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("traffic-io", "Data in / out over time", "traffic_in_out_ts", "area", 4, 2, options = Json.obj("format" -> "bytes"))
      )
    ),
    Spec(
      "analytics-default-apikey",
      "API key analytics",
      "The traffic of the API key of the API key filter",
      Seq(
        w("requests-total", "Total requests", "requests_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("errors-total", "Total errors", "errors_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("rps", "Requests per second", "requests_per_second", "line", 4, 2, options = Json.obj("format" -> "rps")),
        w("avg-duration", "Average response time", "duration_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w("status-pie", "Status code distribution", "requests_by_status", "pie", 2, 2),
        w(
          "status-classes",
          "Status classes over time",
          "requests_by_status_class_ts",
          "area",
          4,
          2,
          options = Json.obj("stacked" -> true)
        ),
        w("top-routes", "Top routes", "requests_by_route", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-apis", "Top APIs", "requests_by_api", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("traffic-io", "Data in / out over time", "traffic_in_out_ts", "area", 4, 2, options = Json.obj("format" -> "bytes"))
      )
    ),
    Spec(
      "analytics-default-group",
      "Group analytics",
      "The traffic of the routes of the group of the group filter",
      Seq(
        w("requests-total", "Total requests", "requests_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("errors-total", "Total errors", "errors_total", "metric", 1, 1, options = Json.obj("format" -> "count")),
        w("rps", "Requests per second", "requests_per_second", "line", 4, 2, options = Json.obj("format" -> "rps")),
        w("avg-duration", "Average response time", "duration_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w("avg-overhead", "Average overhead", "overhead_avg_ts", "line", 2, 2, options = Json.obj("format" -> "ms")),
        w("status-pie", "Status code distribution", "requests_by_status", "pie", 2, 2),
        w(
          "status-classes",
          "Status classes over time",
          "requests_by_status_class_ts",
          "area",
          2,
          2,
          options = Json.obj("stacked" -> true)
        ),
        w("top-routes", "Top routes", "requests_by_route", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("top-apikeys", "Top API keys", "requests_by_apikey", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("traffic-io", "Data in / out over time", "traffic_in_out_ts", "area", 4, 2, options = Json.obj("format" -> "bytes"))
      )
    ),
    Spec(
      "analytics-default-events",
      "Events",
      "The last events of the gateway, for the route of the route filter when there is one",
      Seq(
        w("rps", "Requests per second", "requests_per_second", "line", 4, 2, options = Json.obj("format" -> "rps")),
        w("events", "Last events", "events_list", "table", 4, 4, params = Json.obj("limit" -> 100))
      )
    ),
    // the audit log and the alert log, from the audit events and the alerts the exporter stores
    Spec(
      "analytics-default-audit",
      "Audit log",
      "What the admins did: admin api calls, backoffice actions, logins",
      Seq(
        w("audit-ts", "Audit events over time", "audit_events_ts", "line", 4, 2, options = Json.obj("format" -> "count")),
        w("audit-types", "Top audit event types", "audit_events_by_type", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("audit-users", "Top audited users", "audit_events_by_user", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("audit-events", "Last audit events", "audit_events_list", "table", 4, 4, params = Json.obj("limit" -> 100))
      )
    ),
    Spec(
      "analytics-default-alerts",
      "Alert log",
      "The alerts raised by otoroshi: api key secrets rotation, circuit breakers, discarded sessions...",
      Seq(
        w("alerts-ts", "Alerts over time", "alert_events_ts", "line", 4, 2, options = Json.obj("format" -> "count")),
        w("alert-types", "Top alert types", "alert_events_by_type", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("alert-routes", "Top routes by alerts", "alert_events_by_route", "bar", 2, 2, params = Json.obj("top_n" -> 10)),
        w("alert-events", "Last alerts", "alert_events_list", "table", 4, 4, params = Json.obj("limit" -> 100))
      )
    ),
    // the status page and the health of a route, from the health checks the exporter stores
    Spec(
      "analytics-default-health",
      "Health",
      "The health checks of the routes, of the route of the route filter when there is one",
      Seq(
        w("uptime", "Uptime", "health_uptime", "metric", 1, 1, options = Json.obj("format" -> "percent")),
        w("uptime-ts", "Uptime over time", "health_uptime_ts", "line", 4, 2, options = Json.obj("format" -> "percent")),
        w(
          "health-ts",
          "Health over time",
          "health_by_status_ts",
          "area",
          2,
          2,
          options = Json.obj("stacked" -> true)
        ),
        w(
          "response-time",
          "Health check response time",
          "health_response_time_ts",
          "line",
          2,
          2,
          options = Json.obj("format" -> "ms")
        ),
        w("uptime-routes", "Uptime by route", "health_uptime_by_route", "table", 4, 3, params = Json.obj("top_n" -> 100)),
        w("checks", "Last health checks", "health_checks_list", "table", 4, 3, params = Json.obj("limit" -> 100))
      )
    )
  )

  /** the stable ids of the default dashboards, the `otoroshi-default-id` metadata of the dashboards made from them */
  val defaultIds: Seq[String] = specs.map(_.defaultId)

  // ---------------------------------------------------------------------------
  // Build & seed
  // ---------------------------------------------------------------------------

  private def buildDashboard(spec: Spec)(using env: Env): UserDashboard = UserDashboard(
    location = EntityLocation.default,
    id = IdGenerator.namedId("dashboard", env),
    name = spec.name,
    description = spec.description,
    tags = Seq("user-analytics", "default"),
    metadata = Map(
      DefaultIdMetaKey      -> spec.defaultId,
      DefaultVersionMetaKey -> DefaultVersion
    ),
    enabled = true,
    widgets = spec.widgets,
    defaults = Json.obj()
  )

  /**
   * Creates the default dashboards that don't exist yet (matching by metadata
   * `otoroshi-default-id`), only the ones of `only` when it is not empty. Existing
   * dashboards (default or user-customised) are never overwritten.
   * Returns the list of `defaultId`s that were created.
   */
  def seedIfMissing(only: Set[String] = Set.empty)(using env: Env, ec: ExecutionContext): Future[Seq[String]] = {
    env.datastores.userDashboardDataStore.findAll().flatMap { existing =>
      val present = existing.flatMap(_.metadata.get(DefaultIdMetaKey)).toSet
      val missing = specs
        .filter(s => only.isEmpty || only.contains(s.defaultId))
        .filterNot(s => present.contains(s.defaultId))
      if (missing.isEmpty) {
        logger.info(s"[user-analytics-defaults] all ${specs.size} default dashboards already present")
        Future.successful(Seq.empty)
      } else {
        logger.info(s"[user-analytics-defaults] seeding ${missing.size} missing default dashboard(s)")
        Future
          .sequence(missing.map { s =>
            val d = buildDashboard(s)
            env.datastores.userDashboardDataStore.set(d).map(_ => s.defaultId)
          })
      }
    }
  }

  /**
   * Same as `seedIfMissing` — re-installs only the defaults that are no longer
   * present. Existing user dashboards are never touched.
   */
  def restoreAll()(using env: Env, ec: ExecutionContext): Future[Seq[String]] = seedIfMissing()

  /**
   * Re-installs the defaults of `defaultIds` that are no longer present, all the missing ones when it is empty. Existing
   * user dashboards are never touched
   */
  def restore(defaultIds: Seq[String])(using env: Env, ec: ExecutionContext): Future[Seq[String]] =
    seedIfMissing(defaultIds.toSet)
}
