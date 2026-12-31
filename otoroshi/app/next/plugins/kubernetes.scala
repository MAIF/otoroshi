package otoroshi.next.plugins

import org.apache.pekko.stream.Materializer
import otoroshi.env.Env
import otoroshi.next.plugins.api.{
  BackendCallResponse,
  NgBackendCall,
  NgPluginCategory,
  NgPluginConfig,
  NgPluginFlag,
  NgPluginHttpResponse,
  NgPluginVisibility,
  NgStep,
  NgbBackendCallContext
}
import otoroshi.next.proxy.NgProxyEngineError
import otoroshi.plugins.jobs.kubernetes.{KubernetesCRDsJob, KubernetesClient, KubernetesConfig}
import otoroshi.script.JobContext
import otoroshi.security.IdGenerator
import otoroshi.utils.TypedMap
import otoroshi.utils.config.ConfigUtils
import otoroshi.utils.syntax.implicits.{BetterJsValue, BetterSyntax}
import play.api.libs.json.{Format, JsError, JsObject, JsResult, JsString, JsSuccess, JsValue, Json}
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case class KubernetesNamespaceScanConfig(namespaces: Seq[String] = Seq.empty) extends NgPluginConfig {
  override def json: JsValue = Json.obj("namespaces" -> namespaces)
}

object KubernetesNamespaceScanConfig {
  val fmt = new Format[KubernetesNamespaceScanConfig] {
    override def reads(json: JsValue): JsResult[KubernetesNamespaceScanConfig] = {
      Try {
        KubernetesNamespaceScanConfig(
          namespaces = json.select("namespaces").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(s) => JsSuccess(s)
      }
    }
    override def writes(o: KubernetesNamespaceScanConfig): JsValue = o.json
  }
}

class KubernetesNamespaceScanBackend extends NgBackendCall {
  override def steps: Seq[NgStep]                = Seq(NgStep.CallBackend)
  override def flags: Seq[NgPluginFlag]          = Seq(NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess, NgPluginFlag.CpuIntensive)
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Integrations)
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean            = true
  override def core: Boolean                     = true
  override def useDelegates: Boolean             = false

  override def name: String                = "Kubernetes Namespace Scanner"
  override def description: Option[String] =
    "Triggers Kubernetes CRD controller to scan specified namespaces".some

  override def defaultConfigObject: Option[NgPluginConfig] =
    KubernetesNamespaceScanConfig().some

  override def callBackend(
      ctx: NgbBackendCallContext,
      delegates: () => Future[Either[NgProxyEngineError, BackendCallResponse]]
  )(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    val scanConfig = ctx
      .cachedConfig(internalName)(KubernetesNamespaceScanConfig.fmt)
      .getOrElse(KubernetesNamespaceScanConfig())

    if (scanConfig.namespaces.isEmpty) {
      BackendCallResponse(
        NgPluginHttpResponse.fromResult(
          Results.BadRequest(Json.obj("error" -> "no namespaces to scan"))
        ),
        None
      ).rightf
    } else {
      val jobCtx    = createJobContext(env)
      val k8sConfig = KubernetesConfig.theConfig(jobCtx)

      scan(k8sConfig, jobCtx, scanConfig.namespaces)
    }
  }

  // scans the namespaces of the plugin that the kubernetes jobs can read, and leaves the entities of the others alone
  def scan(k8sConfig: KubernetesConfig, jobCtx: JobContext, asked: Seq[String])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    new KubernetesClient(k8sConfig, env).fetchSyncedNamespaces().flatMap { synced =>
      val namespaces = namespacesToScan(asked, synced)
      val ignored    = asked.filterNot(ns => ns == "*" || namespaces.contains(ns))
      if (namespaces.isEmpty) {
        BackendCallResponse(
          NgPluginHttpResponse.fromResult(
            Results.BadRequest(
              Json.obj("error" -> "none of the namespaces to scan is in the kubernetes configuration of otoroshi")
            )
          ),
          None
        ).rightf
      } else {
        initializeKubernetesResources(k8sConfig, jobCtx)

        syncNamespaces(k8sConfig, jobCtx, namespaces, ignored)
      }
    }
  }

  // the namespaces of the plugin among the ones the kubernetes jobs read
  private def namespacesToScan(asked: Seq[String], synced: Seq[String]): Seq[String] = {
    if (asked.contains("*")) synced
    else if (synced.contains("*")) asked
    else asked.filter(synced.contains)
  }

  private def createJobContext(env: Env): JobContext = {
    JobContext(
      snowflake = IdGenerator.uuid,
      attrs = TypedMap.empty,
      globalConfig = ConfigUtils.mergeOpt(
        env.datastores.globalConfigDataStore.latestSafe.map(_.scripts.jobConfig).getOrElse(Json.obj()),
        env.datastores.globalConfigDataStore.latestSafe.map(_.plugins.config)
      ),
      actorSystem = env.otoroshiActorSystem,
      scheduler = env.otoroshiActorSystem.scheduler
    )
  }

  private def initializeKubernetesResources(k8sConfig: KubernetesConfig, jobCtx: JobContext)(using
      env: Env,
      ec: ExecutionContext
  ): Unit = {
    KubernetesCRDsJob.patchCoreDnsConfig(k8sConfig, jobCtx)
    KubernetesCRDsJob.patchKubeDnsConfig(k8sConfig, jobCtx)
    KubernetesCRDsJob.patchOpenshiftDnsOperatorConfig(k8sConfig, jobCtx)
    KubernetesCRDsJob.patchValidatingAdmissionWebhook(k8sConfig, jobCtx)
    KubernetesCRDsJob.patchMutatingAdmissionWebhook(k8sConfig, jobCtx)
    KubernetesCRDsJob.createWebhookCerts(k8sConfig, jobCtx)
    KubernetesCRDsJob.createMeshCerts(k8sConfig, jobCtx)
  }

  private def syncNamespaces(
      k8sConfig: KubernetesConfig,
      jobCtx: JobContext,
      namespaces: Seq[String],
      ignored: Seq[String]
  )(using ec: ExecutionContext, env: Env): Future[Either[NgProxyEngineError, BackendCallResponse]] = {
    KubernetesCRDsJob
      .syncCRDs(
        k8sConfig,
        jobCtx.attrs,
        jobRunning = true,
        namespaces = namespaces.some,
        verboseLogging = true
      )
      .map { syncReport =>
        BackendCallResponse(
          NgPluginHttpResponse.fromResult(
            Results
              .Ok(
                syncReport
                  .map(_.toJson)
                  .getOrElse(Json.obj("result" -> "done"))
                  .as[JsObject]
                  .applyOnIf(ignored.nonEmpty)(_ ++ Json.obj("ignored_namespaces" -> ignored))
              )
          ),
          None
        ).right
      }
  }
}
