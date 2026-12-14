package otoroshi.utils.pg

import io.vertx.core.net.{ClientSSLOptions, KeyCertOptions, TrustOptions}
import io.vertx.pgclient.{PgConnectOptions, SslMode}
import otoroshi.env.Env
import otoroshi.ssl.{DynamicSSLEngineProvider, VeryNiceTrustManager}
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.*
import play.api.Logger

import java.net.Socket
import java.security.{KeyStore, Principal, PrivateKey}
import java.security.cert.{CertificateException, X509Certificate}
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*
import scala.util.Try

/**
 * The connect options of the postgresql clients otoroshi opens on its own: the user analytics exporter, its retention
 * job and its test endpoint, the postgresql exporter, the legacy events migration and the `pg` stateful client.
 *
 * Given no tls option, the pg client checks the server certificate against the jdk truststore only, and refuses to
 * start in a `verify-ca` or `verify-full` mode: a server certificate signed by a private authority could not be trusted
 * at all. Here the tls settings of the client decide:
 *
 *   - no custom tls settings: the jdk truststore, as before, but the verify modes work and a rejected certificate is
 *     logged with its cause, that the pg client drops
 *   - custom tls settings with trust all: any server certificate
 *   - custom tls settings with certificates: the otoroshi certificates, trusted ones to verify the server and client
 *     ones to present (mTLS), resolved at each new connection so a renewed certificate is picked up
 *
 * The mode says what is verified: `require` and `verify-ca` the chain of the server certificate, `verify-full` its host
 * name too. With an uri, the mode is the one of its `sslmode` parameter.
 */
object PgClientOptions {

  private val logger = Logger("otoroshi-pg-client")

  val DefaultSslMode: String = "require"

  /** the options of a client configured with an uri or with its host, port, ... */
  def apply(
      uri: Option[String],
      host: String,
      port: Int,
      database: String,
      user: String,
      password: String,
      ssl: Boolean,
      sslMode: String,
      mtlsConfig: MtlsConfig
  )(using env: Env): PgConnectOptions = {
    val options = uri match {
      case Some(u) => PgConnectOptions.fromUri(u)
      case None    =>
        new PgConnectOptions()
          .setHost(host)
          .setPort(port)
          .setDatabase(database)
          .setUser(user)
          .setPassword(password)
          .applyOnIf(ssl)(_.setSslMode(parseSslMode(sslMode)))
    }
    withTls(options, mtlsConfig)
  }

  /** an unknown mode is read as `require`, what the `ssl` flag meant before modes could be chosen */
  def parseSslMode(mode: String): SslMode = Try(SslMode.of(mode)).getOrElse(SslMode.REQUIRE)

  /** the mode of settings read from json, as the pg client names it */
  def readSslMode(mode: Option[String]): String = mode.filterNot(_.isEmpty).map(m => parseSslMode(m).value).getOrElse(DefaultSslMode)

  /** sets the tls options matching the mode of the options and the tls settings of the client */
  def withTls(options: PgConnectOptions, mtlsConfig: MtlsConfig)(using env: Env): PgConnectOptions = {
    val mode = options.getSslMode
    if (mode == null || mode == SslMode.DISABLE) {
      options
    } else {
      val sslOptions = Option(options.getSslOptions).map(_.copy()).getOrElse(new ClientSSLOptions())
      if (mode == SslMode.VERIFY_FULL) sslOptions.setHostnameVerificationAlgorithm("HTTPS")
      if (mtlsConfig.mtls && mtlsConfig.trustAll) {
        // a trust manager rather than `setTrustAll`: the verify modes refuse to start without trust options
        sslOptions.setTrustOptions(TrustOptions.wrap(new VeryNiceTrustManager(Seq.empty)))
      } else if (mtlsConfig.mtls && (mtlsConfig.certs.nonEmpty || mtlsConfig.trustedCerts.nonEmpty)) {
        val managers = new MtlsConfigManagers(mtlsConfig, env)
        sslOptions.setTrustOptions(TrustOptions.wrap(new ReportingTrustManager(() => managers.trustManager)))
        if (mtlsConfig.certs.nonEmpty) {
          sslOptions.setKeyCertOptions(KeyCertOptions.wrap(new CurrentKeyManager(() => managers.keyManager)))
        }
      } else {
        sslOptions.setTrustOptions(TrustOptions.wrap(new ReportingTrustManager(() => jdkTrustManager)))
      }
      options.setSslOptions(sslOptions)
    }
  }

  /** the trust manager the pg client uses when it is given no trust option */
  private lazy val jdkTrustManager: X509TrustManager = {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    factory.init(null.asInstanceOf[KeyStore])
    factory.getTrustManagers.collectFirst { case m: X509TrustManager => m }.get
  }

  /**
   * The managers built from the otoroshi certificates of a tls config. The certificates of an `MtlsConfig` are
   * resolved once per instance, so each new connection resolves those of a copy, and the managers are built again
   * only when they changed: a certificate renewed, or not loaded yet when the client was created. The global tls
   * settings the managers depend on are part of the identity, so changing them applies to the next connection too.
   */
  private final class MtlsConfigManagers(config: MtlsConfig, env: Env) {

