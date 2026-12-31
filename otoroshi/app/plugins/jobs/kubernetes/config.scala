package otoroshi.plugins.jobs.kubernetes

import java.io.File
import java.nio.file.Files
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import otoroshi.env.Env
import otoroshi.script.*
import otoroshi.utils.JsonPathValidator
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.yaml.Yaml
import play.api.libs.json.*

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.ExecutionContext
import scala.util.Try

// a rule on the kinds of otoroshi entities (crds) the job reads. a kind is the plural name of its crd (`routes`,
// `apikeys`, `global-configs`...) or a pattern of plural names (`*`, `*-plugins`). a kind is read when it matches one of
// the included patterns and none of the excluded ones
case class KubernetesCrdsKindsRule(include: Seq[String] = Seq("*"), exclude: Seq[String] = Seq.empty) {
  def allows(kind: String): Boolean = {
    // a kind known under several names is matched under each of them
    val names = KubernetesCrdsKinds.names(kind)
    include.exists(p => names.exists(n => KubernetesCrdsKinds.matches(p, n))) &&
    !exclude.exists(p => names.exists(n => KubernetesCrdsKinds.matches(p, n)))
  }
  def json: JsObject = Json.obj("include" -> include, "exclude" -> exclude)
}

object KubernetesCrdsKindsRule {
  val everything: KubernetesCrdsKindsRule = KubernetesCrdsKindsRule()
  val nothing: KubernetesCrdsKindsRule    = KubernetesCrdsKindsRule(include = Seq.empty)
}

// the kinds of otoroshi entities (crds) the job reads, globally and by namespace. the rules of the namespaces only narrow
// the global one: a kind is read in a namespace when the global rule allows it, and the rule of every namespace pattern
// matching the namespace allows it too. the job neither writes nor deletes the entities of the kinds it does not read
case class KubernetesCrdsKinds(
    global: KubernetesCrdsKindsRule = KubernetesCrdsKindsRule.everything,
    namespaces: Map[String, KubernetesCrdsKindsRule] = Map.empty
) {
  // read in at least one namespace: the job fetches and watches it
  def readsKind(kind: String): Boolean                        = global.allows(kind)
  def reads(kind: String, namespace: Option[String]): Boolean = {
    global.allows(kind) && namespace.forall { ns =>
      namespaces.forall { case (pattern, rule) => !KubernetesCrdsKinds.matches(pattern, ns) || rule.allows(kind) }
    }
  }
  def json: JsObject = global.json ++ Json.obj("namespaces" -> JsObject(namespaces.view.mapValues(_.json).toSeq))
}

object KubernetesCrdsKinds {

  private val logger = play.api.Logger("otoroshi-plugins-kubernetes-crds-kinds")

  val everything: KubernetesCrdsKinds = KubernetesCrdsKinds()

  // the admins are read from the `simple-admin-users` crd, and known as `admins` everywhere else (the entity, its other
  // crd, the documentation): both names are the same kind, a rule on one of them is a rule on the other
  private val aliases: Seq[Set[String]] = Seq(Set("admins", "simple-admin-users"))

  def names(kind: String): Set[String] = {
    val k = kind.toLowerCase.trim
    aliases.find(_.contains(k)).getOrElse(Set(k))
  }

  def matches(pattern: String, value: String): Boolean = {
    val p = pattern.toLowerCase.trim
    p == "*" || otoroshi.utils.RegexPool(p).matches(value.toLowerCase.trim)
  }

  private val ruleKeys: Set[String]  = Set("include", "exclude")
  private val kindsKeys: Set[String] = ruleKeys + "namespaces"

  // nothing is guessed from a value that is not the expected one: a rule written the wrong way is not a rule that
  // allows everything
  private def obj(json: JsValue, what: String, keys: Set[String]): JsObject = json match {
    case o: JsObject =>
      val unknown = o.keys.toSeq.filterNot(keys.contains)
      if (unknown.nonEmpty) {
        throw new IllegalArgumentException(
          s"$what has unknown fields: ${unknown.mkString(", ")} (expected ${keys.toSeq.sorted.mkString(", ")})"
        )
      }
      o
    case _           => throw new IllegalArgumentException(s"$what must be an object")
  }

  // a list is an array of strings, or a single string
  private def list(json: JsObject, name: String, what: String): Option[Seq[String]] = json.value.get(name) match {
    case None | Some(JsNull) => None
    case Some(JsString(one)) => Some(Seq(one))
    case Some(arr: JsArray)  =>
      Some(arr.value.toSeq.map {
        case JsString(v) => v
        case _           => throw new IllegalArgumentException(s"'$name' of $what must only hold strings")
      })
    case Some(_)             => throw new IllegalArgumentException(s"'$name' of $what must be an array of strings")
  }

  private def readRule(json: JsObject, what: String): KubernetesCrdsKindsRule = KubernetesCrdsKindsRule(
    include = list(json, "include", what).getOrElse(Seq("*")),
    exclude = list(json, "exclude", what).getOrElse(Seq.empty)
  )

  private def readNamespaces(json: JsObject): Map[String, KubernetesCrdsKindsRule] = json.value.get("namespaces") match {
    case None | Some(JsNull) => Map.empty
    case Some(o: JsObject)   =>
      o.value.toMap.map { case (pattern, rule) =>
        val what = s"the rule of the namespace '$pattern'"
        (pattern, readRule(obj(rule, what, ruleKeys), what))
      }
    case Some(_)             => throw new IllegalArgumentException("'namespaces' of crdsKinds must be an object")
  }

  // a rule that cannot be read reads nothing: the kinds were limited on purpose, reading every kind instead would let
  // anyone able to write crds in the cluster write any entity
  def read(conf: JsValue): KubernetesCrdsKinds = {
    (conf \ "crdsKinds").toOption match {
      case None | Some(JsNull) => everything
      case Some(json)          =>
        Try {
          val kinds = obj(json, "crdsKinds", kindsKeys)
          KubernetesCrdsKinds(global = readRule(kinds, "crdsKinds"), namespaces = readNamespaces(kinds))
        } match {
          case scala.util.Success(kinds) => kinds
          case scala.util.Failure(e)     =>
            logger.error(s"the crdsKinds of the kubernetes config cannot be read, no crd will be read: ${e.getMessage}")
            KubernetesCrdsKinds(global = KubernetesCrdsKindsRule.nothing)
        }
    }
  }
}

