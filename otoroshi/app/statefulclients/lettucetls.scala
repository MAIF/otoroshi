package otoroshi.statefulclients

import org.apache.pekko.util.ByteString
import io.lettuce.core.*
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.cluster.{ClusterClientOptions, RedisClusterClient}
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection
import otoroshi.env.Env
import otoroshi.ssl.VeryNiceTrustManager
import otoroshi.storage.drivers.lettuce.*
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.tls.ClientTlsManagers.{CurrentKeyManager, CurrentTrustManager, MtlsConfigManagers}
import play.api.Logger
import play.api.libs.json.{JsObject, JsValue}

import java.security.cert.{CertificateException, X509Certificate}
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

/**
 * The redis clients of the stateful clients with tls settings. The uri says whether tls is used and what is verified:
 * `rediss://` for tls, `redis+tls://` for StartTLS, and `verifyPeer=NONE|CA|FULL` (`FULL` by default, the host name
 * is verified too). The tls settings give the otoroshi certificates:
 *
 *   - no custom tls settings: the jdk truststore, what a client without tls settings uses
 *   - custom tls settings with trust all: any server certificate
 *   - custom tls settings with certificates: the otoroshi certificates, trusted ones to verify the server and client
 *     ones to present (mTLS), resolved at each new connection so a renewed certificate is picked up
 *
 * They come as classes of their own, next to the ones without tls settings, so the code compiled against those keeps
 * running unchanged.
 */
object LettuceClientTls {

  private val logger = Logger("otoroshi-lettuce-stateful-client")

  /** the ssl options of the tls settings, none when they are not custom: lettuce then trusts the jdk truststore */
  def sslOptions(mtlsConfig: MtlsConfig)(using env: Env): Option[SslOptions] = {
    if (mtlsConfig.mtls && mtlsConfig.trustAll) {
      val trustManager = new VeryNiceTrustManager(Seq.empty)
      SslOptions
        .builder()
        .sslContext { builder =>
          builder.trustManager(trustManager)
          ()
        }
        .build()
        .some
    } else if (mtlsConfig.mtls && (mtlsConfig.certs.nonEmpty || mtlsConfig.trustedCerts.nonEmpty)) {
      val managers     = new MtlsConfigManagers(mtlsConfig, env)
      val trustManager = new CurrentTrustManager(() => managers.trustManager, reportRejected)
      val keyManager   = new CurrentKeyManager(() => managers.keyManager)
      val presentsCert = mtlsConfig.certs.nonEmpty
      SslOptions
        .builder()
        .sslContext { builder =>
          builder.trustManager(trustManager)
          if (presentsCert) builder.keyManager(keyManager)
          ()
        }
        .build()
        .some
    } else {
      None
    }
  }

  /** a client on a redis, standalone or behind sentinels */
  def client(uri: String, mtlsConfig: MtlsConfig)(using env: Env): RedisClient = {
    val redisUri = RedisURI.create(uri)
    val client   = RedisClient.create(redisUri)
    sslOptions(mtlsConfig).foreach { options =>
      warnIfPlain(Seq(redisUri))
      client.setOptions(ClientOptions.builder().sslOptions(options).build())
    }
    client
  }

  /** a client on a redis cluster */
  def clusterClient(uris: Seq[String], mtlsConfig: MtlsConfig)(using env: Env): RedisClusterClient = {
    val redisUris = uris.map(RedisURI.create)
    val client    = RedisClusterClient.create(redisUris.asJava)
    sslOptions(mtlsConfig).foreach { options =>
      warnIfPlain(redisUris)
      client.setOptions(ClusterClientOptions.builder().sslOptions(options).build())
    }
    client
  }

  /**
   * Connects, and shuts the client down when it cannot: the manager starts a new client at each call until one
   * connects, a client left running would keep its threads
   */
  def connectOrShutdown[C <: AbstractRedisClient, A](client: C)(connect: C => A): A = {
    try {
      connect(client)
    } catch {
      case NonFatal(e) =>
        Try(client.shutdown())
        throw e
    }
  }

  private def warnIfPlain(uris: Seq[RedisURI]): Unit = {
    if (!uris.exists(uri => uri.isSsl || uri.isStartTls)) {
      logger.warn(
        s"tls settings are set on a redis client whose uris do not use tls (${uris.map(u => s"${u.getHost}:${u.getPort}").mkString(", ")}): " +
        "use a 'rediss://' uri, or a 'redis+tls://' one for StartTLS"
      )
    }
  }

  /** logs why a server certificate is rejected, as the callers of the clients may only report the connection error */
  private def reportRejected(chain: Array[X509Certificate], peer: String, e: CertificateException): Unit = {
    val subject = Option(chain).flatMap(_.headOption).map(_.getSubjectX500Principal.getName).getOrElse("none")
    logger.warn(s"the certificate of the redis server $peer ($subject) is not trusted: ${e.getMessage}")
  }
}

