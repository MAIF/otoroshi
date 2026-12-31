package otoroshi.events

import otoroshi.env.Env
import otoroshi.models.{DataExporterConfig, TenantId}
import otoroshi.next.analytics.alerts.UserAnalyticsAlertEvent
import otoroshi.next.catalogs.RemoteCatalogDeployEvent
import otoroshi.next.plugins.{HeaderTooLongAlert, NgMirroringEvent}
import otoroshi.utils.RegexPool
import play.api.Logger
import play.api.libs.json.*

/**
 * The events each data exporter gets. The exporters of the organization `*`, and the ones of the organizations of
 * `app.events.allEventsOrganizations`, get everything. The other ones only get the events of their organization.
 */
object EventsOrganizations {

  private val logger = Logger("otoroshi-events-organizations")

  // the fields of the events that hold the entity they are about. The apikey of an audit event is not one of them: it is
  // the one of the caller
  private val entityFields = Seq("route", "service", "descriptor", "certificate", "apikey", "metadata", "apiDefinition")
  // the fields of the alerts that hold the audit event they come from
  private val eventFields  = Seq("audit_payload", "event")

  def getsEverything(exporter: DataExporterConfig)(using env: Env): Boolean = {
    val organization = exporter.location.tenant
    organization == TenantId.all ||
    env.allEventsOrganizations.exists(p => p == "*" || RegexPool(p).matches(organization.value))
  }

  def accepts(exporter: DataExporterConfig, event: OtoroshiEvent, json: JsValue)(using env: Env): Boolean = event match {
    // it was accepted the first time
    case _: DataExporter.RetryEvent => true
    case _                          => getsEverything(exporter) || organizationOf(event, json).contains(exporter.location.tenant)
  }

  // the organization of the entity an event is about: the one that is called (a route, a tcp service, an api), or the one
  // the event holds. Some events have none: the ones of the instance, and the ones that only have the id of an entity
  def organizationOf(event: OtoroshiEvent, json: JsValue)(using env: Env): Option[TenantId] = event match {
    case e: UserAnalyticsAlertEvent  => Some(e.alertConfig.location.tenant)
    case e: RemoteCatalogDeployEvent => Some(e.catalog.location.tenant)
    case e: HeaderTooLongAlert       => Some(e.route.location.tenant)
    case e: NgMirroringEvent         => Some(e.ctx.route.location.tenant)
    case e: GatewayEvent             => e.route.map(_.location.tenant).orElse(ofService(e.`@serviceId`))
    case e: AnalyticEvent            => ofService(e.`@serviceId`).orElse(ofJson(json))
    case _                           => ofJson(json)
  }

  private def ofService(id: String)(using env: Env): Option[TenantId] =
    env.proxyState
      .route(id)
      .orElse(env.proxyState.rawRoute(id))
      .orElse(env.proxyState.routeComposition(id))
      .orElse(env.proxyState.tcpService(id))
      .orElse(env.proxyState.api(id))
      .map(_.location.tenant)

  private def ofJson(json: JsValue): Option[TenantId] =
    entityFields.iterator
      .flatMap(field => (json \ field \ "_loc" \ "tenant").asOpt[String])
      .nextOption()
      .map(TenantId.apply)
      .orElse(eventFields.iterator.flatMap(field => (json \ field).asOpt[JsObject]).flatMap(ofJson).nextOption())

  def warnAbout(exporter: DataExporterConfig)(using env: Env): Unit =
    if (!getsEverything(exporter)) {
      logger.warn(
        s"the data exporter '${exporter.name}' (${exporter.id}) only gets the events of its organization '${exporter.location.tenant.value}'. Put it in the organization '*', or add its organization to the setting app.events.allEventsOrganizations, for it to get the events of all the organizations"
      )
    }
}
