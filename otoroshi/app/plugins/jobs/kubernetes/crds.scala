package otoroshi.plugins.jobs.kubernetes

import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import io.kubernetes.client.extended.leaderelection.resourcelock.EndpointsLock
import io.kubernetes.client.extended.leaderelection.{LeaderElectionConfig, LeaderElector}
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.util.ClientBuilder
import io.kubernetes.client.util.credentials.AccessTokenAuthentication
import org.joda.time.DateTime
import otoroshi.api.WriteAction
import otoroshi.auth.AuthModuleConfig
import otoroshi.cluster.ClusterMode
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.extensions.KubernetesHelper
import otoroshi.next.models.{NgDomainAndPath, NgRoute, NgRouteComposition, NgTarget, StoredNgBackend}
import otoroshi.next.plugins.api.NgPluginCategory
import otoroshi.plugins.jobs.kubernetes.IngressSupport.IntOrString
import otoroshi.plugins.jobs.kubernetes.KubernetesCRDsJob.SyncReport
import otoroshi.script.*
import otoroshi.security.IdGenerator
import otoroshi.ssl.pki.models.GenCsrQuery
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.tcp.TcpService
import otoroshi.utils.crypto.BCryptHelper
import otoroshi.utils.http.DN
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.{RegexPool, TypedMap}
import play.api.Logger
import play.api.libs.json.*

import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

// https://kubernetes.io/docs/concepts/extend-kubernetes/api-extension/custom-resources/
// https://github.com/containous/traefik-helm-chart/tree/master/traefik/crds
// https://github.com/containous/traefik/blob/v1.7.24/examples/k8s/traefik-deployment.yaml
// https://docs.traefik.io/v1.7/configuration/backends/kubernetes/
// https://github.com/helm/charts/blob/master/stable/traefik/values.yaml
// https://docs.traefik.io/v1.7/user-guide/kubernetes/#deploy-traefik-using-helm-chart
// https://kubernetes.io/fr/docs/concepts/services-networking/ingress/
// https://kubernetes.io/fr/docs/concepts/services-networking/service/
// https://kubernetes.io/docs/reference/generated/kubernetes-api/v1.17/#servicespec-v1-core
// https://kubernetes.io/fr/docs/concepts/services-networking/ingress/


class KubernetesOtoroshiCRDsControllerJob extends Job {

  private val logger           = Logger("otoroshi-plugins-kubernetes-crds-controller-job")
  private val shouldRun        = new AtomicBoolean(false)
  private val apiClientRef     = new AtomicReference[ApiClient]()
  private val threadPool       = Executors.newFixedThreadPool(1)
  private val stopCommand      = new AtomicBoolean(false)
  private val watchCommand     = new AtomicBoolean(false)
  private val lastWatchStopped = new AtomicBoolean(true)
  private val lastWatchSync    = new AtomicLong(0L)

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Integrations)

  override def uniqueId: JobId = JobId("io.otoroshi.plugins.jobs.kubernetes.KubernetesOtoroshiCRDsControllerJob")

  override def name: String = "Kubernetes Otoroshi CRDs Controller"

  override def defaultConfig: Option[JsObject] = KubernetesConfig.defaultConfig.some

  override def configFlow: Seq[String] = KubernetesConfig.configFlow

  override def configSchema: Option[JsObject] = KubernetesConfig.configSchema

  override def description: Option[String] =
    Some(
      s"""This plugin enables Otoroshi CRDs Controller
         |
         |```json
         |${Json.prettyPrint(defaultConfig.get)}
         |```
      """.stripMargin
    )

  override def jobVisibility: JobVisibility = JobVisibility.UserLand

  override def kind: JobKind = JobKind.ScheduledEvery

  override def starting: JobStarting = JobStarting.FromConfiguration

  override def instantiation(ctx: JobContext, env: Env): JobInstantiation = {
    Option(env)
      .flatMap(env => env.datastores.globalConfigDataStore.latestSafe.map(c => (env, c)))
      .map { case (env, c) =>
        //val cfg = c.scripts.jobConfig
        //  .select("KubernetesConfig")
        //  .asOpt[JsValue]
        //  .orElse(c.plugins.config.select("KubernetesConfig").asOpt[JsValue])
        //  .getOrElse(Json.obj())
        (env, KubernetesConfig.theConfig(ctx)(using env, env.otoroshiExecutionContext))
      }
      .map { case (env, cfg) =>
        env.clusterConfig.mode match {
          case ClusterMode.Off if !cfg.kubeLeader => JobInstantiation.OneInstancePerOtoroshiCluster
          case ClusterMode.Off if cfg.kubeLeader  => JobInstantiation.OneInstancePerOtoroshiInstance
          case _ if cfg.kubeLeader                => JobInstantiation.OneInstancePerOtoroshiLeaderInstance
          case _                                  => JobInstantiation.OneInstancePerOtoroshiCluster
        }
      }
      .getOrElse(JobInstantiation.OneInstancePerOtoroshiCluster)
  }

  override def initialDelay(ctx: JobContext, env: Env): Option[FiniteDuration] = 5.seconds.some

  override def interval(ctx: JobContext, env: Env): Option[FiniteDuration] =
    KubernetesConfig.theConfig(ctx)(using env, env.otoroshiExecutionContext).syncIntervalSeconds.seconds.some

  override def predicate(ctx: JobContext, env: Env): Option[Boolean] = {
    Try(KubernetesConfig.theConfig(ctx)(using env, env.otoroshiExecutionContext)) match {
      case Failure(e) =>
        e.printStackTrace()
        Some(false)
      case Success(_) => None
    }
  }

  override def jobStart(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    logger.info("start")
    stopCommand.set(false)
    lastWatchStopped.set(true)
    watchCommand.set(false)
    val config = KubernetesConfig.theConfig(ctx)
    if (config.kubeLeader) {
      val apiClient     = new ClientBuilder()
        .setVerifyingSsl(!config.trust)
        .setAuthentication(new AccessTokenAuthentication(config.token.get))
        .setBasePath(config.endpoint)
        .setCertificateAuthority(config.caCert.map(c => c.getBytes).orNull)
        .build()
      apiClientRef.set(apiClient)
      val leaderElector = new LeaderElector(
        new LeaderElectionConfig(
          new EndpointsLock(
            "kube-system",
            "leader-election",
            "otoroshi-crds-controller",
            apiClient
          ),
          java.time.Duration.ofMillis(10000),
          java.time.Duration.ofMillis(8000),
          java.time.Duration.ofMillis(5000)
        )
      )
      threadPool.submit(new Runnable {
        override def run(): Unit = {
          leaderElector.run(
            () => shouldRun.set(true),
            () => shouldRun.set(false)
          )
        }
      })
    }

    handleWatch(config, ctx)
    ().future
  }

  def getNamespaces(client: KubernetesClient, conf: KubernetesConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Seq[String]] = client.fetchSyncedNamespaces()

  def handleWatch(config: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Unit = {
    if (config.watch && !watchCommand.get() && lastWatchStopped.get()) {
      logger.info("starting namespaces watch ...")
      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      watchCommand.set(true)
      lastWatchStopped.set(false)
      env.otoroshiScheduler.scheduleOnce(5.minutes) {
        logger.info("trigger stop namespaces watch after 5 min.")
        watchCommand.set(false)
        lastWatchStopped.set(true)
      }
      val conf         = KubernetesConfig.theConfig(ctx)
      val client       = new KubernetesClient(conf, env)
      val source       = Source
        .future(getNamespaces(client, conf))
        .flatMapConcat { nses =>
          client
            .watchOtoResources(
              nses,
              (
                env.allResources.resources.map(_.pluralName) ++ env.adminExtensions.resources().map(_.pluralName)
              ).distinct.filter(conf.crdsKinds.readsKind),
              conf.watchTimeoutSeconds,
              !watchCommand.get()
            )
            .merge(
              client.watchKubeResources(
                nses,
                Seq("secrets", "services", "pods", "endpoints"),
                conf.watchTimeoutSeconds,
                !watchCommand.get()
              )
            )
        }
      source
        .takeWhile(_ => !watchCommand.get())
        .filterNot(_.isEmpty)
        .alsoTo(Sink.onComplete { case _ =>
          lastWatchStopped.set(true)
        })
        .runWith(Sink.foreach { group =>
          val now = System.currentTimeMillis()
          if ((lastWatchSync.get() + (conf.watchGracePeriodSeconds * 1000L)) < now) { // 10 sec
            if (logger.isDebugEnabled) logger.debug(s"sync triggered by a group of ${group.size} events")

            if (conf.crds)
              KubernetesCRDsJob.syncCRDs(conf, ctx.attrs, !stopCommand.get())

            ()
          }
        })
    } else if (!config.watch) {
      logger.info("stopping namespaces watch")
      watchCommand.set(false)
    } else {
      logger.info(s"watching already ...")
    }
  }

  override def jobStop(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    // Option(apiClientRef.get()).foreach(_.) // nothing to stop stuff here ...
    logger.info("stopping kubernetes controller job")
    stopCommand.set(true)
    watchCommand.set(false)
    lastWatchStopped.set(true)
    threadPool.shutdown()
    shouldRun.set(false)
    ().future
  }

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    logger.info("run")
    val conf = KubernetesConfig.theConfig(ctx)
    if (conf.crds) {
      if (conf.kubeLeader) {
        if (shouldRun.get()) {
          handleWatch(conf, ctx)
          KubernetesCRDsJob.patchCoreDnsConfig(conf, ctx)
          KubernetesCRDsJob.patchKubeDnsConfig(conf, ctx)
          KubernetesCRDsJob.patchOpenshiftDnsOperatorConfig(conf, ctx)
          KubernetesCRDsJob.patchValidatingAdmissionWebhook(conf, ctx)
          KubernetesCRDsJob.patchMutatingAdmissionWebhook(conf, ctx)
          KubernetesCRDsJob.createWebhookCerts(conf, ctx)
          KubernetesCRDsJob.createMeshCerts(conf, ctx)
          KubernetesCRDsJob
            .syncCRDs(conf, ctx.attrs, !stopCommand.get())
            .flatMap(_ => ().future)
        } else {
          ().future
        }
      } else {
        handleWatch(conf, ctx)
        KubernetesCRDsJob.patchCoreDnsConfig(conf, ctx)
        KubernetesCRDsJob.patchKubeDnsConfig(conf, ctx)
        KubernetesCRDsJob.patchOpenshiftDnsOperatorConfig(conf, ctx)
        KubernetesCRDsJob.patchValidatingAdmissionWebhook(conf, ctx)
        KubernetesCRDsJob.patchMutatingAdmissionWebhook(conf, ctx)
        KubernetesCRDsJob.createWebhookCerts(conf, ctx)
        KubernetesCRDsJob.createMeshCerts(conf, ctx)
        KubernetesCRDsJob
          .syncCRDs(conf, ctx.attrs, !stopCommand.get())
          .flatMap(_ => ().future)
      }
    } else {
      ().future
    }
  }
}

/*
class ClientSupportTest extends Job {

  def uniqueId: JobId = JobId("ClientSupportTest")
  override def visibility: JobVisibility            = JobVisibility.UserLand
  override def kind: JobKind                        = JobKind.ScheduledOnce
  override def starting: JobStarting                = JobStarting.Automatically
  override def instantiation: JobInstantiation      = JobInstantiation.OneInstancePerOtoroshiInstance
  override def initialDelay: Option[FiniteDuration] = Some(FiniteDuration(5000, TimeUnit.MILLISECONDS))

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    println("running ClientSupportTest")
    Try {
      val cliSupport = new ClientSupport(new KubernetesClient(KubernetesConfig.theConfig(Json.obj(
        "endpoint" -> "http://localhost:8080"
      )), env), Logger("test"))
      val resource = Json.parse(
        """{
          |  "apiVersion": "proxy.otoroshi.io/v1",
          |  "kind": "ApiKey",
          |  "metadata": {
          |    "name": "apikey-test",
          |    "namespace": "foo",
          |    "uid":"000000"
          |  },
          |  "spec": {
          |    "exportSecret": true,
          |    "secretName": "apikey-secret",
          |    "rotation": {
          |      "enabled": true,
          |      "rotationEvery": 2,
          |      "gracePeriod": 1
          |    }
          |  }
          |}""".stripMargin)

      def fake(a: String, b: String, apk: ApiKey): Unit = {
        println(s"$a:$b:$apk")
      }

      val res = cliSupport.customizeApiKey(resource.select("spec").as[JsValue], KubernetesOtoroshiResource(resource), Seq.empty, Seq.empty, fake)
      println(Json.prettyPrint(res))
    } match {
      case Failure(e) => e.printStackTrace()
      case Success(_) => ()
    }
    ().future
  }
}*/

object ClientSupport {
  // the client secret of an apikey whose kubernetes secret does not exist: such an apikey is not synced
  val missingApikeySecret = "secret-not-found"
}

class ClientSupport(val client: KubernetesClient, logger: Logger)(using ec: ExecutionContext, env: Env) {