case class KubernetesConfig(
    endpoint: String,
    token: Option[String],
    userPassword: Option[String],
    caCert: Option[String],
    clientCert: Option[String],
    clientCertKey: Option[String],
    kubeLeader: Boolean,
    trust: Boolean,
    watch: Boolean,
    namespaces: Seq[String],
    namespacesLabels: Map[String, String],
    labels: Map[String, String],
    syncIntervalSeconds: Long,
    watchTimeoutSeconds: Int,
    watchGracePeriodSeconds: Int,
    ingresses: Boolean,
    ingressClasses: Seq[String],
    defaultGroup: String,
    // whether the `raw` annotation of an ingress chooses the id and the location of its route
    ingressRawAnnotationIdentity: Boolean,
    ingressEndpointHostname: Option[String],
    ingressEndpointIp: Option[String],
    ingressEndpointPublishedService: Option[String],
    crds: Boolean,
    crdsOverride: Boolean,
    crdsKinds: KubernetesCrdsKinds,
    syncDaikokuApikeysOnly: Boolean,
    restartDependantDeployments: Boolean,
    useProxyState: Boolean,
    mutatingWebhookName: String,
    validatingWebhookName: String,
    image: Option[String],
    meshDomain: String,
    kubeSystemNamespace: String,
    otoroshiServiceName: String,
    otoroshiNamespace: String,
    // the namespaces, besides the one of otoroshi, where the secrets of the exported certificates can be (patterns)
    certsExportNamespaces: Seq[String],
    // whether the authorities and the key pairs are exported like the other certificates
    certsExportAuthorities: Boolean,
    clusterDomain: String,
    coreDnsEnv: Option[String],
    coreDnsConfigMapName: String,
    coreDnsDeploymentName: String,
    corednsPort: Int,
    coreDnsIntegration: Boolean,
    coreDnsIntegrationDryRun: Boolean,
    coreDnsAzure: Boolean,
    openshiftDnsOperatorIntegration: Boolean,
    openshiftDnsOperatorCleanup: Boolean,
    openshiftDnsOperatorCleanupNames: Seq[String],
    openshiftDnsOperatorCleanupDomains: Seq[String],
    openshiftDnsOperatorCoreDnsNamespace: String,
    openshiftDnsOperatorCoreDnsName: String,
    openshiftDnsOperatorCoreDnsPort: Int,
    kubeDnsOperatorIntegration: Boolean,
    kubeDnsOperatorCoreDnsNamespace: String,
    kubeDnsOperatorCoreDnsName: String,
    kubeDnsOperatorCoreDnsPort: Int,
    connectionTimeout: Long,
    idleTimeout: Long,
    callAndStreamTimeout: Long,
    triggerKey: Option[String],
    triggerHost: Option[String],
    triggerPath: Option[String],
    templates: JsObject,
    gatewayApi: Boolean,
    gatewayApiWatch: Boolean,
    gatewayApiControllerName: String,
    gatewayApiHttpListenerPort: Seq[Int],
    gatewayApiHttpsListenerPort: Seq[Int],
    gatewayApiSyncIntervalSeconds: Long,
    gatewayApiAddresses: Seq[JsObject],
    gatewayApiGatewayServiceName: Option[String]
)

