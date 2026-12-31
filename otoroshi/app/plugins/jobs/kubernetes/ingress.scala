package otoroshi.plugins.jobs.kubernetes

import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import otoroshi.cluster.ClusterMode
import com.google.common.base.CaseFormat
import otoroshi.env.Env
import io.kubernetes.client.extended.leaderelection.resourcelock.EndpointsLock
import io.kubernetes.client.extended.leaderelection.{LeaderElectionConfig, LeaderElector}
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.util.ClientBuilder
import io.kubernetes.client.util.credentials.AccessTokenAuthentication
import otoroshi.models.*
import org.joda.time.DateTime
import otoroshi.next.models.{
  NgBackend,
  NgClientConfig,
  NgDomainAndPath,
  NgFrontend,
  NgPluginInstance,
  NgRoute,
  NgTarget
}
import otoroshi.next.plugins.api.NgPluginCategory
import otoroshi.plugins.jobs.kubernetes.IngressSupport.IntOrString
import otoroshi.script.*
import otoroshi.utils.{RegexPool, TypedMap}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.mvc.{Result, Results}
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.utils.http.RequestImplicits.*

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

class KubernetesIngressControllerJob extends Job {

  private val shouldRun        = new AtomicBoolean(false)
  private val apiClientRef     = new AtomicReference[ApiClient]()
  private val threadPool       = Executors.newFixedThreadPool(1)
  private val stopCommand      = new AtomicBoolean(false)
  private val watchCommand     = new AtomicBoolean(false)
  private val lastWatchStopped = new AtomicBoolean(true)
  private val lastWatchSync    = new AtomicLong(0L)

