package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import otoroshi.models.*
import otoroshi.next.models.NgPluginInstance
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{ApikeyCalls, OverrideHost}
import otoroshi.next.models.NgRoute
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.ssl.pki.models.GenCsrQuery
import otoroshi.utils.http.Audiences
import play.api.Configuration
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest

import java.security.interfaces.{ECPrivateKey, ECPublicKey, RSAPrivateKey, RSAPublicKey}
import scala.concurrent.duration.DurationInt

trait ApikeyTokensSpecBase extends PluginsTestSpecBase {

  protected def certificate(name: String, tenant: String): Cert = {
    val cert = env.pki
      .genSelfSignedCert(GenCsrQuery(hosts = Seq(s"$name.oto.tools"), subject = Some(s"CN=$name")))
      .futureValue
      .toOption
      .get
      .toCert
      .copy(id = name, name = name, location = EntityLocation(TenantId(tenant), Seq(TeamId("default"))))
      .enrich()
    cert.save()(using env.otoroshiExecutionContext, env).futureValue mustBe true
    var waited = 0
    while (!DynamicSSLEngineProvider.certificates.contains(name) && waited < 60) {
      await(250.millis)
      waited += 1
    }
    DynamicSSLEngineProvider.certificates.contains(name) mustBe true
    cert
  }

  protected def token(apikey: ApiKey, cert: Cert, audiences: String*): String =
    tokenWithKid(apikey, cert, Some(cert.id), audiences*)

  protected def tokenWithKid(apikey: ApiKey, cert: Cert, kid: Option[String], audiences: String*): String = {
    val keys = cert.cryptoKeyPair
    JWT
      .create()
      .withKeyId(kid.orNull)
      .withClaim("clientId", apikey.clientId)
      .withAudience(audiences*)
      .sign(
        Algorithm.RSA256(keys.getPublic.asInstanceOf[RSAPublicKey], keys.getPrivate.asInstanceOf[RSAPrivateKey])
      )
  }

  protected def keyPairOf(apikey: ApiKey, cert: Cert): Option[String] =
    ApiKeyHelper.jwtKeyPairOf(apikey, JWT.decode(token(apikey, cert)))(using env).map(_.id)

  protected def defaultKeyPair(): Cert = {
    var waited = 0
    while (!DynamicSSLEngineProvider.certificates.contains(Cert.OtoroshiJwtSigning) && waited < 120) {
      await(250.millis)
      waited += 1
    }
    DynamicSSLEngineProvider.certificates(Cert.OtoroshiJwtSigning)
  }

  protected def withApikey[A](id: String)(f: (NgRoute, ApiKey) => A): A = {
    val route  = createRouteWithExternalTarget(
      Seq(
        NgPluginInstance(plugin = NgPluginHelper.pluginId[OverrideHost]),
        NgPluginInstance(plugin = NgPluginHelper.pluginId[ApikeyCalls])
      ),
      id = id
    ).futureValue
    val apikey = ApiKey(
      clientId = id,
      clientSecret = "secret",
      clientName = id,
      authorizedEntities = Seq(RouteIdentifier(route.id))
    )
    createOtoroshiApiKey(apikey).futureValue
    try f(route, apikey)
    finally {
      deleteOtoroshiApiKey(apikey).futureValue
      deleteOtoroshiRoute(route).futureValue
    }
  }

  protected def call(route: NgRoute, token: String, path: String): Int = ws
    .url(s"http://127.0.0.1:$port$path")
    .withHttpHeaders("Host" -> route.frontend.domains.head.domain, "Otoroshi-Token" -> token)
    .get()
    .futureValue
    .status
}

// the tokens signed for an apikey: sbt "testOnly functional.ApikeyTokensSpec"
class ApikeyTokensSpec extends ApikeyTokensSpecBase {

  private val apikey = ApiKey(
    clientId = "apikey-tokens",
    clientSecret = "secret",
    clientName = "apikey-tokens",
    authorizedEntities = Seq(ServiceGroupIdentifier("default")),
    location = EntityLocation(TenantId("apikey-tenant"), Seq(TeamId("default")))
  )

  private def named(key: ApiKey, cert: Cert): ApiKey =
    key.copy(metadata = key.metadata + ("jwt-sign-keypair" -> cert.id))

