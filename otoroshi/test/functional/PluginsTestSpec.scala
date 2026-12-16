package functional

import org.apache.pekko.actor.ActorSystem
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.time.{Minutes, Span}
import play.api.{Configuration, Logger}
import plugins.*

import scala.concurrent.duration.DurationInt

// one otoroshi instance and the helpers every plugin test class needs. it lives apart from the test
// list so that a spec can pick a handful of plugin tests instead of running the whole catalog
trait PluginsTestSpecBase extends OtoroshiSpec with BeforeAndAfterAll {

  implicit lazy val mat: org.apache.pekko.stream.Materializer = otoroshiComponents.materializer
  implicit lazy val env: otoroshi.env.Env = otoroshiComponents.env

  def configurationSpec: Configuration = Configuration.empty

  val logger          = Logger("otoroshi-tests-plugins")
  implicit val system: org.apache.pekko.actor.ActorSystem = ActorSystem("otoroshi-test")

  override def getTestConfiguration(configuration: Configuration) =
    Configuration(
      ConfigFactory
        .parseString("{}".stripMargin)
        .resolve()
    ).withFallback(configurationSpec).withFallback(configuration)

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // WARM UP
    await(2.seconds)                // wait for router sync
  }

  override def afterAll(): Unit = {
    system.terminate()
    stopAll()
  }
}

// denial of service and leaks: sbt "testOnly functional.DosAndLeaksSpec"
class DosAndLeaksSpec extends PluginsTestSpecBase {
  lazy val dos = new DosAndLeaksTests(this)
  s"public endpoints and plugins" should {
    "parse nested unclosed log4shell expressions in linear time" in { dos.log4ShellParser() }
    "use the metrics filter as a literal wildcard pattern" in { dos.metricsFilter() }
    "not forward the backoffice cookies through the graphql proxy" in { dos.graphqlProxyCookies() }
    "not forward the otoroshi session cookies to the backends" in { dos.sessionCookies() }
    "not share the cached responses of callers with credentials" in { dos.responseCacheCredentials() }
    "mask the secrets of the route and the request in exported alerts and reports" in { dos.exportedAlertsMasking() }
    "bound the bodies read in memory by plugins" in { dos.bodyLimits() }
  }
}

// access control plugins letting requests through: sbt "testOnly functional.PluginsHardeningSpec"
class PluginsHardeningSpec extends PluginsTestSpecBase {
  lazy val hardening = new PluginsHardeningTests(this)
  s"access control plugins" should {
    "apply negative json path matchers" in { hardening.negativeMatchers() }
    "not accept a stored bcrypt hash as a simple basic auth password" in { hardening.simpleBasicAuthHash() }
    "keep the config of each apikey plugin instance" in { hardening.apikeyInstances() }
    "not reuse the verdict of a jwt for another payload" in { hardening.jwtVerifierCache() }
    "not use a pem key as an http signature hmac secret" in { hardening.httpSignaturePemAsHmac() }
    "not reuse the apikey verdict of another candidate route" in { hardening.apikeyRoutingVerdict() }
    "wipe the apikey credentials from the backend request" in { hardening.apikeyWipe() }
    "not let the not match rules of the allowed users plugin let users in" in { hardening.allowedUsers() }
    "keep the request data in the strings of the openfga config" in { hardening.openFgaElInjection() }
    "check an apikey another plugin put in the request" in { hardening.presetApikey() }
    "not match a legacy client certificate rule without client certificate" in {
      hardening.legacyClientCertWithoutCertificate()
    }
    "bound the replay of an hmac signature when asked" in { hardening.hmacReplay() }
    "refuse a present token in the jwt signer when asked" in { hardening.jwtSignerFailIfPresent() }
    "require created when an http signature max age is set" in { hardening.httpSignatureWithoutCreated() }
    "keep a discovery registration on its route and refuse a glob as registration id" in {
      hardening.discoveryRegistration()
    }
    "keep the forced izanami context" in { hardening.izanamiForcedContext() }
    "stop" in { hardening.stop() }
  }
}

// auth modules, backoffice logins and tooling: sbt "testOnly functional.AuthHardeningSpec"
class AuthHardeningSpec extends PluginsTestSpecBase {
  lazy val auth = new AuthHardeningTests(this)
  s"auth modules and backoffice" should {
    "check the conditions of saml assertions" in { auth.samlConditions() }
    "only accept the otoroshi hosts as webauthn origins" in { auth.webAuthnOrigin() }
    "refuse password checks after too many failures from an address" in { auth.passwordAttempts() }
    "serve the backoffice metrics to super admins only" in { auth.backofficeMetrics() }
    "not let read only users use the url fetching tooling" in { auth.backofficeTooling() }
    "only let a multi auth login use a module of the route" in { auth.multiAuthRef() }
    "check the rights on the certificates of the backoffice tooling" in { auth.backofficeCertificates() }
    "keep the patterns of the wasm plugin datastore in their prefix" in { auth.wasmPluginDatastorePatterns() }
    "evict the idle rate limiter strategies" in { auth.rateLimiterIdleTimeout() }
    "stop" in { auth.stop() }
  }
}

// rights of a team scoped backoffice user: sbt "testOnly functional.BackofficeRightsSpec"
class BackofficeRightsSpec extends PluginsTestSpecBase {
  s"backoffice" should {
    "not let a team scoped user act outside of its team" in {
      new BackofficeRightsTests(this)
    }
  }
}

// authentication of the tunnel websockets: sbt "testOnly functional.TunnelAuthSpec"
class TunnelAuthSpec extends PluginsTestSpecBase {
  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString("otoroshi.tunnels.enabled = true").resolve()
  )
  s"tunnel websockets" should {
    "take the admin api authentication" in {
      new TunnelAuthTests(this)
    }
  }
}

// routing of the admin extensions routes: sbt "testOnly functional.AdminExtensionsRoutingSpec"
class AdminExtensionsRoutingSpec extends PluginsTestSpecBase {
  s"admin extensions routing" should {
    "still reach the regular routes of the extensions when overrides are declared" in {
      new AdminExtensionsRoutingTests(this)
    }
  }
}

// names of the authorized entities of an apikey in the backoffice: sbt "testOnly functional.AuthorizedEntitiesRightsSpec"
class AuthorizedEntitiesRightsSpec extends PluginsTestSpecBase {
  s"authorized entities of an apikey" should {
    "only name the entities the backoffice user can read" in {
      new AuthorizedEntitiesRightsTests(this)
    }
  }
}

// client certificate bound to an apikey, new and legacy plugins: sbt "testOnly functional.ClientCertApikeyMatchingSpec"
class ClientCertApikeyMatchingSpec extends PluginsTestSpecBase {
  s"client certificate + apikey" should {
    "match the subject of the client certificate (new plugin)" in {
      new NgHasClientCertMatchingApikeyValidatorTests(this)
    }
    "match the subject of the client certificate (legacy plugin)" in {
      new NgHasClientCertMatchingApikeyValidatorTests(this, legacy = true)
    }
  }
}