object LettuceTlsStatefulClientConfig {
  def apply(obj: JsObject): LettuceTlsStatefulClientConfig = new LettuceTlsStatefulClientConfig(
    obj.select("uri").asString,
    MtlsConfig.read(obj.select("mtlsConfig").asOpt[JsValue])
  )
}

/** [[LettuceStatefulClientConfig]] with tls settings: see [[LettuceClientTls]] */
case class LettuceTlsStatefulClientConfig(uri: String, mtlsConfig: MtlsConfig)
    extends StatefulClientConfig[StatefulRedisConnection[String, ByteString]] {

  private var redisClient: RedisClient = scala.compiletime.uninitialized

  override def isOpen(client: StatefulRedisConnection[String, ByteString]): Boolean = client.isOpen

  override def start(env: Env): StatefulRedisConnection[String, ByteString] = {
    redisClient = LettuceClientTls.client(uri, mtlsConfig)(using env)
    LettuceClientTls.connectOrShutdown(redisClient)(_.connect(new ByteStringRedisCodec()))
  }

  override def stop(client: StatefulRedisConnection[String, ByteString]): Unit = {
    client.close()
    Option(redisClient).foreach(_.shutdown())
  }

  override def isSameConfig(other: StatefulClientConfig[?]): Boolean = other match {
    case l: LettuceTlsStatefulClientConfig => l.uri == uri && l.mtlsConfig == mtlsConfig
    case _                                 => false
  }
}

/** [[LettuceClusterStatefulClientConfig]] with tls settings: see [[LettuceClientTls]] */
case class LettuceClusterTlsStatefulClientConfig(uris: Seq[String], mtlsConfig: MtlsConfig)
    extends StatefulClientConfig[StatefulRedisClusterConnection[String, ByteString]] {

  private var redisClient: RedisClusterClient = scala.compiletime.uninitialized

  override def isOpen(client: StatefulRedisClusterConnection[String, ByteString]): Boolean = client.isOpen

  override def start(env: Env): StatefulRedisClusterConnection[String, ByteString] = {
    redisClient = LettuceClientTls.clusterClient(uris, mtlsConfig)(using env)
    LettuceClientTls.connectOrShutdown(redisClient)(_.connect(new ByteStringRedisCodec()))
  }

  override def stop(client: StatefulRedisClusterConnection[String, ByteString]): Unit = {
    client.close()
    Option(redisClient).foreach(_.shutdown())
  }

  override def isSameConfig(other: StatefulClientConfig[?]): Boolean = other match {
    case l: LettuceClusterTlsStatefulClientConfig => l.uris == uris && l.mtlsConfig == mtlsConfig
    case _                                        => false
  }
}

/** [[DistributedRateLimiterLettuceStatefulClientConfig]] with tls settings: see [[LettuceClientTls]] */
case class DistributedRateLimiterLettuceTlsStatefulClientConfig(uri: String, mtlsConfig: MtlsConfig)
    extends StatefulClientConfig[LettuceRedis] {

  private var redisClient: RedisClient = scala.compiletime.uninitialized

  override def isOpen(client: LettuceRedis): Boolean = Option(redisClient).exists(_ != null)

  override def start(env: Env): LettuceRedis = {
    val client = LettuceClientTls.client(uri, mtlsConfig)(using env)
    redisClient = client
    new LettuceRedisStandaloneAndSentinels(env.otoroshiActorSystem, client, env)
  }

  // the client is shut down here: the stop of the wrapper would send a SHUTDOWN command to the redis server
  override def stop(client: LettuceRedis): Unit = {
    Option(redisClient).foreach(_.shutdown())
  }

  override def isSameConfig(other: StatefulClientConfig[?]): Boolean = other match {
    case l: DistributedRateLimiterLettuceTlsStatefulClientConfig => l.uri == uri && l.mtlsConfig == mtlsConfig
    case _                                                       => false
  }
}

/** [[DistributedRateLimiterLettuceClusterStatefulClientConfig]] with tls settings: see [[LettuceClientTls]] */
case class DistributedRateLimiterLettuceClusterTlsStatefulClientConfig(uris: Seq[String], mtlsConfig: MtlsConfig)
    extends StatefulClientConfig[LettuceRedis] {

  private var redisClient: RedisClusterClient = scala.compiletime.uninitialized

  override def isOpen(client: LettuceRedis): Boolean = Option(redisClient).exists(_ != null)

  override def start(env: Env): LettuceRedis = {
    val client = LettuceClientTls.clusterClient(uris, mtlsConfig)(using env)
    redisClient = client
    new LettuceRedisCluster(env.otoroshiActorSystem, client)
  }

  override def stop(client: LettuceRedis): Unit = {
    Option(redisClient).foreach(_.shutdown())
  }

  override def isSameConfig(other: StatefulClientConfig[?]): Boolean = other match {
    case l: DistributedRateLimiterLettuceClusterTlsStatefulClientConfig => l.uris == uris && l.mtlsConfig == mtlsConfig
    case _                                                              => false
  }
}
