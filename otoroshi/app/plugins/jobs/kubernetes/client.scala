package otoroshi.plugins.jobs.kubernetes

import java.util.Base64
import play.api.libs.ws.WSBodyReadables.given
import play.api.libs.ws.WSBodyWritables.given
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import java.util.regex.Pattern
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.scaladsl.{Concat, Framing, Sink, Source}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.models.*
import org.joda.time.DateTime
import otoroshi.security.IdGenerator
import otoroshi.utils.UrlSanitizer
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.{WSRequest, WSResponse}
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider, PemHeaders}

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}
import otoroshi.utils.http.Implicits.*

import java.nio.charset.StandardCharsets
import scala.collection.concurrent.TrieMap

object KubernetesClientNotifications {

  private val logger                          = Logger("otoroshi-plugins-kubernetes-client")
  private val started                         = new AtomicBoolean(false)
  private val forbiddenEntities               = new TrieMap[String, Unit]()
  private val missingCustomResourceDefinition = new TrieMap[String, Unit]()
  // the resources the default rule on the kinds leaves out, and whether it has been said: once is enough
  private val leftOutResources                = new TrieMap[String, Boolean]()

  private def printLeftOutResources(): Unit = {
    val leftOut = leftOutResources.collect { case (name, false) => name }.toSeq.sorted
    if (leftOut.nonEmpty) {
      leftOut.foreach(name => leftOutResources.put(name, true))
      logger.warn(s"""
           |the following resources are ignored, because their kind rules the whole instance and they are not in the namespace of otoroshi:
           |
           |${leftOut.map(e => s"  - ${e}").mkString("\n")}
           |
           |Their entities stay in otoroshi as they are. Move these resources to the namespace of otoroshi (`otoroshiNamespace`),
           |or set `crdsKinds` in the kubernetes configuration to choose the kinds to read in each namespace.
           |You can find the documentation on how to do it here: https://www.otoroshi.io/docs/deploy/kubernetes#choose-the-kinds-of-entities-the-job-reads
           |
           |""".stripMargin)
    }
  }

  private def printErrors(): Unit = {
    printLeftOutResources()
    if (forbiddenEntities.nonEmpty) {
      val forbiddenEntities1 = forbiddenEntities.keySet.toSeq
      forbiddenEntities.clear()
      logger.warn(s"""
           |it seems that you cannot access the following Kubernetes entities:
           |
           |${forbiddenEntities1.sortWith((a, b) => a.compareTo(b) < 1).map(e => s"  - ${e}").mkString("\n")}
           |
           |You have to create/update the rbac definition for you otoroshi cluster.
           |You can use otoroshictl from Cloud APIM to do it (https://cloud-apim.github.io/otoroshictl/).
           |You can find the documentation on how to do it here: https://www.otoroshi.io/docs/deploy/kubernetes#updating-rbac-and-crds-when-upgrading-otoroshi-using-otoroshictl
           |Basically something like `$$ otoroshictl resources rbac --namespace mynamespace | kubectl apply -f -` should be enough.
           |
           |""".stripMargin)
    }
    if (missingCustomResourceDefinition.nonEmpty) {
      val missingCustomResourceDefinition1 = missingCustomResourceDefinition.keySet.toSeq
      missingCustomResourceDefinition.clear()
      logger.warn(s"""
           |it seems that you did not deploy the following Kubernetes Custom Resource Defintitions:
           |
           |${missingCustomResourceDefinition1.sortWith((a, b) => a.compareTo(b) < 1).map(e => s"  - ${e}").mkString("\n")}
           |
           |You have to create/update the CRDs definition for you otoroshi cluster.
           |You can use otoroshictl from Cloud APIM to do it (https://cloud-apim.github.io/otoroshictl/).
           |You can find the documentation on how to do it here: https://www.otoroshi.io/docs/deploy/kubernetes#updating-rbac-and-crds-when-upgrading-otoroshi-using-otoroshictl
           |Basically something like `$$ otoroshictl resources crds | kubectl apply -f -` should be enough.
           |
           |""".stripMargin)
    }
  }

  def registerMissionCustomResourceDefinition(name: String): Unit = {
    if (name.startsWith("proxy.otoroshi.io")) {
      missingCustomResourceDefinition.putIfAbsent(
        name
          .replace("proxy.otoroshi.io/v1", "proxy.otoroshi.io")
          .replace("v1/", ""),
        ()
      )
    }
  }

  def registerLeftOutResource(kind: String, path: String): Unit = leftOutResources.putIfAbsent(s"$kind $path", false)

  def registerForbiddenEntities(name: String): Unit = {
    forbiddenEntities.putIfAbsent(
      name
        .replace("proxy.otoroshi.io/v1", "proxy.otoroshi.io")
        .replace("v1/", ""),
      ()
    )
  }

  def startIfNeeded(env: Env): Unit = {
    if (started.compareAndSet(false, true)) {
      env.otoroshiScheduler.scheduleWithFixedDelay(1.seconds, 10.seconds) { () =>
        printErrors()
      }(using env.otoroshiExecutionContext)
    }
  }
}

// TODO: watch res to trigger sync
class KubernetesClient(val config: KubernetesConfig, env: Env) {

  private val logger = Logger("otoroshi-plugins-kubernetes-client")

  implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  KubernetesClientNotifications.startIfNeeded(env)

  // a saved cert only reaches DynamicSSLEngineProvider.certificates with the next proxy state sync, but the jobs
  // call the api server right after building their client, so the cert has to be usable right away
  private def saveAndUseRightAway(cert: Cert): Unit = {
    DynamicSSLEngineProvider.autogenCerts.put(cert.id, cert)
    cert.save()(using ec, env)
  }