  private[kubernetes] def customizeIdAndName(spec: JsValue, res: KubernetesOtoroshiResource): JsValue = {
    spec
      .applyOn(s =>
        (s \ "name").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("name" -> res.name)
          case Some(_) => s
        }
      )
      .applyOn(s =>
        (s \ "description").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("description" -> "--")
          case Some(_) => s
        }
      )
      .applyOn(s =>
        (s \ "desc").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("desc" -> "--")
          case Some(_) => s
        }
      )
      .applyOn(s =>
        s.as[JsObject] ++ Json.obj(
          "metadata" -> ((s \ "metadata").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
            "otoroshi-provider"    -> "kubernetes-crds",
            "kubernetes-name"      -> res.name,
            "kubernetes-namespace" -> res.namespace,
            "kubernetes-path"      -> res.path,
            "kubernetes-uid"       -> res.uid
          ))
        )
      )
      .applyOn(s =>
        res.metaId match {
          case None     =>
            s.as[JsObject] ++ Json.obj("id" -> s"kubernetes-crd-import-${res.namespace}-${res.name}".slugifyWithSlash)
          case Some(id) => s.as[JsObject] ++ Json.obj("id" -> id)
        }
      )
  }

  private[kubernetes] def findEntityByIdAndPath[T](
      entities: Seq[T],
      name: String,
      res: KubernetesOtoroshiResource,
      metaExtr: T => Map[String, String],
      idExtr: T => String
  ): Option[T] = {
    // an entity the resource cannot use is not read either: the resource is refused when it is saved
    val existingById     =
      entities.find(s => res.metaId.contains(idExtr(s)) && KubernetesIds.canUse(client.config, metaExtr(s), res))
    val existingKubePath = entities
      .filter(e => metaExtr(e).get("otoroshi-provider").contains("kubernetes-crds"))
      .find(e => metaExtr(e).get("kubernetes-path").contains(res.path))
    (existingById, existingKubePath) match {
      case (None, _)                                        => existingKubePath
      case (Some(_), None)                                  => existingById
      case (Some(s1), Some(s2)) if idExtr(s1) == idExtr(s2) => existingById
      case (Some(s1), Some(s2)) if idExtr(s1) != idExtr(s2) =>
        logger.warn(
          s"trying to reconcile 2 different entities of type $name with same id/path. entity with native id always win as fallback !"
        )
        existingById
      case other => throw new IllegalStateException(s"unreachable case: $other")
    }
  }

  private[kubernetes] def getDefaultTemplate(templateName: String, source: JsValue): JsObject = {
    templateName match {
      //[REMOVE SERVICEDESC] case "service-descriptor" => env.datastores.serviceDescriptorDataStore.template(env).json.asObject
      case "service-group"      => env.datastores.serviceGroupDataStore.template(env).json.asObject
      case "apikey"             => env.datastores.apiKeyDataStore.template(env).json.asObject
      case "certificate"        => env.datastores.certificatesDataStore.syncTemplate(env).json.asObject
      case "auth-module"        =>
        env.datastores.authConfigsDataStore.template(source.select("type").asOpt[String], env).json.asObject
      case "tcp-service"        => env.datastores.tcpServiceDataStore.template(env).json.asObject
      case "script"             => env.datastores.scriptDataStore.template(env).json.asObject
      case "wasm-plugin"        => env.datastores.wasmPluginsDataStore.template(env).json.asObject
      case "draft"              => env.datastores.draftsDataStore.template(env).json.asObject
      case "team"               =>
        env.datastores.teamDataStore
          .template(
            source.select("_loc").select("tenant").asOpt[String].map(TenantId.apply).getOrElse(TenantId.default)
          )
          .json
          .asObject
      case "organization"       => env.datastores.tenantDataStore.template(env).json.asObject
      case "admin"              => env.datastores.simpleAdminDataStore.template(env).json.asObject
      case "user-rights-policy" => env.datastores.userRightsPolicyDataStore.template(env).json.asObject
      case "data-exporter"      =>
        env.datastores.dataExporterConfigDataStore.template(source.select("type").asOpt[String]).json.asObject
      case "jwt-verifier"       => env.datastores.globalJwtVerifierDataStore.template(env).json.asObject
      case _                    => Json.obj()
    }
  }

  private[kubernetes] def findAndMerge[T](
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      templateName: String,
      maybe: Option[T],
      entities: Seq[T],
      metaExtr: T => Map[String, String],
      idExtr: T => String,
      toJson: T => JsValue,
      enabledExtr: Option[T => Boolean] = None
  ): JsObject = {
    val opt                = maybe.orElse(findEntityByIdAndPath[T](entities, templateName, res, metaExtr, idExtr))
    val useDefaultTemplate = (client.config.templates \ templateName).asOpt[String].contains("default")
    val template           =
      if (useDefaultTemplate) getDefaultTemplate(templateName, _spec)
      else (client.config.templates \ templateName).asOpt[JsObject].getOrElse(Json.obj())

    val spec = if (client.config.crdsOverride) {
      template.deepMerge(_spec.as[JsObject])
    } else {
      template.deepMerge(
        opt.map(v => toJson(v).as[JsObject].deepMerge(_spec.as[JsObject])).getOrElse(_spec).as[JsObject]
      )
    }
    spec.applyOnIf(enabledExtr.isDefined) { s =>
      opt match {
        case None         => s.as[JsObject] - "enabled" ++ Json.obj("enabled" -> true)
        case Some(entity) => s.as[JsObject] - "enabled" ++ Json.obj("enabled" -> enabledExtr.get(entity))
      }
    }
  }

  //[REMOVE SERVICEDESC] private[kubernetes] def customizeServiceDescriptor(
  //[REMOVE SERVICEDESC]     _spec: JsValue,
  //[REMOVE SERVICEDESC]     res: KubernetesOtoroshiResource,
  //[REMOVE SERVICEDESC]     services: Seq[KubernetesService],
  //[REMOVE SERVICEDESC]     endpoints: Seq[KubernetesEndpoint],
  //[REMOVE SERVICEDESC]     otoServices: Seq[ServiceDescriptor],
  //[REMOVE SERVICEDESC]     conf: KubernetesConfig
  //[REMOVE SERVICEDESC] ): JsValue = {
  //[REMOVE SERVICEDESC]   val spec             = findAndMerge[ServiceDescriptor](
  //[REMOVE SERVICEDESC]     _spec,
  //[REMOVE SERVICEDESC]     res,
  //[REMOVE SERVICEDESC]     "service-descriptor",
  //[REMOVE SERVICEDESC]     None,
  //[REMOVE SERVICEDESC]     otoServices,
  //[REMOVE SERVICEDESC]     _.metadata,
  //[REMOVE SERVICEDESC]     _.id,
  //[REMOVE SERVICEDESC]     _.toJson,
  //[REMOVE SERVICEDESC]     Some(_.enabled)
  //[REMOVE SERVICEDESC]   )
  //[REMOVE SERVICEDESC]   val globalName       = res.annotations.getOrElse("global-name/otoroshi.io", res.name)
  //[REMOVE SERVICEDESC]   val coreDnsDomainEnv = conf.coreDnsEnv.map(e => s"$e.").getOrElse("")
  //[REMOVE SERVICEDESC]   val additionalHosts  = Json.arr(
  //[REMOVE SERVICEDESC]     s"${globalName}.global.${coreDnsDomainEnv}${conf.meshDomain}",
  //[REMOVE SERVICEDESC]     s"${res.name}.${res.namespace}.${coreDnsDomainEnv}${conf.meshDomain}",
  //[REMOVE SERVICEDESC]     s"${res.name}.${res.namespace}.svc.${coreDnsDomainEnv}${conf.meshDomain}",
  //[REMOVE SERVICEDESC]     s"${res.name}.${res.namespace}.svc.${conf.clusterDomain}"
  //[REMOVE SERVICEDESC]   )
//[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC]   def handleTargetFrom(obj: JsObject, serviceDesc: JsValue): JsValue = {
  //[REMOVE SERVICEDESC]     val serviceName           = (obj \ "serviceName").asOpt[String]
  //[REMOVE SERVICEDESC]     val servicePort           = (obj \ "servicePort").asOpt[JsValue]
  //[REMOVE SERVICEDESC]     val finalTargets: JsArray = (serviceName, servicePort) match {
  //[REMOVE SERVICEDESC]       case (Some(sn), Some(sp)) => {
  //[REMOVE SERVICEDESC]         val path     = if (sn.contains("/")) sn else s"${res.namespace}/$sn"
  //[REMOVE SERVICEDESC]         val service  = services.find(s => s.path == path)
  //[REMOVE SERVICEDESC]         val endpoint = endpoints.find(s => s.path == path)
  //[REMOVE SERVICEDESC]         (service, endpoint) match {
  //[REMOVE SERVICEDESC]           case (Some(s), p) => {
  //[REMOVE SERVICEDESC]             val port    = IntOrString(sp.asOpt[Int], sp.asOpt[String])
  //[REMOVE SERVICEDESC]             val targets = KubernetesIngressToDescriptor.serviceToTargetsSync(s, p, port, obj, client, logger)
  //[REMOVE SERVICEDESC]             JsArray(targets.map(_.toJson))
  //[REMOVE SERVICEDESC]           }
  //[REMOVE SERVICEDESC]           case _            => Json.arr()
  //[REMOVE SERVICEDESC]         }
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]       case _                    => Json.arr()
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     serviceDesc.as[JsObject] ++ Json.obj("targets" -> finalTargets)
  //[REMOVE SERVICEDESC]   }
