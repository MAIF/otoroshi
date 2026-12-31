package otoroshi.events

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.apache.pekko.actor.{Actor, ActorRef, PoisonPill, Props, Terminated}
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.http.scaladsl.util.FastFuture.*
import org.apache.pekko.stream.scaladsl.{Keep, Sink, Source}
import org.apache.pekko.stream.{OverflowStrategy, QueueOfferResult}
import otoroshi.cluster.ClusterMode
import otoroshi.env.Env
import otoroshi.events.impl.{ElasticReadsAnalytics, ElasticWritesAnalytics, WebHookAnalytics}
import otoroshi.models.*
import org.joda.time.DateTime
import otoroshi.next.models.NgRoute
import otoroshi.plugins.useragent.UserAgentHelper
import otoroshi.ssl.P12Helper
import otoroshi.tcp.TcpService
import otoroshi.utils.TypedMap
import play.api.Logger
import play.api.libs.json.*
import otoroshi.utils.json.JsonImplicits.*
import otoroshi.utils.syntax.implicits.{BetterJsReadable, BetterJsValue, BetterSyntax}

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

case object SendToAnalytics

/*
object AnalyticsActor {
  def props(exporter: DataExporterConfig)(using env: Env) = Props(new AnalyticsActor(exporter))
}

class AnalyticsActor(exporter: DataExporterConfig)(using env: Env) extends Actor {

  implicit lazy val ec: scala.concurrent.ExecutionContext = env.analyticsExecutionContext

  lazy val logger = Logger("otoroshi-analytics-actor")

  lazy val kafkaWrapperAnalytics = new KafkaWrapper(env.analyticsActorSystem, env, _.topic)
  lazy val kafkaWrapperAudit     = new KafkaWrapper(env.analyticsActorSystem, env, _.topic)

  lazy val stream = Source
    .queue[AnalyticEvent](50000, OverflowStrategy.dropHead)
    .mapAsync(5)(evt => evt.toEnrichedJson)
    .groupedWithin(env.maxWebhookSize, FiniteDuration(env.analyticsWindow, TimeUnit.SECONDS))
    .filter(_.nonEmpty)
    .mapAsync(5) { evts =>
      logger.debug(s"SEND_TO_ANALYTICS_HOOK: will send ${evts.size} evts")
      env.datastores.globalConfigDataStore.singleton().fast.map { config =>
        logger.debug("SEND_TO_ANALYTICS_HOOK: " + config.analyticsWebhooks)
        config.kafkaConfig.foreach { kafkaConfig =>
          evts.foreach {
            case evt: AuditEvent => kafkaWrapperAudit.publish(evt)(env, kafkaConfig)
            case evt             => kafkaWrapperAnalytics.publish(evt)(env, kafkaConfig)
          }
          if (config.kafkaConfig.isEmpty) {
            kafkaWrapperAnalytics.close()
            kafkaWrapperAudit.close()
          }
        }

        val service: AnalyticsWritesService = exporter.config match {
          case c: ElasticAnalyticsConfig => new ElasticWritesAnalytics(c, env)
          case c: Webhook => new WebHookAnalytics(c, config)
        }

        service.publish(evts)
      }
    }

  lazy val (queue, done) = stream.toMat(Sink.ignore)(Keep.both).run()(env.analyticsMaterializer)

  override def receive: Receive = {
    case ge: AnalyticEvent => {
      logger.debug("SEND_TO_ANALYTICS: Event sent to stream")
      val myself = self
      queue.offer(ge).andThen {
        case Success(QueueOfferResult.Enqueued) => logger.debug("SEND_TO_ANALYTICS: Event enqueued")
        case Success(QueueOfferResult.Dropped) =>
          logger.error("SEND_TO_ANALYTICS_ERROR: Enqueue Dropped AnalyticEvent :(")
        case Success(QueueOfferResult.QueueClosed) =>
          logger.error("SEND_TO_ANALYTICS_ERROR: Queue closed :(")
          context.stop(myself)
        case Success(QueueOfferResult.Failure(t)) =>
          logger.error("SEND_TO_ANALYTICS_ERROR: Enqueue Failure AnalyticEvent :(", t)
          context.stop(myself)
        case Failure(e: org.apache.pekko.stream.StreamDetachedException) if env.liveJs =>
          // silently ignore in dev
        case e =>
          logger.error(s"SEND_TO_ANALYTICS_ERROR: analytics actor error : ${e}")
          context.stop(myself)
      }
      env.datastores.globalConfigDataStore.latestSafe.filter(_.logAnalyticsOnServer).foreach(_ => ge.log())
    }
    case _ =>
  }
}

class AnalyticsActorSupervizer(env: Env) extends Actor {

  lazy val logger    = Logger("otoroshi-analytics-actor-supervizer")

  implicit val e: otoroshi.env.Env = env
  implicit val ec: scala.concurrent.ExecutionContext = env.analyticsExecutionContext

  val namesAndRefs: Map[ActorRef, Tuple2[String, DataExporterConfig]] = Map.empty

  // override def supervisorStrategy: SupervisorStrategy =
  //   OneForOneStrategy() {
  //     case e =>
  //       Restart
  //   }

  override def receive: Receive = {
    case Terminated(ref) =>
      logger.debug("Restarting analytics actor child")
      context.watch(context.actorOf(AnalyticsActor.props(namesAndRefs(ref)._2)(env), namesAndRefs(ref)._1))
    case evt => context.children.map(_ ! evt)
  }

  override def preStart(): Unit = {
    env.datastores.dataExporterConfigDataStore.findAll().fast.map { dataExporters =>
      dataExporters.foreach(exporter => {
        val childName = s"analytics-actor-${exporter.id}"
        if (context.child(childName).isEmpty) {
          logger.debug(s"Starting new child $childName")
          val ref = context.actorOf(AnalyticsActor.props(exporter)(env), childName)
          namesAndRefs + (ref -> (childName -> exporter))
          context.watch(ref)
        }
      })

    }
  }

  override def postStop(): Unit =
    context.children.foreach(_ ! PoisonPill)
}

object AnalyticsActorSupervizer {
  def props(using env: Env) = Props(new AnalyticsActorSupervizer(env))
}
 */

