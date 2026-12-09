package functional

import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.proxy.ProxyEngine
import otoroshi.utils.TypedMap
import play.api.libs.json.*
import play.api.test.FakeRequest

import scala.util.{Success, Try}

// strip path removes the path a route matched from the uri sent to the backend. that path holds the segments of the
// request as they were sent, so it is text: a segment with a regex metacharacter is removed like any other one.
// the uri the engine passes is the relative uri without its leading slash
class StripPathSpec extends org.scalatest.wordspec.AnyWordSpec with org.scalatest.matchers.must.Matchers {

  private val engine = new ProxyEngine()

  private def route(stripPath: Boolean, paths: String*): NgRoute =
    NgFakeRoute
      .route("strip")
      .copy(frontend =
        NgFrontend.empty.copy(domains = paths.map(p => NgDomainAndPath("strip.oto.tools" + p)), stripPath = stripPath)
      )

  // the uri sent to the backend, and the stripped path recorded in the attributes
  private def strip(route: NgRoute, requestUri: String, matchedPath: Option[String]): (String, Option[String]) = {
    val attrs = TypedMap.empty
    matchedPath.foreach(p => attrs.put(otoroshi.next.plugins.Keys.MatchedRouteKey -> NgMatchedRoute(route, path = p)))
    val uri   = engine.maybeStrippedUri(FakeRequest("GET", requestUri), requestUri.substring(1), route, attrs)
    (uri, attrs.get(otoroshi.plugins.Keys.StrippedPathKey))
  }

  "Strip path, with the path matched by the router" should {

    "remove the matched path and keep the rest of the uri, query string included" in {
      strip(route(true, "/api/users"), "/api/users/42?x=1", Some("/api/users")) mustBe (
        "/42?x=1",
        Some("/api/users")
      )
    }

    "remove a matched path holding regex metacharacters as text" in {
      val r        = route(true, "/api/:tenant/orders")
      val outcomes = Seq("acme", "ac(me", "ac)me", "a[b", "a{2}", "a|b", "ac+me", "ac$me", "ac*me", "ac.me").map {
        tenant => (tenant, Try(strip(r, s"/api/$tenant/orders/42", Some(s"/api/$tenant/orders"))._1))
      }
      outcomes.filterNot(_._2 == Success("/42")) mustBe empty
    }

    "keep the uri of a route that does not strip" in {
      strip(route(false, "/api/users"), "/api/users/42", Some("/api/users"))._1 mustBe "api/users/42"
    }

    "keep the uri of a root route" in {
      strip(route(true, "/"), "/api/users/42", Some("/api/users"))._1 mustBe "api/users/42"
      strip(route(true, "/api"), "/api/users/42", Some(""))._1 mustBe "api/users/42"
    }
  }

  "Strip path, without a path matched by the router" should {

    "remove the declared path the request starts with, as text" in {
      val r = route(true, "/api(v2)", "/api/v1.0")
      strip(r, "/api(v2)/x", None) mustBe ("/x", Some("/api(v2)"))
      strip(r, "/api/v1.0/x", None) mustBe ("/x", Some("/api/v1.0"))
    }
  }

  private def prefixed(stripPrefix: String, paths: String*): NgRoute = {
    val r = route(true, paths*)
    r.copy(frontend = r.frontend.copy(exact = true, stripPrefix = stripPrefix))
  }