  config.caCert.foreach { cert =>
    try {
      val decoded = {
        val trimmed = cert.trim
        if (trimmed.startsWith("-----BEGIN CERTIFICATE-----")) {
          cert
        } else {
          Try(new String(Base64.getDecoder.decode(cert), StandardCharsets.UTF_8)) match {
            case Failure(e)           => cert
            case Success(decodedCert) => decodedCert
          }
        }
      }
      val caCert = Cert.apply("kubernetes-ca-cert", decoded, "").copy(id = "kubernetes-ca-cert")
      DynamicSSLEngineProvider.certificates.find { case (k, c) =>
        c.id == "kubernetes-ca-cert"
      } match {
        case Some((k, c)) if c.contentHash == caCert.contentHash => ()
        case _                                                   => saveAndUseRightAway(caCert.enrich())
      }
    } catch {
      case e: Throwable => logger.error("error while reading ca-cert", e)
    }
  }
  config.clientCert.foreach { cert =>
    try {
      val caCert =
        Cert.apply("kubernetes-client-cert", cert, config.clientCertKey.get).copy(id = "kubernetes-client-cert")
      DynamicSSLEngineProvider.certificates.find { case (k, c) =>
        c.id == "kubernetes-client-cert"
      } match {
        case Some((k, c)) if c.contentHash == caCert.contentHash => ()
        case _                                                   => saveAndUseRightAway(caCert.enrich())
      }
    } catch {
      case e: Throwable => logger.error("error while reading kubernetes-client-cert", e)
    }
  }

  private def asyncSequence[T](seq: Seq[() => Future[T]], par: Int = 1): Future[Seq[T]] = {
    Source(seq.toList)
      .mapAsync(par) { f => f() }
      .runWith(Sink.seq[T])
  }

  private def client(url: String, wildcard: Boolean = true): WSRequest = {
    val _uri         = UrlSanitizer.collapseDoubleSlashes(config.endpoint + url)
    val uri          = if (wildcard) Uri(_uri.replace("/namespaces/*", "")) else Uri(_uri)
    if (logger.isDebugEnabled) logger.debug(s"built uri: $uri")
    val clientConfig = ClientConfig(
      connectionTimeout = config.connectionTimeout,
      idleTimeout = config.idleTimeout,
      callAndStreamTimeout = config.callAndStreamTimeout
    )
    env.Ws
      .akkaUrlWithTarget(
        uri.toString(),
        Target(
          host = uri.authority.host.toString(),
          scheme = uri.scheme,
          mtlsConfig = MtlsConfig(
            mtls = true,
            loose = config.trust,
            trustAll = config.trust,
            certs = config.clientCert.map(_ => Seq("kubernetes-client-cert")).getOrElse(Seq.empty).toSeq,
            trustedCerts = config.caCert.map(_ => Seq("kubernetes-ca-cert")).getOrElse(Seq.empty).toSeq
          )
        ),
        clientConfig
      )
      .withRequestTimeout(
        clientConfig.extractTimeout(uri.toRelative.path.toString(), _.callAndStreamTimeout, _.callAndStreamTimeout)
      )
      .applyOn(req =>
        config.token match {
          case None        => req
          case Some(token) =>
            req.withHttpHeaders(
              "Authorization" -> s"Bearer ${token}"
            )
        }
      )
      .applyOn(req =>
        config.userPassword match {
          case None        => req
          case Some(token) =>
            req.withHttpHeaders(
              "Authorization" -> s"Basic ${Base64.getEncoder.encodeToString(token.getBytes)}"
            )
        }
      )
  }

  private def filterLabels[A <: KubernetesEntity](items: Seq[A]): Seq[A] = {
    // TODO: handle kubernetes label expressions
    if (config.labels.isEmpty) {
      items
    } else {
      items.filter(i => config.labels.forall(t => i.labels.get(t._1) == t._2.some))
    }
  }

  private def filterNamespaceLabels[A <: KubernetesEntity](items: Seq[A]): Seq[A] = {
    // TODO: handle kubernetes label expressions
    if (config.namespacesLabels.isEmpty) {
      items
    } else {
      items.filter(i => config.namespacesLabels.forall(t => i.labels.get(t._1) == t._2.some))
    }
  }

  // the names of the namespaces the jobs read: the ones of the list (* for all of them), that have the labels
  def fetchSyncedNamespaces(): Future[Seq[String]] = {
    if (config.namespacesLabels.isEmpty) {
      config.namespaces.vfuture
    } else {
      fetchNamespaces().map { namespaces =>
        filterNamespaceLabels(namespaces)
          .map(_.name)
          .filter(name => config.namespaces.contains("*") || config.namespaces.contains(name))
      }
    }
  }

