package otoroshi.plugins.mirror

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import org.apache.pekko.NotUsed
import play.api.libs.ws.WSBodyWritables.given
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import otoroshi.env.Env
import otoroshi.events.AuditEvent
import otoroshi.models.{ServiceDescriptor, Target}
import org.joda.time.DateTime
import otoroshi.next.plugins.api.{NgPluginCategory, NgPluginVisibility, NgStep}
import otoroshi.script.*
import otoroshi.utils.UrlSanitizer
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.HeadersHelper
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.{EmptyBody, InMemoryBody, WSRequest, WSResponse}
import play.api.mvc.{RequestHeader, Result}
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.http.ResponseImplicits.*
import otoroshi.utils.http.Implicits.*

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success}

/**
 * What the mirrored requests of a route can hold in memory. A mirror can be slower than the backend, and the copies of
 * the bodies are kept until it has answered: a request is only mirrored with one of the calls its route can make at the
 * same time, and with a body that is not too large. The real traffic never waits for them.
 */
object MirrorCalls {

  private val running = new ConcurrentHashMap[String, Integer]()

  final class Call private[MirrorCalls] (routeId: String) {
    private val held          = new AtomicBoolean(true)
    def isHeld: Boolean       = held.get()
    def release(): Unit       = if (held.compareAndSet(true, false)) {
      running.computeIfPresent(routeId, (_, count) => if (count <= 1) null else count - 1)
    }
  }

  def runningFor(routeId: String): Int = running.getOrDefault(routeId, 0)

  private def start(routeId: String, config: MirroringPluginConfig): Option[Call] = {
    var started = false
    running.compute(
      routeId,
      (_, count) => {
        val current = if (count == null) 0 else count.intValue()
        started = config.maxConcurrentCalls <= 0 || current < config.maxConcurrentCalls
        if (started) current + 1 else count
      }
    )
    if (started) Some(new Call(routeId)) else None
  }

  private def skip()(using env: Env): Unit = env.metrics.counterInc("otoroshi.plugins.mirroring.skipped")

  private def run(call: Call)(mirror: => Future[Unit])(using ec: ExecutionContext): Unit =
    Future.unit.flatMap(_ => mirror).onComplete(_ => call.release())

  def mirrorWithoutBody(routeId: String, config: MirroringPluginConfig)(
      mirror: => Future[Unit]
  )(skipped: => Unit)(using env: Env, ec: ExecutionContext): Unit = start(routeId, config) match {
    case Some(call) => run(call)(mirror)
    case None       =>
      skip()
      skipped
  }

  // keeps a copy of the body that goes to the backend, and mirrors the request once it is fully read
  def mirrorWithBody(routeId: String, config: MirroringPluginConfig)(
      mirror: ByteString => Future[Unit]
  )(skipped: => Unit)(using env: Env, ec: ExecutionContext): Sink[ByteString, NotUsed] = {
    // a call is only taken when the body starts to be read: another plugin can still answer the request before that
    Sink
      .fromMaterializer { (_, _) =>
        start(routeId, config) match {
          case None       =>
            skip()
            skipped
            Sink.ignore.mapMaterializedValue(_ => NotUsed)
          case Some(call) =>
            Sink
              .fold[ByteString, ByteString](ByteString.empty) { (kept, bytes) =>
                if (!call.isHeld) {
                  ByteString.empty
                } else if (kept.size.toLong + bytes.size > config.maxBodySizeOrInfinite) {
                  call.release()
                  ByteString.empty
                } else {
                  kept ++ bytes
                }
              }
              .mapMaterializedValue { read =>
                read.onComplete {
                  case Success(bytes) if call.isHeld => run(call)(mirror(bytes))
                  case Success(_)                    =>
                    skip()
                    skipped
                  case Failure(_)                    => // the request body did not come, nothing to mirror
                    call.release()
                }
                NotUsed
              }
        }
      }
      .mapMaterializedValue(_ => NotUsed)
  }

