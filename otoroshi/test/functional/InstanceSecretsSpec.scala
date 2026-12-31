package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
import otoroshi.el.{GlobalExpressionLanguage, InstanceValues}
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.{AdditionalHeadersIn, NgHeaderValuesConfig}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.workflow.{ConfigReadFunction, EnvGetFunction}
import otoroshi.security.IdGenerator
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.workflow.{WorkFlowEl, WorkFlowTaskContext}
import play.api.Configuration
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.writeableOf_String

import java.util.concurrent.atomic.AtomicReference
import scala.collection.concurrent.TrieMap

object InstanceSecretsSpec {

  // an environment variable every machine has, used as a secret of the configuration
  val variable: String      = "PATH"
  val variableValue: String = sys.env(variable)
  // and one that is not a secret
  val other: String         = sys.env.keys.find(k => k == "HOME" || k == "USER").get

  val configuration: Configuration = Configuration(
    ConfigFactory
      .parseString("""
        |otoroshi.secret = "the-secret-of-the-instance"
        |app.claim.sharedKey = "the-shared-key-of-the-instance"
        |app.pg.password = "short"
        |app.redis.lettuce.uri = "redis://user:the-password@localhost:6379"
        |otoroshi.cluster.worker.name = "a-worker"
        |otoroshi.vaults.other { type = "http", url = "http://127.0.0.1:1", headers { foo = "bar" } }
        |otoroshi.vaults.prefixed { type = "env", prefix = "HO" }
        |otoroshi.vaults.rooted { type = "local", root = "apps/one" }
        |my.app { password = "mine", port = 1234, enabled = true, copy = "the-secret-of-the-instance" }
        |""".stripMargin)
      .withValue("app.s3db.secret", ConfigValueFactory.fromAnyRef(variableValue))
      .resolve()
  )
}

// what the entities read from the instance: sbt "testOnly functional.InstanceSecretsSpec"
class InstanceSecretsSpec extends PluginsTestSpecBase {

  import InstanceSecretsSpec.*

  override def configurationSpec: Configuration = InstanceSecretsSpec.configuration

  private given otoroshi.env.Env                 = env
  private given scala.concurrent.ExecutionContext = env.otoroshiExecutionContext

  private def el(expr: String): String = GlobalExpressionLanguage.applyOutsideContext(expr, env)

  private def vault(ref: String): String = env.vaults.fillSecretsAsync("an-entity", ref).futureValue

  private def oldWorkflow(expr: String): String = WorkFlowEl(
    expr,
    WorkFlowTaskContext(Json.obj(), new TrieMap(), new TrieMap(), new AtomicReference[JsValue](Json.obj())),
    env
  )

  private val secrets = Seq(
    "otoroshi.secret",
    "app.secret",
    "app.claim.sharedKey",
    "otoroshi.claim.sharedKey",
    "\"otoroshi\".\"secret\"",
    "app.pg.password",
    "app.redis.lettuce.uri",
    "app.s3db.secret",
    "app.adminapi.defaultValues.backOfficeApiKeyClientSecret",
    "otoroshi.cluster.leader.clientSecret",
    "play.http.secret.key",
    "otoroshi.vaults.other.url",
    "otoroshi.vaults.other.headers.foo",
    "my.app.copy"
  )

  "the expressions" should {
    "read the configuration" in {
      Seq(el, oldWorkflow).foreach { read =>
        read("${config.app.domain}") mustBe env.domain
        read("${config.otoroshi.cluster.worker.name}") mustBe "a-worker"
        read("${config.otoroshi.headers.request.clientsecret}") mustBe env.Headers.OtoroshiClientSecret
        read("${config.app.hideInitialAdminPassword}") mustBe "false"
        read("${config.my.app.password}") mustBe "mine"
        read("${config.my.app.port}") mustBe "1234"
        read("${config.my.app.enabled}") mustBe "true"
        read("${config.my.app.unknown:foo}") mustBe "foo"
      }
    }
    "not read the secrets of the instance" in {
      Seq(el, oldWorkflow).foreach { read =>
        secrets.foreach { path =>
          withClue(s"$path: ") {
            read(s"$${config.$path}") mustBe s"no-config-$path"
            read(s"$${config.$path:foo}") mustBe "foo"
          }
        }
        read("${config.otoroshi.secret || config.app.domain}") must not include "the-secret-of-the-instance"
      }
    }
    "read the environment variables that are not a secret of the instance" in {
      Seq(el, oldWorkflow).foreach { read =>
        read(s"$${env.$other}") mustBe sys.env(other)
        read(s"$${env.$variable}") mustBe s"no-env-var-$variable"
        read(s"$${env.$variable:foo}") mustBe "foo"
      }
    }
  }

