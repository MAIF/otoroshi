package otoroshi.events

import org.apache.pekko.Done
import org.apache.pekko.actor.{Actor, Props}
import org.apache.pekko.http.scaladsl.model.{ContentType, ContentTypes}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.connectors.s3.scaladsl.S3
import org.apache.pekko.stream.connectors.s3.*
import org.apache.pekko.stream.scaladsl.{Keep, Sink, Source, SourceQueueWithComplete}
import org.apache.pekko.stream.{Attributes, OverflowStrategy, QueueOfferResult}
import com.sksamuel.pulsar4s.Producer
import com.spotify.metrics.core.MetricId
import io.netty.channel.ChannelOption
import io.netty.channel.unix.DomainSocketAddress
import io.netty.handler.ssl.SslContextBuilder
import io.opentelemetry.api.logs.Severity
import io.otoroshi.wasm4s.scaladsl.*
import io.vertx.sqlclient.internal.ArrayTuple
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory
import jakarta.jms.ConnectionFactory
import jakarta.jms.Destination
import jakarta.jms.JMSContext
import jakarta.jms.JMSProducer
import jakarta.jms.Message
import jakarta.jms.Session
import jakarta.jms.TextMessage
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.DataExporter.DefaultDataExporter
import otoroshi.events.impl.{ElasticWritesAnalytics, WebHookAnalytics}
import otoroshi.metrics.opentelemetry.{OpenTelemetryMeter, OtlpSettings}
import otoroshi.models.*
import otoroshi.next.events.TrafficCaptureEvent
import otoroshi.next.plugins.FakeWasmContext
import otoroshi.next.plugins.api.{NgPlugin, NgPluginCategory, NgPluginConfig, NgPluginVisibility, NgStep}
import otoroshi.next.proxy.NgProxyStateLoaderJob
import otoroshi.next.workflow.{Node, WorkflowAdminExtension}
import otoroshi.script.*
import otoroshi.security.IdGenerator
import otoroshi.ssl.{Cert, VeryNiceTrustManager}
import otoroshi.storage.drivers.inmemory.S3Configuration
import otoroshi.utils.TypedMap
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.json.JsonOperationsHelper
import otoroshi.utils.mailer.{EmailLocation, MailerSettings}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.twirl.api.HtmlFormat
import reactor.core.publisher.Mono
import reactor.netty.{Connection, ConnectionObserver}
import reactor.netty.tcp.{SslProvider, TcpClient}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.AwsRegionProvider

import java.io.File
import java.net.InetAddress
import java.nio.file.{Files, Paths, StandardOpenOption}
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import java.util.concurrent.{Executors, TimeUnit}
import java.util.function.Consumer
import scala.jdk.CollectionConverters.*
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}

object OtoroshiEventsActorSupervizer {
  def props(using env: Env) = Props(new OtoroshiEventsActorSupervizer(env))
}

case object StartExporters
case object StopExporters
case object UpdateExporters

class OtoroshiEventsActorSupervizer(env: Env) extends Actor {

  lazy val logger = Logger("otoroshi-events-actor-supervizer")

  implicit val e: otoroshi.env.Env = env
  implicit val ec: scala.concurrent.ExecutionContext = env.analyticsExecutionContext

  val dataExporters: TrieMap[String, DataExporter] = new UnboundedTrieMap[String, DataExporter]()
  val lastUpdate                                   = new AtomicReference[Long](0L)

  override def receive: Receive = {
    case StartExporters     => start()
    case StopExporters      => stop()
    case UpdateExporters    => updateExporters()
    case evt: OtoroshiEvent =>
      dataExporters.foreach { case (_, exporter) => exporter.publish(evt) }
    case _                  =>
  }

  def updateExporters(): Future[Unit] = {
    val fu =
      if (NgProxyStateLoaderJob.firstSync.get()) env.proxyState.allDataExporters().vfuture
      else env.datastores.dataExporterConfigDataStore.findAll()
    fu.flatMap { exporters =>
      for {
        _ <- Future.sequence(dataExporters.map {
               case (key, c) if !exporters.exists(e => e.id == c.configUnsafe.id || e.id == key) =>
                 if (logger.isDebugEnabled)
                   logger.debug(s"[OtoroshiEventActor] - Stop exporter ${c.configOpt.map(_.name).getOrElse("no name")}")
                 dataExporters.remove(key).map(_.stopExporter()).getOrElse(FastFuture.successful(()))
               case _                                                                            => FastFuture.successful(())
             })
        _ <- Future.sequence(exporters.map {
               case config
                   if dataExporters
                     .exists(e => e._1 == config.id && !e._2.configOpt.contains(config)) && !config.enabled =>
                 if (logger.isDebugEnabled)
                   logger.debug(s"[OtoroshiEventActor] - stop exporter ${config.name} - ${config.id}")
                 dataExporters.remove(config.id).map(_.stopExporter()).getOrElse(FastFuture.successful(()))
               case config if dataExporters.exists(e => e._1 == config.id && !e._2.configOpt.contains(config)) =>
                 if (logger.isDebugEnabled)
                   logger.debug(s"[OtoroshiEventActor] - update exporter ${config.name} - ${config.id}")
                 EventsOrganizations.warnAbout(config)
                 dataExporters.get(config.id).map(_.update(config)).getOrElse(FastFuture.successful(()))
               case config if !dataExporters.contains(config.id) && config.enabled                             =>
                 if (logger.isDebugEnabled)
                   logger.debug(s"[OtoroshiEventActor] - start exporter ${config.name} - ${config.id}")
                 EventsOrganizations.warnAbout(config)
                 val exporter = config.exporter()
                 dataExporters.put(config.id, exporter)
                 exporter.startExporter()
               case _                                                                                          => FastFuture.successful(())
             })
      } yield ()
    }
  }

  def start(): Unit = {
    updateExporters()
  }

  def stop(): Unit = {
    env.proxyState.allDataExporters().vfuture.map { exporters =>
      for {
        _ <- Future.sequence(dataExporters.map { case (key, c) =>
               c.stopExporter()
             })
      } yield ()
    }
  }
}

sealed trait ExportResult

object ExportResult {

  case object ExportResultSuccess extends ExportResult

  case class ExportResultFailure(error: String) extends ExportResult

}

sealed trait DataExporter {
  def exporter[T <: Exporter]: Option[T]

  def configUnsafe: DataExporterConfig

  def configOpt: Option[DataExporterConfig]

  def accept(event: JsValue): Boolean

  def project(event: JsValue): JsValue

  def sendWithSource(events: Seq[JsValue], rawEvents: Seq[OtoroshiEvent]): Future[ExportResult] = send(events)

  def send(events: Seq[JsValue]): Future[ExportResult]

  def publish(event: OtoroshiEvent): Unit

  def update(config: DataExporterConfig): Future[Unit]

  def startExporter(): Future[Unit]

  def stopExporter(): Future[Unit]

  def start(): Future[Unit] = FastFuture.successful(())

  def stop(): Future[Unit] = FastFuture.successful(())
}

case class CustomDataExporterContext(config: JsValue, exporter: DataExporter)

trait CustomDataExporter extends NamedPlugin with StartableAndStoppable {

  override def pluginType: PluginType = PluginType.DataExporterType

  def accept(event: JsValue, ctx: CustomDataExporterContext)(using env: Env): Boolean

  def project(event: JsValue, ctx: CustomDataExporterContext)(using env: Env): JsValue

  def send(events: Seq[JsValue], ctx: CustomDataExporterContext)(using
      ec: ExecutionContext,
      env: Env
  ): Future[ExportResult]

  def startExporter(ctx: CustomDataExporterContext)(using ec: ExecutionContext, env: Env): Future[Unit]

  def stopExporter(ctx: CustomDataExporterContext)(using ec: ExecutionContext, env: Env): Future[Unit]
}

// Plugin trait used by DataExporter custom filter step
trait CustomDataExporterFilter extends NgPlugin {
  override def pluginType: PluginType            = PluginType.DataExporterType
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Other)
  override def steps: Seq[NgStep]                = Seq(NgStep.DataExporterFilter)
  def matchEvent(evt: JsValue, config: JsValue)(using ec: ExecutionContext, env: Env): Future[Boolean]
}

trait CustomDataExporterTransformer extends NgPlugin {
  override def pluginType: PluginType            = PluginType.DataExporterType
  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Other)
  override def steps: Seq[NgStep]                = Seq(NgStep.DataExporterTransform)
  def project(evt: JsValue, config: JsValue)(using ec: ExecutionContext, env: Env): Future[JsValue]
}

object DataExporter {

  def acceptEvent(event: JsValue, configUnsafe: DataExporterConfig, logger: Logger): Boolean = {
    try {
      (configUnsafe.filtering.include.isEmpty || configUnsafe.filtering.include.exists(i =>
        otoroshi.utils.Match.matches(event, i)
      )) &&
      (configUnsafe.filtering.exclude.isEmpty || !configUnsafe.filtering.exclude.exists(i =>
        otoroshi.utils.Match.matches(event, i)
      ))
    } catch {
      case t: Throwable =>
        logger.error("error while accepting event", t)
        false
    }
  }

  case class RetryEvent(val raw: JsValue) extends OtoroshiEvent {
    override lazy val `@id`: String                  = raw.select("@id").asOpt[String].getOrElse(IdGenerator.uuid)
    override lazy val `@timestamp`: DateTime         =
      raw.select("@timestamp").asOpt[String].map(DateTime.parse).getOrElse(DateTime.now())
    override def toJson(using _env: Env): JsValue = raw
  }