object AnalyticEvent {
  lazy val logger = Logger("otoroshi-analytics-event")
  def generic(typ: String, `@service`: String = "Otoroshi", `@serviceId`: String = "")(
      additionalPayload: JsObject
  )(using env: Env): GenericAnalytic = {
    GenericAnalytic(typ, env, `@service`, `@serviceId`)(additionalPayload)
  }
}

trait OtoroshiEvent {
  def `@id`: String
  def `@timestamp`: DateTime
  def toJson(using _env: Env): JsValue
  def toEnrichedJson(using _env: Env, ec: ExecutionContext): Future[JsValue] = FastFuture.successful(toJson(using _env))
  def dispatch()(using env: Env): Unit = {
    env.scriptManager.dispatchEvent(this)(using env.analyticsExecutionContext)
  }
}

trait AnalyticEvent extends OtoroshiEvent {

  def `@type`: String
  def `@id`: String
  def `@timestamp`: DateTime
  def `@service`: String
  def `@serviceId`: String
  def fromOrigin: Option[String]
  def fromUserAgent: Option[String]

  def toJson(using _env: Env): JsValue
  override def toEnrichedJson(using _env: Env, ec: ExecutionContext): Future[JsValue] = {
    val jsonObject = toJson(using _env).as[JsObject]
    val uaDetails  = (jsonObject \ "userAgentInfo").asOpt[JsValue] match {
      case Some(details) => details.future
      case None          =>
        fromUserAgent match {
          case None     => JsNull.future
          case Some(ua) =>
            _env.datastores.globalConfigDataStore.latestSafe match {
              case None                                              => JsNull.future
              case Some(config) if !config.userAgentSettings.enabled => JsNull.future
              case Some(config)                                      =>
                config.userAgentSettings.find(ua).map {
                  case None          => JsNull
                  case Some(details) => details
                }
            }
        }
    }
    val fOrigin    = (jsonObject \ "geolocationInfo").asOpt[JsValue] match {
      case Some(details) => FastFuture.successful(details)
      case None          =>
        fromOrigin match {
          case None            => FastFuture.successful(JsNull)
          case Some(ipAddress) => {
            _env.datastores.globalConfigDataStore.latestSafe match {
              case None                                                => FastFuture.successful(JsNull)
              case Some(config) if !config.geolocationSettings.enabled => FastFuture.successful(JsNull)
              case Some(config)                                        =>
                config.geolocationSettings.find(ipAddress).map {
                  case None          => JsNull
                  case Some(details) => details
                }
            }
          }
        }
    }

    for {
      originDetails <- fOrigin
      ua            <- uaDetails
    } yield {
      jsonObject ++ Json.obj(
        "user-agent-details" -> ua,
        "origin-details"     -> originDetails,
        "instance-number"    -> _env.number,
        "instance-name"      -> _env.name,
        "instance-zone"      -> _env.clusterConfig.relay.location.zone,
        "instance-region"    -> _env.clusterConfig.relay.location.region,
        "instance-dc"        -> _env.clusterConfig.relay.location.datacenter,
        "instance-provider"  -> _env.clusterConfig.relay.location.provider,
        "instance-rack"      -> _env.clusterConfig.relay.location.rack,
        "cluster-mode"       -> _env.clusterConfig.mode.name,
        "cluster-name"       -> (_env.clusterConfig.mode match {
          case ClusterMode.Worker => _env.clusterConfig.worker.name
          case ClusterMode.Leader => _env.clusterConfig.leader.name
          case _                  => "none"
        })
      )
    }
  }

