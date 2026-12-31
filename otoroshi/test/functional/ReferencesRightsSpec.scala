package functional

import otoroshi.auth.{AuthModuleConfig, BasicAuthModuleConfig, SessionCookieValues}
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.security.IdGenerator
import otoroshi.ssl.Cert
import otoroshi.utils.syntax.implicits.*
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.readableAsString
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import scala.concurrent.duration.*

// the entities of the other organizations an admin can name in what it writes:
// sbt "testOnly functional.ReferencesRightsSpec"
class ReferencesRightsSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration.empty

  private given otoroshi.env.Env                   = env
  private given scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  private val routes       = "/apis/proxy.otoroshi.io/v1/routes"
  private val apikeys      = "/apis/apim.otoroshi.io/v1/apikeys"
  private val certificates = "/apis/pki.otoroshi.io/v1/certificates"
  private val verifiers    = "/apis/security.otoroshi.io/v1/jwt-verifiers"
  private val drafts       = "/apis/proxy.otoroshi.io/v1/drafts"

  private def at(tenant: String, team: String = "default"): EntityLocation = EntityLocation(TenantId(tenant), Seq(TeamId(team)))

  private def admin(rights: String): ApiKey = {
    val apikey = ApiKey(
      clientId = IdGenerator.token(16),
      clientSecret = IdGenerator.token(64),
      clientName = "admin",
      authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
      metadata = Map(ApiKey.accessRightsMetadataKey -> rights)
    )
    createOtoroshiApiKey(apikey).futureValue
    apikey
  }

  private lazy val everything = admin("""[{"tenant":"*:rw","teams":["*:rw"]}]""")
  private lazy val one        = admin("""[{"tenant":"one:rw","teams":["default:rw"]}]""")
  private lazy val both       =
    admin("""[{"tenant":"one:rw","teams":["default:rw"]},{"tenant":"two:r","teams":["default:r"]},{"tenant":"default:r","teams":["*:r"]}]""")

  private def write(as: ApiKey, method: String, path: String, body: JsValue): Boolean = {
    val resp = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(
        "Host"                   -> "otoroshi-api.oto.tools",
        "Content-Type"           -> (if (path.endsWith("/_bulk")) "application/x-ndjson" else "application/json"),
        "Otoroshi-Tenant"        -> "one",
        "Otoroshi-Client-Id"     -> as.clientId,
        "Otoroshi-Client-Secret" -> as.clientSecret
      )
      .withMethod(method)
      .withBody(body.stringify)
      .execute()
      .futureValue
    withClue(s"$method $path: ${resp.body[String].take(300)} - ")(resp.status must (be(200) or be(201) or be(401) or be(403)))
    resp.status == 200 || resp.status == 201
  }

  private def route(id: String, location: EntityLocation, plugins: (String, JsObject)*): NgRoute = NgFakeRoute.route(id).copy(
    location = location,
    groups = Seq("default"),
    frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"$id.oto.tools"))),
    plugins = NgPlugins(plugins.map { case (plugin, config) => NgPluginInstance(plugin = plugin, config = NgPluginInstanceConfig(config)) })
  )

  private def client(id: String, certs: Seq[String] = Seq.empty, trusted: Seq[String] = Seq.empty): NgRoute = {
    val route = this.route(id, at("one"))
    route.copy(backend =
      route.backend.copy(targets =
        Seq(
          NgTarget(
            id = "target",
            hostname = "127.0.0.1",
            port = 443,
            tls = true,
            tlsConfig = NgTlsConfig(certs = certs, trustedCerts = trusted, enabled = true)
          )
        )
      )
    )
  }

  private def apikey(id: String, entities: EntityIdentifier*): ApiKey =
    ApiKey(clientId = id, clientSecret = IdGenerator.token(32), clientName = id, authorizedEntities = entities, location = at("one"))

  private val here       = route("route-one", at("one"))
  private val otherTeam  = route("route-one-other-team", at("one", "other"))
  private val there      = route("route-two", at("two"))
  private val everywhere = route("route-everywhere", at("*"))

  private def module(id: String, location: EntityLocation): AuthModuleConfig =
    BasicAuthModuleConfig(
      id = id,
      name = id,
      desc = id,
      clientSideSessionEnabled = true,
      sessionCookieValues = SessionCookieValues(),
      sessionMaxAge = 100,
      userValidators = Seq.empty,
      remoteValidators = Seq.empty,
      tags = Seq.empty,
      metadata = Map.empty,
      allowedUsers = Seq.empty,
      deniedUsers = Seq.empty,
      location = location
    )

  private lazy val setup: Unit = {
    Seq(here, otherTeam, there, everywhere).foreach(r => env.datastores.routeDataStore.set(r).futureValue)
    Seq(module("module-one", at("one")), module("module-two", at("two")), module("module-everywhere", at("*")))
      .foreach(m => env.datastores.authConfigsDataStore.set(m).futureValue)
    // an apikey and a route that already name what is in another organization
    env.datastores.apiKeyDataStore.set(apikey("already-there", RouteIdentifier(there.id))).futureValue
    env.datastores.routeDataStore.set(client("client-already-there", certs = Seq(Cert.OtoroshiClient))).futureValue
    env.datastores.certificatesDataStore.set(certificate("cert-already-there", Some(Cert.OtoroshiIntermediateCA))).futureValue
    Seq(everything, one, both)
    await(12.seconds)
  }

  private def certificate(id: String, caRef: Option[String]): Cert =
    env.datastores.certificatesDataStore
      .findById(Cert.OtoroshiClient)
      .futureValue
      .get
      .copy(id = id, name = id, caRef = caRef, location = at("one"))

  "the author of an apikey" should {
    "only authorize it on what it can read" in {
      setup
      write(one, "POST", apikeys, apikey("k1", RouteIdentifier(here.id), RouteIdentifier(otherTeam.id), RouteIdentifier(everywhere.id)).json) mustBe true
      write(one, "POST", apikeys, apikey("k2", RouteIdentifier("not-written-yet")).json) mustBe true
      Seq(
        RouteIdentifier(there.id),
        ServiceDescriptorIdentifier(there.id),
        ApiIdentifier(there.id),
        RouteCompositionIdentifier(there.id),
        ServiceGroupIdentifier("default")
      ).foreach { entity =>
        withClue(s"${entity.str}: ") {
          write(one, "POST", apikeys, apikey("k3", RouteIdentifier(here.id), entity).json) mustBe false
          write(one, "POST", s"$apikeys/_bulk", apikey("k3", entity).json)
          env.datastores.apiKeyDataStore.findById("k3").futureValue mustBe None
          write(one, "POST", "/api/apikeys", apikey("k3", entity).json) mustBe false
          write(one, "POST", s"/api/routes/${here.id}/apikeys", apikey("k3", entity).json) mustBe false
        }
      }
      write(both, "POST", apikeys, apikey("k4", RouteIdentifier(there.id), ServiceGroupIdentifier("default")).json) mustBe true
      write(everything, "POST", apikeys, apikey("k5", RouteIdentifier(there.id)).json) mustBe true
    }
    "keep what is already there" in {
      setup
      val before = env.datastores.apiKeyDataStore.findById("already-there").futureValue.get
      write(one, "PUT", s"$apikeys/already-there", before.copy(clientName = "changed").json) mustBe true
      write(one, "PUT", s"$apikeys/already-there", before.copy(authorizedEntities = before.authorizedEntities :+ ServiceGroupIdentifier("default")).json) mustBe false
      write(one, "PATCH", s"$apikeys/already-there", Json.arr(Json.obj("op" -> "add", "path" -> "/authorizedEntities/-", "value" -> "group_default"))) mustBe false
      write(one, "DELETE", s"$apikeys/already-there", JsNull) mustBe true
    }
    "start with what it can authorize it on" in {
      setup
      def template(as: ApiKey, tenant: String): Seq[String] = ws
        .url(s"http://127.0.0.1:$port/api/apikeys/_template")
        .withHttpHeaders(
          "Host"                   -> "otoroshi-api.oto.tools",
          "Otoroshi-Tenant"        -> tenant,
          "Otoroshi-Client-Id"     -> as.clientId,
          "Otoroshi-Client-Secret" -> as.clientSecret
        )
        .get()
        .futureValue
        .json
        .select("authorizedEntities")
        .as[Seq[String]]
      template(one, "one") mustBe Seq.empty
      template(both, "one") mustBe Seq("group_default")
      template(everything, "one") mustBe Seq("group_default")
      template(admin("""[{"tenant":"default:rw","teams":["default:rw"]}]"""), "default") mustBe Seq("group_default")
    }
    "not have it sign with the key pair of another organization" in {
      setup
      write(one, "POST", apikeys, apikey("k6").copy(metadata = Map("jwt-sign-keypair" -> Cert.OtoroshiIntermediateCA)).json) mustBe false
      write(one, "POST", apikeys, apikey("k7").copy(metadata = Map("jwt-sign-keypair" -> Cert.OtoroshiJwtSigning)).json) mustBe true
    }
  }

  "the author of a route" should {
    "only use the certificates it can read" in {
      setup
      val dn = env.proxyState.certificate(Cert.OtoroshiClient).get.certificate.get.getSubjectX500Principal.getName
      write(one, "POST", routes, client("c1", certs = Seq(Cert.OtoroshiClient)).json) mustBe false
      write(one, "POST", routes, client("c2", certs = Seq(dn)).json) mustBe false
      write(one, "POST", routes, client("c3", certs = Seq("${vault://env/A_CERT}")).json) mustBe false
      // a trusted certificate gives nothing, neither does a group
      write(one, "POST", routes, client("c4", trusted = Seq(Cert.OtoroshiCA)).json) mustBe true
      write(both, "POST", routes, client("c5", certs = Seq(Cert.OtoroshiClient)).json) mustBe true
      val before = env.datastores.routeDataStore.findById("client-already-there").futureValue.get
      write(one, "PUT", s"$routes/${before.id}", before.copy(name = "changed").json) mustBe true
      write(one, "PUT", s"/api/routes/${before.id}", before.copy(name = "changed again").json) mustBe true
    }
    "only use the auth modules it can read" in {
      setup
      val plugin = NgPluginHelper.pluginId[OAuth2AuthModuleCaller]
      write(one, "POST", routes, route("a1", at("one"), plugin -> Json.obj("ref" -> "module-one")).json) mustBe true
      write(one, "POST", routes, route("a2", at("one"), plugin -> Json.obj("ref" -> "module-everywhere")).json) mustBe true
      write(one, "POST", routes, route("a3", at("one"), plugin -> Json.obj("ref" -> "module-two")).json) mustBe false
      write(one, "POST", "/api/routes", route("a4", at("one"), plugin -> Json.obj("ref" -> "module-two")).json) mustBe false
      write(
        one,
        "POST",
        drafts,
        Json.obj(
          "_loc"        -> at("one").json,
          "id"          -> "route_draft",
          "name"        -> "draft",
          "description" -> "draft",
          "kind"        -> "route",
          "content"     -> route("route_draft", at("one"), plugin -> Json.obj("ref" -> "module-two")).json
        )
      ) mustBe false
    }
    "use the plugins with their default configuration" in {
      setup
      write(one, "POST", routes, route("d1", at("one"), NgPluginHelper.pluginId[NgClientCredentials] -> NgClientCredentialsConfig().json.as[JsObject]).json) mustBe true
    }
  }

  "the author of a certificate or a verifier" should {
    "not have it signed by the authority of another organization" in {
      setup
      write(one, "POST", certificates, certificate("cert-1", None).json) mustBe true
      write(one, "POST", certificates, certificate("cert-2", Some(Cert.OtoroshiIntermediateCA)).json) mustBe false
      // the one that is already signed by it stays, for the same names
      val before = env.datastores.certificatesDataStore.findById("cert-already-there").futureValue.get
      write(one, "PUT", s"$certificates/${before.id}", before.copy(name = "changed").json) mustBe true
      val other  = env.datastores.certificatesDataStore.findById(Cert.OtoroshiJwtSigning).futureValue.get
      write(one, "PUT", s"$certificates/${before.id}", before.copy(chain = other.chain, privateKey = other.privateKey).json) mustBe false
    }
    "not sign with the key pair of another organization" in {
      setup
      def verifier(id: String, cert: String): JsValue = GlobalJwtVerifier(
        id = id,
        name = id,
        desc = id,
        strict = true,
        source = InHeader("X-Token"),
        algoSettings = RSAKPAlgoSettings(256, cert),
        strategy = PassThrough(VerificationSettings()),
        location = at("one")
      ).asJson
      write(one, "POST", verifiers, verifier("v1", Cert.OtoroshiJwtSigning)) mustBe false
      write(one, "POST", verifiers, verifier("v2", "cert-already-there")) mustBe true
    }
  }
}
