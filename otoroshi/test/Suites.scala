import com.typesafe.config.ConfigFactory
import functional.*
import org.scalatest.{BeforeAndAfterAll, Suite, Suites}
import otoroshi.greenscore.GreenScoreTestSpec
import play.api.Configuration
import tools.*

import scala.util.Try

object Configurations {

  val InMemoryConfiguration = Configuration(
    ConfigFactory
      .parseString("""
         |{
         |  app.storage = "inmemory"
         |}
       """.stripMargin)
      .resolve()
  )

  val RedisConfiguration = Configuration(
    ConfigFactory
      .parseString("""
         |{
         |  app.storage = "redis"
         |}
       """.stripMargin)
      .resolve()
  )

  val CassandraNaiveConfiguration = Configuration(
    ConfigFactory
      .parseString("""
         |{
         |  app.storage = "cassandra-naive"
         |}
       """.stripMargin)
      .resolve()
  )

  val CassandraConfiguration = Configuration(
    ConfigFactory
      .parseString("""
                     |{
                     |  app.storage = "cassandra"
                     |}
                   """.stripMargin)
      .resolve()
  )

  val PgConfiguration = Configuration(
    ConfigFactory
      .parseString("""
                     |{
                     |  app.storage = "experimental-pg"
                     |  app.pg.testMode = true
                     |}
       """.stripMargin)
      .resolve()
  )
}

object OtoroshiTests {

  def getNameAndConfig(): (String, Configuration) = {
    Try(Option(System.getenv("TEST_STORE"))).toOption.flatten.getOrElse("inmemory") match {
      case "redis"           => ("Redis", Configurations.RedisConfiguration)
      case "inmemory"        => ("InMemory", Configurations.InMemoryConfiguration)
      case "cassandra-naive" => ("Cassandra Naive", Configurations.CassandraNaiveConfiguration)
      case "cassandra"       => ("Cassandra", Configurations.CassandraConfiguration)
      case "experimental-pg" => ("Experimental PG", Configurations.PgConfiguration)
      case e                 => throw new RuntimeException(s"Bad storage value from conf: $e")
    }
  }

  def getSuites(): Seq[Suite] = {
    val (name, config) = getNameAndConfig()
    val suites         = Seq(
      new BasicSpec,
      new AdminApiSpec(name, config),
      new AdminApiRightsSpec(name, config),
      new UserRightsPoliciesSpec(name, config),
      new CircuitBreakerSpec(name, config),
      new AlertAndAnalyticsSpec(name, config),
      // new AnalyticsSpec(name, config),
      new ApiKeysSpec(name, config),
      new CanarySpec(name, config),
      new QuotasSpec(name, config),
      new JWTVerificationSpec(name, config),
      new JWTVerificationRefSpec(name, config),
      new SnowMonkeySpec(name, config),
      new Version149Spec(name, config),
      new Version1410Spec(name, config),
      new Version1413Spec(name, config),
      // new WebsocketSpec(name, config),
      new ServiceGroupApiSpec(name, config),
      new TcpServiceApiSpec(name, config),
      new ScriptApiSpec(name, config),
      new AuthModuleConfigApiSpec(name, config),
      new ClientValidatorApiSpec(name, config),
      new JWTVerifierApiSpec(name, config),
      new CertificateApiSpec(name, config),
      //[REMOVE SERVICEDESC] new ServicesApiSpec(name, config),
      new ApikeyGroupApiSpec(name, config),
      //[REMOVE SERVICEDESC] new ApikeyServiceApiSpec(name, config),
      new ApikeyApiSpec(name, config),
      new ApikeyBearerSpec(),
      new ThrottlingTestSpec(),
      new Log4ShellSpec()
    )
    Option(System.getenv("TEST_ANALYTICS")) match {
      case Some("true") => suites :+ new AnalyticsSpec(name, config)
      case _            => suites
    }
  }
}

class OtoroshiTests extends Suites(OtoroshiTests.getSuites()*) with BeforeAndAfterAll {}