  private val logger = Logger("otoroshi-plugins-kubernetes-ingress-controller-job")

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Integrations)

  override def uniqueId: JobId = JobId("io.otoroshi.plugins.jobs.kubernetes.KubernetesIngressControllerJob")

  override def name: String = "Kubernetes Ingress Controller"

  override def defaultConfig: Option[JsObject] = KubernetesConfig.defaultConfig.some

  override def configFlow: Seq[String] = KubernetesConfig.configFlow

  override def configSchema: Option[JsObject] = KubernetesConfig.configSchema

  override def description: Option[String] =
    Some(
      s"""This plugin enables Otoroshi as an Ingress Controller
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
        // val cfg = c.scripts.jobConfig
        //   .select("KubernetesConfig")
        //   .asOpt[JsValue]
        //   .orElse(c.plugins.config.select("KubernetesConfig").asOpt[JsValue])
        //   .getOrElse(Json.obj())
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
    // TODO: should be dynamic
    if (config.watch) {
      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      val conf         = KubernetesConfig.theConfig(ctx)
      val client       = new KubernetesClient(conf, env)
      val source       =
        client
          .watchKubeResources(conf.namespaces, Seq("secrets", "services", "pods", "endpoints"), 30, stopCommand.get())
          .merge(client.watchNetResources(conf.namespaces, Seq("ingresses"), 30, stopCommand.get()))
      source.throttle(1, 5.seconds).runWith(Sink.foreach(_ => KubernetesIngressSyncJob.syncIngresses(conf, ctx.attrs)))
    }
    val conf   = KubernetesConfig.theConfig(ctx)
    handleWatch(conf, ctx)
    ().future
  }

  override def jobStop(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    // Option(apiClientRef.get()).foreach(_.) // nothing to stop stuff here ...
    stopCommand.set(true)
    watchCommand.set(false)
    lastWatchStopped.set(true)
    threadPool.shutdown()
    shouldRun.set(false)
    ().future
  }

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val conf = KubernetesConfig.theConfig(ctx)
    if (conf.ingresses) {
      if (conf.kubeLeader) {
        if (shouldRun.get()) {
          logger.info("Running kubernetes ingresses sync ...")
          KubernetesIngressSyncJob.syncIngresses(conf, ctx.attrs)
        } else {
          ().future
        }
      } else {
        logger.info("Running kubernetes ingresses sync ...")
        KubernetesIngressSyncJob.syncIngresses(conf, ctx.attrs)
      }
    } else {
      ().future
    }
  }

  def getNamespaces(client: KubernetesClient, conf: KubernetesConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Seq[String]] = client.fetchSyncedNamespaces()

  def handleWatch(config: KubernetesConfig, ctx: JobContext)(using env: Env, ec: ExecutionContext): Unit = {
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
            .watchKubeResources(
              nses,
              Seq("secrets", "services", "pods", "endpoints"),
              conf.watchTimeoutSeconds,
              !watchCommand.get()
            )
            .merge(client.watchNetResources(nses, Seq("ingresses"), conf.watchTimeoutSeconds, !watchCommand.get()))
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
            KubernetesIngressSyncJob.syncIngresses(conf, ctx.attrs)
          }
        })
    } else if (!config.watch) {
      logger.info("stopping namespaces watch")
      watchCommand.set(false)
    } else {
      logger.info(s"watching already ...")
    }
  }
}

/*class KubernetesIngressControllerTrigger extends RequestSink {

  override def name: String = "KubernetesIngressControllerTrigger"

  override def description: Option[String] = "Allow to trigger kubernetes controller jobs".some

  override def defaultConfig: Option[JsObject] = None

  override def matches(ctx: RequestSinkContext)(using env: Env, ec: ExecutionContext): Boolean = {
    val conf = KubernetesConfig.theConfig(ctx)
    val host = conf.triggerHost.getOrElse("kubernetes-controllers.oto.tools")
    val path = conf.triggerPath.getOrElse("/.well-known/otoroshi/plugins/kubernetes/controllers/trigger")
    val keyMatch = conf.triggerKey match {
      case None => true
      case Some(key) => ctx.request.getQueryString("key").contains(key)
    }
    ctx.request.theDomain.toLowerCase().equals(host) && ctx.request.relativeUri.startsWith(path) && keyMatch
  }

  override def handle(ctx: RequestSinkContext)(using env: Env, ec: ExecutionContext): Future[Result] = {
    val conf = KubernetesConfig.theConfig(ctx)
    val client = new KubernetesClient(conf, env)
    if (conf.crds) {
      val trigger = new AtomicBoolean(true)
      KubernetesCRDsJob.syncCRDs(conf, ctx.attrs, trigger.get()).andThen {
        case _ => trigger.set(false)
      }
    }
    if (conf.ingresses) {
      KubernetesIngressSyncJob.syncIngresses(conf, ctx.attrs)
    }
    Results.Ok(Json.obj("done" -> true)).future
  }
}*/

case class OtoAnnotationConfig(annotations: Map[String, String]) {
  def asSeqString(value: String): Seq[String]         = value.split(",").map(_.trim).toIndexedSeq
  def asMapString(value: String): Map[String, String] =
    value
      .split(",")
      .map(_.trim)
      .map { v =>
        val parts = v.split("=")
        (parts.head, parts.last)
      }
      .toMap
  def applyRoute(route: NgRoute): NgRoute = {
    // the raw one is merged last, on what the other ones changed
    val (raw, others) = annotations.toSeq.partition(_._1 == "ingress.otoroshi.io/raw")
    (others ++ raw)
      .filter {
        case (key, _) if key.startsWith("ingress.otoroshi.io/") => true
        case _                                                  => false
      }
      .map { case (key, value) =>
        (key.replace("ingress.otoroshi.io/", ""), value)
      }
      .foldLeft(route) { case (d, (key, value)) =>
        toCamelCase(key) match {
          case "raw"                             => {
            val raw     = Json.parse(value).as[JsObject]
            val current = d.json.as[JsObject]
            NgRoute.fromJsons(current.deepMerge(raw))
          }
          case "groups"                          => d.copy(groups = Seq(value))
          case "enabled"                         => d.copy(enabled = value.toBoolean)
          case "debugFlow"                       => d.copy(debugFlow = value.toBoolean)
          case "debug_flow"                      => d.copy(debugFlow = value.toBoolean)
          case "capture"                         => d.copy(capture = value.toBoolean)
          case "exportReporting"                 => d.copy(exportReporting = value.toBoolean)
          case "export_reporting"                => d.copy(exportReporting = value.toBoolean)
          case "backendRef"                      => d.copy(backendRef = value.some)
          case "backend_ref"                     => d.copy(backendRef = value.some)
          case "frontend.headers"                =>
            d.copy(frontend =
              d.frontend.copy(headers = value.parseJson.asOpt[Map[String, String]].getOrElse(Map.empty))
            )
          case "frontend.query"                  =>
            d.copy(frontend = d.frontend.copy(query = value.parseJson.asOpt[Map[String, String]].getOrElse(Map.empty)))
          case "frontend.methods"                =>
            d.copy(frontend = d.frontend.copy(methods = value.parseJson.asOpt[Seq[String]].getOrElse(Seq.empty).toSeq))
          case "frontend.stripPath"              => d.copy(frontend = d.frontend.copy(stripPath = value.toBoolean))
          case "frontend.exact"                  => d.copy(frontend = d.frontend.copy(exact = value.toBoolean))
          case "backend.rewrite"                 => d.copy(backend = d.backend.copy(rewrite = value.toBoolean))
          case "backend.loadBalancing"           =>
            d.copy(backend = d.backend.copy(loadBalancing = LoadBalancing.fromString(value)))
          case "backend.healthCheck"             =>
            d.copy(backend =
              d.backend.copy(healthCheck = Try(HealthCheck.format.reads(value.parseJson).asOpt).toOption.flatten)
            )
          case "backend.client"                  =>
            d.copy(backend =
              d.backend.copy(client =
                Try(NgClientConfig.format.reads(value.parseJson).asOpt).toOption.flatten.getOrElse(NgClientConfig())
              )
            )
          case str if str.startsWith("plugins-") =>
            // the route of a previous sync already has it
            val plugin = NgPluginInstance.readFrom(value.parseJson)
            if (d.plugins.slots.exists(_.json == plugin.json)) d else d.copy(plugins = d.plugins.add(plugin))
          case _                                 => d
        }
      }
  }
  //[REMOVE SERVICEDESC] def apply(desc: ServiceDescriptor): ServiceDescriptor = {
  //[REMOVE SERVICEDESC]   annotations
  //[REMOVE SERVICEDESC]     .filter {
  //[REMOVE SERVICEDESC]       case (key, _) if key.startsWith("ingress.otoroshi.io/") => true
  //[REMOVE SERVICEDESC]       case _                                                  => false
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .map { case (key, value) =>
  //[REMOVE SERVICEDESC]       (key.replace("ingress.otoroshi.io/", ""), value)
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .foldLeft(desc) { case (d, (key, value)) =>
  //[REMOVE SERVICEDESC]       toCamelCase(key) match {
  //[REMOVE SERVICEDESC]         case "raw"                     => {
  //[REMOVE SERVICEDESC]           val raw     = Json.parse(value).as[JsObject]
  //[REMOVE SERVICEDESC]           val current = desc.toJson.as[JsObject]
  //[REMOVE SERVICEDESC]           ServiceDescriptor.fromJsonSafe(current.deepMerge(raw)).get
  //[REMOVE SERVICEDESC]         }
  //[REMOVE SERVICEDESC]         case "group"                   => d.copy(groups = Seq(value))
  //[REMOVE SERVICEDESC]         case "groupId"                 => d.copy(groups = Seq(value))
  //[REMOVE SERVICEDESC]         case "groups"                  => d.copy(groups = value.split(",").map(_.trim).toSeq)
  //[REMOVE SERVICEDESC]         case "name"                    => d.copy(name = value)
  //[REMOVE SERVICEDESC]         // case "env" =>
  //[REMOVE SERVICEDESC]         // case "domain" =>
  //[REMOVE SERVICEDESC]         // case "subdomain" =>
  //[REMOVE SERVICEDESC]         case "targetsLoadBalancing"    =>
  //[REMOVE SERVICEDESC]           d.copy(targetsLoadBalancing = value match {
  //[REMOVE SERVICEDESC]             case "RoundRobin"       => RoundRobin
  //[REMOVE SERVICEDESC]             case "Random"           => Random
  //[REMOVE SERVICEDESC]             case "Sticky"           => Sticky
  //[REMOVE SERVICEDESC]             case "IpAddressHash"    => IpAddressHash
  //[REMOVE SERVICEDESC]             case "BestResponseTime" => BestResponseTime
  //[REMOVE SERVICEDESC]             case _                  => RoundRobin
  //[REMOVE SERVICEDESC]           })
  //[REMOVE SERVICEDESC]         // case "targets" =>
  //[REMOVE SERVICEDESC]         // case "root" =>
  //[REMOVE SERVICEDESC]         // case "matchingRoot" =>
  //[REMOVE SERVICEDESC]         case "stripPath"               => d.copy(stripPath = value.toBoolean)
  //[REMOVE SERVICEDESC]         // case "localHost" =>
  //[REMOVE SERVICEDESC]         // case "localScheme" =>
  //[REMOVE SERVICEDESC]         // case "redirectToLocal" =>
  //[REMOVE SERVICEDESC]         case "enabled"                 => d.copy(enabled = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "userFacing"              => d.copy(userFacing = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "privateApp"              => d.copy(privateApp = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "forceHttps"              => d.copy(forceHttps = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "maintenanceMode"         => d.copy(maintenanceMode = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "buildMode"               => d.copy(buildMode = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "strictlyPrivate"         => d.copy(strictlyPrivate = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "sendOtoroshiHeadersBack" => d.copy(sendOtoroshiHeadersBack = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "readOnly"                => d.copy(readOnly = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "xForwardedHeaders"       => d.copy(xForwardedHeaders = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "overrideHost"            => d.copy(overrideHost = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "allowHttp10"             => d.copy(allowHttp10 = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "logAnalyticsOnServer"    => d.copy(logAnalyticsOnServer = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "useAkkaHttpClient"       => d.copy(useAkkaHttpClient = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "useNewWSClient"          => d.copy(useNewWSClient = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "tcpUdpTunneling"         => d.copy(tcpUdpTunneling = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "detectApiKeySooner"      => d.copy(detectApiKeySooner = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "letsEncrypt"             => d.copy(letsEncrypt = value.toBoolean)
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC]         case _
  //[REMOVE SERVICEDESC]             if key.startsWith("secCom") || key == "enforceSecureCommunication"
  //[REMOVE SERVICEDESC]               || key == "sendInfoToken"
  //[REMOVE SERVICEDESC]               || key == "sendStateChallenge"
  //[REMOVE SERVICEDESC]               || key == "securityExcludedPatterns" =>
  //[REMOVE SERVICEDESC]           securityOptions(key, value, d)
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC]         case "publicPatterns"                     => d.copy(publicPatterns = asSeqString(value))
  //[REMOVE SERVICEDESC]         case "privatePatterns"                    => d.copy(privatePatterns = asSeqString(value))
  //[REMOVE SERVICEDESC]         case "additionalHeaders"                  => d.copy(additionalHeaders = asMapString(value))
  //[REMOVE SERVICEDESC]         case "additionalHeadersOut"               => d.copy(additionalHeadersOut = asMapString(value))
  //[REMOVE SERVICEDESC]         case "missingOnlyHeadersIn"               => d.copy(missingOnlyHeadersIn = asMapString(value))
  //[REMOVE SERVICEDESC]         case "missingOnlyHeadersOut"              => d.copy(missingOnlyHeadersOut = asMapString(value))
  //[REMOVE SERVICEDESC]         case "removeHeadersIn"                    => d.copy(removeHeadersIn = asSeqString(value))
  //[REMOVE SERVICEDESC]         case "removeHeadersOut"                   => d.copy(removeHeadersOut = asSeqString(value))
  //[REMOVE SERVICEDESC]         case "headersVerification"                => d.copy(headersVerification = asMapString(value))
  //[REMOVE SERVICEDESC]         case "matchingHeaders"                    => d.copy(matchingHeaders = asMapString(value))
  //[REMOVE SERVICEDESC]         case "ipFiltering.whitelist"              => d.copy(ipFiltering = d.ipFiltering.copy(whitelist = asSeqString(value)))
  //[REMOVE SERVICEDESC]         case "ipFiltering.blacklist"              => d.copy(ipFiltering = d.ipFiltering.copy(blacklist = asSeqString(value)))
  //[REMOVE SERVICEDESC]         case "api.exposeApi"                      => d.copy(api = d.api.copy(exposeApi = value.toBoolean))
  //[REMOVE SERVICEDESC]         case "api.openApiDescriptorUrl"           => d.copy(api = d.api.copy(openApiDescriptorUrl = value.some))
  //[REMOVE SERVICEDESC]         case "healthCheck.enabled"                => d.copy(healthCheck = d.healthCheck.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]         case "healthCheck.url"                    => d.copy(healthCheck = d.healthCheck.copy(url = value))
  //[REMOVE SERVICEDESC]         case _ if key.startsWith("clientConfig.") => clientConfigOptions(key, value, d)
  //[REMOVE SERVICEDESC]         case _ if key.startsWith("cors.")         => corsConfigOptions(key, value, d)
  //[REMOVE SERVICEDESC]         case _ if key.startsWith("gzip.")         => gzipConfigOptions(key, value, d)
  //[REMOVE SERVICEDESC]         // case "canary" =>
  //[REMOVE SERVICEDESC]         // case "metadata" =>
  //[REMOVE SERVICEDESC]         // case "chaosConfig" =>
  //[REMOVE SERVICEDESC]         case "jwtVerifier.ids"                    =>
  //[REMOVE SERVICEDESC]           d.copy(jwtVerifier = d.jwtVerifier.asInstanceOf[RefJwtVerifier].copy(ids = asSeqString(value)))
  //[REMOVE SERVICEDESC]         case "jwtVerifier.enabled"                =>
  //[REMOVE SERVICEDESC]           d.copy(jwtVerifier = d.jwtVerifier.asInstanceOf[RefJwtVerifier].copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]         case "jwtVerifier.excludedPatterns"       =>
  //[REMOVE SERVICEDESC]           d.copy(jwtVerifier = d.jwtVerifier.asInstanceOf[RefJwtVerifier].copy(excludedPatterns = asSeqString(value)))
  //[REMOVE SERVICEDESC]         case "authConfigRef"                      => d.copy(authConfigRef = value.some)
  //[REMOVE SERVICEDESC]         case "redirection.enabled"                => d.copy(redirection = d.redirection.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]         case "redirection.code"                   => d.copy(redirection = d.redirection.copy(code = value.toInt))
  //[REMOVE SERVICEDESC]         case "redirection.to"                     => d.copy(redirection = d.redirection.copy(to = value))
  //[REMOVE SERVICEDESC]         // case "clientValidatorRef" => d.copy(authConfigRef = value.some)
  //[REMOVE SERVICEDESC]         // case "transformerRefs" => d.copy(transformerRefs = asSeqString(value))
  //[REMOVE SERVICEDESC]         // case "transformerConfig" => d.copy(transformerConfig = Json.parse(value))
  //[REMOVE SERVICEDESC]         // case "accessValidator.enabled" => d.copy(accessValidator = d.accessValidator.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]         // case "accessValidator.excludedPatterns" => d.copy(accessValidator = d.accessValidator.copy(excludedPatterns = asSeqString(value)))
  //[REMOVE SERVICEDESC]         // case "accessValidator.refs" => d.copy(accessValidator = d.accessValidator.copy(refs = asSeqString(value)))
  //[REMOVE SERVICEDESC]         // case "accessValidator.config" => d.copy(accessValidator = d.accessValidator.copy(config = Json.parse(value)))
  //[REMOVE SERVICEDESC]         // case "preRouting.enabled" => d.copy(preRouting = d.preRouting.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]         // case "preRouting.excludedPatterns" => d.copy(preRouting = d.preRouting.copy(excludedPatterns = asSeqString(value)))
  //[REMOVE SERVICEDESC]         // case "preRouting.refs" => d.copy(preRouting = d.preRouting.copy(refs = asSeqString(value)))
  //[REMOVE SERVICEDESC]         // case "preRouting.config" => d.copy(preRouting = d.preRouting.copy(config = Json.parse(value)))
  //[REMOVE SERVICEDESC]         // case "thirdPartyApiKey" =>
  //[REMOVE SERVICEDESC]         // case "apiKeyConstraints" =>
  //[REMOVE SERVICEDESC]         // case "restrictions" =>
  //[REMOVE SERVICEDESC]         // case "hosts" => d.copy(hosts = asSeqString(value))
  //[REMOVE SERVICEDESC]         // case "paths" => d.copy(paths = asSeqString(value))
  //[REMOVE SERVICEDESC]         case "issueCert"                          => d.copy(issueCert = value.toBoolean)
  //[REMOVE SERVICEDESC]         case "issueCertCA"                        => d.copy(issueCertCA = value.some)
  //[REMOVE SERVICEDESC]         case _                                    => d
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC] }

  private def toCamelCase(key: String): String = {
    CaseFormat.LOWER_HYPHEN.to(CaseFormat.LOWER_CAMEL, key)
  }

  //[REMOVE SERVICEDESC] private def gzipConfigOptions(key: String, value: String, d: ServiceDescriptor): ServiceDescriptor =
  //[REMOVE SERVICEDESC]   key match {
  //[REMOVE SERVICEDESC]     case "gzip.enabled"          => d.copy(gzip = d.gzip.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]     case "gzip.excludedPatterns" => d.copy(gzip = d.gzip.copy(excludedPatterns = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "gzip.whiteList"        => d.copy(gzip = d.gzip.copy(whiteList = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "gzip.blackList"        => d.copy(gzip = d.gzip.copy(blackList = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "gzip.bufferSize"       => d.copy(gzip = d.gzip.copy(bufferSize = value.toInt))
  //[REMOVE SERVICEDESC]     case "gzip.chunkedThreshold" => d.copy(gzip = d.gzip.copy(chunkedThreshold = value.toInt))
  //[REMOVE SERVICEDESC]     case "gzip.compressionLevel" => d.copy(gzip = d.gzip.copy(compressionLevel = value.toInt))
  //[REMOVE SERVICEDESC]   }
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC] private def corsConfigOptions(key: String, value: String, d: ServiceDescriptor): ServiceDescriptor =
  //[REMOVE SERVICEDESC]   key match {
  //[REMOVE SERVICEDESC]     case "cors.enabled"          => d.copy(cors = d.cors.copy(enabled = value.toBoolean))
  //[REMOVE SERVICEDESC]     case "cors.allowOrigin"      => d.copy(cors = d.cors.copy(allowOrigin = value))
  //[REMOVE SERVICEDESC]     case "cors.exposeHeaders"    => d.copy(cors = d.cors.copy(exposeHeaders = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "cors.allowHeaders"     => d.copy(cors = d.cors.copy(allowHeaders = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "cors.allowMethods"     => d.copy(cors = d.cors.copy(allowMethods = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "cors.excludedPatterns" => d.copy(cors = d.cors.copy(excludedPatterns = asSeqString(value)))
  //[REMOVE SERVICEDESC]     case "cors.maxAge"           => d.copy(cors = d.cors.copy(maxAge = value.toInt.millis.some))
  //[REMOVE SERVICEDESC]     case "cors.allowCredentials" => d.copy(cors = d.cors.copy(allowCredentials = value.toBoolean))
  //[REMOVE SERVICEDESC]     case _                       => d
  //[REMOVE SERVICEDESC]   }
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC] private def clientConfigOptions(key: String, value: String, d: ServiceDescriptor): ServiceDescriptor =
  //[REMOVE SERVICEDESC]   key match {
  //[REMOVE SERVICEDESC]     case "clientConfig.useCircuitBreaker"    =>
  //[REMOVE SERVICEDESC]       d.copy(clientConfig = d.clientConfig.copy(useCircuitBreaker = value.toBoolean))
  //[REMOVE SERVICEDESC]     case "clientConfig.retries"              => d.copy(clientConfig = d.clientConfig.copy(retries = value.toInt))
  //[REMOVE SERVICEDESC]     case "clientConfig.maxErrors"            => d.copy(clientConfig = d.clientConfig.copy(maxErrors = value.toInt))
  //[REMOVE SERVICEDESC]     case "clientConfig.retryInitialDelay"    =>
  //[REMOVE SERVICEDESC]       d.copy(clientConfig = d.clientConfig.copy(retryInitialDelay = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.backoffFactor"        => d.copy(clientConfig = d.clientConfig.copy(backoffFactor = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.connectionTimeout"    =>
  //[REMOVE SERVICEDESC]       d.copy(clientConfig = d.clientConfig.copy(connectionTimeout = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.idleTimeout"          => d.copy(clientConfig = d.clientConfig.copy(idleTimeout = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.callAndStreamTimeout" =>
  //[REMOVE SERVICEDESC]       d.copy(clientConfig = d.clientConfig.copy(callAndStreamTimeout = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.callTimeout"          => d.copy(clientConfig = d.clientConfig.copy(callTimeout = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.globalTimeout"        => d.copy(clientConfig = d.clientConfig.copy(globalTimeout = value.toLong))
  //[REMOVE SERVICEDESC]     case "clientConfig.sampleInterval"       => d.copy(clientConfig = d.clientConfig.copy(sampleInterval = value.toLong))
  //[REMOVE SERVICEDESC]     case _                                   => d
  //[REMOVE SERVICEDESC]   }
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC] private def securityOptions(key: String, value: String, d: ServiceDescriptor): ServiceDescriptor =
  //[REMOVE SERVICEDESC]   key match {
  //[REMOVE SERVICEDESC]     case "enforceSecureCommunication"          => d.copy(enforceSecureCommunication = value.toBoolean)
  //[REMOVE SERVICEDESC]     case "sendInfoToken"                       => d.copy(sendInfoToken = value.toBoolean)
  //[REMOVE SERVICEDESC]     case "sendStateChallenge"                  => d.copy(sendStateChallenge = value.toBoolean)
  //[REMOVE SERVICEDESC]     case "secComHeaders.claimRequestName"      =>
  //[REMOVE SERVICEDESC]       d.copy(secComHeaders = d.secComHeaders.copy(claimRequestName = value.some))
  //[REMOVE SERVICEDESC]     case "secComHeaders.stateRequestName"      =>
  //[REMOVE SERVICEDESC]       d.copy(secComHeaders = d.secComHeaders.copy(stateRequestName = value.some))
  //[REMOVE SERVICEDESC]     case "secComHeaders.stateResponseName"     =>
  //[REMOVE SERVICEDESC]       d.copy(secComHeaders = d.secComHeaders.copy(stateResponseName = value.some))
  //[REMOVE SERVICEDESC]     case "secComTtl"                           => d.copy(secComTtl = value.toInt.millis)
  //[REMOVE SERVICEDESC]     case "secComVersion"                       => d.copy(secComVersion = SecComVersion.apply(value).getOrElse(SecComVersion.V2))
  //[REMOVE SERVICEDESC]     case "secComInfoTokenVersion"              =>
  //[REMOVE SERVICEDESC]       d.copy(secComInfoTokenVersion = SecComInfoTokenVersion.apply(value).getOrElse(SecComInfoTokenVersion.Latest))
  //[REMOVE SERVICEDESC]     case "secComExcludedPatterns"              => d.copy(secComExcludedPatterns = asSeqString(value))
  //[REMOVE SERVICEDESC]     case "secComSettings.size"                 =>
  //[REMOVE SERVICEDESC]       d.copy(secComSettings = d.secComSettings.asInstanceOf[HSAlgoSettings].copy(size = value.toInt))
  //[REMOVE SERVICEDESC]     case "secComSettings.secret"               =>
  //[REMOVE SERVICEDESC]       d.copy(secComSettings = d.secComSettings.asInstanceOf[HSAlgoSettings].copy(secret = value))
  //[REMOVE SERVICEDESC]     case "secComSettings.base64"               =>
  //[REMOVE SERVICEDESC]       d.copy(secComSettings = d.secComSettings.asInstanceOf[HSAlgoSettings].copy(base64 = value.toBoolean))
  //[REMOVE SERVICEDESC]     case "secComUseSameAlgo"                   => d.copy(secComUseSameAlgo = value.toBoolean)
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeOtoToBack.size"   =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeOtoToBack =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeOtoToBack.asInstanceOf[HSAlgoSettings].copy(size = value.toInt)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeOtoToBack.secret" =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeOtoToBack =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeOtoToBack.asInstanceOf[HSAlgoSettings].copy(secret = value)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeOtoToBack.base64" =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeOtoToBack =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeOtoToBack.asInstanceOf[HSAlgoSettings].copy(base64 = value.toBoolean)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeBackToOto.size"   =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeBackToOto =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeBackToOto.asInstanceOf[HSAlgoSettings].copy(size = value.toInt)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeBackToOto.secret" =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeBackToOto =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeBackToOto.asInstanceOf[HSAlgoSettings].copy(secret = value)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoChallengeBackToOto.base64" =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoChallengeBackToOto =
  //[REMOVE SERVICEDESC]         d.secComAlgoChallengeBackToOto.asInstanceOf[HSAlgoSettings].copy(base64 = value.toBoolean)
  //[REMOVE SERVICEDESC]       )
  //[REMOVE SERVICEDESC]     case "secComAlgoInfoToken.size"            =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoInfoToken = d.secComAlgoInfoToken.asInstanceOf[HSAlgoSettings].copy(size = value.toInt))
  //[REMOVE SERVICEDESC]     case "secComAlgoInfoToken.secret"          =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoInfoToken = d.secComAlgoInfoToken.asInstanceOf[HSAlgoSettings].copy(secret = value))
  //[REMOVE SERVICEDESC]     case "secComAlgoInfoToken.base64"          =>
  //[REMOVE SERVICEDESC]       d.copy(secComAlgoInfoToken = d.secComAlgoInfoToken.asInstanceOf[HSAlgoSettings].copy(base64 = value.toBoolean))
  //[REMOVE SERVICEDESC]     case "securityExcludedPatterns"            => d.copy(securityExcludedPatterns = asSeqString(value))
  //[REMOVE SERVICEDESC]     case _                                     => d
  //[REMOVE SERVICEDESC]   }
}

object KubernetesIngressSyncJob {

  private val logger        = Logger("otoroshi-plugins-kubernetes-ingress-sync")
  private val running       = new AtomicBoolean(false)
  private val shouldRunNext = new AtomicBoolean(false)

  private def shouldProcessIngress(
      ingressClasses: Seq[String],
      clusterIngressClasses: Seq[KubernetesIngressClass],
      ingressClassAnnotation: Option[String],
      ingressClassName: Option[String],
      conf: KubernetesConfig
  ): Boolean = {

    val defaultIngressController = clusterIngressClasses.find(_.isDefault).map { ic =>
      ic.controller match {
        case "otoroshi"                       => true
        case "otoroshi.io/ingress-controller" => true
        case clazz                            => ingressClasses.exists(c => RegexPool(c).matches(clazz))
      }
    }

    val fromIngressClazz: Option[Boolean] = ingressClassName
      .flatMap { cn =>
        clusterIngressClasses.find(_.name == cn)
      }
      .map { ic =>
        ic.controller match {
          case "otoroshi"                                     => true
          case "otoroshi.io/ingress-controller"               => true
          case _ if ingressClasses.contains("*")              => true
          case _ if defaultIngressController.getOrElse(false) => true
          case clazz                                          => ingressClasses.exists(c => RegexPool(c).matches(clazz))
        }
      }

    fromIngressClazz match {
      case Some(value) => value
      case None        =>
        ingressClassAnnotation match {
          case None if ingressClasses.contains("*") => true
          case Some("otoroshi")                     => true
          case Some(annotation)                     => ingressClasses.exists(c => RegexPool(c).matches(annotation))
          case _                                    => false
        }
    }
  }

  private def parseConfig(annotations: Map[String, String]): OtoAnnotationConfig = {
    OtoAnnotationConfig(annotations)
  }

  def syncIngresses(_conf: KubernetesConfig, attrs: TypedMap)(using env: Env, ec: ExecutionContext): Future[Unit] =
    env.metrics.withTimerAsync("otoroshi.plugins.kubernetes.ingresses.sync") {
      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      //[REMOVE SERVICEDESC] val syncedServiceDescriptors = new AtomicLong(0L)
      val _client                  = new KubernetesClient(_conf, env)
      if (running.compareAndSet(false, true)) {
        shouldRunNext.set(false)
        KubernetesCRDsJob
          .getNamespaces(_client, _conf)
          .flatMap { namespaces =>
            logger.info(s"otoroshi will sync ingresses for the following namespaces: [ ${namespaces.mkString(", ")} ]")
            val conf   = _conf.copy(namespaces = namespaces)
            val client = new KubernetesClient(conf, env)
            logger.info("sync certs ...")
            client.fetchCerts().flatMap { certs =>
              client.fetchIngressClasses().flatMap { clusterIngressClasses =>
                logger.info("fetch ingresses")
                client.fetchIngressesAndFilterLabels().flatMap { ingresses =>
                  logger.info("update ingresses")
                  // the oldest first: the id of a route belongs to the first ingress that has it
                  Source(ingresses.sortBy(_.createdAt).toList)
                    .mapAsync(1) { ingressRaw =>
                      if (
                        shouldProcessIngress(
                          conf.ingressClasses,
                          clusterIngressClasses,
                          ingressRaw.ingressClazz,
                          ingressRaw.ingressClassName,
                          conf
                        )
                      ) {
                        val otoroshiConfig = parseConfig(ingressRaw.annotations)
                        if (ingressRaw.isValid()) {
                          val certNames     = ingressRaw.ingress.spec.tls.map(_.secretName).map(_.toLowerCase)
                          val certsToImport = certs.filter(c => certNames.contains(c.name.toLowerCase()))
                          (ingressRaw.ingress.spec.backend match {
                            case Some(backend)
                                /*//[REMOVE SERVICEDESC] if otoroshiConfig.annotations.get("ingress.otoroshi.io/is-route").contains("true")*/ => {
                              backend.asRoute(ingressRaw.namespace, conf, otoroshiConfig, client, logger).flatMap {
                                case None        => ().future
                                case Some(route) => route.save()
                              }
                            }
                            //[REMOVE SERVICEDESC]case Some(backend) => {
                            //[REMOVE SERVICEDESC]  backend.asDescriptor(ingressRaw.namespace, conf, otoroshiConfig, client, logger).flatMap {
                            //[REMOVE SERVICEDESC]    case None       => ().future
                            //[REMOVE SERVICEDESC]    case Some(desc) =>
                            //[REMOVE SERVICEDESC]      syncedServiceDescriptors.incrementAndGet()
                            //[REMOVE SERVICEDESC]      desc.save()
                            //[REMOVE SERVICEDESC]  }
                            //[REMOVE SERVICEDESC]}
                            case None
                                /*//[REMOVE SERVICEDESC] if otoroshiConfig.annotations.get("ingress.otoroshi.io/is-route").contains("true")*/ => {
                              ingressRaw.updateIngressStatus(client).flatMap { _ =>
                                ingressRaw.asRoutes(conf, otoroshiConfig, client, logger).flatMap { routes =>
                                  Future.sequence(routes.map(_.save()))
                                }
                              }
                            }
                            //[REMOVE SERVICEDESC] case None          => {
                            //[REMOVE SERVICEDESC]   ingressRaw.updateIngressStatus(client).flatMap { _ =>
                            //[REMOVE SERVICEDESC]     ingressRaw.asDescriptors(conf, otoroshiConfig, client, logger).flatMap { descs =>
                            //[REMOVE SERVICEDESC]       Future.sequence(descs.map { c =>
                            //[REMOVE SERVICEDESC]         syncedServiceDescriptors.incrementAndGet()
                            //[REMOVE SERVICEDESC]         c.save()
                            //[REMOVE SERVICEDESC]       })
                            //[REMOVE SERVICEDESC]     }
                            //[REMOVE SERVICEDESC]   }
                            //[REMOVE SERVICEDESC] }
                          }) andThen { case _ =>
                            KubernetesCertSyncJob.importCerts(certsToImport)
                          }
                        } else {
                          ().future
                        }
                      } else {
                        ().future
                      }
                    }
                    .runWith(Sink.ignore)
                    .map(_ => ())
                    .flatMap { _ =>
                      val existingInKube = ingresses.flatMap { ingress =>
                        ingress.ingress.spec.rules.flatMap { rule =>
                          val host = rule.host.getOrElse("*")
                          rule.http.paths.map { path =>
                            val root = path.path.getOrElse("/")
                            (ingress.path, s"${ingress.namespace}-${ingress.name}-$host-$root".slugifyWithSlash)
                          }
                        }
                      }

                      env.datastores.routeDataStore.findAll().flatMap { routes =>
                        val toDelete = routes
                          .filter { service =>
                            service.metadata.get("otoroshi-provider").contains("kubernetes-ingress")
                          }
                          .map { service =>
                            val ingressId = service.metadata.getOrElse("kubernetes-ingress-id", "--")
                            (service.metadata.get(KubernetesIds.pathKey), ingressId, service.id, service.name)
                          }
                          .filterNot { case (ingressPath, ingressId, _, _) =>
                            existingInKube.exists { case (path, id) => id == ingressId && ingressPath.forall(_ == path) }
                          }
                        logger.info(s"Deleting services: ${toDelete.map(_._4).mkString(", ")}")
                        env.datastores.routeDataStore
                          .deleteByIds(toDelete.map(_._3))
                          .andThen { case Failure(e) =>
                            e.printStackTrace()
                          }
                          .map { _ =>
                            ()
                          }
                      }

                      //[REMOVE SERVICEDESC] env.datastores.serviceDescriptorDataStore.findAll().flatMap { services =>
                      //[REMOVE SERVICEDESC]   val toDelete = services
                      //[REMOVE SERVICEDESC]     .filter { service =>
                      //[REMOVE SERVICEDESC]       service.metadata.get("otoroshi-provider").contains("kubernetes-ingress")
                      //[REMOVE SERVICEDESC]     }
                      //[REMOVE SERVICEDESC]     .map { service =>
                      //[REMOVE SERVICEDESC]       (service.metadata.getOrElse("kubernetes-ingress-id", "--"), service.id, service.name)
                      //[REMOVE SERVICEDESC]     }
                      //[REMOVE SERVICEDESC]     .filterNot { case (ingressId, _, _) =>
                      //[REMOVE SERVICEDESC]       existingInKube.contains(ingressId)
                      //[REMOVE SERVICEDESC]     }
                      //[REMOVE SERVICEDESC]   logger.info(s"Deleting services: ${toDelete.map(_._3).mkString(", ")}")
                      //[REMOVE SERVICEDESC]   env.datastores.serviceDescriptorDataStore
                      //[REMOVE SERVICEDESC]     .deleteByIds(toDelete.map(_._2))
                      //[REMOVE SERVICEDESC]     .andThen { case Failure(e) =>
                      //[REMOVE SERVICEDESC]       e.printStackTrace()
                      //[REMOVE SERVICEDESC]     }
                      //[REMOVE SERVICEDESC]     .map { _ =>
                      //[REMOVE SERVICEDESC]       ()
                      //[REMOVE SERVICEDESC]     }
                      //[REMOVE SERVICEDESC] }
                    }
                }
              }
            }
          }
          .flatMap { _ =>
            logger.info("sync done !")
            //[REMOVE SERVICEDESC] warnAboutServiceDescriptorUsage(syncedServiceDescriptors)
            if (shouldRunNext.get()) {
              shouldRunNext.set(false)
              logger.info("restart job right now because sync was asked during sync ")
              syncIngresses(_conf, attrs)
            } else {
              ().future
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
        ().future
      }
    }

  private val callsCounter = new AtomicLong(0L)

  //[REMOVE SERVICEDESC] def warnAboutServiceDescriptorUsage(counter: AtomicLong)(using env: Env, ec: ExecutionContext): Unit = {
  //[REMOVE SERVICEDESC]   val count = counter.get()
  //[REMOVE SERVICEDESC]   if (count > 0) {
  //[REMOVE SERVICEDESC]     val calls = callsCounter.incrementAndGet()
  //[REMOVE SERVICEDESC]     if (calls == 1 || calls % 10 == 0) {
  //[REMOVE SERVICEDESC]       env.logger.warn("")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"-------------------------------------------------------------------------")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##                                                                     ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   It seems that you are still using Service Descriptors             ##")
  //[REMOVE SERVICEDESC]       env.logger.warn(s"##   through the Kubernetes Ingresses integration job.                 ##")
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
}

object KubernetesIngressToDescriptor {
  //[REMOVE SERVICEDESC] def asDescriptors(
  //[REMOVE SERVICEDESC]     obj: KubernetesIngress
  //[REMOVE SERVICEDESC] )(conf: KubernetesConfig, otoConfig: OtoAnnotationConfig, client: KubernetesClient, logger: Logger)(using
  //[REMOVE SERVICEDESC]     env: Env,
  //[REMOVE SERVICEDESC]     ec: ExecutionContext
  //[REMOVE SERVICEDESC] ): Future[Seq[ServiceDescriptor]] = {
  //[REMOVE SERVICEDESC]   val uid       = obj.uid
  //[REMOVE SERVICEDESC]   val name      = obj.name
  //[REMOVE SERVICEDESC]   val namespace = obj.namespace
  //[REMOVE SERVICEDESC]   val ingress   = obj.ingress
  //[REMOVE SERVICEDESC]   asDescriptors(uid, name, namespace, ingress, conf, otoConfig, client, logger)(using env, ec)
  //[REMOVE SERVICEDESC] }

  def asRoutes(
      obj: KubernetesIngress
  )(conf: KubernetesConfig, otoConfig: OtoAnnotationConfig, client: KubernetesClient, logger: Logger)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Seq[NgRoute]] = {
    val uid       = obj.uid
    val name      = obj.name
    val namespace = obj.namespace
    val ingress   = obj.ingress
    asRoutes(uid, name, namespace, ingress, conf, otoConfig, client, logger)(using env, ec)
  }

  //[REMOVE SERVICEDESC] def asDescriptors(
  //[REMOVE SERVICEDESC]     uid: String,
  //[REMOVE SERVICEDESC]     name: String,
  //[REMOVE SERVICEDESC]     namespace: String,
  //[REMOVE SERVICEDESC]     ingress: IngressSupport.NetworkingV1beta1IngressItem,
  //[REMOVE SERVICEDESC]     conf: KubernetesConfig,
  //[REMOVE SERVICEDESC]     otoConfig: OtoAnnotationConfig,
  //[REMOVE SERVICEDESC]     client: KubernetesClient,
  //[REMOVE SERVICEDESC]     logger: Logger
  //[REMOVE SERVICEDESC] )(using env: Env, ec: ExecutionContext): Future[Seq[ServiceDescriptor]] = {
  //[REMOVE SERVICEDESC]   implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
  //[REMOVE SERVICEDESC]   Source(ingress.spec.rules.flatMap(r => r.http.paths.map(p => (r, p))).toList)
  //[REMOVE SERVICEDESC]     .mapAsync(1) {
  //[REMOVE SERVICEDESC]       case (rule, path) => {
  //[REMOVE SERVICEDESC]         client.fetchService(namespace, path.backend.serviceName).flatMap {
  //[REMOVE SERVICEDESC]           case None              =>
  //[REMOVE SERVICEDESC]             logger.info(s"Service ${path.backend.serviceName} not found on namespace $namespace")
  //[REMOVE SERVICEDESC]             None.future
  //[REMOVE SERVICEDESC]           case Some(kubeService) =>
  //[REMOVE SERVICEDESC]             client.fetchEndpoint(namespace, path.backend.serviceName).flatMap { kubeEndpointOpt =>
  //[REMOVE SERVICEDESC]               val id = ("kubernetes-service-" + namespace + "-" + name + "-" + rule.host.getOrElse(
  //[REMOVE SERVICEDESC]                 "wildcard"
  //[REMOVE SERVICEDESC]               ) + path.path.filterNot(_ == "/").map(v => "-" + v).getOrElse("")).slugifyWithSlash
  //[REMOVE SERVICEDESC]
  //[REMOVE SERVICEDESC]               val serviceName                    = kubeService.name
  //[REMOVE SERVICEDESC]               val serviceType                    = (kubeService.raw \ "spec" \ "type").as[String]
  //[REMOVE SERVICEDESC]               val maybePortSpec: Option[JsValue] =
  //[REMOVE SERVICEDESC]                 (kubeService.raw \ "spec" \ "ports").as[JsArray].value.toSeq.find { value =>
  //[REMOVE SERVICEDESC]                   path.backend.servicePort match {
  //[REMOVE SERVICEDESC]                     case IntOrString(Some(v), _) => (value \ "port").asOpt[Int].contains(v)
  //[REMOVE SERVICEDESC]                     case IntOrString(_, Some(v)) => (value \ "name").asOpt[String].contains(v)
  //[REMOVE SERVICEDESC]                     case _                       => false
  //[REMOVE SERVICEDESC]                   }
  //[REMOVE SERVICEDESC]                 }
  //[REMOVE SERVICEDESC]               maybePortSpec match {
  //[REMOVE SERVICEDESC]                 case None           =>
  //[REMOVE SERVICEDESC]                   logger.info(s"Service port not found")
  //[REMOVE SERVICEDESC]                   None.future
  //[REMOVE SERVICEDESC]                 case Some(portSpec) => {
  //[REMOVE SERVICEDESC]                   val portName             = (portSpec \ "name").as[String]
  //[REMOVE SERVICEDESC]                   val portValue            = (portSpec \ "port").as[Int]
  //[REMOVE SERVICEDESC]                   val protocol             = if (portValue == 443 || portName == "https") "https" else "http"
  //[REMOVE SERVICEDESC]                   val targets: Seq[Target] = serviceType match {
  //[REMOVE SERVICEDESC]                     case "ExternalName" =>
  //[REMOVE SERVICEDESC]                       val serviceExternalName = (kubeService.raw \ "spec" \ "externalName").as[String]
  //[REMOVE SERVICEDESC]                       Seq(Target(s"$serviceExternalName:$portValue", protocol))
  //[REMOVE SERVICEDESC]                     case _              =>
  //[REMOVE SERVICEDESC]                       kubeEndpointOpt match {
  //[REMOVE SERVICEDESC]                         case None               =>
  //[REMOVE SERVICEDESC]                           serviceType match {
  //[REMOVE SERVICEDESC]                             case "ClusterIP"    =>
  //[REMOVE SERVICEDESC]                               val serviceIp = (kubeService.raw \ "spec" \ "clusterIP").as[String]
  //[REMOVE SERVICEDESC]                               Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
  //[REMOVE SERVICEDESC]                             case "NodePort"     =>
  //[REMOVE SERVICEDESC]                               val serviceIp =
  //[REMOVE SERVICEDESC]                                 (kubeService.raw \ "spec" \ "clusterIP").as[String] // TODO: does it actually work ?
  //[REMOVE SERVICEDESC]                               Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
  //[REMOVE SERVICEDESC]                             case "LoadBalancer" =>
  //[REMOVE SERVICEDESC]                               val serviceIp =
  //[REMOVE SERVICEDESC]                                 (kubeService.raw \ "spec" \ "clusterIP").as[String] // TODO: does it actually work ?
  //[REMOVE SERVICEDESC]                               Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
  //[REMOVE SERVICEDESC]                             case _              => Seq.empty
  //[REMOVE SERVICEDESC]                           }
  //[REMOVE SERVICEDESC]                         case Some(kubeEndpoint) => {
  //[REMOVE SERVICEDESC]                           val subsets = (kubeEndpoint.raw \ "subsets").as[JsArray].value.toSeq
  //[REMOVE SERVICEDESC]                           if (subsets.isEmpty) {
  //[REMOVE SERVICEDESC]                             Seq.empty
  //[REMOVE SERVICEDESC]                           } else {
  //[REMOVE SERVICEDESC]                             subsets.flatMap { subset =>
  //[REMOVE SERVICEDESC]                               val endpointPort: Int = (subset \ "ports")
  //[REMOVE SERVICEDESC]                                 .as[JsArray]
  //[REMOVE SERVICEDESC]                                 .value.toSeq
  //[REMOVE SERVICEDESC]                                 .find { port =>
  //[REMOVE SERVICEDESC]                                   (port \ "name").as[String] == portName
  //[REMOVE SERVICEDESC]                                 }
  //[REMOVE SERVICEDESC]                                 .map(v => (v \ "port").as[Int])
  //[REMOVE SERVICEDESC]                                 .getOrElse(80)
  //[REMOVE SERVICEDESC]                               val endpointProtocol  =
  //[REMOVE SERVICEDESC]                                 if (endpointPort == 443 || portName == "https") "https" else "http"
  //[REMOVE SERVICEDESC]                               val addresses         = (subset \ "addresses").asOpt[JsArray].map(_.value).getOrElse(Seq.empty).toSeq
  //[REMOVE SERVICEDESC]                               addresses.map { address =>
  //[REMOVE SERVICEDESC]                                 val serviceIp = (address \ "ip").as[String]
  //[REMOVE SERVICEDESC]                                 Target(s"$serviceName:$endpointPort", endpointProtocol, ipAddress = Some(serviceIp))
  //[REMOVE SERVICEDESC]                               }
  //[REMOVE SERVICEDESC]                             }
  //[REMOVE SERVICEDESC]                           }
  //[REMOVE SERVICEDESC]                         }
  //[REMOVE SERVICEDESC]                       }
  //[REMOVE SERVICEDESC]                   }
  //[REMOVE SERVICEDESC]                   env.datastores.serviceDescriptorDataStore
  //[REMOVE SERVICEDESC]                     .findById(id)
  //[REMOVE SERVICEDESC]                     .map {
  //[REMOVE SERVICEDESC]                       case None       => ("create", env.datastores.serviceDescriptorDataStore.initiateNewDescriptor())
  //[REMOVE SERVICEDESC]                       case Some(desc) => ("update", desc)
  //[REMOVE SERVICEDESC]                     }
  //[REMOVE SERVICEDESC]                     .map { case (action, desc) =>
  //[REMOVE SERVICEDESC]                       val creationDate: String =
  //[REMOVE SERVICEDESC]                         if (action == "create") DateTime.now().toString
  //[REMOVE SERVICEDESC]                         else desc.metadata.getOrElse("created-at", DateTime.now().toString)
  //[REMOVE SERVICEDESC]                       val newDesc              = desc.copy(
  //[REMOVE SERVICEDESC]                         id = id,
  //[REMOVE SERVICEDESC]                         groups = Seq(conf.defaultGroup),
  //[REMOVE SERVICEDESC]                         name = "kubernetes - " + name + " - " + rule.host.getOrElse("*") + " - " + path.path
  //[REMOVE SERVICEDESC]                           .getOrElse("/"),
  //[REMOVE SERVICEDESC]                         env = "prod",
  //[REMOVE SERVICEDESC]                         domain = "otoroshi.internal.kube.cluster",
  //[REMOVE SERVICEDESC]                         subdomain = id,
  //[REMOVE SERVICEDESC]                         targets = targets,
  //[REMOVE SERVICEDESC]                         root = path.path.getOrElse("/"),
  //[REMOVE SERVICEDESC]                         matchingRoot = path.path,
  //[REMOVE SERVICEDESC]                         hosts = Seq(rule.host.getOrElse("*")),
  //[REMOVE SERVICEDESC]                         paths = path.path.toSeq,
  //[REMOVE SERVICEDESC]                         publicPatterns = Seq("/.*"),
  //[REMOVE SERVICEDESC]                         useAkkaHttpClient = true,
  //[REMOVE SERVICEDESC]                         metadata = Map(
  //[REMOVE SERVICEDESC]                           "otoroshi-provider"     -> "kubernetes-ingress",
  //[REMOVE SERVICEDESC]                           "created-at"            -> creationDate,
  //[REMOVE SERVICEDESC]                           "updated-at"            -> DateTime.now().toString,
  //[REMOVE SERVICEDESC]                           "kubernetes-name"       -> name,
  //[REMOVE SERVICEDESC]                           "kubernetes-namespace"  -> namespace,
  //[REMOVE SERVICEDESC]                           "kubernetes-path"       -> s"$namespace/$name",
  //[REMOVE SERVICEDESC]                           "kubernetes-ingress-id" -> s"$namespace-$name-${rule.host.getOrElse("*")}-${path.path
  //[REMOVE SERVICEDESC]                             .getOrElse("/")}".slugifyWithSlash,
  //[REMOVE SERVICEDESC]                           "kubernetes-uid"        -> uid
  //[REMOVE SERVICEDESC]                         )
  //[REMOVE SERVICEDESC]                       )
  //[REMOVE SERVICEDESC]                       action match {
  //[REMOVE SERVICEDESC]                         case "create" =>
  //[REMOVE SERVICEDESC]                           logger.info(s"""Creating service "${newDesc.name}" from "$namespace/$name"""")
  //[REMOVE SERVICEDESC]                         case "update" =>
  //[REMOVE SERVICEDESC]                           logger.info(s"""Updating service "${newDesc.name}" from "$namespace/$name"""")
  //[REMOVE SERVICEDESC]                         case _        =>
  //[REMOVE SERVICEDESC]                       }
  //[REMOVE SERVICEDESC]                       newDesc
  //[REMOVE SERVICEDESC]                     }
  //[REMOVE SERVICEDESC]                     .map { desc =>
  //[REMOVE SERVICEDESC]                       otoConfig.apply(desc).some
  //[REMOVE SERVICEDESC]                     }
  //[REMOVE SERVICEDESC]                 }
  //[REMOVE SERVICEDESC]               }
  //[REMOVE SERVICEDESC]             }
  //[REMOVE SERVICEDESC]         }
  //[REMOVE SERVICEDESC]       }
  //[REMOVE SERVICEDESC]     }
  //[REMOVE SERVICEDESC]     .runWith(Sink.seq)
  //[REMOVE SERVICEDESC]     .map(_.flatten)
  //[REMOVE SERVICEDESC] }

  def asRoutes(
      uid: String,
      name: String,
      namespace: String,
      ingress: IngressSupport.NetworkingV1beta1IngressItem,
      conf: KubernetesConfig,
      otoConfig: OtoAnnotationConfig,
      client: KubernetesClient,
      logger: Logger
  )(using env: Env, ec: ExecutionContext): Future[Seq[NgRoute]] = {
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    Source(ingress.spec.rules.flatMap(r => r.http.paths.map(p => (r, p))).toList)
      .mapAsync(1) {
        case (rule, path) => {
          client.fetchService(namespace, path.backend.serviceName).flatMap {
            case None              =>
              logger.info(s"Service ${path.backend.serviceName} not found on namespace $namespace")
              None.future
            case Some(kubeService) =>
              client.fetchEndpoint(namespace, path.backend.serviceName).flatMap { kubeEndpointOpt =>
                val id = ("kubernetes-service-" + namespace + "-" + name + "-" + rule.host.getOrElse(
                  "wildcard"
                ) + path.path.filterNot(_ == "/").map(v => "-" + v).getOrElse("")).slugifyWithSlash

                val serviceName                    = kubeService.name
                val serviceType                    = (kubeService.raw \ "spec" \ "type").as[String]
                val maybePortSpec: Option[JsValue] =
                  (kubeService.raw \ "spec" \ "ports").as[JsArray].value.toSeq.find { value =>
                    path.backend.servicePort match {
                      case IntOrString(Some(v), _) => (value \ "port").asOpt[Int].contains(v)
                      case IntOrString(_, Some(v)) => (value \ "name").asOpt[String].contains(v)
                      case _                       => false
                    }
                  }
                maybePortSpec match {
                  case None           =>
                    logger.info(s"Service port not found")
                    None.future
                  case Some(portSpec) => {
                    val portName             = (portSpec \ "name").as[String]
                    val portValue            = (portSpec \ "port").as[Int]
                    val protocol             = if (portValue == 443 || portName == "https") "https" else "http"
                    val targets: Seq[Target] = serviceType match {
                      case "ExternalName" =>
                        val serviceExternalName = (kubeService.raw \ "spec" \ "externalName").as[String]
                        Seq(Target(s"$serviceExternalName:$portValue", protocol))
                      case _              =>
                        kubeEndpointOpt match {
                          case None               =>
                            serviceType match {
                              case "ClusterIP"    =>
                                val serviceIp = (kubeService.raw \ "spec" \ "clusterIP").as[String]
                                Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
                              case "NodePort"     =>
                                val serviceIp =
                                  (kubeService.raw \ "spec" \ "clusterIP").as[String] // TODO: does it actually work ?
                                Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
                              case "LoadBalancer" =>
                                val serviceIp =
                                  (kubeService.raw \ "spec" \ "clusterIP").as[String] // TODO: does it actually work ?
                                Seq(Target(s"$serviceName:$portValue", protocol, ipAddress = Some(serviceIp)))
                              case _              => Seq.empty
                            }
                          case Some(kubeEndpoint) => {
                            val subsets = (kubeEndpoint.raw \ "subsets").as[JsArray].value.toSeq
                            if (subsets.isEmpty) {
                              Seq.empty
                            } else {
                              subsets.flatMap { subset =>
                                val endpointPort: Int = (subset \ "ports")
                                  .as[JsArray]
                                  .value.toSeq
                                  .find { port =>
                                    (port \ "name").as[String] == portName
                                  }
                                  .map(v => (v \ "port").as[Int])
                                  .getOrElse(80)
                                val endpointProtocol  =
                                  if (endpointPort == 443 || portName == "https") "https" else "http"
                                val addresses         = (subset \ "addresses").asOpt[JsArray].map(_.value).getOrElse(Seq.empty).toSeq
                                addresses.map { address =>
                                  val serviceIp = (address \ "ip").as[String]
                                  Target(s"$serviceName:$endpointPort", endpointProtocol, ipAddress = Some(serviceIp))
                                }
                              }
                            }
                          }
                        }
                    }
                    env.datastores.routeDataStore
                      .findById(id)
                      .map {
                        case None        => ("create", env.datastores.routeDataStore.template())
                        case Some(route) => ("update", route)
                      }
                      .map { case (action, route) =>
                        val creationDate: String =
                          if (action == "create") DateTime.now().toString
                          else route.metadata.getOrElse("created-at", DateTime.now().toString)
                        val newRoute             = route.copy(
                          id = id,
                          groups = Seq(conf.defaultGroup),
                          name = "kubernetes - " + name + " - " + rule.host.getOrElse("*") + " - " + path.path
                            .getOrElse("/"),
                          frontend = NgFrontend(
                            domains = Seq(NgDomainAndPath(rule.host.getOrElse("*") + path.path.getOrElse(""))),
                            headers = Map.empty,
                            cookies = Map.empty,
                            query = Map.empty,
                            methods = Seq.empty,
                            stripPath = true,
                            exact = false
                          ),
                          backend = NgBackend(
                            targets = targets.map(t => NgTarget.fromTarget(t)),
                            root = path.path.getOrElse("/"),
                            rewrite = false,
                            loadBalancing = RoundRobin,
                            healthCheck = None,
                            client = NgClientConfig()
                          ),
                          metadata = Map(
                            "otoroshi-provider"     -> "kubernetes-ingress",
                            "created-at"            -> creationDate,
                            "updated-at"            -> DateTime.now().toString,
                            "kubernetes-name"       -> name,
                            "kubernetes-namespace"  -> namespace,
                            "kubernetes-path"       -> s"$namespace/$name",
                            "kubernetes-ingress-id" -> s"$namespace-$name-${rule.host.getOrElse("*")}-${path.path
                              .getOrElse("/")}".slugifyWithSlash,
                            "kubernetes-uid"        -> uid
                          )
                        )
                        action match {
                          case "create" =>
                            logger.info(s"""Creating route "${newRoute.name}" from "$namespace/$name"""")
                          case "update" =>
                            logger.info(s"""Updating route "${newRoute.name}" from "$namespace/$name"""")
                          case _        =>
                        }
                        newRoute
                      }
                      .flatMap { desc =>
                        val customized = otoConfig.applyRoute(desc)
                        // the metadata of the sync say which ingress the route comes from, the annotations keep them
                        val newRoute   = customized.copy(metadata = customized.metadata ++ desc.metadata)
                        withItsIdentity(newRoute, desc, s"$namespace/$name", conf, logger)
                          .flatMap(route => unlessHeldByAnother(route, s"$namespace/$name", logger))
                      }
                  }
                }
              }
          }
        }
      }
      .runWith(Sink.seq)
      .map(_.flatten)
  }

  // the id and the location of the route of an ingress are not the ones its raw annotation says, unless a setting allows
  // it. a route that already has the id of the annotation keeps it, with the location it has
  private def withItsIdentity(
      route: NgRoute,
      generated: NgRoute,
      path: String,
      conf: KubernetesConfig,
      logger: Logger
  )(using env: Env, ec: ExecutionContext): Future[NgRoute] = {
    if (conf.ingressRawAnnotationIdentity || (route.id == generated.id && route.location == generated.location)) {
      route.vfuture
    } else {
      def ignored(kept: NgRoute): NgRoute = {
        logger.warn(
          s"the raw annotation of the ingress $path cannot choose the id or the location of its route, '${kept.id}' in '${kept.location.tenant.value}' (see 'ingressRawAnnotationIdentity')"
        )
        kept
      }
      val stored                          =
        if (route.id == generated.id) None.vfuture else env.datastores.routeDataStore.findById(route.id)
      stored.map {
        case Some(former) if isFromIngress(former, path) => ignored(route.copy(location = former.location))
        case _                                           => ignored(route.copy(id = generated.id, location = generated.location))
      }
    }
  }

  private def isFromIngress(route: NgRoute, path: String): Boolean =
    route.metadata.get("otoroshi-provider").contains("kubernetes-ingress") &&
      route.metadata.get(KubernetesIds.pathKey).forall(_ == path)

  // the route of an ingress, unless its id is the one of a route that does not come from this ingress
  private def unlessHeldByAnother(route: NgRoute, path: String, logger: Logger)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[NgRoute]] = {
    env.datastores.routeDataStore.findById(route.id).map {
      case None                                        => route.some
      case Some(stored) if isFromIngress(stored, path) => route.some
      case Some(stored)                                =>
        val holder = stored.metadata.getOrElse(KubernetesIds.pathKey, "(not from kubernetes)")
        logger.error(KubernetesIds.refusal(route.id, path, holder))
        None
    }
  }

  def serviceToTargetsSync(
      kubeService: KubernetesService,
      kubeEndpointOpt: Option[KubernetesEndpoint],
      port: IntOrString,
      template: JsObject,
      client: KubernetesClient,
      logger: Logger
  ): Seq[Target] = {
    val templateTarget                 = Target.format.reads(template ++ Json.obj("host" -> "--")).get
    val serviceType                    = (kubeService.raw \ "spec" \ "type").as[String]
    val serviceName                    = kubeService.name
    val serviceNamespace               = kubeService.namespace
    val maybePortSpec: Option[JsValue] = (kubeService.raw \ "spec" \ "ports").as[JsArray].value.toSeq.find { value =>
      port match {
        case IntOrString(Some(v), _) => (value \ "port").asOpt[Int].contains(v)
        case IntOrString(_, Some(v)) => (value \ "name").asOpt[String].contains(v)
        case _                       => false
      }
    }
    maybePortSpec match {
      case None           =>
        logger.info(s"Service port not found")
        Seq.empty
      case Some(portSpec) => {
        val portName  = (portSpec \ "name").as[String]
        val portValue = (portSpec \ "port").as[Int]
        val protocol  = if (portValue == 443 || portName == "https") "https" else "http"
        serviceType match {
          case "ExternalName" =>
            val serviceExternalName = (kubeService.raw \ "spec" \ "externalName").as[String]
            Seq(templateTarget.copy(host = s"$serviceExternalName:$portValue", scheme = protocol))
          case _              =>
            kubeEndpointOpt match {
              case None               =>
                serviceType match {
                  case "ClusterIP"    =>
                    val serviceIp = (kubeService.raw \ "spec" \ "clusterIP").asOpt[String]
                    Seq(
                      templateTarget.copy(
                        host = s"$serviceName.$serviceNamespace.svc.${client.config.clusterDomain}:$portValue",
                        scheme = protocol,
                        ipAddress = serviceIp
                      )
                    )
                  case "NodePort"     =>
                    val serviceIp = (kubeService.raw \ "spec" \ "clusterIP").asOpt[String]
                    Seq(
                      templateTarget.copy(
                        host = s"$serviceName.$serviceNamespace.svc.${client.config.clusterDomain}:$portValue",
                        scheme = protocol,
                        ipAddress = serviceIp
                      )
                    )
                  case "LoadBalancer" =>
                    val serviceIp = (kubeService.raw \ "spec" \ "clusterIP").asOpt[String]
                    Seq(
                      templateTarget.copy(
                        host = s"$serviceName.$serviceNamespace.svc.${client.config.clusterDomain}:$portValue",
                        scheme = protocol,
                        ipAddress = serviceIp
                      )
                    )
                  case _              => Seq.empty
                }
              case Some(kubeEndpoint) => {
                val subsets = (kubeEndpoint.raw \ "subsets").as[JsArray].value.toSeq
                if (subsets.isEmpty) {
                  Seq.empty
                } else {
                  subsets.flatMap { subset =>
                    val endpointPort: Int = (subset \ "ports")
                      .as[JsArray]
                      .value.toSeq
                      .find { port =>
                        (port \ "name").as[String] == portName
                      }
                      .map(v => (v \ "port").as[Int])
                      .getOrElse(80)
                    val endpointProtocol  = if (endpointPort == 443 || portName == "https") "https" else "http"
                    val addresses         = (subset \ "addresses").asOpt[JsArray].map(_.value).getOrElse(Seq.empty).toSeq
                    addresses.map { address =>
                      val serviceIp = (address \ "ip").as[String]
                      templateTarget.copy(
                        host = s"$serviceName.$serviceNamespace.svc.${client.config.clusterDomain}:$endpointPort",
                        scheme = endpointProtocol,
                        ipAddress = Some(serviceIp)
                      )
                    }
                  }
                }
              }
            }
        }
      }
    }
  }

  def serviceToTargets(
      namespace: String,
      name: String,
      port: IntOrString,
      template: JsObject,
      client: KubernetesClient,
      logger: Logger
  )(using ec: ExecutionContext, env: Env): Future[Seq[Target]] = {
    client.fetchService(namespace, name).flatMap {
      case None              =>
        logger.info(s"Service $name not found on namespace $namespace")
        Seq.empty.future
      case Some(kubeService) =>
        client.fetchEndpoint(namespace, name).map { kubeEndpointOpt =>
          serviceToTargetsSync(kubeService, kubeEndpointOpt, port, template, client, logger)
        }
    }
  }
}

object IngressSupport {

  object IntOrString {
    val reader = new Reads[IntOrString] {
      override def reads(json: JsValue): JsResult[IntOrString] =
        Try(
          json
            .asOpt[Int]
            .map(v => IntOrString(v.some, None))
            .orElse(json.asOpt[String].map(v => IntOrString(None, v.some)))
            .get
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class IntOrString(value: Option[Int], nameRef: Option[String]) {
    def actualValue(): Int =
      (value, nameRef) match {
        case (Some(v), _) => v
        case (_, Some(v)) => v.toInt
        case _            => 8080 // yeah !
      }
  }

  object NetworkingV1beta1Ingress {
    val reader = new Reads[NetworkingV1beta1Ingress] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1Ingress] =
        Try(
          NetworkingV1beta1Ingress(
            apiVersion = (json \ "apiVersion").as[String],
            kind = (json \ "kind").as[String],
            metadata = (json \ "metadata").as(using V1ObjectMeta.reader),
            spec = (json \ "spec").as(using NetworkingV1beta1IngressSpec.reader),
            status = (json \ "status").as(using NetworkingV1beta1IngressStatus.reader)
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1Ingress(
      apiVersion: String,
      kind: String,
      metadata: V1ObjectMeta,
      spec: NetworkingV1beta1IngressSpec,
      status: NetworkingV1beta1IngressStatus
  )

  object NetworkingV1beta1IngressItem {
    val reader = new Reads[NetworkingV1beta1IngressItem] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressItem] =
        Try(
          NetworkingV1beta1IngressItem(
            // metadata = (json \ "metadata").as(V1ObjectMeta.reader),
            spec = (json \ "spec").as(using NetworkingV1beta1IngressSpec.reader),
            status = (json \ "status").as(using NetworkingV1beta1IngressStatus.reader)
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressItem(spec: NetworkingV1beta1IngressSpec, status: NetworkingV1beta1IngressStatus)

  object NetworkingV1beta1IngressBackend {
    val reader = new Reads[NetworkingV1beta1IngressBackend] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressBackend] =
        Try(
          (json \ "service").asOpt[JsValue] match {
            // networking.k8s.io/v1 shape: { "service": { "name": "...", "port": { "number": 80 } | { "name": "http" } } }
            case Some(service) =>
              val port = service \ "port"
              NetworkingV1beta1IngressBackend(
                serviceName = (service \ "name").as[String],
                servicePort = (port \ "number")
                  .asOpt[Int]
                  .map(n => IntOrString(n.some, None))
                  .getOrElse(IntOrString(None, (port \ "name").asOpt[String]))
              )
            // legacy networking.k8s.io/v1beta1 shape: { "serviceName": "...", "servicePort": 80 | "http" }
            case None          =>
              NetworkingV1beta1IngressBackend(
                serviceName = (json \ "serviceName").as[String],
                servicePort = (json \ "servicePort").as(using IntOrString.reader)
              )
          }
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressBackend(serviceName: String, servicePort: IntOrString) {
    //[REMOVE SERVICEDESC]def asDescriptor(
    //[REMOVE SERVICEDESC]    namespace: String,
    //[REMOVE SERVICEDESC]    conf: KubernetesConfig,
    //[REMOVE SERVICEDESC]    otoConfig: OtoAnnotationConfig,
    //[REMOVE SERVICEDESC]    client: KubernetesClient,
    //[REMOVE SERVICEDESC]    logger: Logger
    //[REMOVE SERVICEDESC])(using env: Env, ec: ExecutionContext): Future[Option[ServiceDescriptor]] = {
    //[REMOVE SERVICEDESC]  val ingress = IngressSupport.NetworkingV1beta1IngressItem(
    //[REMOVE SERVICEDESC]    spec = NetworkingV1beta1IngressSpec(
    //[REMOVE SERVICEDESC]      backend = None,
    //[REMOVE SERVICEDESC]      rules = Seq(
    //[REMOVE SERVICEDESC]        NetworkingV1beta1IngressRule(
    //[REMOVE SERVICEDESC]          host = "*".some,
    //[REMOVE SERVICEDESC]          http = NetworkingV1beta1HTTPIngressRuleValue.apply(
    //[REMOVE SERVICEDESC]            Seq(
    //[REMOVE SERVICEDESC]              NetworkingV1beta1HTTPIngressPath(
    //[REMOVE SERVICEDESC]                backend = this,
    //[REMOVE SERVICEDESC]                path = "/".some
    //[REMOVE SERVICEDESC]              )
    //[REMOVE SERVICEDESC]            )
    //[REMOVE SERVICEDESC]          )
    //[REMOVE SERVICEDESC]        )
    //[REMOVE SERVICEDESC]      ),
    //[REMOVE SERVICEDESC]      tls = Seq.empty
    //[REMOVE SERVICEDESC]    ),
    //[REMOVE SERVICEDESC]    status = NetworkingV1beta1IngressStatus(V1LoadBalancerStatus(Seq.empty))
    //[REMOVE SERVICEDESC]  )
    //[REMOVE SERVICEDESC]  KubernetesIngressToDescriptor
    //[REMOVE SERVICEDESC]    .asDescriptors("default-backend", "default-backend", namespace, ingress, conf, otoConfig, client, logger)(using
    //[REMOVE SERVICEDESC]      env,
    //[REMOVE SERVICEDESC]      ec
    //[REMOVE SERVICEDESC]    )
    //[REMOVE SERVICEDESC]    .map(_.headOption)
    //[REMOVE SERVICEDESC]}
    def asRoute(
        namespace: String,
        conf: KubernetesConfig,
        otoConfig: OtoAnnotationConfig,
        client: KubernetesClient,
        logger: Logger
    )(using env: Env, ec: ExecutionContext): Future[Option[NgRoute]] = {
      val ingress = IngressSupport.NetworkingV1beta1IngressItem(
        spec = NetworkingV1beta1IngressSpec(
          backend = None,
          rules = Seq(
            NetworkingV1beta1IngressRule(
              host = "*".some,
              http = NetworkingV1beta1HTTPIngressRuleValue.apply(
                Seq(
                  NetworkingV1beta1HTTPIngressPath(
                    backend = this,
                    path = "/".some
                  )
                )
              )
            )
          ),
          tls = Seq.empty
        ),
        status = NetworkingV1beta1IngressStatus(V1LoadBalancerStatus(Seq.empty))
      )
      KubernetesIngressToDescriptor
        .asRoutes("default-backend", "default-backend", namespace, ingress, conf, otoConfig, client, logger)(using 
          env,
          ec
        )
        .map(_.headOption)
    }
  }

  object NetworkingV1beta1IngressRule {
    val reader = new Reads[NetworkingV1beta1IngressRule] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressRule] =
        Try(
          NetworkingV1beta1IngressRule(
            host = (json \ "host").asOpt[String],
            http = (json \ "http").as(using NetworkingV1beta1HTTPIngressRuleValue.reader)
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressRule(host: Option[String], http: NetworkingV1beta1HTTPIngressRuleValue)

  object NetworkingV1beta1IngressSpec {
    val reader = new Reads[NetworkingV1beta1IngressSpec] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressSpec] =
        Try(
          NetworkingV1beta1IngressSpec(
            backend = (json \ "backend").asOpt(using NetworkingV1beta1IngressBackend.reader),
            rules = (json \ "rules").asOpt(using Reads.seq(using NetworkingV1beta1IngressRule.reader)).getOrElse(Seq.empty).toSeq,
            tls = (json \ "tls").asOpt(using Reads.seq(using NetworkingV1beta1IngressTLS.reader)).getOrElse(Seq.empty).toSeq
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressSpec(
      backend: Option[NetworkingV1beta1IngressBackend],
      rules: Seq[NetworkingV1beta1IngressRule],
      tls: Seq[NetworkingV1beta1IngressTLS]
  )

  object NetworkingV1beta1IngressList {
    val reader = new Reads[NetworkingV1beta1IngressList] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressList] =
        Try(
          NetworkingV1beta1IngressList(
            apiVersion = (json \ "apiVersion").as[String],
            items = (json \ "items").as(using Reads.seq(using NetworkingV1beta1Ingress.reader)),
            kind = (json \ "kind").as[String]
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressList(apiVersion: String, items: Seq[NetworkingV1beta1Ingress], kind: String)

  object NetworkingV1beta1IngressStatus {
    val reader = new Reads[NetworkingV1beta1IngressStatus] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressStatus] =
        Try(
          NetworkingV1beta1IngressStatus(
            loadBalancer = (json \ "loadBalancer").as(using V1LoadBalancerStatus.reader)
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressStatus(loadBalancer: V1LoadBalancerStatus)

  object NetworkingV1beta1IngressTLS {
    val reader = new Reads[NetworkingV1beta1IngressTLS] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1IngressTLS] =
        Try(
          NetworkingV1beta1IngressTLS(
            secretName = (json \ "secretName").as[String],
            hosts = (json \ "hosts").as(using Reads.seq[String])
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1IngressTLS(hosts: Seq[String], secretName: String)

  object NetworkingV1beta1HTTPIngressPath {
    val reader = new Reads[NetworkingV1beta1HTTPIngressPath] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1HTTPIngressPath] =
        Try(
          NetworkingV1beta1HTTPIngressPath(
            backend = (json \ "backend").as(using NetworkingV1beta1IngressBackend.reader),
            path = (json \ "path").asOpt[String]
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1HTTPIngressPath(backend: NetworkingV1beta1IngressBackend, path: Option[String])

  object NetworkingV1beta1HTTPIngressRuleValue {
    val reader = new Reads[NetworkingV1beta1HTTPIngressRuleValue] {
      override def reads(json: JsValue): JsResult[NetworkingV1beta1HTTPIngressRuleValue] =
        Try(
          NetworkingV1beta1HTTPIngressRuleValue(
            paths = (json \ "paths").as(using Reads.seq(using NetworkingV1beta1HTTPIngressPath.reader))
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class NetworkingV1beta1HTTPIngressRuleValue(paths: Seq[NetworkingV1beta1HTTPIngressPath])

  object V1LoadBalancerStatus {
    val reader = new Reads[V1LoadBalancerStatus] {
      override def reads(json: JsValue): JsResult[V1LoadBalancerStatus] =
        Try(
          V1LoadBalancerStatus(
            ingress = (json \ "ingress").as(using Reads.seq(using V1LoadBalancerIngress.reader))
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class V1LoadBalancerStatus(ingress: Seq[V1LoadBalancerIngress])

  object V1ObjectMeta {
    val reader = new Reads[V1ObjectMeta] {
      override def reads(json: JsValue): JsResult[V1ObjectMeta] =
        Try(
          V1ObjectMeta(
            annotations = (json \ "annotations").as[Map[String, String]],
            clusterName = (json \ "clusterName").asOpt[String],
            creationTimestamp = new DateTime((json \ "creationTimestamp").as[Long]),
            deletionGracePeriodSeconds = (json \ "deletionGracePeriodSeconds").as[Long],
            deletionTimestamp = new DateTime((json \ "deletionTimestamp").as[Long]),
            finalizers = (json \ "finalizers").as[Seq[String]],
            generateName = (json \ "generateName").as[String],
            generation = (json \ "generation").as[Long],
            labels = (json \ "labels").as[Map[String, String]],
            name = (json \ "name").as[String],
            namespace = (json \ "namespace").as[String],
            ownerReferences = (json \ "ownerReferences").as(using Reads.seq(using V1OwnerReference.reader)),
            resourceVersion = (json \ "resourceVersion").as[String],
            selfLink = (json \ "selfLink").as[String],
            uid = (json \ "uid").as[String]
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class V1ObjectMeta(
      annotations: Map[String, String],
      clusterName: Option[String],
      creationTimestamp: DateTime,
      deletionGracePeriodSeconds: Long,
      deletionTimestamp: DateTime,
      finalizers: Seq[String],
      generateName: String,
      generation: Long,
      labels: Map[String, String],
      name: String,
      namespace: String,
      ownerReferences: Seq[V1OwnerReference],
      resourceVersion: String,
      selfLink: String,
      uid: String
  )

  object V1OwnerReference {
    val reader = new Reads[V1OwnerReference] {
      override def reads(json: JsValue): JsResult[V1OwnerReference] =
        Try(
          V1OwnerReference(
            apiVersion = (json \ "apiVersion").as[String],
            blockOwnerDeletion = (json \ "blockOwnerDeletion").as[Boolean],
            controller = (json \ "controller").as[Boolean],
            kind = (json \ "kind").as[String],
            name = (json \ "name").as[String],
            uid = (json \ "uid").as[String]
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class V1OwnerReference(
      apiVersion: String,
      blockOwnerDeletion: Boolean,
      controller: Boolean,
      kind: String,
      name: String,
      uid: String
  )

  object V1LoadBalancerIngress {
    val reader = new Reads[V1LoadBalancerIngress] {
      override def reads(json: JsValue): JsResult[V1LoadBalancerIngress] =
        Try(
          V1LoadBalancerIngress(
            hostname = (json \ "hostname").asOpt[String],
            ip = (json \ "ip").asOpt[String]
          )
        ) match {
          case Failure(e) => JsError(e.getMessage)
          case Success(v) => JsSuccess(v)
        }
    }
  }

  case class V1LoadBalancerIngress(hostname: Option[String], ip: Option[String])

}
