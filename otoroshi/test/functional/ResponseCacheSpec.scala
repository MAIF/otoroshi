package functional

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import otoroshi.models.{ApiKey, RouteIdentifier}
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute, NgTarget}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.wrappers.RequestTransformerWrapper
import otoroshi.next.plugins.{ApikeyCalls, NgResponseCache, ResponseCacheRules}
import otoroshi.plugins.cache.ResponseCache
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.BetterSyntax
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.WSBodyReadables.given
import play.api.mvc.RequestHeader
import play.api.mvc.request.RemoteConnection
import play.api.test.FakeRequest

import java.net.InetSocketAddress
import java.security.cert.{CertificateFactory, X509Certificate}
import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

// what the response cache plugins keep and who they serve it to: sbt "testOnly functional.ResponseCacheSpec"
class ResponseCacheSpec extends PluginsTestSpecBase {

  private val calls           = new AtomicInteger(0)
  private val responseStatus  = new AtomicInteger(200)
  private val responseHeaders = new AtomicReference[Map[String, String]](Map.empty)

  // answers the number of the call
  private lazy val backend: HttpServer = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.setExecutor(Executors.newCachedThreadPool())
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        exchange.getRequestBody.readAllBytes()
        val body = s"call ${calls.incrementAndGet()}".getBytes("UTF-8")
        exchange.getResponseHeaders.add("Content-Type", "text/plain")
        responseHeaders.get().foreach { case (name, value) => exchange.getResponseHeaders.add(name, value) }
        exchange.sendResponseHeaders(responseStatus.get(), body.length)
        exchange.getResponseBody.write(body)
        exchange.close()
      }
    )
    server.start()
    server
  }

  override def afterAll(): Unit = {
    backend.stop(0)
    super.afterAll()
  }

  private def newRoute(cache: NgPluginInstance, others: Seq[NgPluginInstance] = Seq.empty): NgRoute =
    createLocalRoute(
      others :+ cache,
      target = NgTarget(id = "backend", hostname = "127.0.0.1", port = backend.getAddress.getPort, tls = false).some
    ).futureValue

  private def current(config: JsObject): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[NgResponseCache], config = NgPluginInstanceConfig(config))

  private def former(config: JsObject): NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[RequestTransformerWrapper],
    config = NgPluginInstanceConfig(
      Json.obj("plugin" -> NgPluginHelper.pluginId[ResponseCache], "ResponseCache" -> config)
    )
  )

  private def apikeyOf(route: NgRoute): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "cache",
      authorizedEntities = Seq(RouteIdentifier(route.id))
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  private def call(
      route: NgRoute,
      path: String,
      headers: Seq[(String, String)] = Seq.empty,
      method: String = "GET",
      host: Option[String] = None
  ): String = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders((Seq("Host" -> host.getOrElse(route.frontend.domains.head.domain)) ++ headers)*)
      .withMethod(method)
      .execute()
      .futureValue
    // stored once the response is fully sent
    await(200.millis)
    resp.body[String]
  }

  private def answers(status: Int, headers: (String, String)*): Unit = {
    responseStatus.set(status)
    responseHeaders.set(headers.toMap)
  }

  "The rules of the response cache" should {

    "know the callers that are identified" in {
      val request = FakeRequest("GET", "/")
      val token   = TypedMap.empty
      token.put(otoroshi.plugins.Keys.MatchedInputTokenKey -> Json.obj("sub" -> "me"))
      def secure(certs: Option[Seq[X509Certificate]]) = request.withConnection(
        RemoteConnection(java.net.InetAddress.getLoopbackAddress, secure = true, clientCertificateChain = certs)
      )
      val certificate = CertificateFactory
        .getInstance("X.509")
        .generateCertificate(new java.io.FileInputStream("test/resources/certificates/oto.bar/client-cert.pem"))
        .asInstanceOf[X509Certificate]
      def isIdentified(request: RequestHeader, attrs: TypedMap = TypedMap.empty): Boolean =
        ResponseCacheRules.isIdentified(request, None, None, attrs)
      isIdentified(request) mustBe false
      isIdentified(request, token) mustBe true
      isIdentified(secure(None)) mustBe false
      isIdentified(secure(Some(Seq(certificate)))) mustBe true
      isIdentified(request.withHeaders("cookie" -> "a=b")) mustBe true
    }
  }

  Seq[(String, JsObject => NgPluginInstance)]("current" -> current, "former" -> former).foreach { case (name, cache) =>
    s"The $name response cache plugin" should {

      "serve the anonymous reads from the cache" in {
        answers(200)
        val route = newRoute(cache(Json.obj()))
        val first = call(route, "/a")
        call(route, "/a") mustBe first
        call(route, "/a?b=c") must not be first
        deleteOtoroshiRoute(route).futureValue
      }

      "not serve a caller with an apikey from the cache, nor store its responses" in {
        answers(200)
        val route   = newRoute(cache(Json.obj()), Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[ApikeyCalls])))
        val apikeys = Seq(apikeyOf(route), apikeyOf(route))
        await(1.second)
        val bodies  = Seq(apikeys.head, apikeys.head, apikeys.last).map { apikey =>
          call(
            route,
            "/a",
            Seq("Otoroshi-Client-Id" -> apikey.clientId, "Otoroshi-Client-Secret" -> apikey.clientSecret)
          )
        }
        bodies.foreach(_ must startWith("call "))
        bodies.distinct must have size 3
        apikeys.foreach(apikey => deleteOtoroshiApiKey(apikey).futureValue)
        deleteOtoroshiRoute(route).futureValue
      }

      "serve every caller from the cache when it is shared" in {
        answers(200)
        val route   = newRoute(
          cache(Json.obj("sharedBetweenCallers" -> true)),
          Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[ApikeyCalls]))
        )
        val apikeys = Seq(apikeyOf(route), apikeyOf(route))
        await(1.second)
        val bodies  = apikeys.map { apikey =>
          call(
            route,
            "/a",
            Seq("Otoroshi-Client-Id" -> apikey.clientId, "Otoroshi-Client-Secret" -> apikey.clientSecret)
          )
        }
        bodies.head must startWith("call ")
        bodies.distinct must have size 1
        apikeys.foreach(apikey => deleteOtoroshiApiKey(apikey).futureValue)
        deleteOtoroshiRoute(route).futureValue
      }

      "not serve a caller with credentials from the cache" in {
        answers(200)
        val route = newRoute(cache(Json.obj()))
        val first = call(route, "/a")
        call(route, "/a", Seq("Authorization" -> "Bearer token")) must not be first
        call(route, "/a", Seq("Cookie" -> "session=1")) must not be first
        call(route, "/a") mustBe first
        deleteOtoroshiRoute(route).futureValue
      }

      "keep the responses of a domain for this domain" in {
        answers(200)
        val created = newRoute(cache(Json.obj()))
        val other   = s"other-${created.frontend.domains.head.domain}"
        val route   = created.copy(frontend =
          created.frontend.copy(domains = created.frontend.domains :+ created.frontend.domains.head.copy(raw = other))
        )
        updateOtoroshiRoute(route).futureValue
        await(1.second)
        val first   = call(route, "/a")
        first must startWith("call ")
        val second  = call(route, "/a", host = other.some)
        second must startWith("call ")
        second must not be first
        call(route, "/a", host = other.some) mustBe second
        deleteOtoroshiRoute(route).futureValue
      }

      "only keep the successful reads without a filter" in {
        val route = newRoute(cache(Json.obj()))
        answers(200)
        call(route, "/post", method = "POST") must not be call(route, "/post", method = "POST")
        answers(404)
        call(route, "/missing") must not be call(route, "/missing")
        deleteOtoroshiRoute(route).futureValue
      }

      "keep what its filter says" in {
        val route = newRoute(
          cache(Json.obj("filter" -> Json.obj("statuses" -> Json.arr(404), "methods" -> Json.arr("GET"), "paths" -> Json.arr())))
        )
        answers(404)
        call(route, "/missing") mustBe call(route, "/missing")
        answers(200)
        call(route, "/found") must not be call(route, "/found")
        deleteOtoroshiRoute(route).futureValue
      }

      "follow the Cache-Control of the responses, unless told otherwise" in {
        val route    = newRoute(cache(Json.obj()))
        val ignoring = newRoute(cache(Json.obj("ignoreCacheControl" -> true)))
        Seq("private", "no-store", "max-age=60, No-Cache", "private=\"x-user\"").zipWithIndex.foreach { case (value, idx) =>
          answers(200, "Cache-Control" -> value)
          withClue(s"'$value': ")(call(route, s"/$idx") must not be call(route, s"/$idx"))
          withClue(s"'$value' ignored: ")(call(ignoring, s"/$idx") mustBe call(ignoring, s"/$idx"))
        }
        answers(200, "Cache-Control" -> "public, max-age=60")
        call(route, "/public") mustBe call(route, "/public")
        deleteOtoroshiRoute(route).futureValue
        deleteOtoroshiRoute(ignoring).futureValue
      }

      "follow the Vary of the responses" in {
        val route   = newRoute(cache(Json.obj()))
        answers(200, "Vary" -> "Accept-Encoding, X-Tenant")
        val tenantA = call(route, "/a", Seq("X-Tenant" -> "a"))
        call(route, "/a", Seq("X-Tenant" -> "a")) mustBe tenantA
        call(route, "/a", Seq("X-Tenant" -> "b")) must not be tenantA
        call(route, "/a") must not be tenantA
        answers(200, "Vary" -> "*")
        call(route, "/b") must not be call(route, "/b")
        deleteOtoroshiRoute(route).futureValue
      }

      "keep a response for the callers that accept the same encodings" in {
        answers(200)
        val route = newRoute(cache(Json.obj()))
        val gzip  = call(route, "/a", Seq("Accept-Encoding" -> "gzip, br;q=0.8"))
        call(route, "/a", Seq("Accept-Encoding" -> "br , GZIP;q=0.5")) mustBe gzip
        call(route, "/a", Seq("Accept-Encoding" -> "gzip, br;q=0")) must not be gzip
        call(route, "/a", Seq("Accept-Encoding" -> "identity")) must not be gzip
        deleteOtoroshiRoute(route).futureValue
      }
    }
  }
}
