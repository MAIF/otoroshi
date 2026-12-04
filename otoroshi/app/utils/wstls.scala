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
  AsyncHttpClientConfig,
  DefaultAsyncHttpClient,
  DefaultAsyncHttpClientConfig,
  SslEngineFactory
}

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
 * One AHC client per tls identity, built from the config of a main client: each one has its own engine factory and
 * its own connection pool, so a connection opened with a client certificate is never reused with another one. They
 * all run on the event loop of the main client and share one timer, so an identity costs no thread. A client unused
 * for `idleTimeout` (or evicted beyond `maxClients`) is closed once its last connection is released.
 */
class AhcClientsPerTlsIdentity(
    main: DefaultAsyncHttpClient,
    idleTimeout: FiniteDuration,
    maxClients: Long,
    scheduler: Scheduler
)(using mat: Materializer, ec: ExecutionContext) {

  private val logger = Logger("otoroshi-ws-client-tls-identities")

  private lazy val timer = new HashedWheelTimer(new DefaultThreadFactory("otoroshi-ws-tls-timer", true))

  private val clients: Cache[String, WSClient] = Scaffeine()
    .expireAfterAccess(idleTimeout)
    .maximumSize(maxClients)
    .removalListener[String, WSClient]((key, client, cause) => {
      if (logger.isDebugEnabled) logger.debug(s"releasing the ws client of tls identity '$key' ($cause)")
      closeWhenIdle(client)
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
        new AhcWSClient(new StandaloneAhcWSClient(new DefaultAsyncHttpClient(config)))
      }
    )

  // a released client may still stream a response: it is closed once it has no connection in use
  private def closeWhenIdle(client: WSClient): Unit = {
    val active = scala.util.Try(client.underlying[DefaultAsyncHttpClient].getClientStats.getTotalActiveConnectionCount)
    if (active.getOrElse(0L) == 0L) {
      client.close()
    } else {
      scheduler.scheduleOnce(10.seconds)(closeWhenIdle(client))
    }
  }

  /** closes every client right away, then the timer. The event loop belongs to the main client */
  def close(): Unit = {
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
    env.otoroshiScheduler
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
    clients.client(mtls.wsTlsIdentityKey, engineFactory(mtls)).url(url)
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