  abstract class DefaultDataExporter(originalConfig: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DataExporter {

    lazy val ref = new AtomicReference[DataExporterConfig](originalConfig)

    lazy val id = originalConfig.id

    lazy val logger = Logger("otoroshi-data-exporter")

    private val internalQueue = new AtomicReference[
      (
          Source[ExportResult, SourceQueueWithComplete[OtoroshiEvent]],
          SourceQueueWithComplete[OtoroshiEvent],
          Future[Done]
      )
    ]()

    def setupQueue(): (
        Source[ExportResult, SourceQueueWithComplete[OtoroshiEvent]],
        SourceQueueWithComplete[OtoroshiEvent],
        Future[Done]
    ) = {
      val stream = Source
        .queue[OtoroshiEvent](configUnsafe.bufferSize, OverflowStrategy.dropHead)
        .filter(_ => configOpt.exists(_.enabled))
        .mapAsync(configUnsafe.jsonWorkers)(event => event.toEnrichedJson.map(js => (js, event)))
        .filter { case (event, rawEvent) => EventsOrganizations.accepts(configUnsafe, rawEvent, event) && accept(event) }
        .applyOnIf(configUnsafe.customFilter.isDefined) { s =>
          s.mapAsync(1) { case (event, rawEvent) =>
            customFilterAsync(event).map(r => (event, rawEvent, r))
          }.collect { case (event, rawEvent, true) =>
            (event, rawEvent)
          }
        }
        .map { case (event, rawEvent) => (project(event), rawEvent) }
        .applyOnIf(configUnsafe.customTransform.isDefined) { s =>
          s.mapAsync(1) { case (event, rawEvent) =>
            customTransformAsync(event).map(e => (e, rawEvent))
          }
        }
        .groupedWithin(configUnsafe.groupSize, configUnsafe.groupDuration)
        .filterNot(_.isEmpty)
        .mapAsync(configUnsafe.sendWorkers) { items =>
          val events    = items.map(_._1)
          val rawEvents = items.map(_._2)
          Try(sendWithSource(events, rawEvents).recover { case e: Throwable =>
            val message = s"error while sending events on ${id} of kind ${this.getClass.getName}"
            logger.error(s"$message ${e.getMessage}")
            logger.debug(message, e)
            withQueue { queue => events.foreach(e => queue.offer(RetryEvent(e))) }
            ExportResult.ExportResultFailure(s"$message: ${e.getMessage}")
          }) match {
            case Failure(e) =>
              val message = s"error while sending events on ${id} of kind ${this.getClass.getName}"
              logger.error(s"$message ${e.getMessage}")
              logger.debug(message, e)
              withQueue { queue => events.foreach(e => queue.offer(RetryEvent(e))) }
              ExportResult.ExportResultFailure(s"$message: ${e.getMessage}").vfuture
            case Success(f) => f
          }
        }
        // a failure result used to be silently dropped here, it is at least reported now. events are
        // not requeued, unlike the exception case above: the destination has been reached and has
        // rejected them, so sending them again would just loop on the same error
        .map {
          case ExportResult.ExportResultSuccess                => ExportResult.ExportResultSuccess
          case failure @ ExportResult.ExportResultFailure(err) =>
            logger.error(s"error while sending events on ${id} of kind ${this.getClass.getName}: ${err}")
            failure
        }

      val (queue, done) = stream.toMat(Sink.ignore)(Keep.both).run()(using env.analyticsMaterializer)

      (stream, queue, done)
    }

    def withQueue[A](f: SourceQueueWithComplete[OtoroshiEvent] => A): Unit = {
      Option(internalQueue.get()).foreach(t => f(t._2))
    }

    override def startExporter(): Future[Unit] = {
      val oldQueue      = internalQueue.get()
      val newQueue      = setupQueue()
      internalQueue.set(newQueue)
      val fuStart       = start()
      val endOfOldQueue = Promise[Unit]()
      Option(oldQueue) match {
        case None                => endOfOldQueue.trySuccess(())
        case Some((_, queue, _)) => {
          queue.watchCompletion().map { _ =>
            endOfOldQueue.trySuccess(())
          }
          queue.complete()
        }
      }
      for {
        _ <- fuStart
        _ <- endOfOldQueue.future
      } yield ()
    }

    override def stopExporter(): Future[Unit] = {
      stop()
    }

    def exporter[T <: Exporter]: Option[T] = Try(ref.get()).map(_.config.asInstanceOf[T]).toOption

    def configUnsafe: DataExporterConfig = ref.get()

    def configOpt: Option[DataExporterConfig] = Option(ref.get())

    def update(config: DataExporterConfig): Future[Unit] = {
      for {
        _ <- stop()
        _  = ref.set(config)
        _ <- start()
      } yield ()
    }

    def accept(event: JsValue): Boolean = {
      acceptEvent(event, configUnsafe, logger)
      // try {
      //   (configUnsafe.filtering.include.isEmpty || configUnsafe.filtering.include.exists(i =>
      //     otoroshi.utils.Match.matches(event, i)
      //   )) &&
      //   (configUnsafe.filtering.exclude.isEmpty || configUnsafe.filtering.exclude.exists(i =>
      //     !otoroshi.utils.Match.matches(event, i)
      //   ))
      // } catch {
      //   case t: Throwable =>
      //     logger.error("error while accepting event", t)
      //     false
      // }
    }

    def project(event: JsValue): JsValue = {
      try {
        if (configUnsafe.projection.value.isEmpty) {
          event
        } else {
          otoroshi.utils.Projection.project(event, configUnsafe.projection, identity)
        }
      } catch {
        case t: Throwable =>
          logger.error("error while projecting event", t)
          event
      }
    }

    def customFilterAsync(event: JsValue): Future[Boolean] = {
      configUnsafe.customFilter match {
        case None      => FastFuture.successful(true)
        case Some(cfg) =>
          cfg.kind.toLowerCase match {
            case "wasm"     =>
              env.proxyState.wasmPlugin(cfg.ref) match {
                case None         =>
                  logger.error(s"customFilter wasm plugin '${cfg.ref}' not found on exporter '${id}'")
                  FastFuture.successful(false)
                case Some(plugin) =>
                  val input = Json.obj("event" -> event, "config" -> cfg.config)
                  env.wasmIntegration.wasmVmFor(plugin.config).flatMap {
                    case None          =>
                      logger.error(s"customFilter wasm vm not available for '${cfg.ref}' on exporter '${id}'")
                      FastFuture.successful(false)
                    case Some((vm, _)) =>
                      vm.call(
                        WasmFunctionParameters.ExtismFuntionCall("custom_filter", input.stringify),
                        None
                      ).map {
                        case Left(err)  =>
                          logger.error(s"customFilter wasm error on exporter '${id}': ${err.stringify}")
                          false
                        case Right(res) =>
                          val parsed = res._1.parseJson
                          parsed.select("error").asOpt[JsValue] match {
                            case Some(e) =>
                              logger.error(s"customFilter wasm returned error on exporter '${id}': ${e.stringify}")
                              false
                            case None    =>
                              parsed
                                .select("result")
                                .asOpt[Boolean]
                                .orElse(parsed.asOpt[Boolean])
                                .getOrElse(false)
                          }
                      }.andThen { case _ => vm.release() }
                  }
              }
            case "workflow" =>
              env.metrics.withTimerAsync("run-wf-filter", display = false) {
                env.adminExtensions.extension[WorkflowAdminExtension] match {
                  case None            =>
                    logger.error(s"workflow extension not available for customFilter on exporter '${id}'")
                    FastFuture.successful(false)
                  case Some(extension) =>
                    extension.workflow(cfg.ref) match {
                      case None           =>
                        logger.error(s"customFilter workflow '${cfg.ref}' not found on exporter '${id}'")
                        FastFuture.successful(false)
                      case Some(workflow) =>
                        extension.engine
                          .run(
                            cfg.ref,
                            Node.from(workflow.config),
                            Json.obj("event" -> event, "config" -> cfg.config),
                            TypedMap.empty,
                            workflow.functions,
                            noRunEvent = true
                          )
                          .map { result =>
                            if (result.hasError) {
                              logger.error(
                                s"customFilter workflow '${cfg.ref}' failed on exporter '${id}': ${result.error.get.json.stringify}"
                              )
                              false
                            } else {
                              result.returned
                                .flatMap(r => r.asOpt[Boolean].orElse(r.select("result").asOpt[Boolean]))
                                .getOrElse(false)
                            }
                          }
                    }
                }
              }
            case "plugin"   =>
              env.scriptManager.getAnyScript[CustomDataExporterFilter](cfg.ref) match {
                case Left(err) =>
                  logger.error(s"customFilter plugin '${cfg.ref}' not found on exporter '${id}': ${err}")
                  FastFuture.successful(false)
                case Right(p)  => p.matchEvent(event, cfg.config)
              }
            case other      =>
              logger.error(s"customFilter unknown kind '${other}' on exporter '${id}'")
              FastFuture.successful(false)
          }
      }
    }.recover { case t =>
      logger.error(s"error while applying customFilter on exporter '${id}'", t)
      false
    }

    def customTransformAsync(event: JsValue): Future[JsValue] = {
      configUnsafe.customTransform match {
        case None      => FastFuture.successful(event)
        case Some(cfg) =>
          cfg.kind.toLowerCase match {
            case "wasm"     =>
              env.proxyState.wasmPlugin(cfg.ref) match {
                case None         =>
                  logger.error(s"customTransform wasm plugin '${cfg.ref}' not found on exporter '${id}'")
                  FastFuture.successful(event)
                case Some(plugin) =>
                  val input = Json.obj("event" -> event, "config" -> cfg.config)
                  env.wasmIntegration.wasmVmFor(plugin.config).flatMap {
                    case None          =>
                      logger.error(s"customTransform wasm vm not available for '${cfg.ref}' on exporter '${id}'")
                      FastFuture.successful(event)
                    case Some((vm, _)) =>
                      vm.call(
                        WasmFunctionParameters.ExtismFuntionCall("custom_project", input.stringify),
                        None
                      ).map {
                        case Left(err)  =>
                          logger.error(s"customTransform wasm error on exporter '${id}': ${err.stringify}")
                          event
                        case Right(res) =>
                          val parsed = res._1.parseJson
                          parsed.select("error").asOpt[JsValue] match {
                            case Some(e) =>
                              logger.error(s"customTransform wasm returned error on exporter '${id}': ${e.stringify}")
                              event
                            case None    => parsed.select("event").asOpt[JsValue].getOrElse(parsed)
                          }
                      }.andThen { case _ => vm.release() }
                  }
              }
            case "workflow" =>
              env.metrics.withTimerAsync("run-wf-project", display = false) {
                env.adminExtensions.extension[WorkflowAdminExtension] match {
                  case None            =>
                    logger.error(s"workflow extension not available for customTransform on exporter '${id}'")
                    FastFuture.successful(event)
                  case Some(extension) =>
                    extension.workflow(cfg.ref) match {
                      case None           =>
                        logger.error(s"customTransform workflow '${cfg.ref}' not found on exporter '${id}'")
                        FastFuture.successful(event)
                      case Some(workflow) =>
                        extension.engine
                          .run(
                            cfg.ref,
                            Node.from(workflow.config),
                            Json.obj("event" -> event, "config" -> cfg.config),
                            TypedMap.empty,
                            workflow.functions,
                            noRunEvent = true
                          )
                          .map { result =>
                            if (result.hasError) {
                              logger.error(
                                s"customTransform workflow '${cfg.ref}' failed on exporter '${id}': ${result.error.get.json.stringify}"
                              )
                              event
                            } else {
                              result.returned
                                .map(r => r.select("event").asOpt[JsValue].getOrElse(r))
                                .getOrElse(event)
                            }
                          }
                    }
                }
              }
            case "plugin"   =>
              env.scriptManager.getAnyScript[CustomDataExporterTransformer](cfg.ref) match {
                case Left(err) =>
                  logger.error(s"customTransform plugin '${cfg.ref}' not found on exporter '${id}': ${err}")
                  FastFuture.successful(event)
                case Right(p)  => p.project(event, cfg.config)
              }
            case other      =>
              logger.error(s"customTransform unknown kind '${other}' on exporter '${id}'")
              FastFuture.successful(event)
          }
      }
    }.recover { case t =>
      logger.error(s"error while applying customTransform on exporter '${id}'", t)
      event
    }

    def publish(event: OtoroshiEvent): Unit = {
      if (configOpt.exists(_.enabled)) {
        withQueue { queue =>
          queue.offer(event).andThen {
            case Success(QueueOfferResult.Enqueued)    =>
              if (logger.isDebugEnabled) logger.debug("OTOROSHI_EVENT: Event enqueued")
            case Success(QueueOfferResult.Dropped)     =>
              logger.error("OTOROSHI_EVENTS_ERROR: Enqueue Dropped otoroshiEvents :(")
            case Success(QueueOfferResult.QueueClosed) =>
              logger.error("OTOROSHI_EVENTS_ERROR: Queue closed :(")
            // TODO:
            case Success(QueueOfferResult.Failure(t))  =>
              logger.error("OTOROSHI_EVENTS_ERROR: Enqueue Failure otoroshiEvents :(", t)
            // TODO:
            case e                                     =>
              logger.error(s"OTOROSHI_EVENTS_ERROR: otoroshiEvents actor error : ${e}")
            // TODO:
          }
        }
      } else {
        ()
      }
    }
  }
}

object Exporters {

