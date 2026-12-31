package otoroshi.plugins.jobs.kubernetes

import otoroshi.env.Env
import otoroshi.models.ServiceDescriptor
import otoroshi.next.models.NgRoute
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import otoroshi.security.OtoroshiClaim
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.utils.syntax.implicits.*

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import scala.util.control.NoStackTrace

trait KubernetesEntity {
  def raw: JsValue
  def pretty: String                        = raw.prettify
  lazy val spec: JsObject                   = (raw \ "spec").asOpt[JsObject].getOrElse(Json.obj())
  lazy val creationVersion: Option[String]  = raw
    .select("metadata")
    .select("annotations")
    .select("kubectl.kubernetes.io/last-applied-configuration")
    .asOpt[String]
    .flatMap(_.parseJson.select("apiVersion").asOpt[String])
  lazy val uid: String                      = (raw \ "metadata" \ "uid").as[String]
  lazy val name: String                     = (raw \ "metadata" \ "name").as[String]
  lazy val metaKind: Option[String]         = annotations.get("io.otoroshi/kind").orElse(annotations.get("otoroshi.io/kind"))
  lazy val metaId: Option[String]           = annotations.get("io.otoroshi/id").orElse(annotations.get("otoroshi.io/id"))
  lazy val namespace: String                = (raw \ "metadata" \ "namespace").as[String]
  lazy val path: String                     = s"$namespace/$name"
  lazy val createdAt: String                = (raw \ "metadata" \ "creationTimestamp").asOpt[String].getOrElse("")
  lazy val labels: Map[String, String]      = (raw \ "metadata" \ "labels").asOpt[Map[String, String]].getOrElse(Map.empty)
  lazy val annotations: Map[String, String] =
    (raw \ "metadata" \ "annotations").asOpt[Map[String, String]].getOrElse(Map.empty)
}

case class KubernetesNamespace(raw: JsValue) extends KubernetesEntity
case class KubernetesService(raw: JsValue)   extends KubernetesEntity {
  lazy val clusterIP: String = (raw \ "spec" \ "clusterIP").as[String]
}
case class KubernetesConfigMap(raw: JsValue) extends KubernetesEntity {
  lazy val rawObj                      = raw.as[JsObject]
  //lazy val corefile: String      = (raw \ "data" \ "Corefile").as[String]
  def corefile(azure: Boolean): String =
    (if (azure) (raw \ "data" \ "otoroshi.server").asOpt[String] else (raw \ "data" \ "Corefile").asOpt[String])
      .getOrElse("")
  lazy val data: JsObject              = (raw \ "data").asOpt[JsObject].getOrElse(Json.obj())
  lazy val stubDomains: JsObject       =
    (data \ "stubDomains").asOpt[String].flatMap(str => Json.parse(str).asOpt[JsObject]).getOrElse(Json.obj())
  def hasOtoroshiMesh(conf: KubernetesConfig): Boolean = {
    val dnsConfigFile  = if (conf.coreDnsAzure) "otoroshi.server" else "Corefile"
    val coreDnsNameEnv = conf.coreDnsEnv.map(e => s"$e-").getOrElse("")
    (raw \ "data" \ dnsConfigFile).asOpt[String] match {
      case None    => true // because Corefile should be there, so avoid to do something wrong
      case Some(coreFile)
          if coreFile.contains(s"### otoroshi-${coreDnsNameEnv}mesh-begin ###") && coreFile.contains(
            s"### otoroshi-${coreDnsNameEnv}mesh-end ###"
          ) =>
        true
      case Some(_) => false
    }
  }
}

case class KubernetesValidatingWebhookConfiguration(raw: JsValue) extends KubernetesEntity {
  lazy val webhooks: JsArray = (raw \ "webhooks").as[JsArray]
}

case class KubernetesMutatingWebhookConfiguration(raw: JsValue) extends KubernetesEntity {
  lazy val webhooks: JsArray = (raw \ "webhooks").as[JsArray]
}

case class KubernetesOpenshiftDnsOperatorServer(raw: JsValue) {
  lazy val name: String                        = raw.select("name").as[String]
  lazy val zones: Seq[String]                  = raw.select("zones").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
  lazy val forwardPluginUpstreams: Seq[String] =
    raw.select("forwardPlugin").select("upstreams").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
}

