package otoroshi.api.plan

import otoroshi.env.Env
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

/**
 * What a reference of an entity points to
 */
sealed trait ReferenceTarget {
  def json: JsValue
}

object ReferenceTarget {

  /**
   * an entity of the admin api, by the `<group>/<kind>` of its resource. `byDn` when the reference can also be the
   * subject DN of a certificate, like the certificates of a tls configuration
   */
  case class Entity(kind: String, byDn: Boolean = false) extends ReferenceTarget {
    def json: JsValue = Json.obj("type" -> "entity", "kind" -> kind)
  }

  /**
   * a plugin: a classpath plugin (`cp:<class>`) or the id of a script
   */
  case object Plugin extends ReferenceTarget {
    def json: JsValue = Json.obj("type" -> "plugin")
  }

  /**
   * a plan of an api, the api being in the payload or stored
   */
  case class ApiPlan(apiId: String) extends ReferenceTarget {
    def json: JsValue = Json.obj("type" -> "api_plan", "kind" -> ReferenceKinds.Api, "api" -> apiId)
  }

  /**
   * a part of the entity itself (the flows of an api, its backends, its backend clients)
   */
  case class Inner(what: String, ids: Set[String]) extends ReferenceTarget {
    def json: JsValue = Json.obj("type" -> "inner", "of" -> what)
  }
}

/**
 * A reference found in the json of an entity
 *
 * @param path     the json pointer of the reference in the entity
 * @param target   what it points to
 * @param id       the id it points to
 * @param fallback what the entity does when the reference is missing, when it is not an error (a default is used)
 */
case class EntityReference(path: String, target: ReferenceTarget, id: String, fallback: Option[String] = None) {
  def prefixed(base: String): EntityReference = copy(path = base + path)
}

object ReferenceKinds {
  val Route            = "proxy.otoroshi.io/Route"
  val Backend          = "proxy.otoroshi.io/Backend"
  val RouteComposition = "proxy.otoroshi.io/RouteComposition"
  val RouteTemplate    = "proxy.otoroshi.io/RouteTemplate"
  val ErrorTemplate    = "proxy.otoroshi.io/ErrorTemplate"
  val ServiceGroup     = "organize.otoroshi.io/ServiceGroup"
  val Tenant           = "organize.otoroshi.io/Tenant"
  val Organization     = "organize.otoroshi.io/Organization"
  val Team             = "organize.otoroshi.io/Team"
  val Apikey           = "apim.otoroshi.io/Apikey"
  val Certificate      = "pki.otoroshi.io/Certificate"
  val JwtVerifier      = "security.otoroshi.io/JwtVerifier"
  val AuthModule       = "security.otoroshi.io/AuthModule"
  val DataExporter     = "events.otoroshi.io/DataExporter"
  val Script           = "plugins.otoroshi.io/Script"
  val WasmPlugin       = "plugins.otoroshi.io/WasmPlugin"
  val Workflow         = "plugins.otoroshi.io/Workflow"
  val GlobalConfig     = "config.otoroshi.io/GlobalConfig"
  val Api              = "apis.otoroshi.io/Api"
  val ApiSubscription  = "apis.otoroshi.io/ApiSubscription"
  val HttpListener     = "http-listeners.proxy.otoroshi.io/HttpListener"
  val GreenScore       = "green-score.extensions.otoroshi.io/GreenScore"
  val CorazaConfig     = "coraza-waf.extensions.otoroshi.io/CorazaConfig"
  val RemoteCatalog    = "catalogs.otoroshi.io/RemoteCatalog"

  // kinds stored in the same place: an organization is a tenant
  val aliases: Map[String, String] = Map(Organization -> Tenant)

  def canonical(kind: String): String = aliases.getOrElse(kind, kind)
}

/**
 * Walks a json value along a dotted path, `[]` going through the items of an array: `backend.targets[].tls_config`.
 * The values found come with their json pointer
 */
object ReferencePath {

  private sealed trait Segment
  private case class Field(name: String) extends Segment
  private case object Each               extends Segment

  private val cache = new scala.collection.concurrent.TrieMap[String, Seq[Segment]]()

  private def parse(path: String): Seq[Segment] = cache.getOrElseUpdate(
    path,
    path.split("\\.").toSeq.filter(_.nonEmpty).flatMap { part =>
      if (part.endsWith("[]")) {
        val name = part.dropRight(2)
        if (name.isEmpty) Seq(Each) else Seq(Field(name), Each)
      } else Seq(Field(part))
    }
  )

