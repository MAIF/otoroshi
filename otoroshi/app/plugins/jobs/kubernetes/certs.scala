package otoroshi.plugins.jobs.kubernetes

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import otoroshi.env.Env
import otoroshi.next.plugins.api.NgPluginCategory
import otoroshi.script.*
import otoroshi.utils.RegexPool
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.{JsObject, Json}
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.*

object KubernetesCertSyncJob {

  private val logger        = Logger("otoroshi-plugins-kubernetes-cert-sync")
  private val running       = new AtomicBoolean(false)
  private val shouldRunNext = new AtomicBoolean(false)

  def importCerts(certs: Seq[KubernetesCertSecret])(using env: Env, ec: ExecutionContext): Future[Unit] = {

    val hashs = DynamicSSLEngineProvider.certificates.map { case (_, value) =>
      (value.contentHash, value)
    }

    def certIdOf(cert: KubernetesCertSecret): String =
      s"kubernetes-certs-import-${cert.namespace}-${cert.name}".slugifyWithSlash

    val importedCerts = certs.filterNot(_.isOtoCert)
    val holders       = KubernetesIds.holders(
      importedCerts.map(cert => KubernetesIdClaim(certIdOf(cert), cert.path, cert.createdAt)),
      Map.empty
    )

    // the secret this certificate comes from, when it is another one with the same id
    def heldByAnother(cert: KubernetesCertSecret, stored: Option[Cert]): Option[String] =
      stored
        .flatMap(_.entityMetadata.get(KubernetesIds.pathKey))
        .orElse(holders.get(certIdOf(cert)))
        .filter(_ != cert.path)

    Future
      .sequence(importedCerts.map { cert =>
        cert.cert match {
          case None        => ().future
          case Some(found) => {
            val certId  = certIdOf(cert)
            val newCert = found.copy(id = certId).enrich()
            env.datastores.certificatesDataStore.findById(certId).flatMap {
              case stored if heldByAnother(cert, stored).isDefined                       =>
                logger.error(KubernetesIds.refusal(certId, cert.path, heldByAnother(cert, stored).getOrElse("--")))
                ().future
              case Some(existingCert) if existingCert.contentHash == newCert.contentHash => ().future
              case Some(existingCert) if existingCert.contentHash != newCert.contentHash =>
                hashs.get(newCert.contentHash) match {
                  case None if newCert.expired => ().future
                  case None                    =>
                    logger.info(s"updating cert. ${cert.namespace} - ${cert.name}")
                    newCert
                      .copy(entityMetadata =
                        newCert.entityMetadata ++ Map(
                          "otoroshi-provider"    -> "kubernetes-certs",
                          "kubernetes-name"      -> cert.name,
                          "kubernetes-namespace" -> cert.namespace,
                          "kubernetes-path"      -> s"${cert.namespace}/${cert.name}",
                          "kubernetes-uid"       -> cert.uid
                        )
                      )
                      .save()
                      .map(_ => ())
                  case Some(_)                 => ().future
                }
              case _ =>
                hashs.get(newCert.contentHash) match {
                  case None if newCert.expired => ().future
                  case None =>
                    logger.info(s"importing cert. ${cert.namespace} - ${cert.name}")
                    newCert
                      .copy(entityMetadata =
                        newCert.entityMetadata ++ Map(
                          "otoroshi-provider" -> "kubernetes-certs",
                          "kubernetes-name" -> cert.name,
                          "kubernetes-namespace" -> cert.namespace,
                          "kubernetes-path" -> s"${cert.namespace}/${cert.name}",
                          "kubernetes-uid" -> cert.uid
                        )
                      )
                      .save()
                      .map(_ => ())
                  case Some(_) => ().future
                }
            }
          }
        }
      })
      .map(_ => ())
  }