    private val current = new AtomicReference[(String, X509KeyManager, X509TrustManager)](null)

    private def resolve(): (String, X509KeyManager, X509TrustManager) = {
      val resolved     = config.copy()
      val includeJdkCa =
        env.datastores.globalConfigDataStore.latestSafe.map(_.tlsSettings.includeJdkCaClient).getOrElse(true)
      val identity     =
        s"${resolved.wsTlsIdentityKey}|strict=${env.strictBackendServerValidation}|jdkCa=$includeJdkCa"
      val cached       = current.get()
      if (cached != null && cached._1 == identity) {
        cached
      } else {
        val (_, keyManager, trustManager) = DynamicSSLEngineProvider.setupSslContextForWithManagers(
          resolved.actualCerts,
          resolved.actualTrustedCerts,
          resolved.trustAll,
          client = true,
          env
        )
        val managers                      = (
          identity,
          keyManager.asInstanceOf[X509KeyManager],
          trustManager.asInstanceOf[X509TrustManager]
        )
        current.set(managers)
        managers
      }
    }

    def keyManager: X509KeyManager     = resolve()._2
    def trustManager: X509TrustManager = resolve()._3
  }

  /**
   * Checks the server certificate with the current trust manager, and logs why it is rejected: the pg client only
   * reports `SSL handshake failed`.
   */
  private final class ReportingTrustManager(manager: () => X509TrustManager) extends X509ExtendedTrustManager {

    private def reporting(chain: Array[X509Certificate], peer: => String)(check: => Unit): Unit = {
      try {
        check
      } catch {
        case e: CertificateException =>
          val subject = Option(chain).flatMap(_.headOption).map(_.getSubjectX500Principal.getName).getOrElse("none")
          logger.warn(s"the certificate of the postgresql server $peer ($subject) is not trusted: ${e.getMessage}")
          throw e
      }
    }

    private def peerOf(engine: SSLEngine): String = Option(engine).map(e => s"${e.getPeerHost}:${e.getPeerPort}").getOrElse("")

    private def peerOf(socket: Socket): String = Option(socket).map(s => s"${s.getInetAddress}:${s.getPort}").getOrElse("")

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
      reporting(chain, "")(manager().checkServerTrusted(chain, authType))

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      reporting(chain, peerOf(socket)) {
        manager() match {
          case m: X509ExtendedTrustManager => m.checkServerTrusted(chain, authType, socket)
          case m                           => m.checkServerTrusted(chain, authType)
        }
      }

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      reporting(chain, peerOf(engine)) {
        manager() match {
          case m: X509ExtendedTrustManager => m.checkServerTrusted(chain, authType, engine)
          case m                           => m.checkServerTrusted(chain, authType)
        }
      }

    override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit =
      manager().checkClientTrusted(chain, authType)

    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      manager() match {
        case m: X509ExtendedTrustManager => m.checkClientTrusted(chain, authType, socket)
        case m                           => m.checkClientTrusted(chain, authType)
      }

    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      manager() match {
        case m: X509ExtendedTrustManager => m.checkClientTrusted(chain, authType, engine)
        case m                           => m.checkClientTrusted(chain, authType)
      }

    override def getAcceptedIssuers: Array[X509Certificate] = manager().getAcceptedIssuers
  }

  /** presents the client certificate of the current key manager */
  private final class CurrentKeyManager(manager: () => X509KeyManager) extends X509ExtendedKeyManager {

    override def getClientAliases(keyType: String, issuers: Array[Principal]): Array[String] =
      manager().getClientAliases(keyType, issuers)

    override def chooseClientAlias(keyType: Array[String], issuers: Array[Principal], socket: Socket): String =
      manager().chooseClientAlias(keyType, issuers, socket)

    override def getServerAliases(keyType: String, issuers: Array[Principal]): Array[String] =
      manager().getServerAliases(keyType, issuers)

    override def chooseServerAlias(keyType: String, issuers: Array[Principal], socket: Socket): String =
      manager().chooseServerAlias(keyType, issuers, socket)

    override def getCertificateChain(alias: String): Array[X509Certificate] = manager().getCertificateChain(alias)

    override def getPrivateKey(alias: String): PrivateKey = manager().getPrivateKey(alias)

    override def chooseEngineClientAlias(keyType: Array[String], issuers: Array[Principal], engine: SSLEngine): String =
      manager() match {
        case m: X509ExtendedKeyManager => m.chooseEngineClientAlias(keyType, issuers, engine)
        case m                         => m.chooseClientAlias(keyType, issuers, null)
      }

    override def chooseEngineServerAlias(keyType: String, issuers: Array[Principal], engine: SSLEngine): String =
      manager() match {
        case m: X509ExtendedKeyManager => m.chooseEngineServerAlias(keyType, issuers, engine)
        case m                         => m.chooseServerAlias(keyType, issuers, null)
      }
  }
}
