package otoroshi.utils.http

import com.github.blemale.scaffeine.{Cache, Scaffeine}
import org.apache.pekko.actor.Scheduler
import org.apache.pekko.stream.Materializer
import otoroshi.env.Env
import otoroshi.models.Target
import otoroshi.ssl.{DynamicSSLEngineProvider, TlsNamedGroups}
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.ws.ahc.{AhcWSClient, StandaloneAhcWSClient}
import play.api.libs.ws.{WSClient, WSRequest}
import play.shaded.ahc.io.netty.util.HashedWheelTimer
import play.shaded.ahc.io.netty.util.concurrent.DefaultThreadFactory
import play.shaded.ahc.org.asynchttpclient.{
  AsyncHandler,
  AsyncHttpClientConfig,
  DefaultAsyncHttpClient,
  DefaultAsyncHttpClientConfig,
  ListenableFuture,
  Request,
  SslEngineFactory
}

import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.{SSLContext, SSLEngine}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

case class WsClientTlsIdentitiesConfig(enabled: Boolean, idleTimeout: FiniteDuration, maxClients: Long)

object WsClientTlsIdentitiesConfig {
  def apply(env: Env): WsClientTlsIdentitiesConfig = {
    val prefix = "otoroshi.ssl.wsClientTlsIdentities"
    WsClientTlsIdentitiesConfig(
      enabled = env.configuration.getOptionalWithFileSupport[Boolean](s"$prefix.enabled").getOrElse(false),
      idleTimeout =
        env.configuration.getOptionalWithFileSupport[Long](s"$prefix.idleTimeout").getOrElse(10.minutes.toMillis).millis,
      maxClients = env.configuration.getOptionalWithFileSupport[Long](s"$prefix.maxClients").getOrElse(1000L)
    )
  }
}

/**
 * Builds the client side engine of one tls identity, like `AkkWsClient.createSSLEngine` does for the pekko http
 * client. The peer host given by AHC is the host of the url (or the virtual host of the request): it drives SNI and
 * the hostname verification, which `loose` turns off.
 */
class WsClientTlsEngineFactory(sslContext: SSLContext, loose: Boolean, namedGroups: Option[Seq[String]])
    extends SslEngineFactory {
  override def newSslEngine(config: AsyncHttpClientConfig, peerHost: String, peerPort: Int): SSLEngine = {
    // what SslEngineFactoryBase.domain does with a fully qualified host
    val host   = if (peerHost.endsWith(".")) peerHost.substring(0, peerHost.length - 1) else peerHost
    val engine = sslContext.createSSLEngine(host, peerPort)
    engine.setUseClientMode(true)
    val params = engine.getSSLParameters
    params.setEndpointIdentificationAlgorithm(if (loose) null else "HTTPS")
    if (TlsNamedGroups.isSupported) {
      namedGroups.foreach(groups => TlsNamedGroups.set(params, groups))
    }
    engine.setSSLParameters(params)
    engine
  }
}

/**
 * The AHC client of one tls identity. It counts the requests it runs, from the call that starts them to the end of
 * their response: a request still connecting, or in its tls handshake, has no connection that AHC counts as active.
 */
class InFlightCountingAsyncHttpClient(config: AsyncHttpClientConfig, maxResponseSize: Long)
    extends BoundedAsyncHttpClient(config, maxResponseSize) {

  private val inFlight = new AtomicLong(0L)

  def requestsInFlight: Long = inFlight.get()

  // the other execute methods of the client, and the request builders it prepares, end here
  override def executeRequest[T](request: Request, handler: AsyncHandler[T]): ListenableFuture[T] = {
    inFlight.incrementAndGet()
    val future =
      try {
        super.executeRequest(request, handler)
      } catch {
        case t: Throwable =>
          inFlight.decrementAndGet()
          throw t
      }
    // a null executor runs the listener once the future completes (response done, failure or cancellation)
    future.addListener(() => { inFlight.decrementAndGet(); () }, null)
    future
  }
}

/**
 * One AHC client per tls identity, built from the config of a main client: each one has its own engine factory and
 * its own connection pool, so a connection opened with a client certificate is never reused with another one. They
 * all run on the event loop of the main client and share one timer, so an identity costs no thread. A client unused
 * for `idleTimeout` (or evicted beyond `maxClients`) is closed once it runs no request: not before `releaseDelay`, as
 * the caller of `client()` that got it just before its eviction may not have started its request yet.
 */