// opaque tokens of the oidc access_token validator: sbt "testOnly functional.OIDCAuthTokenOpaqueSpec"
class OIDCAuthTokenOpaqueSpec extends PluginsTestSpecBase {
  s"oidc access_token validator" should {
    "never trust the payload of an opaque token" in {
      new OIDCAuthTokenOpaqueTests(this)
    }
  }
}

// login cache of the basic auth. from auth. module plugin: sbt "testOnly functional.BasicAuthLdapCacheSpec"
class BasicAuthLdapCacheSpec extends PluginsTestSpecBase {
  s"basic auth. from auth. module" should {
    "only reuse a cached ldap login for the password it was bound with" in {
      new BasicAuthLdapCacheTests(this)
    }
  }
}

// workflow test endpoint authentication and rights: sbt "testOnly functional.WorkflowTestRightsSpec"
class WorkflowTestRightsSpec extends PluginsTestSpecBase {
  s"workflow test endpoint" should {
    "require a backoffice session and the rights to write the workflow" in {
      new WorkflowTestRightsTests(this)
    }
  }
}

// apikey jwt kid handling: sbt "testOnly functional.ApikeyJwtKidSpec functional.ApikeyJwtPinnedKidSpec"
class ApikeyJwtKidSpec extends PluginsTestSpecBase {
  s"apikey jwt kid" should {
    "let the token designate the verification key when pinning is off" in {
      new ApikeyJwtKidTests(this, pinnedKeyPairOnly = false)
    }
  }
}

class ApikeyJwtPinnedKidSpec extends PluginsTestSpecBase {
  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString("otoroshi.options.apikeyJwtPinnedKeyPairOnly = true").resolve()
  )
  s"apikey jwt kid" should {
    "ignore the kid of the token when pinning is on" in {
      new ApikeyJwtKidTests(this, pinnedKeyPairOnly = true)
    }
  }
}

// the otoroshi bearer alone: sbt "testOnly functional.OtoBearerAuthSpec"
class OtoBearerAuthSpec extends PluginsTestSpecBase {
  s"otoroshi bearer" should {
    "only authenticate a bearer whose signature matches the apikey secret" in {
      new OtoBearerAuthTests(this)
    }
  }
}

// api subscriptions against the kind of their plan: sbt "testOnly functional.ApiSubscriptionKindSpec"
// a plan that requires a subscription: sbt "testOnly functional.ApiPlanSubscriptionRequiredSpec"
class ApiPlanSubscriptionRequiredSpec extends PluginsTestSpecBase {
  s"api plans" should {
    "only serve the consumers of a jwt plan that subscribed, when it requires a subscription" in {
      new ApiPlanPluginsTests(this).jwtSubscriptionRequired()
    }
  }
}

// the plan of a call, its quota counter and its circuit breaker: sbt "testOnly functional.ApiPlanEnforcementSettingsSpec"
// the gateway events of the calls of an api: sbt "testOnly functional.ApiPlanGatewayEventsSpec"
class ApiPlanGatewayEventsSpec extends PluginsTestSpecBase {
  s"the gateway events of an api" should {
    "name the api, the plan and the subscription of the apikey of each call" in {
      new ApiPlanPluginsTests(this).gatewayEventsCarryTheApiRef()
    }
    "be one per call, served or refused, whatever the number of plans that do not identify the caller" in {
      new ApiPlanPluginsTests(this).oneEventPerCallOfAnApi()
    }
    "stay as they were on the routes configured by hand" in {
      new ApiPlanPluginsTests(this).handMadeRoutesKeepTheirEvents()
    }
  }
}

class ApiPlanEnforcementSettingsSpec extends PluginsTestSpecBase {
  s"an api plan" should {
    "apply to the calls of its selection only, between keyless plans" in {
      new ApiPlanPluginsTests(this).keylessPlanSelection()
    }
    "apply to the calls of its selection only, between jwt plans of the same verifier" in {
      new ApiPlanPluginsTests(this).jwtPlanSelection()
    }
    "refuse a selection it cannot enforce" in {
      new ApiPlanPluginsTests(this).invalidPlanSelection()
    }
    "deny or let through the calls when the counter of its quotas cannot be reached" in {
      new ApiPlanPluginsTests(this).counterFailure()
    }
    "give each of its consumers a circuit breaker of its own" in {
      new ApiPlanPluginsTests(this).circuitBreakerScope()
    }
  }
}

// the restrictions of the plans of every kind: sbt "testOnly functional.ApiPlanRestrictionsSpec"
class ApiPlanRestrictionsSpec extends PluginsTestSpecBase {
  s"the restrictions of an api plan" should {
    "apply to the consumers of a jwt plan" in {
      new ApiPlanPluginsTests(this).jwtPlanRestrictions()
    }
    "apply to the anonymous callers of a keyless plan" in {
      new ApiPlanPluginsTests(this).keylessPlanRestrictions()
    }
    "answer the same calls the same way on an apikey plan and on a jwt plan" in {
      new ApiPlanPluginsTests(this).sameRestrictionsOnEveryKind()
    }
    "reach the consumers already minted, with the rate limiting of the plan" in {
      new ApiPlanPluginsTests(this).restrictionsReachMintedConsumers()
    }
  }
}

// an api without a published plan is not open: sbt "testOnly functional.ApiWithoutServedPlanSpec"
class ApiWithoutServedPlanSpec extends PluginsTestSpecBase {
  s"an api without a published plan" should {
    "end every route of a live api with the consumer enforcer" in {
      new ApiPlanPluginsTests(this).consumerEnforcerOnEveryRoute()
    }
    "refuse the calls that no plugin of its flows identified" in {
      new ApiPlanPluginsTests(this).apiWithoutServedPlan()
    }
    "let the callers its flow identified through, counted once, and the anonymous ones with a keyless plan" in {
      new ApiPlanPluginsTests(this).apiWithoutServedPlanIdentifiedByItsFlow()
    }
    "close again when its published plan is set back to staging" in {
      new ApiPlanPluginsTests(this).planBackToStagingClosesTheApi()
    }
  }
}

class ApiSubscriptionKindSpec extends PluginsTestSpecBase {
  s"api subscriptions" should {
    "be of the kind of their plan, and get an apikey from an apikey or an oauth2-local plan" in {
      new ApiSubscriptionKindTests(this)
    }
    "give their keys a rate limiting of their own, in place of the one of their plan" in {
      new ApiSubscriptionRateLimitingTests(this)
    }
    "keep the metadata and the tags of their keys in step with their own" in {
      new ApiSubscriptionManagedMetadataTests(this)
    }
    "be deleted with their plan, and only with it" in {
      new ApiPlanRemovalTests(this)
    }
    "locate their keys where they are" in {
      new ApiSubscriptionKeyLocationTests(this)
    }
  }
}

