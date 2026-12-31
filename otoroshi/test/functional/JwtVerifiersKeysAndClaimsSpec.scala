package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.nimbusds.jose.jwk.KeyType
import org.apache.pekko.http.scaladsl.model.HttpRequest
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*

import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.security.{KeyPair, KeyPairGenerator}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*
import scala.jdk.OptionConverters.*

// the keys of a jwks url and the claims a verifier renames: sbt "testOnly functional.JwtVerifiersKeysAndClaimsSpec"
class JwtVerifiersKeysAndClaimsSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private def keyPair(): KeyPair = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    generator.generateKeyPair()
  }

  private def jwks(pair: KeyPair): String = Json
    .obj(
      "keys" -> Json.arr(
        Json.parse(
          new com.nimbusds.jose.jwk.RSAKey.Builder(pair.getPublic.asInstanceOf[RSAPublicKey]).keyID("key").build().toJSONString
        )
      )
    )
    .stringify

  private def header(request: HttpRequest, name: String): Option[String] =
    request.getHeader(name).toScala.map(_.value())

  private def withServer[A](answer: HttpRequest => (Int, String))(f: String => A): A = {
    val server = TargetService
      .full(None, "/", "application/json", req => { val (status, body) = answer(req); (status, body, List.empty) })
      .await()
    try f(s"http://127.0.0.1:${server.port}/")
    finally server.stop()
  }

  private def settings(url: String, headers: Map[String, String] = Map.empty, ttl: FiniteDuration = 1.hour) =
    JWKSAlgoSettings(url, headers, 2.seconds, ttl, KeyType.RSA, None, MtlsConfig.default)

  // whether a token signed with a key is accepted
  private def accepts(settings: JWKSAlgoSettings, pair: KeyPair): Boolean = {
    val token = JWT.create().withSubject("me").sign(Algorithm.RSA256(null, pair.getPrivate.asInstanceOf[RSAPrivateKey]))
    settings
      .asAlgorithmF(InputMode("RS256", Some("key")))(using env, env.otoroshiExecutionContext)
      .futureValue
      .exists(algo => scala.util.Try(JWT.require(algo).build().verify(token)).isSuccess)
  }

  "the keys of a jwks url" should {
    "be the ones given for the settings of the verifier" in {
      val first  = keyPair()
      val second = keyPair()
      withServer(req => (200, jwks(if (header(req, "x-tenant").contains("second")) second else first))) { url =>
        val one = settings(url)
        val two = settings(url, headers = Map("x-tenant" -> "second"))
        accepts(two, second) mustBe true
        accepts(one, first) mustBe true
        accepts(one, second) mustBe false
        accepts(two, first) mustBe false
      }
    }
    "be fetched once for the same settings" in {
      val pair  = keyPair()
      val calls = new AtomicInteger(0)
      withServer { _ => calls.incrementAndGet(); (200, jwks(pair)) } { url =>
        (1 to 5).foreach(_ => accepts(settings(url), pair) mustBe true)
        calls.get() mustBe 1
        accepts(settings(url, ttl = 2.hours), pair) mustBe true
        calls.get() mustBe 2
      }
    }
    "be fetched again soon after a failure" in {
      val pair   = keyPair()
      val status = new AtomicInteger(500)
      val calls  = new AtomicInteger(0)
      withServer { _ => calls.incrementAndGet(); (status.get(), jwks(pair)) } { url =>
        accepts(settings(url), pair) mustBe false
        status.set(200)
        // not at each call
        accepts(settings(url), pair) mustBe false
        calls.get() mustBe 1
        await(5500.millis)
        accepts(settings(url), pair) mustBe true
        calls.get() mustBe 2
      }
    }
    "be kept when a new fetch fails" in {
      val pair   = keyPair()
      val status = new AtomicInteger(200)
      withServer(_ => (status.get(), jwks(pair))) { url =>
        val short = settings(url, ttl = 500.millis)
        accepts(short, pair) mustBe true
        status.set(500)
        await(1.second)
        accepts(short, pair) mustBe false // the call that fails to refresh them
        status.set(200)
        accepts(short, pair) mustBe true
      }
    }
  }

  "a claim renamed by a verifier" should {
    // the claims the backend gets for the ones of the caller
    def received(input: AlgoSettings, sign: Algorithm, claims: JsObject): JsObject = {
      val seen     = new AtomicReference[String]()
      val verifier = GlobalJwtVerifier(
        id = IdGenerator.uuid,
        name = "rename",
        desc = "rename",
        strict = true,
        source = InHeader(name = "x-token"),
        algoSettings = input,
        strategy = Transform(
          verificationSettings = VerificationSettings(Map("iss" -> "me")),
          transformSettings = TransformSettings(
            location = InHeader(name = "x-token"),
            mappingSettings = MappingSettings(
              map = Map("name" -> "display_name", "profile" -> "details", "level" -> "rank"),
              values = Json.obj("from" -> "${token.iss}", "host" -> "${req.host}")
            )
          ),
          algoSettings = HSAlgoSettings(256, "output")
        )
      )
      createOtoroshiVerifier(verifier).futureValue
      withServer { req => header(req, "x-token").foreach(seen.set); (200, "{}") } { url =>
        val id    = IdGenerator.token(8).toLowerCase
        val base  = NgFakeRoute.route(id)
        val route = base.copy(
          frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
          backend = base.backend.copy(
            targets = Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = java.net.URI.create(url).getPort, tls = false)),
            root = "/"
          ),
          plugins = NgPlugins(
            Seq(
              NgPluginInstance(
                NgPluginHelper.pluginId[JwtVerification],
                config = NgPluginInstanceConfig(NgJwtVerificationConfig(verifiers = Seq(verifier.id)).json.as[JsObject])
              )
            )
          )
        )
        createOtoroshiRoute(route).futureValue
        val token = JWT.create().withKeyId("key").withPayload((claims ++ Json.obj("iss" -> "me")).stringify).sign(sign)
        try {
          ws.url(s"http://127.0.0.1:$port/")
            .withHttpHeaders("Host" -> s"$id.oto.tools", "x-token" -> token)
            .get()
            .futureValue
            .status mustBe 200
        } finally {
          deleteOtoroshiRoute(route).futureValue
          deleteOtoroshiVerifier(verifier).futureValue
        }
      }
      Json.parse(java.util.Base64.getUrlDecoder.decode(JWT.decode(seen.get()).getPayload)).as[JsObject]
    }

    val claims = Json.obj(
      "name"    -> "${req.method} ${config.app.domain}",
      "profile" -> Json.obj("bio" -> "${req.method}", "links" -> Json.arr("${req.host}")),
      "level"   -> "42"
    )

    def check(result: JsObject): Unit = {
      (result \ "display_name").as[JsValue] mustBe (claims \ "name").as[JsValue]
      (result \ "details").as[JsValue] mustBe (claims \ "profile").as[JsValue]
      (result \ "rank").as[JsValue] mustBe (claims \ "level").as[JsValue]
      result.keys must not contain "name"
      // the values of the verifier are expressions
      (result \ "from").as[String] mustBe "me"
      (result \ "host").as[String] must endWith("oto.tools")
    }

    "keep its value" in {
      check(received(HSAlgoSettings(256, "input"), Algorithm.HMAC256("input"), claims))
    }
    "keep its value when the keys have to be fetched" in {
      val pair = keyPair()
      withServer(_ => (200, jwks(pair))) { url =>
        check(received(settings(url), Algorithm.RSA256(null, pair.getPrivate.asInstanceOf[RSAPrivateKey]), claims))
      }
    }
  }
}