class AhcClientsPerTlsIdentity(
    main: DefaultAsyncHttpClient,
    idleTimeout: FiniteDuration,
    maxClients: Long,
    scheduler: Scheduler,
    releaseDelay: FiniteDuration = 10.seconds,
    maxResponseSize: Long = Long.MaxValue
)(using mat: Materializer, ec: ExecutionContext) {

  private val logger = Logger("otoroshi-ws-client-tls-identities")

  private lazy val timer = new HashedWheelTimer(new DefaultThreadFactory("otoroshi-ws-tls-timer", true))

  @volatile private var closing = false

  private val clients: Cache[String, WSClient] = Scaffeine()
    .expireAfterAccess(idleTimeout)
    .maximumSize(maxClients)
    .removalListener[String, WSClient]((key, client, cause) => {
      if (logger.isDebugEnabled) logger.debug(s"releasing the ws client of tls identity '$key' ($cause)")
      if (closing) client.close() else scheduler.scheduleOnce(releaseDelay)(closeWhenIdle(client))
    })
    .build[String, WSClient]()

  def size: Long = {
    clients.cleanUp()
    clients.estimatedSize()
  }

  def client(key: String, engineFactory: => SslEngineFactory): WSClient =
    clients.get(
      key,
      _ => {
        if (logger.isDebugEnabled) logger.debug(s"building the ws client of tls identity '$key'")
        val config = new DefaultAsyncHttpClientConfig.Builder(main.getConfig)
          .setEventLoopGroup(main.getEventLoopGroup)
          .setNettyTimer(timer)
          .setSslEngineFactory(engineFactory)
          .build()
        new AhcWSClient(new StandaloneAhcWSClient(new InFlightCountingAsyncHttpClient(config, maxResponseSize)))
      }
    )

  // a released client may still run a request (connecting, in its handshake, streaming a response): it is closed once
  // it runs none and has no connection in use
  private def closeWhenIdle(client: WSClient): Unit = {
    val busy = scala.util.Try {
      val ahc = client.underlying[InFlightCountingAsyncHttpClient]
      ahc.requestsInFlight > 0L || ahc.getClientStats.getTotalActiveConnectionCount > 0L
    }
    if (busy.getOrElse(false)) {
      scheduler.scheduleOnce(releaseDelay)(closeWhenIdle(client))
    } else {
      client.close()
    }
  }

  /** closes every client right away, then the timer. The event loop belongs to the main client */
  def close(): Unit = {
    closing = true
    clients.asMap().values.foreach(_.close())
    clients.invalidateAll()
    timer.stop()
  }
}

/**
 * Calls the backends that have a tls config (client certificates, trusted certificates, trustAll) with the default
 * http client (play ws, backed by async-http-client) instead of the pekko http client.
 *
 * AHC builds the tls engine of a new connection through one `SslEngineFactory` per client, which never sees the
 * request, so each tls identity gets its own AHC client (see AhcClientsPerTlsIdentity). Two routes calling the same
 * host with different client certificates use two clients, two routes with the same tls config share one.
 *
 * Disabled by default (`otoroshi.ssl.wsClientTlsIdentities.enabled`): nothing here is built then, and the backends
 * with a tls config are called with the pekko http client (or the netty client) as before.
 */
class WsClientTlsIdentities(main: WSClient, config: WsClientTlsIdentitiesConfig, env: Env) {

  private lazy val clients = new AhcClientsPerTlsIdentity(
    main.underlying[DefaultAsyncHttpClient],
    config.idleTimeout,
    config.maxClients,
    env.otoroshiScheduler,
    maxResponseSize = env.maxHttpClientResponseInMemory
  )(using env.otoroshiMaterializer, env.otoroshiExecutionContext)

  def size: Long = clients.size

  /**
   * Whether a call to this target goes through a tls identity: a tls config with a client certificate, a trusted
   * certificate or trustAll, on http/1. A tls config with none of them (loose alone included) keeps the global client
   * context of the pekko http client, which trusts the certificates of otoroshi. A target with an ip address keeps the
   * pekko http client too, AHC would resolve the hostname instead.
   */
  def handles(target: Target): Boolean = {
    val mtls = target.mtlsConfig
    mtls.mtls && target.ipAddress.isEmpty && !target.protocol.isHttp2OrHttp3 &&
    (mtls.trustAll || mtls.actualCerts.nonEmpty || mtls.actualTrustedCerts.nonEmpty)
  }

  def url(url: String, target: Target): WSRequest = {
    val mtls = target.mtlsConfig
    // the global trust settings are part of the identity: a client built before they changed is not reused
    val key  = s"${mtls.wsTlsIdentityKey}|${DynamicSSLEngineProvider.clientContextSettingsKey(env)}"
    clients.client(key, engineFactory(mtls)).url(url)
  }

  private def engineFactory(mtls: MtlsConfig): SslEngineFactory = {
    val sslContext = DynamicSSLEngineProvider.setupSslContextFor(
      mtls.actualCerts,
      mtls.actualTrustedCerts,
      mtls.trustAll,
      client = true,
      env
    )
    new WsClientTlsEngineFactory(sslContext, mtls.loose, env.tlsOutboundNamedGroups)
  }
}