  def deleteOutOfSyncCerts(
      currentCerts: Seq[KubernetesCertSecret],
      onlyIn: Option[Seq[String]] = None
  )(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val paths = currentCerts.map(c => s"${c.namespace}/${c.name}")
    env.datastores.certificatesDataStore.findAll().flatMap { certs =>
      val ids = certs
        .filter(c => c.entityMetadata.get("otoroshi-provider") == "kubernetes-certs".some)
        .filter(c => KubernetesIds.isIn(onlyIn, c.entityMetadata))
        .filterNot(c => paths.contains(c.entityMetadata.get("kubernetes-path").get))
        .map(_.id)
      env.datastores.certificatesDataStore.deleteByIds(ids).map(_ => ())
    }
  }

  // onlyIn: the namespaces of a partial sync, that leaves the certificates of the other ones as they are
  def syncKubernetesSecretsToOtoroshiCerts(
      client: KubernetesClient,
      jobRunning: => Boolean,
      onlyIn: Option[Seq[String]] = None
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] =
    env.metrics.withTimerAsync("otoroshi.plugins.kubernetes.kube-certs.sync") {
      if (!jobRunning) {
        shouldRunNext.set(false)
        running.set(false)
      }
      if (jobRunning && running.compareAndSet(false, true)) {
        shouldRunNext.set(false)
        logger.info("fetching certs")
        client
          .fetchCertsAndFilterLabels()
          .flatMap { certs =>
            logger.info("importing new certs")
            importCerts(certs).flatMap { _ =>
              logger.info("deleting outdated certs")
              deleteOutOfSyncCerts(certs, onlyIn)
            }
          }
          .flatMap { _ =>
            logger.info("certs sync done !")
            if (shouldRunNext.get()) {
              shouldRunNext.set(false)
              logger.info("restart job right now because sync was asked during sync ")
              syncKubernetesSecretsToOtoroshiCerts(client, jobRunning, onlyIn)
            } else {
              ().future
            }
          }
          .andThen { case e =>
            running.set(false)
          }
      } else {
        logger.info("Job already running, scheduling after ")
        shouldRunNext.set(true)
        ().future
      }
    }

  // the secrets of the exported certificates are in the namespace of otoroshi, where they are created, or in the ones of
  // the configuration
  private def isExportNamespace(namespace: String, conf: KubernetesConfig): Boolean =
    namespace == conf.otoroshiNamespace || conf.certsExportNamespaces.exists(p => RegexPool(p).matches(namespace))

  // these namespaces are not always some of the synced ones
  private def exportClient(client: KubernetesClient)(using env: Env): KubernetesClient = {
    val conf = client.config
    if (conf.namespaces.contains("*")) client
    else {
      val named = conf.otoroshiNamespace +: conf.certsExportNamespaces.filterNot(_.contains("*"))
      new KubernetesClient(conf.copy(namespaces = (conf.namespaces ++ named).distinct), env)
    }
  }