  def toAnalytics()(using env: Env): Unit = {
    dispatch()(using env)
    env.otoroshiEventsActor ! this
  }

  def log()(using _env: Env, ec: ExecutionContext): Unit = {
    toEnrichedJson.map(e => AnalyticEvent.logger.info(Json.stringify(e)))
  }
}

case class GenericAnalytic(typ: String, env: Env, `@service`: String = "Otoroshi", `@serviceId`: String = "")(
    additionalPayload: JsObject
) extends AnalyticEvent {

  val `@id`: String                 = env.snowflakeGenerator.nextIdStr()
  val `@timestamp`: DateTime        = DateTime.now()
  val fromOrigin: Option[String]    = None
  val fromUserAgent: Option[String] = None
  val `@type`: String               = typ

  override def toJson(using _env: Env): JsValue = {
    Json.obj(
      "@id"        -> `@id`,
      "@timestamp" -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"      -> `@type`,
      "@product"   -> _env.eventsName,
      "@serviceId" -> `@serviceId`,
      "@service"   -> `@service`,
      "@env"       -> env.env
    ) ++ additionalPayload
  }
}

case class Identity(
    identityType: String,
    identity: String,
    label: String,
    tags: Seq[String],
    metadata: Map[String, String],
    // the api, plan and subscription of the apikey of the call, so that its usage can be counted per plan and per
    // subscription. The subscription is empty for a consumer a plan mints on the fly
    apiRef: Option[otoroshi.next.models.ApiRef] = None
) {
  def json: JsValue = Identity.format.writes(this)
}