  def fetchNamespaces(): Future[Seq[KubernetesNamespace]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces")
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
            KubernetesNamespace(item)
          }
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("namespaces")
          resp.ignore()
          Seq.empty
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("namespaces")
          resp.ignore()
          Seq.empty
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchNamespaces: bad status ${resp.status}")
          Seq.empty
        }
      }
  }
  def fetchServices(): Future[Seq[KubernetesService]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/services")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesService(item)
              }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("services")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("services")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchServices: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }
  def fetchService(namespace: String, name: String): Future[Option[KubernetesService]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/services/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesService(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("services")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("services")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchService: bad status ${resp.status}")
          None
        }
      }
  }
  def fetchSecret(namespace: String, name: String): Future[Option[KubernetesSecret]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesSecret(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("secrets")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("secrets")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchSecret: bad status ${resp.status}")
          None
        }
      }
  }
  def fetchEndpoints(): Future[Seq[KubernetesEndpoint]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/endpoints")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesEndpoint(item)
              }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("endpoints")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("endpoints")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchEndpoints: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }
  def fetchEndpoint(namespace: String, name: String): Future[Option[KubernetesEndpoint]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/endpoints/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesEndpoint(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("endpoints")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("endpoints")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchEndpoint: bad status ${resp.status}")
          None
        }
      }
  }
  // networking.k8s.io/v1beta1 (Ingress & IngressClass) was deprecated in Kubernetes 1.19 and
  // removed in 1.22. We always query the stable networking.k8s.io/v1 endpoint first and only
  // fall back to the legacy v1beta1 one when v1 is not served (404), i.e. on clusters older
  // than 1.19. A 403 is an RBAC issue shared by both versions, so it does not trigger a fallback.
  private def fetchIngressJson(v1Url: String, v1beta1Url: String, entityName: String): Future[Option[JsValue]] = {
    def get(url: String): Future[WSResponse] =
      client(url).addHttpHeaders("Accept" -> "application/json").get()

    def handleLegacy(resp: WSResponse): Option[JsValue] = {
      if (resp.status == 200) {
        Some(resp.json)
      } else if (resp.status == 403) {
        KubernetesClientNotifications.registerForbiddenEntities(entityName)
        resp.ignore()
        None
      } else if (resp.status == 404) {
        KubernetesClientNotifications.registerMissionCustomResourceDefinition(entityName)
        resp.ignore()
        None
      } else {
        resp.ignore()
        logger.error(s"bad http status while fetching $entityName (v1beta1): ${resp.status}")
        None
      }
    }

    get(v1Url).flatMap { resp =>
      if (resp.status == 200) {
        Some(resp.json).vfuture
      } else if (resp.status == 403) {
        KubernetesClientNotifications.registerForbiddenEntities(entityName)
        resp.ignore()
        None.vfuture
      } else if (resp.status == 404) {
        // v1 not served by this cluster: fall back to the legacy v1beta1 endpoint
        resp.ignore()
        get(v1beta1Url).map(handleLegacy)
      } else {
        resp.ignore()
        logger.error(s"bad http status while fetching $entityName (v1): ${resp.status}")
        None.vfuture
      }
    }
  }
  def fetchIngressesAndFilterLabels(): Future[Seq[KubernetesIngress]] = {
    asyncSequence(config.namespaces.map { namespace => () =>
      fetchIngressJson(
        s"/apis/networking.k8s.io/v1/namespaces/$namespace/ingresses",
        s"/apis/networking.k8s.io/v1beta1/namespaces/$namespace/ingresses",
        "networking.k8s.io/ingresses"
      ).map {
        case Some(json) =>
          filterLabels((json \ "items").as[JsArray].value.toSeq.map { item =>
            KubernetesIngress(item)
          })
        case None       => Seq.empty
      }
    }).map(_.flatten)
  }
  def fetchIngresses(): Future[Seq[KubernetesIngress]] = {
    asyncSequence(config.namespaces.map { namespace => () =>
      fetchIngressJson(
        s"/apis/networking.k8s.io/v1/namespaces/$namespace/ingresses",
        s"/apis/networking.k8s.io/v1beta1/namespaces/$namespace/ingresses",
        "networking.k8s.io/ingresses"
      ).map {
        case Some(json) =>
          (json \ "items").as[JsArray].value.toSeq.map { item =>
            KubernetesIngress(item)
          }
        case None       => Seq.empty
      }
    }).map(_.flatten)
  }
  def fetchIngressClasses(): Future[Seq[KubernetesIngressClass]] = {
    asyncSequence(config.namespaces.map { namespace => () =>
      fetchIngressJson(
        s"/apis/networking.k8s.io/v1/namespaces/$namespace/ingressclasses",
        s"/apis/networking.k8s.io/v1beta1/namespaces/$namespace/ingressclasses",
        "networking.k8s.io/ingressClasses"
      ).map {
        case Some(json) =>
          (json \ "items").as[JsArray].value.toSeq.map { item =>
            KubernetesIngressClass(item)
          }
        case None       => Seq.empty
      }
    }).map(_.flatten)
  }
  def fetchDeployments(): Future[Seq[KubernetesDeployment]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/apis/apps/v1/namespaces/$namespace/deployments")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesDeployment(item)
              }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("apps/deployments")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("apps/deployments")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchDeployments: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }
  def fetchPods(): Future[Seq[KubernetesPod]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/pods")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesPod(item)
              }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("pods")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("pods")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchPods: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }
  def fetchCerts(): Future[Seq[KubernetesCertSecret]] = {
    fetchSecrets().map(secrets => secrets.filter(_.theType == "kubernetes.io/tls").map(_.cert))
  }
  def fetchCertsAndFilterLabels(): Future[Seq[KubernetesCertSecret]] = {
    fetchSecretsAndFilterLabels().map(secrets => secrets.filter(_.theType == "kubernetes.io/tls").map(_.cert))
  }
  def fetchSecrets(): Future[Seq[KubernetesSecret]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesSecret(item)
              }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("secrets")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("secrets")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchSecrets: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }
  def fetchSecretsAndFilterLabels(): Future[Seq[KubernetesSecret]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets")
      () =>
        cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map { item =>
                KubernetesSecret(item)
              })
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("secrets")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition("secrets")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"fetchSecretsAndFilterLabels: bad status ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchDeployment(namespace: String, name: String): Future[Option[KubernetesDeployment]] = {
    val cli: WSRequest = client(s"/apis/apps/v1/namespaces/$namespace/deployments/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesDeployment(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("apps/deployments")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("apps/deployments")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchDeployment: bad status ${resp.status}")
          None
        }
      }
  }

  def fetchConfigMap(namespace: String, name: String): Future[Option[KubernetesConfigMap]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/configmaps/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesConfigMap(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("configmaps")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("configmaps")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchConfigMap: bad status ${resp.status}")
          None
        }
      }
  }

  def updateConfigMap(
      namespace: String,
      name: String,
      newValue: KubernetesConfigMap
  ): Future[Either[(Int, String), KubernetesConfigMap]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/configmaps/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json"
      )
    req
      .put(newValue.raw)
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesConfigMap(resp.json).right
          } else {
            Left((resp.status, resp.body))
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            Left((0, e.getMessage))
        }
      }
      .andThen { case Failure(exception) =>
        req.ignore()
      }
  }

  def fetchOtoroshiResources[T](
      pluralName: String,
      reader: Reads[T],
      customize: (JsValue, KubernetesOtoroshiResource) => JsValue = (a, b) => a
  ): Future[Seq[OtoResHolder[T]]] = {
    // a kind the job does not read is not even fetched, nor in a namespace whose rules exclude it. What the default rule
    // leaves out is fetched, only to say it
    val namespaces = config.namespaces.filter(ns =>
      ns == "*" || config.crdsKinds.reads(pluralName, Some(ns)) || config.crdsKinds.leavesOut(pluralName, ns)
    )
    if (!config.crdsKinds.readsKind(pluralName) || namespaces.isEmpty) {
      Seq.empty[OtoResHolder[T]].vfuture
    } else {
      asyncSequence(namespaces.flatMap { namespace =>
        Seq(
          fetchOtoroshiResourcesForNamespaceAndVersion[T](pluralName, namespace, "v1", reader, customize)
          // fetchOtoroshiResourcesForNamespaceAndVersion[T](pluralName, namespace, "v1alpha1", reader, customize)
        )
      }).map(_.flatten.groupBy(_.uid).values.flatMap(_.headOption).toSeq)
    }
  }

  def fetchOtoroshiResourcesForNamespaceAndVersion[T](
      pluralName: String,
      namespace: String,
      version: String,
      reader: Reads[T],
      customize: (JsValue, KubernetesOtoroshiResource) => JsValue = (a, b) => a
  ): () => Future[Seq[OtoResHolder[T]]] = {
    val cli: WSRequest = client(s"/apis/proxy.otoroshi.io/$version/namespaces/$namespace/$pluralName")
    () => {
      cli
        .addHttpHeaders(
          "Accept" -> "application/json"
        )
        .get()
        .map { resp =>
          Try {
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map(v => KubernetesOtoroshiResource(v)))
                // the namespace of a resource fetched from all of them is only known now
                .filter { item =>
                  if (config.crdsKinds.leavesOut(pluralName, item.namespace)) {
                    KubernetesClientNotifications.registerLeftOutResource(pluralName, item.path)
                  }
                  config.crdsKinds.reads(pluralName, Some(item.namespace))
                }
                .map { item =>
                  val spec                      = (item.raw \ "spec").as[JsValue]
                  val (failed, err, customSpec) = Try(customize(spec, item)) match {
                    case Success(value) => (false, None, value)
                    case Failure(e)     => (true, e.some, spec)
                  }
                  Try {
                    (reader.reads(customSpec), item.raw)
                  }.debug {
                    case Success(_) if failed => {
                      logger.error(s"error while customizing spec entity of type $pluralName", err.get)
                      FailedCrdParsing(
                        `@id` = env.snowflakeGenerator.nextIdStr(),
                        `@env` = env.env,
                        namespace = namespace,
                        pluralName = pluralName,
                        crd = item.raw,
                        customizedSpec = customSpec,
                        error = err.map(_.getMessage).getOrElse("--")
                      ).toAnalytics()(using env)
                    }
                    case Success(_)           => ()
                    case Failure(e)           =>
                      logger.error(s"error while reading entity of type $pluralName", e)
                      FailedCrdParsing(
                        `@id` = env.snowflakeGenerator.nextIdStr(),
                        `@env` = env.env,
                        namespace = namespace,
                        pluralName = pluralName,
                        crd = item.raw,
                        customizedSpec = customSpec,
                        error = e.getMessage
                      ).toAnalytics()(using env)
                  }
                }
                .collect { case Success((JsSuccess(item, _), raw)) =>
                  OtoResHolder(raw, item)
                }
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities(s"proxy.otoroshi.io/${pluralName}")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition(s"proxy.otoroshi.io/${pluralName}")
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              if (logger.isDebugEnabled)
                logger.debug(s"fetchOtoroshiResources ${pluralName}: bad status ${resp.status}")
              Seq.empty
            }
          } match {
            case Success(r) => r
            case Failure(e) => Seq.empty
          }
        }
    }
  }

  def createSecret(
      namespace: String,
      name: String,
      typ: String,
      data: JsValue,
      kind: String,
      id: String
  ): Future[Option[KubernetesSecret]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json"
      )
    req
      .post(
        Json.obj(
          "apiVersion" -> "v1",
          "kind"       -> "Secret",
          "metadata"   -> Json.obj(
            "name"        -> name,
            "annotations" -> Json.obj(
              "otoroshi.io/kind" -> kind,
              "otoroshi.io/id"   -> id
            )
          ),
          "type"       -> typ,
          "data"       -> data
        )
      )
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesSecret(resp.json).some
          } else {
            resp.ignore()
            // logger.error(s"error create cert: ${resp.status} - ${resp.body}")
            None
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            // logger.error(s"error create cert", e)
            resp.ignore()
            None
        }
      }
      .andThen { case Failure(_) =>
        req.ignore()
      }
  }

  def updateSecret(
      namespace: String,
      name: String,
      typ: String,
      data: JsObject,
      kind: String,
      id: String
  ): Future[Option[KubernetesSecret]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json"
      )
    req
      .put(
        Json.obj(
          "apiVersion" -> "v1",
          "kind"       -> "Secret",
          "metadata"   -> Json.obj(
            "name"        -> name,
            "annotations" -> Json.obj(
              "otoroshi.io/kind" -> kind,
              "otoroshi.io/id"   -> id
            )
          ),
          "type"       -> typ,
          "data"       -> data
        )
      )
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesSecret(resp.json).some
          } else {
            resp.ignore()
            // logger.error(s"error update cert: ${resp.status} - ${resp.body}")
            None
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            // logger.error(s"error update cert", e)
            None
        }
      }
      .andThen { case Failure(_) =>
        req.ignore()
      }
  }

  def deleteSecret(namespace: String, name: String): Future[Either[String, Unit]] = {
    val cli: WSRequest = client(s"/api/v1/namespaces/$namespace/secrets/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
    req
      .delete()
      .map { resp =>
        Try {
          if (resp.status == 200) {
            resp.ignore()
            ().right
          } else {
            resp.body[String].left
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            e.getMessage.left
        }
      }
  }

  def patchDeployment(namespace: String, name: String, body: JsValue): Future[Option[KubernetesDeployment]] = {
    val cli: WSRequest = client(s"/apis/apps/v1/namespaces/$namespace/deployments/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json-patch+json"
      )
    req
      .patch(body)
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesDeployment(resp.json).some
          } else {
            resp.ignore()
            if (logger.isDebugEnabled) logger.debug(s"patchDeployment: bad status ${resp.status}")
            None
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            None
        }
      }
      .andThen { case Failure(_) =>
        req.ignore()
      }
  }

  def fetchOpenshiftDnsOperator(): Future[Option[KubernetesOpenshiftDnsOperator]] = {
    val cli: WSRequest = client(s"/apis/operator.openshift.io/v1/dnses/default", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesOpenshiftDnsOperator(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("operator.openshift.io/dnses")
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition("operator.openshift.io/dnses")
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchOpenshiftDnsOperator: bad status ${resp.status}")
          None
        }
      }
  }

  def updateOpenshiftDnsOperator(
      source: KubernetesOpenshiftDnsOperator
  ): Future[Option[KubernetesOpenshiftDnsOperator]] = {
    fetchOpenshiftDnsOperator().flatMap {
      case None      => None.future
      case Some(dns) => {
        val cli: WSRequest = client(s"/apis/operator.openshift.io/v1/dnses/default", false)
        val req            = cli
          .addHttpHeaders(
            "Accept" -> "application/json"
          )
        req
          .put(dns.raw.as[JsObject] ++ Json.obj("spec" -> source.spec))
          .map { resp =>
            if (resp.status == 200) {
              KubernetesOpenshiftDnsOperator(resp.json).some
            } else {
              resp.ignore()
              if (logger.isDebugEnabled) logger.debug(s"updateOpenshiftDnsOperator: bad status ${resp.status}")
              None
            }
          }
          .andThen { case Failure(_) =>
            req.ignore()
          }
      }
    }
  }

  def fetchMutatingWebhookConfiguration(name: String): Future[Option[KubernetesMutatingWebhookConfiguration]] = {
    val cli: WSRequest = client(s"/apis/admissionregistration.k8s.io/v1/mutatingwebhookconfigurations/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesMutatingWebhookConfiguration(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities(
            "admissionregistration.k8s.io/mutatingwebhookconfigurations"
          )
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition(
            "admissionregistration.k8s.io/mutatingwebhookconfigurations"
          )
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchMutatingWebhookConfiguration: bad status ${resp.status}")
          None
        }
      }
  }

  def patchMutatingWebhookConfiguration(
      name: String,
      body: JsValue
  ): Future[Option[KubernetesMutatingWebhookConfiguration]] = {
    val cli: WSRequest = client(s"/apis/admissionregistration.k8s.io/v1/mutatingwebhookconfigurations/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json-patch+json"
      )
    req
      .patch(body)
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesMutatingWebhookConfiguration(resp.json).some
          } else {
            resp.ignore()
            if (logger.isDebugEnabled) logger.debug(s"patchMutatingWebhookConfiguration: bad status ${resp.status}")
            None
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            None
        }
      }
      .andThen { case Failure(_) =>
        req.ignore()
      }
  }

  def fetchValidatingWebhookConfiguration(name: String): Future[Option[KubernetesValidatingWebhookConfiguration]] = {
    val cli: WSRequest = client(s"/apis/admissionregistration.k8s.io/v1/validatingwebhookconfigurations/$name", false)
    cli
      .addHttpHeaders(
        "Accept" -> "application/json"
      )
      .get()
      .map { resp =>
        if (resp.status == 200) {
          KubernetesValidatingWebhookConfiguration(resp.json).some
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities(
            "admissionregistration.k8s.io/validatingwebhookconfigurations"
          )
          resp.ignore()
          None
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition(
            "admissionregistration.k8s.io/validatingwebhookconfigurations"
          )
          resp.ignore()
          None
        } else {
          resp.ignore()
          if (logger.isDebugEnabled) logger.debug(s"fetchValidatingWebhookConfiguration: bad status ${resp.status}")
          None
        }
      }
  }

  def patchValidatingWebhookConfiguration(
      name: String,
      body: JsValue
  ): Future[Option[KubernetesValidatingWebhookConfiguration]] = {
    val cli: WSRequest = client(s"/apis/admissionregistration.k8s.io/v1/validatingwebhookconfigurations/$name", false)
    val req            = cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/json-patch+json"
      )
    req
      .patch(body)
      .map { resp =>
        Try {
          if (resp.status == 200 || resp.status == 201) {
            KubernetesValidatingWebhookConfiguration(resp.json).some
          } else {
            resp.ignore()
            if (logger.isDebugEnabled) logger.debug(s"patchValidatingWebhookConfiguration: bad status ${resp.status}")
            None
          }
        } match {
          case Success(r) => r
          case Failure(e) =>
            resp.ignore()
            None
        }
      }
      .andThen { case Failure(_) =>
        req.ignore()
      }
  }

  def watchOtoResources(
      namespaces: Seq[String],
      resources: Seq[String],
      timeout: Int,
      stop: => Boolean,
      labelSelector: Option[String] = None
  ): Source[Seq[ByteString], ?] = {
    watchResources(namespaces, resources, "proxy.otoroshi.io/v1", timeout, stop, labelSelector)
    // Source.combine(
    //   watchResources(namespaces, resources, "proxy.otoroshi.io/v1", timeout, stop, labelSelector),
    //   watchResources(namespaces, resources, "proxy.otoroshi.io/v1alpha1", timeout, stop, labelSelector)
    // )(Concat(_))
  }

  def watchNetResources(
      namespaces: Seq[String],
      resources: Seq[String],
      timeout: Int,
      stop: => Boolean,
      labelSelector: Option[String] = None
  ): Source[Seq[ByteString], ?] = {
    watchResources(namespaces, resources, "networking.k8s.io/v1beta1", timeout, stop, labelSelector)
  }

  def watchKubeResources(
      namespaces: Seq[String],
      resources: Seq[String],
      timeout: Int,
      stop: => Boolean,
      labelSelector: Option[String] = None
  ): Source[Seq[ByteString], ?] = {
    watchResources(namespaces, resources, "v1", timeout, stop, labelSelector, "/api")
  }

  def watchResources(
      namespaces: Seq[String],
      resources: Seq[String],
      api: String,
      timeout: Int,
      stop: => Boolean,
      labelSelector: Option[String] = None,
      root: String = "/apis"
  ): Source[Seq[ByteString], ?] = {
    if (namespaces.contains("*")) {
      resources
        .map(r => watchResource("*", r, api, timeout, stop, labelSelector, root))
        .foldLeft(Source.empty[Seq[ByteString]])((s1, s2) => s1.merge(s2))
    } else {
      resources
        .flatMap(r => namespaces.map(n => watchResource(n, r, api, timeout, stop, labelSelector, root)))
        .foldLeft(Source.empty[Seq[ByteString]])((s1, s2) => s1.merge(s2))
    }
  }

  def watchResource(
      namespace: String,
      resource: String,
      api: String,
      timeout: Int,
      stop: => Boolean,
      labelSelector: Option[String] = None,
      root: String = "/apis"
  ): Source[Seq[ByteString], ?] = {

    import otoroshi.utils.http.Implicits.*

    val lastTime = new AtomicLong(0L)
    val last     = new AtomicReference[String]("0")
    Source
      .repeat(())
      .flatMapConcat { _ =>
        val now = System.currentTimeMillis()
        if ((lastTime.get() + 5000) > now) {
          if (logger.isDebugEnabled) logger.debug("call too close, waiting for 5 secs")
          Source.single(Source.empty).delay(5.seconds).flatMapConcat(v => v)
        } else {
          lastTime.set(now)
          if (logger.isDebugEnabled)
            logger.debug(s"watch on ${api} / ${namespace} / ${resource} for ${timeout} seconds ! ")
          val lblStart                              = labelSelector.map(s => s"?labelSelector=$s").getOrElse("")
          val cliStart: WSRequest                   = client(s"${root}/$api/namespaces/$namespace/$resource$lblStart")
          val f: Future[Source[Seq[ByteString], ?]] = cliStart
            .addHttpHeaders(
              "Accept" -> "application/json"
            )
            .withMethod("GET")
            .withRequestTimeout(timeout.seconds)
            .get()
            .flatMap { list =>
              if (list.status == 200) {
                val resourceVersionStart = (list.json \ "metadata" \ "resourceVersion").asOpt[String].getOrElse("0")
                last.set(resourceVersionStart)
                val lbl                  = labelSelector.map(s => s"&labelSelector=$s").getOrElse("")
                val cli: WSRequest       = client(
                  s"${root}/$api/namespaces/$namespace/$resource?watch=1&resourceVersion=${last.get()}&timeoutSeconds=$timeout$lbl"
                )
                cli
                  .addHttpHeaders(
                    "Accept" -> "application/json"
                  )
                  .withMethod("GET")
                  .withRequestTimeout(timeout.seconds)
                  .stream()
                  .map { resp =>
                    if (resp.status == 200) {
                      resp.bodyAsSource
                        .via(Framing.delimiter("\n".byteString, Int.MaxValue, true))
                        .map(_.utf8String)
                        .filterNot(_.trim.isEmpty)
                        .map { line =>
                          val json            = Json.parse(line)
                          val typ             = (json \ "type").asOpt[String]
                          val name            = (json \ "object" \ "metadata" \ "name").asOpt[String]
                          val ns              = (json \ "object" \ "metadata" \ "namespace").asOpt[String]
                          val resourceVersion = (json \ "object" \ "metadata" \ "resourceVersion").asOpt[String]
                          if (logger.isDebugEnabled)
                            logger.debug(
                              s"received event for ${api}/${namespace}/${resource} - $typ - $ns/$name($resourceVersion)"
                            )
                          resourceVersion.foreach(v => last.set(v))
                          ByteString(line)
                        }
                        .groupedWithin(1000, 2.seconds)
                    } else {
                      resp.ignore()
                      Source.empty
                    }
                  }
                  .recover { case e =>
                    logger.error(s"error while watching ${api}/${namespace}/${resource}", e)
                    Source.empty
                  }
              } else if (list.status == 404) {
                if (api.startsWith("proxy.otoroshi.io/")) {
                  KubernetesClientNotifications.registerMissionCustomResourceDefinition(s"$api/$resource")
                } else {
                  logger.error(s"resource ${resource} of api ${api} does not exists on namespace ${namespace}")
                }
                list.ignore()
                Source.empty.future
              } else if (list.status == 403) {
                KubernetesClientNotifications.registerForbiddenEntities(s"$api/$resource")
                list.ignore()
                Source.empty.future
              } else {
                list.ignore()
                logger.error(
                  s"error while trying to get ${resource} of api ${api} on namespace ${namespace}: ${list.status} - ${list.body}"
                )
                Source.empty.future
              }
            }
            .recover { case e =>
              logger.error(s"error while fetching latest version of ${api}/${namespace}/${resource}", e)
              Source.empty
            }
          Source.future(f).flatMapConcat(v => v)
        }
      }
      .filterNot(_.isEmpty)
      .takeWhile(_ => !stop)
  }

  def watchClusterResource(
      resource: String,
      api: String,
      timeout: Int,
      stop: => Boolean,
      root: String = "/apis"
  ): Source[Seq[ByteString], ?] = {

    import otoroshi.utils.http.Implicits.*

    val lastTime = new AtomicLong(0L)
    val last     = new AtomicReference[String]("0")
    Source
      .repeat(())
      .flatMapConcat { _ =>
        val now = System.currentTimeMillis()
        if ((lastTime.get() + 5000) > now) {
          if (logger.isDebugEnabled) logger.debug("call too close, waiting for 5 secs")
          Source.single(Source.empty).delay(5.seconds).flatMapConcat(v => v)
        } else {
          lastTime.set(now)
          if (logger.isDebugEnabled)
            logger.debug(s"watch on ${api} / ${resource} (cluster-scoped) for ${timeout} seconds ! ")
          val cliStart: WSRequest                   = client(s"${root}/$api/$resource")
          val f: Future[Source[Seq[ByteString], ?]] = cliStart
            .addHttpHeaders(
              "Accept" -> "application/json"
            )
            .withMethod("GET")
            .withRequestTimeout(timeout.seconds)
            .get()
            .flatMap { list =>
              if (list.status == 200) {
                val resourceVersionStart = (list.json \ "metadata" \ "resourceVersion").asOpt[String].getOrElse("0")
                last.set(resourceVersionStart)
                val cli: WSRequest       = client(
                  s"${root}/$api/$resource?watch=1&resourceVersion=${last.get()}&timeoutSeconds=$timeout"
                )
                cli
                  .addHttpHeaders(
                    "Accept" -> "application/json"
                  )
                  .withMethod("GET")
                  .withRequestTimeout(timeout.seconds)
                  .stream()
                  .map { resp =>
                    if (resp.status == 200) {
                      resp.bodyAsSource
                        .via(Framing.delimiter("\n".byteString, Int.MaxValue, true))
                        .map(_.utf8String)
                        .filterNot(_.trim.isEmpty)
                        .map { line =>
                          val json            = Json.parse(line)
                          val typ             = (json \ "type").asOpt[String]
                          val name            = (json \ "object" \ "metadata" \ "name").asOpt[String]
                          val resourceVersion = (json \ "object" \ "metadata" \ "resourceVersion").asOpt[String]
                          if (logger.isDebugEnabled)
                            logger.debug(
                              s"received event for ${api}/${resource} (cluster-scoped) - $typ - $name($resourceVersion)"
                            )
                          resourceVersion.foreach(v => last.set(v))
                          ByteString(line)
                        }
                        .groupedWithin(1000, 2.seconds)
                    } else {
                      resp.ignore()
                      Source.empty
                    }
                  }
                  .recover { case e =>
                    logger.error(s"error while watching ${api}/${resource} (cluster-scoped)", e)
                    Source.empty
                  }
              } else if (list.status == 404) {
                logger.error(s"resource ${resource} of api ${api} does not exist (cluster-scoped)")
                list.ignore()
                Source.empty.future
              } else if (list.status == 403) {
                KubernetesClientNotifications.registerForbiddenEntities(s"$api/$resource")
                list.ignore()
                Source.empty.future
              } else {
                list.ignore()
                logger.error(
                  s"error while trying to get ${resource} of api ${api} (cluster-scoped): ${list.status} - ${list.body}"
                )
                Source.empty.future
              }
            }
            .recover { case e =>
              logger.error(s"error while fetching latest version of ${api}/${resource} (cluster-scoped)", e)
              Source.empty
            }
          Source.future(f).flatMapConcat(v => v)
        }
      }
      .filterNot(_.isEmpty)
      .takeWhile(_ => !stop)
  }

  def watchGatewayApiResources(
      namespaces: Seq[String],
      timeout: Int,
      stop: => Boolean
  ): Source[Seq[ByteString], ?] = {
    val gatewayClassSource     = watchClusterResource("gatewayclasses", "gateway.networking.k8s.io/v1", timeout, stop)
    val v1NamespacedSource     = watchResources(
      namespaces,
      Seq("gateways", "httproutes", "grpcroutes"),
      "gateway.networking.k8s.io/v1",
      timeout,
      stop
    )
    val referenceGrantSource   = watchResources(
      namespaces,
      Seq("referencegrants"),
      "gateway.networking.k8s.io/v1beta1",
      timeout,
      stop
    )
    val backendTLSPolicySource = watchResources(
      namespaces,
      Seq("backendtlspolicies"),
      "gateway.networking.k8s.io/v1alpha3",
      timeout,
      stop
    )
    val pluginSource           = watchResources(
      namespaces,
      Seq("plugins"),
      "proxy.otoroshi.io/v1",
      timeout,
      stop
    )
    val endpointSliceSource    = watchResources(
      namespaces,
      Seq("endpointslices"),
      "discovery.k8s.io/v1",
      timeout,
      stop
    )
    val kubeSource             = watchKubeResources(
      namespaces,
      Seq("secrets", "services", "endpoints"),
      timeout,
      stop
    )
    gatewayClassSource
      .merge(v1NamespacedSource)
      .merge(referenceGrantSource)
      .merge(backendTLSPolicySource)
      .merge(pluginSource)
      .merge(endpointSliceSource)
      .merge(kubeSource)
  }

  // ─── Gateway API: Fetch methods ──────────────────────────────────────────

  def fetchGatewayClasses(): Future[Seq[KubernetesGatewayClass]] = {
    // GatewayClass is cluster-scoped, no namespace in the path
    val cli: WSRequest = client(s"/apis/gateway.networking.k8s.io/v1/gatewayclasses", false)
    cli
      .addHttpHeaders("Accept" -> "application/json")
      .get()
      .map { resp =>
        if (resp.status == 200) {
          (resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesGatewayClass(item)).toSeq
        } else if (resp.status == 403) {
          KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/gatewayclasses")
          resp.ignore()
          Seq.empty
        } else if (resp.status == 404) {
          KubernetesClientNotifications.registerMissionCustomResourceDefinition(
            "gateway.networking.k8s.io/gatewayclasses"
          )
          resp.ignore()
          Seq.empty
        } else {
          resp.ignore()
          logger.debug(s"bad http status while fetching gatewayclasses: ${resp.status}")
          Seq.empty
        }
      }
  }

  def fetchGateways(): Future[Seq[KubernetesGateway]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/gateway.networking.k8s.io/v1/gateways"
        else s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/gateways"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesGateway(item)).toSeq)
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/gateways")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition(
                "gateway.networking.k8s.io/gateways"
              )
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching gateways: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchHTTPRoutes(): Future[Seq[KubernetesHTTPRoute]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/gateway.networking.k8s.io/v1/httproutes"
        else s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/httproutes"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesHTTPRoute(item)).toSeq)
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/httproutes")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              KubernetesClientNotifications.registerMissionCustomResourceDefinition(
                "gateway.networking.k8s.io/httproutes"
              )
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching httproutes: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchGRPCRoutes(): Future[Seq[KubernetesGRPCRoute]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/gateway.networking.k8s.io/v1/grpcroutes"
        else s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/grpcroutes"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesGRPCRoute(item)).toSeq)
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/grpcroutes")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              // GRPCRoute CRDs may not be installed
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching grpcroutes: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchReferenceGrants(): Future[Seq[KubernetesReferenceGrant]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/gateway.networking.k8s.io/v1beta1/referencegrants"
        else s"/apis/gateway.networking.k8s.io/v1beta1/namespaces/$namespace/referencegrants"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels(
                (resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesReferenceGrant(item)).toSeq
              )
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/referencegrants")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              // ReferenceGrant CRDs may not be installed, that's fine for MVP
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching referencegrants: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchBackendTLSPolicies(): Future[Seq[KubernetesBackendTLSPolicy]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/gateway.networking.k8s.io/v1alpha3/backendtlspolicies"
        else s"/apis/gateway.networking.k8s.io/v1alpha3/namespaces/$namespace/backendtlspolicies"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels(
                (resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesBackendTLSPolicy(item)).toSeq
              )
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("gateway.networking.k8s.io/backendtlspolicies")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              // BackendTLSPolicy CRDs may not be installed
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching backendtlspolicies: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchPlugins(): Future[Seq[KubernetesPlugin]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/proxy.otoroshi.io/v1/plugins"
        else s"/apis/proxy.otoroshi.io/v1/namespaces/$namespace/plugins"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              filterLabels((resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesPlugin(item)).toSeq)
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("proxy.otoroshi.io/plugins")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              // Plugin CRDs may not be installed
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching plugins: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  def fetchEndpointSlices(): Future[Seq[KubernetesEndpointSlice]] = {
    asyncSequence(config.namespaces.map { namespace =>
      val path           =
        if (namespace == "*") s"/apis/discovery.k8s.io/v1/endpointslices"
        else s"/apis/discovery.k8s.io/v1/namespaces/$namespace/endpointslices"
      val cli: WSRequest = client(path)
      () =>
        cli
          .addHttpHeaders("Accept" -> "application/json")
          .get()
          .map { resp =>
            if (resp.status == 200) {
              (resp.json \ "items").as[JsArray].value.toSeq.map(item => KubernetesEndpointSlice(item)).toSeq
            } else if (resp.status == 403) {
              KubernetesClientNotifications.registerForbiddenEntities("discovery.k8s.io/endpointslices")
              resp.ignore()
              Seq.empty
            } else if (resp.status == 404) {
              resp.ignore()
              Seq.empty
            } else {
              resp.ignore()
              logger.debug(s"bad http status while fetching endpointslices: ${resp.status}")
              Seq.empty
            }
          }
    }).map(_.flatten)
  }

  // ─── Gateway API: Status update methods ──────────────────────────────────

  def updateGatewayClassStatus(name: String, status: JsObject): Future[Option[JsValue]] = {
    val cli: WSRequest = client(
      s"/apis/gateway.networking.k8s.io/v1/gatewayclasses/$name/status",
      false
    )
    cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/merge-patch+json"
      )
      .patch(Json.obj("status" -> status))
      .map { resp =>
        if (resp.status == 200 || resp.status == 201) Some(resp.json)
        else {
          resp.ignore()
          logger.debug(s"failed to update GatewayClass status for $name: ${resp.status}")
          None
        }
      }
  }

  def updateGatewayStatus(namespace: String, name: String, status: JsObject): Future[Option[JsValue]] = {
    val cli: WSRequest = client(
      s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/gateways/$name/status",
      false
    )
    cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/merge-patch+json"
      )
      .patch(Json.obj("status" -> status))
      .map { resp =>
        if (resp.status == 200 || resp.status == 201) Some(resp.json)
        else {
          resp.ignore()
          logger.debug(s"failed to update Gateway status for $namespace/$name: ${resp.status}")
          None
        }
      }
  }

  def updateHTTPRouteStatus(namespace: String, name: String, status: JsObject): Future[Option[JsValue]] = {
    val cli: WSRequest = client(
      s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/httproutes/$name/status",
      false
    )
    cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/merge-patch+json"
      )
      .patch(Json.obj("status" -> status))
      .map { resp =>
        if (resp.status == 200 || resp.status == 201) Some(resp.json)
        else {
          resp.ignore()
          logger.debug(s"failed to update HTTPRoute status for $namespace/$name: ${resp.status}")
          None
        }
      }
  }

  def updateGRPCRouteStatus(namespace: String, name: String, status: JsObject): Future[Option[JsValue]] = {
    val cli: WSRequest = client(
      s"/apis/gateway.networking.k8s.io/v1/namespaces/$namespace/grpcroutes/$name/status",
      false
    )
    cli
      .addHttpHeaders(
        "Accept"       -> "application/json",
        "Content-Type" -> "application/merge-patch+json"
      )
      .patch(Json.obj("status" -> status))
      .map { resp =>
        if (resp.status == 200 || resp.status == 201) Some(resp.json)
        else {
          resp.ignore()
          logger.debug(s"failed to update GRPCRoute status for $namespace/$name: ${resp.status}")
          None
        }
      }
  }
}