  // the beginning of a captured body, up to the maximum size
  def append(kept: ByteString, bytes: ByteString, config: MirroringPluginConfig): ByteString = {
    val remaining = config.maxBodySizeOrInfinite - kept.size
    if (remaining <= 0) kept
    else if (bytes.size <= remaining) kept ++ bytes
    else kept ++ bytes.take(remaining.toInt)
  }

  // reads the answer of the mirror to its end, and only keeps it when it is captured
  def readResponse(resp: WSResponse, config: MirroringPluginConfig, timeout: FiniteDuration)(using
      mat: Materializer
  ): Future[ByteString] =
    resp.bodyAsSource
      .completionTimeout(timeout)
      .runFold(ByteString.empty)((kept, bytes) => if (config.shouldCaptureResponse) append(kept, bytes, config) else kept)
}

case class RequestContext(
    id: String,
    request: RequestHeader,
    started: AtomicBoolean,
    otoRequest: AtomicReference[HttpRequest],
    mirroredRequest: AtomicReference[HttpRequest],
    otoResponse: AtomicReference[HttpResponse],
    input: AtomicReference[ByteString],
    output: AtomicReference[ByteString],
    mirroredBody: AtomicReference[ByteString],
    mirroredResp: AtomicReference[WSResponse],
    done: Promise[Unit],
    mirrorDone: Promise[Unit],
    descriptor: ServiceDescriptor,
    config: MirroringPluginConfig
) {

  def generateEvent(env: Env): Unit = {
    if (config.generateEvents) {
      val e = MirroringEvent(env.snowflakeGenerator.nextIdStr(), env.env, this)
      e.toAnalytics()(using env)
    }
  }

  def runMirrorRequest(env: Env): Future[Unit] = {
    // mirror a call once
    if (!started.compareAndSet(false, true)) return Future.unit
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val ev: otoroshi.env.Env = env
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer
    val req                 = request
    val currentReqHasBody   = req.theHasBody
    val httpRequest         = otoRequest.get()
    val uri                 = Uri(config.to)
    val url                 = httpRequest.uri.copy(
      scheme = uri.scheme,
      authority = uri.authority.copy(
        host = uri.authority.host,
        port = uri.authority.port
      )
    )
    val mReq                = httpRequest.copy(
      url = url.toString(),
      headers = httpRequest.headers.filterNot(_._1 == "Host") ++ Seq("Host" -> url.authority.host.toString())
    )
    mirroredRequest.set(mReq)
    val finalTarget: Target = Target(host = url.authority.host.toString(), scheme = url.scheme)
    val globalConfig        = env.datastores.globalConfigDataStore.latest()(using env.otoroshiExecutionContext, env)
    val clientReq           = descriptor.useAkkaHttpClient match {
      case _ if finalTarget.mtlsConfig.mtls =>
        env.gatewayClient.akkaUrlWithTarget(
          UrlSanitizer.sanitize(url.toString()),
          finalTarget,
          descriptor.clientConfig
        )
      case true                             =>
        env.gatewayClient.akkaUrlWithTarget(
          UrlSanitizer.sanitize(url.toString()),
          finalTarget,
          descriptor.clientConfig
        )
      case false                            =>
        env.gatewayClient.urlWithTarget(
          UrlSanitizer.sanitize(url.toString()),
          finalTarget,
          descriptor.clientConfig
        )
    }
    val body                =
      if (currentReqHasBody) InMemoryBody(input.get())
      else EmptyBody
    val timeout             = config.timeoutOr(
      descriptor.clientConfig.extractTimeout(req.relativeUri, _.callAndStreamTimeout, _.callAndStreamTimeout)
    )
    val builder: WSRequest  = clientReq
      .withRequestTimeout(timeout)
      .withMethod(httpRequest.method)
      .withHttpHeaders(
        (HeadersHelper
          .addClaims(httpRequest.headers, httpRequest.claims, descriptor)
          .filterNot(_._1 == "Host")
          .filterNot(_._1 == "Cookie") ++ Seq("Host" -> url.authority.host.toString()))*
      )
      .withCookies(httpRequest.cookies*)
      .withFollowRedirects(false)
      .withMaybeProxyServer(
        descriptor.clientConfig.proxy.orElse(globalConfig.proxies.services)
      )
    val builderWithBody     = if (currentReqHasBody) {
      builder.withBody(body)
    } else {
      builder
    }
    builderWithBody.stream().flatMap { resp =>
      mirroredResp.set(resp)
      if (!config.shouldCaptureResponse) mirrorDone.trySuccess(())
      MirrorCalls.readResponse(resp, config, timeout).map { mb =>
        mirroredBody.set(mb)
        mirrorDone.trySuccess(())
      }
    }
  }
}