  "Strip prefix" should {

    "remove the prefix from the path of an exact route, and keep the rest of the uri" in {
      val r = prefixed("/v1", "/v1/pet/findByStatus")
      strip(r, "/v1/pet/findByStatus?status=available", Some("/v1/pet/findByStatus")) mustBe (
        "/pet/findByStatus?status=available",
        Some("/v1")
      )
    }

    "remove the prefix from the path of a route with named params" in {
      strip(prefixed("/v1", "/v1/pet/:petId"), "/v1/pet/42", Some("/v1/pet/42"))._1 mustBe "/pet/42"
      strip(prefixed("/v1", "/v1/files/*"), "/v1/files/a/b", Some("/v1/files/a/b"))._1 mustBe "/files/a/b"
    }

    "win over strip path, with or without a path matched by the router" in {
      strip(prefixed("/v1", "/v1/pet"), "/v1/pet/42", Some("/v1/pet"))._1 mustBe "/pet/42"
      strip(prefixed("/v1", "/v1/pet"), "/v1/pet/42", None)._1 mustBe "/pet/42"
    }

    "remove a prefix made of several segments, whatever its slashes" in {
      Seq("/api/v1", "api/v1", "/api/v1/", " /api/v1/ ", "//api//v1").foreach { prefix =>
        withClue(s"'$prefix'")(strip(prefixed(prefix, "/api/v1/pet"), "/api/v1/pet", None)._1 mustBe "/pet")
      }
    }

    "remove a prefix that is the whole path, the query string kept" in {
      strip(prefixed("/v1", "/v1"), "/v1", None)._1 mustBe ""
      strip(prefixed("/v1", "/v1"), "/v1?x=1", None)._1 mustBe "?x=1"
    }

    "remove the prefix on a segment boundary only" in {
      strip(prefixed("/v1", "/v10/pet"), "/v10/pet", None) mustBe ("v10/pet", None)
      strip(prefixed("/v1", "/v1.0/pet"), "/v1.0/pet", None) mustBe ("v1.0/pet", None)
    }

    "keep the uri of a request outside of the prefix" in {
      strip(prefixed("/v1", "/pet"), "/pet/42", Some("/pet/42")) mustBe ("pet/42", None)
    }

    "remove nothing when it is empty or only made of slashes" in {
      val r = route(false, "/v1/pet")
      Seq("", "/", "//", "  ").foreach { prefix =>
        withClue(s"'$prefix'")(
          strip(r.copy(frontend = r.frontend.copy(stripPrefix = prefix)), "/v1/pet/42", None)._1 mustBe "v1/pet/42"
        )
      }
    }

    "give the backend its root followed by the rest of the path" in {
      val uri = strip(prefixed("/v1", "/v1/pet/:petId"), "/v1/pet/42?x=1", Some("/v1/pet/42"))._1
      engine.joinRootAndUri("/api/v3", uri) mustBe "/api/v3/pet/42?x=1"
      engine.joinRootAndUri("/api/v3/", uri) mustBe "/api/v3/pet/42?x=1"
      engine.joinRootAndUri("/api/v3", "") mustBe "/api/v3"
    }

    "be read and written by the frontend, empty by default" in {
      NgFrontend.readFrom(JsDefined(prefixed("/v1", "/v1/pet").frontend.json)).stripPrefix mustBe "/v1"
      NgFrontend.readFrom(JsDefined(Json.obj("domains" -> Seq("a.oto.tools")))).stripPrefix mustBe ""
    }
  }

  "The frontend of a route of an api" should {

    def api(stripContextPath: Boolean, contextPath: String = "/v1"): Api = Api(
      location = otoroshi.models.EntityLocation.default,
      id = "api_strip",
      name = "api_strip",
      description = "",
      domain = "petstore.oto.tools",
      contextPath = contextPath,
      stripContextPath = stripContextPath,
      version = "0.0.1",
      debugFlow = false,
      capture = false,
      exportReporting = false,
      groups = Seq.empty,
      state = ApiStaging,
      blueprint = ApiBlueprint.REST,
      testing = ApiTesting()
    )

    def apiRoute(frontend: NgFrontend): ApiRoute =
      ApiRoute(id = "apiroute_strip", frontend = frontend, flowRef = "flow", backend = "backend")

    val exact = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("/pet/:petId")), exact = true, stripPath = false)

    "match the domain and the context path of the api, in front of its paths" in {
      api(false).ngFrontendOf(apiRoute(exact)).domains.map(_.raw) mustBe Seq("petstore.oto.tools/v1/pet/:petId")
    }

    "keep the context path for the backend by default" in {
      api(false).ngFrontendOf(apiRoute(exact)).stripPrefix mustBe ""
    }

    "strip the context path when the api asks for it" in {
      api(true).ngFrontendOf(apiRoute(exact)).stripPrefix mustBe "/v1"
      api(true, contextPath = "").ngFrontendOf(apiRoute(exact)).stripPrefixSegments mustBe ""
    }

    "leave the stripping to a route that strips the path it matched" in {
      api(true).ngFrontendOf(apiRoute(exact.copy(stripPath = true))).stripPrefix mustBe ""
    }

    "take the strip prefix of a route as relative to the context path" in {
      api(false).ngFrontendOf(apiRoute(exact.copy(stripPrefix = "/pet"))).stripPrefixSegments mustBe "v1/pet"
      api(true).ngFrontendOf(apiRoute(exact.copy(stripPrefix = "pet/"))).stripPrefixSegments mustBe "v1/pet"
    }

    "be read and written with the api, off by default" in {
      Api.format.reads(api(true).json).get.stripContextPath mustBe true
      Api.format.reads(api(false).json.as[JsObject] - "strip_context_path").get.stripContextPath mustBe false
    }
  }
}