  "the vaults" should {
    "not read the secrets of the instance" in {
      vault(s"$${vault://env/$other}") mustBe sys.env(other)
      val refused = vault(s"$${vault://env/$variable}")
      refused must startWith("not-allowed-")
      // the same one each time, but not one that can be guessed
      vault(s"$${vault://env/$variable}") mustBe refused
      refused must not be vault(s"$${vault://env/${variable.toLowerCase}}")
      vault(s"$${vault://env/$variable || vault://env/$other}") mustBe sys.env(other)
      vault("${vault://env/OTOROSHI_VAULTS_INSTANCES_FOO}") must startWith("not-allowed-")
      vault("${vault://env/AN_UNKNOWN_VARIABLE}") mustBe "not-found"
      env.vaults
        .fillSecretsAsync("otoroshi-config", s"$${vault://env/$variable}", instanceConfiguration = true)
        .futureValue mustBe JsString(variableValue).stringify.substring(1).init
    }
    "keep the prefix and the root of their configuration" in {
      if (sys.env.contains("HOME")) {
        vault("${vault://prefixed/ME}") mustBe sys.env("HOME")
        vault("${vault://prefixed/E?prefix=HOM}") mustBe sys.env("HOME")
        vault("${vault://prefixed/E?prefix=M}") mustBe sys.env("HOME")
        vault("${vault://prefixed/HOME?prefix=}") mustBe "not-found"
      }
      val config = getOtoroshiConfig().futureValue
      val data   = Json.obj("apps" -> Json.obj("one" -> Json.obj("a" -> "1", "sub" -> Json.obj("b" -> "2")), "two" -> Json.obj("a" -> "3")))
      updateOtoroshiConfig(config.copy(env = data)).futureValue
      await(scala.concurrent.duration.DurationInt(3).seconds)
      vault("${vault://rooted/a}") mustBe "1"
      vault("${vault://rooted/b?root=sub}") mustBe "2"
      vault("${vault://rooted/b?root=apps/one/sub}") mustBe "2"
      vault("${vault://rooted/a?root=apps/two}") mustBe "not-found"
      vault("${vault://local/a?root=apps/two}") mustBe "3"
    }
  }

  "the workflows" should {
    "not read the secrets of the instance" in {
      def config(path: String): Option[JsValue] =
        new ConfigReadFunction().call(Json.obj("path" -> path)).futureValue.toOption
      config("otoroshi.cluster.worker.name") mustBe Some(JsString("a-worker"))
      config("my.app.password") mustBe Some(JsString("mine"))
      secrets.filterNot(_.contains("\"")).foreach(path => withClue(s"$path: ") { config(path) mustBe None })
      val whole = Seq("otoroshi", "app", "play", "my").flatMap(config).map(_.stringify).mkString
      whole must include("a-worker")
      Seq("the-secret-of", "the-shared-key", "the-password", "short", "admin-api-apikey-secret").foreach { secret =>
        withClue(s"$secret: ") { whole.contains(s"\"$secret") || whole.contains(s":$secret") mustBe false }
      }
      new EnvGetFunction().call(Json.obj("name" -> other)).futureValue.toOption mustBe Some(JsString(sys.env(other)))
      new EnvGetFunction().call(Json.obj("name" -> variable)).futureValue.toOption mustBe None
    }
  }

  "the signing algorithms" should {
    "still use the shared key of the exchange protocol" in {
      val algo  = HSAlgoSettings(512, "${config.app.claim.sharedKey}").asAlgorithm(OutputMode).get
      val token = JWT.create().withSubject("me").sign(algo)
      JWT.require(Algorithm.HMAC512("the-shared-key-of-the-instance")).build().verify(token).getSubject mustBe "me"
      HSAlgoSettings(512, "${config.my.app.password}").transformValue("${config.my.app.password}") mustBe "mine"
      otoroshiApiCall("GET", "/api/globalconfig").futureValue._2 mustBe 200
    }
  }

  "the secrets" should {
    "be found by their name" in {
      Seq("otoroshi.db.access-key", "app.some.apiToken", "otoroshi.x.client_secret", "pekko.x.password").foreach { path =>
        withClue(s"$path: ") { InstanceValues.isSecretPath(path.split("\\.").toSeq) mustBe true }
      }
      Seq("otoroshi.domain", "my.app.password", "otoroshi.x.keyspace", "app.headers.request.token", "secret").foreach { path =>
        withClue(s"$path: ") { InstanceValues.isSecretPath(path.split("\\.").toSeq) mustBe false }
      }
    }
  }
}

// with the setting that gives them: sbt "testOnly functional.InstanceSecretsAllowedSpec"
class InstanceSecretsAllowedSpec extends PluginsTestSpecBase {