//[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC]   customizeIdAndName(spec, res)
  //[REMOVE SERVICEDESC]     .applyOn { s =>
  //[REMOVE SERVICEDESC]       (s \ "env").asOpt[String] match {
  //[REMOVE SERVICEDESC]         case Some(_) => s
  //[REMOVE SERVICEDESC]         case None    => s.as[JsObject] ++ Json.obj("env" -> "prod")
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .applyOn { s =>
  //[REMOVE SERVICEDESC]       (s \ "domain").asOpt[String] match {
  //[REMOVE SERVICEDESC]         case Some(_) => s
  //[REMOVE SERVICEDESC]         case None    => s.as[JsObject] ++ Json.obj("domain" -> env.domain)
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .applyOn { s =>
  //[REMOVE SERVICEDESC]       (s \ "subdomain").asOpt[String] match {
  //[REMOVE SERVICEDESC]         case Some(_) => s
  //[REMOVE SERVICEDESC]         case None    => s.as[JsObject] ++ Json.obj("subdomain" -> (s \ "id").as[String])
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .applyOn(s =>
  //[REMOVE SERVICEDESC]       s.select("secComTtl").asOpt[JsValue] match {
  //[REMOVE SERVICEDESC]         case Some(JsString(duration)) =>
  //[REMOVE SERVICEDESC]           Try(Duration.apply(duration).toMillis).map(d => s.asObject ++ Json.obj("secComTtl" -> d)).getOrElse(s)
  //[REMOVE SERVICEDESC]         case Some(JsNumber(_))        => s
  //[REMOVE SERVICEDESC]         case _                        => s
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     )
  //[REMOVE SERVICEDESC]     .applyOn { serviceDesc =>
  //[REMOVE SERVICEDESC]       (serviceDesc \ "targets").asOpt[JsValue] match {
  //[REMOVE SERVICEDESC]         case Some(JsArray(targets))  => {
  //[REMOVE SERVICEDESC]           serviceDesc.as[JsObject] ++ Json.obj(
  //[REMOVE SERVICEDESC]             "targets" -> JsArray(
  //[REMOVE SERVICEDESC]               targets.map(item =>
  //[REMOVE SERVICEDESC]                 item.applyOn(target =>
  //[REMOVE SERVICEDESC]                   ((target \ "url").asOpt[String] match {
  //[REMOVE SERVICEDESC]                     case None     => target
  //[REMOVE SERVICEDESC]                     case Some(tv) =>
  //[REMOVE SERVICEDESC]                       val uri = Uri(tv)
  //[REMOVE SERVICEDESC]                       target.as[JsObject] ++ Json.obj(
  //[REMOVE SERVICEDESC]                         "host"   -> (uri.authority.host.toString() + ":" + uri.effectivePort),
  //[REMOVE SERVICEDESC]                         "scheme" -> uri.scheme
  //[REMOVE SERVICEDESC]                       )
  //[REMOVE SERVICEDESC]                   })
  //[REMOVE SERVICEDESC]                 )
  //[REMOVE SERVICEDESC]               )
  //[REMOVE SERVICEDESC]             )
  //[REMOVE SERVICEDESC]           )
  //[REMOVE SERVICEDESC]         }
  //[REMOVE SERVICEDESC]         case Some(obj @ JsObject(_)) => handleTargetFrom(obj, serviceDesc)
  //[REMOVE SERVICEDESC]         case _                       => serviceDesc.as[JsObject] ++ Json.obj("targets" -> Json.arr())
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .applyOn(serviceDesc =>
  //[REMOVE SERVICEDESC]       (serviceDesc \ "targetsFrom").asOpt[JsObject] match {
  //[REMOVE SERVICEDESC]         case None      => serviceDesc
  //[REMOVE SERVICEDESC]         case Some(obj) => handleTargetFrom(obj, serviceDesc)
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     )
  //[REMOVE SERVICEDESC]     // .applyOn(s =>
  //[REMOVE SERVICEDESC]     //   (s \ "group").asOpt[String] match {
  //[REMOVE SERVICEDESC]     //     case None    => s
  //[REMOVE SERVICEDESC]     //     case Some(v) => s.as[JsObject] - "group" ++ Json.obj("groups" -> Json.arr(v))
  //[REMOVE SERVICEDESC]     //   }
  //[REMOVE SERVICEDESC]     // )
  //[REMOVE SERVICEDESC]     // .applyOn(s =>
  //[REMOVE SERVICEDESC]     //   (s \ "groups").asOpt[String] match {
  //[REMOVE SERVICEDESC]     //     case None    => s.as[JsObject] ++ Json.obj("groups" -> Json.arr("default"))
  //[REMOVE SERVICEDESC]     //     case Some(_) => s
  //[REMOVE SERVICEDESC]     //   }
  //[REMOVE SERVICEDESC]     // )
  //[REMOVE SERVICEDESC]     .applyOn { s =>
  //[REMOVE SERVICEDESC]       val enabledAdditionalHosts = (s \ "enabledAdditionalHosts").asOpt[Boolean].getOrElse(true)
  //[REMOVE SERVICEDESC]       (s \ "hosts").asOpt[JsArray] match {
  //[REMOVE SERVICEDESC]         case None if enabledAdditionalHosts      =>
  //[REMOVE SERVICEDESC]           s.as[JsObject] ++ Json.obj("hosts" -> JsArray(additionalHosts.value.distinct))
  //[REMOVE SERVICEDESC]         case Some(arr) if enabledAdditionalHosts =>
  //[REMOVE SERVICEDESC]           s.as[JsObject] ++ Json.obj("hosts" -> JsArray((arr ++ additionalHosts).value.distinct))
  //[REMOVE SERVICEDESC]         case _                                   => s.as[JsObject]
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]   // .applyOn(s => s.as[JsObject] ++ Json.obj("useAkkaHttpClient" -> true))
  //[REMOVE SERVICEDESC] }

  def customizeApiKey(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      secrets: Seq[KubernetesSecret],
      apikeys: Seq[ApiKey],
      registerApkToExport: Function3[String, String, ApiKey, Unit]
  ): JsValue = {
    val dkToken                  = (_spec \ "daikokuToken").asOpt[String]
    val dkApkOpt: Option[ApiKey] =
      dkToken.flatMap(t => apikeys.find(_.metadata.get("daikoku_integration_token") == t.some))
    val spec                     =
      findAndMerge[ApiKey](_spec, res, "apikey", dkApkOpt, apikeys, _.metadata, _.clientId, _.toJson, Some(_.enabled))
    spec
      .applyOn(s =>
        (s \ "clientName").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("clientName" -> res.name)
          case Some(_) => s
        }
      )
      // .applyOn(s =>
      //   (s \ "group").asOpt[String] match {
      //     case None    => s
      //     case Some(v) => s.as[JsObject] - "group" ++ Json.obj("authorizedEntities" -> Json.arr("group_" + v))
      //   }
      // )
      // .applyOn(s =>
      //   (s \ "authorizedEntities").asOpt[String] match {
      //     case None    => s.as[JsObject] ++ Json.obj("authorizedEntities" -> Json.arr("group_default"))
      //     case Some(v) => s
      //   }
      // )
      .applyOn { s =>
        dkApkOpt match {
          case None      => s
          case Some(apk) =>
            s.as[JsObject] ++ Json.obj("authorizedEntities" -> JsArray(apk.authorizedEntities.map(_.json)))
        }
      }
      .applyOn { s =>
        val shouldExport = (s \ "exportSecret").asOpt[Boolean].getOrElse(false)
        (s \ "secretName").asOpt[String] match {
          case None    => {
            s.applyOn(js =>
              (s \ "clientId").asOpt[String] match {
                case None    => s.as[JsObject] ++ Json.obj("clientId" -> IdGenerator.token(64))
                case Some(v) => s
              }
            ).applyOn(js =>
              (s \ "clientSecret").asOpt[String] match {
                case None    => s.as[JsObject] ++ Json.obj("clientSecret" -> IdGenerator.token(128))
                case Some(v) => s
              }
            )
          }
          case Some(v) => {
            val parts                     = v.split("/", -1).toList.map(_.trim)
            val name                      = if (parts.size == 2) parts.last else v
            val namespace                 = if (parts.size == 2) parts.head else res.namespace
            val path                      = s"$namespace/$name"
            // a secret of another namespace has to accept the one of the resource, to be read and to be written
            val usable                    = parts.size <= 2 && parts.forall(KubernetesSecret.isValidName) && (
              namespace == res.namespace || secrets.exists(s => s.path == path && s.isUsableFrom(res.namespace))
            )
            if (!usable) {
              logger.error(
                s"the apikey ${res.path} cannot use the secret '$v': a secret of another namespace must exist, be of type 'otoroshi.io/apikey-secret', and have '${res.namespace}' in its '${KubernetesSecret.allowedNamespacesKey}' annotation"
              )
            }
            val apiKeyOpt: Option[ApiKey] = apikeys
              .filter(_.metadata.get("otoroshi-provider").contains("kubernetes-crds"))
              // synced before its kubernetes secret was there, by a previous version
              .filterNot(_.clientSecret == ClientSupport.missingApikeySecret)
              .find(_.metadata.get("kubernetes-path").contains(res.path))
            val fromSecret                = for {
              secret       <- secrets.find(_.path == path) if usable
              clientId     <- (secret.raw \ "data" \ "clientId").asOpt[String].map(_.fromBase64)
              clientSecret <- (secret.raw \ "data" \ "clientSecret").asOpt[String].map(_.fromBase64)
            } yield (clientId, clientSecret)
            val (clientId, clientSecret)  = apiKeyOpt
              .map(apikey => (apikey.clientId, apikey.clientSecret))
              .orElse(fromSecret)
              .getOrElse(
                (
                  IdGenerator.token(64),
                  if (shouldExport && usable) IdGenerator.token(128) else ClientSupport.missingApikeySecret
                )
              )
            if (shouldExport && usable) {
              registerApkToExport(
                namespace,
                name,
                ApiKey(
                  clientId,
                  clientSecret,
                  clientName = name,
                  authorizedEntities = Seq.empty
                )
              )
            }
            s.as[JsObject] ++ Json.obj(
              "clientId"     -> clientId,
              "clientSecret" -> clientSecret
            )
          }
        }
      }
      .applyOn(s =>
        s.select("validUntil").asOpt[JsValue] match {
          case Some(JsString(date)) =>
            Try(DateTime.parse(date)).map(d => s ++ Json.obj("validUntil" -> d.toDate.getTime)).getOrElse(s)
          case Some(JsNumber(_))    => s
          case _                    => s
        }
      )
      .applyOn(s =>
        s.as[JsObject] ++ Json.obj(
          "metadata" -> ((s \ "metadata").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
            "otoroshi-provider"    -> "kubernetes-crds",
            "kubernetes-name"      -> res.name,
            "kubernetes-namespace" -> res.namespace,
            "kubernetes-path"      -> res.path,
            "kubernetes-uid"       -> res.uid
          ))
        )
      )
  }

  // the certificate already made for this resource: the one of another resource has its own private key
  private[kubernetes] def foundACertWithSameIdAndCsr(
      res: KubernetesOtoroshiResource,
      csrJson: JsValue,
      caOpt: Option[Cert],
      certs: Seq[Cert]
  ): Option[Cert] = {
    certs
      //.find(c => c.id == id)
      .filter(_.entityMetadata.get("otoroshi-provider").contains("kubernetes-crds"))
      .filter(_.entityMetadata.get(KubernetesIds.pathKey).contains(res.path))
      .filter(_.entityMetadata.get("csr").contains(csrJson.stringify))
      .filter(c => caOpt.map(_.id) == c.caRef)
      .headOption
  }

  private[kubernetes] def customizeCert(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      certs: Seq[Cert],
      registerCertToExport: Function3[String, String, Cert, Unit]
  ): JsValue = {
    val spec = findAndMerge[Cert](_spec, res, "certificate", None, certs, _.entityMetadata, _.id, _.toJson)
    val id   = s"kubernetes-crd-import-${res.namespace}-${res.name}".slugifyWithSlash
    spec
      .applyOn(s =>
        (s \ "name").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("name" -> res.name)
          case Some(_) => s
        }
      )
      .applyOn(s =>
        (s \ "description").asOpt[String] match {
          case None    => s.as[JsObject] ++ Json.obj("description" -> "--")
          case Some(_) => s
        }
      )
      .applyOn(s =>
        s.select("from").asOpt[JsValue] match {
          case Some(JsString(date)) =>
            Try(DateTime.parse(date)).map(d => s ++ Json.obj("from" -> d.toDate.getTime)).getOrElse(s)
          case Some(JsNumber(_))    => s
          case _                    => s
        }
      )
      .applyOn(s =>
        s.select("to").asOpt[JsValue] match {
          case Some(JsString(date)) =>
            Try(DateTime.parse(date)).map(d => s ++ Json.obj("to" -> d.toDate.getTime)).getOrElse(s)
          case Some(JsNumber(_))    => s
          case _                    => s
        }
      )
      .applyOn(s =>
        s.as[JsObject] ++ Json.obj(
          "metadata" -> ((s \ "metadata").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
            "otoroshi-provider"    -> "kubernetes-crds",
            "kubernetes-name"      -> res.name,
            "kubernetes-namespace" -> res.namespace,
            "kubernetes-path"      -> res.path,
            "kubernetes-uid"       -> res.uid
          ))
        )
      )
      .applyOn(s =>
        res.metaId match {
          case None      => s.as[JsObject] ++ Json.obj("id" -> id)
          case Some(_id) => s.as[JsObject] ++ Json.obj("id" -> _id)
        }
      )
      .applyOn { s =>
        val secretName   = (s \ "secretName").asOpt[String].getOrElse(res.name + "-secret")
        val validName    = KubernetesSecret.isValidName(secretName)
        val shouldExport = (s \ "exportSecret").asOpt[Boolean].getOrElse(false) && validName
        if (!validName) {
          logger.error(s"the certificate ${res.path} is not exported: '$secretName' is not the name of a secret")
        }
        (s \ "csr").asOpt[JsValue] match {
          case None          => s
          case Some(csrJson) => {
            val caOpt     = (csrJson \ "issuer").asOpt[String] match {
              case None     => None
              case Some(dn) =>
                DynamicSSLEngineProvider.certificates.find { case (_, cert) =>
                  cert.id == dn || cert.certificate.exists(c => DN(c.getSubjectX500Principal.getName).isEqualsTo(DN(dn)))
                }
            }
            val maybeCert = foundACertWithSameIdAndCsr(res, csrJson, caOpt.map(_._2), certs)
            if (maybeCert.isDefined) {
              val c = maybeCert.get
              if (shouldExport) registerCertToExport(res.namespace, secretName, c)
              s.as[JsObject] ++ Json.obj(
                "caRef"      -> caOpt.map(_._2.id).map(JsString.apply).getOrElse(JsNull).as[JsValue],
                "domain"     -> c.domain,
                "chain"      -> c.chain,
                "privateKey" -> c.privateKey,
                "metadata"   -> ((s \ "metadata").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
                  "csr" -> csrJson.stringify
                ))
              )
            } else {
              GenCsrQuery.fromJson(
                csrJson.applyOn(s =>
                  s.select("duration").asOpt[JsValue] match {
                    case Some(JsString(duration)) =>
                      Try(Duration.apply(duration).toMillis)
                        .map(d => s.asObject ++ Json.obj("duration" -> d))
                        .getOrElse(s)
                    case Some(JsNumber(_))        => s
                    case _                        => s
                  }
                )
              ) match {
                case Left(_)    => s
                case Right(csr) => {
                  (caOpt match {
                    case None     => Await.result(env.pki.genSelfSignedCert(csr), 1.second) // AWAIT: valid
                    case Some(ca) =>
                      // AWAIT: valid
                      Await.result(
                        env.pki
                          .genCert(csr, ca._2.certificate.get, ca._2.certificates.tail, ca._2.cryptoKeyPair.getPrivate),
                        1.second
                      )
                  }) match {
                    case Left(_)     => s
                    case Right(cert) =>
                      val c = cert.toCert
                      if (shouldExport) registerCertToExport(res.namespace, secretName, c)
                      s.as[JsObject] ++ Json.obj(
                        "caRef"      -> caOpt.map(_._2.id).map(JsString.apply).getOrElse(JsNull).as[JsValue],
                        "domain"     -> c.domain,
                        "chain"      -> c.chain,
                        "privateKey" -> c.privateKey,
                        "metadata"   -> ((s \ "metadata").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
                          "csr" -> csrJson.stringify
                        ))
                      )
                  }
                }
              }
            }
          }
        }
      }
  }

  private[kubernetes] def customizeServiceGroup(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[ServiceGroup]
  ): JsValue = {
    val spec = findAndMerge[ServiceGroup](_spec, res, "service-group", None, entities, _.metadata, _.id, _.toJson)
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeJwtVerifier(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[GlobalJwtVerifier]
  ): JsValue = {
    val spec = findAndMerge[GlobalJwtVerifier](
      _spec,
      res,
      "jwt-verifier",
      None,
      entities,
      _.metadata,
      _.id,
      _.asJson,
      Some(_.enabled)
    )
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeAuthModule(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[AuthModuleConfig]
  ): JsValue = {
    val spec = findAndMerge[AuthModuleConfig](_spec, res, "auth-module", None, entities, _.metadata, _.id, _.asJson)
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeScripts(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[Script]
  ): JsValue = {
    val spec = findAndMerge[Script](_spec, res, "script", None, entities, _.metadata, _.id, _.toJson)
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeWasmPlugins(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[WasmPlugin]
  ): JsValue = {
    val spec = findAndMerge[WasmPlugin](_spec, res, "wasm-plugin", None, entities, _.metadata, _.id, _.json)
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeTenant(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[Tenant]
  ): JsValue = {
    val spec = findAndMerge[Tenant](_spec, res, "organization", None, entities, _.metadata, _.id.value, _.json)
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeTeam(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[Team]
  ): JsValue = {
    val spec = findAndMerge[Team](_spec, res, "team", None, entities, _.metadata, _.id.value, _.json)
    customizeIdAndName(spec, res)
  }

  // a policy is identified by the email of its user
  private[kubernetes] def customizeUserRightsPolicy(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[UserRightsPolicy]
  ): JsValue = {
    val spec =
      findAndMerge[UserRightsPolicy](_spec, res, "user-rights-policy", None, entities, _.metadata, _.email, _.json)
    customizeIdAndName(spec, res)
  }

  private def handleTargetFromRoute(
      res: KubernetesOtoroshiResource,
      obj: JsObject,
      route: JsValue,
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint]
  ): JsValue = {
    val serviceName           = (obj \ "service_name").asOpt[String]
    val servicePort           = (obj \ "service_port").asOpt[JsValue]
    val finalTargets: JsArray = (serviceName, servicePort) match {
      case (Some(sn), Some(sp)) => {
        val path     = if (sn.contains("/")) sn else s"${res.namespace}/$sn"
        val service  = services.find(s => s.path == path)
        val endpoint = endpoints.find(s => s.path == path)
        (service, endpoint) match {
          case (Some(s), p) => {
            val port    = IntOrString(sp.asOpt[Int], sp.asOpt[String])
            val targets = KubernetesIngressToDescriptor
              .serviceToTargetsSync(s, p, port, obj, client, logger)
              .map(NgTarget.fromTarget)
            JsArray(targets.map(_.json))
          }
          case _            => Json.arr()
        }
      }
      case _                    => Json.arr()
    }
    route.as[JsObject].deepMerge(Json.obj("backend" -> Json.obj("targets" -> finalTargets)))
  }

  private[kubernetes] def customizeRoute(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[NgRoute],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint],
      conf: KubernetesConfig
  ): JsValue = {
    val globalName       = res.annotations.getOrElse("global-name/otoroshi.io", res.name)
    val coreDnsDomainEnv = conf.coreDnsEnv.map(e => s"$e.").getOrElse("")
    val additionalHosts  = Seq(
      s"${globalName}.global.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.svc.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.svc.${conf.clusterDomain}"
    )
    val spec             = findAndMerge[NgRoute](_spec, res, "route", None, entities, _.metadata, _.id, _.json)
    customizeIdAndName(spec, res)
      .applyOn { s =>
        val enabledAdditionalHosts = (s \ "frontend" \ "enable_additional_hosts").asOpt[Boolean].getOrElse(true)
        (s \ "frontend" \ "domains").asOpt[JsArray] match {
          case None if enabledAdditionalHosts      =>
            s.as[JsObject]
              .deepMerge(Json.obj("frontend" -> Json.obj("domains" -> JsArray(additionalHosts.map(JsString.apply)))))
          case Some(arr) if enabledAdditionalHosts =>
            val add = JsArray(arr.value.flatMap { d =>
              val dp = NgDomainAndPath(d.asString)
              additionalHosts.map(ah => JsString(ah + dp.path))
            })
            s.as[JsObject]
              .deepMerge(Json.obj("frontend" -> Json.obj("domains" -> JsArray((arr ++ add).value.distinct))))
          case _                                   => s.as[JsObject]
        }
      }
      .applyOn { s =>
        (s \ "backend" \ "targets").asOpt[JsValue] match {
          case Some(JsArray(targets))  => {
            s.as[JsObject]
              .deepMerge(
                Json.obj(
                  "backend" -> Json.obj(
                    "targets" -> JsArray(
                      targets.map(item =>
                        item.applyOn(target =>
                          ((target \ "url").asOpt[String] match {
                            case None     => target
                            case Some(tv) =>
                              val uri = Uri(tv)
                              target.as[JsObject] ++ Json.obj(
                                "hostname" -> uri.authority.host.toString(),
                                "port"     -> uri.effectivePort,
                                "tls"      -> (uri.scheme.toLowerCase == "https")
                              )
                          })
                        )
                      )
                    )
                  )
                )
              )
          }
          case Some(obj @ JsObject(_)) => handleTargetFromRoute(res, obj, s, services, endpoints)
          case _                       => s
        }
      }
  }

  private[kubernetes] def customizeRouteComposition(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[NgRouteComposition],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint],
      conf: KubernetesConfig
  ): JsValue = {
    val globalName       = res.annotations.getOrElse("global-name/otoroshi.io", res.name)
    val coreDnsDomainEnv = conf.coreDnsEnv.map(e => s"$e.").getOrElse("")
    val additionalHosts  = Seq(
      s"${globalName}.global.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.svc.${coreDnsDomainEnv}${conf.meshDomain}",
      s"${res.name}.${res.namespace}.svc.${conf.clusterDomain}"
    )
    val spec             =
      findAndMerge[NgRouteComposition](_spec, res, "route-composition", None, entities, _.metadata, _.id, _.json)
    customizeIdAndName(spec, res)
      .applyOn { ss =>
        ss.as[JsObject] ++ Json.obj("routes" -> ss.select("routes").as[Seq[JsObject]].map { s =>
          val enabledAdditionalHosts = (s \ "frontend" \ "enable_additional_hosts").asOpt[Boolean].getOrElse(true)
          (s \ "frontend" \ "domains").asOpt[JsArray] match {
            case None if enabledAdditionalHosts      =>
              s.as[JsObject]
                .deepMerge(Json.obj("frontend" -> Json.obj("domains" -> JsArray(additionalHosts.map(JsString.apply)))))
            case Some(arr) if enabledAdditionalHosts =>
              val add = JsArray(arr.value.flatMap { d =>
                val dp = NgDomainAndPath(d.asString)
                additionalHosts.map(ah => JsString(ah + dp.path))
              })
              s.as[JsObject]
                .deepMerge(Json.obj("frontend" -> Json.obj("domains" -> JsArray((arr ++ add).value.distinct))))
            case _                                   => s.as[JsObject]
          }
        })
      }
      .applyOn { ss =>
        ss.as[JsObject] ++ Json.obj(
          "routes" -> ss
            .select("routes")
            .as[Seq[JsObject]]
            .map { s =>
              (s \ "backend" \ "targets").asOpt[JsValue] match {
                case Some(JsArray(targets))  => {
                  s.as[JsObject]
                    .deepMerge(
                      Json.obj(
                        "backend" -> Json.obj(
                          "targets" -> JsArray(
                            targets.map(item =>
                              item.applyOn(target =>
                                ((target \ "url").asOpt[String] match {
                                  case None     => target
                                  case Some(tv) =>
                                    val uri = Uri(tv)
                                    target.as[JsObject] ++ Json.obj(
                                      "hostname" -> uri.authority.host.toString(),
                                      "port"     -> uri.effectivePort,
                                      "tls"      -> (uri.scheme.toLowerCase == "https")
                                    )
                                })
                              )
                            )
                          )
                        )
                      )
                    )
                }
                case Some(obj @ JsObject(_)) => handleTargetFromRoute(res, obj, s, services, endpoints)
                case _                       => s
              }
            }
        )
      }
  }

  private[kubernetes] def customizeBackend(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[StoredNgBackend],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint]
  ): JsValue = {
    val spec = findAndMerge[StoredNgBackend](_spec, res, "backend", None, entities, _.metadata, _.id, _.json)
    customizeIdAndName(spec, res)
      .applyOn { s =>
        (s \ "backend" \ "targets").asOpt[JsValue] match {
          case Some(JsArray(targets))  => {
            s.as[JsObject]
              .deepMerge(
                Json.obj(
                  "backend" -> Json.obj(
                    "targets" -> JsArray(
                      targets.map(item =>
                        item.applyOn(target =>
                          ((target \ "url").asOpt[String] match {
                            case None     => target
                            case Some(tv) =>
                              val uri = Uri(tv)
                              target.as[JsObject] ++ Json.obj(
                                "hostname" -> uri.authority.host.toString(),
                                "port"     -> uri.effectivePort,
                                "tls"      -> (uri.scheme.toLowerCase == "https")
                              )
                          })
                        )
                      )
                    )
                  )
                )
              )
          }
          case Some(obj @ JsObject(_)) => handleTargetFromRoute(res, obj, s, services, endpoints)
          case _                       => s
        }
      }
  }

  private[kubernetes] def customizeTcpService(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[TcpService]
  ): JsValue = {
    val spec =
      findAndMerge[TcpService](_spec, res, "tcp-service", None, entities, _.metadata, _.id, _.json, Some(_.enabled))
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeDataExporter(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[DataExporterConfig]
  ): JsValue = {
    val spec = findAndMerge[DataExporterConfig](
      _spec,
      res,
      "data-exporter",
      None,
      entities,
      _.metadata,
      _.id,
      _.json,
      Some(_.enabled)
    )
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def customizeAdmin(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[SimpleOtoroshiAdmin]
  ): JsValue = {
    val spec = findAndMerge[SimpleOtoroshiAdmin](_spec, res, "admin", None, entities, _.metadata, _.username, _.json)
    customizeIdAndName(spec, res).asObject
      .applyOn(s =>
        s.select("createdAt").asOpt[JsValue] match {
          case Some(JsString(date)) =>
            Try(DateTime.parse(date)).map(d => s ++ Json.obj("createdAt" -> d.toDate.getTime)).getOrElse(s)
          case Some(JsNumber(_))    => s
          case _                    => s
        }
      )
  }

  private[kubernetes] def customizeGlobalConfig(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entity: GlobalConfig
  ): JsValue = {
    val template = (client.config.templates \ "global-config").asOpt[JsObject].getOrElse(Json.obj())
    template.deepMerge(entity.toJson.as[JsObject].deepMerge(_spec.as[JsObject]))
  }

  def crdsFetchTenants(tenants: Seq[Tenant]): Future[Seq[OtoResHolder[Tenant]]]                                 =
    client.fetchOtoroshiResources[Tenant]("organizations", Tenant.format, (a, b) => customizeTenant(a, b, tenants))
  def crdsFetchTeams(teams: Seq[Team]): Future[Seq[OtoResHolder[Team]]]                                         =
    client.fetchOtoroshiResources[Team]("teams", Team.format, (a, b) => customizeTeam(a, b, teams))
  def crdsFetchUserRightsPolicies(policies: Seq[UserRightsPolicy]): Future[Seq[OtoResHolder[UserRightsPolicy]]] =
    client.fetchOtoroshiResources[UserRightsPolicy](
      "user-rights-policies",
      UserRightsPolicy.format,
      (a, b) => customizeUserRightsPolicy(a, b, policies)
    )
  def crdsFetchRoutes(
      routes: Seq[NgRoute],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint],
      conf: KubernetesConfig
  ): Future[Seq[OtoResHolder[NgRoute]]]                                                                         =
    client.fetchOtoroshiResources[NgRoute](
      "routes",
      NgRoute.fmt,
      (a, b) => customizeRoute(a, b, routes, services, endpoints, conf)
    )
  def crdsFetchRouteCompositions(
      compositions: Seq[NgRouteComposition],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint],
      conf: KubernetesConfig
  ): Future[Seq[OtoResHolder[NgRouteComposition]]]                                                              =
    client.fetchOtoroshiResources[NgRouteComposition](
      "route-compositions",
      NgRouteComposition.fmt,
      (a, b) => customizeRouteComposition(a, b, compositions, services, endpoints, conf)
    )
  def crdsFetchBackends(
      backends: Seq[StoredNgBackend],
      services: Seq[KubernetesService],
      endpoints: Seq[KubernetesEndpoint]
  ): Future[Seq[OtoResHolder[StoredNgBackend]]]                                                                 =
    client.fetchOtoroshiResources[StoredNgBackend](
      "backends",
      StoredNgBackend.format,
      (a, b) => customizeBackend(a, b, backends, services, endpoints)
    )
  def crdsFetchServiceGroups(groups: Seq[ServiceGroup]): Future[Seq[OtoResHolder[ServiceGroup]]]                =
    client.fetchOtoroshiResources[ServiceGroup](
      "service-groups",
      ServiceGroup._fmt,
      (a, b) => customizeServiceGroup(a, b, groups)
    )
  //[REMOVE SERVICEDESC] def crdsFetchServiceDescriptors(
  //[REMOVE SERVICEDESC]     services: Seq[KubernetesService],
  //[REMOVE SERVICEDESC]     endpoints: Seq[KubernetesEndpoint],
  //[REMOVE SERVICEDESC]     otoServices: Seq[ServiceDescriptor],
  //[REMOVE SERVICEDESC]     conf: KubernetesConfig
  //[REMOVE SERVICEDESC] ): Future[Seq[OtoResHolder[ServiceDescriptor]]] = {
  //[REMOVE SERVICEDESC]   client.fetchOtoroshiResources[ServiceDescriptor](
  //[REMOVE SERVICEDESC]     "service-descriptors",
  //[REMOVE SERVICEDESC]     ServiceDescriptor._fmt,
  //[REMOVE SERVICEDESC]     (a, b) => customizeServiceDescriptor(a, b, services, endpoints, otoServices, conf)
  //[REMOVE SERVICEDESC]   )
  //[REMOVE SERVICEDESC] }
  def crdsFetchApiKeys(
      secrets: Seq[KubernetesSecret],
      apikeys: Seq[ApiKey],
      registerApkToExport: Function3[String, String, ApiKey, Unit],
      conf: KubernetesConfig
  ): Future[Seq[OtoResHolder[ApiKey]]] = {
    val otoApikeySecrets = secrets.filter(_.theType == "otoroshi.io/apikey-secret")
    client
      .fetchOtoroshiResources[ApiKey](
        "apikeys",
        ApiKey._fmt,
        (a, b) => customizeApiKey(a, b, otoApikeySecrets, apikeys, registerApkToExport)
      )
      .map(_.filter { apikey =>
        val synced = apikey.typed.clientSecret != ClientSupport.missingApikeySecret
        if (!synced) logger.warn(s"the apikey ${apikey.path} is not synced: its secret does not exist, or has no credentials")
        synced
      })
      .map {
        case apikeys if conf.syncDaikokuApikeysOnly =>
          apikeys.filter(_.typed.metadata.contains("daikoku_integration_token"))
        case apikeys                                => apikeys
      }
  }
  def crdsFetchCertificates(
      certs: Seq[Cert],
      registerCertToExport: Function3[String, String, Cert, Unit]
  ): Future[Seq[OtoResHolder[Cert]]] = {
    client.fetchOtoroshiResources[Cert](
      "certificates",
      Cert._fmt,
      (a, b) => customizeCert(a, b, certs, registerCertToExport)
    )
  }
  def crdsFetchGlobalConfig(config: GlobalConfig): Future[Seq[OtoResHolder[GlobalConfig]]]                      =
    client.fetchOtoroshiResources[GlobalConfig](
      "global-configs",
      GlobalConfig._fmt,
      (a, b) => customizeGlobalConfig(a, b, config)
    )
  def crdsFetchJwtVerifiers(verifiers: Seq[GlobalJwtVerifier]): Future[Seq[OtoResHolder[GlobalJwtVerifier]]]    =
    client.fetchOtoroshiResources[GlobalJwtVerifier](
      "jwt-verifiers",
      GlobalJwtVerifier._fmt,
      (a, b) => customizeJwtVerifier(a, b, verifiers)
    )
  def crdsFetchAuthModules(modules: Seq[AuthModuleConfig]): Future[Seq[OtoResHolder[AuthModuleConfig]]]         =
    client.fetchOtoroshiResources[AuthModuleConfig](
      "auth-modules",
      AuthModuleConfig._fmt(env),
      (a, b) => customizeAuthModule(a, b, modules)
    )
  def crdsFetchScripts(scripts: Seq[Script]): Future[Seq[OtoResHolder[Script]]]                                 =
    client.fetchOtoroshiResources[Script]("scripts", Script._fmt, (a, b) => customizeScripts(a, b, scripts))
  def crdsFetchWasmPlugins(plugins: Seq[WasmPlugin]): Future[Seq[OtoResHolder[WasmPlugin]]]                     =
    client.fetchOtoroshiResources[WasmPlugin](
      "wasm-plugins",
      WasmPlugin.format,
      (a, b) => customizeWasmPlugins(a, b, plugins)
    )
  def crdsFetchTcpServices(services: Seq[TcpService]): Future[Seq[OtoResHolder[TcpService]]]                    =
    client
      .fetchOtoroshiResources[TcpService]("tcp-services", TcpService.fmt, (a, b) => customizeTcpService(a, b, services))
  def crdsFetchDataExporters(exporters: Seq[DataExporterConfig]): Future[Seq[OtoResHolder[DataExporterConfig]]] =
    client.fetchOtoroshiResources[DataExporterConfig](
      "data-exporters",
      DataExporterConfig.format,
      (a, b) => customizeDataExporter(a, b, exporters)
    )
  def crdsFetchSimpleAdmins(admins: Seq[SimpleOtoroshiAdmin]): Future[Seq[OtoResHolder[SimpleOtoroshiAdmin]]]   =
    client.fetchOtoroshiResources[SimpleOtoroshiAdmin](
      "simple-admin-users",
      v => SimpleOtoroshiAdmin.reads(v),
      (a, b) => customizeAdmin(a, b, admins)
    )

  private[kubernetes] def customizeExtensionResource(
      _spec: JsValue,
      res: KubernetesOtoroshiResource,
      entities: Seq[JsValue],
      resource: otoroshi.api.Resource
  ): JsValue = {
    val spec = findAndMerge[JsValue](
      _spec,
      res,
      resource.singularName,
      None,
      entities,
      _.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
      _.select("id").asString,
      identity
    )
    customizeIdAndName(spec, res)
  }

  private[kubernetes] def crdsFetchExtensionResources(
      resources: Map[otoroshi.api.Resource, Seq[JsValue]]
  ): Future[Map[otoroshi.api.Resource, Seq[OtoResHolder[JsValue]]]] = {
    val futures = resources.map { case (resource, values) =>
      () =>
        client
          .fetchOtoroshiResources[JsValue](
            resource.pluralName,
            KubernetesHelper.reader(jsv => resource.access.validateToJson(jsv, resource.singularName, Right(None))),
            (a, b) => customizeExtensionResource(a, b, values, resource)
          )
          .map(holders => (resource, holders))
    }.toList
    Source(futures)
      .mapAsync(1) { f =>
        f()
      }
      .runWith(Sink.seq)(using env.otoroshiMaterializer)
      .map(_.toMap)
  }
}

case class KubernetesResourcesContext(
    serviceGroups: Seq[OtoResHolder[ServiceGroup]],
    //[REMOVE SERVICEDESC] serviceDescriptors: Seq[OtoResHolder[ServiceDescriptor]],
    apiKeys: Seq[OtoResHolder[ApiKey]],
    certificates: Seq[OtoResHolder[Cert]],
    globalConfigs: Seq[OtoResHolder[GlobalConfig]],
    jwtVerifiers: Seq[OtoResHolder[GlobalJwtVerifier]],
    authModules: Seq[OtoResHolder[AuthModuleConfig]],
    scripts: Seq[OtoResHolder[Script]],
    wasmPlugins: Seq[OtoResHolder[WasmPlugin]],
    tcpServices: Seq[OtoResHolder[TcpService]],
    simpleAdmins: Seq[OtoResHolder[SimpleOtoroshiAdmin]],
    tenants: Seq[OtoResHolder[Tenant]],
    teams: Seq[OtoResHolder[Team]],
    dataExporters: Seq[OtoResHolder[DataExporterConfig]],
    routes: Seq[OtoResHolder[NgRoute]],
    routesCompositions: Seq[OtoResHolder[NgRouteComposition]],
    backends: Seq[OtoResHolder[StoredNgBackend]],
    extRes: Map[otoroshi.api.Resource, Seq[OtoResHolder[JsValue]]],
    userRightsPolicies: Seq[OtoResHolder[UserRightsPolicy]] = Seq.empty
)

case class OtoroshiResourcesContext(
    serviceGroups: Seq[ServiceGroup],
    //[REMOVE SERVICEDESC] serviceDescriptors: Seq[ServiceDescriptor],
    apiKeys: Seq[ApiKey],
    certificates: Seq[Cert],
    globalConfigs: Seq[GlobalConfig],
    jwtVerifiers: Seq[GlobalJwtVerifier],
    authModules: Seq[AuthModuleConfig],
    scripts: Seq[Script],
    wasmPlugins: Seq[WasmPlugin],
    tcpServices: Seq[TcpService],
    simpleAdmins: Seq[SimpleOtoroshiAdmin],
    tenants: Seq[Tenant],
    teams: Seq[Team],
    dataExporters: Seq[DataExporterConfig],
    routes: Seq[NgRoute],
    routeCompositions: Seq[NgRouteComposition],
    backends: Seq[StoredNgBackend],
    extRes: Map[otoroshi.api.Resource, Seq[JsValue]],
    userRightsPolicies: Seq[UserRightsPolicy] = Seq.empty
)

case class CRDContext(
    kubernetes: KubernetesResourcesContext,
    otoroshi: OtoroshiResourcesContext
)

object KubernetesCRDsJob {

  private val logger           = Logger("otoroshi-plugins-kubernetes-crds-sync")
  private val running          = new AtomicBoolean(false)
  private val shouldRunNext    = new AtomicBoolean(false)
  private val lastDnsConfigRef = new AtomicReference[String]("--")

  // the entities to write, by id, with what writes them. The one whose id belongs to another resource, or to an entity
  // that comes from no resource, fails. adopts: when a resource can take over such an entity anyway
  def compareAndSave[T](
      entities: Seq[OtoResHolder[T]]
  )(
      all: => Seq[T],
      id: T => String,
      metadata: T => Map[String, String],
      save: T => Future[Boolean],
      adopts: (OtoResHolder[T], T) => Boolean = (_: OtoResHolder[T], _: T) => false
  )(using conf: KubernetesConfig): Seq[(String, () => Future[Boolean])] = {
    val existing = all.map(v => (id(v), v)).toMap
    val kube     = entities.map(e => (id(e.typed), e))
    def notAdopted(key: String, e: OtoResHolder[T]): Boolean = existing.get(key).exists { stored =>
      !metadata(stored).contains(KubernetesIds.pathKey) &&
      !KubernetesIds.canAdopt(conf, e.namespace) &&
      !adopts(e, stored)
    }
    val holders  = KubernetesIds.holders(
      kube.collect { case (key, e) if !notAdopted(key, e) => KubernetesIdClaim(key, e.path, e.createdAt) },
      existing.flatMap { case (key, value) => metadata(value).get(KubernetesIds.pathKey).map(path => (key, path)) }
    )
    kube.filter { case (key, e) =>
      existing.get(key) match {
        case Some(existingValue) if e.typed == existingValue => false
        case Some(existingValue) if e.typed != existingValue => true
        case _                                               => true
      }
    } map {
      case (key, e) if notAdopted(key, e)     =>
        (key, () => Future.failed(new KubernetesEntityNotAdopted(key, e.path)))
      case (key, e) if holders(key) != e.path =>
        (key, () => Future.failed(new KubernetesIdHeldByAnother(key, e.path, holders(key))))
      case (key, e)                           => (key, () => save(e.typed))
    }
  }

  // a password can be written in clear in a resource, only its hash is stored. a hash is different each time it is made:
  // the stored one is kept as long as it is the one of the password, for the admin not to change at each sync
  private[kubernetes] def withStoredPasswords(
      admins: Seq[OtoResHolder[SimpleOtoroshiAdmin]],
      stored: Seq[SimpleOtoroshiAdmin]
  ): Seq[OtoResHolder[SimpleOtoroshiAdmin]] = {
    val hashes = stored.map(admin => (admin.username, admin.password)).toMap
    admins.map { admin =>
      val password = admin.typed.password
      hashes.get(admin.typed.username) match {
        case Some(hash)
            if !BCryptHelper.isHash(password) && BCryptHelper.isHash(hash) && BCryptHelper.checkpw(password, hash) =>
          admin.copy(typed = admin.typed.copy(password = hash))
        case _ => admin
      }
    }
  }

  private[kubernetes] def saveAdmin(
      admin: SimpleOtoroshiAdmin
  )(using env: Env, ec: ExecutionContext): Future[Boolean] =
    SimpleOtoroshiAdmin
      .writeValidator(admin, admin.json, None, "admin", admin.username.some, WriteAction.Update, env)
      .flatMap {
        case Left(error)  =>
          logger.error(s"the admin '${admin.username}' is not synced: ${error.select("error").asOpt[String].getOrElse("--")}")
          false.vfuture
        case Right(valid) => env.datastores.simpleAdminDataStore.registerUser(valid)
      }

  def getNamespaces(client: KubernetesClient, conf: KubernetesConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Seq[String]] = client.fetchSyncedNamespaces()

  def context(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      registerApkToExport: Function3[String, String, ApiKey, Unit],
      registerCertToExport: Function3[String, String, Cert, Unit]
  )(using env: Env, ec: ExecutionContext): Future[CRDContext] = {
    val useProxyState = conf.useProxyState
    for {

      otoserviceGroups      <-
        if (useProxyState) env.proxyState.allServiceGroups().vfuture else env.datastores.serviceGroupDataStore.findAll()
      //[REMOVE SERVICEDESC] otoserviceDescriptors <-
      //[REMOVE SERVICEDESC]   if (useProxyState) env.proxyState.allServices().vfuture else env.datastores.serviceDescriptorDataStore.findAll()
      otoapiKeys            <- if (useProxyState) env.proxyState.allApikeys().vfuture else env.datastores.apiKeyDataStore.findAll()
      otocertificates       <-
        if (useProxyState) env.proxyState.allCertificates().vfuture else env.datastores.certificatesDataStore.findAll()
      otoglobalConfigs      <- env.datastores.globalConfigDataStore.findAll()
      otojwtVerifiers       <- if (useProxyState) env.proxyState.allJwtVerifiers().vfuture
                               else env.datastores.globalJwtVerifierDataStore.findAll()
      otoauthModules        <-
        if (useProxyState) env.proxyState.allAuthModules().vfuture else env.datastores.authConfigsDataStore.findAll()
      otoscripts            <- if (useProxyState) env.proxyState.allScripts().vfuture else env.datastores.scriptDataStore.findAll()
      otoplugins            <-
        if (useProxyState) env.proxyState.allWasmPlugins().vfuture else env.datastores.wasmPluginsDataStore.findAll()
      ototcpServices        <-
        if (useProxyState) env.proxyState.allTcpServices().vfuture else env.datastores.tcpServiceDataStore.findAll()
      otosimpleAdmins       <- if (useProxyState)
                                 env.proxyState.allOtoroshiAdmins().collect { case s: SimpleOtoroshiAdmin => s }.vfuture
                               else env.datastores.simpleAdminDataStore.findAll()
      otodataexporters      <- if (useProxyState) env.proxyState.allDataExporters().vfuture
                               else env.datastores.dataExporterConfigDataStore.findAll()
      ototeams              <- if (useProxyState) env.proxyState.allTeams().vfuture else env.datastores.teamDataStore.findAll()
      otopolicies           <- if (useProxyState) env.proxyState.allUserRightsPolicies().vfuture
                               else env.datastores.userRightsPolicyDataStore.findAll()
      ototenants            <- if (useProxyState) env.proxyState.allTenants().vfuture else env.datastores.tenantDataStore.findAll()
      otoroutes             <- if (useProxyState) env.proxyState.allRoutes().vfuture else env.datastores.routeDataStore.findAll()
      otoroutecomps         <-
        if (useProxyState) env.proxyState.allNgServices().vfuture
        else env.datastores.routeCompositionDataStore.findAll()
      otobackends           <-
        if (useProxyState) env.proxyState.allStoredBackends().vfuture else env.datastores.backendsDataStore.findAll()

      otoextres <- env.adminExtensions
                     .resources()
                     .map(r => (r, r.access.allJson()))
                     .groupBy(_._1)
                     .view.mapValues(_.map(_._2).flatten).toMap
                     .vfuture

      services           <- clientSupport.client.fetchServices()
      endpoints          <- clientSupport.client.fetchEndpoints()
      secrets            <- clientSupport.client.fetchSecrets()
      serviceGroups      <- clientSupport.crdsFetchServiceGroups(otoserviceGroups)
      //[REMOVE SERVICEDESC] serviceDescriptors <- clientSupport.crdsFetchServiceDescriptors(services, endpoints, otoserviceDescriptors, conf)
      apiKeys            <- clientSupport.crdsFetchApiKeys(secrets, otoapiKeys, registerApkToExport, conf)
      certificates       <- clientSupport.crdsFetchCertificates(otocertificates, registerCertToExport)
      globalConfigs      <- clientSupport.crdsFetchGlobalConfig(otoglobalConfigs.head)
      jwtVerifiers       <- clientSupport.crdsFetchJwtVerifiers(otojwtVerifiers)
      authModules        <- clientSupport.crdsFetchAuthModules(otoauthModules)
      scripts            <- clientSupport.crdsFetchScripts(otoscripts)
      plugins            <- clientSupport.crdsFetchWasmPlugins(otoplugins)
      tcpServices        <- clientSupport.crdsFetchTcpServices(ototcpServices)
      simpleAdmins       <- clientSupport.crdsFetchSimpleAdmins(otosimpleAdmins)
      dataExporters      <- clientSupport.crdsFetchDataExporters(otodataexporters)
      teams              <- clientSupport.crdsFetchTeams(ototeams)
      policies           <- clientSupport.crdsFetchUserRightsPolicies(otopolicies)
      tenants            <- clientSupport.crdsFetchTenants(ototenants)
      routes             <- clientSupport.crdsFetchRoutes(otoroutes, services, endpoints, conf)
      routecomps         <- clientSupport.crdsFetchRouteCompositions(otoroutecomps, services, endpoints, conf)
      backends           <- clientSupport.crdsFetchBackends(otobackends, services, endpoints)
      extres             <- clientSupport.crdsFetchExtensionResources(otoextres)

    } yield {
      CRDContext(
        kubernetes = KubernetesResourcesContext(
          serviceGroups = serviceGroups,
          //[REMOVE SERVICEDESC] serviceDescriptors = serviceDescriptors,
          apiKeys = apiKeys,
          certificates = certificates,
          globalConfigs = globalConfigs,
          jwtVerifiers = jwtVerifiers,
          authModules = authModules,
          scripts = scripts,
          wasmPlugins = plugins,
          tcpServices = tcpServices,
          simpleAdmins = simpleAdmins,
          dataExporters = dataExporters,
          teams = teams,
          tenants = tenants,
          routes = routes,
          routesCompositions = routecomps,
          backends = backends,
          extRes = extres,
          userRightsPolicies = policies
        ),
        otoroshi = OtoroshiResourcesContext(
          serviceGroups = otoserviceGroups,
          //[REMOVE SERVICEDESC] serviceDescriptors = otoserviceDescriptors,
          apiKeys = otoapiKeys,
          certificates = otocertificates,
          globalConfigs = otoglobalConfigs,
          jwtVerifiers = otojwtVerifiers,
          authModules = otoauthModules,
          scripts = otoscripts,
          wasmPlugins = otoplugins,
          tcpServices = ototcpServices,
          simpleAdmins = otosimpleAdmins,
          dataExporters = otodataexporters,
          teams = ototeams,
          tenants = ototenants,
          routes = otoroutes,
          routeCompositions = otoroutecomps,
          backends = otobackends,
          extRes = otoextres,
          userRightsPolicies = otopolicies
        )
      )
    }
  }

  private val callsCounter = new java.util.concurrent.atomic.AtomicLong(0L)

  //[REMOVE SERVICEDESC] def warnAboutServiceDescriptorUsage(ctx: CRDContext)(using env: Env, ec: ExecutionContext): Unit = {
  //[REMOVE SERVICEDESC]   if (ctx.kubernetes.serviceDescriptors.nonEmpty) {
  //[REMOVE SERVICEDESC]     val calls = callsCounter.incrementAndGet()
  //[REMOVE SERVICEDESC]     if (calls == 1 || calls % 10 == 0) {
  //[REMOVE SERVICEDESC]       val count = ctx.kubernetes.serviceDescriptors
  //[REMOVE SERVICEDESC]       env.logger.warn("")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"-------------------------------------------------------------------------")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##                                                                     ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   It seems that you are still using Service Descriptors             ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   through the Kubernetes CRDs integration job.                      ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   we count ${count} entities remaining. the next major                ")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   version of Otoroshi will remove support for Service Descriptors   ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##                                                                     ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   for more information about that, please read                      ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   https://www.otoroshi.io/docs/topics/deprecating-sd                ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##                                                                     ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"-------------------------------------------------------------------------")
  //[REMOVE SERVICEDESC]       env.logger.warn("")
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]   }
  //[REMOVE SERVICEDESC] }

  case class SyncReport(
      totalEntities: Int,
      successCount: Int,
      failureCount: Int,
      durationMs: Long,
      entityResults: Seq[EntitySyncResult]
  ) {
    def toJson: JsValue = Json.obj(
      "total_entities" -> totalEntities,
      "success_count"  -> successCount,
      "failure_count"  -> failureCount,
      "duration_ms"    -> durationMs,
      "results"        -> entityResults.map(_.toJson)
    )
  }

  case class EntitySyncResult(
      entityType: String,
      entityName: String,
      status: SyncStatus,
      errorMessage: Option[String] = None
  ) {
    def toJson: JsValue = Json.obj(
      "entity_type" -> entityType,
      "entity_name" -> entityName,
      "status"      -> status.toJson,
      "error"       -> errorMessage
    )
  }

  sealed trait SyncStatus {
    def toJson: JsValue = this match {
      case SyncStatus.Success => JsString("success")
      case SyncStatus.Failed  => JsString("failed")
      case SyncStatus.Skipped => JsString("skipped")
    }
  }

  object SyncStatus {
    case object Success extends SyncStatus
    case object Failed  extends SyncStatus
    case object Skipped extends SyncStatus
  }

  def importCRDEntities(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      ctx: CRDContext,
      verboseLogging: Boolean = false
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[SyncReport] = {
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    given KubernetesConfig                                 = conf

    if (ctx.kubernetes.globalConfigs.size > 1) {
      Future.failed(new RuntimeException("There can only be one GlobalConfig entity !"))
    } else {
      def certSave(cert: Cert): Future[Boolean] = {
        if (cert.chain.trim.isEmpty) {
          if (verboseLogging) {
            logger.info(s"certificate '${cert.id}' has empty chain, skipping import")
          } else {
            logger.info(s"certificate chain for '${cert.id}' is empty, will not import it !")
          }
          false.future
        } else {
          cert.save()
        }
      }

      // the entities are named by their id: they hold secrets
      case class EntityBatch(
          entityType: String,
          entities: Seq[(String, () => Future[Boolean])]
      )

      val entityBatches = Seq(
        EntityBatch(
          "GlobalConfig",
          compareAndSave(ctx.kubernetes.globalConfigs)(
            ctx.otoroshi.globalConfigs,
            _ => "global",
            _ => Map.empty,
            _.save(),
            // there is only one, that is always there
            (_, _) => true
          )
        ),
        EntityBatch(
          "SimpleAdmin",
          compareAndSave(withStoredPasswords(ctx.kubernetes.simpleAdmins, ctx.otoroshi.simpleAdmins))(
            ctx.otoroshi.simpleAdmins,
            v => v.username,
            _.metadata,
            v => saveAdmin(v)
          )
        ),
        EntityBatch(
          "DataExporter",
          compareAndSave(ctx.kubernetes.dataExporters)(ctx.otoroshi.dataExporters, _.id, _.metadata, _.save())
        ),
        EntityBatch(
          "Tenant",
          compareAndSave(ctx.kubernetes.tenants)(ctx.otoroshi.tenants, _.id.value, _.metadata, _.save())
        ),
        EntityBatch("Team", compareAndSave(ctx.kubernetes.teams)(ctx.otoroshi.teams, _.id.value, _.metadata, _.save())),
        EntityBatch(
          "UserRightsPolicy",
          compareAndSave(ctx.kubernetes.userRightsPolicies)(
            ctx.otoroshi.userRightsPolicies,
            _.email,
            _.metadata,
            v => env.datastores.userRightsPolicyDataStore.set(v)
          )
        ),
        EntityBatch(
          "ServiceGroup",
          compareAndSave(ctx.kubernetes.serviceGroups)(ctx.otoroshi.serviceGroups, _.id, _.metadata, _.save())
        ),
        EntityBatch(
          "Certificate",
          compareAndSave(ctx.kubernetes.certificates)(ctx.otoroshi.certificates, _.id, _.entityMetadata, certSave)
        ),
        EntityBatch(
          "JwtVerifier",
          compareAndSave(ctx.kubernetes.jwtVerifiers)(
            ctx.otoroshi.jwtVerifiers,
            _.asGlobal.id,
            _.asGlobal.metadata,
            _.asGlobal.save()
          )
        ),
        EntityBatch(
          "AuthModule",
          compareAndSave(ctx.kubernetes.authModules)(ctx.otoroshi.authModules, _.id, _.metadata, _.save())
        ),
        EntityBatch("Script", compareAndSave(ctx.kubernetes.scripts)(ctx.otoroshi.scripts, _.id, _.metadata, _.save())),
        EntityBatch(
          "WasmPlugin",
          compareAndSave(ctx.kubernetes.wasmPlugins)(ctx.otoroshi.wasmPlugins, _.id, _.metadata, _.save())
        ),
        EntityBatch(
          "TcpService",
          compareAndSave(ctx.kubernetes.tcpServices)(ctx.otoroshi.tcpServices, _.id, _.metadata, _.save())
        ),
        //[REMOVE SERVICEDESC] EntityBatch(
        //[REMOVE SERVICEDESC]   "ServiceDescriptor",
        //[REMOVE SERVICEDESC]   compareAndSave(ctx.kubernetes.serviceDescriptors)(ctx.otoroshi.serviceDescriptors, _.id, _.save())
        //[REMOVE SERVICEDESC] ),
        EntityBatch(
          "ApiKey",
          compareAndSave(ctx.kubernetes.apiKeys)(
            ctx.otoroshi.apiKeys,
            _.clientId,
            _.metadata,
            _.save(),
            // daikoku makes the apikey, and gives its token to the one that writes the resource
            (e, stored) =>
              (e.spec \ "daikokuToken").asOpt[String].exists(stored.metadata.get("daikoku_integration_token").contains)
          )
        ),
        EntityBatch("Route", compareAndSave(ctx.kubernetes.routes)(ctx.otoroshi.routes, _.id, _.metadata, _.save())),
        EntityBatch(
          "RouteComposition",
          compareAndSave(ctx.kubernetes.routesCompositions)(ctx.otoroshi.routeCompositions, _.id, _.metadata, _.save())
        ),
        EntityBatch(
          "Backend",
          compareAndSave(ctx.kubernetes.backends)(ctx.otoroshi.backends, _.id, _.metadata, _.save())
        )
      ) ++ ctx.kubernetes.extRes.map { case (resource, values) =>
        EntityBatch(
          s"${resource.singularName}",
          compareAndSave(values)(
            ctx.otoroshi.extRes.apply(resource),
            v => v.select("id").asString,
            v => v.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
            v =>
              resource.access
                .create(
                  resource.version.name,
                  resource.singularName,
                  v.select("id").asOptString,
                  v,
                  WriteAction.Update,
                  None
                )
                .map(_.isRight)
          )
        )
      }

      val allEntities = entityBatches.flatMap { batch =>
        batch.entities.map { case (name, save) =>
          (batch.entityType, name, save)
        }
      }.toList

      val totalCount = allEntities.size

      if (verboseLogging) {
        logger.info(s"starting sync of $totalCount entities across ${entityBatches.count(_.entities.nonEmpty)} types")
        entityBatches.filter(_.entities.nonEmpty).foreach { batch =>
          logger.info(s"  ${batch.entityType}: ${batch.entities.size} entities")
        }
      } else {
        logger.info(s"Will now sync ${totalCount} entities !")
      }

      val startTime    = if (verboseLogging) System.currentTimeMillis() else 0L
      var successCount = 0
      var failureCount = 0
      val results      = scala.collection.mutable.ArrayBuffer[EntitySyncResult]()

      Source(allEntities)
        .mapAsync(1) { case (entityType, entityName, saveFn) =>
          val futureResult: Future[Boolean] = saveFn()
          futureResult.andThen {
            case Failure(e)     =>
              failureCount += 1
              results += EntitySyncResult(entityType, entityName, SyncStatus.Failed, Some(e.getMessage))
              if (verboseLogging) {
                logger.error(s"failed to sync $entityType '$entityName': ${e.getMessage}")
              } else {
                logger.error(s"failed to save $entityType '$entityName'", e)
              }
            case Success(true)  =>
              successCount += 1
              results += EntitySyncResult(entityType, entityName, SyncStatus.Success)
              if (verboseLogging) {
                logger.info(s"synced $entityType '$entityName'")
              }
            case Success(false) =>
              failureCount += 1
              results += EntitySyncResult(entityType, entityName, SyncStatus.Skipped)
              if (verboseLogging) {
                logger.warn(s"skipped $entityType '$entityName'")
              }
          }.recover { case _ => false }
        }
        .runWith(Sink.ignore)
        .map { _ =>
          val duration = if (verboseLogging) System.currentTimeMillis() - startTime else 0L
          if (verboseLogging) {
            logger.info(
              s"sync completed in ${duration}ms: $successCount succeeded, $failureCount failed/skipped out of $totalCount total"
            )
          }
          SyncReport(
            totalEntities = totalCount,
            successCount = successCount,
            failureCount = failureCount,
            durationMs = duration,
            entityResults = results.toSeq
          )
        }
    }
  }

  // an entity created by the crds sync, of a kind the job still reads in the namespace it came from: the job does not
  // delete what it does not read anymore. A partial sync only deletes in its own namespaces (onlyIn)
  private def managedByCrds(
      conf: KubernetesConfig,
      onlyIn: Option[Seq[String]],
      kind: String,
      metadata: Map[String, String]
  ): Boolean = {
    metadata.get("otoroshi-provider").contains("kubernetes-crds") &&
    KubernetesIds.isIn(onlyIn, metadata) &&
    conf.crdsKinds.reads(kind, metadata.get("kubernetes-namespace"))
  }

  def deleteOutDatedEntities(
      conf: KubernetesConfig,
      attrs: TypedMap,
      ctx: CRDContext,
      onlyIn: Option[Seq[String]] = None
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    for {
      _ <-
        ctx.otoroshi.tenants
          .filter(sg => managedByCrds(conf, onlyIn, "organizations", sg.metadata))
          .filterNot(sg => ctx.kubernetes.tenants.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path)))
          .map(_.id.value)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date tenants entities"))
          .applyOn(env.datastores.tenantDataStore.deleteByIds)

      _ <- ctx.otoroshi.teams
             .filter(sg => managedByCrds(conf, onlyIn, "teams", sg.metadata))
             .filterNot(sg => ctx.kubernetes.teams.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path)))
             .map(_.id.value)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date teams entities"))
             .applyOn(env.datastores.teamDataStore.deleteByIds)

      _ <- ctx.otoroshi.userRightsPolicies
             .filter(p => managedByCrds(conf, onlyIn, "user-rights-policies", p.metadata))
             .filterNot(p =>
               ctx.kubernetes.userRightsPolicies.exists(kp => p.metadata.get("kubernetes-path").contains(kp.path))
             )
             .map(_.email)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date user rights policies entities"))
             .applyOn(env.datastores.userRightsPolicyDataStore.deleteByIds)

      _ <- ctx.otoroshi.serviceGroups
             .filter(sg => managedByCrds(conf, onlyIn, "service-groups", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.serviceGroups.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date service-group entities"))
             .applyOn(env.datastores.serviceGroupDataStore.deleteByIds)

      //[REMOVE SERVICEDESC] _ <- ctx.otoroshi.serviceDescriptors
      //[REMOVE SERVICEDESC]        .filter(sg => sg.metadata.get("otoroshi-provider").contains("kubernetes-crds"))
      //[REMOVE SERVICEDESC]        .filterNot(sg =>
      //[REMOVE SERVICEDESC]          ctx.kubernetes.serviceDescriptors.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
      //[REMOVE SERVICEDESC]        )
      //[REMOVE SERVICEDESC]        .map(_.id)
      //[REMOVE SERVICEDESC]        .debug(seq => logger.info(s"Will delete ${seq.size} out of date service-descriptor entities"))
      //[REMOVE SERVICEDESC]        .applyOn(env.datastores.serviceDescriptorDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.apiKeys
          .filter(sg => managedByCrds(conf, onlyIn, "apikeys", sg.metadata))
          .filterNot(sg =>
            ctx.kubernetes.apiKeys.exists(ssg =>
              sg.metadata.get("kubernetes-path").contains(ssg.path) &&
              // once its kubernetes secret is there, the apikey has the client id of this secret
              (sg.clientSecret != ClientSupport.missingApikeySecret || sg.clientId == ssg.typed.clientId)
            )
          )
          .map(_.clientId)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date apikey entities"))
          .applyOn(env.datastores.apiKeyDataStore.deleteByIds)

      _ <- ctx.otoroshi.certificates
             .filter(sg => managedByCrds(conf, onlyIn, "certificates", sg.entityMetadata))
             .filterNot(sg =>
               ctx.kubernetes.certificates.exists(ssg => sg.entityMetadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date certificate entities"))
             .applyOn(env.datastores.certificatesDataStore.deleteByIds)

      _ <- ctx.otoroshi.jwtVerifiers
             .map(_.asGlobal)
             .filter(sg => managedByCrds(conf, onlyIn, "jwt-verifiers", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.jwtVerifiers.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date jwt-verifier entities"))
             .applyOn(env.datastores.globalJwtVerifierDataStore.deleteByIds)

      _ <- ctx.otoroshi.authModules
             .filter(sg => managedByCrds(conf, onlyIn, "auth-modules", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.authModules.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date auth-module entities"))
             .applyOn(env.datastores.authConfigsDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.scripts
          .filter(sg => managedByCrds(conf, onlyIn, "scripts", sg.metadata))
          .filterNot(sg => ctx.kubernetes.scripts.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path)))
          .map(_.id)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date script entities"))
          .applyOn(env.datastores.scriptDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.wasmPlugins
          .filter(sg => managedByCrds(conf, onlyIn, "wasm-plugins", sg.metadata))
          .filterNot(sg =>
            ctx.kubernetes.wasmPlugins.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
          )
          .map(_.id)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date wasm-plugin entities"))
          .applyOn(env.datastores.wasmPluginsDataStore.deleteByIds)

      _ <- ctx.otoroshi.tcpServices
             .filter(sg => managedByCrds(conf, onlyIn, "tcp-services", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.tcpServices.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date tcp-service entities"))
             .applyOn(env.datastores.tcpServiceDataStore.deleteByIds)

      _ <- ctx.otoroshi.simpleAdmins
             .filter(sg => managedByCrds(conf, onlyIn, "admins", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.simpleAdmins.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.username)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date admin entities"))
             .applyOn(env.datastores.simpleAdminDataStore.deleteUsers)

      _ <- ctx.otoroshi.dataExporters
             .filter(sg => managedByCrds(conf, onlyIn, "data-exporters", sg.metadata))
             .filterNot(sg =>
               ctx.kubernetes.dataExporters.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
             )
             .map(_.id)
             .debug(seq => logger.info(s"Will delete ${seq.size} out of date data-exporters entities"))
             .applyOn(env.datastores.dataExporterConfigDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.routes
          .filter(sg => managedByCrds(conf, onlyIn, "routes", sg.metadata))
          .filterNot(sg => ctx.kubernetes.routes.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path)))
          .map(_.id)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date ng-routes entities"))
          .applyOn(env.datastores.routeDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.routeCompositions
          .filter(sg => managedByCrds(conf, onlyIn, "route-compositions", sg.metadata))
          .filterNot(sg =>
            ctx.kubernetes.routesCompositions.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path))
          )
          .map(_.id)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date ng-route-compositions entities"))
          .applyOn(env.datastores.routeCompositionDataStore.deleteByIds)

      _ <-
        ctx.otoroshi.backends
          .filter(sg => managedByCrds(conf, onlyIn, "backends", sg.metadata))
          .filterNot(sg => ctx.kubernetes.backends.exists(ssg => sg.metadata.get("kubernetes-path").contains(ssg.path)))
          .map(_.id)
          .debug(seq => logger.info(s"Will delete ${seq.size} out of date ng-backends entities"))
          .applyOn(env.datastores.backendsDataStore.deleteByIds)

      _ <-
        Source(ctx.otoroshi.extRes.map {
          case (resource, values) => { () =>
            values
              .filter(sg =>
                managedByCrds(conf, onlyIn, resource.pluralName, sg.select("metadata").as[Map[String, String]])
              )
              .filterNot(sg =>
                ctx.kubernetes.extRes
                  .apply(resource)
                  .exists(ssg =>
                    sg.select("metadata").as[Map[String, String]].get("kubernetes-path").contains(ssg.path)
                  )
              )
              .map(_.select("id").asString)
              .debug(seq => logger.info(s"Will delete ${seq.size} out of date extension resources entities"))
              .applyOn(ids => resource.access.deleteMany(resource.version.name, ids))
          }
        }.toList).mapAsync(1)(f => f()).runWith(Sink.ignore)(using env.otoroshiMaterializer)

    } yield ()
  }

  def exportApiKeys(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      ctx: CRDContext,
      apikeys: Seq[(String, String, ApiKey)],
      updatedSecrets: AtomicReference[Seq[(String, String)]]
  )(using env: Env, ec: ExecutionContext): Future[Unit] = {
    logger.info(s"will export ${apikeys.size} apikeys as secrets")
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    Source(apikeys.toList)
      .mapAsync(1) { case (namespace, name, apikey) =>
        clientSupport.client.fetchSecret(namespace, name).flatMap {
          case None         =>
            // println(s"create $namespace/$name with ${apikey.clientId} and ${apikey.clientSecret}")
            updatedSecrets.updateAndGet(seq => seq :+ (namespace, name))
            clientSupport.client.createSecret(
              namespace,
              name,
              "otoroshi.io/apikey-secret",
              Json.obj(
                "clientId"        -> apikey.clientId.base64,
                "clientSecret"    -> apikey.clientSecret.base64,
                "userPwd"         -> s"${apikey.clientId}:${apikey.clientSecret}".base64,
                "basicAuth"       -> s"${apikey.clientId}:${apikey.clientSecret}".base64.base64,
                "basicAuthHeader" -> ("Basic " + s"${apikey.clientId}:${apikey.clientSecret}".base64).base64,
                "bearer"          -> apikey.toBearer().base64
              ),
              "crd/apikey",
              apikey.clientId
            )
          case Some(secret) =>
            val kind         = secret.theType
            val clientId     = (secret.raw \ "data" \ "clientId").asOpt[String].map(s => s.fromBase64)
            val clientSecret = (secret.raw \ "data" \ "clientSecret").asOpt[String].map(s => s.fromBase64)
            updatedSecrets.updateAndGet(seq => seq :+ (namespace, name))
            if (
              kind.contains("otoroshi.io/apikey-secret") && (!clientId.contains(apikey.clientId) || !clientSecret
                .contains(apikey.clientSecret))
            ) {
              // println(s"updating $namespace/$name  with ${apikey.clientId} and ${apikey.clientSecret}")
              clientSupport.client.updateSecret(
                namespace,
                name,
                "otoroshi.io/apikey-secret",
                Json.obj(
                  "clientId"        -> apikey.clientId.base64,
                  "clientSecret"    -> apikey.clientSecret.base64,
                  "userPwd"         -> s"${apikey.clientId}:${apikey.clientSecret}".base64,
                  "basicAuth"       -> s"${apikey.clientId}:${apikey.clientSecret}".base64.base64,
                  "basicAuthHeader" -> ("Basic " + s"${apikey.clientId}:${apikey.clientSecret}".base64).base64,
                  "bearer"          -> apikey.toBearer().base64
                ),
                "crd/apikey",
                apikey.clientId,
                secret.sharing
              )
            } else {
              if (!kind.contains("otoroshi.io/apikey-secret")) {
                logger.error(
                  s"unable to export apikey ${namespace}/${name} as secret, because secret already exists and is not of type 'otoroshi.io/apikey-secret'"
                )
              }
              ().future
            }
        }
      }
      .runWith(Sink.ignore)
      .map(_ => ())
  }

  def exportCerts(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      ctx: CRDContext,
      certs: Seq[(String, String, Cert)],
      updatedSecrets: AtomicReference[Seq[(String, String)]]
  )(using env: Env, ec: ExecutionContext): Future[Unit] = {

    import otoroshi.ssl.SSLImplicits.*

    logger.info(s"will export ${certs.size} certificates as secrets")
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    // the id of a certificate can change after its first export: a secret keeps the one it was exported with
    val knownCerts                                         =
      (ctx.otoroshi.certificates.map(_.id) ++ ctx.kubernetes.certificates.map(_.typed.id)).toSet
    def exportedFrom(secret: KubernetesSecret, cert: Cert): Boolean =
      secret.metaKind.contains("crd/cert") && secret.metaId.exists(id => id == cert.id || !knownCerts.contains(id))
    Source(certs.toList)
      .mapAsync(1) { case (namespace, name, cert) =>
        clientSupport.client.fetchSecret(namespace, name).flatMap {
          case None         =>
            updatedSecrets.updateAndGet(seq => seq :+ (namespace, name))
            clientSupport.client.createSecret(
              namespace,
              name,
              "kubernetes.io/tls",
              Json.obj(
                "tls.crt"      -> cert.chain.base64,
                "tls.key"      -> cert.privateKey.base64,
                "cert.crt"     -> cert.certificates.head.asPem.base64,
                "ca-chain.crt" -> cert.certificates.tail.map(_.asPem).mkString("\n\n").base64,
                "ca.crt"       -> cert.certificates.last.asPem.base64
              ),
              "crd/cert",
              cert.id
            )
          case Some(secret) if !exportedFrom(secret, cert) =>
            updatedSecrets.updateAndGet(seq => seq :+ (namespace, name))
            logger.error(
              s"unable to export certificate ${cert.id} as secret $namespace/$name, because secret already exists and is not the export of this certificate"
            )
            ().future
          case Some(secret) =>
            val chain      = (secret.raw \ "data" \ "tls.crt").asOpt[String].map(s => s.fromBase64)
            val privateKey = (secret.raw \ "data" \ "tls.key").asOpt[String].map(s => s.fromBase64)
            //if ((chain != cert.chain) || (privateKey != cert.privateKey)) {
            updatedSecrets.updateAndGet(seq => seq :+ (namespace, name))
            if (!(chain.contains(cert.chain) && privateKey.contains(cert.privateKey))) {
              logger.info(s"updating secret: $namespace/$name")
              clientSupport.client.updateSecret(
                namespace,
                name,
                "kubernetes.io/tls",
                Json.obj(
                  "tls.crt"      -> cert.chain.base64,
                  "tls.key"      -> cert.privateKey.base64,
                  "cert.crt"     -> cert.certificates.head.asPem.base64,
                  "ca-chain.crt" -> cert.certificates.tail.map(_.asPem).mkString("\n\n").base64,
                  "ca.crt"       -> cert.certificates.last.asPem.base64
                ),
                "crd/cert",
                cert.id
              )
            } else {
              ().future
            }
        }.recover { case e: Throwable =>
          // the next exports do not depend on this one
          logger.error(s"error while exporting certificate ${cert.id} as secret $namespace/$name", e)
          ()
        }
      }
      .runWith(Sink.ignore)
      .map(_ => ())
  }

  def restartDependantDeployments(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      ctx: CRDContext,
      _updatedSecrets: Seq[(String, String)]
  )(using env: Env, ec: ExecutionContext): Future[Unit] = {
    if (conf.restartDependantDeployments) {
      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      clientSupport.client.fetchDeployments().flatMap { deployments =>
        Source(deployments.toList)
          .mapAsync(1) { deployment =>
            val deploymentNamespace = deployment.namespace
            val templateNamespace   = (deployment.raw \ "spec" \ "template" \ "metadata" \ "namespace")
              .asOpt[String]
              .getOrElse(deploymentNamespace)
            val volumeSecrets       = (deployment.raw \ "spec" \ "template" \ "spec" \ "volumes")
              .asOpt[JsArray]
              .map(_.value)
              .getOrElse(Seq.empty[JsValue]).toSeq
              .filter(item => (item \ "secret").isDefined)
              .map(item => (item \ "secret" \ "secretName").as[String])

            val envSecrets: Seq[String] = (deployment.raw \ "spec" \ "template" \ "spec" \ "containers")
              .asOpt[JsArray]
              .map(_.value)
              .getOrElse(Seq.empty[JsValue]).toSeq
              .filter { item =>
                val envs = (item \ "env").asOpt[JsArray].map(_.value).getOrElse(Seq.empty).toSeq
                envs.exists(v => (v \ "valueFrom" \ "secretKeyRef").isDefined)
              }
              .flatMap { item =>
                val envs = (item \ "env").asOpt[JsArray].map(_.value).getOrElse(Seq.empty).toSeq
                envs.map(v => (v \ "valueFrom" \ "secretKeyRef" \ "name").as[String])
              }
              .distinct

            val updatedSecrets = _updatedSecrets.map { case (ns, n) => s"$ns/$n" }.toSet

            (volumeSecrets ++ envSecrets).find(sn => updatedSecrets.contains(s"$templateNamespace/$sn")) match {
              case None    => ().future
              case Some(_) => {
                logger.info(s"Restarting deployment ${deployment.namespace}/${deployment.name}")
                clientSupport.client.patchDeployment(
                  deployment.namespace,
                  deployment.name,
                  Json.obj(
                    "apiVersion" -> "apps/v1",
                    "kind"       -> "Deployment",
                    "spec"       -> Json.obj(
                      "template" -> Json.obj(
                        "meta" -> Json.obj(
                          "annotations" -> Json.obj(
                            "crds.otoroshi.io/restartedAt" -> DateTime.now().toString()
                          )
                        )
                      )
                    )
                  )
                )
              }
            }
          }
          .runWith(Sink.ignore)
          .map(_ => ())
      }
    } else {
      ().future
    }
  }

  def deleteOutDatedSecrets(
      conf: KubernetesConfig,
      attrs: TypedMap,
      clientSupport: ClientSupport,
      ctx: CRDContext,
      updatedSecretsRef: AtomicReference[Seq[(String, String)]]
  )(using env: Env, ec: ExecutionContext): Future[Unit] = {
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    // a secret an apikey names in another namespace, and cannot write anymore, is left as it is
    val namedSecrets = ctx.kubernetes.apiKeys.flatMap(a => (a.spec \ "secretName").asOpt[String]).filter(_.contains("/"))
    val lastSecrets  = updatedSecretsRef.get().map(t => t._1 + "/" + t._2) ++ namedSecrets
    clientSupport.client.fetchSecrets().flatMap { allSecretsRaw =>
      val allSecrets = allSecretsRaw.filter(_.metaId.isDefined).map(_.path)
      val outOfSync  = allSecrets.filterNot(v => lastSecrets.contains(v))
      Source(outOfSync.toList)
        .mapAsync(1) { path =>
          val parts     = path.split("/")
          val namespace = parts.head
          val name      = parts.last
          // logger.info(s"delete secret: $namespace/$name")
          clientSupport.client.deleteSecret(namespace, name)
        }
        .runWith(Sink.ignore)
        .map(_ => ())
    }
  }

  // namespaces: the ones of a partial sync, that neither reads nor deletes the entities of the others
  def syncCRDs(
      _conf: KubernetesConfig,
      attrs: TypedMap,
      jobRunning: => Boolean,
      namespaces: Option[Seq[String]] = None,
      verboseLogging: Boolean = false
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[SyncReport]] =
    env.metrics.withTimerAsync("otoroshi.plugins.kubernetes.crds.sync") {
      val _client = new KubernetesClient(_conf, env)
      val onlyIn  = namespaces
      if (!jobRunning) {
        shouldRunNext.set(false)
        running.set(false)
      }
      if (jobRunning && running.compareAndSet(false, true)) {
        shouldRunNext.set(false)
        logger.info(s"Sync. otoroshi CRDs at ${DateTime.now()}")
        namespaces
          .map(_.vfuture)
          .getOrElse(getNamespaces(_client, _conf))
          .flatMap { namespaces =>
            logger.info(s"otoroshi will sync CRDs for the following namespaces: [ ${namespaces.mkString(", ")} ]")
            val conf   = _conf.copy(namespaces = namespaces)
            val client = new KubernetesClient(conf, env)
            KubernetesCertSyncJob.syncKubernetesSecretsToOtoroshiCerts(client, jobRunning, onlyIn).flatMap { _ =>
              val clientSupport   = new ClientSupport(client, logger)
              val apiKeysToExport = new AtomicReference[Seq[(String, String, ApiKey)]](Seq.empty)
              val certsToExport   = new AtomicReference[Seq[(String, String, Cert)]](Seq.empty)
              val updatedSecrets  = new AtomicReference[Seq[(String, String)]](Seq.empty)
              for {
                _          <- ().future
                _           = logger.info("starting sync !")
                ctx        <- context(
                                conf,
                                attrs,
                                clientSupport,
                                (ns, n, apk) => apiKeysToExport.getAndUpdate(s => s :+ (ns, n, apk)),
                                (ns, n, cert) => certsToExport.getAndUpdate(c => c :+ (ns, n, cert))
                              )
                //[REMOVE SERVICEDESC] _           = warnAboutServiceDescriptorUsage(ctx)
                _           = logger.info("importing CRDs entities")
                syncReport <- importCRDEntities(conf, attrs, clientSupport, ctx, verboseLogging)
                _           = logger.info("deleting outdated entities")
                _          <- deleteOutDatedEntities(conf, attrs, ctx, onlyIn)
                _           = logger.info("exporting apikeys as secrets")
                _          <- exportApiKeys(conf, attrs, clientSupport, ctx, apiKeysToExport.get(), updatedSecrets)
                _           = logger.info("exporting certs as secrets")
                _          <- exportCerts(conf, attrs, clientSupport, ctx, certsToExport.get(), updatedSecrets)
                _           = logger.info("deleting unused secrets")
                _          <- deleteOutDatedSecrets(conf, attrs, clientSupport, ctx, updatedSecrets)
                _           = logger.info("restarting dependant deployments")
                _          <- restartDependantDeployments(conf, attrs, clientSupport, ctx, updatedSecrets.get())
                _           = logger.info("sync done !")
              } yield syncReport
            }
          }
          .flatMap { syncReport =>
            if (shouldRunNext.get()) {
              shouldRunNext.set(false)
              logger.info("restart job right now because sync was asked during sync ")
              env.otoroshiScheduler.scheduleOnce(_conf.watchGracePeriodSeconds.seconds) {
                syncCRDs(_conf, attrs, jobRunning)
              }
              syncReport.some.future
            } else {
              syncReport.some.future
            }
          }
          .andThen {
            case Failure(e) =>
              logger.error(s"Job failed with ${e.getMessage}", e)
              running.set(false)
            case Success(_) =>
              running.set(false)
          }
      } else {
        logger.info("Job already running, scheduling after ")
        shouldRunNext.set(true)
        None.future
      }
    }

  def patchCoreDnsConfig(_conf: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    val conf   = if (_conf.coreDnsAzure) _conf.copy(coreDnsConfigMapName = "coredns-custom") else _conf
    if (logger.isDebugEnabled) logger.debug(s"patchCoreDnsConfig in ${conf.coreDnsConfigMapName}")
    val client = new KubernetesClient(conf, env)
    val hash   = Seq(
      conf.kubeSystemNamespace,
      conf.coreDnsConfigMapName,
      conf.coreDnsDeploymentName,
      conf.coreDnsIntegrationDryRun,
      conf.corednsPort,
      conf.clusterDomain,
      conf.otoroshiServiceName,
      conf.otoroshiNamespace,
      conf.coreDnsEnv
    ).mkString("-").sha256

    def patchConfig(
        coredns: Option[KubernetesDeployment],
        configMap: KubernetesConfigMap,
        append: Boolean,
        azure: Boolean
    ): Future[Unit] =
      Try {
        if (logger.isDebugEnabled) logger.debug("patching coredns config. with otoroshi mesh")
        val dnsConfigFile         = if (azure) "otoroshi.server" else "Corefile"
        val coredns17: Boolean    = Try {
          coredns
            .flatMap { cdns =>
              val containers       = cdns.raw
                .select("spec")
                .select("containers")
                .asOpt[JsArray]
                .orElse(cdns.raw.select("spec").select("template").select("spec").select("containers").asOpt[JsArray])
                .getOrElse(JsArray.empty)
              val coreDnsContainer = containers.value
                .find(_.select("name").asOpt[String].contains("coredns"))
              coreDnsContainer.flatMap(
                _.select("image")
                  .asOpt[String]
                  .map(_.split(":").last.replace(".", "").applyOnWithPredicate(_.startsWith("v"))(_.substring(1)))
                  .map {
                    case version if version.length == 2 => Try(version.toInt > 16).getOrElse(false)
                    case version if version.length == 3 => Try(version.toInt > 169).getOrElse(false)
                    case version if version.length == 4 => Try(version.toInt > 1699).getOrElse(false)
                    case version if version.length == 5 => Try(version.toInt > 16999).getOrElse(false)
                    case _                              => false
                  }
              )
            }
            .getOrElse(true)
        } match {
          case Failure(e) =>
            logger.error("error while extracting coredns version", e)
            true
          case Success(r) => r
        }
        val upstream              = if (coredns17) "" else "upstream"
        val coreDnsNameEnv        = conf.coreDnsEnv.map(e => s"$e-").getOrElse("")
        val coreDnsDomainEnv      = conf.coreDnsEnv.map(e => s"$e.").getOrElse("")
        val coreDnsDomainRegexEnv = conf.coreDnsEnv.map(e => s"$e\\.").getOrElse("")
        val otoMesh               =
          s"""\n### otoroshi-${coreDnsNameEnv}mesh-begin ###
           |### config-hash: $hash
           |${coreDnsDomainEnv}${conf.meshDomain}:${conf.corednsPort} {
           |    errors
           |    health
           |    ready
           |    kubernetes ${conf.clusterDomain} in-addr.arpa ip6.arpa {
           |        pods insecure
           |        $upstream
           |        fallthrough in-addr.arpa ip6.arpa
           |    }
           |    rewrite name regex (.*)\\.${coreDnsDomainRegexEnv}${conf.meshDomain
            .replaceAll("\\.", "\\\\.")} ${conf.otoroshiServiceName}.${conf.otoroshiNamespace}.svc.${conf.clusterDomain}
           |    forward . /etc/resolv.conf
           |    cache 30
           |    loop
           |    reload
           |    loadbalance
           |}
           |### otoroshi-${coreDnsNameEnv}mesh-end ###\n""".stripMargin

        val coreFile = configMap.corefile(conf.coreDnsAzure)
        lastDnsConfigRef.set(hash)
        if (append) {
          val newData = (configMap.raw \ "data").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
            dnsConfigFile -> (otoMesh + coreFile)
          )
          val newRaw  = configMap.raw.as[JsObject] ++ Json.obj("data" -> newData)
          if (conf.coreDnsIntegrationDryRun) {
            if (logger.isDebugEnabled) logger.debug(s"new coredns config append: ${Json.prettyPrint(newRaw)}")
            ().future
          } else {
            if (logger.isDebugEnabled)
              logger.debug(s"writing dns config. to ${configMap.namespace}/${configMap.name} in file ${dnsConfigFile}")
            client
              .updateConfigMap(configMap.namespace, configMap.name, KubernetesConfigMap(newRaw))
              .andThen {
                case Failure(e)                    => logger.error("error while patching coredns config. (append)", e)
                case Success(Left((status, body))) =>
                  logger.error(s"error while patching coredns config. got status $status and body '$body' (append)")
              }
              .map(_ => ())
          }
        } else {
          val head    = coreFile.split(s"\n### otoroshi-${coreDnsNameEnv}mesh-begin ###").toSeq.head
          val tail    = coreFile.split(s"### otoroshi-${coreDnsNameEnv}mesh-end ###\n").toSeq.last
          val newData = (configMap.raw \ "data").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(
            dnsConfigFile -> (head + otoMesh + tail)
          )
          val newRaw  = configMap.raw.as[JsObject] ++ Json.obj("data" -> newData)
          if (conf.coreDnsIntegrationDryRun) {
            if (logger.isDebugEnabled) logger.debug(s"new coredns config: ${Json.prettyPrint(newRaw)}")
            ().future
          } else {
            if (logger.isDebugEnabled)
              logger.debug(s"writing dns config. to ${configMap.namespace}/${configMap.name} in file ${dnsConfigFile}")
            client
              .updateConfigMap(configMap.namespace, configMap.name, KubernetesConfigMap(newRaw))
              .andThen {
                case Failure(e)                    => logger.error("error while patching coredns config.", e)
                case Success(Left((status, body))) =>
                  logger.error(s"error while patching coredns config. got status $status and body '$body'")
              }
              .map(_ => ())
          }
        }
      } match {
        case Success(future) => future
        case Failure(error)  =>
          logger.error("error while patching coredns config", error)
          Future.failed(error)
      }

    def fetchCorednsConfig(coredns: Option[KubernetesDeployment]): Future[Unit] = {
      if (logger.isDebugEnabled)
        logger.debug(s"fetchCorednsConfig of ${conf.kubeSystemNamespace}/${conf.coreDnsConfigMapName}")
      client
        .fetchConfigMap(conf.kubeSystemNamespace, conf.coreDnsConfigMapName)
        .flatMap {
          case None                                               =>
            logger.error("no coredns config.")
            ().future
          case Some(configMap) if configMap.hasOtoroshiMesh(conf) => {
            if (logger.isDebugEnabled) logger.debug(s"configMap 1 ${configMap.corefile(conf.coreDnsAzure)}")
            val hashFromConfigMap = configMap
              .corefile(conf.coreDnsAzure)
              .split("\\n")
              .find(_.trim.startsWith("### config-hash: "))
              .map(_.replace("### config-hash: ", "").replace("\n", ""))
              .getOrElse("--")
            val configHasChanged  = hashFromConfigMap != hash
            if (logger.isDebugEnabled)
              logger.debug(
                s"current hash: $hash, hash from coredns configmap: $hashFromConfigMap, config has changed: $configHasChanged"
              )
            if (configHasChanged) {
              logger.info(s"updating coredns configmap '${conf.coreDnsConfigMapName}'")
              patchConfig(coredns, configMap, false, conf.coreDnsAzure)
              ().future
            } else {
              if (logger.isDebugEnabled)
                logger.debug(s"coredns configmap '${conf.coreDnsConfigMapName}' has latest otoroshi config. ")
              ().future
            }
          }
          case Some(configMap)                                    => {
            if (logger.isDebugEnabled) logger.debug(s"configMap 2 ${configMap.corefile(conf.coreDnsAzure)}")
            logger.info(s"patching coredns configmap '${conf.coreDnsConfigMapName}' for the first time")
            patchConfig(coredns, configMap, true, conf.coreDnsAzure)
            ().future
          }
        }
        .andThen { case Failure(e) =>
          logger.error(
            s"error while fetching coredns config of ${conf.kubeSystemNamespace}/${conf.coreDnsConfigMapName}",
            e
          )
        }
    }

    def deleteOtoroshiMeshFromCoreDnsConfig(azure: Boolean) = {
      if (logger.isDebugEnabled)
        logger.debug(s"deleteOtoroshiMeshFromCoreDnsConfig of ${conf.kubeSystemNamespace}/${conf.coreDnsConfigMapName}")
      val dnsConfigFile = if (azure) "otoroshi.server" else "Corefile"
      client
        .fetchConfigMap(conf.kubeSystemNamespace, conf.coreDnsConfigMapName)
        .flatMap {
          case Some(configMap) if configMap.hasOtoroshiMesh(conf) => {
            val coreFile       = configMap.corefile(azure)
            val coreDnsNameEnv = conf.coreDnsEnv.map(e => s"$e-").getOrElse("")
            val head           = coreFile.split(s"\n### otoroshi-${coreDnsNameEnv}mesh-begin ###").toSeq.head
            val tail           = coreFile.split(s"### otoroshi-${coreDnsNameEnv}mesh-end ###\n").toSeq.last
            val newData        =
              (configMap.raw \ "data").asOpt[JsObject].getOrElse(Json.obj()) ++ Json.obj(dnsConfigFile -> (head + tail))
            val newRaw         = configMap.raw.as[JsObject] ++ Json.obj("data" -> newData)
            if (conf.coreDnsIntegrationDryRun) {
              if (logger.isDebugEnabled) logger.debug(s"new coredns config: ${Json.prettyPrint(newRaw)}")
              ().future
            } else {
              client
                .updateConfigMap(configMap.namespace, configMap.name, KubernetesConfigMap(newRaw))
                .andThen {
                  case Failure(e)                    => logger.error("error while patching coredns config.", e)
                  case Success(Left((status, body))) =>
                    logger.error(s"error while patching coredns config. got status $status and body '$body'")
                }
                .map(_ => ())
            }
          }
          case _                                                  => ().future
        }
        .andThen { case Failure(e) =>
          logger.error(
            s"error while deleting mesh from coredns config of ${conf.kubeSystemNamespace}/${conf.coreDnsConfigMapName}",
            e
          )
        }
    }

    if (conf.coreDnsIntegration) {
      if (logger.isDebugEnabled)
        logger.debug(s"if (conf.coreDnsIntegration) ${conf.kubeSystemNamespace}/${conf.coreDnsDeploymentName}")
      client
        .fetchDeployment(conf.kubeSystemNamespace, conf.coreDnsDeploymentName)
        .flatMap {
          case None          =>
            logger.info("no coredns deployment. moving to coredns configmap matching")
            fetchCorednsConfig(None)
          case Some(coredns) => {
            logger.info("coredns deployment found. now fetching configmap")
            fetchCorednsConfig(coredns.some)
          }
        }
        .andThen { case Failure(e) =>
          logger.error(
            s"error while fetching deployment of ${conf.kubeSystemNamespace}/${conf.coreDnsDeploymentName}",
            e
          )
        }
    } else {
      deleteOtoroshiMeshFromCoreDnsConfig(conf.coreDnsAzure)
      ().future
    }
  }

  def patchKubeDnsConfig(conf: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    if (conf.kubeDnsOperatorIntegration) {
      val client    = new KubernetesClient(conf, env)
      val otoDomain = s"${conf.coreDnsEnv.map(e => s"$e.").getOrElse("")}${conf.meshDomain}"
      for {
        kubeDnsDep          <- client.fetchDeployment(conf.kubeSystemNamespace, "kube-dns")
        kubeDnsCm           <- client.fetchConfigMap(conf.kubeSystemNamespace, "kube-dns")
        service             <- client.fetchService(conf.kubeDnsOperatorCoreDnsNamespace, conf.kubeDnsOperatorCoreDnsName)
        hasOtoroshiDnsServer =
          kubeDnsDep.isDefined && kubeDnsCm.isDefined && kubeDnsCm.exists(_.stubDomains.keys.contains(otoDomain))
        shouldNotUpdate      =
          kubeDnsDep.isDefined && kubeDnsCm.isDefined && kubeDnsCm.exists(cm =>
            (cm.stubDomains \ otoDomain).as[Seq[String]].contains(service.map(_.clusterIP).getOrElse("--"))
          )
        _                    =
          if (logger.isDebugEnabled)
            logger.debug(
              s"kube-dns Operator has dns server: ${hasOtoroshiDnsServer} and should not be updated ${shouldNotUpdate}"
            )
        _                    = if (logger.isDebugEnabled)
                                 logger.debug(s"kube-dns Operator config: ${kubeDnsCm.map(_.data.prettify).getOrElse("--")}")
        _                    = if (logger.isDebugEnabled)
                                 logger.debug(s"Otoroshi CoreDNS config: ${service.map(_.spec.prettify).getOrElse("--")}")
        _                   <- if (service.isDefined && kubeDnsDep.isDefined && kubeDnsCm.isDefined && !hasOtoroshiDnsServer) {
                                 val cm          = kubeDnsCm.get
                                 val stubDomains = cm.stubDomains ++ Json.obj(
                                   otoDomain -> Json.arr(s"${service.get.clusterIP}:${conf.kubeDnsOperatorCoreDnsPort}")
                                 )
                                 val newCm       = KubernetesConfigMap(
                                   cm.rawObj ++ Json.obj("data" -> (cm.data ++ Json.obj("stubDomains" -> stubDomains)))
                                 )
                                 client.updateConfigMap(conf.kubeSystemNamespace, "kube-dns", newCm).andThen { case Success(Right(_)) =>
                                   logger.info("Successfully patched kube-dns Operator to add coredns as upstream server")
                                 }
                               } else ().future
        _                   <-
          if (
            service.isDefined && kubeDnsDep.isDefined && kubeDnsCm.isDefined && hasOtoroshiDnsServer && !shouldNotUpdate
          ) {
            val cm          = kubeDnsCm.get
            val stubDomains = cm.stubDomains ++ Json.obj(
              otoDomain -> Json.arr(s"${service.get.clusterIP}:${conf.kubeDnsOperatorCoreDnsPort}")
            )
            val newCm       = KubernetesConfigMap(
              cm.rawObj ++ Json.obj("data" -> (cm.data ++ Json.obj("stubDomains" -> stubDomains)))
            )
            client.updateConfigMap(conf.kubeSystemNamespace, "kube-dns", newCm).andThen { case Success(Right(_)) =>
              logger.info("Successfully patched kube-dns Operator to add coredns as upstream server")
            }
          } else ().future
      } yield ()
    } else {
      ().future
    }
  }

  def patchOpenshiftDnsOperatorConfig(conf: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    if (conf.openshiftDnsOperatorIntegration) {
      val client = new KubernetesClient(conf, env)
      for {
        _dnsOperator        <- client.fetchOpenshiftDnsOperator()
        service             <- client.fetchService(conf.openshiftDnsOperatorCoreDnsNamespace, conf.openshiftDnsOperatorCoreDnsName)
        dnsOperator          = {
          if (conf.openshiftDnsOperatorCleanup) {
            _dnsOperator.map { dnso =>
              val servers = dnso.servers.filter { server =>
                val name           = server.name
                val zones          = server.zones
                val cleanupNames   = conf.openshiftDnsOperatorCleanupNames.map(RegexPool.apply)
                val cleanupDomains = conf.openshiftDnsOperatorCleanupDomains.map(RegexPool.apply)
                cleanupNames.exists(_.matches(name)) || zones.exists(z => cleanupDomains.exists(_.matches(z)))
              }
              val spec    = dnso.spec
              val newSpec = spec ++ Json.obj("servers" -> servers.map(_.raw))
              val raw     = dnso.raw
              val newRaw  = raw.asObject ++ Json.obj("spec" -> newSpec)
              KubernetesOpenshiftDnsOperator(newRaw)
            }
          } else {
            _dnsOperator
          }
        }
        hasOtoroshiDnsServer = dnsOperator.exists(_.servers.exists(_.name == conf.openshiftDnsOperatorCoreDnsName))
        shouldNotUpdate      =
          dnsOperator.exists(dnso =>
            dnso.servers
              .find(_.name == conf.openshiftDnsOperatorCoreDnsName)
              .exists(_.forwardPluginUpstreams.exists(_.startsWith(service.map(_.clusterIP).getOrElse("--")))) &&
            dnso.servers
              .find(_.name == conf.openshiftDnsOperatorCoreDnsName)
              .exists(
                _.zones.exists(_.contains(s"${conf.coreDnsEnv.map(e => s"$e.").getOrElse("")}${conf.meshDomain}"))
              )
          )
        _                    =
          if (logger.isDebugEnabled)
            logger.debug(
              s"Openshift DNS Operator has dns server: ${hasOtoroshiDnsServer} and should not be updated ${shouldNotUpdate}"
            )
        _                    = if (logger.isDebugEnabled)
                                 logger.debug(s"Openshift DNS Operator config: ${dnsOperator.map(_.spec.prettify).getOrElse("--")}")
        _                    = if (logger.isDebugEnabled)
                                 logger.debug(s"Otoroshi CoreDNS config: ${service.map(_.spec.prettify).getOrElse("--")}")
        _                   <- if (service.isDefined && dnsOperator.isDefined && !hasOtoroshiDnsServer) {
                                 val servers = dnsOperator.get.servers.map(_.raw) :+ Json.obj(
                                   "name"          -> conf.openshiftDnsOperatorCoreDnsName,
                                   "zones"         -> Json.arr(
                                     s"${conf.coreDnsEnv.map(e => s"$e.").getOrElse("")}${conf.meshDomain}"
                                   ),
                                   "forwardPlugin" -> Json.obj(
                                     "upstreams" -> Json.arr(
                                       s"${service.get.clusterIP}:${conf.openshiftDnsOperatorCoreDnsPort}"
                                     )
                                   )
                                 )
                                 client
                                   .updateOpenshiftDnsOperator(
                                     KubernetesOpenshiftDnsOperator(
                                       Json.obj("spec" -> dnsOperator.get.spec.++(Json.obj("servers" -> servers)))
                                     )
                                   )
                                   .andThen { case Success(Some(_)) =>
                                     logger.info("Successfully patched Openshift DNS Operator to add coredns as upstream server")
                                   }
                               } else ().future
        _                   <- if (service.isDefined && dnsOperator.isDefined && hasOtoroshiDnsServer && !shouldNotUpdate) {
                                 val servers = dnsOperator.get.servers.map(_.raw).map { server =>
                                   if (server.select("name").as[String] == conf.openshiftDnsOperatorCoreDnsName) {
                                     Json.obj(
                                       "name"          -> conf.openshiftDnsOperatorCoreDnsName,
                                       "zones"         -> Json.arr(
                                         s"${conf.coreDnsEnv.map(e => s"$e.").getOrElse("")}${conf.meshDomain}"
                                       ),
                                       "forwardPlugin" -> Json.obj(
                                         "upstreams" -> Json.arr(
                                           s"${service.get.clusterIP}:${conf.openshiftDnsOperatorCoreDnsPort}"
                                         )
                                       )
                                     )
                                   } else {
                                     server
                                   }
                                 }
                                 client
                                   .updateOpenshiftDnsOperator(
                                     KubernetesOpenshiftDnsOperator(
                                       Json.obj("spec" -> dnsOperator.get.spec.++(Json.obj("servers" -> servers)))
                                     )
                                   )
                                   .andThen { case Success(Some(_)) =>
                                     logger.info("Successfully patched Openshift DNS Operator to update coredns as upstream server")
                                   }
                               } else ().future
      } yield ()
    } else {
      ().future
    }
  }

  def createWebhookCerts(config: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {

    def doIt(ca: Cert) = {
      val query = GenCsrQuery(
        hosts = Seq(
          s"${config.otoroshiServiceName}.${config.otoroshiNamespace}.svc.${config.clusterDomain}",
          s"${config.otoroshiServiceName}.${config.otoroshiNamespace}.svc"
        ),
        subject = "SN=Kubernetes Webhooks Certificate, OU=Otoroshi Certificates, O=Otoroshi".some,
        duration = 365.days
      )
      logger.info("generating certificate for kubernetes webhooks")
      env.pki.genCert(query, ca.certificates.head, ca.certificates.tail, ca.cryptoKeyPair.getPrivate).flatMap {
        case Left(e)         =>
          logger.info(s"error while generating certificate for kubernetes webhooks: $e")
          ().future
        case Right(response) => {
          val cert = response.toCert
            .enrich()
            .applyOn(c =>
              c.copy(
                id = "kubernetes-webhooks-cert",
                autoRenew = true,
                name = "Kubernetes Webhooks Certificate",
                description = "Kubernetes Webhooks Certificate (auto-generated)",
                entityMetadata =
                  c.entityMetadata ++ Map("domain" -> s"${config.otoroshiServiceName}.${config.otoroshiNamespace}.svc")
              )
            )
          cert.save().map(_ => ())
        }
      }
    }

    (if (config.useProxyState) env.proxyState.certificate(Cert.OtoroshiCA).vfuture
     else env.datastores.certificatesDataStore.findById(Cert.OtoroshiCA)).flatMap {
      case None     => ().future
      case Some(ca) => {
        val cname = "kubernetes-webhooks-cert"
        (if (config.useProxyState) env.proxyState.certificate(cname).vfuture
         else env.datastores.certificatesDataStore.findById(cname)).flatMap {
          case Some(c)
              if c.entityMetadata
                .get("domain") == s"${config.otoroshiServiceName}.${config.otoroshiNamespace}.svc".some =>
            ().future
          case _ => doIt(ca)
        }
      }
    }
  }

  def createMeshCerts(config: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {

    val certId = "kubernetes-mesh-cert"

    val query = GenCsrQuery(
      hosts = Seq(
        s"*.${config.meshDomain}",
        s"*.svc.${config.meshDomain}",
        s"*.global.${config.meshDomain}"
      ),
      subject = "SN=Kubernetes Mesh Certificate, OU=Otoroshi Certificates, O=Otoroshi".some,
      duration = 365.days
    )

    val queryJson = query.json.stringify

    def doIt(ca: Cert) = {

      logger.info("generating certificate for kubernetes mesh")
      env.pki.genCert(query, ca.certificates.head, ca.certificates.tail, ca.cryptoKeyPair.getPrivate).flatMap {
        case Left(e)         =>
          logger.info(s"error while generating certificate for kubernetes mesh: $e")
          ().future
        case Right(response) => {
          val cert = response.toCert
            .enrich()
            .applyOn(c =>
              c.copy(
                id = certId,
                autoRenew = true,
                name = "Kubernetes Mesh Certificate",
                description = "Kubernetes Mesh Certificate (auto-generated)",
                entityMetadata = c.entityMetadata ++ Map("csr" -> queryJson)
              )
            )
          cert.save().map(_ => ())
        }
      }
    }

    (if (config.useProxyState) env.proxyState.certificate(Cert.OtoroshiIntermediateCA).vfuture
     else env.datastores.certificatesDataStore.findById(Cert.OtoroshiIntermediateCA)).flatMap {
      case None     => ().future
      case Some(ca) => {
        (if (config.useProxyState) env.proxyState.certificate(certId).vfuture
         else env.datastores.certificatesDataStore.findById(certId)).flatMap {
          case Some(c) if c.entityMetadata.get("csr") == queryJson.some => ().future
          case _                                                        => doIt(ca)
        }
      }
    }
  }

  def patchValidatingAdmissionWebhook(conf: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    val client = new KubernetesClient(conf, env)
    client
      .fetchValidatingWebhookConfiguration(conf.validatingWebhookName) // otoroshi-admission-webhook-validation
      .flatMap {
        case None              =>
          logger.info("no validating webhook found, moving along ...")
          ().future
        case Some(webhookSpec) => {
          DynamicSSLEngineProvider.certificates.get(Cert.OtoroshiCA) match {
            case None     =>
              logger.info("no otoroshi root ca found, moving along ...")
              ().future
            case Some(ca) => {
              val webhook          = webhookSpec.webhooks.value.head
              val caBundle         = webhook.select("clientConfig").select("caBundle").asOpt[String].getOrElse("")
              val failurePolicy    = webhook.select("failurePolicy").asOpt[String].getOrElse("Ignore")
              val base64ca: String =
                ca.chain.base64 // Base64.getEncoder.encodeToString(ca.certificates.head.getEncoded)
              // println(s"caBundle: ${caBundle}, failurePolicy: $failurePolicy, base64: $base64ca, eq: ${caBundle == base64ca}")
              if (caBundle.trim.isEmpty || failurePolicy == "Ignore" || caBundle != base64ca) {
                logger.info("updating otoroshi validating admission webhook ...")
                client
                  .patchValidatingWebhookConfiguration(
                    conf.validatingWebhookName,
                    Json.arr(
                      Json.obj(
                        "op"    -> "add",
                        "path"  -> "/webhooks/0/clientConfig/caBundle",
                        "value" -> base64ca
                      ),
                      Json.obj(
                        "op"    -> "replace",
                        "path"  -> "/webhooks/0/failurePolicy",
                        "value" -> "Fail"
                      )
                    )
                  )
                  .map(_ => ())
              } else {
                ().future
              }
            }
          }
        }
      }
  }

  def patchMutatingAdmissionWebhook(conf: KubernetesConfig, ctx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] = {
    val client = new KubernetesClient(conf, env)
    client
      .fetchMutatingWebhookConfiguration(conf.mutatingWebhookName) // otoroshi-admission-webhook-injector
      .flatMap {
        case None              =>
          logger.info("no mutating webhook found, moving along ...")
          ().future
        case Some(webhookSpec) => {
          DynamicSSLEngineProvider.certificates.get(Cert.OtoroshiCA) match {
            case None     =>
              logger.info("no otoroshi root ca found, moving along ...")
              ().future
            case Some(ca) => {
              val webhook          = webhookSpec.webhooks.value.head
              val caBundle         = webhook.select("clientConfig").select("caBundle").asOpt[String].getOrElse("")
              val failurePolicy    = webhook.select("failurePolicy").asOpt[String].getOrElse("Ignore")
              val base64ca: String =
                ca.chain.base64 // Base64.getEncoder.encodeToString(ca.certificates.head.getEncoded)
              if (caBundle.trim.isEmpty || failurePolicy == "Ignore" || caBundle != base64ca) {
                logger.info("updating otoroshi mutating admission webhook ...")
                client
                  .patchMutatingWebhookConfiguration(
                    conf.mutatingWebhookName,
                    Json.arr(
                      Json.obj(
                        "op"    -> "add",
                        "path"  -> "/webhooks/0/clientConfig/caBundle",
                        "value" -> base64ca
                      ),
                      Json.obj(
                        "op"    -> "replace",
                        "path"  -> "/webhooks/0/failurePolicy",
                        "value" -> "Fail"
                      )
                    )
                  )
                  .map(_ => ())
              } else {
                ().future
              }
            }
          }
        }
      }
  }
}
