package functional

import com.sun.net.httpserver.HttpServer
import org.joda.time.DateTime
import org.scalatest.concurrent.Eventually
import otoroshi.events.*
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.utils.controllers.GenericAlert
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// the events each data exporter gets, when the instance has several organizations
abstract class ExportersOrganizationsSpecBase extends PluginsTestSpecBase with Eventually {

  // what each exporter sent: its id, and the event
  private val received = new ConcurrentLinkedQueue[(String, JsValue)]()
  private val server   = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  server.createContext(
    "/",
    exchange => {
      val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      val id   = exchange.getRequestURI.getPath.stripPrefix("/")
      if (id.startsWith("exporter-")) {
        Json.parse(body) match {
          case JsArray(events) => events.foreach(e => received.add((id, e)))
          case event           => received.add((id, event))
        }
      }
      exchange.sendResponseHeaders(200, -1)
      exchange.close()
    }
  )
  server.start()

  override def afterAll(): Unit = {
    server.stop(0)
    super.afterAll()
  }

  protected def location(organization: String): EntityLocation = EntityLocation(TenantId(organization), Seq(TeamId("default")))

  private def exporter(organization: String): DataExporterConfig = {
    val name = if (organization == "*") "all" else organization
    env.datastores.dataExporterConfigDataStore
      .template(Some("webhook"))
      .copy(
        enabled = true,
        id = s"exporter-$name",
        name = s"exporter-$name",
        location = location(organization),
        groupSize = 1,
        groupDuration = 100.millis,
        filtering = DataExporterConfigFiltering(),
        projection = Json.obj(),
        config = Webhook(s"http://127.0.0.1:${server.getAddress.getPort}/exporter-$name", Map.empty)
      )
  }

  protected def route(organization: String): NgRoute = NgRoute.empty.copy(
    id = s"route-$organization",
    name = s"route-$organization",
    location = location(organization),
    frontend = NgRoute.empty.frontend.copy(domains = Seq(NgDomainAndPath(s"events-$organization.oto.tools"))),
    backend = NgRoute.empty.backend.copy(targets =
      Seq(NgTarget.default.copy(id = "local", hostname = "127.0.0.1", port = server.getAddress.getPort, tls = false))
    )
  )

  private val organizations = Seq("one", "two")

  override def beforeAll(): Unit = {
    super.beforeAll()
    organizations.foreach(o => route(o).save().futureValue)
    (Seq("*", "default") ++ organizations).foreach { o =>
      env.datastores.dataExporterConfigDataStore.set(exporter(o)).futureValue
    }
    eventually(timeout(30.seconds), interval(500.millis)) {
      organizations.foreach(o => env.proxyState.route(s"route-$o") mustBe defined)
      env.proxyState.allDataExporters().count(_.id.startsWith("exporter-")) mustBe 4
    }
    env.otoroshiEventsActor ! UpdateExporters
    // they are started
    eventually(timeout(20.seconds), interval(500.millis)) {
      GenericAudit("STARTED", env)(Json.obj()).toAnalytics()
      whoGot(e => (e \ "audit").asOpt[String].contains("STARTED")) must contain("all")
    }
  }

  private def whoGot(event: JsValue => Boolean): Set[String] =
    received.asScala.toSeq.collect { case (id, json) if event(json) => id.stripPrefix("exporter-") }.toSet

  // sends an event, and tells the exporters that got it. The last event is sent to all the exporters that get everything:
  // the exporters keep the order of the events, but not all of them get this one
  protected def exportersOf(event: AnalyticEvent): Set[String] = {
    event.toAnalytics()
    exportersThatGot(json => (json \ "@id").asOpt[String].contains(event.`@id`))
  }

  protected def exportersThatGot(event: JsValue => Boolean): Set[String] = {
    eventually(timeout(10.seconds), interval(100.millis)) { whoGot(event) must contain("all") }
    await(700.millis)
    whoGot(event)
  }