case class MirroringEvent(`@id`: String, `@env`: String, ctx: RequestContext, `@timestamp`: DateTime = DateTime.now())
    extends AuditEvent {

  override def `@service`: String   = "Otoroshi"
  override def `@serviceId`: String = "--"

  override def fromOrigin: Option[String]    = None
  override def fromUserAgent: Option[String] = None

  override def toJson(using _env: Env): JsValue =
    Json.obj(
      "@id"        -> `@id`,
      "@timestamp" -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"      -> `@type`,
      "@product"   -> _env.eventsName,
      "@serviceId" -> `@serviceId`,
      "@service"   -> `@service`,
      "@env"       -> `@env`,
      "audit"      -> "MirroringEvent",
      "mirroring"  -> Json.obj(
        "reqId"                   -> ctx.id,
        "requestToOto"            -> Json.obj(
          "url"     -> ctx.request.theUrl,
          "method"  -> ctx.request.method,
          "headers" -> ctx.request.headers.toSimpleMap,
          "version" -> ctx.request.version,
          "cookies" -> JsArray(
            ctx.request.cookies.toSeq.map(c =>
              Json.obj(
                "name"     -> c.name,
                "value"    -> c.value,
                "domain"   -> c.domain.map(JsString.apply).getOrElse(JsNull).as[JsValue],
                "path"     -> c.path,
                "maxAge"   -> c.maxAge.map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull).as[JsValue],
                "secure"   -> c.secure,
                "httpOnly" -> c.httpOnly
              )
            )
          )
        ),
        "requestToTarget"         -> ctx.otoRequest.get().json,
        "requestToMirroredTarget" -> ctx.mirroredRequest.get().json,
        "response"                -> ctx.otoResponse.get().json,
        "inputBody"               -> ctx.input.get().utf8String,
        "outputBody"              -> ctx.output.get().utf8String,
        "mirroredBody"            -> ctx.mirroredBody.get().utf8String,
        "mirroredResponse"        -> Json.obj(
          "status"  -> ctx.mirroredResp.get().status,
          "headers" -> ctx.mirroredResp.get().headers.view.mapValues(_.last).toMap,
          "cookies" -> JsArray(
            ctx.mirroredResp
              .get()
              .safeCookies(_env)
              .map(c =>
                Json.obj(
                  "name"     -> c.name,
                  "value"    -> c.value,
                  "domain"   -> c.domain.map(JsString.apply).getOrElse(JsNull).as[JsValue],
                  "path"     -> c.path.map(JsString.apply).getOrElse(JsNull).as[JsValue],
                  "maxAge"   -> c.maxAge.map(v => JsNumber(BigDecimal(v))).getOrElse(JsNull).as[JsValue],
                  "secure"   -> c.secure,
                  "httpOnly" -> c.httpOnly
                )
              )
          )
        ),
        "serviceId"               -> ctx.descriptor.id,
        "config"                  -> ctx.config.conf
      )
    )
}

class MirroringPluginConfig(val conf: JsValue) {