class DevOtoroshiTests
    extends Suites(
      new AdminApiSpec("DEV", Configurations.InMemoryConfiguration)
    )

// pure logic specs: no otoroshi instance, no datastore, no network. the whole suite runs in seconds,
// so it belongs in every run rather than being reachable only by name.
class UnitTests
    extends Suites(
      new ApiBusinessRulesSpec(),
      new plugins.HttpSignatureRfc9421Spec(),
      new plugins.ForwardedHeaderSpec(),
      new plugins.Fail2BanStateSpec(),
      new TrustedProxiesSpec(),
      new ProxyProtocolSpec(),
      new WebAuthnSpec(),
      new MapFilterSpec(),
      new JsonPathSpec(),
      new ElasticWritesAnalyticsSpec(),
      new LettuceSslOptionsSpec(),
      new PgClientOptionsSpec(),
      new LettuceClientTlsSpec(),
      new VersionSpec(),
      new SamlValidatorSpec(),
      new LdapFilterSpec(),
      new IdGeneratorSpec(),
      new SignaturesSpec(),
      new Base64CodecSpec(),
      new TimeoutSpec(),
      new NgTreeRouterMatchingSpec(),
      new ExpressionReplacerSpec(),
      new StripPathSpec(),
      new GzipFlowSpec(),
      new LoadBalancingSpec(),
      new InMemoryListsSpec(),
      new KeyPatternSpec(),
      new JsonSchemaLimitsSpec(),
      new ModernMemorySwapSpec(),
      new DurationHelperSpec(),
      new EventIdsSpec(),
      new WSProxyServerUtilsSpec(),
      new EventMaskingSpec(),
      new plugins.DataExporterFilesSpec(),
      new GatewayRequestChecksSpec(),
      new KaleidoscopeShimSpec(),
      new ExpressionLanguageMatchSpec(),
      new ExecutionReportSpec(),
      new EmbeddedMetricsRateSpec(),
      new RequestLocationSpec(),
      // the three deterministic tree router specs. the two others of NgTreeRouterTests stay out: one
      // is a benchmark over a million routes with no assertion, the other downloads the openapi spec
      // of master from github before matching against it
      new NgTreeRouterSpec(),
      new NgTreeRouterPathParamsSpec(),
      new NgTreeRouterWildcardSpec(),
      // json formats of the plugin configurations, one spec per plugin source file
      new plugins.configs.HeadersPluginConfigsSpec(),
      new plugins.configs.WebsocketPluginConfigsSpec(),
      new plugins.configs.QuotasPluginConfigsSpec(),
      new plugins.configs.RegexPluginConfigsSpec(),
      new plugins.configs.HmacPluginConfigsSpec(),
      new plugins.configs.WorkflowPluginConfigsSpec(),
      new plugins.configs.GreenScorePluginConfigsSpec(),
      new plugins.configs.EchoPluginConfigsSpec(),
      new plugins.configs.HtmlPluginConfigsSpec(),
      new plugins.configs.HttpPluginConfigsSpec(),
      new plugins.configs.DeferPluginConfigsSpec(),
      new plugins.configs.AuthPluginConfigsSpec(),
      new plugins.configs.RemoteCatalogsPluginConfigsSpec(),
      new plugins.configs.SecurityPluginConfigsSpec(),
      new plugins.configs.CorazaPluginConfigsSpec(),
      new plugins.configs.SwaggerPluginConfigsSpec(),
      new plugins.configs.RbacPluginConfigsSpec(),
      new plugins.configs.HttpsPluginConfigsSpec(),
      new plugins.configs.ImgPluginConfigsSpec(),
      new plugins.configs.Http3PluginConfigsSpec(),
      new plugins.configs.OtoroshiPluginConfigsSpec(),
      new plugins.configs.GraphQLPluginConfigsSpec(),
      new plugins.configs.IpAddressPluginConfigsSpec(),
      new plugins.configs.ZipPluginConfigsSpec(),
      new plugins.configs.ExternalPluginConfigsSpec(),
      new plugins.configs.GrpcPluginConfigsSpec(),
      new plugins.configs.BrotliPluginConfigsSpec(),
      new plugins.configs.PathsPluginConfigsSpec(),
      new plugins.configs.ConsumerPluginConfigsSpec(),
      new plugins.configs.TunnelPluginConfigsSpec(),
      new plugins.configs.ResponsePluginConfigsSpec(),
      new plugins.configs.CookiesPluginConfigsSpec(),
      new plugins.configs.JqPluginConfigsSpec(),
      new plugins.configs.CachePluginConfigsSpec(),
      new plugins.configs.ConditionalPluginConfigsSpec(),
      new plugins.configs.ChaosPluginConfigsSpec(),
      new plugins.configs.DiscoveryPluginConfigsSpec(),
      new plugins.configs.RobotPluginConfigsSpec(),
      new plugins.configs.GzipPluginConfigsSpec(),
      new plugins.configs.JwtPluginConfigsSpec(),
      new plugins.configs.IzanamiPluginConfigsSpec(),
      new plugins.configs.BodySizePluginConfigsSpec(),
      new plugins.configs.FilesPluginConfigsSpec(),
      new plugins.configs.OAuthProtectedResourcesPluginConfigsSpec(),
      new plugins.configs.MirrorPluginConfigsSpec(),
      new plugins.configs.ContextPluginConfigsSpec(),
      new plugins.configs.TimePluginConfigsSpec(),
      new plugins.configs.Log4ShellPluginConfigsSpec(),
      new plugins.configs.QueryPluginConfigsSpec(),
      new plugins.configs.ApikeyPluginConfigsSpec(),
      new plugins.configs.OidcPluginConfigsSpec(),
      new plugins.configs.ClientCredentialsPluginConfigsSpec(),
      new plugins.configs.UsersPluginConfigsSpec(),
      new plugins.configs.UserAgentPluginConfigsSpec(),
      new plugins.configs.WasmPluginConfigsSpec(),
      new plugins.configs.JsonSchemaPluginConfigsSpec(),
      new plugins.configs.React2ShellPluginConfigsSpec(),
      new plugins.configs.KubernetesPluginConfigsSpec(),
      new plugins.configs.RemoteCatalogKindsSpec(),
      new plugins.configs.KubernetesCrdsKindsSpec(),
      new plugins.configs.RequestPluginConfigsSpec(),
      new plugins.configs.ClientCertPluginConfigsSpec(),
      new plugins.configs.EurekaPluginConfigsSpec(),
      new plugins.configs.GeolocationPluginConfigsSpec(),
      new plugins.configs.CanaryPluginConfigsSpec(),
      new plugins.configs.S3PersistencePluginConfigsSpec(),
      new plugins.configs.Fail2BanPluginConfigsSpec(),
      new plugins.configs.TracingPluginConfigsSpec(),
      new plugins.configs.OpenFgaPluginConfigsSpec(),
      new plugins.configs.RestrictionsPluginConfigsSpec(),
      new plugins.configs.DaikokuPluginConfigsSpec(),
      new plugins.configs.ApiManagementPluginConfigsSpec(),
      new plugins.configs.OAuthPluginConfigsSpec(),
      new plugins.configs.HttpSignaturePluginConfigsSpec(),
      new plugins.configs.XmlPluginConfigsSpec(),
      new plugins.configs.Auth0PasswordlessPluginConfigsSpec(),
      new plugins.configs.TailscalePluginConfigsSpec(),
      new plugins.configs.BiscuitPluginConfigsSpec(),
      new plugins.configs.CorsPluginConfigsSpec(),
      new plugins.configs.GenericListsPluginConfigsSpec(),
      new plugins.configs.StaticAssetPluginConfigsSpec(),
      new plugins.configs.RedirectionPluginConfigsSpec(),
      new plugins.configs.RateLimitingPluginConfigsSpec(),
      // json formats of the core entities, one spec per entity family
      new entities.TeamsEntityFormatSpec(),
      new entities.UserRightsKindsEntityFormatSpec(),
      new entities.ScriptEntityFormatSpec(),
      new entities.WasmPluginEntityFormatSpec(),
      new entities.UserDashboardEntityFormatSpec(),
      new entities.UserAlertEntityFormatSpec(),
      new entities.RouteEntityFormatSpec(),
      new entities.RouteCompositionEntityFormatSpec(),
      new entities.BackendEntityFormatSpec(),
      new entities.TcpServiceEntityFormatSpec(),
      new entities.ApikeyEntityFormatSpec(),
      new entities.ServiceGroupEntityFormatSpec(),
      new entities.ErrorTemplateEntityFormatSpec(),
      new entities.GreenScoreEntityFormatSpec(),
      new entities.RemoteCatalogEntityFormatSpec(),
      new entities.HttpListenerEntityFormatSpec(),
      new entities.WorkflowEntityFormatSpec(),
      new entities.CorazaConfigEntityFormatSpec(),
      new entities.CertificateEntityFormatSpec(),
      new entities.JwtVerifierEntityFormatSpec(),
      new entities.ApiEntityFormatSpec(),
      new entities.ApiPlanEntityFormatSpec(),
      new entities.ApiDocumentationEntityFormatSpec(),
      new entities.ApiSubscriptionEntityFormatSpec(),
      new entities.DraftEntityFormatSpec(),
      new entities.RouteTemplateEntityFormatSpec(),
      new entities.AuthModuleCommonsEntityFormatSpec(),
      new entities.BasicAuthModuleEntityFormatSpec(),
      new entities.OAuth2AuthModuleEntityFormatSpec(),
      new entities.OAuth1AuthModuleEntityFormatSpec(),
      new entities.LdapAuthModuleEntityFormatSpec(),
      new entities.SamlAuthModuleEntityFormatSpec(),
      new entities.WasmAuthModuleEntityFormatSpec(),
      new entities.WorkflowAuthModuleEntityFormatSpec(),
      new entities.BackOfficeUserEntityFormatSpec(),
      new entities.AdminsEntityFormatSpec(),
      new entities.PrivateAppsUserEntityFormatSpec(),
      new entities.GlobalConfigEntityFormatSpec(),
      new entities.DataExporterEntityFormatSpec(),
      new entities.DataExporterSettingsEntityFormatSpec(),
      new entities.DataExporterCallSettingsEntityFormatSpec(),
      new WsClientTlsIdentitiesSpec(),
      // known defects of the tls stack, reported pending until fixed (manual/_doc-research/tls-stack-review-2026-12.md)
      new TlsKnownDefectsUnitSpec()
    )