  "The key pair of the token of an apikey" should {

    "come from the tenant of the apikey or from the default one, unless the apikey names it" in {
      val default = certificate("apikey-tokens-default", "default")
      val same    = certificate("apikey-tokens-same", "apikey-tenant")
      val other   = certificate("apikey-tokens-other", "other-tenant")
      keyPairOf(apikey, default) mustBe Some(default.id)
      keyPairOf(apikey, same) mustBe Some(same.id)
      keyPairOf(apikey, other) must not be Some(other.id)
      keyPairOf(named(apikey, other), other) mustBe Some(other.id)
      keyPairOf(named(apikey, other), default) mustBe None
    }

    "be the default one of otoroshi when nothing else gives it" in {
      val default                                                   = defaultKeyPair()
      val other                                                     = certificate("apikey-tokens-elsewhere", "other-tenant")
      def keyPair(key: ApiKey, kid: Option[String]): Option[String] =
        ApiKeyHelper.jwtKeyPairOf(key, JWT.decode(tokenWithKid(key, default, kid)))(using env).map(_.id)
      Seq(None, Some("unknown"), Some(other.id), Some(default.id)).foreach { kid =>
        withClue(s"$kid ") {
          keyPair(apikey, kid) mustBe Some(default.id)
          keyPair(env.backOfficeApiKey, kid) mustBe None
        }
      }
      // an apikey that names a key pair only uses this one, even if it does not exist
      keyPair(named(apikey, other), None) mustBe Some(other.id)
      keyPair(named(apikey, other), Some("unknown")) mustBe None
      keyPair(apikey.copy(metadata = Map("jwt-sign-keypair" -> "unknown")), None) mustBe None
      // the tokens it cannot verify are left alone
      val hmac = JWT.create().withClaim("clientId", apikey.clientId).sign(Algorithm.HMAC256("secret"))
      ApiKeyHelper.jwtKeyPairOf(apikey, JWT.decode(hmac))(using env) mustBe None
    }

    "be named by the apikeys of the admin api" in {
      val cert = certificate("apikey-tokens-admin", "default")
      Seq(
        env.backOfficeApiKey,
        apikey.copy(authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroupId))),
        apikey.copy(authorizedEntities = Seq(RouteIdentifier(env.backOfficeServiceId)))
      ).foreach { key =>
        keyPairOf(key, cert) mustBe None
        keyPairOf(named(key, cert), cert) mustBe Some(cert.id)
      }
    }
  }

  "The audience of a token" should {

    def request(uri: String, host: String = "api.oto.tools"): RequestHeader =
      FakeRequest("GET", uri).withHeaders("Host" -> host)

    def matches(audience: String, uri: String = "/", host: String = "api.oto.tools"): Boolean =
      Audiences.matches(audience, request(uri, host))(using env)

    "be the host of the request" in {
      matches("http://api.oto.tools") mustBe true
      matches("HTTP://API.oto.tools/", "/users?a=b") mustBe true
      matches("http://api.oto") mustBe false
      matches("http://api") mustBe false
      matches("http://api.oto.tools.other.org") mustBe false
      matches("http://someone@api.oto.tools") mustBe false
      matches("https://api.oto.tools") mustBe false
      matches("http://[::1]", host = "[::1]:8080") mustBe true
      Seq("", "api.oto.tools", "/", "http:", "http://", "//api.oto.tools", "my-client").foreach { audience =>
        withClue(s"'$audience' ") { matches(audience) mustBe false }
      }
    }

    "only look at the port it gives" in {
      matches("http://api.oto.tools", host = "api.oto.tools:8080") mustBe true
      matches("http://api.oto.tools:8080", host = "api.oto.tools:8080") mustBe true
      matches("http://api.oto.tools:80", host = "api.oto.tools") mustBe true
      matches("http://api.oto.tools:80", host = "api.oto.tools:8080") mustBe false
      matches("http://api.oto.tools:808", host = "api.oto.tools:8080") mustBe false
    }

    "hold the path of the request" in {
      matches("http://api.oto.tools/users", "/users") mustBe true
      matches("http://api.oto.tools/users", "/users?page=1") mustBe true
      matches("http://api.oto.tools/users", "/users/1") mustBe true
      matches("http://api.oto.tools/users/", "/users/1") mustBe true
      matches("http://api.oto.tools/caf%c3%a9", "/caf%C3%A9/1") mustBe true
      matches("http://api.oto.tools/users", "/users-admin") mustBe false
      matches("http://api.oto.tools/users", "/") mustBe false
      matches("http://api.oto.tools/users", "/users/../admin") mustBe false
      matches("http://api.oto.tools/users", "/users/%2e%2e/admin") mustBe false
      matches("http://api.oto.tools/users", "/users/..;a=b/admin") mustBe false
      matches("http://api.oto.tools/users?a=b", "/users?a=b") mustBe true
      matches("http://api.oto.tools/users?a=b", "/users?a=bc") mustBe false
    }
  }

  "A route" should {

    "take the tokens made for its url only" in {
      withApikey("apikey-tokens-route") { (route, key) =>
        val cert   = certificate("apikey-tokens-route", "default")
        val domain = route.frontend.domains.head.domain
        call(route, token(key, cert), "/api") mustBe 200
        call(route, token(key, cert, "my-client"), "/api") mustBe 200
        call(route, token(key, cert, s"http://$domain/api"), "/api") mustBe 200
        call(route, token(key, cert, "http://other.oto.tools", s"http://$domain"), "/api") mustBe 200
        call(route, token(key, cert, "my-client", "http://other.oto.tools"), "/api") must not be 200
        call(route, token(key, cert, s"http://$domain/ap"), "/api") must not be 200
        call(route, token(key, cert, s"http://${domain.dropRight(1)}"), "/api") must not be 200
        call(route, token(key, cert), "/.well-known/otoroshi/me") mustBe 200
      }
    }

    "take the tokens signed with the default key pair, whatever their kid" in {
      withApikey("apikey-tokens-fallback") { (route, key) =>
        val default = defaultKeyPair()
        val other   = certificate("apikey-tokens-fallback", "other-tenant")
        val ec      = java.security.KeyPairGenerator.getInstance("EC")
        ec.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"))
        val ecKeys  = ec.generateKeyPair()
        val ecToken = JWT
          .create()
          .withClaim("clientId", key.clientId)
          .sign(
            Algorithm.ECDSA256(ecKeys.getPublic.asInstanceOf[ECPublicKey], ecKeys.getPrivate.asInstanceOf[ECPrivateKey])
          )
        val secret  = JWT.create().withClaim("clientId", key.clientId).sign(Algorithm.HMAC256(key.clientSecret))
        Seq("/api", "/.well-known/otoroshi/me").foreach { path =>
          withClue(s"$path ") {
            call(route, tokenWithKid(key, default, None), path) mustBe 200
            call(route, tokenWithKid(key, default, Some("unknown")), path) mustBe 200
            call(route, secret, path) mustBe 200
            // signed with something else
            Seq(tokenWithKid(key, other, None), tokenWithKid(key, other, Some("unknown")), token(key, other), ecToken)
              .map(token => call(route, token, path))
              .foreach(status => status must (be >= 400 and be < 500))
          }
        }
      }
    }
  }
}

// sbt "testOnly functional.ApikeyPinnedTokensSpec"
class ApikeyPinnedTokensSpec extends ApikeyTokensSpecBase {

  override def configurationSpec: Configuration = Configuration(
    "otoroshi.options.apikeyJwtPinnedKeyPairOnly" -> true
  )

  "An instance that asks for named key pairs" should {

    "ask for them wherever the token of an apikey is read" in {
      withApikey("apikey-pinned-tokens") { (route, key) =>
        val cert = certificate("apikey-pinned-tokens", "default")
        call(route, tokenWithKid(key, defaultKeyPair(), None), "/api") must not be 200
        call(route, token(key, cert), "/api") must not be 200
        call(route, token(key, cert), "/.well-known/otoroshi/me") must not be 200
        val named = key.copy(metadata = Map("jwt-sign-keypair" -> cert.id))
        env.datastores.apiKeyDataStore.set(named)(using env.otoroshiExecutionContext, env).futureValue
        await(3.seconds)
        call(route, token(key, cert), "/api") mustBe 200
        call(route, token(key, cert), "/.well-known/otoroshi/me") mustBe 200
      }
    }
  }
}