object KubernetesConfig {
  import scala.jdk.CollectionConverters.*
  def theConfig(ctx: ContextWithConfig)(using env: Env, ec: ExecutionContext): KubernetesConfig = {
    val globalConfig = env.datastores.globalConfigDataStore.latest()(using env.otoroshiExecutionContext, env)
    val conf         = ctx
      .configForOpt("KubernetesConfig")
      .orElse((globalConfig.scripts.jobConfig \ "KubernetesConfig").asOpt[JsValue])
      .orElse((globalConfig.plugins.config \ "KubernetesConfig").asOpt[JsValue])
      .getOrElse(Json.obj())
    conf match {
      case JsArray(values)                                                              => {
        val context = Json.obj(
          "env"      -> globalConfig.env,
          "instance" -> env.configurationJson.select("otoroshi").select("instance").asValue
        )
        val cfg     = values
          .find { value =>
            value.select("predicates").asOpt[Seq[JsObject]] match {
              case None             => false
              case Some(predicates) => {
                val validators =
                  predicates.map(v => JsonPathValidator.format.reads(v)).collect { case JsSuccess(value, _) => value }
                validators.forall(_.validate(context))
              }
            }
          }
          .getOrElse {
            throw new RuntimeException("Unable to read kubernetes config on this instance !")
          }
        theConfig(cfg)
      }
      case obj @ JsObject(_) if obj.select("predicates").asOpt[Seq[JsObject]].isDefined => {
        obj.select("predicates").asOpt[Seq[JsObject]] match {
          case None             => theConfig(obj)
          case Some(predicates) => {
            val validators =
              predicates.map(v => JsonPathValidator.format.reads(v)).collect { case JsSuccess(value, _) => value }
            val context    = Json.obj(
              "env"      -> globalConfig.env,
              "instance" -> env.configurationJson.select("otoroshi").select("instance").asValue
            )
            if (validators.forall(_.validate(context))) {
              theConfig(obj)
            } else {
              throw new RuntimeException("Unable to read kubernetes config on this instance !")
            }
          }
        }
      }
      case JsObject(_)                                                                  => theConfig(conf)
      case _                                                                            => theConfig(conf)
    }

  }
  def theConfig(conf: JsValue)(using _env: Env, ec: ExecutionContext): KubernetesConfig = {
    sys.env.get("KUBECONFIG") match {
      case Some(configPath) => {
        val configContent         = Files.readAllLines(new File(configPath).toPath).asScala.mkString("\n").trim()
        // val yamlReader = new ObjectMapper(new YAMLFactory())
        // val obj = yamlReader.readValue(configContent, classOf[Object])
        // val jsonWriter = new ObjectMapper()
        // val json = Json.parse(jsonWriter.writeValueAsString(obj))
        val json                  = Yaml.parse(configContent).get
        val currentContextName    = (json \ "current-context").as[String]
        val currentContextUser    = (json \ "contexts")
          .as[JsArray]
          .value.toSeq
          .find(v => (v \ "name").as[String] == currentContextName)
          .get
          .\("context")
          .\("user")
          .as[String]
        val currentContextCluster = (json \ "contexts")
          .as[JsArray]
          .value.toSeq
          .find(v => (v \ "name").as[String] == currentContextName)
          .get
          .\("context")
          .\("cluster")
          .as[String]
        KubernetesConfig(
          trust = (conf \ "trust").asOpt[Boolean].getOrElse(false),
          endpoint = (json \ "clusters")
            .as[JsArray]
            .value.toSeq
            .find(v => (v \ "name").as[String] == currentContextCluster)
            .map { defaultUser =>
              (defaultUser \ "cluster" \ "server").as[String]
            }
            .getOrElse(
              (conf \ "endpoint").asOpt[String].getOrElse {
                val host = sys.env("KUBERNETES_SERVICE_HOST")
                val port = sys.env("KUBERNETES_SERVICE_PORT")
                s"https://$host:$port"
              }
            ),
          token = None,
          clientCert =
            (json \ "users").as[JsArray].value.toSeq.find(v => (v \ "name").as[String] == currentContextUser).flatMap {
              defaultUser =>
                defaultUser
                  .select("user")
                  .select("client-certificate-data")
                  .asOpt[String]
                  .map(v => new String(Base64.getDecoder.decode(v), StandardCharsets.UTF_8))
            },
          clientCertKey =
            (json \ "users").as[JsArray].value.toSeq.find(v => (v \ "name").as[String] == currentContextUser).flatMap {
              defaultUser =>
                defaultUser
                  .select("user")
                  .select("client-key-data")
                  .asOpt[String]
                  .map(v => new String(Base64.getDecoder.decode(v), StandardCharsets.UTF_8))
            },
          userPassword =
            (json \ "users").as[JsArray].value.toSeq.find(v => (v \ "name").as[String] == currentContextUser).flatMap {
              defaultUser =>
                for {
                  username <- (defaultUser \ "user" \ "username").asOpt[String]
                  password <- (defaultUser \ "user" \ "password").asOpt[String]
                } yield s"$username:$password"
            },
          caCert =
            (json \ "clusters").as[JsArray].value.toSeq.find(v => (v \ "name").as[String] == currentContextCluster).map {
              defaultUser =>
                {
                  val base64Cert = (defaultUser \ "cluster" \ "certificate-authority-data").as[String]
                  val cert       = new String(Base64.getDecoder.decode(base64Cert), StandardCharsets.UTF_8)
                  cert
                }
            },
          namespaces = (conf \ "namespaces").asOpt[Seq[String]].filter(_.nonEmpty).getOrElse(Seq("*")),
          namespacesLabels = (conf \ "namespacesLabels").asOpt[Map[String, String]].getOrElse(Map.empty),
          labels = (conf \ "labels").asOpt[Map[String, String]].getOrElse(Map.empty),
          ingressClasses = (conf \ "ingressClasses")
            .asOpt[Seq[String]]
            .orElse((conf \ "ingressClass").asOpt[String].map(v => Seq(v)))
            .getOrElse(Seq("otoroshi")), // can be *
          defaultGroup = (conf \ "defaultGroup").asOpt[String].getOrElse("default"),
          ingressRawAnnotationIdentity = (conf \ "ingressRawAnnotationIdentity").asOpt[Boolean].getOrElse(false),
          ingressEndpointHostname = (conf \ "ingressEndpointHostname").asOpt[String],
          ingressEndpointIp = (conf \ "ingressEndpointIp").asOpt[String],
          ingressEndpointPublishedService = (conf \ "ingressEndpointPublishedServices").asOpt[String],
          coreDnsIntegration = (conf \ "coreDnsIntegration").asOpt[Boolean].getOrElse(false),
          coreDnsIntegrationDryRun = (conf \ "coreDnsIntegrationDryRun").asOpt[Boolean].getOrElse(false),
          coreDnsAzure = (conf \ "coreDnsAzure").asOpt[Boolean].getOrElse(false),
          ingresses = (conf \ "ingresses").asOpt[Boolean].getOrElse(true),
          crds = (conf \ "crds").asOpt[Boolean].getOrElse(true),
          crdsOverride = (conf \ "crdsOverride").asOpt[Boolean].getOrElse(false),
          crdsKinds = KubernetesCrdsKinds.read(conf),
          kubeLeader = (conf \ "kubeLeader").asOpt[Boolean].getOrElse(false),
          restartDependantDeployments = (conf \ "restartDependantDeployments").asOpt[Boolean].getOrElse(false),
          useProxyState = (conf \ "useProxyState").asOpt[Boolean].getOrElse(false),
          watch = (conf \ "watch").asOpt[Boolean].getOrElse(true),
          syncDaikokuApikeysOnly = (conf \ "syncDaikokuApikeysOnly").asOpt[Boolean].getOrElse(false),
          triggerKey = (conf \ "triggerKey").asOpt[String],
          triggerHost = (conf \ "triggerHost").asOpt[String],
          triggerPath = (conf \ "triggerPath").asOpt[String],
          templates = (conf \ "templates").asOpt[JsObject].getOrElse(Json.obj()),
          kubeSystemNamespace = (conf \ "kubeSystemNamespace").asOpt[String].getOrElse("kube-system"),
          coreDnsConfigMapName = (conf \ "coreDnsConfigMapName").asOpt[String].getOrElse("coredns"),
          coreDnsDeploymentName = (conf \ "coreDnsDeploymentName").asOpt[String].getOrElse("coredns"),
          otoroshiServiceName = (conf \ "otoroshiServiceName").asOpt[String].getOrElse("otoroshi-service"),
          otoroshiNamespace = (conf \ "otoroshiNamespace").asOpt[String].getOrElse("otoroshi"),
          certsExportNamespaces = (conf \ "certsExportNamespaces").asOpt[Seq[String]].getOrElse(Seq.empty),
          certsExportAuthorities = (conf \ "certsExportAuthorities").asOpt[Boolean].getOrElse(false),
          corednsPort = (conf \ "corednsPort").asOpt[Int].getOrElse(53),
          clusterDomain = (conf \ "clusterDomain").asOpt[String].getOrElse("cluster.local"),
          syncIntervalSeconds = (conf \ "syncIntervalSeconds").asOpt[Long].getOrElse(60L),
          coreDnsEnv = (conf \ "coreDnsEnv").asOpt[String].filterNot(_.trim.isEmpty),
          watchTimeoutSeconds = (conf \ "watchTimeoutSeconds").asOpt[Int].getOrElse(60),
          watchGracePeriodSeconds = (conf \ "watchGracePeriodSeconds").asOpt[Int].getOrElse(5),
          mutatingWebhookName =
            (conf \ "mutatingWebhookName").asOpt[String].getOrElse("otoroshi-admission-webhook-injector"),
          validatingWebhookName =
            (conf \ "validatingWebhookName").asOpt[String].getOrElse("otoroshi-admission-webhook-validation"),
          image = (conf \ "image").asOpt[String].filter(_.trim.nonEmpty),
          meshDomain = (conf \ "meshDomain").asOpt[String].filter(_.trim.nonEmpty).getOrElse("otoroshi.mesh"),
          openshiftDnsOperatorIntegration = (conf \ "openshiftDnsOperatorIntegration").asOpt[Boolean].getOrElse(false),
          openshiftDnsOperatorCoreDnsNamespace =
            (conf \ "openshiftDnsOperatorCoreDnsNamespace").asOpt[String].getOrElse("otoroshi"),
          openshiftDnsOperatorCoreDnsName =
            (conf \ "openshiftDnsOperatorCoreDnsName").asOpt[String].getOrElse("otoroshi-dns"),
          openshiftDnsOperatorCoreDnsPort = (conf \ "openshiftDnsOperatorCoreDnsPort").asOpt[Int].getOrElse(5353),
          openshiftDnsOperatorCleanup = (conf \ "openshiftDnsOperatorCleanup").asOpt[Boolean].getOrElse(false),
          openshiftDnsOperatorCleanupNames =
            (conf \ "openshiftDnsOperatorCleanupNames").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
          openshiftDnsOperatorCleanupDomains =
            (conf \ "openshiftDnsOperatorCleanupDomains").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
          kubeDnsOperatorIntegration = (conf \ "kubetDnsOperatorIntegration").asOpt[Boolean].getOrElse(false),
          kubeDnsOperatorCoreDnsNamespace =
            (conf \ "kubetDnsOperatorCoreDnsNamespace").asOpt[String].getOrElse("otoroshi"),
          kubeDnsOperatorCoreDnsName = (conf \ "kubetDnsOperatorCoreDnsName").asOpt[String].getOrElse("otoroshi-dns"),
          kubeDnsOperatorCoreDnsPort = (conf \ "kubetDnsOperatorCoreDnsPort").asOpt[Int].getOrElse(5353),
          connectionTimeout = conf.select("connectionTimeout").asOpt[Long].getOrElse(5000L),
          idleTimeout = conf.select("idleTimeout").asOpt[Long].getOrElse(30000L),
          callAndStreamTimeout = conf.select("callAndStreamTimeout").asOpt[Long].getOrElse(30000L),
          gatewayApi = (conf \ "gatewayApi").asOpt[Boolean].getOrElse(false),
          gatewayApiWatch = (conf \ "gatewayApiWatch").asOpt[Boolean].getOrElse(true),
          gatewayApiControllerName = (conf \ "gatewayApiControllerName")
            .asOpt[String]
            .getOrElse("otoroshi.io/gateway-controller"),
          gatewayApiHttpListenerPort = (conf \ "gatewayApiHttpListenerPort")
            .asOpt[Int]
            .map(v => Seq(v))
            .orElse((conf \ "gatewayApiHttpListenerPort").asOpt[String].map(_.split(",").map(_.trim.toInt).toSeq))
            .orElse((conf \ "gatewayApiHttpListenerPort").asOpt[Seq[Int]])
            .getOrElse(Seq(80, 8080)),
          gatewayApiHttpsListenerPort = (conf \ "gatewayApiHttpsListenerPort")
            .asOpt[Int]
            .map(v => Seq(v))
            .orElse((conf \ "gatewayApiHttpsListenerPort").asOpt[String].map(_.split(",").map(_.trim.toInt).toSeq))
            .orElse((conf \ "gatewayApiHttpsListenerPort").asOpt[Seq[Int]])
            .getOrElse(Seq(443, 8443)),
          gatewayApiSyncIntervalSeconds = (conf \ "gatewayApiSyncIntervalSeconds").asOpt[Long].getOrElse(60L),
          gatewayApiAddresses = (conf \ "gatewayApiAddresses").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq,
          gatewayApiGatewayServiceName = (conf \ "gatewayApiGatewayServiceName").asOpt[String].filter(_.nonEmpty)
        )
      }
      case None             => {
        KubernetesConfig(
          trust = (conf \ "trust").asOpt[Boolean].getOrElse(false),
          endpoint = (conf \ "endpoint").asOpt[String].getOrElse {
            val host = sys.env("KUBERNETES_SERVICE_HOST")
            val port = sys.env("KUBERNETES_SERVICE_PORT")
            s"https://$host:$port"
          },
          token = (conf \ "token")
            .asOpt[String]
            .orElse(
              Try(
                Files
                  .readAllLines(new File("/var/run/secrets/kubernetes.io/serviceaccount/token").toPath)
                  .asScala
                  .mkString("\n")
                  .trim()
              ).toOption
            ),
          userPassword = (conf \ "userPassword").asOpt[String],
          clientCert = (conf \ "clientCert").asOpt[String],
          clientCertKey = (conf \ "clientCertKey").asOpt[String],
          caCert = (conf \ "cert")
            .asOpt[String]
            .orElse((conf \ "certPath").asOpt[String].map { path =>
              Files.readAllLines(new File(path).toPath).asScala.mkString("\n").trim()
            })
            .orElse(
              new File("/var/run/secrets/kubernetes.io/serviceaccount/ca.crt").some
                .filter(_.exists())
                .map(f => Files.readAllLines(f.toPath).asScala.mkString("\n").trim())
            ),
          namespaces = (conf \ "namespaces").asOpt[Seq[String]].filter(_.nonEmpty).getOrElse(Seq("*")),
          namespacesLabels = (conf \ "namespacesLabels").asOpt[Map[String, String]].getOrElse(Map.empty),
          labels = (conf \ "labels").asOpt[Map[String, String]].getOrElse(Map.empty),
          ingressClasses = (conf \ "ingressClasses")
            .asOpt[Seq[String]]
            .orElse((conf \ "ingressClass").asOpt[String].map(v => Seq(v)))
            .getOrElse(Seq("otoroshi")), // can be *
          defaultGroup = (conf \ "defaultGroup").asOpt[String].getOrElse("default"),
          ingressRawAnnotationIdentity = (conf \ "ingressRawAnnotationIdentity").asOpt[Boolean].getOrElse(false),
          ingressEndpointHostname = (conf \ "ingressEndpointHostname").asOpt[String],
          ingressEndpointIp = (conf \ "ingressEndpointIp").asOpt[String],
          ingressEndpointPublishedService = (conf \ "ingressEndpointPublishedServices").asOpt[String],
          ingresses = (conf \ "ingresses").asOpt[Boolean].getOrElse(true),
          coreDnsIntegration = (conf \ "coreDnsIntegration").asOpt[Boolean].getOrElse(false),
          coreDnsIntegrationDryRun = (conf \ "coreDnsIntegrationDryRun").asOpt[Boolean].getOrElse(false),
          coreDnsAzure = (conf \ "coreDnsAzure").asOpt[Boolean].getOrElse(false),
          crds = (conf \ "crds").asOpt[Boolean].getOrElse(true),
          crdsOverride = (conf \ "crdsOverride").asOpt[Boolean].getOrElse(false),
          crdsKinds = KubernetesCrdsKinds.read(conf),
          kubeLeader = (conf \ "kubeLeader").asOpt[Boolean].getOrElse(false),
          restartDependantDeployments = (conf \ "restartDependantDeployments").asOpt[Boolean].getOrElse(false),
          useProxyState = (conf \ "useProxyState").asOpt[Boolean].getOrElse(false),
          watch = (conf \ "watch").asOpt[Boolean].getOrElse(true),
          syncDaikokuApikeysOnly = (conf \ "syncDaikokuApikeysOnly").asOpt[Boolean].getOrElse(false),
          triggerKey = (conf \ "triggerKey").asOpt[String],
          triggerHost = (conf \ "triggerHost").asOpt[String],
          triggerPath = (conf \ "triggerPath").asOpt[String],
          templates = (conf \ "templates").asOpt[JsObject].getOrElse(Json.obj()),
          kubeSystemNamespace = (conf \ "kubeSystemNamespace").asOpt[String].getOrElse("kube-system"),
          coreDnsConfigMapName = (conf \ "coreDnsConfigMapName").asOpt[String].getOrElse("coredns"),
          coreDnsDeploymentName = (conf \ "coreDnsDeploymentName").asOpt[String].getOrElse("coredns"),
          otoroshiServiceName = (conf \ "otoroshiServiceName").asOpt[String].getOrElse("otoroshi-service"),
          otoroshiNamespace = (conf \ "otoroshiNamespace").asOpt[String].getOrElse("otoroshi"),
          certsExportNamespaces = (conf \ "certsExportNamespaces").asOpt[Seq[String]].getOrElse(Seq.empty),
          certsExportAuthorities = (conf \ "certsExportAuthorities").asOpt[Boolean].getOrElse(false),
          corednsPort = (conf \ "corednsPort").asOpt[Int].getOrElse(53),
          clusterDomain = (conf \ "clusterDomain").asOpt[String].getOrElse("cluster.local"),
          syncIntervalSeconds = (conf \ "syncIntervalSeconds").asOpt[Long].getOrElse(60L),
          coreDnsEnv = (conf \ "coreDnsEnv").asOpt[String].filterNot(_.trim.isEmpty),
          watchTimeoutSeconds = (conf \ "watchTimeoutSeconds").asOpt[Int].getOrElse(60),
          watchGracePeriodSeconds = (conf \ "watchGracePeriodSeconds").asOpt[Int].getOrElse(5),
          mutatingWebhookName =
            (conf \ "mutatingWebhookName").asOpt[String].getOrElse("otoroshi-admission-webhook-injector"),
          validatingWebhookName =
            (conf \ "validatingWebhookName").asOpt[String].getOrElse("otoroshi-admission-webhook-validation"),
          image = (conf \ "image").asOpt[String].filter(_.trim.nonEmpty),
          meshDomain = (conf \ "meshDomain").asOpt[String].filter(_.trim.nonEmpty).getOrElse("otoroshi.mesh"),
          openshiftDnsOperatorIntegration = (conf \ "openshiftDnsOperatorIntegration").asOpt[Boolean].getOrElse(false),
          openshiftDnsOperatorCoreDnsNamespace =
            (conf \ "openshiftDnsOperatorCoreDnsNamespace").asOpt[String].getOrElse("otoroshi"),
          openshiftDnsOperatorCoreDnsName =
            (conf \ "openshiftDnsOperatorCoreDnsName").asOpt[String].getOrElse("otoroshi-dns"),
          openshiftDnsOperatorCoreDnsPort = (conf \ "openshiftDnsOperatorCoreDnsPort").asOpt[Int].getOrElse(5353),
          openshiftDnsOperatorCleanup = (conf \ "openshiftDnsOperatorCleanup").asOpt[Boolean].getOrElse(false),
          openshiftDnsOperatorCleanupNames =
            (conf \ "openshiftDnsOperatorCleanupNames").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
          openshiftDnsOperatorCleanupDomains =
            (conf \ "openshiftDnsOperatorCleanupDomains").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
          kubeDnsOperatorIntegration = (conf \ "kubetDnsOperatorIntegration").asOpt[Boolean].getOrElse(false),
          kubeDnsOperatorCoreDnsNamespace =
            (conf \ "kubetDnsOperatorCoreDnsNamespace").asOpt[String].getOrElse("otoroshi"),
          kubeDnsOperatorCoreDnsName = (conf \ "kubetDnsOperatorCoreDnsName").asOpt[String].getOrElse("otoroshi-dns"),
          kubeDnsOperatorCoreDnsPort = (conf \ "kubetDnsOperatorCoreDnsPort").asOpt[Int].getOrElse(5353),
          connectionTimeout = conf.select("connectionTimeout").asOpt[Long].getOrElse(5000L),
          idleTimeout = conf.select("idleTimeout").asOpt[Long].getOrElse(30000L),
          callAndStreamTimeout = conf.select("callAndStreamTimeout").asOpt[Long].getOrElse(30000L),
          gatewayApi = (conf \ "gatewayApi").asOpt[Boolean].getOrElse(false),
          gatewayApiWatch = (conf \ "gatewayApiWatch").asOpt[Boolean].getOrElse(true),
          gatewayApiControllerName = (conf \ "gatewayApiControllerName")
            .asOpt[String]
            .getOrElse("otoroshi.io/gateway-controller"),
          gatewayApiHttpListenerPort = (conf \ "gatewayApiHttpListenerPort")
            .asOpt[Int]
            .map(v => Seq(v))
            .orElse((conf \ "gatewayApiHttpListenerPort").asOpt[String].map(_.split(",").map(_.trim.toInt).toSeq))
            .orElse((conf \ "gatewayApiHttpListenerPort").asOpt[Seq[Int]])
            .getOrElse(Seq(80, 8080)),
          gatewayApiHttpsListenerPort = (conf \ "gatewayApiHttpsListenerPort")
            .asOpt[Int]
            .map(v => Seq(v))
            .orElse((conf \ "gatewayApiHttpsListenerPort").asOpt[String].map(_.split(",").map(_.trim.toInt).toSeq))
            .orElse((conf \ "gatewayApiHttpsListenerPort").asOpt[Seq[Int]])
            .getOrElse(Seq(443, 8443)),
          gatewayApiSyncIntervalSeconds = (conf \ "gatewayApiSyncIntervalSeconds").asOpt[Long].getOrElse(60L),
          gatewayApiAddresses = (conf \ "gatewayApiAddresses").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq,
          gatewayApiGatewayServiceName = (conf \ "gatewayApiGatewayServiceName").asOpt[String].filter(_.nonEmpty)
        )
      }
    }
  }
  def defaultConfig: JsObject = {
    Json.obj(
      "KubernetesConfig" -> Json.obj(
        "endpoint"                             -> "https://kube.cluster.dev",
        "token"                                -> "xxx",
        "userPassword"                         -> "user:password",
        "caCert"                               -> "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt",
        "trust"                                -> false,
        "namespaces"                           -> Json.arr("*"),
        "labels"                               -> Json.obj(),
        "namespacesLabels"                     -> Json.obj(),
        "ingressClasses"                       -> Json.arr("otoroshi"),
        "defaultGroup"                         -> "default",
        "ingressRawAnnotationIdentity"         -> false,
        "ingresses"                            -> true,
        "crds"                                 -> true,
        "crdsOverride"                         -> false, // when enabled crds always win, we do not try to read what's in datastore and merge
        // the kinds of entities read, globally and by namespace (patterns of namespaces), the namespaces only narrow
        "crdsKinds"                            -> Json.obj(
          "include"    -> Json.arr("*"),
          "exclude"    -> Json.arr(),
          "namespaces" -> Json.obj()
        ),
        "coreDnsIntegration"                   -> false,
        "coreDnsIntegrationDryRun"             -> false,
        "coreDnsAzure"                         -> false,
        "kubeLeader"                           -> false,
        "restartDependantDeployments"          -> true,
        "useProxyState"                        -> false,
        "watch"                                -> true,
        "syncDaikokuApikeysOnly"               -> false,
        "kubeSystemNamespace"                  -> "kube-system",
        "coreDnsConfigMapName"                 -> "coredns",
        "coreDnsDeploymentName"                -> "coredns",
        "corednsPort"                          -> 53,
        "otoroshiServiceName"                  -> "otoroshi-service",
        "otoroshiNamespace"                    -> "otoroshi",
        "certsExportNamespaces"                -> Json.arr(),
        "certsExportAuthorities"               -> false,
        "clusterDomain"                        -> "cluster.local",
        "syncIntervalSeconds"                  -> 60,
        "coreDnsEnv"                           -> JsNull,
        "watchTimeoutSeconds"                  -> 60,
        "watchGracePeriodSeconds"              -> 5,
        "mutatingWebhookName"                  -> "otoroshi-admission-webhook-injector",
        "validatingWebhookName"                -> "otoroshi-admission-webhook-validation",
        "meshDomain"                           -> "otoroshi.mesh",
        "openshiftDnsOperatorIntegration"      -> false,
        "openshiftDnsOperatorCoreDnsNamespace" -> "otoroshi",
        "openshiftDnsOperatorCoreDnsName"      -> "otoroshi-dns",
        "openshiftDnsOperatorCoreDnsPort"      -> 5353,
        "kubeDnsOperatorIntegration"           -> false,
        "kubeDnsOperatorCoreDnsNamespace"      -> "otoroshi",
        "kubeDnsOperatorCoreDnsName"           -> "otoroshi-dns",
        "kubeDnsOperatorCoreDnsPort"           -> 5353,
        "connectionTimeout"                    -> 5000,
        "idleTimeout"                          -> 30000,
        "callAndStreamTimeout"                 -> 30000,
        "gatewayApi"                           -> false,
        "gatewayApiWatch"                      -> true,
        "gatewayApiControllerName"             -> "otoroshi.io/gateway-controller",
        "gatewayApiHttpListenerPort"           -> Seq(80, 8080),
        "gatewayApiHttpsListenerPort"          -> Seq(443, 8443),
        "gatewayApiSyncIntervalSeconds"        -> 60,
        "gatewayApiAddresses"                  -> Json.arr(),
        "gatewayApiGatewayServiceName"         -> "",
        "templates"                            -> Json.obj(
          "service-group"      -> Json.obj(),
          "service-descriptor" -> Json.obj(),
          "apikeys"            -> Json.obj(),
          "global-config"      -> Json.obj(),
          "jwt-verifier"       -> Json.obj(),
          "tcp-service"        -> Json.obj(),
          "certificate"        -> Json.obj(),
          "auth-module"        -> Json.obj(),
          "script"             -> Json.obj(),
          "data-exporters"     -> Json.obj(),
          "organizations"      -> Json.obj(),
          "teams"              -> Json.obj(),
          "admins"             -> Json.obj(),
          "webhooks"           -> Json.obj()
        )
      )
    )
  }
  def configFlow: Seq[String] = {
    Seq(
      "<<<kubernetes api access",
      "trust",
      "endpoint",
      "token",
      "userPassword",
      "caCert",
      ">>>job settings",
      "namespaces",
      "namespacesLabels",
      "labels",
      "kubeLeader",
      "watch",
      "syncIntervalSeconds",
      "watchTimeoutSeconds",
      "watchGracePeriodSeconds",
      ">>>ingress controller",
      "ingresses",
      "ingressClasses",
      "ingressEndpointHostname",
      "ingressEndpointIp",
      "ingressEndpointPublishedService",
      "defaultGroup",
      "ingressRawAnnotationIdentity",
      ">>>certificates export",
      "certsExportNamespaces",
      "certsExportAuthorities",
      ">>>CRDs",
      "crds",
      "crdsKinds",
      "syncDaikokuApikeysOnly",
      "restartDependantDeployments",
      "useProxyState",
      ">>>webhooks",
      "validatingWebhookName",
      "mutatingWebhookName",
      "image",
      ">>>DNS & service mesh",
      "meshDomain",
      "kubeSystemNamespace",
      "otoroshiServiceName",
      "otoroshiNamespace",
      "clusterDomain",
      ">>>coredns integration",
      "coreDnsIntegration",
      "coreDnsIntegrationDryRun",
      "coreDnsAzure",
      "coreDnsConfigMapName",
      "coreDnsDeploymentName",
      "corednsPort",
      "coreDnsEnv",
      ">>>openshift DNS operator",
      "openshiftDnsOperatorIntegration",
      "openshiftDnsOperatorCleanup",
      "openshiftDnsOperatorCleanupNames",
      "openshiftDnsOperatorCleanupDomains",
      "openshiftDnsOperatorCoreDnsNamespace",
      "openshiftDnsOperatorCoreDnsName",
      "openshiftDnsOperatorCoreDnsPort",
      ">>>legacy kubernetes DNS",
      "kubeDnsOperatorIntegration",
      "kubeDnsOperatorCoreDnsNamespace",
      "kubeDnsOperatorCoreDnsName",
      "kubeDnsOperatorCoreDnsPort",
      ">>>Gateway API",
      "gatewayApi",
      "gatewayApiControllerName",
      "gatewayApiHttpListenerPort",
      "gatewayApiHttpsListenerPort",
      "gatewayApiSyncIntervalSeconds",
      "gatewayApiAddresses",
      "gatewayApiGatewayServiceName",
      ">>>client settings",
      "connectionTimeout",
      "idleTimeout",
      "callAndStreamTimeout"
    )
  }