// the write checks of the remote catalogs: sbt "testOnly functional.RemoteCatalogsChecksSpec"
class RemoteCatalogsChecksSpec extends PluginsTestSpecBase {
  s"remote catalogs" should {
    "run the write checks of the resources in a dry run, without their side effects" in {
      new RemoteCatalogsChecksTests(this)
    }
    "deploy, update and remove an api written as code" in {
      new RemoteCatalogsApisTests(this)
    }
    "not take over an api an outside tool manages as code" in {
      new RemoteCatalogsExternalApisTests(this)
    }
    "only let super admins use the remote catalogs" in {
      new RemoteCatalogsRightsTests(this)
    }
    "dry run a catalog through the admin api without writing it" in {
      new RemoteCatalogsDryRunTests(this)
    }
    "only deploy the kinds of entities they are given, globally and by location" in {
      new RemoteCatalogsKindsTests(this)
    }
  }
}

// the static backend stays under its root path: sbt "testOnly functional.StaticBackendTraversalSpec"
class StaticBackendTraversalSpec extends PluginsTestSpecBase {
  s"static backend" should {
    "only serve the files under its root path" in {
      new StaticBackendTraversalTests(this)
    }
  }
}

// the signature of the private apps sessions: sbt "testOnly functional.PrivateSessionSignatureSpec"
class PrivateSessionSignatureSpec extends PluginsTestSpecBase {
  s"private apps sessions" should {
    "only be accepted with the signature otoroshi gave them" in {
      new PrivateSessionSignatureTests(this)
    }
  }
}

// private apps sessions and their auth. module: sbt "testOnly functional.PrivateSessionModuleSpec"
class PrivateSessionModuleSpec extends PluginsTestSpecBase {
  s"private apps sessions" should {
    "only be valid for the auth. module that created them" in {
      new PrivateSessionModuleTests(this)
    }
  }
}

// the apikey auth module alone: sbt "testOnly functional.ApikeyAuthModuleSpec"
class ApikeyAuthModuleSpec extends PluginsTestSpecBase {
  s"apikey auth module" should {
    "only let through the apikeys the route accepts" in {
      new ApikeyAuthModuleTests(this)
    }
    "only let through the apikeys the route accepts, legacy plugin through the wrapper" in {
      new LegacyApikeyAuthModuleTests(this)
    }
  }
}

// the rfc 7239 Forwarded header alone: sbt "testOnly functional.ForwardedHeaderPluginSpec"
class ForwardedHeaderPluginSpec extends PluginsTestSpecBase {
  s"Forwarded header" should {
    "send the proxy chain to the backend as rfc 7239 elements" in {
      new ForwardedHeadersTests(this)
    }
  }
}

// the ip block lists looking at the whole proxy chain: sbt "testOnly functional.IpAddressBlockListChainSpec"
class IpAddressBlockListChainSpec extends PluginsTestSpecBase {
  s"IP block list" should {
    "block the addresses of the proxy chain when asked to" in {
      new IpAddressBlockListChainTests(this)
    }
  }
}

// the client address resolved once per request: sbt "testOnly functional.ClientIpAddressSpec"
class ClientIpAddressSpec extends PluginsTestSpecBase {
  override def configurationSpec: Configuration = Configuration(
    ConfigFactory.parseString("otoroshi.options.trustedProxies = \"10.0.0.0/8\"").resolve()
  )
  s"the client address" should {
    "be resolved against a single version of the global config" in {
      new ClientIpAddressTests(this).resolveAgainstASingleGlobalConfig()
    }
    "stay the one attached to the request whatever the global config becomes" in {
      new ClientIpAddressTests(this).keepTheAddressAttachedToTheRequest()
    }
    "be memoized in attrs for a request that did not go through the proxy engine" in {
      new ClientIpAddressTests(this).memoizeTheAddressInAttrs()
    }
    "be the same for the decisions and the event of a request, even if the global config changes meanwhile" in {
      new ClientIpAddressTests(this).agreeOnTheAddressThroughoutTheRequest()
    }
  }
}

// the otoroshi info. token alone: sbt "testOnly functional.OtoroshiInfoTokenSpec"
class OtoroshiInfoTokenSpec extends PluginsTestSpecBase {
  s"Otoroshi info. token" should {
    "be generated for a public call" in {
      new OtoroshiInfoTokenTests(this).default()
    }
    "be generated for an apikey call" in {
      new OtoroshiInfoTokenTests(this).withApikeys()
    }
    "be generated for a user call" in {
      new OtoroshiInfoTokenTests(this).withUser()
    }
    "name its signing keypair in the kid header" in {
      new OtoroshiInfoTokenTests(this).withRsaKeyPair()
    }
  }
}

// the swagger ui page alone: sbt "testOnly functional.SwaggerUIPluginSpec"
class SwaggerUIPluginSpec extends PluginsTestSpecBase {
  s"Swagger UI" should {
    "serve the page with the default options" in {
      new SwaggerUIPluginTests(this).defaults()
    }
    "apply the configured options" in {
      new SwaggerUIPluginTests(this).customOptions()
    }
    "use the dark mode of swagger ui as dark theme" in {
      new SwaggerUIPluginTests(this).darkTheme()
    }
    "accept http(s) and relative spec urls only" in {
      new SwaggerUIPluginTests(this).specUrls()
    }
    "escape the configured values" in {
      new SwaggerUIPluginTests(this).escaping()
    }
    "ignore unknown versions, themes, layouts and sorts" in {
      new SwaggerUIPluginTests(this).untrustedValues()
    }
    "serve the bundled swagger ui on the path of the page" in {
      new SwaggerUIPluginTests(this).bundledAssets()
    }
    "serve the bundled swagger ui on a route that requires a query parameter" in {
      new SwaggerUIPluginTests(this).routeQueryConstraint()
    }
    "not serve the bundled swagger ui with a cdn version" in {
      new SwaggerUIPluginTests(this).cdnAssets()
    }
  }
}

// the prefix a route, or the context path an api, removes from the forwarded path: sbt "testOnly functional.StripPrefixSpec"
class StripPrefixSpec extends PluginsTestSpecBase {
  s"strip prefix" should {
    "remove the prefix of a route, and the context path of an api, from the path forwarded to the backend" in {
      new StripPrefixTests(this)
    }
  }
}

class PluginsTestSpec extends PluginsTestSpecBase {