  def escape(segment: String): String = segment.replace("~", "~0").replace("/", "~1")

  def at(json: JsValue, path: String): Seq[(String, JsValue)] = {
    parse(path).foldLeft(Seq(("", json))) { (current, segment) =>
      current.flatMap { case (pointer, value) =>
        segment match {
          case Field(name) =>
            value match {
              case obj: JsObject => obj.value.get(name).map(v => (s"$pointer/${escape(name)}", v)).toSeq
              case _             => Seq.empty
            }
          case Each        =>
            value match {
              case arr: JsArray => arr.value.zipWithIndex.map { case (v, idx) => (s"$pointer/$idx", v) }.toSeq
              case _            => Seq.empty
            }
        }
      }
    }
  }

  /**
   * the ids found at the path: a string, or the strings of an array of strings. Empty strings are not references
   */
  def ids(json: JsValue, path: String, target: ReferenceTarget, fallback: Option[String] = None): Seq[EntityReference] =
    at(json, path).flatMap {
      case (pointer, JsString(value)) if value.trim.nonEmpty => Seq(EntityReference(pointer, target, value.trim, fallback))
      case (pointer, JsArray(values))                        =>
        values.zipWithIndex.collect {
          case (JsString(value), idx) if value.trim.nonEmpty =>
            EntityReference(s"$pointer/$idx", target, value.trim, fallback)
        }
      case _                                                 => Seq.empty
    }
}

/**
 * The references of the entities of an extension, given by an admin extension (see
 * AdminExtension.entityReferences): the json is the entity, the paths of the references are relative to it
 */
case class EntityReferencesRule(kind: String, extract: JsValue => Seq[EntityReference])

/**
 * The references in the configuration of a plugin, given by an admin extension (see
 * AdminExtension.pluginReferences): `plugin` is the id of the plugin (`cp:<class>`), the json is its configuration and
 * the paths of the references are relative to it
 */
case class PluginReferencesRule(plugin: String, extract: JsValue => Seq[EntityReference])

/**
 * The references between entities, written by hand: nothing in the formats of the entities nor in the schemas of the
 * admin api tells that a field holds the id of another entity. Every entity gets:
 * - the references of its location (`_loc`) to its tenant and its teams
 * - the references of its kind (the backend of a route, the authorized entities of an apikey, ...)
 * - the references found at any depth: the certificates of the tls configurations (`tls_config`, `mtlsConfig`, ...)
 *   and of the `certId` fields, and the plugin instances (`plugins` arrays) with the references in their configuration
 * The admin extensions add the ones of their entities and of their plugins.
 *
 * What a reference may point to without being an error (a value computed at runtime `${...}`, a `*` pattern) is left
 * to the planner.
 */
object EntityReferences {

  import ReferenceKinds.*
  import ReferencePath.ids

  private def entity(kind: String): ReferenceTarget = ReferenceTarget.Entity(kind)
  private val certificate: ReferenceTarget          = ReferenceTarget.Entity(Certificate)
  private val certificateOrDn: ReferenceTarget      = ReferenceTarget.Entity(Certificate, byDn = true)

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // locations