  def shouldBeMirrored(routeId: String, request: RequestHeader): Boolean = {
    if (enabled) { // TODO: filter by path and method
      if (percentage <= 0.0) return false
      if (percentage >= 100.0) return true
      val reqId     = request.id
      val key       = s"$routeId|$salt|$reqId"
      // stable hash
      val h         = scala.util.hashing.MurmurHash3.stringHash(key) & 0x7fffffff
      // bucket 0..9999
      val bucket    = h % 10000
      // threshold 0..10000
      val threshold = (percentage * 100).toInt // 12.34% => 1234
      bucket < threshold
    } else {
      false
    }
  }

  lazy val percentage: Double             =
    (conf \ "percentage").asOpt[Double].orElse((conf \ "percentage").asOpt[Int].map(_.toDouble)).getOrElse(100.0)
  lazy val salt: String                   = (conf \ "salt").asOpt[String].getOrElse("none")
  lazy val to: String                     = (conf \ "to").as[String]
  lazy val enabled: Boolean               = (conf \ "enabled").asOpt[Boolean].getOrElse(true)
  lazy val shouldCaptureResponse: Boolean = (conf \ "capture_response").asOpt[Boolean].getOrElse(false)
  lazy val generateEvents: Boolean        = (conf \ "generate_events").asOpt[Boolean].getOrElse(false)
  lazy val headers: Map[String, String]   = (conf \ "headers").asOpt[Map[String, String]].getOrElse(Map.empty)
  // the calls to the mirror a route can make at the same time, on one instance. 0 for no limit
  lazy val maxConcurrentCalls: Int        = (conf \ "max_concurrent_calls").asOpt[Int].getOrElse(100)
  // the size of the copy of a body, in bytes. 0 for no limit
  lazy val maxBodySize: Long              = (conf \ "max_body_size").asOpt[Long].getOrElse(1024L * 1024L)
  // the time the mirror has to answer, in milliseconds. 0 for the timeout of the backend of the route
  lazy val timeout: Long                  = (conf \ "timeout").asOpt[Long].getOrElse(30000L)

  def maxBodySizeOrInfinite: Long                           = if (maxBodySize <= 0L) Long.MaxValue else maxBodySize
  def timeoutOr(backendTimeout: FiniteDuration): FiniteDuration = if (timeout <= 0L) backendTimeout else timeout.millis
}

object MirroringPluginConfig {
  def apply(conf: JsValue) = new MirroringPluginConfig(conf)
}

// MIGRATED
class MirroringPlugin extends RequestTransformer {

  override def name: String = "Mirroring plugin"

  override def defaultConfig: Option[JsObject] =
    Some(
      Json.obj(
        "MirroringPlugin" -> Json.obj(
          "enabled"         -> true,
          "to"              -> "https://foo.bar.dev",
          "captureResponse" -> false,
          "generateEvents"  -> false,
          "max_concurrent_calls" -> 100,
          "max_body_size"        -> 1048576,
          "timeout"              -> 30000
        )
      )
    )