  class TCPExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    import io.netty.channel.ChannelOption
    import io.netty.handler.ssl.SslContextBuilder
    import reactor.netty.tcp.{SslProvider, TcpClient}

    val clientRef  = new AtomicReference[Connection](null)
    val connecting = new AtomicBoolean(false)
    val connected  = new AtomicBoolean(false)

    private def connectWithDelay(settings: TCPExporterSettings): Unit = {
      env.otoroshiScheduler.scheduleOnce((1000 + scala.util.Random.nextInt(500)).millis) {
        connect(settings)
      }
    }

    private def connect(eec: TCPExporterSettings): Unit = {
      disconnect()
      if (connecting.compareAndSet(false, true)) {
        if (logger.isDebugEnabled) logger.debug("reconnecting ....")
        TcpClient
          .create()
          .applyOnIf(eec.unixSocket) { client =>
            client.remoteAddress(() => new DomainSocketAddress(eec.host))
          }
          .applyOnIf(!eec.unixSocket) { client =>
            client
              .host(eec.host)
              .port(eec.port)
          }
          .applyOnIf(!eec.tls.enabled) { client =>
            client.noSSL()
          }
          .applyOnIf(eec.tls.enabled) { client =>
            if (eec.tls.legit) {
              val tlsConf                 = eec.tls.legacy
              val certs: Seq[Cert]        = tlsConf.actualCerts
              val trustedCerts: Seq[Cert] = tlsConf.actualTrustedCerts
              val trustAll: Boolean       = tlsConf.trustAll
              val ctx                     = SslContextBuilder
                .forClient()
                .applyOn { ctx =>
                  certs.map(c => ctx.keyManager(c.cryptoKeyPair.getPrivate, c.certificatesChain*))
                  ctx
                }
                .applyOn { ctx =>
                  if (trustAll) {
                    ctx.trustManager(new VeryNiceTrustManager(Seq.empty))
                  } else {
                    ctx.trustManager(trustedCerts.map(_.certificatesChain.head)*)
                  }
                }
                .build()
              client
                .secure((spec: SslProvider.SslContextSpec) => { spec.sslContext(ctx); () })
            } else {
              client.secure()
            }
          }
          .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Integer.valueOf(eec.connectTimeout.toMillis.toInt))
          .observe(new ConnectionObserver {
            override def onUncaughtException(connection: Connection, error: Throwable): Unit = {
              connecting.set(false)
              connectWithDelay(eec)
            }
            override def onStateChange(connection: Connection, newState: ConnectionObserver.State): Unit = {
              if (newState == ConnectionObserver.State.CONNECTED) {
                connected.set(true)
                connecting.set(false)
              }
            }
          })
          .connect()
          .subscribe(
            new Consumer[Connection] {
              override def accept(conn: Connection): Unit = {
                clientRef.set(conn)
              }
            },
            new Consumer[Throwable]  {
              override def accept(t: Throwable): Unit = {
                logger.error("Error while connecting", t)
                connecting.set(false)
                exporter[TCPExporterSettings].foreach { eec =>
                  connectWithDelay(eec)
                }
              }
            },
            new Runnable             {
              override def run(): Unit = ()
            }
          )
      }
    }

    def disconnect(): Unit = {
      if (connected.compareAndExchange(true, false)) {
        try {
          Option(clientRef.get()).foreach(_.disposeNow())
        } catch {
          case e: Throwable => e.printStackTrace()
        }
        clientRef.set(null)
      }
    }