class MapFilterTest
    extends Suites(
      new MapFilterSpec()
    )

class ExpressionLanguageTests
    extends Suites(
      new ExpressionLanguageSpec(Configurations.InMemoryConfiguration)
    )

// differential test and comparison report between the regular json path reader and the opt in fast
// one. prints a report, so it is its own suite rather than part of the default run.
class JsonPathTests
    extends Suites(
      new JsonPathFastReaderSpec(Configurations.InMemoryConfiguration)
    )

// same corpus with jsonPathNullReadIsJsNull on. JsonPathUtils reads that flag through a per JVM
// lazy val, so it cannot share a run with JsonPathTests.
class JsonPathNullReadTests
    extends Suites(
      new JsonPathNullReadOnSpec(Configurations.InMemoryConfiguration)
    )

class BackendMtlsTests
    extends Suites(
      new BackendMtlsSpec(Configurations.InMemoryConfiguration)
    )

// the same backend mtls cases with the tls identities of the ws client, in a jvm of their own like every suite that
// boots an otoroshi instance
class BackendMtlsWsTlsIdentitiesTests
    extends Suites(
      new BackendMtlsSpec(Configurations.InMemoryConfiguration, wsTlsIdentities = true)
    )

class FrontendTlsTests
    extends Suites(
      new FrontendTlsSpec(Configurations.InMemoryConfiguration)
    )