case class KubernetesOpenshiftDnsOperator(raw: JsValue) extends KubernetesEntity {
  lazy val servers = (raw \ "spec" \ "servers")
    .asOpt[JsArray]
    .map(_.value.map(KubernetesOpenshiftDnsOperatorServer.apply))
    .getOrElse(Seq.empty).toSeq
}

case class KubernetesEndpoint(raw: JsValue) extends KubernetesEntity

case class KubernetesOtoroshiResource(raw: JsValue) extends KubernetesEntity

case class KubernetesIngressClassParameters(raw: JsValue) {
  lazy val apiGroup: String = (raw \ "apiGroup").as[String]
  lazy val kind: String     = (raw \ "kind").as[String]
  lazy val name: String     = (raw \ "name").as[String]
}

case class KubernetesIngressClass(raw: JsValue) extends KubernetesEntity {
  lazy val controller: String                           = (spec \ "controller").as[String]
  lazy val parameters: KubernetesIngressClassParameters = KubernetesIngressClassParameters(
    (spec \ "parameters").as[JsValue]
  )
  lazy val isDefault: Boolean                           =
    annotations.get("ingressclass.kubernetes.io/is-default-class").map(_ == "true").getOrElse(false)
}

case class KubernetesIngress(raw: JsValue) extends KubernetesEntity {
  lazy val ingressClazz: Option[String]     =
    annotations.get("kubernetes.io/ingress.class").orElse(spec.select("ingressClassName").asOpt[String])
  lazy val ingressClassName: Option[String] = spec.select("ingressClassName").asOpt[String]
  lazy val ingress: IngressSupport.NetworkingV1beta1IngressItem = {
    IngressSupport.NetworkingV1beta1IngressItem.reader.reads(raw).get
  }
  def isValid(): Boolean                    = true
  def updateIngressStatus(client: KubernetesClient): Future[Unit] = {
    if (
      client.config.ingressEndpointPublishedService.isEmpty || (client.config.ingressEndpointHostname.isEmpty || client.config.ingressEndpointIp.isEmpty)
    ) {
      ().future
    } else {
      client.config.ingressEndpointPublishedService match {
        case None             => {
          // TODO: update with ingressEndpointHostname and ingressEndpointIp
        }
        case Some(pubService) => {
          // TODO: update with pubService
        }
      }
    }
    ().future
  }
  //[REMOVE SERVICEDESC] def asDescriptors(conf: KubernetesConfig, otoConfig: OtoAnnotationConfig, client: KubernetesClient, logger: Logger)(
  //[REMOVE SERVICEDESC]     using
  //[REMOVE SERVICEDESC]     env: Env,
  //[REMOVE SERVICEDESC]     ec: ExecutionContext
  //[REMOVE SERVICEDESC] ): Future[Seq[ServiceDescriptor]] = {
  //[REMOVE SERVICEDESC]   KubernetesIngressToDescriptor.asDescriptors(this)(conf, otoConfig, client, logger)(using env, ec)
  //[REMOVE SERVICEDESC] }

  def asRoutes(conf: KubernetesConfig, otoConfig: OtoAnnotationConfig, client: KubernetesClient, logger: Logger)(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Seq[NgRoute]] = {
    KubernetesIngressToDescriptor.asRoutes(this)(conf, otoConfig, client, logger)(using env, ec)
  }
}

case class KubernetesPod(raw: JsValue)        extends KubernetesEntity
case class KubernetesDeployment(raw: JsValue) extends KubernetesEntity

case class KubernetesCertSecret(raw: JsValue) extends KubernetesEntity {
  lazy val data: JsValue      = (raw \ "data").as[JsValue]
  lazy val isOtoCert: Boolean = metaKind.isDefined
  def cert: Option[Cert]      =
    Try {
      val crt = (data \ "tls.crt").asOpt[String]
      val key = (data \ "tls.key").asOpt[String]
      (crt, key) match {
        case (Some(crtData), keyDataOpt) =>
          Cert(
            "kubernetes - " + name,
            new String(DynamicSSLEngineProvider.base64Decode(crtData)),
            new String(DynamicSSLEngineProvider.base64Decode(keyDataOpt.getOrElse("")))
          ).some
        case _                           => None
      }
    }.toOption.flatten
}