  private def makeFormField(
      name: String,
      typ: String,
      label: String,
      help: Option[String] = None,
      more: JsObject = Json.obj()
  ): JsObject = {
    val h     = help.getOrElse("...")
    val props = Json.obj(
      "label" -> label,
      "help"  -> h
    ) ++ more
    Json.obj(
      name -> Json.obj(
        "type"  -> typ,
        "props" -> props
      )
    )
  }

  def configSchema: Option[JsObject] = Some(
    Json.obj()
    ++ makeFormField(
      "trust",
      "bool",
      "Trust Kube CA",
      "Do you want to trust the kubernetes cluster issued CA for TLS connections".some
    )
    ++ makeFormField(
      "endpoint",
      "string",
      "Kube API endpoint",
      "The http URL to access kubernetes api server (optional, will look for $KUBERNETE_HOST and $KUBERNETES_PORT if not provided)".some
    )
    ++ makeFormField(
      "token",
      "string",
      "Kube API access token",
      "The jwt token to access kubernetes api server (optional, will look for /var/run/secrets/kubernetes.io/serviceaccount/token if not provided)".some
    )
    ++ makeFormField(
      "userPassword",
      "string",
      "Kube API user/password",
      "Base64 encoded user password tuple to access kubernetes api server (optional)".some
    )
    ++ makeFormField(
      "caCert",
      "string",
      "Kube API CA cert",
      "Kubernetes api server CA cert (optional, will look for /var/run/secrets/kubernetes.io/serviceaccount/ca.crt if not provided)".some
    )

    ++ makeFormField("namespaces", "array", "Kube namespaces", "Kubernetes namespaces that will be query".some)
    ++ makeFormField(
      "namespacesLabels",
      "object",
      "Kube namespace labels",
      "Only the namespaces of the list above with those labels will be query".some
    )
    ++ makeFormField("labels", "object", "Kube labels", "Kubernetes entities with those labels will be query".some)
    ++ makeFormField(
      "kubeLeader",
      "bool",
      "Use kube leader",
      "If enabled, otoroshi will delegate job running leader to kubernetes leader".some
    )
    ++ makeFormField(
      "syncIntervalSeconds",
      "number",
      "Sync interval",
      "Number of seconds between syncs".some,
      more = Json.obj("suffix" -> "seconds")
    )
    ++ makeFormField(
      "watch",
      "bool",
      "Watch kube events",
      "If enabled, will watch kubernetes events and trigger sync according to it".some
    )
    ++ makeFormField(
      "watchTimeoutSeconds",
      "number",
      "Watch timeout",
      "Number of seconds before watch timeout".some,
      more = Json.obj("suffix" -> "seconds")
    )
    ++ makeFormField(
      "watchGracePeriodSeconds",
      "number",
      "Watch grace period",
      "Number of seconds for collapsing watch events".some,
      more = Json.obj("suffix" -> "seconds")
    )

    ++ makeFormField("ingresses", "bool", "Enable", "Enable ingress controller".some)
    ++ makeFormField(
      "ingressClasses",
      "array",
      "Ingress classes",
      "Ingress classes watched by otoroshi ingress controller".some
    )
    ++ makeFormField(
      "defaultGroup",
      "string",
      "Default group",
      "Otoroshi groups where ingress services will be created".some,
      more = Json.obj("placeholder" -> "default")
    )

    ++ makeFormField(
      "ingressRawAnnotationIdentity",
      "bool",
      "Raw annotation identity",
      "Let the raw annotation of an ingress choose the id, the organization and the teams of its route".some
    )
    ++ makeFormField("crds", "bool", "Enabled", "Enable Otoroshi CRDs".some)
    ++ makeFormField(
      "crdsKinds",
      "jsonobjectcode",
      "Kinds of entities",
      "The kinds of entities (plural names of the crds, or patterns like * or *-plugins) the job reads: globally with include and exclude, and by namespace (patterns of namespaces) with namespaces. The rules of a namespace only narrow the global ones. The job neither writes nor deletes the entities of the kinds it does not read".some,
      more = Json.obj("height" -> "200px")
    )
    ++ makeFormField(
      "syncDaikokuApikeysOnly",
      "bool",
      "Sync only daikoku apikeys",
      "If enabled, only the apikeys CRDs with daikoku integration token will be synced".some
    )
    ++ makeFormField(
      "restartDependantDeployments",
      "bool",
      "Restart deployments",
      "If enabled, deployments dependant to otoroshi managed secrets (apikeys, certs) will be automatically restarted as secrets are updated".some
    )
    ++ makeFormField(
      "useProxyState",
      "bool",
      "Use proxy state",
      "If enabled, the sync between entities coming from kube and entity coming from datastore will use proxy state data instead of datastore access. Should save some cpu/io/ram.".some
    )
    ++ makeFormField(
      "mutatingWebhookName",
      "string",
      "Sidecar webhook name",
      "If you want to use otoroshi sidecars, you need to specify the name of the dedicated mutating webhook".some,
      more = Json.obj("placeholder" -> "otoroshi-admission-webhook-injector")
    )
    ++ makeFormField(
      "validatingWebhookName",
      "string",
      "Validation webhook name",
      "If you want to use kubectl validation, you need to specify the name of the dedicated validating webhook".some,
      more = Json.obj("placeholder" -> "otoroshi-admission-webhook-validation")
    )
    ++ makeFormField(
      "image",
      "string",
      "Sidecar image",
      "The docker image for the otoroshi injected sidecar".some,
      more = Json.obj("placeholder" -> "maif/otoroshi-sidecar:latest")
    )

    ++ makeFormField(
      "meshDomain",
      "string",
      "Mesh domain",
      "The domain used for service mesh".some,
      more = Json.obj("placeholder" -> "otoroshi.mesh")
    )
    ++ makeFormField(
      "kubeSystemNamespace",
      "string",
      "Kube system namespace",
      "The namespace containing coredns".some,
      more = Json.obj("placeholder" -> "kube-system")
    )
    ++ makeFormField(
      "otoroshiNamespace",
      "string",
      "Otoroshi namespace",
      "The namespace where otoroshi is deployed".some,
      more = Json.obj("placeholder" -> "otoroshi")
    )
    ++ makeFormField(
      "certsExportNamespaces",
      "array",
      "Certificates export namespaces",
      "The namespaces, besides the one of otoroshi, where the secrets of the exported certificates can be".some
    )
    ++ makeFormField(
      "certsExportAuthorities",
      "bool",
      "Export the authorities",
      "If enabled, the certificates that are authorities or key pairs are exported too".some
    )
    ++ makeFormField(
      "otoroshiServiceName",
      "string",
      "Otoroshi service",
      "The service name for otoroshi".some,
      more = Json.obj("placeholder" -> "otoroshi-service")
    )
    ++ makeFormField(
      "clusterDomain",
      "string",
      "Cluster domain",
      "The current kubernetes cluster domain".some,
      more = Json.obj("placeholder" -> "svc.cluster.local")
    )

    ++ makeFormField("coreDnsIntegration", "bool", "Coredns integration", "Auto register service mesh in coredns".some)
    ++ makeFormField("coreDnsIntegrationDryRun", "bool", "Dry run", "Just simulate integration".some)
    ++ makeFormField("coreDnsAzure", "bool", "AKS", "Use when running on AKS".some)
    ++ makeFormField(
      "coreDnsConfigMapName",
      "string",
      "Config map name",
      "The name of the coredns config-map".some,
      more = Json.obj("placeholder" -> "coredns")
    )
    ++ makeFormField(
      "coreDnsDeploymentName",
      "string",
      "Deployment name",
      "The name of the coredns deployment".some,
      more = Json.obj("placeholder" -> "coredns")
    )
    ++ makeFormField(
      "corednsPort",
      "number",
      "Coredns port",
      "The DNS port to expose service mesh regions".some,
      more = Json.obj("placeholder" -> "53")
    )
    ++ makeFormField("coreDnsEnv", "string", "Coredns env", "Preffix for meshDomain".some)

    ++ makeFormField(
      "openshiftDnsOperatorIntegration",
      "bool",
      "Openshift dns integration",
      "Auto register service mesh in openshift DNS operator".some
    )
    ++ makeFormField("openshiftDnsOperatorCleanup", "bool", "Cleanup", "Cleanup DNS operator".some)
    ++ makeFormField(
      "openshiftDnsOperatorCleanupNames",
      "array",
      "Cleanup names",
      "Cleanup DNS operator based on names".some,
      more = Json.obj("suffix" -> "regex")
    )
    ++ makeFormField(
      "openshiftDnsOperatorCleanupDomains",
      "array",
      "Cleanup domains",
      "Cleanup DNS operator based on domains".some,
      more = Json.obj("suffix" -> "regex")
    )
    ++ makeFormField(
      "openshiftDnsOperatorCoreDnsNamespace",
      "string",
      "DNS operator namespace",
      "DNS operator namespace".some,
      more = Json.obj("placeholder" -> "otoroshi")
    )
    ++ makeFormField(
      "openshiftDnsOperatorCoreDnsName",
      "string",
      "DNS operator name",
      "DNS operator name".some,
      more = Json.obj("placeholder" -> "otoroshi-dns")
    )
    ++ makeFormField(
      "openshiftDnsOperatorCoreDnsPort",
      "number",
      "DNS operator port number",
      "DNS operator port number".some,
      more = Json.obj("placeholder" -> "5353")
    )

    ++ makeFormField(
      "kubeDnsOperatorIntegration",
      "bool",
      "Kube dns integration",
      "Auto register service mesh in legacy kubedns".some
    )
    ++ makeFormField(
      "kubeDnsOperatorCoreDnsNamespace",
      "string",
      "Kube dns namespace",
      "Kube dns namespace".some,
      more = Json.obj("placeholder" -> "otoroshi")
    )
    ++ makeFormField(
      "kubeDnsOperatorCoreDnsName",
      "string",
      "Kube dns name",
      "Kube dns name".some,
      more = Json.obj("placeholder" -> "otoroshi-dns")
    )
    ++ makeFormField(
      "kubeDnsOperatorCoreDnsPort",
      "number",
      "Kube dns port number",
      "Kube dns port number".some,
      more = Json.obj("placeholder" -> "5353")
    )

    ++ makeFormField("gatewayApi", "bool", "Enable Gateway API", "Enable Kubernetes Gateway API controller".some)
    ++ makeFormField(
      "gatewayApiControllerName",
      "string",
      "Controller name",
      "The controller name used in GatewayClass resources".some,
      more = Json.obj("placeholder" -> "otoroshi.io/gateway-controller")
    )
    ++ makeFormField(
      "gatewayApiHttpListenerPort",
      "number",
      "HTTP listener port",
      "The HTTP port that Otoroshi actually listens on (for Gateway listener validation)".some,
      more = Json.obj("placeholder" -> "8080")
    )
    ++ makeFormField(
      "gatewayApiHttpsListenerPort",
      "number",
      "HTTPS listener port",
      "The HTTPS port that Otoroshi actually listens on (for Gateway listener validation)".some,
      more = Json.obj("placeholder" -> "8443")
    )
    ++ makeFormField(
      "gatewayApiSyncIntervalSeconds",
      "number",
      "Sync interval",
      "Number of seconds between Gateway API syncs".some,
      more = Json.obj("suffix" -> "seconds")
    )
    ++ makeFormField(
      "gatewayApiGatewayServiceName",
      "string",
      "Gateway service name",
      "Kubernetes Service name to resolve for Gateway status addresses. If empty, uses otoroshiServiceName".some,
      more = Json.obj("placeholder" -> "otoroshi-gateway-service")
    )
    ++ makeFormField(
      "gatewayApiAddresses",
      "string",
      "Static addresses (JSON)",
      "Static addresses for Gateway status (overrides service resolution). JSON array of {type,value} objects".some,
      more = Json.obj("placeholder" -> """[{"type":"IPAddress","value":"1.2.3.4"}]""")
    )
  )
}