object Identity {
  implicit val format: play.api.libs.json.Format[Identity] = new Format[Identity] {
    override def writes(o: Identity): JsValue             = Json.obj(
      "identityType" -> o.identityType,
      "identity"     -> o.identity,
      "label"        -> o.label,
      "metadata"     -> o.metadata,
      "tags"         -> o.tags,
      "apiRef"       -> o.apiRef.map(_.json).getOrElse(JsNull).as[JsValue]
    )
    override def reads(json: JsValue): JsResult[Identity] = scala.util.Try {
      Identity(
        identityType = json.select("identityType").asString,
        identity = json.select("identity").asString,
        label = json.select("label").asString,
        metadata = json.select("metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
        tags = json.select("tags").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
        apiRef = json.select("apiRef").asOpt[JsObject].flatMap(ref => otoroshi.next.models.ApiRef.format.reads(ref).asOpt)
      )
    } match {
      case Success(s) => JsSuccess(s)
      case Failure(e) => JsError(e.getMessage)
    }
  }

  // the identity of a call made with an apikey, the same in every event
  def fromApikey(apikey: ApiKey): Identity = Identity(
    identityType = "APIKEY",
    identity = apikey.clientId,
    label = apikey.clientName,
    tags = apikey.tags,
    metadata = apikey.metadata,
    apiRef = apikey.apiRef
  )

  def fromPrivateAppsUser(user: PrivateAppsUser): Identity = Identity(
    identityType = "PRIVATEAPP",
    identity = user.email,
    label = user.name,
    tags = user.tags,
    metadata = user.metadata
  )

  // the apikey of the call first, then the user of a private app
  def of(apikey: Option[ApiKey], user: Option[PrivateAppsUser]): Option[Identity] =
    apikey.map(fromApikey).orElse(user.map(fromPrivateAppsUser))

  def from(attrs: TypedMap): Option[Identity] =
    of(
      attrs.get(otoroshi.plugins.Keys.ApiKeyKey).orElse(attrs.get(otoroshi.plugins.Keys.ErrorApiKeyKey)),
      attrs.get(otoroshi.plugins.Keys.UserKey)
    )
}

case class Location(host: String, scheme: String, uri: String)

object Location {
  implicit val format: play.api.libs.json.OFormat[Location] = Json.format[Location]
}

case class Header(key: String, value: String)

object Header {
  implicit val format: play.api.libs.json.OFormat[Header] = Json.format[Header]
  def apply(tuple: (String, String)): Header = Header(tuple._1, tuple._2)
}

case class DataInOut(dataIn: Long, dataOut: Long)

object DataInOut {
  implicit val fmt: play.api.libs.json.OFormat[DataInOut] = Json.format[DataInOut]
}

case class OtoroshiViz(fromTo: String, from: String, to: String, fromLbl: String, toLbl: String) {
  def toJson = OtoroshiViz.format.writes(this)
}

object OtoroshiViz {
  implicit val format: play.api.libs.json.OFormat[OtoroshiViz] = Json.format[OtoroshiViz]
}

case class GatewayEvent(
    `@type`: String = "GatewayEvent",
    `@id`: String,
    `@timestamp`: DateTime,
    `@calledAt`: DateTime,
    reqId: String,
    parentReqId: Option[String],
    protocol: String,
    to: Location,
    target: Location,
    url: String,
    method: String,
    from: String,
    env: String,
    backendDuration: Long,
    duration: Long,
    requestStreamingDuration: Long,
    responseStreamingDuration: Long,
    backendResponseStreamingDuration: Long,
    overhead: Long,
    cbDuration: Long,
    overheadWoCb: Long,
    callAttempts: Int,
    data: DataInOut,
    status: Int,
    headers: Seq[Header],
    headersOut: Seq[Header],
    otoroshiHeadersIn: Seq[Header],
    otoroshiHeadersOut: Seq[Header],
    extraInfos: Option[JsObject],
    responseChunked: Boolean,
    identity: Option[Identity] = None,
    gwError: Option[String] = None,
    err: Boolean, // = false,
    `@serviceId`: String,
    `@service`: String,
    descriptor: Option[ServiceDescriptor],
    route: Option[NgRoute] = None,
    matchedJwtVerifier: Option[JwtVerifier] = None,
    `@product`: String = "--",
    remainingQuotas: RemainingQuotas,
    viz: Option[OtoroshiViz],
    clientCertChain: Seq[String] = Seq.empty[String],
    userAgentInfo: Option[JsValue],
    geolocationInfo: Option[JsValue],
    extraAnalyticsData: Option[JsObject]
) extends AnalyticEvent {
  override def fromOrigin: Option[String]    = Some(from)
  override def fromUserAgent: Option[String] = headers.find(h => h.key.toLowerCase() == "user-agent").map(_.value)
  def toJson(using _env: Env): JsValue    = GatewayEvent.writes(this, _env)
}

object GatewayEvent {

  // an exported event carries no secret: the values of the headers holding credentials are masked, and so are the
  // fields holding a secret in the configurations the event embeds (route, legacy descriptor, jwt verifier). the
  // fields are recognised by their name, which catches the settings of otoroshi, not a secret stored under any key
  val masked: String       = "********"
  private val secretFields   = Set(
    "authorization",
    "apikey",
    "apikeyprivate",
    "biscuitprivkey",
    "biscuitpubkey",
    "clientcertkey",
    "encryptionkey",
    "keypass",
    "licensekey",
    "privkey",
    "secretkey",
    "signingkey",
    "triggerkey"
  )
  private val secretSuffixes = Seq("secret", "password", "passphrase", "privatekey", "token", "bearer")
  // the fields holding an url, whose query string can hold a secret too
  private val urlFields      = Set("url", "uri", "relativeuri", "absoluteuri")

  // the names are compared without their case nor their separators: clientSecret, client_secret and client-secret
  private def normalized(name: String): String = name.toLowerCase.replace("_", "").replace("-", "")

  def isSecretField(name: String): Boolean = {
    val field = normalized(name)
    secretFields.contains(field) || secretSuffixes.exists(suffix => field.endsWith(suffix))
  }

  // the values of the secret parameters of the query string of an url are masked, the rest of it is left as it is
  def maskUrl(url: String): String = {
    val start = url.indexOf('?')
    if (start < 0) url
    else {
      val end   = url.indexOf('#', start) match {
        case -1  => url.length
        case idx => idx
      }
      val query = url
        .substring(start + 1, end)
        .split("&", -1)
        .map { param =>
          val idx = param.indexOf('=')
          if (idx > 0 && idx < param.length - 1 && isSecretField(paramName(param.substring(0, idx))))
            s"${param.substring(0, idx)}=$masked"
          else param
        }
        .mkString("&")
      s"${url.substring(0, start)}?$query${url.substring(end)}"
    }
  }