  import InstanceSecretsSpec.*

  override def configurationSpec: Configuration =
    Configuration("otoroshi.elSettings.allowInstanceSecrets" -> true).withFallback(InstanceSecretsSpec.configuration)

  "the secrets of the instance" should {
    "be read when the configuration allows it" in {
      val el = (expr: String) => GlobalExpressionLanguage.applyOutsideContext(expr, env)
      el("${config.otoroshi.secret}") mustBe "the-secret-of-the-instance"
      el("${config.app.claim.sharedKey}") mustBe "the-shared-key-of-the-instance"
      el(s"$${env.$variable}") mustBe variableValue
      env.instanceValues.configurationJson mustBe env.configurationJson
      env.vaults
        .fillSecretsAsync("an-entity", s"$${vault://env/$variable}")(using env.otoroshiExecutionContext)
        .futureValue mustBe JsString(variableValue).stringify.substring(1).init
    }
  }
}

// with a route written by an admin of one organization: sbt "testOnly functional.InstanceSecretsOnRoutesSpec"
class InstanceSecretsOnRoutesSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = InstanceSecretsSpec.configuration

  "the headers a route adds" should {
    "read the configuration without the secrets of the instance" in {
      val seen    = new AtomicReference[Map[String, String]](Map.empty)
      val backend = TargetService
        .full(
          None,
          "/",
          "application/json",
          req => { seen.set(req.headers.map(h => (h.lowercaseName(), h.value())).toMap); (200, "{}", List.empty) }
        )
        .await()
      val admin   = ApiKey(
        clientId = IdGenerator.token(16),
        clientSecret = IdGenerator.token(64),
        clientName = "an admin of one organization",
        authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroup.id)),
        metadata = Map(ApiKey.accessRightsMetadataKey -> """[{"tenant":"one:rw","teams":["*:rw"]}]""")
      )
      createOtoroshiApiKey(admin).futureValue
      val route   = NgFakeRoute.route("instance-values").copy(
        location = EntityLocation(TenantId("one"), Seq(TeamId("default"))),
        frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("instance-values.oto.tools"))),
        backend = NgBackend.empty.copy(targets =
          Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = backend.port, tls = false))
        ),
        plugins = NgPlugins(
          Seq(
            NgPluginInstance(
              plugin = NgPluginHelper.pluginId[AdditionalHeadersIn],
              config = NgPluginInstanceConfig(
                NgHeaderValuesConfig(
                  Map(
                    "x-domain" -> "${config.app.domain}",
                    "x-worker" -> "${config.otoroshi.cluster.worker.name}",
                    "x-secret" -> "${config.otoroshi.secret}",
                    "x-admin"  -> "${config.app.adminapi.defaultValues.backOfficeApiKeyClientSecret}"
                  )
                ).json.as[JsObject]
              )
            )
          )
        )
      )
      ws.url(s"http://127.0.0.1:$port/apis/proxy.otoroshi.io/v1/routes")
        .withHttpHeaders(
          "Host"                   -> "otoroshi-api.oto.tools",
          "Content-Type"           -> "application/json",
          "Otoroshi-Tenant"        -> "one",
          "Otoroshi-Client-Id"     -> admin.clientId,
          "Otoroshi-Client-Secret" -> admin.clientSecret
        )
        .post(Json.stringify(route.json))
        .futureValue
        .status mustBe 201
      await(scala.concurrent.duration.DurationInt(3).seconds)
      ws.url(s"http://127.0.0.1:$port/").withHttpHeaders("Host" -> "instance-values.oto.tools").get().futureValue.status mustBe 200
      backend.stop()
      seen.get().get("x-domain") mustBe Some(env.domain)
      seen.get().get("x-worker") mustBe Some("a-worker")
      seen.get().values.filter(_.contains("the-secret-of-the-instance")) mustBe empty
      seen.get().values.filter(_.contains(env.backOfficeApiKeyClientSecret)) mustBe empty
    }
  }
}

// with the expressions closed: sbt "testOnly functional.InstanceValuesClosedSpec"
class InstanceValuesClosedSpec extends PluginsTestSpecBase {

  override def configurationSpec: Configuration = Configuration(
    "otoroshi.elSettings.allowEnvAccess"          -> false,
    "otoroshi.elSettings.allowConfigAccess"       -> false,
    "otoroshi.elSettings.allowGlobalConfigAccess" -> false
  )

  "the admin api" should {
    "still answer when the expressions cannot read the configuration" in {
      GlobalExpressionLanguage.applyOutsideContext("${config.app.domain}", env) mustBe "bad-expr"
      otoroshiApiCall("GET", "/api/globalconfig").futureValue._2 mustBe 200
    }
  }
}
