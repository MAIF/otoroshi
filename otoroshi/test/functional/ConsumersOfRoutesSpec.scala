package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import org.apache.pekko.http.scaladsl.model.HttpRequest
import otoroshi.auth.{GenericOauth2ModuleConfig, SessionCookieValues}
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.{NgPlugin, NgPluginHelper}
import otoroshi.plugins.oidc.{OIDCThirdPartyApiKeyConfig, OIDCThirdPartyApiKeyConfigMode}
import play.api.libs.json.*

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.DurationInt
import scala.reflect.ClassTag

// the consumers a route identifies and what its backend gets of them: sbt "testOnly functional.ConsumersOfRoutesSpec"
class ConsumersOfRoutesSpec extends PluginsTestSpecBase {

  private val here  = EntityLocation(TenantId("default"), Seq(TeamId("default")))
  private val there = EntityLocation(TenantId("consumers-tenant"), Seq(TeamId("default")))

  private def plugin[T <: NgPlugin](config: JsValue)(using ct: ClassTag[T]): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[T], config = NgPluginInstanceConfig(config.as[JsObject]))

  private def withRoute[A](
      id: String,
      location: EntityLocation,
      plugins: Seq[NgPluginInstance],
      answer: HttpRequest => (Int, String) = _ => (200, "{}")
  )(f: NgRoute => A): A = {
    val backend = TargetService
      .full(None, "/", "application/json", req => { val (status, body) = answer(req); (status, body, List.empty) })
      .await()
    val base    = NgFakeRoute.route(id)
    val route   = base.copy(
      location = location,
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
      backend = base.backend.copy(
        targets = Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = backend.port, tls = false)),
        root = "/"
      ),
      plugins = NgPlugins(plugins)
    )
    createOtoroshiRoute(route).futureValue._2 mustBe 201
    try f(route)
    finally {
      deleteOtoroshiRoute(route).futureValue
      backend.stop()
    }
  }

  private def get(id: String, path: String = "/", headers: Seq[(String, String)] = Seq.empty): Int = ws
    .url(s"http://127.0.0.1:$port$path")
    .withHttpHeaders((("Host" -> s"$id.oto.tools") +: headers)*)
    .get()
    .futureValue
    .status

  private def stored(clientId: String): Option[ApiKey] = env.datastores.apiKeyDataStore
    .findById(clientId)(using env.otoroshiExecutionContext, env)
    .futureValue

  private def oauthModule(id: String, idp: Int, location: EntityLocation = here): GenericOauth2ModuleConfig =
    GenericOauth2ModuleConfig(
      id = id,
      name = id,
      desc = id,
      clientSideSessionEnabled = false,
      sessionCookieValues = SessionCookieValues(true),
      tags = Seq.empty,
      metadata = Map.empty,
      location = location,
      clientId = "client",
      clientSecret = "secret",
      tokenUrl = s"http://127.0.0.1:$idp/token",
      introspectionUrl = s"http://127.0.0.1:$idp/introspect",
      jwtVerifier = Some(HSAlgoSettings(256, "secret"))
    )

  "The exchange of a token" should {

    "replace the token of the caller, wherever it was" in {
      val idp    = TargetService
        .full(None, "/token", "application/json", _ => (200, """{"access_token":"exchanged","expires_in":3600}""", List.empty))
        .await()
      val module = oauthModule("consumers-exchange", idp.port)
      createAuthModule(module).futureValue
      val seen   = new AtomicReference[HttpRequest]()
      val token  = JWT.create().withIssuer("foo").sign(Algorithm.HMAC256("secret"))
      def call(id: String, source: JsValue, path: String, headers: (String, String)*): HttpRequest =
        withRoute(
          id,
          here,
          Seq(plugin[OAuth2TokenExchange](Json.obj("ref" -> module.id, "source" -> source))),
          req => { seen.set(req); (200, "{}") }
        ) { _ =>
          get(id, path, headers) mustBe 200
          val req = seen.get()
          req.headers.find(_.is("authorization")).map(_.value()) mustBe Some("Bearer exchanged")
          withClue(s"${req.uri} ${req.headers} ") {
            req.uri.toString must not include token
            req.headers.exists(_.value().contains(token)) mustBe false
          }
          req
        }
      try {
        val byHeader = Json.obj("type" -> "InHeader", "name" -> "X-Caller-Token", "remove" -> "")
        call("consumers-exchange-header", byHeader, "/", "X-Caller-Token" -> token)
        val byParam  = Json.obj("type" -> "InQueryParam", "name" -> "access_token")
        val req      = call("consumers-exchange-param", byParam, s"/path?a=1%2B1&access_token=$token&b=c")
        req.uri.rawQueryString mustBe Some("a=1%2B1&b=c")
        val byCookie = Json.obj("type" -> "InCookie", "name" -> "caller")
        call("consumers-exchange-cookie", byCookie, "/", "Cookie" -> s"caller=$token; other=value").headers
          .find(_.is("cookie"))
          .map(_.value())
          .getOrElse("") must include("other=value")
      } finally {
        deleteAuthModule(module).futureValue
        idp.stop()
      }
    }
  }

  "The failures of a caller" should {

    "be counted for the routes of an organization" in {
      val config  = Json.obj(
        "identifier"   -> "${req.headers.x-consumer}",
        "detect_time"  -> "60s",
        "ban_time"     -> "60s",
        "max_retry"    -> 2,
        "status_codes" -> Json.arr("401"),
        "url_regex"    -> Json.arr(),
        "ignored"      -> Json.arr(),
        "blocked"      -> Json.arr()
      )
      val plugins = Seq(plugin[Fail2BanPlugin](config))
      val caller  = Seq("X-Consumer" -> "jane")
      withRoute("consumers-failing", there, plugins, _ => (401, "{}")) { _ =>
        withRoute("consumers-sibling", there, plugins) { _ =>
          withRoute("consumers-other", here, plugins) { _ =>
            (1 to 2).foreach(_ => get("consumers-failing", headers = caller) mustBe 401)
            get("consumers-failing", headers = caller) mustBe 403
            get("consumers-sibling", headers = caller) mustBe 403
            get("consumers-sibling", headers = Seq("X-Consumer" -> "john")) mustBe 200
            get("consumers-other", headers = caller) mustBe 200
          }
        }
      }
    }
  }

  "The apikey of an identified consumer" should {

    val plugins = Seq(
      plugin[NgExpressionApikeyExtractor](
        Json.obj("expression" -> "${req.headers.x-consumer}", "strict" -> true, "create_if_missing" -> true)
      )
    )

    "be the one of the organization of the route" in {
      val caller = Seq("X-Consumer" -> "consumers-jane")
      withRoute("consumers-default", here, plugins) { _ =>
        withRoute("consumers-tenant-route", there, plugins) { _ =>
          get("consumers-default", headers = caller) mustBe 200
          await(1.second)
          get("consumers-tenant-route", headers = caller) mustBe 200
          await(1.second)
          stored("public_consumers-jane").map(_.location.tenant) mustBe Some(here.tenant)
          stored("consumers-tenant_public_consumers-jane").map(_.location.tenant) mustBe Some(there.tenant)
        }
      }
    }

    "follow the state of the apikey of its own organization only" in {
      val caller = Seq("X-Consumer" -> "consumers-john")
      withRoute("consumers-default", here, plugins) { _ =>
        withRoute("consumers-tenant-route", there, plugins) { _ =>
          get("consumers-tenant-route", headers = caller) mustBe 200
          await(1.second)
          val key = stored("consumers-tenant_public_consumers-john").get
          env.datastores.apiKeyDataStore
            .set(key.copy(enabled = false))(using env.otoroshiExecutionContext, env)
            .futureValue
          await(2.seconds)
          get("consumers-tenant-route", headers = caller) mustBe 401
          get("consumers-default", headers = caller) mustBe 200
        }
      }
    }
  }

  "The apikey of an access token" should {

    val idpCalls = new AtomicInteger(0)
    val inactive = ConcurrentHashMap.newKeySet[String]()

    def withModule[A](id: String)(f: GenericOauth2ModuleConfig => A): A = {
      val idp    = TargetService
        .full(
          None,
          "/introspect",
          "application/json",
          req => {
            idpCalls.incrementAndGet()
            val body   = req.entity.asInstanceOf[org.apache.pekko.http.scaladsl.model.HttpEntity.Strict].data.utf8String
            val active = !inactive.stream().anyMatch(token => body.contains(token))
            (200, Json.stringify(Json.obj("active" -> active)), List.empty)
          }
        )
        .await()
      val module = oauthModule(id, idp.port)
      createAuthModule(module).futureValue
      try f(module)
      finally {
        deleteAuthModule(module).futureValue
        idp.stop()
      }
    }

    def token(jti: String): String =
      JWT.create().withIssuer("foo").withSubject("jane").withJWTId(jti).sign(Algorithm.HMAC256("secret"))

    def validator(module: GenericOauth2ModuleConfig, local: Boolean, mode: OIDCThirdPartyApiKeyConfigMode) =
      plugin[OIDCAccessTokenValidator](
        OIDCAccessTokenConfig(config =
          Some(
            OIDCThirdPartyApiKeyConfig(
              enabled = true,
              oidcConfigRef = Some(module.id),
              localVerificationOnly = local,
              ttl = 60000,
              mode = mode
            ).toJson
          )
        ).json
      )

    "keep the answer of the identity provider for the token it is about" in {
      withModule("consumers-introspection") { module =>
        val (first, second) = (token("first"), token("second"))
        inactive.add(second)
        withRoute(
          "consumers-introspection",
          here,
          Seq(validator(module, local = false, OIDCThirdPartyApiKeyConfigMode.Tmp))
        ) { _ =>
          def call(token: String): Int = get("consumers-introspection", headers = Seq("Authorization" -> token))
          idpCalls.set(0)
          call(first) mustBe 200
          call(first) mustBe 200
          idpCalls.get() mustBe 1
          call(second) must not be 200
          call(first) mustBe 200
        }
      }
    }

    "be saved in the organization of the route, and not take the place of the one of another" in {
      withModule("consumers-persistent") { module =>
        val clientId = s"consumers-persistent-route-${module.id}-jane"
        withRoute(
          "consumers-persistent-route",
          there,
          Seq(validator(module, local = true, OIDCThirdPartyApiKeyConfigMode.Persistent))
        ) { route =>
          def call(): Int = get("consumers-persistent-route", headers = Seq("Authorization" -> token("one")))
          call() mustBe 200
          stored(clientId).map(_.location.tenant) mustBe Some(there.tenant)
          val other = stored(clientId).get.copy(location = here, clientName = "other", metadata = Map("other" -> "yes"))
          OIDCThirdPartyApiKeyConfig.usableOn(other, route.legacy) mustBe false
          env.datastores.apiKeyDataStore.set(other)(using env.otoroshiExecutionContext, env).futureValue
          call() mustBe 200
          stored(clientId).map(_.clientName) mustBe Some("other")
        }
      }
    }

    "still be the one written in the default organization before, with what was changed in it" in {
      withModule("consumers-moved") { module =>
        Seq(OIDCThirdPartyApiKeyConfigMode.Persistent, OIDCThirdPartyApiKeyConfigMode.Hybrid).foreach { mode =>
          val id       = s"consumers-moved-${mode.name.toLowerCase}"
          val clientId = s"$id-${module.id}-jane"
          withRoute(id, there, Seq(validator(module, local = true, mode))) { route =>
            def call(): Int             = get(id, headers = Seq("Authorization" -> token("one")))
            def write(key: ApiKey): Unit =
              env.datastores.apiKeyDataStore.set(key)(using env.otoroshiExecutionContext, env).futureValue
            val before                  = ApiKey(
              clientId = clientId,
              clientSecret = "secret",
              clientName = "changed",
              authorizedEntities = Seq(RouteIdentifier(route.id)),
              enabled = false,
              allowClientIdOnly = true,
              dailyQuota = 0L,
              location = here,
              metadata = Map("desc" -> route.id, "auth" -> module.id, "sub" -> "jane")
            )
            withClue(s"$mode ") {
              // nobody can call with this one: the quota that was written for jane applies (a refused token is a 400)
              write(before)
              call() mustBe 400
              stored(clientId).map(_.clientName) mustBe Some("changed")
              stored(clientId).map(_.dailyQuota) mustBe Some(0L)
              // it is in the organization of the route from now on when the plugin writes the apikeys
              val tenant = if (mode == OIDCThirdPartyApiKeyConfigMode.Persistent) there.tenant else here.tenant
              stored(clientId).map(_.location.tenant) mustBe Some(tenant)
              // the ones of something else are not used, and stay as they are
              Seq(
                before.copy(metadata = before.metadata + ("sub" -> "paul")),
                before.copy(metadata = before.metadata + ("auth" -> "another")),
                before.copy(metadata = before.metadata + ("desc" -> "another")),
                before.copy(metadata = Map.empty),
                before.copy(authorizedEntities = Seq(RouteIdentifier("another"))),
                before.copy(location = EntityLocation(TenantId("another"), Seq(TeamId("default"))))
              ).foreach { other =>
                write(other)
                call() mustBe 200
                stored(clientId).map(_.location) mustBe Some(other.location)
              }
            }
          }
        }
      }
    }
  }
}