  def syncOtoroshiCertToKubernetesSecrets(client: KubernetesClient, jobRunning: => Boolean)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Unit] =
    env.metrics.withTimerAsync("otoroshi.plugins.kubernetes.oto-certs.sync") {

      import otoroshi.ssl.SSLImplicits.*

      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      if (!jobRunning) {
        shouldRunNext.set(false)
        running.set(false)
      }
      if (jobRunning && running.compareAndSet(false, true)) {
        shouldRunNext.set(false)
        val conf = client.config
        env.datastores.certificatesDataStore.findAll().flatMap { certs =>
          exportClient(client).fetchCerts().flatMap { kubeCertsRaw =>
            val (kubeCerts, elsewhere) = kubeCertsRaw
              .filter(_.metaKind.contains("job/cert"))
              .partition(c => isExportNamespace(c.namespace, conf))
            // anyone who writes secrets there can make one that looks like the ones of this job
            if (elsewhere.nonEmpty)
              logger.warn(
                s"the secrets ${elsewhere.map(_.path).mkString(", ")} are not updated anymore, their namespace is not one of the exported certificates (see 'certsExportNamespaces')"
              )
            val (exported, kept)       = certs.partition(c => conf.certsExportAuthorities || (!c.ca && !c.keypair))
            val former                 = kubeCerts.filter(s => kept.exists(c => s.metaId.contains(c.id)))
            if (former.nonEmpty)
              logger.warn(
                s"the secrets ${former.map(_.path).mkString(", ")} are not updated anymore, they hold an authority or a key pair (see 'certsExportAuthorities')"
              )
            for {
              _ <- Source(exported.toList)
                     .mapAsync(1) { cert =>
                       kubeCerts.find(c => c.metaId.contains(cert.id)) match {
                         case None    =>
                           client.createSecret(
                             conf.otoroshiNamespace,
                             cert.name.slugifyWithSlash,
                             "kubernetes.io/tls",
                             Json.obj(
                               "tls.crt"      -> cert.chain.base64,
                               "tls.key"      -> cert.privateKey.base64,
                               "cert.crt"     -> cert.certificates.head.asPem.base64,
                               "ca-chain.crt" -> cert.certificates.tail.map(_.asPem).mkString("\n\n").base64,
                               "ca.crt"       -> cert.certificates.last.asPem.base64
                             ),
                             "job/cert",
                             cert.id
                           )
                         case Some(c) =>
                           client.updateSecret(
                             c.namespace,
                             c.name,
                             "kubernetes.io/tls",
                             Json.obj(
                               "tls.crt"      -> cert.chain.base64,
                               "tls.key"      -> cert.privateKey.base64,
                               "cert.crt"     -> cert.certificates.head.asPem.base64,
                               "ca-chain.crt" -> cert.certificates.tail.map(_.asPem).mkString("\n\n").base64,
                               "ca.crt"       -> cert.certificates.last.asPem.base64
                             ),
                             "job/cert",
                             cert.id
                           )
                       }
                     }
                     .runWith(Sink.ignore)
              _ <- Source(kubeCerts.toList)
                     .mapAsync(1) { cert =>
                       certs.find(c => cert.metaId.contains(c.id)) match {
                         case None         => client.deleteSecret(cert.namespace, cert.name)
                         case Some(secret) => FastFuture.successful(())
                       }
                     }
                     .runWith(Sink.ignore)
            } yield ()
          }
        }
      } else {
        logger.info("Job already running, scheduling after ")
        shouldRunNext.set(true)
        ().future
      }
    }
}

class KubernetesToOtoroshiCertSyncJob extends Job {

  private val logger           = Logger("otoroshi-plugins-kubernetes-to-otoroshi-certs-job")
  private val stopCommand      = new AtomicBoolean(false)
  private val watchCommand     = new AtomicBoolean(false)
  private val lastWatchStopped = new AtomicBoolean(true)
  private val lastWatchSync    = new AtomicLong(0L)

  override def uniqueId: JobId = JobId("io.otoroshi.plugins.jobs.kubernetes.KubernetesToOtoroshiCertSyncJob")

  override def name: String = "Kubernetes to Otoroshi certs. synchronizer"

  override def defaultConfig: Option[JsObject] = KubernetesConfig.defaultConfig.some

  override def configFlow: Seq[String] = KubernetesConfig.configFlow

  override def configSchema: Option[JsObject] = KubernetesConfig.configSchema

  override def description: Option[String] =
    Some(
      s"""This plugin syncs. TLS secrets from Kubernetes to Otoroshi
         |
         |```json
         |${Json.prettyPrint(defaultConfig.get)}
         |```
      """.stripMargin
    )

  override def jobVisibility: JobVisibility = JobVisibility.UserLand

  override def kind: JobKind = JobKind.ScheduledEvery

  override def starting: JobStarting = JobStarting.FromConfiguration

  override def instantiation(ctx: JobContext, env: Env): JobInstantiation =
    JobInstantiation.OneInstancePerOtoroshiCluster

  override def initialDelay(ctx: JobContext, env: Env): Option[FiniteDuration] = 5.seconds.some