  override def description: Option[String] =
    Some("""This plugin will mirror every request to other targets
           |
           |This plugin can accept the following configuration
           |
           |```json
           |{
           |  "MirroringPlugin": {
           |    "enabled": true, // enabled mirroring
           |    "to": "https://foo.bar.dev", // the url of the service to mirror
           |    "max_concurrent_calls": 100, // the calls to the mirror at the same time, the other requests are not mirrored
           |    "max_body_size": 1048576, // the maximum size of a mirrored body, in bytes
           |    "timeout": 30000 // the time the mirror has to answer, in milliseconds
           |  }
           |}
           |```
         """.stripMargin)

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.Other)
  override def steps: Seq[NgStep]                = Seq(NgStep.TransformRequest, NgStep.TransformResponse)

  private val inFlightRequests = new UnboundedTrieMap[String, RequestContext]()

  override def afterRequest(
      ctx: AfterRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Unit] = {
    inFlightRequests.remove(ctx.snowflake)
    ().future
  }

  override def beforeRequest(
      ctx: BeforeRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Unit] = {
    val cfg = MirroringPluginConfig(ctx.configFor("MirroringPlugin"))
    if (cfg.shouldBeMirrored(ctx.descriptor.id, ctx.request)) {
      val done       = Promise[Unit]()
      val mirrorDone = Promise[Unit]()
      val context    = RequestContext(
        id = ctx.snowflake,
        request = ctx.request,
        started = new AtomicBoolean(false),
        otoRequest = new AtomicReference[HttpRequest],
        mirroredRequest = new AtomicReference[HttpRequest],
        otoResponse = new AtomicReference[HttpResponse],
        input = new AtomicReference[ByteString](ByteString.empty),
        output = new AtomicReference[ByteString](ByteString.empty),
        mirroredBody = new AtomicReference[ByteString](ByteString.empty),
        mirroredResp = new AtomicReference[WSResponse](),
        done = done,
        mirrorDone = mirrorDone,
        descriptor = ctx.descriptor,
        config = cfg
      )
      inFlightRequests.putIfAbsent(ctx.snowflake, context)
      done.future.andThen {
        case Success(_) => {
          mirrorDone.future.andThen {
            case Success(_) => {
              context.generateEvent(env)
            }
          }
        }
      }
    }
    ().future
  }

  override def transformErrorWithCtx(
      ctx: TransformerErrorContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Result] = {
    inFlightRequests.get(ctx.snowflake) match {
      case None          =>
      case Some(context) =>
        context.otoResponse.set(ctx.otoroshiResponse)
        context.done.trySuccess(())
    }
    ctx.otoroshiResult.future
  }

  override def transformRequestWithCtx(
      ctx: TransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, HttpRequest]] = {
    inFlightRequests.get(ctx.snowflake) match {
      case None          =>
      case Some(context) =>
        context.otoRequest.set(ctx.otoroshiRequest)
    }
    ctx.otoroshiRequest.right.future
  }

  override def transformResponseWithCtx(
      ctx: TransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, HttpResponse]] = {
    inFlightRequests.get(ctx.snowflake) match {
      case None          =>
      case Some(context) =>
        context.otoResponse.set(ctx.otoroshiResponse)
    }
    ctx.otoroshiResponse.right.future
  }

  override def transformRequestBodyWithCtx(
      ctx: TransformerRequestBodyContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Source[ByteString, ?] = {
    inFlightRequests.get(ctx.snowflake) match {
      case None          => ctx.body
      case Some(context) =>
        ctx.body.alsoTo(
          MirrorCalls.mirrorWithBody(context.descriptor.id, context.config) { bytes =>
            context.input.set(bytes)
            context.runMirrorRequest(env)
          }(inFlightRequests.remove(ctx.snowflake))
        )
    }
  }

  override def transformResponseBodyWithCtx(
      ctx: TransformerResponseBodyContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Source[ByteString, ?] = {
    val cfg = MirroringPluginConfig(ctx.configFor("MirroringPlugin"))
    inFlightRequests.get(ctx.snowflake).foreach { c =>
      if (!c.started.get() && !c.request.theHasBody) {
        MirrorCalls.mirrorWithoutBody(c.descriptor.id, c.config)(c.runMirrorRequest(env))(
          inFlightRequests.remove(ctx.snowflake)
        )
      }
    }
    if (cfg.shouldCaptureResponse) {
      inFlightRequests.get(ctx.snowflake) match {
        case None          => ctx.body
        case Some(context) =>
          ctx.body
            .alsoTo(Sink.foreach(bs => context.output.getAndUpdate(v => MirrorCalls.append(v, bs, cfg))))
            .alsoTo(Sink.onComplete { t =>
              context.otoResponse.set(ctx.otoroshiResponse)
              context.done.trySuccess(())
            })
      }
    } else {
      ctx.body
    }
  }
}