    override def start(): Future[Unit] = {
      exporter[TCPExporterSettings].foreach { eec =>
        connect(eec)
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      disconnect()
      FastFuture.successful(())
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      if (logger.isDebugEnabled) logger.debug(s"sending ${events.size} events to TCP target !!!")
      if (!connected.get()) {
        FastFuture.successful(ExportResult.ExportResultFailure("Client not connected!"))
      } else {
        Option(clientRef.get()).map { client =>
          events.foreach { event =>
            client
              .outbound()
              .sendByteArray(Mono.just(event.stringify.applyOn(str => s"$str\n\n").byteString.toArray))
              .`then`()
              .subscribe(
                new Consumer[Void]      {
                  override def accept(t: Void): Unit = ()
                },
                new Consumer[Throwable] {
                  override def accept(t: Throwable): Unit = {
                    logger.error("error while sending", t)
                    exporter[TCPExporterSettings].foreach { eec =>
                      connectWithDelay(eec)
                    }
                  }
                },
                new Runnable            {
                  override def run(): Unit = ()
                }
              )
          }
          ExportResult.ExportResultSuccess.vfuture
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class UDPExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    import io.netty.channel.unix.DomainSocketAddress
    import reactor.core.publisher.Mono
    import reactor.netty.Connection
    import reactor.netty.udp.UdpClient

    val clientRef  = new AtomicReference[Connection](null)
    val connecting = new AtomicBoolean(false)
    val connected  = new AtomicBoolean(false)

    private def connectWithDelay(settings: UDPExporterSettings): Unit = {
      env.otoroshiScheduler.scheduleOnce((1000 + scala.util.Random.nextInt(500)).millis) {
        connect(settings)
      }
    }

    private def connect(eec: UDPExporterSettings): Unit = {
      disconnect()
      if (connecting.compareAndSet(false, true)) {
        if (logger.isDebugEnabled) logger.debug("reconnecting ....")
        UdpClient
          .create()
          .applyOnIf(eec.unixSocket) { client =>
            client
              .remoteAddress(() => new DomainSocketAddress(eec.host))
          }
          .applyOnIf(!eec.unixSocket) { client =>
            client
              .host(eec.host)
              .port(eec.port)
          }
          .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Integer.valueOf(eec.connectTimeout.toMillis.toInt))
          .observe(new ConnectionObserver {
            override def onUncaughtException(connection: Connection, error: Throwable): Unit = {
              connecting.set(false)
              connectWithDelay(eec)
            }
            override def onStateChange(connection: Connection, newState: ConnectionObserver.State): Unit = {
              if (newState == ConnectionObserver.State.CONNECTED) {
                connected.set(true)
                connecting.set(false)
              }
            }
          })
          .connect()
          .subscribe(
            new Consumer[Connection] {
              override def accept(conn: Connection): Unit = {
                clientRef.set(conn)
              }
            },
            new Consumer[Throwable]  {
              override def accept(t: Throwable): Unit = {
                logger.error("Error while connecting", t)
                connecting.set(false)
                exporter[UDPExporterSettings].foreach { eec =>
                  connectWithDelay(eec)
                }
              }
            },
            new Runnable             {
              override def run(): Unit = ()
            }
          )
      }
    }

    def disconnect(): Unit = {
      if (connected.compareAndExchange(true, false)) {
        try {
          Option(clientRef.get()).foreach(_.disposeNow())
        } catch {
          case e: Throwable => e.printStackTrace()
        }
        clientRef.set(null)
      }
    }

    override def start(): Future[Unit] = {
      exporter[UDPExporterSettings].foreach { eec =>
        connect(eec)
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      disconnect()
      FastFuture.successful(())
    }
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      if (logger.isDebugEnabled) logger.debug(s"sending ${events.size} events to UDP target !!!")
      if (!connected.get()) {
        FastFuture.successful(ExportResult.ExportResultFailure("Client not connected!"))
      } else {
        Option(clientRef.get()).map { client =>
          events.foreach { event =>
            client
              .outbound()
              .sendByteArray(Mono.just(event.stringify.applyOn(str => s"$str\n\n").byteString.toArray))
              .`then`()
              .subscribe(
                new Consumer[Void]      {
                  override def accept(t: Void): Unit = ()
                },
                new Consumer[Throwable] {
                  override def accept(t: Throwable): Unit = {
                    logger.error("error while sending", t)
                    exporter[UDPExporterSettings].foreach { eec =>
                      connectWithDelay(eec)
                    }
                  }
                },
                new Runnable            {
                  override def run(): Unit = ()
                }
              )
          }
          ExportResult.ExportResultSuccess.vfuture
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class SyslogExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    val clientRef  = new AtomicReference[Connection](null)
    val connecting = new AtomicBoolean(false)
    val connected  = new AtomicBoolean(false)

    private def connectWithDelay(settings: SyslogExporterSettings): Unit = {
      env.otoroshiScheduler.scheduleOnce((1000 + scala.util.Random.nextInt(500)).millis) {
        connect(settings)
      }
    }

    private def connect(eec: SyslogExporterSettings): Unit = {
      disconnect()
      if (connecting.compareAndSet(false, true)) {
        if (logger.isDebugEnabled) logger.debug("reconnecting ....")
        if (eec.tcp) {
          import io.netty.channel.ChannelOption
          import io.netty.handler.ssl.SslContextBuilder
          import reactor.netty.tcp.{SslProvider, TcpClient}
          TcpClient
            .create()
            .applyOnIf(eec.unixSocket) { client =>
              client.remoteAddress(() => new DomainSocketAddress(eec.host))
            }
            .applyOnIf(!eec.unixSocket) { client =>
              client
                .host(eec.host)
                .port(eec.port)
            }
            .applyOnIf(!eec.tls.enabled) { client =>
              client.noSSL()
            }
            .applyOnIf(eec.tls.enabled) { client =>
              if (eec.tls.legit) {
                val tlsConf                 = eec.tls.legacy
                val certs: Seq[Cert]        = tlsConf.actualCerts
                val trustedCerts: Seq[Cert] = tlsConf.actualTrustedCerts
                val trustAll: Boolean       = tlsConf.trustAll
                val ctx                     = SslContextBuilder
                  .forClient()
                  .applyOn { ctx =>
                    certs.map(c => ctx.keyManager(c.cryptoKeyPair.getPrivate, c.certificatesChain*))
                    ctx
                  }
                  .applyOn { ctx =>
                    if (trustAll) {
                      ctx.trustManager(new VeryNiceTrustManager(Seq.empty))
                    } else {
                      ctx.trustManager(trustedCerts.map(_.certificatesChain.head)*)
                    }
                  }
                  .build()
                client
                  .secure((spec: SslProvider.SslContextSpec) => { spec.sslContext(ctx); () })
              } else {
                client.secure()
              }
            }
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Integer.valueOf(eec.connectTimeout.toMillis.toInt))
            .observe(new ConnectionObserver {
              override def onUncaughtException(connection: Connection, error: Throwable): Unit = {
                connecting.set(false)
                connectWithDelay(eec)
              }
              override def onStateChange(connection: Connection, newState: ConnectionObserver.State): Unit = {
                if (newState == ConnectionObserver.State.CONNECTED) {
                  connected.set(true)
                  connecting.set(false)
                }
              }
            })
            .connect()
            .subscribe(
              new Consumer[Connection] {
                override def accept(conn: Connection): Unit = {
                  clientRef.set(conn)
                }
              },
              new Consumer[Throwable]  {
                override def accept(t: Throwable): Unit = {
                  logger.error("Error while connecting", t)
                  connecting.set(false)
                  exporter[SyslogExporterSettings].foreach { eec =>
                    connectWithDelay(eec)
                  }
                }
              },
              new Runnable             {
                override def run(): Unit = ()
              }
            )
        } else {
          import io.netty.channel.unix.DomainSocketAddress
          import reactor.netty.udp.UdpClient
          UdpClient
            .create()
            .applyOnIf(eec.unixSocket) { client =>
              client
                .remoteAddress(() => new DomainSocketAddress(eec.host))
            }
            .applyOnIf(!eec.unixSocket) { client =>
              client
                .host(eec.host)
                .port(eec.port)
            }
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Integer.valueOf(eec.connectTimeout.toMillis.toInt))
            .observe(new ConnectionObserver {
              override def onUncaughtException(connection: Connection, error: Throwable): Unit = {
                connecting.set(false)
                connectWithDelay(eec)
              }
              override def onStateChange(connection: Connection, newState: ConnectionObserver.State): Unit = {
                if (newState == ConnectionObserver.State.CONNECTED) {
                  connected.set(true)
                  connecting.set(false)
                }
              }
            })
            .connect()
            .subscribe(
              new Consumer[Connection] {
                override def accept(conn: Connection): Unit = {
                  clientRef.set(conn)
                }
              },
              new Consumer[Throwable]  {
                override def accept(t: Throwable): Unit = {
                  logger.error("Error while connecting", t)
                  connecting.set(false)
                  exporter[SyslogExporterSettings].foreach { eec =>
                    connectWithDelay(eec)
                  }
                }
              },
              new Runnable             {
                override def run(): Unit = ()
              }
            )
        }
      }
    }

    def disconnect(): Unit = {
      if (connected.compareAndExchange(true, false)) {
        try {
          Option(clientRef.get()).foreach(_.disposeNow())
        } catch {
          case e: Throwable => e.printStackTrace()
        }
        clientRef.set(null)
      }
    }

    override def start(): Future[Unit] = {
      exporter[SyslogExporterSettings].foreach { eec =>
        connect(eec)
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      disconnect()
      FastFuture.successful(())
    }

    def formatMessage(msg: String): String = {
      val facility  = 1
      val severity  = 6
      val priority  = s"<${facility * 8 + severity}>"
      val timestamp = DateTimeFormatter
        .ofPattern("MMM dd HH:mm:ss")
        .withZone(ZoneOffset.UTC)
        .format(Instant.now())
      val hostname  = InetAddress.getLocalHost.getHostName
      val appName   = "otoroshi"
      s"$priority$timestamp $hostname $appName: $msg"
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      if (logger.isDebugEnabled) logger.debug(s"sending ${events.size} events to Syslog !!!")
      if (!connected.get()) {
        FastFuture.successful(ExportResult.ExportResultFailure("Client not connected!"))
      } else {
        Option(clientRef.get()).map { client =>
          events.foreach { event =>
            val id    = event.select("@id").asOptString.getOrElse(IdGenerator.uuid)
            val head  = formatMessage(id + " ")
            val evstr = event.stringify
            val msg   = head + evstr
            val len   = msg.length
            if (len > 2048) {
              evstr.grouped(1024).foreach { group =>
                client
                  .outbound()
                  .sendByteArray(Mono.just((head + group).byteString.toArray))
                  .`then`()
                  .subscribe(
                    new Consumer[Void]      {
                      override def accept(t: Void): Unit = ()
                    },
                    new Consumer[Throwable] {
                      override def accept(t: Throwable): Unit = {
                        logger.error("error while sending", t)
                        exporter[SyslogExporterSettings].foreach { eec =>
                          connectWithDelay(eec)
                        }
                      }
                    },
                    new Runnable            {
                      override def run(): Unit = ()
                    }
                  )
              }
            } else {
              client
                .outbound()
                .sendByteArray(Mono.just(msg.byteString.toArray))
                .`then`()
                .subscribe(
                  new Consumer[Void]      {
                    override def accept(t: Void): Unit = ()
                  },
                  new Consumer[Throwable] {
                    override def accept(t: Throwable): Unit = {
                      logger.error("error while sending", t)
                      exporter[SyslogExporterSettings].foreach { eec =>
                        connectWithDelay(eec)
                      }
                    }
                  },
                  new Runnable            {
                    override def run(): Unit = ()
                  }
                )
            }
          }
          ExportResult.ExportResultSuccess.vfuture
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  case class JMSConnection(
      connectionFactory: ActiveMQConnectionFactory,
      context: JMSContext,
      destination: Destination,
      producer: JMSProducer
  ) {
    def close(): Unit = {
      context.close()
      connectionFactory.close()
    }
    def isConnected: Boolean = true
    def send(event: JsValue): Unit = {
      producer.send(destination, event.stringify)
    }
  }

  class JMSExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    val clientRef  = new AtomicReference[JMSConnection](null)
    val connecting = new AtomicBoolean(false)
    val connected  = new AtomicBoolean(false)

    private def connect(eec: JMSExporterSettings): Unit = {
      disconnect()
      if (connecting.compareAndSet(false, true)) {
        if (logger.isDebugEnabled) logger.debug("reconnecting ....")
        try {
          val connectionFactory =
            new ActiveMQConnectionFactory(eec.url, eec.username.orNull, eec.password.orNull) // need closing
          val context                  = connectionFactory.createContext() // need closing
          val destination: Destination = if (eec.topic) context.createTopic(eec.name) else context.createQueue(eec.name)
          val producer                 = context.createProducer()
          connected.compareAndSet(false, true)
          connecting.compareAndSet(true, false)
          clientRef.set(JMSConnection(connectionFactory, context, destination, producer))
        } catch {
          case e: Throwable =>
            logger.error("error while connecting", e)
            connecting.set(false)
            connected.set(false)
        }
      }
    }

    def disconnect(): Unit = {
      if (connected.compareAndExchange(true, false)) {
        try {
          Option(clientRef.get()).foreach(_.close())
        } catch {
          case e: Throwable => e.printStackTrace()
        }
        clientRef.set(null)
      }
    }

    override def start(): Future[Unit] = {
      exporter[JMSExporterSettings].foreach { eec =>
        connect(eec)
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      disconnect()
      FastFuture.successful(())
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      if (!connected.get()) {
        logger.info("restarting JMS connection as the previous one is closed !")
        start()
        FastFuture.successful(ExportResult.ExportResultFailure("Client not connected!"))
      } else {
        Option(clientRef.get()).map { cli =>
          events.foreach { event =>
            cli.send(event)
          }
          ExportResult.ExportResultSuccess.vfuture
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class ElasticExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    val clientRef = new AtomicReference[ElasticWritesAnalytics]()

    override def start(): Future[Unit] = {
      exporter[ElasticAnalyticsConfig].foreach { eec =>
        clientRef.set(new ElasticWritesAnalytics(eec, env))
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      // Option(clientRef.get()).foreach(_.close())
      FastFuture.successful(())
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      if (logger.isDebugEnabled) logger.debug(s"sending ${events.size} events to elastic !!!")
      Option(clientRef.get()).map { client =>
        client.publishWithResult(events)
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }
  }

  class WebhookExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[Webhook].map { eec =>
          new WebHookAnalytics(eec, globalConfig).publish(events).map(_ => ExportResult.ExportResultSuccess)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class HttpCallExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[HttpCallSettings].map { eec =>
          eec.call(events, config, globalConfig)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class SplunkCallExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[SplunkCallSettings].map { eec =>
          eec.call(events, config, globalConfig)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class DatadogCallExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[DatadogCallSettings].map { eec =>
          eec.call(events, config, globalConfig)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class NewRelicCallExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[NewRelicCallSettings].map { eec =>
          eec.call(events, config, globalConfig)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class WorkflowCallExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[WorkflowCallSettings].map { eec =>
          eec.call(events, config, globalConfig)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class KafkaExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    val clientRef = new AtomicReference[KafkaWrapper]()

    override def start(): Future[Unit] = {
      exporter[KafkaConfig].foreach { eec =>
        clientRef.set(new KafkaWrapper(env.analyticsActorSystem, env, c => c.topic))
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      Option(clientRef.get()).foreach(_.close())
      FastFuture.successful(())
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        Option(clientRef.get()).flatMap(cli => exporter[KafkaConfig].map(conf => (cli, conf))).map { case (cli, conf) =>
          Source(events.toList)
            .mapAsync(10)(evt => cli.publish(evt)(env, conf.copy(sendEvents = true)))
            .runWith(Sink.ignore)(using env.analyticsMaterializer)
            .map(_ => ExportResult.ExportResultSuccess)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  class PulsarExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    val clientRef = new AtomicReference[Producer[JsValue]]()

    override def start(): Future[Unit] = {
      exporter[PulsarConfig].foreach { eec =>
        clientRef.set(PulsarSetting.producer(env, eec))
      }
      FastFuture.successful(())
    }

    override def stop(): Future[Unit] = {
      Option(clientRef.get()).map(_.closeAsync).getOrElse(FastFuture.successful(()))
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      Option(clientRef.get()).map { cli =>
        if (!cli.isConnected) {
          logger.info("restarting pulsar connection as the previous one is closed !")
          start()
        }
        Source(events.toList)
          .mapAsync(10)(evt => cli.sendAsync(evt))
          .runWith(Sink.ignore)(using env.analyticsMaterializer)
          .map(_ => ExportResult.ExportResultSuccess)
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }
  }

  class ConsoleExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      events.foreach(e => logger.info(Json.stringify(e)))
      FastFuture.successful(ExportResult.ExportResultSuccess)
    }
  }

  class MetricsExporter(_config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(_config)(using ec, env) {

    private def incGlobalOtoroshiMetrics(
        duration: Long,
        overheadWoCb: Long,
        cbDuration: Long,
        overhead: Long,
        dataIn: Long,
        dataOut: Long
    ): Unit = {
      env.metrics.counterInc(MetricId.build("otoroshi.requests.count").tagged("serviceName", "otoroshi"))
      env.metrics
        .histogramUpdate(
          MetricId.build("otoroshi.requests.duration.millis").tagged("serviceName", "otoroshi"),
          duration
        )
      env.metrics
        .histogramUpdate(
          MetricId.build("otoroshi.requests.overheadWoCb.millis").tagged("serviceName", "otoroshi"),
          overheadWoCb
        )
      env.metrics
        .histogramUpdate(
          MetricId.build("otoroshi.requests.cbDuration.millis").tagged("serviceName", "otoroshi"),
          cbDuration
        )
      env.metrics
        .histogramUpdate(
          MetricId.build("otoroshi.requests.overhead.millis").tagged("serviceName", "otoroshi"),
          overhead
        )
      env.metrics
        .histogramUpdate(MetricId.build("otoroshi.requests.data.in.bytes").tagged("serviceName", "otoroshi"), dataIn)
      env.metrics
        .histogramUpdate(MetricId.build("otoroshi.requests.data.out.bytes").tagged("serviceName", "otoroshi"), dataOut)
      val perSec = env.metrics.getMeanCallsOf(s"otoroshi.requests.per.sec.technical")
      env.metrics
        .histogramUpdate(MetricId.build(s"otoroshi.requests.per.sec").tagged("serviceName", "otoroshi"), perSec.toInt)
    }

    // @tailrec
    // private def getValueWithPath(path: String, value: JsValue): String = {
    //   val idx = path.indexOf(".")
    //   if(idx != -1) {
    //     getValueWithPath(path.substring(idx+1), (value \ path.substring(0, idx)).as[JsObject])
    //   } else {
    //     getStringOrJsObject(value, path)
    //   }
    // }

    // private def getStringOrJsObject(value: JsValue, path: String): String = {
    //   (value \ path).asOpt[String] match {
    //     case Some(value) => value
    //     case _ => (value \ path).as[JsObject].toString
    //   }
    // }

    private def getValueAt(value: JsValue, path: String): String = {
      value.at(path).asOpt[JsValue] match {
        case Some(JsString(value))     => value
        case Some(JsBoolean(value))    => value.toString
        case Some(JsNumber(value))     => value.toString()
        case Some(value @ JsObject(_)) => value.stringify
        case Some(value @ JsArray(_))  => value.stringify
        case Some(JsNull)              => "null"
        case _                         => "--"
      }
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = exporter[MetricsSettings]
      .map { exporterConfig =>
        val labels       = exporterConfig.labels // (config.config.toJson \ "labels").as[Map[String, String]]
        val sortedLabels = labels.partition(_._1.contains("."))

        events.foreach { event =>
          if ((event \ "@type").as[String] == "GatewayEvent") {
            Try {
              val duration     = (event \ "duration").asOpt[Long].getOrElse(0L)
              val dataIn       = (event \ "data" \ "dataIn").asOpt[Long].getOrElse(0L)
              val dataOut      = (event \ "data" \ "dataOut").asOpt[Long].getOrElse(0L)
              val overheadWoCb = (event \ "overheadWoCb").asOpt[Long].getOrElse(0L)
              val cbDuration   = (event \ "cbDuration").asOpt[Long].getOrElse(0L)
              val overhead     = (event \ "overhead").asOpt[Long].getOrElse(0L)
              val serviceId    = (event \ "@serviceId").asOpt[String].getOrElse("global")

              var tags: Map[String, String] = Map()

              sortedLabels._1.foreach(objectlabel => {
                tags += (objectlabel._2.trim -> getValueAt(
                  event,
                  objectlabel._1.trim.replace("$at", "@")
                )) // getValueWithPath(objectlabel._1.trim.replace("$at", "@"), event))
              })

              sortedLabels._2.foreach(primitiveLabel => {
                tags += (primitiveLabel._2.trim -> getValueAt(
                  event,
                  primitiveLabel._1.trim.replace("$at", "@")
                )) // getStringOrJsObject(event, primitiveLabel._1.trim.replace("$at", "@")))
              })

              incGlobalOtoroshiMetrics(duration, overheadWoCb, cbDuration, overhead, dataIn, dataOut)
              env.metrics.counterInc(MetricId.build(s"otoroshi.service.requests.count").tagged(tags.asJava))
              env.metrics
                .histogramUpdate(
                  MetricId.build(s"otoroshi.service.requests.duration.millis").tagged(tags.asJava),
                  duration
                )
              env.metrics
                .histogramUpdate(
                  MetricId.build(s"otoroshi.service.requests.overheadWoCb.millis").tagged(tags.asJava),
                  overheadWoCb
                )
              env.metrics
                .histogramUpdate(
                  MetricId.build(s"otoroshi.service.requests.cbDuration.millis").tagged(tags.asJava),
                  cbDuration
                )
              env.metrics
                .histogramUpdate(
                  MetricId.build(s"otoroshi.service.requests.overhead.millis").tagged(tags.asJava),
                  overhead
                )
              env.metrics
                .histogramUpdate(MetricId.build(s"otoroshi.service.requests.data.in.bytes").tagged(tags.asJava), dataIn)
              env.metrics
                .histogramUpdate(
                  MetricId.build(s"otoroshi.service.requests.data.out.bytes").tagged(tags.asJava),
                  dataOut
                )
              val perSec = env.metrics.getMeanCallsOf(s"otoroshi.service.requests.per.sec.${serviceId}")
              env.metrics
                .histogramUpdate(MetricId.build(s"otoroshi.service.requests.per.sec").tagged(tags.asJava), perSec.toInt)
            } match {
              case Failure(e) => logger.error("error while collection tags", e)
              case _          =>
            }
          }
        }

        FastFuture.successful(ExportResult.ExportResultSuccess)
      }
      .getOrElse(ExportResult.ExportResultFailure("Bad config.").vfuture)
  }

  class CustomExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    def withCurrentExporter[A](f: CustomDataExporter => A): Option[A] = {
      val ref = exporter[ExporterRef].get.ref
      env.scriptManager.getAnyScript[CustomDataExporter](ref) match {
        case Left(err)  => None
        case Right(exp) => f(exp).some
      }
    }

    override def accept(event: JsValue): Boolean =
      withCurrentExporter(_.accept(event, CustomDataExporterContext(exporter[ExporterRef].get.config, this)))
        .getOrElse(false)

    override def project(event: JsValue): JsValue =
      withCurrentExporter(_.project(event, CustomDataExporterContext(exporter[ExporterRef].get.config, this)))
        .getOrElse(JsNull)

    override def send(events: Seq[JsValue]): Future[ExportResult] =
      withCurrentExporter(_.send(events, CustomDataExporterContext(exporter[ExporterRef].get.config, this)))
        .getOrElse(ExportResult.ExportResultFailure("exporter not found !").future)

    override def start(): Future[Unit] =
      withCurrentExporter(_.startExporter(CustomDataExporterContext(exporter[ExporterRef].get.config, this)))
        .getOrElse(().future)

    override def stop(): Future[Unit] =
      withCurrentExporter(_.stopExporter(CustomDataExporterContext(exporter[ExporterRef].get.config, this)))
        .getOrElse(().future)
  }

  // the events of a mail as html: every text that comes from an event is escaped
  object MailerHtml {

    private def escape(value: String): String = HtmlFormat.escape(value).body

    def titles(events: Seq[JsValue]): String = events
      .map { jsonEvt =>
        val date = new DateTime((jsonEvt \ "@timestamp").as[Long])
        s"""<li><a href="#${id(jsonEvt)}">${alert(jsonEvt)} - ${date.toString()}</a></li>"""
      }
      .mkString("<ul>", "\n", "</ul>")

    def details(events: Seq[JsValue]): String = events
      .map { jsonEvt =>
        val date = new DateTime((jsonEvt \ "@timestamp").as[Long])
        s"""<h3 id="${id(jsonEvt)}">${alert(jsonEvt)} - ${date.toString()}</h3><pre>${escape(
            Json.prettyPrint(jsonEvt)
          )}</pre><br/>"""
      }
      .mkString("\n")

    private def id(jsonEvt: JsValue): String    = escape((jsonEvt \ "@id").as[String])
    private def alert(jsonEvt: JsValue): String =
      escape((jsonEvt \ "alert").asOpt[String].getOrElse("Unknown alert"))
  }

  class GenericMailerExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      def sendEmail(gms: MailerSettings, globalConfig: GlobalConfig): Future[Unit] = {
        val emailBody =
          s"""<p>${events.size} new events occurred on Otoroshi, you can visualize it on the <a href="${env.rootScheme}${env.backOfficeHost}/">Otoroshi Dashboard</a></p>
             |${MailerHtml.titles(events)}
             |${MailerHtml.details(events)}
                 """
        gms
          .asMailer(globalConfig, env)
          .send(
            from = EmailLocation("Otoroshi Alerts", s"otoroshi-alerts@${env.domain}"),
            to = gms.to,
            subject = s"Otoroshi Alert - ${events.size} new alerts",
            html = emailBody
          )
      }

      env.datastores.globalConfigDataStore.singleton().flatMap { globalConfig =>
        exporter[MailerSettings].map { eec =>
          sendEmail(eec, globalConfig).map(_ => ExportResult.ExportResultSuccess)
        } getOrElse {
          FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
        }
      }
    }
  }

  object FileWriting {
    val blockingEc = ExecutionContext.fromExecutor(Executors.newFixedThreadPool(4))
  }

  // once it is too big, the file `<base>.<ext>` of an exporter is renamed to `<base>.<millis>.<ext>`
  object RotatedFiles {

    private def baseAndExtension(name: String): (String, String) = name.lastIndexOf('.') match {
      case idx if idx > 0 => (name.substring(0, idx), name.substring(idx))
      case _              => (name, "")
    }

    def rotatedName(name: String, millis: Long): String = {
      val (base, ext) = baseAndExtension(name)
      s"$base.$millis$ext"
    }

    def isRotated(name: String, candidate: String): Boolean = {
      val (base, ext) = baseAndExtension(name)
      val prefix      = s"$base."
      candidate.length > prefix.length + ext.length && candidate.startsWith(prefix) && candidate.endsWith(ext) &&
      candidate.substring(prefix.length, candidate.length - ext.length).forall(c => c >= '0' && c <= '9')
    }

    // keeps `max` files, the current one included
    def clean(file: File, max: Int): Unit = {
      Option(file.getAbsoluteFile.getParentFile.listFiles())
        .map(_.toSeq)
        .getOrElse(Seq.empty)
        .filter(f => f.isFile && isRotated(file.getName, f.getName))
        .sortBy(f => -f.lastModified())
        .drop(max - 1)
        .foreach(_.delete())
    }
  }

  class GoReplayFileAppenderExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    override def send(events: Seq[JsValue]): Future[ExportResult] = throw new RuntimeException(
      "send is not supported !!!"
    )

    override def sendWithSource(__events: Seq[JsValue], rawEvents: Seq[OtoroshiEvent]): Future[ExportResult] = {
      exporter[GoReplayFileSettings].map { exporterConfig =>
        val path = Paths.get(
          exporterConfig.path
            .replace("{date}", DateTime.now().toString("yyyy-MM-dd"))
            .replace("{year}", DateTime.now().toString("yyyy"))
            .replace("{month}", DateTime.now().toString("MM"))
            .replace("{day}", DateTime.now().toString("dd"))
            .replace("{hour}", DateTime.now().toString("HH"))
            .replace("{time}", DateTime.now().toString("hh:mm:ss.SSS"))
        )
        val file = path.toFile
        if (!file.exists()) {
          file.getParentFile.mkdirs()
          file.createNewFile()
        } else {
          if (file.length() > exporterConfig.maxFileSize) {
            file.renameTo(new File(file.getParent, RotatedFiles.rotatedName(file.getName, System.currentTimeMillis())))
            file.createNewFile()
          }
        }

        val contentToAppend = rawEvents
          .collect {
            case evt: TrafficCaptureEvent
                if exporterConfig.methods.isEmpty || exporterConfig.methods.contains(evt.request.method) =>
              evt.toGoReplayFormat(
                exporterConfig.captureRequests,
                exporterConfig.captureResponses,
                exporterConfig.preferBackendRequest,
                exporterConfig.preferBackendResponse
              )
          }
          .mkString("")

        Future
          .apply(Files.write(path, contentToAppend.getBytes, StandardOpenOption.APPEND))(using FileWriting.blockingEc)
          .map { _ =>
            ExportResult.ExportResultSuccess
          }
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }
  }

  class FileAppenderExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      exporter[FileSettings].map { exporterConfig =>
        val path = Paths.get(
          exporterConfig.path
            .replace("{date}", DateTime.now().toString("yyyy-MM-dd"))
            .replace("{year}", DateTime.now().toString("yyyy"))
            .replace("{month}", DateTime.now().toString("MM"))
            .replace("{day}", DateTime.now().toString("dd"))
            .replace("{hour}", DateTime.now().toString("HH"))
            .replace("{time}", DateTime.now().toString("hh:mm:ss.SSS"))
        )
        val file = path.toFile
        if (!file.exists()) {
          file.getParentFile.mkdirs()
          file.createNewFile()
        } else {
          if (file.length() > exporterConfig.maxFileSize) {
            file.renameTo(new File(file.getParent, RotatedFiles.rotatedName(file.getName, System.currentTimeMillis())))
            file.getParentFile.mkdirs()
            file.createNewFile()
          }
        }

        val fileIsNotEmpty = file.length() > 0 && events.nonEmpty
        val prefix         = if (fileIsNotEmpty) "\r\n" else ""

        val contentToAppend = events.map(Json.stringify).mkString("\r\n")

        Future
          .apply(Files.write(path, (prefix + contentToAppend).getBytes, StandardOpenOption.APPEND))(
            using FileWriting.blockingEc
          )
          .map { _ =>
            exporterConfig.maxNumberOfFile.foreach(max => RotatedFiles.clean(file, max))
            ExportResult.ExportResultSuccess
          }
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }
  }

  object S3Support {
    val logger = Logger("otoroshi-s3-exporter")
  }

  trait S3Support {

    private val lastS3Write         = new AtomicLong(0L)
    private val suffix: String      = s"${System.currentTimeMillis()}${System.nanoTime()}"
    private val counter: AtomicLong = new AtomicLong(0L)
    private val ts: AtomicLong      = new AtomicLong(System.currentTimeMillis())
    // private val maxFileSize: Long = 10L * 1024L * 1024L

    def env: Env
    def extension: String
    def contentType: String

    def debug(message: String): Unit = if (S3Support.logger.isDebugEnabled) S3Support.logger.debug(message)

    def computeKeyAndPath(conf: S3Configuration): (String, java.nio.file.Path) = {
      val key  = s"${conf.key}-${env.clusterConfig.name}-${counter.get()}-${ts.get()}-${suffix}.${extension}"
        .replace("{date}", DateTime.now().toString("yyyy-MM-dd"))
        .replace("{year}", DateTime.now().toString("yyyy"))
        .replace("{month}", DateTime.now().toString("MM"))
        .replace("{day}", DateTime.now().toString("dd"))
        .replace("{hour}", DateTime.now().toString("HH"))
        .replace("{time}", DateTime.now().toString("hh:mm:ss.SSS"))
      val path = Paths.get(System.getProperty("java.io.tmpdir") + "/" + key)
      (key, path)
    }

    def s3ClientSettingsAttrs(conf: S3Configuration): Attributes = {
      val awsCredentials = StaticCredentialsProvider.create(
        AwsBasicCredentials.create(conf.access, conf.secret)
      )
      val settings       = S3Settings(
        bufferType = MemoryBufferType,
        credentialsProvider = awsCredentials,
        s3RegionProvider = new AwsRegionProvider {
          override def getRegion: Region = Region.of(conf.region)
        },
        listBucketApiVersion = ApiVersion.ListBucketVersion2
      ).withEndpointUrl(conf.endpoint)
      S3Attributes.settings(settings)
    }

    def writeToS3(conf: S3Configuration, maxNumberOfFile: Option[Int]): Future[Unit] = {
      val (key, path) = computeKeyAndPath(conf)
      writeToS3WithKeyAndPath(key, path, maxNumberOfFile, conf)
    }

    def writeToS3AndDelete(conf: S3Configuration, maxNumberOfFile: Option[Int]): Future[Unit] = {
      implicit val ec: scala.concurrent.ExecutionContext = FileWriting.blockingEc
      val (key, path) = computeKeyAndPath(conf)
      writeToS3WithKeyAndPath(key, path, maxNumberOfFile, conf).map { _ =>
        path.toFile.delete()
        path.toFile.deleteOnExit()
        debug(s"deleting file '${path}' after S3 upload !")
      }
    }

    def writeToS3WithKeyAndPath(
        key: String,
        path: java.nio.file.Path,
        maxNumberOfFile: Option[Int],
        conf: S3Configuration
    ): Future[Unit] = {
      implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
      implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
      val url          =
        s"${conf.endpoint}/${key}?v4=${conf.v4auth}&region=${conf.region}&acl=${conf.acl.value}&bucket=${conf.bucket}"
      val wholeContent = Files.readString(path).byteString
      val ctype        = ContentType.parse(contentType).getOrElse(ContentTypes.`application/json`)
      val meta         = MetaHeaders(Map("content-type" -> contentType, "lastUpdated" -> DateTime.now().toString()))
      val sink         = S3
        .multipartUpload(
          bucket = conf.bucket,
          key = key,
          contentType = ctype,
          metaHeaders = meta,
          cannedAcl = conf.acl,
          chunkingParallelism = 1
        )
        .withAttributes(s3ClientSettingsAttrs(conf))
      debug(s"writing file '${path}' to $url")
      lastS3Write.set(System.currentTimeMillis())
      Source(wholeContent.grouped(16 * 1024).toList)
        .toMat(sink)(Keep.right)
        .run()
        .map { _ =>
          if (maxNumberOfFile.isDefined) {
            S3
              .listBucket(conf.bucket, (conf.key.split("/").init.mkString("/") + "/").some)
              .withAttributes(s3ClientSettingsAttrs(conf))
              .runWith(Sink.seq[ListBucketResultContents])
              .map { contents =>
                contents
                  .sortWith((c1, c2) => c1.lastModified.compareTo(c2.lastModified) > 0)
                  .splitAt(maxNumberOfFile.get)
                  ._2
                  .map { content =>
                    debug(s"deleting ${content.key} - ${content.size} - ${content.lastModified}")
                    S3.deleteObject(conf.bucket, content.key)
                      .withAttributes(s3ClientSettingsAttrs(conf))
                      .runWith(Sink.ignore)
                  }
              }
          }
          ()
        }
    }

    def shouldWriteToS3(conf: S3Configuration) =
      (lastS3Write.get() + conf.writeEvery.toMillis) < System.currentTimeMillis()

    def ensureFileCreationAndRolling(conf: S3Configuration, maxFileSize: Long, maxNumberOfFile: Option[Int]): File = {
      implicit val ec: scala.concurrent.ExecutionContext = FileWriting.blockingEc
      val (key, path) = computeKeyAndPath(conf)
      val file        = path.toFile
      if (!file.exists()) {
        file.getParentFile.mkdirs()
        file.createNewFile()
        file
      } else {
        if (file.length() > maxFileSize) {
          debug(s"file '${path}' is too heavy, switching to next")
          counter.incrementAndGet()
          ts.set(System.currentTimeMillis())
          val (_, newpath) = computeKeyAndPath(conf)
          val newfile      = newpath.toFile
          newfile.getParentFile.mkdirs()
          newfile.createNewFile()
          writeToS3WithKeyAndPath(key, path, maxNumberOfFile, conf).map { _ =>
            path.toFile.delete()
            path.toFile.deleteOnExit()
            debug(s"deleting file '${path}' after S3 upload !")
          }
          newfile
        } else {
          file
        }
      }
    }

    def appendToCurrentFile(content: String, conf: S3Configuration, maxNumberOfFile: Option[Int]): Future[Unit] = {
      implicit val ec: scala.concurrent.ExecutionContext = FileWriting.blockingEc
      val (_, path)   = computeKeyAndPath(conf)
      debug(s"appending events to file '${path}'")
      if (shouldWriteToS3(conf)) {
        Future
          .apply(Files.write(path, content.getBytes, StandardOpenOption.APPEND))
          .andThen { case _ =>
            writeToS3(conf, maxNumberOfFile)
          }
          .map(_ => ())
      } else {
        Future.apply(Files.write(path, content.getBytes, StandardOpenOption.APPEND)).map(_ => ())
      }
    }
  }

  class S3Exporter(config: DataExporterConfig)(using ec: ExecutionContext, _env: Env)
      extends DefaultDataExporter(config)(using ec, _env)
      with S3Support {

    def env: Env            = _env
    def extension: String   = "ndjson"
    def contentType: String = "application/x-ndjson"

    override def send(evts: Seq[JsValue]): Future[ExportResult] = {
      exporter[S3ExporterSettings].map { exporterConfig =>
        val conf            = exporterConfig.config
        val file            = ensureFileCreationAndRolling(conf, exporterConfig.maxFileSize, exporterConfig.maxNumberOfFile)
        val fileIsNotEmpty  = file.length() > 0 && evts.nonEmpty
        val prefix          = if (fileIsNotEmpty) "\r\n" else ""
        val contentToAppend = evts.map(Json.stringify).mkString("\r\n")
        appendToCurrentFile(prefix + contentToAppend, conf, exporterConfig.maxNumberOfFile).map { _ =>
          ExportResult.ExportResultSuccess
        }
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }

    override def stop(): Future[Unit] = {
      exporter[S3ExporterSettings].map { exporterConfig =>
        val conf = exporterConfig.config
        writeToS3AndDelete(conf, exporterConfig.maxNumberOfFile)
      } getOrElse ().vfuture
    }
  }

  class GoReplayS3Exporter(config: DataExporterConfig)(using ec: ExecutionContext, _env: Env)
      extends DefaultDataExporter(config)(using ec, _env)
      with S3Support {

    def env: Env            = _env
    def extension: String   = "gor"
    def contentType: String = "application/x-goreplay"

    override def send(events: Seq[JsValue]): Future[ExportResult] = throw new RuntimeException(
      "send is not supported !!!"
    )

    override def sendWithSource(__events: Seq[JsValue], rawEvents: Seq[OtoroshiEvent]): Future[ExportResult] = {
      exporter[GoReplayS3Settings].map { exporterConfig =>
        val conf            = exporterConfig.s3
        ensureFileCreationAndRolling(conf, exporterConfig.maxFileSize, None)
        val contentToAppend = rawEvents
          .collect {
            case evt: TrafficCaptureEvent
                if exporterConfig.methods.isEmpty || exporterConfig.methods.contains(evt.request.method) =>
              evt.toGoReplayFormat(
                exporterConfig.captureRequests,
                exporterConfig.captureResponses,
                exporterConfig.preferBackendRequest,
                exporterConfig.preferBackendResponse
              )
          }
          .mkString("")
        appendToCurrentFile(contentToAppend, conf, None).map { _ =>
          ExportResult.ExportResultSuccess
        }
      } getOrElse {
        FastFuture.successful(ExportResult.ExportResultFailure("Bad config type !"))
      }
    }

    override def stop(): Future[Unit] = {
      exporter[GoReplayS3Settings].map { exporterConfig =>
        val conf = exporterConfig.s3
        writeToS3AndDelete(conf, None)
      } getOrElse ().vfuture
    }
  }

  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  sealed trait MetricSettingsKind

  object MetricSettingsKind {
    case object Counter extends MetricSettingsKind

    case object Histogram extends MetricSettingsKind

    case object Timer extends MetricSettingsKind
  }

  case class MetricSettings(
      id: String,
      selector: Option[String] = None,
      kind: MetricSettingsKind = MetricSettingsKind.Counter,
      eventType: Option[String] = None,
      labels: Map[String, String] = Map.empty
  ) extends Exporter {
    override def toJson: JsValue = Json.obj(
      "id"        -> id,
      "selector"  -> selector,
      "kind"      -> (kind match {
        case MetricSettingsKind.Counter   => "Counter"
        case MetricSettingsKind.Timer     => "Timer"
        case MetricSettingsKind.Histogram => "Histogram"
      }),
      "eventType" -> eventType,
      "labels"    -> labels
    )
  }

  object MetricSettings {
    val format = new Format[MetricSettings] {
      override def reads(json: JsValue): JsResult[MetricSettings] = Try {
        MetricSettings(
          id = (json \ "id").as[String],
          selector = (json \ "selector").asOpt[String],
          kind = (json \ "kind")
            .asOpt[String]
            .map {
              case "Counter"   => MetricSettingsKind.Counter
              case "Histogram" => MetricSettingsKind.Histogram
              case "Timer"     => MetricSettingsKind.Timer
            }
            .getOrElse(MetricSettingsKind.Counter),
          // a null event type is written for all the events, a missing one means the alert events
          eventType = (json \ "eventType") match {
            case JsDefined(JsNull) => None
            case _                 => (json \ "eventType").asOpt[String].getOrElse("AlertEvent").some
          },
          labels = (json \ "labels").asOpt[Map[String, String]].getOrElse(Map.empty)
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }

      override def writes(o: MetricSettings): JsValue = o.toJson
    }
  }

  case class CustomMetricsSettings(tags: Map[String, String] = Map.empty, metrics: Seq[MetricSettings] = Seq.empty)
      extends Exporter {
    def json: JsValue   = CustomMetricsSettings.format.writes(this)
    def toJson: JsValue = CustomMetricsSettings.format.writes(this)
  }

  object CustomMetricsSettings {
    val format = new Format[CustomMetricsSettings] {
      override def reads(json: JsValue): JsResult[CustomMetricsSettings] = Try {
        CustomMetricsSettings(
          tags = (json \ "tags").asOpt[Map[String, String]].getOrElse(Map.empty),
          metrics = (json \ "metrics")
            .asOpt[Seq[JsValue]]
            .map(metrics => metrics.map(metric => MetricSettings.format.reads(metric).get))
            .getOrElse(Seq.empty).toSeq
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }

      override def writes(o: CustomMetricsSettings): JsValue = Json.obj(
        "tags"    -> o.tags,
        "metrics" -> JsArray(o.metrics.map(_.toJson))
      )
    }
  }

  class CustomMetricsExporter(_config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(_config)(using ec, env) {

    def withEventLongValue(event: JsValue, selector: Option[String])(f: Long => Unit): Unit = {

      selector match {
        case None       => ()
        case Some(path) =>
          JsonOperationsHelper.getValueAtPath(path, event)._2.asOpt[Long] match {
            case None        => f(1)
            case Some(value) => f(value)
          }
      }
    }

    def extractLabels(labels: Map[String, String], event: JsValue): Map[String, String] = {
      labels.foldLeft(Map.empty[String, String]) { case (acc, label) =>
        acc + (label._2 -> JsonOperationsHelper
          .getValueAtPath(label._1, event)
          ._2
          .asOpt[String]
          .getOrElse(
            JsonOperationsHelper.getValueAtPath(label._1.replace("$at", "@"), event)._2.asOpt[String].getOrElse("")
          ))
      }
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      exporter[CustomMetricsSettings].foreach { exporterConfig =>
        events.foreach { event =>
          exporterConfig.metrics.map { metric =>
            val id                   =
              MetricId.build(metric.id).tagged((exporterConfig.tags ++ extractLabels(metric.labels, event)).asJava)
            val shouldTriggerOnType  = metric.eventType
              .map(typeSelector => (event \ "@type").asOpt[String].contains(typeSelector))
              .getOrElse(true)
            val shouldTriggerOnAlert = metric.eventType
              .map(typeSelector => (event \ "alert").asOpt[String].contains(typeSelector))
              .getOrElse(true)
            if (shouldTriggerOnType || shouldTriggerOnAlert) {
              metric.kind match {
                case MetricSettingsKind.Counter if metric.selector.isEmpty   =>
                  env.metrics.counterInc(id)
                case MetricSettingsKind.Counter if metric.selector.isDefined =>
                  withEventLongValue(event, metric.selector) { v =>
                    env.metrics.counterIncOf(id, v)
                  }
                case MetricSettingsKind.Histogram                            =>
                  withEventLongValue(event, metric.selector) { v =>
                    env.metrics.histogramUpdate(id, v)
                  }
                case MetricSettingsKind.Timer                                =>
                  withEventLongValue(event, metric.selector) { v =>
                    env.metrics.timerUpdate(id, v, TimeUnit.MILLISECONDS)
                  }
                case _ =>
              }
            }
          }
        }
      }
      FastFuture.successful(ExportResult.ExportResultSuccess)
    }
  }

  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  case class WasmExporterSettings(params: JsObject, wasmRef: Option[String]) extends Exporter {
    def json: JsValue   = WasmExporterSettings.format.writes(this)
    def toJson: JsValue = json
  }

  object WasmExporterSettings {
    val format = new Format[WasmExporterSettings] {
      override def reads(json: JsValue): JsResult[WasmExporterSettings] = Try {
        WasmExporterSettings(
          params = json.select("params").asOpt[JsObject].getOrElse(Json.obj()),
          wasmRef = json.select("wasm_ref").asOpt[String].filter(_.trim.nonEmpty)
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }

      override def writes(o: WasmExporterSettings): JsValue = Json.obj(
        "params"   -> o.params,
        "wasm_ref" -> o.wasmRef.map(JsString.apply).getOrElse(JsNull).asValue
      )
    }
  }

  class WasmExporter(_config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(_config)(using ec, env) {
    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      exporter[WasmExporterSettings]
        .flatMap { exporterConfig =>
          exporterConfig.wasmRef
            .flatMap(id => env.proxyState.wasmPlugin(id))
            .map { plugin =>
              val attrs = TypedMap.empty.some
              val ctx   = FakeWasmContext(exporterConfig.params).some
              val input = Json.obj(
                "params" -> exporterConfig.params,
                "config" -> configUnsafe.json
              )
              // println(s"call send: ${events.size}")
              env.wasmIntegration.wasmVmFor(plugin.config).flatMap {
                case None          => ExportResult.ExportResultFailure("plugin not found !").vfuture
                case Some((vm, _)) =>
                  vm.call(
                    WasmFunctionParameters
                      .ExtismFuntionCall("export_events", (input ++ Json.obj("events" -> JsArray(events))).stringify),
                    None
                  ).map {
                    case Left(err)  => ExportResult.ExportResultFailure(err.stringify)
                    case Right(res) =>
                      res._1.parseJson.select("error").asOpt[JsValue] match {
                        case None        => ExportResult.ExportResultSuccess
                        case Some(error) => ExportResult.ExportResultFailure(error.stringify)
                      }
                  }.recover { case e =>
                    e.printStackTrace()
                    ExportResult.ExportResultFailure(e.getMessage)
                  }.andThen { case _ =>
                    vm.release()
                  }
              }
            }
        }
        .getOrElse(ExportResult.ExportResultSuccess.vfuture)
    }
  }

  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

  case class OtlpMetricsExporterSettings(
      otlp: OtlpSettings,
      tags: Map[String, String] = Map.empty,
      metrics: Seq[MetricSettings] = Seq.empty
  ) extends Exporter {
    override def toJson: JsValue = OtlpMetricsExporterSettings.format.writes(this)
  }

  object OtlpMetricsExporterSettings {
    val format = new Format[OtlpMetricsExporterSettings] {
      override def writes(o: OtlpMetricsExporterSettings): JsValue             = Json.obj(
        "type"    -> "otlp-metrics",
        "tags"    -> o.tags,
        "metrics" -> JsArray(o.metrics.map(_.toJson)),
        "otlp"    -> o.otlp.json
      )
      override def reads(json: JsValue): JsResult[OtlpMetricsExporterSettings] = Try {
        OtlpMetricsExporterSettings(
          otlp = json.select("otlp").asOpt[JsObject].map(o => OtlpSettings.format.reads(o)).map(_.get).get,
          tags = json.select("tags").asOpt[Map[String, String]].getOrElse(Map.empty[String, String]),
          metrics = json
            .select("metrics")
            .asOpt[Seq[JsValue]]
            .map(arr => arr.flatMap(v => MetricSettings.format.reads(v).asOpt))
            .getOrElse(Seq.empty).toSeq
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }
    }
  }

  case class OtlpLogsExporterSettings(otlp: OtlpSettings) extends Exporter {
    override def toJson: JsValue = OtlpLogsExporterSettings.format.writes(this)
  }

  object OtlpLogsExporterSettings {
    val format = new Format[OtlpLogsExporterSettings] {
      override def writes(o: OtlpLogsExporterSettings): JsValue             = Json.obj(
        "type" -> "otlp-logs",
        "otlp" -> o.otlp.json
      )
      override def reads(json: JsValue): JsResult[OtlpLogsExporterSettings] = Try {
        OtlpLogsExporterSettings(
          otlp = json.select("otlp").asOpt[JsObject].map(o => OtlpSettings.format.reads(o)).map(_.get).get
        )
      } match {
        case Failure(e) => JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }
    }
  }

  class OtlpLogExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    override def send(events: Seq[JsValue]): Future[ExportResult] = exporter[OtlpLogsExporterSettings] match {
      case None                 => ExportResult.ExportResultFailure("Bad config type !").vfuture
      case Some(exporterConfig) =>
        try {
          val sdk    = OtlpSettings.sdkFor(config.id, config.name, exporterConfig.otlp, env)
          val logger = sdk.sdk.getSdkLoggerProvider.get(env.clusterConfig.name)
          events.foreach { evt =>
            val isAlert = evt.select("@type").asOpt[String].contains("AlertEvent")
            logger
              .logRecordBuilder()
              .setSeverity(if (isAlert) Severity.ERROR else Severity.INFO)
              .setBody(evt.stringify)
              //.setAllAttributes() // TODO
              .emit()
          }
          ExportResult.ExportResultSuccess.vfuture
        } catch {
          case e: Throwable => ExportResult.ExportResultFailure(e.getMessage).vfuture
        }
    }
  }

  class OtlpMetricsExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    override def send(events: Seq[JsValue]): Future[ExportResult] = exporter[OtlpMetricsExporterSettings] match {
      case None                 => ExportResult.ExportResultFailure("Bad config type !").vfuture
      case Some(exporterConfig) => {
        val sdk   = OtlpSettings.sdkFor(config.id, config.name, exporterConfig.otlp, env)
        val meter = new OpenTelemetryMeter(
          sdk,
          sdk.sdk
            .meterBuilder(env.clusterConfig.name)
            .setInstrumentationVersion(env.otoroshiVersion)
            .build()
        )
        events.foreach { event =>
          exporterConfig.metrics.map { metric =>
            try {
              val labels: Map[String, String] = exporterConfig.tags ++ extractLabels(metric.labels, event)
              val attributes                  = labels
                .foldLeft(io.opentelemetry.api.common.Attributes.builder()) { case (builder, (a, b)) =>
                  builder.put(a, b)
                }
                .build()
              val id                          = metric.id
              val shouldTriggerOnType         = metric.eventType
                .map(typeSelector => (event \ "@type").asOpt[String].contains(typeSelector))
                .getOrElse(true)
              val shouldTriggerOnAlert        = metric.eventType
                .map(typeSelector => (event \ "alert").asOpt[String].contains(typeSelector))
                .getOrElse(true)
              if (shouldTriggerOnType || shouldTriggerOnAlert) {
                metric.kind match {
                  case MetricSettingsKind.Counter if metric.selector.isEmpty   =>
                    meter.withLongCounter(id).add(1L, attributes)
                  case MetricSettingsKind.Counter if metric.selector.isDefined =>
                    withEventLongValue(event, metric.selector) { v =>
                      meter.withLongCounter(id).add(Math.abs(v), attributes)
                    }
                  case MetricSettingsKind.Histogram                            =>
                    withEventLongValue(event, metric.selector) { v =>
                      meter.withLongHistogram(id).record(Math.abs(v), attributes)
                    }
                  case MetricSettingsKind.Timer                                =>
                    withEventLongValue(event, metric.selector) { v =>
                      meter.withTimer(id).record(Math.abs(FiniteDuration(v, TimeUnit.MILLISECONDS).toNanos), attributes)
                    }
                  case _ =>
                }
              }
            } catch {
              case e: Throwable => e.printStackTrace()
            }
          }
        }
        ExportResult.ExportResultSuccess.vfuture
      }
    }

    def withEventLongValue(event: JsValue, selector: Option[String])(f: Long => Unit): Unit = {
      selector match {
        case None       => ()
        case Some(path) =>
          JsonOperationsHelper.getValueAtPath(path, event)._2.asOpt[Long] match {
            case None        => f(1)
            case Some(value) => f(value)
          }
      }
    }

    def extractLabels(labels: Map[String, String], event: JsValue): Map[String, String] = {
      labels.foldLeft(Map.empty[String, String]) { case (acc, label) =>
        acc + (label._2 -> JsonOperationsHelper
          .getValueAtPath(label._1, event)
          ._2
          .asOpt[String]
          .getOrElse(
            JsonOperationsHelper.getValueAtPath(label._1.replace("$at", "@"), event)._2.asOpt[String].getOrElse("")
          ))
      }
    }
  }

  class PostgresExporter(config: DataExporterConfig)(using ec: ExecutionContext, env: Env)
      extends DefaultDataExporter(config)(using ec, env) {

    import otoroshi.storage.drivers.reactivepg.pgimplicits.*
    import io.vertx.pgclient.PgBuilder
    import io.vertx.sqlclient.Pool
    import io.vertx.sqlclient.{PoolOptions, Tuple => VertxTuple}
    import io.vertx.core.json.JsonObject
    import scala.jdk.CollectionConverters.*

    private val poolRef        = new AtomicReference[Pool](null)
    private val lastCleanupRef = new AtomicReference[Long](0L)

    private def initTable(pool: Pool, settings: PostgresExporterSettings): Future[Unit] = {
      pool
        .query(s"CREATE SCHEMA IF NOT EXISTS ${settings.schema};")
        .executeAsync()
        .flatMap { _ =>
          pool
            .query(s"""
              |CREATE TABLE IF NOT EXISTS ${settings.schema}.${settings.table} (
              |  id         TEXT        NOT NULL,
              |  timestamp  TIMESTAMPTZ NOT NULL,
              |  service    TEXT        NOT NULL DEFAULT '',
              |  service_id TEXT        NOT NULL DEFAULT '',
              |  env        TEXT        NOT NULL DEFAULT '',
              |  event      JSONB       NOT NULL DEFAULT '{}'::jsonb,
              |  PRIMARY KEY (id)
              |);
            """.stripMargin)
            .executeAsync()
        }
        .map(_ => ())
    }

    override def start(): Future[Unit] = {
      exporter[PostgresExporterSettings]
        .map { settings =>
          val pool = PgBuilder.pool().connectingTo(settings.connectOptions).`with`(new PoolOptions().setMaxSize(settings.poolSize)).build()
          poolRef.set(pool)
          initTable(pool, settings).recover { case e: Throwable =>
            logger.error(
              s"[postgres-exporter] Error while initializing table '${settings.schema}.${settings.table}'",
              e
            )
          }
        }
        .getOrElse(FastFuture.successful(()))
    }

    override def stop(): Future[Unit] = {
      Option(poolRef.getAndSet(null)).foreach(_.close())
      FastFuture.successful(())
    }

    def tuple(any: AnyRef): VertxTuple = {
      val tuple = new ArrayTuple(1)
      tuple.addValue(any)
      tuple
    }

    private def cleanupOldEvents(pool: Pool, settings: PostgresExporterSettings): Future[Unit] = {
      if (settings.retentionDays > 0) {
        val now           = System.currentTimeMillis()
        val last          = lastCleanupRef.get()
        val oneHourMillis = 3600000L
        if (now - last > oneHourMillis && lastCleanupRef.compareAndSet(last, now)) {
          val cutoff = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusDays(settings.retentionDays.toLong)
          pool
            .preparedQuery(s"DELETE FROM ${settings.schema}.${settings.table} WHERE timestamp < $$1")
            .execute(tuple(cutoff))
            .scala
            .map { rs =>
              logger.info(
                s"[postgres-exporter] Cleaned up ${rs.rowCount()} events older than $cutoff from '${settings.schema}.${settings.table}'"
              )
            }
            .recover { case e: Throwable =>
              lastCleanupRef.set(last)
              logger.error(
                s"[postgres-exporter] Error while cleaning up old events from '${settings.schema}.${settings.table}'",
                e
              )
            }
        } else {
          FastFuture.successful(())
        }
      } else {
        FastFuture.successful(())
      }
    }

    override def send(events: Seq[JsValue]): Future[ExportResult] = {
      Option(poolRef.get()) match {
        case None       => FastFuture.successful(ExportResult.ExportResultFailure("PostgreSQL pool not initialized"))
        case Some(pool) =>
          exporter[PostgresExporterSettings] match {
            case None           => FastFuture.successful(ExportResult.ExportResultFailure("Bad config type!"))
            case Some(settings) =>
              cleanupOldEvents(pool, settings)
              val tuples: java.util.List[VertxTuple] = events.map { event =>
                val id        = event.select("@id").asOpt[String].getOrElse(IdGenerator.uuid)
                val timestamp = event
                  .select("@timestamp")
                  .asOpt[Long]
                  .map(ts => java.time.Instant.ofEpochMilli(ts).atOffset(java.time.ZoneOffset.UTC))
                  .orElse(
                    event
                      .select("@timestamp")
                      .asOpt[String]
                      .flatMap(s => scala.util.Try(java.time.OffsetDateTime.parse(s)).toOption)
                  )
                  .getOrElse(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC))
                val service   = event.select("@service").asOpt[String].getOrElse("")
                val serviceId = event.select("@serviceId").asOpt[String].getOrElse("")
                val envStr    = event.select("@env").asOpt[String].getOrElse("")
                VertxTuple.from(
                  Array[AnyRef](id, timestamp, service, serviceId, envStr, new JsonObject(Json.stringify(event)))
                )
              }.asJava
              pool
                .preparedQuery(
                  s"""INSERT INTO ${settings.schema}.${settings.table} (id, timestamp, service, service_id, env, event)
                     |VALUES ($$1, $$2, $$3, $$4, $$5, $$6::jsonb)
                     |ON CONFLICT (id) DO NOTHING;""".stripMargin
                )
                .executeBatch(tuples)
                .scala
                .map(_ => ExportResult.ExportResultSuccess: ExportResult)
                .recover { case e: Throwable =>
                  logger.error(
                    s"[postgres-exporter] Error while inserting events into '${settings.schema}.${settings.table}'",
                    e
                  )
                  ExportResult.ExportResultFailure(e.getMessage)
                }
          }
      }
    }
  }
}

class DataExporterUpdateJob extends Job {

  private val logger = Logger("otoroshi-data-exporter-update-job")

  override def categories: Seq[NgPluginCategory] = Seq.empty

  override def uniqueId: JobId = JobId("io.otoroshi.core.events.DataExporterUpdateJob")

  override def name: String = "Otoroshi data exporter update job"

  override def jobVisibility: JobVisibility = JobVisibility.Internal

  override def kind: JobKind = JobKind.ScheduledEvery

  override def initialDelay(ctx: JobContext, env: Env): Option[FiniteDuration] = 10.seconds.some

  override def interval(ctx: JobContext, env: Env): Option[FiniteDuration] = 10.seconds.some

  override def starting: JobStarting = JobStarting.Automatically

  override def instantiation(ctx: JobContext, env: Env): JobInstantiation =
    JobInstantiation.OneInstancePerOtoroshiInstance

  override def predicate(ctx: JobContext, env: Env): Option[Boolean] = None

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    FastFuture.successful(env.otoroshiEventsActor ! UpdateExporters)
  }
}