// load probe for the frontend TLS handshake: 500 certificates, concurrent clients, one minute of traffic with
// the state loader job running and one minute without it. Prints a latency report, takes a few minutes and
// measures timings, so it is its own suite rather than part of the default run.
// autoCert generation during the handshake: a burst of handshakes on a brand new domain must produce one
// certificate, not one per handshake. Starts its own instance, so it is its own suite.
class AutoCertTests
    extends Suites(
      new AutoCertSpec(Configurations.InMemoryConfiguration)
    )

class TlsAsyncRebuildTests
    extends Suites(
      new TlsAsyncRebuildSpec(Configurations.InMemoryConfiguration)
    )

// the openapi document of the admin api checked against a running otoroshi, see openapi.OpenApiConformanceSpec
class OpenApiConformanceTests
    extends Suites(
      new openapi.OpenApiConformanceSpec(Configurations.InMemoryConfiguration)
    )

class ApiPlanMtlsTests
    extends Suites(
      new ApiPlanMtlsSpec(Configurations.InMemoryConfiguration)
    )

class FakeTrustManagerVulnTests
    extends Suites(
      new FakeTrustManagerVulnSpec(Configurations.InMemoryConfiguration)
    )

class Log4ShellTests
    extends Suites(
      new Log4ShellSpec()
    )