  private def location(kind: String, json: JsValue): Seq[EntityReference] = kind match {
    case Tenant | Organization => Seq.empty
    // a team is located in the tenant it belongs to
    case Team                  => ids(json, "tenant", entity(Tenant))
    case _                     =>
      ids(json, "_loc.tenant", entity(Tenant)) ++ ids(json, "_loc.teams", entity(Team))
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // kinds

  private def route(json: JsValue): Seq[EntityReference] =
    ids(json, "backend_ref", entity(Backend)) ++
    // the routes of an api belong to a virtual group of the api, which is not stored
    ids(json, "groups", entity(ServiceGroup)).filterNot(_.id.startsWith("virtual_group_for_")) ++
    ids(json, "bound_listeners", entity(HttpListener)) ++
    ids(json, "api_ref", entity(Api))

  private def authorizations(json: JsValue): Seq[EntityReference] = {
    def targetOf(kind: String): Option[ReferenceTarget] = kind match {
      case "group"             => entity(ServiceGroup).some
      case "route"             => entity(Route).some
      case "api"               => entity(Api).some
      case "route-composition" => entity(RouteComposition).some
      // service descriptors are gone, what was authorized on them is not checked
      case "service"           => None
      case _                   => entity(ServiceGroup).some
    }
    val prefixes                                        = Seq("route-composition", "group", "service", "route", "api")
    def prefixed(pointer: String, value: String): Option[EntityReference] = {
      prefixes.find(p => value.startsWith(s"${p}_")) match {
        case Some(prefix) => targetOf(prefix).map(t => EntityReference(pointer, t, value.substring(prefix.length + 1)))
        case None         => EntityReference(pointer, entity(ServiceGroup), value).some
      }
    }
    val modern                                          = ReferencePath.at(json, "authorizations[]").flatMap {
      case (pointer, JsString(value)) if value.nonEmpty => prefixed(pointer, value)
      case (pointer, obj: JsObject)                     =>
        val id = obj.select("id").asOpt[String].getOrElse("")
        if (id.isEmpty) None
        else targetOf(obj.select("kind").asOpt[String].getOrElse("group")).map(t => EntityReference(s"$pointer/id", t, id))
      case _                                            => None
    }
    val legacy                                          = ReferencePath.at(json, "authorizedEntities[]").flatMap {
      case (pointer, JsString(value)) if value.nonEmpty => prefixed(pointer, value)
      case _                                            => None
    }
    // the three forms are written together and read merged: an entity authorized through several of them is one
    // reference
    distinct(modern ++ legacy ++ ids(json, "authorizedGroup", entity(ServiceGroup)))
  }

  private def distinct(refs: Seq[EntityReference]): Seq[EntityReference] =
    refs
      .foldLeft((Set.empty[(ReferenceTarget, String)], Seq.empty[EntityReference])) { case ((seen, acc), ref) =>
        val key = (ref.target, ref.id)
        if (seen.contains(key)) (seen, acc) else (seen + key, acc :+ ref)
      }
      ._2

  private def apikey(json: JsValue): Seq[EntityReference] = {
    val apiRef = json.select("apiRef").asOpt[JsObject].getOrElse(Json.obj())
    val apiId  = apiRef.select("api").asOpt[String].getOrElse("")
    authorizations(json) ++
    ids(json, "apiRef.api", entity(Api)) ++
    (if (apiId.nonEmpty) ids(json, "apiRef.plan", ReferenceTarget.ApiPlan(apiId)) else Seq.empty) ++
    ids(json, "apiRef.sub", entity(ApiSubscription)) ++
    ids(json, "apiRef.credential", entity(Apikey))
  }

  private def api(json: JsValue): Seq[EntityReference] = {
    def idsOf(path: String): Set[String]       =
      ReferencePath.at(json, path).collect { case (_, JsString(id)) if id.nonEmpty => id }.toSet
    val backends                               = idsOf("backends[].id")
    val flows                                  = idsOf("flows[].id")
    val clients                                = idsOf("clients_backend_config[].id") + "default_backend_client"
    // the backend of a route is one of the backends of the api, or a stored backend
    val routeBackends                          = ReferencePath.at(json, "routes[].backend").collect {
      case (pointer, JsString(id)) if id.nonEmpty && backends.contains(id) =>
        EntityReference(pointer, ReferenceTarget.Inner("backends of the api", backends), id)
      case (pointer, JsString(id)) if id.nonEmpty                          =>
        EntityReference(pointer, entity(Backend), id)
    }
    val plans                                  = ReferencePath.at(json, "plans[]").flatMap { case (pointer, plan) =>
      val conf = plan.select("access_mode_configuration").asOpt[JsValue].getOrElse(JsNull)
      (plan.select("access_mode_configuration_type").asOpt[String].getOrElse("keyless") match {
        case "jwt"           => ids(conf, "verifier", entity(JwtVerifier))
        case "oauth2-remote" => ids(conf, "verifier", entity(AuthModule))
        case "mtls"          => ids(conf, "trusted_ca_refs", certificate)
        case "oauth2-local"  => ids(conf, "default_key_pair", certificate)
        case "apikey"        => authorizations(conf)
        case _               => Seq.empty
      }).map(_.prefixed(s"$pointer/access_mode_configuration")) ++
      ids(plan, "plugins.flow_ref", ReferenceTarget.Inner("flows of the api", flows)).map(_.prefixed(pointer))
    }
    routeBackends ++
    ids(json, "routes[].flow_ref", ReferenceTarget.Inner("flows of the api", flows)) ++
    ids(
      json,
      "backends[].client",
      ReferenceTarget.Inner("backend clients of the api", clients),
      "the default backend client is used".some
    ) ++
    ids(json, "external_routes.ids", entity(Route)) ++
    ids(json, "groups", entity(ServiceGroup)) ++
    plans
  }

  private def apiSubscription(json: JsValue): Seq[EntityReference] = {
    val apiId = json.select("api_ref").asOpt[String].getOrElse("")
    ids(json, "api_ref", entity(Api)) ++
    (if (apiId.nonEmpty) ids(json, "plan_ref", ReferenceTarget.ApiPlan(apiId)) else Seq.empty) ++
    ids(json, "token_refs[].apikey", entity(Apikey))
  }

  // a custom filter or transformation of a data exporter: a wasm plugin, a workflow or a plugin
  private def exporterRef(json: JsValue, path: String): Seq[EntityReference] = {
    ReferencePath.at(json, path).flatMap { case (pointer, conf) =>
      val ref = conf.select("ref").asOpt[String].getOrElse("")
      if (ref.trim.isEmpty) Seq.empty
      else {
        val target = conf.select("kind").asOpt[String].map(_.toLowerCase).getOrElse("plugin") match {
          case "wasm"     => entity(WasmPlugin)
          case "workflow" => entity(Workflow)
          case _          => ReferenceTarget.Plugin
        }
        Seq(EntityReference(s"$pointer/ref", target, ref.trim))
      }
    }
  }

  private def dataExporter(json: JsValue): Seq[EntityReference] = {
    exporterRef(json, "customFilter") ++ exporterRef(json, "customTransform") ++
    (json.select("type").asOpt[String].getOrElse("") match {
      case "workflow" => ids(json, "config.ref", entity(Workflow))
      case "wasm"     => ids(json, "config.wasm_ref", entity(WasmPlugin))
      case "custom"   => ids(json, "config.ref", ReferenceTarget.Plugin)
      case _          => Seq.empty
    })
  }

  // the calls of a workflow to another workflow or to a wasm plugin, at any depth of its nodes
  private def workflow(json: JsValue): Seq[EntityReference] = {
    def walk(value: JsValue, pointer: String): Seq[EntityReference] = value match {
      case obj: JsObject =>
        val here = obj.select("function").asOpt[String] match {
          case Some("core.workflow_call") => ids(obj, "args.workflow_id", entity(Workflow))
          case Some("core.wasm_call")     => ids(obj, "args.wasm_plugin", entity(WasmPlugin))
          case _                          => Seq.empty
        }
        here.map(_.prefixed(pointer)) ++ obj.fields.flatMap { case (key, v) =>
          walk(v, s"$pointer/${ReferencePath.escape(key)}")
        }
      case arr: JsArray  => arr.value.zipWithIndex.flatMap { case (v, idx) => walk(v, s"$pointer/$idx") }.toSeq
      case _             => Seq.empty
    }
    walk(json.select("config").asOpt[JsValue].getOrElse(JsNull), "/config") ++
    walk(json.select("functions").asOpt[JsValue].getOrElse(JsNull), "/functions")
  }

  private val kindRules: Map[String, JsValue => Seq[EntityReference]] = Map(
    Route            -> route,
    RouteTemplate    -> (json => route(json.select("route").asOpt[JsValue].getOrElse(JsNull)).map(_.prefixed("/route"))),
    RouteComposition -> (json =>
      ids(json, "groups", entity(ServiceGroup)) ++ ids(json, "routes[].backend_ref", entity(Backend))
    ),
    ErrorTemplate    -> (json => ids(json, "serviceId", entity(Route)).filterNot(_.id == "global")),
    Apikey           -> apikey,
    Certificate      -> (json => ids(json, "caRef", certificate)),
    AuthModule       -> (json => ids(json, "wasmRef", entity(WasmPlugin)) ++ ids(json, "workflowRef", entity(Workflow))),
    DataExporter     -> dataExporter,
    GlobalConfig     -> (json =>
      ids(json, "backOfficeAuthRef", entity(AuthModule)) ++
      ids(json, "autoCert.caRef", certificate) ++
      ids(json, "tlsSettings.trustedCAsServer", certificateOrDn)
    ),
    Api              -> api,
    ApiSubscription  -> apiSubscription,
    GreenScore       -> (json => ids(json, "routes[].routeId", entity(Route))),
    Workflow         -> workflow
  )

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // plugins

  private def pluginClass(id: String): String = id.stripPrefix("cp:")

  private val authModule: ReferenceTarget   = entity(AuthModule)
  private val jwtVerifier: ReferenceTarget  = entity(JwtVerifier)
  private val workflowRef: ReferenceTarget  = entity(Workflow)
  private val catalog: ReferenceTarget      = entity(RemoteCatalog)
  private val coraza: ReferenceTarget       = entity(CorazaConfig)

  private def apikeyExtractor(config: JsValue): Seq[EntityReference] = {
    val apiId = config.select("api_id").asOpt[String].getOrElse("")
    ids(config, "api_id", entity(Api)) ++
    (if (apiId.nonEmpty) ids(config, "plan_id", ReferenceTarget.ApiPlan(apiId)) else Seq.empty)
  }

  // the wasm plugin a wasm configuration runs, when it is a stored one
  private def wasmSource(config: JsValue): Seq[EntityReference] = {
    val fromSource = config.select("source").asOpt[JsObject] match {
      case Some(source) if source.select("kind").asOpt[String].exists(_.equalsIgnoreCase("local")) =>
        ids(source, "path", entity(WasmPlugin)).map(_.prefixed("/source"))
      case _                                                                                    => Seq.empty
    }
    val fromRaw    = config.select("raw_source").asOpt[String] match {
      case Some(raw) if config.select("source").isEmpty && raw.startsWith("entity://") =>
        Seq(EntityReference("/raw_source", entity(WasmPlugin), raw.stripPrefix("entity://")))
      case Some(raw) if config.select("source").isEmpty && raw.startsWith("local://")  =>
        Seq(EntityReference("/raw_source", entity(WasmPlugin), raw.stripPrefix("local://")))
      case _                                                                           => Seq.empty
    }
    fromSource ++ fromRaw
  }

  private val wasmPlugins = Seq(
    "otoroshi.next.plugins.WasmRouteMatcher",
    "otoroshi.next.plugins.WasmPreRoute",
    "otoroshi.next.plugins.WasmBackend",
    "otoroshi.next.plugins.WasmAccessValidator",
    "otoroshi.next.plugins.WasmRequestTransformer",
    "otoroshi.next.plugins.WasmResponseTransformer",
    "otoroshi.next.plugins.WasmSink",
    "otoroshi.next.plugins.WasmOPA",
    "otoroshi.next.plugins.WasmRouter",
    "otoroshi.next.plugins.WasmWebsocketTransformer"
  )

  private val authModuleRefPlugins = Seq(
    "otoroshi.next.plugins.BasicAuthWithAuthModule",
    "otoroshi.next.plugins.OIDCJwtVerifier",
    "otoroshi.next.plugins.OAuth2TokenExchange",
    "otoroshi.next.plugins.OIDCAuthToken",
    "otoroshi.next.plugins.OAuth2AuthModuleCaller",
    "otoroshi.next.plugins.MandatoryConsumerPreset",
    "otoroshi.next.plugins.Auth0PasswordlessStartFlowEndpoint",
    "otoroshi.next.plugins.Auth0PasswordlessEndFlowEndpoint",
    "otoroshi.next.plugins.Auth0PasswordlessStartEndFlowEndpoints",
    "otoroshi.next.plugins.Auth0PasswordlessFlow"
  )

  private val ownPluginRules: Map[String, JsValue => Seq[EntityReference]] = Map[String, JsValue => Seq[EntityReference]](
    "otoroshi.next.plugins.AuthModule"                      -> (c =>
      ids(c, "auth_module", authModule) ++ (if (c.select("auth_module").isEmpty) ids(c, "module", authModule)
                                             else Seq.empty)
    ),
    "otoroshi.next.plugins.NgAuthModuleUserExtractor"       -> (c =>
      ids(c, "auth_module", authModule) ++ (if (c.select("auth_module").isEmpty) ids(c, "module", authModule)
                                             else Seq.empty)
    ),
    "otoroshi.next.plugins.NgLegacyAuthModuleCall"          -> (c =>
      ids(c, "auth_module", authModule) ++ (if (c.select("auth_module").isEmpty) ids(c, "module", authModule)
                                             else Seq.empty)
    ),
    "otoroshi.next.plugins.MultiAuthModule"                 -> (c =>
      ids(c, "auth_modules", authModule) ++ (if (c.select("auth_modules").isEmpty) ids(c, "modules", authModule)
                                              else Seq.empty)
    ),
    "otoroshi.next.plugins.NgAuthModuleExpectedUser"        -> (c => ids(c, "only_from", authModule)),
    "otoroshi.next.plugins.DaikokuProxyPlugin"              -> (c => ids(c, "authentication_ref", authModule)),
    "otoroshi.next.plugins.JwtVerification"                 -> (c => ids(c, "verifiers", jwtVerifier)),
    "otoroshi.next.plugins.JwtVerificationOnly"             -> (c => ids(c, "verifier", jwtVerifier)),
    "otoroshi.next.plugins.JwtSigner"                       -> (c => ids(c, "verifier", jwtVerifier)),
    "otoroshi.next.plugins.NgJwtUserExtractor"              -> (c => ids(c, "verifier", jwtVerifier)),
    "otoroshi.next.plugins.OAuthProtectedResourceMetadata"  -> (c =>
      ids(c, "ref", authModule) ++ ids(c, "signing_cert_ref", certificate)
    ),
    "otoroshi.next.plugins.OAuth2Caller"                    -> (c => ids(c, "authModRef", authModule)),
    "otoroshi.next.plugins.NgJwtApikeyExtractor"            -> (c => ids(c, "verifier", jwtVerifier) ++ apikeyExtractor(c)),
    "otoroshi.next.plugins.NgOidcApikeyExtractor"           -> (c => ids(c, "ref", authModule) ++ apikeyExtractor(c)),
    "otoroshi.next.plugins.NgClientCertApikeyExtractor"     -> (c =>
      ids(c, "trusted_ca_refs", certificate) ++ apikeyExtractor(c)
    ),
    "otoroshi.next.plugins.NgHasClientCertValidator"        -> (c => ids(c, "trusted_ca_refs", certificate)),
    "otoroshi.next.plugins.NgHasClientCertMatchingApikeyValidator" -> (c => ids(c, "trusted_ca_refs", certificate)),
    "otoroshi.next.plugins.NgHasClientCertMatchingValidator" -> (c => ids(c, "trusted_ca_refs", certificate)),
    "otoroshi.next.plugins.NgCertificateAsApikey"           -> (c => ids(c, "trusted_ca_refs", certificate)),
    "otoroshi.next.plugins.NgExpressionApikeyExtractor"     -> apikeyExtractor,
    "otoroshi.next.plugins.NgClientCredentials"             -> (c => ids(c, "default_key_pair", certificate)),
    "otoroshi.next.plugins.NgClientCredentialTokenEndpoint" -> (c => ids(c, "default_key_pair", certificate)),
    "otoroshi.next.workflow.WorkflowBackend"                -> (c => ids(c, "ref", workflowRef)),
    "otoroshi.next.workflow.WorkflowRequestTransformer"     -> (c => ids(c, "ref", workflowRef)),
    "otoroshi.next.workflow.WorkflowResponseTransformer"    -> (c => ids(c, "ref", workflowRef)),
    "otoroshi.next.workflow.WorkflowAccessValidator"        -> (c => ids(c, "ref", workflowRef)),
    "otoroshi.next.workflow.WorkflowResumeBackend"          -> (c => ids(c, "ref", workflowRef)),
    "otoroshi.next.plugins.WorkflowWebsocketTransformer"    -> (c =>
      ids(c, "incoming_workflow", workflowRef) ++ ids(c, "outgoing_workflow", workflowRef)
    ),
    "otoroshi.next.catalogs.RemoteCatalogDeploySingle"      -> (c => ids(c, "catalog_ref", catalog)),
    "otoroshi.next.catalogs.RemoteCatalogDeployMany"        -> (c => ids(c, "catalog_refs", catalog)),
    "otoroshi.next.catalogs.RemoteCatalogDeployWebhook"     -> (c => ids(c, "catalog_refs", catalog)),
    "otoroshi.wasm.proxywasm.NgCorazaWAF"                   -> (c => ids(c, "ref", coraza)),
    "otoroshi.wasm.proxywasm.NgIncomingRequestValidatorCorazaWAF" -> (c => ids(c, "ref", coraza))
  )

  private val pluginRules: Map[String, JsValue => Seq[EntityReference]] =
    ownPluginRules ++
    authModuleRefPlugins.map(p => p -> ((c: JsValue) => ids(c, "ref", authModule))) ++
    wasmPlugins.map(p => p -> ((c: JsValue) => wasmSource(c)))

  // the references of the configuration of a plugin: its own, and the ones of the plugin it wraps
  private def pluginConfig(plugin: String, config: JsValue, depth: Int)(using env: Env): Seq[EntityReference] = {
    val own       = pluginRules.get(pluginClass(plugin)).map(_.apply(config)).getOrElse(Seq.empty)
    val extension = env.adminExtensions.pluginReferences().filter(_.plugin == plugin).flatMap(_.extract(config))
    val wrapped   =
      if (pluginClass(plugin) == "otoroshi.next.plugins.ConditionalPlugin" && depth < 5) {
        config.select("plugin_id").asOpt[String].filter(_.trim.nonEmpty) match {
          case None             => Seq.empty
          case Some(wrappedId)  =>
            Seq(EntityReference("/plugin_id", ReferenceTarget.Plugin, wrappedId.trim)) ++
            pluginConfig(wrappedId.trim, config.select("plugin_config").asOpt[JsObject].getOrElse(Json.obj()), depth + 1)
              .map(_.prefixed("/plugin_config"))
        }
      } else Seq.empty
    own ++ extension ++ wrapped
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  // at any depth

  private val tlsKeys       = Set("tls_config", "tlsConfig", "mtlsConfig", "mtls_config", "mtls", "tls")
  private val tlsCertKeys   = Seq("certs", "trusted_certs", "trustedCerts")
  private val certIdKeys    = Set("certId", "cert_id")

  private def deep(json: JsValue, depth: Int)(using env: Env): Seq[EntityReference] = {
    def walk(value: JsValue, pointer: String, key: Option[String]): Seq[EntityReference] = value match {
      case obj: JsObject                                                =>
        val tls = if (key.exists(tlsKeys.contains)) {
          tlsCertKeys.flatMap(k => ids(obj, k, certificateOrDn)).map(_.prefixed(pointer))
        } else Seq.empty
        tls ++ obj.fields.flatMap {
          case (k, JsString(id)) if certIdKeys.contains(k) && id.trim.nonEmpty =>
            Seq(EntityReference(s"$pointer/${ReferencePath.escape(k)}", certificate, id.trim))
          case (k, v)                                                          =>
            walk(v, s"$pointer/${ReferencePath.escape(k)}", k.some)
        }
      // the plugin instances of a route, of a flow, of a plan, the global ones of the global config (`ng`), ...
      case arr: JsArray if key.contains("plugins") || key.contains("ng") =>
        arr.value.zipWithIndex.flatMap {
          case (instance: JsObject, idx) if instance.select("plugin").asOpt[String].exists(_.trim.nonEmpty) =>
            val base   = s"$pointer/$idx"
            val plugin = instance.select("plugin").asString.trim
            val config = instance.select("config").asOpt[JsObject].getOrElse(Json.obj())
            Seq(EntityReference(s"$base/plugin", ReferenceTarget.Plugin, plugin)) ++
            ids(instance, "bound_listeners", entity(HttpListener)).map(_.prefixed(base)) ++
            pluginConfig(plugin, config, depth).map(_.prefixed(s"$base/config")) ++
            walk(config, s"$base/config", "config".some)
          case (v, idx)                                                                                    =>
            walk(v, s"$pointer/$idx", None)
        }.toSeq
      case arr: JsArray                                                 =>
        arr.value.zipWithIndex.flatMap { case (v, idx) => walk(v, s"$pointer/$idx", None) }.toSeq
      case _                                                            => Seq.empty
    }
    walk(json, "", None)
  }

  /////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  /**
   * the references of an entity of the kind (`<group>/<kind>`). A reference found twice at the same place (by its
   * kind and by the walk at any depth) is kept once
   */
  def of(kind: String, json: JsValue)(using env: Env): Seq[EntityReference] = {
    val all = location(kind, json) ++
      kindRules.get(kind).map(_.apply(json)).getOrElse(Seq.empty) ++
      env.adminExtensions.entityReferences().filter(_.kind == kind).flatMap(_.extract(json)) ++
      deep(json, 0)
    all.distinctBy(r => (r.path, r.id))
  }
}