  s"plugins" should {
    "Allow HTTP Methods" in {
      new AllowHTTPMethodsTests(this)
    }
    "Api plans - keyless plan generation" in {
      new ApiPlanPluginsTests(this).keylessPlanGeneration()
    }
    "Api plans - keyless default expression" in {
      new ApiPlanPluginsTests(this).keylessPlanDefaultExpression()
    }
    "Api plans - jwt plan generation" in {
      new ApiPlanPluginsTests(this).jwtPlanGeneration()
    }
    "Api plans - mtls plan generation" in {
      new ApiPlanPluginsTests(this).mtlsPlanGeneration()
    }
    "Api plans - apikey plan generation" in {
      new ApiPlanPluginsTests(this).apikeyPlanGeneration()
    }
    "Api plans - plan settings are propagated" in {
      new ApiPlanPluginsTests(this).planSettingsArePropagated()
    }
    "Api plans - apikey template falls back on plan fields" in {
      new ApiPlanPluginsTests(this).apikeyTemplateFallsBackOnPlanFields()
    }
    "Api plans - several published plans stack" in {
      new ApiPlanPluginsTests(this).severalPublishedPlansStack()
    }
    "Api plans - only published plans apply" in {
      new ApiPlanPluginsTests(this).onlyPublishedPlansApply()
    }
    "Api plans - keyless end to end" in {
      new ApiPlanPluginsTests(this).keylessEndToEnd()
    }
    "Api plans - keyless end to end with custom expression" in {
      new ApiPlanPluginsTests(this).keylessEndToEndWithCustomExpression()
    }
    "Api plans - keyless expression with empty default" in {
      new ApiPlanPluginsTests(this).keylessExpressionWithEmptyDefault()
    }
    "Api plans - identical plan plugins are deduped" in {
      new ApiPlanPluginsTests(this).identicalPluginsAreDeduped()
    }
    "Api plans - plans with different configs are kept" in {
      new ApiPlanPluginsTests(this).differentConfigsAreKept()
    }
    "Api plans - keyless runs last among extractors" in {
      new ApiPlanPluginsTests(this).keylessRunsLastAmongExtractors()
    }
    "Api plans - a credential wins over the keyless fallback" in {
      new ApiPlanPluginsTests(this).credentialWinsOverKeyless()
    }
    "Api plans - jwt end to end" in {
      new ApiPlanPluginsTests(this).jwtEndToEnd()
    }
    "Api plans - jwt end to end without creation" in {
      new ApiPlanPluginsTests(this).jwtEndToEndWithoutCreation()
    }
    "Apikey plugins flow - plan computed plugins" in {
      new ApikeyPluginsFlowTests(this).planComputedPlugins()
    }
    "Apikey plugins flow - a plan can reference a flow" in {
      new ApikeyPluginsFlowTests(this).planCanReferenceAFlow()
    }
    "Apikey plugins flow - flow resolution" in {
      new ApikeyPluginsFlowTests(this).pluginFlowResolution()
    }
    "Apikey plugins flow - no flow leaves the chain alone" in {
      new ApikeyPluginsFlowTests(this).noFlow()
    }
    "Apikey plugins flow - merge without override" in {
      new ApikeyPluginsFlowTests(this).mergeWithoutOverride()
    }
    "Apikey plugins flow - override drops route transformers" in {
      new ApikeyPluginsFlowTests(this).overrideDropsRouteTransformers()
    }
    "Apikey plugins flow - override keeps access validators" in {
      new ApikeyPluginsFlowTests(this).overrideKeepsAccessValidators()
    }
    "Apikey plugins flow - flow can reject the call" in {
      new ApikeyPluginsFlowTests(this).flowCanRejectTheCall()
    }
    "Apikey plugins flow - extra plugin only for that apikey" in {
      new ApikeyPluginsFlowTests(this).extraPluginOnlyForThatApikey()
    }
    "Apikey plugins flow - override only for that apikey" in {
      new ApikeyPluginsFlowTests(this).overrideOnlyForThatApikey()
    }
    "Apikey plugins flow - full matrix (source x override)" in {
      new ApikeyPluginsFlowTests(this).flowMatrix()
    }
    "Apikey plugins flow - flow from an api plan" in {
      new ApikeyPluginsFlowTests(this).flowFromApiPlan()
    }
    "Apikey plugins flow - plan plugins and apikey plugins combined" in {
      new ApikeyPluginsFlowTests(this).planAndApikeyPluginsCombined()
    }
    "Apikeys - default" in {
      new ApikeysTests(this).default()
    }
    "Apikeys - passApikeyToBackend" in {
      new ApikeysTests(this).passApikeyToBackend()
    }
    "Apikeys - wipe backend disabled and default custom headers" in {
      new ApikeysTests(this).wipeBackendDisabledAndDefaultCustomHeaders()
    }
    "Apikeys - passApikeyToBackend with custom headers" in {
      new ApikeysTests(this).passApikeyToBackendWithCustomHeaders()
    }
    "Apikeys - mandatory" in {
      new ApikeysTests(this).notMandatory()
    }
    "Apikeys - matchOneTagIn" in {
      new ApikeysTests(this).matchOneTagIn()
    }
    "Apikeys - matchAllTagsIn" in {
      new ApikeysTests(this).matchAllTagsIn()
    }
    "Apikeys - matchOneMetaIn" in {
      new ApikeysTests(this).matchOneMetaIn()
    }
    "Apikeys - matchAllMetaIn" in {
      new ApikeysTests(this).matchAllMetaIn()
    }
    "Apikeys - respectNoneMetaIn" in {
      new ApikeysTests(this).respectNoneMetaIn()
    }
    "Apikeys - matchOneMetaKeyIn" in {
      new ApikeysTests(this).matchOneMetaKeyIn()
    }
    "Apikeys - matchAllMetaKeysIn" in {
      new ApikeysTests(this).matchAllMetaKeysIn()
    }
    "Apikeys - respectNoneMetaKeysIn" in {
      new ApikeysTests(this).respectNoneMetaKeysIn()
    }
    "Apikeys - route specific notFound restriction" in {
      new ApikeyRestrictionsPerRouteTests(this).routeSpecificNotFoundRestriction()
    }
    "Additional headers in" in {
      new AdditionalHeadersInTests(this)
    }
    "Additional headers out" in {
      new AdditionalHeadersOutTests(this)
    }
    "Headers validation" in {
      new HeadersValidationTests(this)
    }
    "Missing headers in" in {
      new MissingHeadersInTests(this)
    }
    "Missing headers out" in {
      new MissingHeadersOutTests(this)
    }
    "Override Host Header" in {
      new OverrideHostHeaderTests(this)
    }
    "Override Location Header: redirect to relative path" in {
      new OverrideLocationHeaderTests(this).redirectToRelativePath()
    }
    "Override Location Header: redirect to domain path" in {
      new OverrideLocationHeaderTests(this).redirectToDomainAndPath()
    }
    "Override Location Header: redirect to domain path wit matching hostnames" in {
      new OverrideLocationHeaderTests(this).redirectToDomainAndPathWithMatchingHostnames()
    }
    "Security Txt" in {
      new SecurityTxtTests(this)
    }
    "Yes Websocket plugin: send 'y' messages periodically to websocket clients" in {
      new YesWebsocketPluginTests(this).sendYMessagesPeriodicallyToWebsocketClients()
    }
    "Yes Websocket plugin: reject connection with fail=yes query parameter" in {
      new YesWebsocketPluginTests(this).rejectConnectionWithFailYesQueryParameter()
    }
    "Remove headers in" in {
      new RemoveHeadersInTests(this)
    }
    "Remove headers out" in {
      new RemoveHeadersOutTests(this)
    }
    "Build mode" in {
      new BuildModeTests(this)
    }
    "Maintenance mode" in {
      new MaintenanceModeTests(this)
    }
    "Custom error template" in {
      new CustomErrorTemplateTests(this)
    }
    "Error response rewrite" in {
      new ErrorResponseRewriteTests(this)
    }
    "Reject headers out too long" in {
      new RejectHeadersOutTooLongTests(this)
    }
    "Reject headers in too long" in {
      new RejectHeadersInTooLongTests(this)
    }
    "Additional cookies in" in {
      new AdditionalCookiesInTests(this)
    }
    "Additional cookies out" in {
      new AdditionalCookiesOutTests(this)
    }
    "Limit headers in too long" in {
      new LimitHeadersInTooLongTests(this)
    }
    "Limit headers out too long" in {
      new LimitHeadersOutTooLongTests(this)
    }
    "Basic Auth. caller - check value" in {
      new BasicAuthCallerTests(this).checkValue()
    }
    "Basic Auth. caller - check process" in {
      new BasicAuthCallerTests(this).checkProcess()
    }
    "Force HTTPS traffic" in {
      new ForceHTTPsTrafficTests(this)
    }
    "Mock responses" in {
      new MockReponsesTests(this)
    }
    "Block non HTTPS traffic" in {
      new BlockNonHTTPsTrafficTests(this)
    }
    "Consumer endpoint with apikey" in {
      new ConsumerEndpointWithApikeyTests(this)
    }
    "Consumer endpoint without apikey" in {
      new ConsumerEndpointWithoutApikeyTests(this)
    }
    "Missing cookies in" in {
      new MissingCookiesInTests(this)
    }
    "Missing cookies out" in {
      new MissingCookiesOutTests(this)
    }
    "Default request body" in {
      new DefaultRequestBodyTests(this)
    }
    "HMAC caller plugin" in {
      new HMACCallerPluginTests(this)
    }
    "HMAC access validator" in {
      new HMACAccessValidatorTests(this).default()
    }
    "HMAC access validator with apikey as secret" in {
      new HMACAccessValidatorTests(this).withApikeyAsSecret()
    }
    "HTTP Signature - verify request: accept valid HMAC signature" in {
      new HttpSignatureVerifyRequestTests(this).default()
    }
    "HTTP Signature - verify request: mandatory rejects unsigned" in {
      new HttpSignatureVerifyRequestTests(this).mandatoryRejectsUnsigned()
    }
    "HTTP Signature - verify request: optional allows unsigned" in {
      new HttpSignatureVerifyRequestTests(this).optionalAllowsUnsigned()
    }
    "HTTP Signature - verify request: rejects tampered signature" in {
      new HttpSignatureVerifyRequestTests(this).rejectsTamperedSignature()
    }
    "HTTP Signature - verify request: rejects unknown keyid" in {
      new HttpSignatureVerifyRequestTests(this).rejectsUnknownKeyid()
    }
    "HTTP Signature - sign response: emits Signature-Input and Signature headers" in {
      new HttpSignatureSignResponseTests(this).default()
    }
    "HTTP Signature - sign response: signed response is verifiable end-to-end" in {
      new HttpSignatureSignResponseTests(this).signedResponseIsVerifiable()
    }
    "RFC 9728 - protected resource metadata: override only" in {
      new Rfc9728MetadataTests(this).withOverrideOnly()
    }
    "RFC 9728 - protected resource metadata: auth module ref with oidConfig" in {
      new Rfc9728MetadataTests(this).withAuthModuleRefOidConfig()
    }
    "RFC 9728 - protected resource metadata: auth module ref with tokenUrl fallback" in {
      new Rfc9728MetadataTests(this).withAuthModuleRefTokenUrlFallback()
    }
    "RFC 9728 - protected resource metadata: resource inferred from Host" in {
      new Rfc9728MetadataTests(this).withInferredResource()
    }
    "RFC 9728 - protected resource metadata: extra metadata and optional fields" in {
      new Rfc9728MetadataTests(this).withExtraMetadataAndOptionalFields()
    }
    "RFC 9728 - protected resource metadata: signed_metadata JWT" in {
      new Rfc9728MetadataTests(this).withSignedMetadata()
    }
    "Static Response" in {
      new StaticResponseTests(this)
    }
    "Http static asset" in {
      new HTTPStaticAssetTests(this)
    }
    "Disable HTTP/1.0" in {
      new DisableHTTP10Tests(this)
    }
    "Query param transformer" in {
      new QueryParamTransformerTests(this)
    }
    "Read only requests" in {
      new ReadOnlyRequestsTests(this)
    }
    "Response body xml-to-json" in {
      new ResponseBodyXmlToJsonTests(this)
    }
    "User-Agent details extractor" in {
      new UserAgentDetailsExtractorTests(this)
    }
    "User-Agent details extractor + User-Agent header" in {
      new UserAgentDetailsExtractorUserAgentHeaderTests(this)
    }
    "User-Agent details extractor + User-Agent endpoint" in {
      new UserAgentDetailsExtractorUserAgentEndpointTests(this)
    }
    "Request body xml-to-json" in {
      new RequestBodyXmlToJsonTests(this)
    }
    "Jwt signer" in {
      new JwtSignerTests(this).default()
    }
    "Jwt signer should not replace the incoming token" in {
      new JwtSignerTests(this).shouldNotReplaceTheIncomingToken()
    }
    "Jwt verification only (without verifier)" in {
      new JwtVerificationOnlyTests(this).withoutVerifier()
    }
    "Jwt verification only (without token)" in {
      new JwtVerificationOnlyTests(this).withoutToken()
    }
    "Jwt verification only with token" in {
      new JwtVerificationOnlyTests(this).withToken()
    }
    "Jwt verifiers" in {
      new JwtVerifiersTests(this)
    }
    "Jwt user extractor" in {
      new JwtUserExtractorTests(this)
    }
    "Otoroshi Health endpoint" in {
      new OtoroshiHealthEndpointTests(this)
    }
    "Public/Private paths" in {
      new PublicPrivatePathsTests(this)
    }
    "Remove cookies in" in {
      new RemoveCookiesInTests(this)
    }
    "Remove cookies out" in {
      new RemoveCookiesOutTests(this)
    }
    "Basic auth. from auth. module" in {
      new BasicAuthFromAuthModuleTests(this)
    }
    "Request Echo" in {
      new RequestEchoTests(this)
    }
    "Request body Echo" in {
      new RequestBodyEchoTests(this)
    }
    "Custom quotas (per route)" in {
      new CustomQuotasTests(this).perRoute()
    }
    "Custom quotas (global)" in {
      new CustomQuotasTests(this).global()
    }
    "Defer Responses" in {
      new DeferResponsesTests(this)
    }
    "Websocket json format validator (drop)" in {
      new WebsocketJsonFormatValidatorTests(this).drop()
    }
    "Websocket json format validator (close connection)" in {
      new WebsocketJsonFormatValidatorTests(this).closeConnection()
    }
    "Websocket content validator" in {
      new WebsocketContentValidatorTests(this)
    }
    "Websocket type validator" in {
      new WebsocketTypeValidatorTests(this)
    }
    "Websocket size validator" in {
      new WebsocketSizeValidatorTests(this)
    }
    "S3Backend" taggedAs Docker in {
      new S3BackendTests(this)
    }
    "Time Restricted Access Plugin" in {
      new TimeRestrictedAccessPluginTests(this)
    }
    "Security Headers Plugin" in {
      new SecurityHeadersPluginTests(this)
    }
    "Static backend" in {
      new StaticBackendTests(this)
    }
    "Context Validator" in {
      new ContextValidatorTests(this)
    }
    "Conditional plugin" in {
      new ConditionalPluginTests(this)
    }
    "HTTP Client Cache - add cache headers when method, status, and content-type match" in {
      new HTTPClientCacheTests(this).addCacheHeadersWhenMethodStatusAndContentTypeMatch()
    }
    "HTTP Client Cache - does not add cache headers if HTTP method does not match" in {
      new HTTPClientCacheTests(this).doesNotAddCacheHeadersIfHTTPMethodDoesNotMatch()
    }
    "HTTP Client Cache - does not add cache headers if status does not match" in {
      new HTTPClientCacheTests(this).doesNotAddCacheHeadersIfStatusDoesNotMatch()
    }
    "HTTP Client Cache - does not add cache headers if content type does not match" in {
      new HTTPClientCacheTests(this).doesNotAddCacheHeadersIfContentTypeDoesNotMatch()
    }
    "HTTP Client Cache - matches wildcard mime type '*'" in {
      new HTTPClientCacheTests(this).matchesWildcardMimeType()
    }
    "Authentication - in memory" taggedAs Browser in {
      new AuthenticationTests(this).inMemory()
    }
    "Authentication - pass with apikey" taggedAs Browser in {
      new AuthenticationTests(this).passWithApikey()
    }
    "Multi Authentication - one module" taggedAs Browser in {
      new MultiAuthenticationTests(this).oneModule()
    }
    "Multi Authentication - keycloak and in memory authentication" taggedAs Browser in {
      new MultiAuthenticationTests(this).keycloakAndInMemoryAuthentication()
    }
    "Multi Authentication - pass with apikey" taggedAs Browser in {
      new MultiAuthenticationTests(this).passWithApikey()
    }
    "Multi Authentication - email flow" taggedAs Browser in {
      new MultiAuthenticationTests(this).emailFlow()
    }
    "OAuth2 caller - password flow" taggedAs Docker in {
      new OAuth2CallerTests(this)
    }
    "Simple Basic Auth" in {
      new SimpleBasicAuthTests(this)
    }
    "Cookies validation" in {
      new CookiesValidationTests(this)
    }
    "Image Replacer" in {
      new ImageReplacerTests(this)
    }
    "External request validator - pass validator" in {
      new ExternalRequestValidatorTests(this).valid()
    }
    "External request validator - reject validator" in {
      new ExternalRequestValidatorTests(this).rejectRequest()
    }
    "Send otoroshi headers back" in {
      new SendOtoroshiHeadersBackTests(this)
    }
    "User profile endpoint" taggedAs Browser in {
      new UserProfileEndpointTests(this)
    }
    "Apikey mandatory metadata" in {
      new ApikeyMandatoryMetadataTests(this)
    }
    "Robots" in {
      new RobotsTests(this)
    }
    "User logged in expected" taggedAs Browser in {
      new NgAuthModuleExpectedUserTests(this)
    }
    "IP block list" in {
      new IpAddressBlockListTests(this)
    }
    "IP Allowed list" in {
      new IpAddressAllowedListTests(this)
    }
    "Request body json-to-xml" in {
      new RequestBodyJsonToXMLTests(this)
    }
    "Response body json-to-xml" in {
      new ResponseBodyJsonToXMLTests(this)
    }
    "Apikey mandatory tags" in {
      new ApikeyMandatoryTagsTests(this)
    }
    "User extraction from auth. module" taggedAs Browser in {
      new NgAuthModuleUserExtractorTests(this)
    }
    "Expected consumer" taggedAs Browser in {
      new NgExpectedConsumerTests(this)
    }
    "Generic allowed list" in {
      new GenericAllowedListTests(this)
    }
    "Generic block list" in {
      new GenericBlockListTests(this)
    }
    "Allowed users only" taggedAs Browser in {
      new HasAllowedUsersValidatorTests(this)
    }
    "Regex Response Headers Rewriter" in {
      new RegexResponseHeadersRewriterTests(this)
    }
    "GraphQL Composer - json" in {
      new GraphQLBackendTests(this).jsonDirective()
    }
    "GraphQL Composer - mock" in {
      new GraphQLBackendTests(this).mockDirective()
    }
    "GraphQL Composer - permissions" in {
      new GraphQLBackendTests(this).permissions()
    }
    "Swagger UI Plugin" in {
      new SwaggerUIPluginTests(this).run()
    }
    "Response Body length limiter - valid call" in {
      new ResponseBodyLengthLimiterTests(this).validCall()
    }
    "Response Body length limiter - too big body" in {
      new ResponseBodyLengthLimiterTests(this).tooBigBody()
    }
    "Response Body length limiter - chunk body" in {
      new ResponseBodyLengthLimiterTests(this).chunkBody()
    }
    "Request Body length limiter - valid call" in {
      new RequestBodyLengthLimiterTests(this).validCall()
    }
    "Request Body length limiter - too big body" in {
      new RequestBodyLengthLimiterTests(this).tooBigBody()
    }
    "Request Body length limiter - chunk body" in {
      new RequestBodyLengthLimiterTests(this).chunkBody()
    }
    "Wasm Access Control - good" in {
      new WasmAccessControlTests(this).good()
    }
    "Wasm Access Control - bad" in {
      new WasmAccessControlTests(this).bad()
    }
    "Wasm Backend" in {
      new WasmBackendTests(this)
    }
    "Open Policy Agent (OPA)" in {
      new WasmOPATests(this)
    }
    "Wasm Pre Route" in {
      new WasmPreRouteTests(this)
    }
    "Wasm Request Transformer" in {
      new WasmRequestTransformerTests(this)
    }
    "Wasm Response Transformer" in {
      new WasmResponseTransformerTests(this)
    }
    "Wasm Route Matcher" in {
      new WasmRouteMatcherTests(this)
    }
    "Wasm Websocket transformer" in {
      new WasmWebsocketTransformerTests(this)
    }
    "X-Forwarded-* headers" in {
      new XForwardedHeadersTests(this)
    }
    "Redirection" in {
      new RedirectionTests(this)
    }
    "Endless HTTP responses" in {
      new EndlessHTTPresponsesTests(this)
    }
    "Coraza WAF" in {
      new CorazaWAFTests(this)
    }
    "Zip Backend" in {
      new ZipBackendTests(this)
    }
    "Public quotas" in {
      new NgServiceQuotasTests(this)
    }
    "Custom throttling" in {
      new NgCustomThrottlingTests(this)
    }
    "Global Maintenance mode" in {
      new GlobalMaintenanceModeTests(this)
    }
    "Apikey quotas" in {
      new ApikeyQuotasTests(this)
    }
    "Apikey legacy quotas reporting" in {
      new LegacyQuotasReportingTests(this)
    }
    "RBAC - allow" in {
      new RBACTests(this).allow()
    }
    "RBAC - unauthorized role" in {
      new RBACTests(this).testUnauthorizedRole()
    }
    "RBAC - test no roles" in {
      new RBACTests(this).testNoRoles()
    }
    "RBAC - test wrong role prefix" in {
      new RBACTests(this).testWrongRolePrefix()
    }
    "RBAC - test deny rules" in {
      new RBACTests(this).testDenyRules()
    }
    "RBAC - test allow all" in {
      new RBACTests(this).testAllowAll()
    }
    "Routing Restrictions - test AllowedPath" in {
      new RoutingRestrictionsTests(this).testAllowedPath()
    }
    "Routing Restrictions - test ForbiddenPath" in {
      new RoutingRestrictionsTests(this).testForbiddenPath()
    }
    "Routing Restrictions - test NotFoundPath" in {
      new RoutingRestrictionsTests(this).testNotFoundPath()
    }
    "Routing Restrictions - test AllowLastTrue" in {
      new RoutingRestrictionsTests(this).testAllowLastTrue()
    }
    "Routing Restrictions - test AllowLastFalse" in {
      new RoutingRestrictionsTests(this).testAllowLastFalse()
    }
    "Routing Restrictions - test ForbiddenOverridesAllowed" in {
      new RoutingRestrictionsTests(this).testForbiddenOverridesAllowed()
    }
    "Routing Restrictions - test MultiplePaths" in {
      new RoutingRestrictionsTests(this).testMultiplePaths()
    }
    "Routing Restrictions - test EmptyRestrictions" in {
      new RoutingRestrictionsTests(this).testEmptyRestrictions()
    }
    "Routing Restrictions - test RegexPatterns" in {
      new RoutingRestrictionsTests(this).testRegexPatterns()
    }
    "JQ Transform request" in {
      new JQTransformRequestTests(this)
    }
    "JQ Transform response" in {
      new JQTransformResponseTests(this)
    }
    "JsonSchemaRequestValidator - accepts valid body" in {
      new JsonSchemaRequestValidatorTests(this).acceptsValidBody()
    }
    "JsonSchemaRequestValidator - rejects invalid body when failOn is true" in {
      new JsonSchemaRequestValidatorTests(this).rejectsInvalidBodyWithFailOn()
    }
    "JsonSchemaRequestValidator - passes through when failOn is false" in {
      new JsonSchemaRequestValidatorTests(this).passThroughWithFailOff()
    }
    "JsonSchemaRequestValidator - skips non-JSON content-type" in {
      new JsonSchemaRequestValidatorTests(this).skipsNonJsonContentType()
    }
    "JsonSchemaResponseValidator - accepts valid response" in {
      new JsonSchemaResponseValidatorTests(this).acceptsValidResponse()
    }
    "JsonSchemaResponseValidator - rejects invalid response when failOn is true" in {
      new JsonSchemaResponseValidatorTests(this).rejectsInvalidResponseWithFailOn()
    }
    "JsonSchemaResponseValidator - passes through when failOn is false" in {
      new JsonSchemaResponseValidatorTests(this).passThroughWithFailOff()
    }
    "JQ" in {
      new JQTests(this)
    }
    "Otoroshi headers in" in {
      new OtoroshiHeadersInTests(this)
    }
    "Otoroshi Challenge" in {
      new OtoroshiChallengeTests(this)
    }
    "Otoroshi JWKS endpoint" in {
      new OtoroshiJWKSEndpointTests(this)
    }
    "Otoroshi Metrics Endpoint" in {
      new OtoroshiMetricsEndpointTests(this)
    }
    "Workflow Access Control" in {
      new WorkflowAccessControlTests(this)
    }
    "Workflow Backend" in {
      new WorkflowBackendTests(this)
    }
    "Workflow Transform Request" in {
      new WorkflowTransformRequestTests(this)
    }
    "Workflow Transform Response" in {
      new WorkflowTransformResponseTests(this)
    }
    "Remote tunnels calls - leader to leader - call a private API through a tunnel" in {
      new RemoteTunnelCallsTests(this).leaderToLeaderCallPrivateAPI()
    }
    "Websocket JQ Transformer" in {
      new WebsocketJQTransformerTests(this)
    }
    "React2SShellDetector" in {
      new React2SShellDetectorTests(this)
    }
    "Traffic Mirroring" in {
      new TrafficMirroringTests(this)
    }
    "Regex request body rewriter" in {
      new RegexRequestBodyRewriterTests(this)
    }
    "Regex response body rewriter" in {
      new RegexResponseBodyRewriterTests(this)
    }
    "Globally denied domain names" in {
      new NgIncomingRequestValidatorDeniedDomainNamesTests(this)
    }
    "Globally allowed domain names" in {
      new NgIncomingRequestValidatorAllowedDomainNamesTests(this)
    }
//    "Coraza WAF applies to all requests" in {
//      new GlobalCorazaWafTests(this)
//    }
    "call route on *.oto.bar over HTTPS" in {
      new OtoBarHttpsRouteSpec(this)
    }
    "Client certificate only" in {
      new NgHasClientCertValidatorTests(this)
    }
    "Client certificate matching" in {
      new NgHasClientCertMatchingValidatorTests(this)
    }
    "Client certificate matching (over http)" in {
      new NgHasClientCertMatchingHttpValidatorTests(this)
    }
    "Client Certificate + Api Key only" in {
      new NgHasClientCertMatchingApikeyValidatorTests(this)
    }
    "Client certificate header - Only send PEM" in {
      new NgClientCertChainHeaderTests(this)
        .onlySendPEM()
        .futureValue
    }
    "Client certificate header - Only send DNs" in {
      new NgClientCertChainHeaderTests(this)
        .onlySendDNs()
        .futureValue
    }
    "Client certificate header - Only send chain" in {
      new NgClientCertChainHeaderTests(this)
        .onlySendChain()
        .futureValue
    }
    "Client certificate as apikey" in {
      new NgCertificateAsApikeyTests(this)
        .run()
        .futureValue
    }
    "Canary mode" in {
      new CanaryModeTests(this)
    }
    "Fail2ban - ban client after max failed attempts" in {
      new Fail2BanTests(this).banClientAfterMaxFailedAttempts()
    }
    "Fail2ban - not ban client on successful requests" in {
      new Fail2BanTests(this).notBanClientOnSuccessfulRequests()
    }
    "Fail2ban - not ban ignored identifiers" in {
      new Fail2BanTests(this).notBanIgnoredIdentifiers()
    }
    "Fail2ban - not ban ignored identifiers given as a cidr" in {
      new Fail2BanTests(this).notBanIgnoredCidrIdentifiers()
    }
    "Fail2ban - permanently block blocked identifiers" in {
      new Fail2BanTests(this).permanentlyBlockBlockedIdentifiers()
    }
    "Fail2ban - only apply to URLs matching allow rules" in {
      new Fail2BanTests(this).onlyApplyToURLsMatchingAllowRules()
    }
    "Fail2ban - only apply to URLs matching block rules" in {
      new Fail2BanTests(this).notApplyToURLsMatchingBlockRules()
    }
    "Fail2ban - count failures from multiple status codes" in {
      new Fail2BanTests(this).countFailuresFromMultipleStatusSodes()
    }
    "Fail2ban - unban client after ban time expires" in {
      new Fail2BanTests(this).unbanClientAfterBanTimeExpires()
    }
    "Fail2ban - reset counter after detection window expires" in {
      new Fail2BanTests(this).resetCounterAfterDetectionWindowExpires()
    }
    "OpenFGA Validator" taggedAs Docker in {
      new OpenFGAValidatorTests(this).run()
    }
    // "Kubernetes integration - leader should be healthy" in {
    //   new KubernetesIntegrationTests(this)
    //     .clusterWithOneLeader()
    //     .futureValue(Timeout(Span(30, Minutes)))
    // }
    // "Kubernetes integration - be able to scan entities in a namespace" in {
    //   new KubernetesIntegrationTests(this)
    //     .scanEntities()
    //     .futureValue(Timeout(Span(30, Minutes)))
    // }
    // "Kubernetes integration - build at runtime" in {
    //   new KubernetesIntegrationTests(this)
    //     .build()
    //     .futureValue(Timeout(Span(30, Minutes)))
    // }
    // "Kubernetes integration - trigger scanner job" in {
    //   new KubernetesIntegrationTests(this)
    //     .triggerScannerJob()
    //     .futureValue(Timeout(Span(30, Minutes)))
    // }
    "gRPC Web plugin" taggedAs Docker in {
      new GrpcWebTests(this)
        .run()
        .futureValue(Timeout(Span(30, Minutes)))
    }
    "gRPC Web plugin should apply authorization rules" taggedAs Docker in {
      new GrpcWebTests(this)
        .authorizationRules()
        .futureValue
    }
    "Local token bucket" in {
      new LocalTokenBucketTests(this)
        .run()
        .futureValue
    }
    "Rate limiting - a denied call is never counted" in {
      new RateLimitingTests(this).deniedCallIsNeverCounted()
    }
    "Rate limiting - a key whose throttling settings change gets a counter that follows them" in {
      new RateLimitingTests(this).strategyFollowsItsConfig()
    }
    "Rate limiting - a call denied by the daily quota counts nothing" in {
      new RateLimitingTests(this).deniedByDailyQuotaCountsNothing()
    }
    "Rate limiting - the fixed window enforces the daily quota" in {
      new RateLimitingTests(this).fixedWindowEnforcesDailyQuota()
    }
    "Rate limiting - the fixed window serves exactly its window" in {
      new RateLimitingTests(this).fixedWindowServesExactlyItsWindow()
    }
    "Rate limiting - the token bucket keeps its tokens for served calls" in {
      new RateLimitingTests(this).tokenBucketKeepsItsTokensForServedCalls()
    }
    "izanami v2 proxy - should call izanami correctly" in {
      new IzanamiV2ProxyTests(this).izanamiCallShouldBeCorrect()
    }
    "izanami v2 proxy - should add request context if specified" in {
      new IzanamiV2ProxyTests(this).contextShouldBeUsedWhenNeeded()
    }
    "OIDCJwtVerifier" in {
      new OIDCJwtVerifierTests(this).verifyOIDC()
    }
    "OAuth2TokenExchange - basic exchange" in {
      new OAuth2TokenExchangeTests(this).tokenExchangeBasic()
    }
    "OAuth2TokenExchange - opaque token (no jwt verifier)" in {
      new OAuth2TokenExchangeTests(this).tokenExchangeNoJwtVerifier()
    }
    "OAuth2TokenExchange - IdP failure" in {
      new OAuth2TokenExchangeTests(this).tokenExchangeIdpFailure()
    }
    "Remote Catalogs - deploy with admin API" in {
      new RemoteCatalogsTests(this).deployWithAdminApi()
    }
    "Remote Catalogs - deploy with plugin" in {
      new RemoteCatalogsTests(this).deployWithPlugin()
    }
    "Remote Catalogs - deploy many with plugin" in {
      new RemoteCatalogsTests(this).deployManyWithPlugin()
    }
  }
}