case class KubernetesSecret(raw: JsValue) extends KubernetesEntity {
  lazy val theType: String                         = (raw \ "type").as[String]
  lazy val base64Data: Map[String, String]         = (raw \ "data").asOpt[Map[String, String]].getOrElse(Map.empty)
  lazy val data                                    = base64Data.view.mapValues(v => new String(OtoroshiClaim.decoder.decode(v))).toMap
  lazy val stringData: Option[Map[String, String]] = (raw \ "stringData").asOpt[Map[String, String]]
  lazy val hasStringData: Boolean                  = stringData.isDefined
  def cert: KubernetesCertSecret                   = KubernetesCertSecret(raw)

  // the annotation of a secret that the resources of other namespaces can use. The other annotations are not kept when
  // it is written
  lazy val sharing: Map[String, String] =
    annotations.view.filterKeys(_ == KubernetesSecret.allowedNamespacesKey).toMap

  // whether the resources of a namespace can use this secret
  def isUsableFrom(from: String): Boolean =
    namespace == from || annotations
      .get(KubernetesSecret.allowedNamespacesKey)
      .exists(_.split(",").exists(p => p.trim.nonEmpty && KubernetesCrdsKinds.matches(p, from)))
}

object KubernetesSecret {

  // the namespaces, or patterns of namespaces, whose resources can use a secret, separated by commas
  val allowedNamespacesKey = "otoroshi.io/allowed-namespaces"

  private val validName = "[a-z0-9]([-a-z0-9.]*[a-z0-9])?".r

  // the names written in a resource end in the urls of the api server
  def isValidName(name: String): Boolean = validName.matches(name)
}

case class OtoResHolder[T](raw: JsValue, typed: T) extends KubernetesEntity

// an id a resource gives to its entity
case class KubernetesIdClaim(id: String, path: String, createdAt: String)

// the id of an entity is made from the namespace and the name of its resource, or comes from its annotations: two
// resources can give the same one. It belongs to the resource the stored entity comes from, and to the oldest one when
// there is none yet. The other resources are not synced as long as this entity exists
object KubernetesIds {

  val pathKey      = "kubernetes-path"
  val namespaceKey = "kubernetes-namespace"

  // the path of the resource that holds each id. stored: the paths of the resources of the stored entities, by id
  def holders(claims: Seq[KubernetesIdClaim], stored: Map[String, String]): Map[String, String] =
    claims.groupBy(_.id).map { case (id, sameId) =>
      (id, stored.getOrElse(id, sameId.minBy(claim => (claim.createdAt, claim.path)).path))
    }

  // whether a resource can use an entity that is already there: it comes from this resource, or it comes from none and
  // the namespace of the resource can take it over
  def canUse(conf: KubernetesConfig, metadata: Map[String, String], resource: KubernetesEntity): Boolean =
    metadata.get(pathKey) match {
      case Some(path) => path == resource.path
      case None       => canAdopt(conf, resource.namespace)
    }

  def canAdopt(conf: KubernetesConfig, namespace: String): Boolean =
    namespace == conf.otoroshiNamespace ||
    conf.crdsAdoptionNamespaces.exists(pattern => KubernetesCrdsKinds.matches(pattern, namespace))

  def refusal(id: String, path: String, holder: String): String =
    s"the resource $path is not synced: the id '$id' is the one of the resource $holder"

  // whether an entity comes from one of the namespaces of a partial sync (onlyIn). A sync of all the namespaces of the
  // configuration has none: the entities of the other namespaces are out of date for it
  def isIn(onlyIn: Option[Seq[String]], metadata: Map[String, String]): Boolean =
    onlyIn.forall(namespaces => namespaces.contains("*") || metadata.get(namespaceKey).exists(namespaces.contains))
}

class KubernetesEntityNotAdopted(id: String, path: String)
    extends RuntimeException(
      s"the resource $path is not synced: the entity '$id' already exists and does not come from it. The namespaces that can take over such an entity are the one of otoroshi, and the ones of crdsAdoptionNamespaces in the kubernetes configuration"
    )
    with NoStackTrace

class KubernetesIdHeldByAnother(id: String, path: String, holder: String)
    extends RuntimeException(KubernetesIds.refusal(id, path, holder))
    with NoStackTrace