// the kinds of entities (crds) the kubernetes job reads, against a fake kubernetes api server
class KubernetesCrdsKindsTests
    extends Suites(
      new KubernetesCrdsKindsFetchSpec("InMemory", Configurations.InMemoryConfiguration)
    )

// what the kubernetes jobs write in otoroshi and in the secrets, against a fake kubernetes api server
class KubernetesSyncTests
    extends Suites(
      new KubernetesSyncSpec("InMemory", Configurations.InMemoryConfiguration)
    )

// rights limited to some kinds of entities, user rights policies and personal admin apikeys
class UserRightsPoliciesTests
    extends Suites(
      new UserRightsPoliciesSpec("InMemory", Configurations.InMemoryConfiguration)
    )

// rights enforcement on the admin api, one test per finding of the security review
class AdminApiRightsTests
    extends Suites(
      new AdminApiRightsSpec("InMemory", Configurations.InMemoryConfiguration)
    )

// acme end-to-end against a real acme server (pebble) started with testcontainers: needs docker, so it is
// its own suite rather than part of the default run.
class LetsEncryptTests
    extends Suites(
      new LetsEncryptSpec(Configurations.InMemoryConfiguration)
    )

class NgTreeRouterTests
    extends Suites(
      new NgTreeRouterOpenapiWithEnvSpec(Configurations.InMemoryConfiguration),
      new NgTreeRouterWildcardSpec(),
      //new NgTreeRouterRealLifeSpec(),
      new NgTreeRouterPathParamsSpec(),
      new NgTreeRouterSpec(),
      new NgTreeRouterWithEnvSpec(Configurations.InMemoryConfiguration)
    )

class OpenapiGeneratorTests
    extends Suites(
      new OpenApiSpec()
    )

class PluginDocTests
    extends Suites(
      new PluginDocSpec()
    )

class PluginDocNextTests
    extends Suites(
      new PluginDocNextSpec()
    )

class PluginDocNgTests
    extends Suites(
      new PluginDocNgSpec()
    )

class OneShotTests
    extends Suites(
      new MapFilterSpec()
    )

class ConfigCleanerTests
    extends Suites(
      new ConfigurationCleanupSpec()
    )

class CircuitBreakerTests
    extends Suites(
      new CircuitBreakerSpec("InMemory", Configurations.InMemoryConfiguration)
    )

class AnalyticsTests
    extends Suites(
      new AlertAndAnalyticsSpec("InMemory", Configurations.InMemoryConfiguration)
    )

class GreenScoreTests
    extends Suites(
      new GreenScoreTestSpec("GreenScore", Configurations.InMemoryConfiguration)
    )

//class ApiKeysTest
//    extends Suites(
//      new ApiKeysSpec("ApiKeysSpec", Configurations.InMemoryConfiguration)
//    )

class PgDatastoreTests
    extends Suites(
      new PgDatastoreSpec()
    )

class LettuceDatastoreTests
    extends Suites(
      new LettuceDatastoreSpec()
    )