  private def paramName(raw: String): String =
    Try(URLDecoder.decode(raw, StandardCharsets.UTF_8)).getOrElse(raw)

  private def maskLocation(location: Location): Location = location.copy(uri = maskUrl(location.uri))

  def credentialHeaders(env: Env): Set[String] =
    Set(
      "authorization",
      "proxy-authorization",
      "cookie",
      "set-cookie",
      env.Headers.OtoroshiClientSecret,
      env.Headers.OtoroshiAuthorization,
      env.Headers.OtoroshiBearer,
      env.Headers.OtoroshiJWTAuthorization,
      env.Headers.OtoroshiBasicAuthorization,
      P12Helper.PasswordHeader
    ).map(_.toLowerCase)

  def maskHeaders(headers: Seq[Header], credentials: Set[String]): Seq[Header] =
    if (credentials.isEmpty) headers
    else headers.map(h => if (credentials.contains(h.key.toLowerCase)) h.copy(value = masked) else h)

  def maskSecrets(value: JsValue): JsValue = value match {
    case JsObject(fields) =>
      JsObject(fields.map {
        case (key, JsString(s)) if s.nonEmpty && isSecretField(key) => (key, JsString(masked))
        case (key, v)                                                => (key, maskSecrets(v))
      })
    case JsArray(values)  => JsArray(values.map(maskSecrets))
    case other            => other
  }

  // the json embedded in an exported alert or report (route, request, flow contexts): the secret fields, the values
  // of the credential headers, of the cookies and of the secret parameters of the urls are masked, unless
  // app.events.maskSecrets is disabled
  def maskEmbeddedJson(value: JsValue, env: Env): JsValue =
    if (env.maskSecretsInEvents) maskEmbeddedJsonWith(value, credentialHeaders(env)) else value

  private def maskEmbeddedJsonWith(value: JsValue, headers: Set[String]): JsValue = value match {
    case JsObject(entries) =>
      JsObject(entries.map {
        case (key, JsString(s)) if s.nonEmpty && (headers.contains(key.toLowerCase) || isSecretField(key)) =>
          (key, JsString(masked))
        case (key, JsString(s)) if urlFields.contains(normalized(key))            => (key, JsString(maskUrl(s)))
        // the parameters of a query string, which can have several values
        case (key, JsArray(values)) if isSecretField(key)                          =>
          (key, JsArray(values.map {
            case JsString(s) if s.nonEmpty => JsString(masked)
            case other                     => maskEmbeddedJsonWith(other, headers)
          }))
        case (key, JsArray(cookies)) if key.toLowerCase == "cookies"               =>
          (key, JsArray(cookies.map {
            case cookie: JsObject if cookie.value.contains("value") => cookie ++ Json.obj("value" -> masked)
            case other                                             => maskEmbeddedJsonWith(other, headers)
          }))
        case (key, v)                                                              => (key, maskEmbeddedJsonWith(v, headers))
      })
    case JsArray(values)   => JsArray(values.map(maskEmbeddedJsonWith(_, headers)))
    case other             => other
  }

