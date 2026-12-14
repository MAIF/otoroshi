package functional

import com.dimafeng.testcontainers.{ForAllTestContainer, GenericContainer}
import io.vertx.pgclient.{PgBuilder, PgConnectOptions}
import io.vertx.sqlclient.{Pool, PoolOptions, Tuple => VertxTuple}
import org.scalatest.OptionValues
import org.scalatest.concurrent.{IntegrationPatience, ScalaFutures}
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.env.Env
import otoroshi.next.analytics.exporter.*
import otoroshi.next.analytics.queries.{Bucketing, Filters, TableQueries}
import otoroshi.storage.drivers.reactivepg.pgimplicits.*
import play.api.libs.json.*

import java.time.Instant
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The events list of the user analytics, what the events pages read from elasticsearch (#3020), against a real
 * postgresql.
 *
 *   sbt 'testOnly functional.UserAnalyticsEventsListPgSpec'
 */
class UserAnalyticsEventsListPgSpec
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
  // the query does not use the env of otoroshi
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

  private def gatewayEvent(id: String, routeId: String, secondsAgo: Int): JsObject = Json
    .parse(s"""{
      |  "@id": "$id", "@timestamp": ${now - secondsAgo * 1000L}, "@type": "GatewayEvent", "@env": "prod",
      |  "@service": "MyApp", "@serviceId": "$routeId", "method": "GET", "status": 200,
      |  "url": "https://example.com/$id", "protocol": "HTTP/1.1", "duration": 12, "overhead": 2,
      |  "backendDuration": 10, "err": false, "from": "1.2.3.4",
      |  "data": { "dataIn": 100, "dataOut": 200 },
      |  "to": { "uri": "/$id", "host": "api.example.com", "scheme": "https" },
      |  "headers": [ { "key": "X-A", "value": "1" } ],
      |  "identity": { "identityType": "APIKEY", "identity": "apikey_42", "label": "demo" },
      |  "route": { "id": "$routeId", "name": "the route $routeId",
      |    "_loc": { "tenant": "default", "teams": ["default"] },
      |    "metadata": {}, "frontend": { "domains": ["example.com"] } }
      |}""".stripMargin)
    .as[JsObject]

  private def list(filters: Filters, params: JsObject = Json.obj()): Seq[JsObject] = {
    val result = await(
      TableQueries.EventsList.execute(
        filters,
        params,
        Bucketing.autoBucket(filters.from, filters.to),
        settings,
        pool
      )
    )
    result.shape.name mustBe "table"
    (result.data \ "items").as[Seq[JsObject]]
  }

  private def lastHour = Filters(from = Instant.now().minusSeconds(3600), to = Instant.now().plusSeconds(60))

  "The events list" should {

    "list the last events, newest first, with the stored event of each" taggedAs Docker in {
      await(AnalyticsSchema.migrate(pool, settings, AnalyticsProjection.core))
      val events                           = Seq(
        gatewayEvent("e_1", "route_a", 30),
        gatewayEvent("e_2", "route_a", 20),
        gatewayEvent("e_3", "route_b", 15),
        gatewayEvent("e_4", "route_a", 10)
      )
      val rows: java.util.List[VertxTuple] =
        events.map(e => GatewayEventProjection.toTuple(GatewayEventProjection.strip(e))).asJava
      await(pool.preparedQuery(GatewayEventProjection.insertSql(settings)).executeBatch(rows).scala.map(_ => ()))

      val items = list(lastHour)
      items.map(i => (i \ "key").as[String]) mustBe Seq("e_4", "e_3", "e_2", "e_1")
      val last  = items.head
      (last \ "method").as[String] mustBe "GET"
      (last \ "url").as[String] mustBe "https://example.com/e_4"
      (last \ "status").as[Int] mustBe 200
      (last \ "duration_ms").as[Int] mustBe 12
      (last \ "route").as[String] mustBe "the route route_a"
      (last \ "from").as[String] mustBe "1.2.3.4"
      (last \ "_raw" \ "@id").as[String] mustBe "e_4"
      (last \ "_raw" \ "headers").toOption mustBe None
    }

    "stop at the limit" taggedAs Docker in {
      list(lastHour, Json.obj("limit" -> 2)).map(i => (i \ "key").as[String]) mustBe Seq("e_4", "e_3")
    }

    "only list the events of the route of the filters" taggedAs Docker in {
      list(lastHour.copy(routeId = Some("route_a"))).map(i => (i \ "key").as[String]) mustBe Seq("e_4", "e_2", "e_1")
    }
  }
}