// response compressors: sbt "testOnly functional.ResponseCompressorSpec"
class ResponseCompressorSpec extends PluginsTestSpecBase {
  s"response compressors" should {
    "compress with gzip when the client accepts it" in {
      new GzipResponseCompressorTests(this).gzipCompressesTheResponse()
    }
    "compress with brotli when the client accepts it" in {
      new GzipResponseCompressorTests(this).brotliCompressesTheResponse()
    }
  }
}

// brotli compression: sbt "testOnly functional.BrotliResponseCompressorSpec"
// the browser part alone: sbt "testOnly functional.BrotliResponseCompressorSpec -- -n Browser"
class BrotliResponseCompressorSpec extends PluginsTestSpecBase {
  // browsers only ask for br over https
  override def serveHttps: Boolean = true
  s"brotli response compressor" should {
    "ship the brotli native library of every platform" in {
      new BrotliResponseCompressorTests(this).shipsEveryNative()
    }
    "compress a small body" in {
      new BrotliResponseCompressorTests(this).compressesASmallBody()
    }
    "keep a large chunked body whole" in {
      new BrotliResponseCompressorTests(this).keepsALargeChunkedBodyWhole()
    }
    "close the brotli stream of an empty body" in {
      new BrotliResponseCompressorTests(this).closesTheStreamOfAnEmptyBody()
    }
    "only compress when the client accepts brotli" in {
      new BrotliResponseCompressorTests(this).onlyCompressesWhenTheClientAcceptsBrotli()
    }
    "leave encoded, binary, blocked and empty responses alone" in {
      new BrotliResponseCompressorTests(this).leavesSomeResponsesAlone()
    }
    "encode once what comes compressed from the backend" in {
      new BrotliResponseCompressorTests(this).recompressesWhatComesCompressedFromTheBackend()
    }
    "pass responses through when the native library is unavailable" in {
      new BrotliResponseCompressorTests(this).passesThroughWithoutTheNativeLibrary()
    }
    "never turn a backend failure into a valid body" in {
      new BrotliResponseCompressorTests(this).neverTurnsABackendFailureIntoAValidBody()
    }
    "keep the actor system alive under load" in {
      new BrotliResponseCompressorTests(this).keepsTheActorSystemAliveUnderLoad()
    }
    "flush every chunk" in {
      new BrotliResponseCompressorTests(this).flushesEveryChunk()
    }
    "get a large page whole in a browser" taggedAs Browser in {
      new BrotliResponseCompressorTests(this).browserGetsALargePageWhole()
    }
    "parse a large json in a browser" taggedAs Browser in {
      new BrotliResponseCompressorTests(this).browserParsesALargeJson()
    }
    "run a large script in a browser" taggedAs Browser in {
      new BrotliResponseCompressorTests(this).browserRunsALargeScript()
    }
    "receive server sent events as they come in a browser" taggedAs Browser in {
      new BrotliResponseCompressorTests(this).browserReceivesServerSentEventsAsTheyCome()
    }
  }
}

// the fields of a certificate read from its chain: sbt "testOnly functional.CertificatesFromChainSpec"
class CertificatesFromChainSpec extends PluginsTestSpecBase {
  s"certificates" should {
    "be answered by the ocsp responder with the validity of their chain" in {
      new OcspProjectionFromChainTests(this)
    }
  }
}