  def writes(o: GatewayEvent, env: Env): JsValue = {
    // app.events.maskSecrets (OTOROSHI_EVENTS_MASK_SECRETS) turns the masking off
    val mask                            = env.maskSecretsInEvents
    val credentials                     = if (mask) credentialHeaders(env) else Set.empty[String]
    def secrets(json: JsValue): JsValue = if (mask) maskSecrets(json) else json
    Json.obj(
      "@type"                            -> o.`@type`,
      "@id"                              -> o.`@id`,
      "@timestamp"                       -> o.`@timestamp`,
      "@callAt"                          -> o.`@calledAt`,
      "reqId"                            -> o.reqId,
      "parentReqId"                      -> o.parentReqId.map(l => JsString(l)).getOrElse(JsNull).as[JsValue],
      "protocol"                         -> o.protocol,
      "to"                               -> Location.format.writes(if (mask) maskLocation(o.to) else o.to),
      "target"                           -> Location.format.writes(if (mask) maskLocation(o.target) else o.target),
      "url"                              -> (if (mask) maskUrl(o.url) else o.url),
      "method"                           -> o.method,
      "from"                             -> o.from,
      "@env"                             -> o.env,
      "backendDuration"                  -> o.backendDuration,
      "duration"                         -> o.duration,
      "requestStreamingDuration"         -> o.requestStreamingDuration,
      "responseStreamingDuration"        -> o.responseStreamingDuration,
      "backendResponseStreamingDuration" -> o.backendResponseStreamingDuration,
      "overhead"                         -> o.overhead,
      "data"                             -> DataInOut.fmt.writes(o.data),
      "status"                           -> o.status,
      "responseChunked"                  -> o.responseChunked,
      "headers"                          -> maskHeaders(o.headers, credentials).map(Header.format.writes),
      "headersOut"                       -> maskHeaders(o.headersOut, credentials).map(Header.format.writes),
      "identity"                         -> o.identity.map(Identity.format.writes).getOrElse(JsNull).as[JsValue],
      "gwError"                          -> o.gwError.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "err"                              -> o.err,
      "@serviceId"                       -> o.`@serviceId`,
      "@service"                         -> o.`@service`,
      "descriptor"                       -> o.descriptor.map(d => secrets(ServiceDescriptor.toJson(d))).getOrElse(JsNull).as[JsValue],
      "route"                            -> o.route.map(r => secrets(r.json)).getOrElse(JsNull).as[JsValue],
      "matcheJwtVerifier"                -> o.matchedJwtVerifier.map(v => secrets(v.asJson)).getOrElse(JsNull).as[JsValue],
      "@product"                         -> o.`@product`,
      "remainingQuotas"                  -> o.remainingQuotas,
      "viz"                              -> o.viz.map(_.toJson).getOrElse(JsNull).as[JsValue],
      "cbDuration"                       -> o.cbDuration,
      "overheadWoCb"                     -> o.overheadWoCb,
      "callAttempts"                     -> o.callAttempts,
      "clientCertChain"                  -> o.clientCertChain,
      "userAgentInfo"                    -> o.userAgentInfo.getOrElse(JsNull).as[JsValue],
      "geolocationInfo"                  -> o.geolocationInfo.getOrElse(JsNull).as[JsValue],
      "extrasData"                       -> o.extraAnalyticsData.getOrElse(JsNull).as[JsValue],
      "otoroshiHeadersIn"                -> maskHeaders(o.otoroshiHeadersIn, credentials).map(Header.format.writes),
      "otoroshiHeadersOut"               -> maskHeaders(o.otoroshiHeadersOut, credentials).map(Header.format.writes),
      "extraInfos"                       -> o.extraInfos.getOrElse(JsNull).as[JsValue]
    )
  }
}

case class TcpEvent(
    `@type`: String = "TcpEvent",
    `@id`: String,
    `@timestamp`: DateTime,
    reqId: String,
    protocol: String,
    port: Int,
    to: Location,
    target: Location,
    remote: String,
    local: String,
    duration: Long,
    overhead: Long,
    data: DataInOut,
    gwError: Option[String] = None,
    `@serviceId`: String,
    `@service`: String,
    service: Option[TcpService]
) extends AnalyticEvent {
  override def fromOrigin: Option[String]    = Some(remote)
  override def fromUserAgent: Option[String] = None
  def toJson(using _env: Env): JsValue    = TcpEvent.writes(this, _env)
}

object TcpEvent {
  def writes(o: TcpEvent, env: Env): JsValue =
    Json.obj(
      "@type"      -> o.`@type`,
      "@id"        -> o.`@id`,
      "@timestamp" -> o.`@timestamp`,
      "reqId"      -> o.reqId,
      "protocol"   -> o.protocol,
      "port"       -> o.port,
      "to"         -> Location.format.writes(o.to),
      "target"     -> Location.format.writes(o.target),
      "remote"     -> o.remote,
      "local"      -> o.local,
      "duration"   -> o.duration,
      "overhead"   -> o.overhead,
      "data"       -> DataInOut.fmt.writes(o.data),
      "gwError"    -> o.gwError.map(JsString.apply).getOrElse(JsNull).as[JsValue],
      "@serviceId" -> o.`@serviceId`,
      "@service"   -> o.`@service`,
      "service"    -> o.service.map(_.json).getOrElse(JsNull).as[JsValue]
    )
}

case class HealthCheckEvent(
    `@type`: String = "HealthCheckEvent",
    `@id`: String,
    `@timestamp`: DateTime,
    `@service`: String,
    `@serviceId`: String,
    `@product`: String = "default",
    url: String,
    duration: Long,
    status: Int,
    logicCheck: Boolean,
    error: Option[String] = None,
    health: Option[String] = None
) extends AnalyticEvent {
  override def fromOrigin: Option[String]                                  = None
  override def fromUserAgent: Option[String]                               = None
  def toJson(using _env: Env): JsValue                                  = HealthCheckEvent.format.writes(this)
  def pushToRedis()(using ec: ExecutionContext, env: Env): Future[Long] =
    toEnrichedJson.flatMap(e => env.datastores.healthCheckDataStore.push(e))
  def isUp: Boolean                                                        =
    if (error.isDefined) {
      false
    } else {
      if (status > 499) {
        false
      } else {
        true
      }
    }
}

object HealthCheckEvent {
  implicit val format: play.api.libs.json.OFormat[HealthCheckEvent] = Json.format[HealthCheckEvent]
}

trait HealthCheckDataStore {
  def findAll(
      serviceDescriptor: ServiceDescriptor
  )(using ec: ExecutionContext, env: Env): Future[Seq[HealthCheckEvent]]
  def findLast(
      serviceDescriptor: ServiceDescriptor
  )(using ec: ExecutionContext, env: Env): Future[Option[HealthCheckEvent]]
  def push(event: JsValue)(using ec: ExecutionContext, env: Env): Future[Long]
}

case class WebsocketEvent(
    `@type`: String = "WebsocketEvent",
    `@id`: String,
    `@timestamp`: DateTime,
    reqId: String,
    protocol: String,
    to: Location,
    target: Location,
    frame: String,
    frameSize: Int,
    `@serviceId`: String,
    `@service`: String,
    statusCode: Option[Int] = None,
    reason: Option[String] = None
) extends AnalyticEvent {
  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None
  def toJson(using _env: Env): JsValue    = WebsocketEvent.writes(this, _env)
}

object WebsocketEvent {
  def writes(o: WebsocketEvent, env: Env): JsValue =
    Json.obj(
      "@type"      -> o.`@type`,
      "@id"        -> o.`@id`,
      "@timestamp" -> o.`@timestamp`,
      "reqId"      -> o.reqId,
      "protocol"   -> o.protocol,
      "to"         -> Location.format.writes(o.to),
      "target"     -> Location.format.writes(o.target),
      "@serviceId" -> o.`@serviceId`,
      "@service"   -> o.`@service`,
      "statusCode" -> o.statusCode,
      "reason"     -> o.reason,
      "frame"      -> o.frame,
      "frameSize"  -> o.frameSize
    )
}

sealed trait Filterable
case class ServiceDescriptorFilterable(service: ServiceDescriptor) extends Filterable
case class ApiKeyFilterable(apiKey: ApiKey)                        extends Filterable
case class ServiceGroupFilterable(group: ServiceGroup)             extends Filterable

trait AnalyticsReadsService {
  def events(
      eventType: String,
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime],
      page: Int = 1,
      size: Int = 50,
      order: String = "desc"
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]]
  def fetchHits(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDataIn(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDataOut(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchAvgDuration(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchAvgOverhead(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchStatusesPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchStatusesHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDataInStatsHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDataOutStatsHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDurationStatsHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchDurationPercentilesHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchOverheadPercentilesHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchOverheadStatsHistogram(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchProductPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime], size: Int)(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchApiKeyPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchUserPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchServicePiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime], size: Int)(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchServicesStatus(servicesDescriptors: Seq[ServiceDescriptor], from: Option[DateTime], to: Option[DateTime])(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchServiceResponseTime(servicesDescriptor: ServiceDescriptor, from: Option[DateTime], to: Option[DateTime])(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
  def fetchRouteEfficiency(
      route: NgRoute,
      from: Option[DateTime],
      to: Option[DateTime],
      excludedPaths: Seq[String],
      interval: Option[String]
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]
}

trait AnalyticsWritesService {
  def init(): Unit
  def publish(event: Seq[JsValue])(using env: Env, ec: ExecutionContext): Future[Unit]
}

class AnalyticsReadsServiceImpl(globalConfig: GlobalConfig, env: Env) extends AnalyticsReadsService {

  private def underlyingService()(using env: Env, ec: ExecutionContext): Future[Option[AnalyticsReadsService]] = {
    FastFuture.successful(
      globalConfig.elasticReadsConfig.map(c => new ElasticReadsAnalytics(c, env))
    )
  }

  override def events(
      eventType: String,
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime],
      page: Int,
      size: Int,
      order: String = "desc"
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.events(eventType, filterable, from, to, page, size, order))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchHits(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchHits(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchDataIn(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDataIn(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )
  override def fetchDataOut(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDataOut(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchAvgDuration(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchAvgDuration(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchAvgOverhead(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchAvgOverhead(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchStatusesPiechart(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchStatusesPiechart(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchStatusesHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchStatusesHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchDataInStatsHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDataInStatsHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchDataOutStatsHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDataOutStatsHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchDurationStatsHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDurationStatsHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchDurationPercentilesHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchDurationPercentilesHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchOverheadPercentilesHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchOverheadPercentilesHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchOverheadStatsHistogram(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchOverheadStatsHistogram(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )
  override def fetchProductPiechart(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime],
      size: Int
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]]                                          =
    underlyingService().flatMap(
      _.map(_.fetchProductPiechart(filterable, from, to, size))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchApiKeyPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(
      using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchApiKeyPiechart(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchUserPiechart(filterable: Option[Filterable], from: Option[DateTime], to: Option[DateTime])(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchUserPiechart(filterable, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchServicePiechart(
      filterable: Option[Filterable],
      from: Option[DateTime],
      to: Option[DateTime],
      size: Int
  )(using
      env: Env,
      ec: ExecutionContext
  ): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchServicePiechart(filterable, from, to, size))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchServicesStatus(
      servicesDescriptors: Seq[ServiceDescriptor],
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchServicesStatus(servicesDescriptors, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchServiceResponseTime(
      servicesDescriptor: ServiceDescriptor,
      from: Option[DateTime],
      to: Option[DateTime]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchServiceResponseTime(servicesDescriptor, from, to))
        .getOrElse(FastFuture.successful(None))
    )

  override def fetchRouteEfficiency(
      route: NgRoute,
      from: Option[DateTime],
      to: Option[DateTime],
      excludedPaths: Seq[String],
      interval: Option[String]
  )(using env: Env, ec: ExecutionContext): Future[Option[JsValue]] =
    underlyingService().flatMap(
      _.map(_.fetchRouteEfficiency(route, from, to, excludedPaths, interval))
        .getOrElse(FastFuture.successful(None))
    )
}

case class WasmLogEvent(
    `@type`: String = "WasmLogEvent",
    `@id`: String,
    `@service`: String,
    `@serviceId`: String,
    `@product`: String = "default",
    `@timestamp`: DateTime,
    fromFunction: String,
    route: Option[NgRoute] = None,
    message: String,
    level: String
) extends AnalyticEvent {
  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None
  def toJson(using _env: Env): JsValue    = WasmLogEvent.writes(this)
}

object WasmLogEvent {
  def writes(o: WasmLogEvent): JsValue =
    Json.obj(
      "@type"      -> o.`@type`,
      "@id"        -> o.`@id`,
      "@timestamp" -> o.`@timestamp`,
      "@serviceId" -> o.`@serviceId`,
      "@service"   -> o.`@service`,
      "route"      -> o.route.map(_.json).getOrElse(JsNull).as[JsValue],
      "message"    -> o.message,
      "level"      -> o.level
    )
}

case class ApiDeploymentEvent(
    `@type`: String = "ApiDeploymentEvent",
    `@id`: String,
    `@timestamp`: DateTime,
    apiRef: String,
    owner: String,
    at: DateTime,
    apiDefinition: JsValue,
    version: String,
    `@service`: String,
    `@serviceId`: String,
    // the id of the deployment in the history of the api, and the ref of the version deployed: the full history can be
    // rebuilt from the exported events
    deploymentId: String = "",
    ref: Option[String] = None
) extends AnalyticEvent {
  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None
  def toJson(using _env: Env): JsValue    = ApiDeploymentEvent.writes(this, _env)
}

object ApiDeploymentEvent {
  def writes(o: ApiDeploymentEvent, env: Env): JsValue =
    Json.obj(
      "@type"         -> o.`@type`,
      "@id"           -> o.`@id`,
      "@timestamp"    -> o.`@timestamp`,
      "@serviceId"    -> o.`@serviceId`,
      "@service"      -> o.`@service`,
      "apiRef"        -> o.apiRef,
      "owner"         -> o.owner,
      "at"            -> o.at,
      "apiDefinition" -> o.apiDefinition,
      "version"       -> o.version,
      "deploymentId"  -> o.deploymentId,
      "ref"           -> o.ref
    )
}