  override def interval(ctx: JobContext, env: Env): Option[FiniteDuration] = 60.seconds.some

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
    handleWatch(config, ctx)
    ().future
  }

  override def jobStop(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    stopCommand.set(true)
    watchCommand.set(false)
    lastWatchStopped.set(true)
    ().future
  }

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val conf   = KubernetesConfig.theConfig(ctx)
    val client = new KubernetesClient(conf, env)
    logger.info("Running kubernetes to otoroshi certs. sync ...")
    handleWatch(conf, ctx)
    getNamespaces(client, conf).flatMap { namespaces =>
      val nsClient = new KubernetesClient(conf.copy(namespaces = namespaces), env)
      KubernetesCertSyncJob.syncKubernetesSecretsToOtoroshiCerts(nsClient, !stopCommand.get())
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
          val nsClient = new KubernetesClient(conf.copy(namespaces = nses), env)
          client
            .watchKubeResources(nses, Seq("secrets", "endpoints"), conf.watchTimeoutSeconds, !watchCommand.get())
            .map(group => (nsClient, group))
        }
      source
        .takeWhile(_ => !watchCommand.get())
        .filterNot(_._2.isEmpty)
        .alsoTo(Sink.onComplete { case _ =>
          lastWatchStopped.set(true)
        })
        .runWith(Sink.foreach { case (nsClient, group) =>
          val now = System.currentTimeMillis()
          if ((lastWatchSync.get() + (conf.watchGracePeriodSeconds * 1000L)) < now) { // 10 sec
            if (logger.isDebugEnabled) logger.debug(s"sync triggered by a group of ${group.size} events")
            KubernetesCertSyncJob.syncKubernetesSecretsToOtoroshiCerts(nsClient, !stopCommand.get())
          }
        })
    } else if (!config.watch) {
      logger.info("stopping namespaces watch")
      watchCommand.set(false)
    } else {
      logger.info(s"watching already ...")
    }
  }

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Integrations)
}

class OtoroshiToKubernetesCertSyncJob extends Job {

  private val logger      = Logger("otoroshi-plugins-otoroshi-certs-to-kubernetes-secrets-job")
  private val stopCommand = new AtomicBoolean(false)

  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Integrations)

  override def uniqueId: JobId = JobId("io.otoroshi.plugins.jobs.kubernetes.OtoroshiCertToKubernetesSecretsSyncJob")

  override def name: String = "Otoroshi certs. to Kubernetes secrets synchronizer"

  override def defaultConfig: Option[JsObject] = KubernetesConfig.defaultConfig.some

  override def configFlow: Seq[String] = KubernetesConfig.configFlow

  override def configSchema: Option[JsObject] = KubernetesConfig.configSchema

  override def description: Option[String] =
    Some(
      s"""This plugin syncs. Otoroshi certs to Kubernetes TLS secrets
         |
         |```json
         |${Json.prettyPrint(defaultConfig.get)}
         |```
      """.stripMargin
    )

  override def jobVisibility: JobVisibility = JobVisibility.UserLand

  override def kind: JobKind = JobKind.ScheduledEvery

  override def starting: JobStarting = JobStarting.FromConfiguration

  override def instantiation(ctx: JobContext, env: Env): JobInstantiation =
    JobInstantiation.OneInstancePerOtoroshiCluster

  override def initialDelay(ctx: JobContext, env: Env): Option[FiniteDuration] = 5.seconds.some

  override def interval(ctx: JobContext, env: Env): Option[FiniteDuration] = 60.seconds.some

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
    ().future
  }

  override def jobStop(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    stopCommand.set(true)
    ().future
  }

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val conf   = KubernetesConfig.theConfig(ctx)
    val client = new KubernetesClient(conf, env)
    logger.info("Running otoroshi certs. to kubernetes ssecrets  sync ...")
    KubernetesCertSyncJob.syncOtoroshiCertToKubernetesSecrets(client, !stopCommand.get())
  }
}