  protected def callRoute(organization: String): Unit = {
    val resp = ws
      .url(s"http://127.0.0.1:$port/some-path")
      .withHttpHeaders("Host" -> s"events-$organization.oto.tools")
      .get()
      .futureValue
    resp.status mustBe 200
  }

  protected def healthCheck(serviceId: String): HealthCheckEvent = HealthCheckEvent(
    `@id` = env.snowflakeGenerator.nextIdStr(),
    `@timestamp` = DateTime.now(),
    `@service` = serviceId,
    `@serviceId` = serviceId,
    url = "http://127.0.0.1",
    duration = 1L,
    status = 200,
    logicCheck = true
  )

  protected def audit(metadata: JsValue): AdminApiEvent = AdminApiEvent(
    `@id` = env.snowflakeGenerator.nextIdStr(),
    `@env` = env.env,
    // the apikey of the caller says nothing of the entity it writes
    apiKey = ApiKey(clientId = "caller", clientSecret = "caller", clientName = "caller", authorizedEntities = Seq.empty, location = location("two")).some,
    user = None,
    action = "UPDATE_ROUTE",
    message = "User updated a route",
    from = "127.0.0.1",
    ua = "test",
    metadata = metadata
  )

  protected def alert(from: AuditEvent): GenericAlert =
    GenericAlert(env.snowflakeGenerator.nextIdStr(), env.env, Json.obj(), "RouteUpdated", from, "127.0.0.1", "test")
}

class ExportersOrganizationsSpec extends ExportersOrganizationsSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  "The data exporters of an organization" should {

    "get the events of the traffic of its routes" in {
      callRoute("one")
      callRoute("two")
      def gateway(organization: String)(json: JsValue): Boolean =
        (json \ "@type").asOpt[String].contains("GatewayEvent") &&
        (json \ "@serviceId").asOpt[String].contains(s"route-$organization")
      exportersThatGot(gateway("one")) mustBe Set("all", "default", "one")
      exportersThatGot(gateway("two")) mustBe Set("all", "default", "two")
      exportersOf(healthCheck("route-one")) mustBe Set("all", "default", "one")
    }

    "get the events of the writes on its entities" in {
      exportersOf(audit(route("one").json)) mustBe Set("all", "default", "one")
      exportersOf(audit(route("two").json)) mustBe Set("all", "default", "two")
      exportersOf(alert(audit(route("one").json))) mustBe Set("all", "default", "one")
    }

    "not get the events that belong to no organization" in {
      exportersOf(GenericAudit("SOMETHING", env)(Json.obj())) mustBe Set("all", "default")
      exportersOf(healthCheck("unknown")) mustBe Set("all", "default")
      exportersOf(audit(Json.obj("id" -> "route-one"))) mustBe Set("all", "default")
      // shared by all of them
      exportersOf(audit(route("*").json)) mustBe Set("all", "default")
    }
  }
}

// the setting that says which exporters get everything
class ExportersOfAllOrganizationsSpec extends ExportersOrganizationsSpecBase {

  override def configurationSpec: Configuration =
    Configuration("app.events.allEventsOrganizations" -> "*")

  "All the data exporters" should {
    "get all the events when the setting says so" in {
      exportersOf(healthCheck("route-one")) mustBe Set("all", "default", "one", "two")
      exportersOf(GenericAudit("SOMETHING", env)(Json.obj())) mustBe Set("all", "default", "one", "two")
    }
  }
}

class ExportersOfNoOrganizationSpec extends ExportersOrganizationsSpecBase {

  override def configurationSpec: Configuration =
    Configuration("app.events.allEventsOrganizations" -> "")

  "The data exporters of the default organization" should {
    "only get its events when the setting is empty" in {
      exportersOf(healthCheck("route-one")) mustBe Set("all", "one")
      exportersOf(audit(route("default").json)) mustBe Set("all", "default")
    }
  }
}
