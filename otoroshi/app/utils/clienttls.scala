package otoroshi.utils.tls

import otoroshi.env.Env
import otoroshi.ssl.DynamicSSLEngineProvider
import otoroshi.utils.http.MtlsConfig

import java.net.Socket
import java.security.{KeyStore, Principal, PrivateKey}
import java.security.cert.{CertificateException, X509Certificate}
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*

/**
 * The key and trust managers of a client otoroshi opens on its own (a postgresql pool, a redis connection, ...) from
 * the otoroshi certificates of its tls settings. The managers are resolved at each handshake, so a renewed certificate,
 * or one not loaded yet when the client was created, is picked up by the next connection.
 */
object ClientTlsManagers {

  /** the trust manager of the jdk, used by a client given no trust option */
  lazy val jdkTrustManager: X509TrustManager = {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    factory.init(null.asInstanceOf[KeyStore])
    factory.getTrustManagers.collectFirst { case m: X509TrustManager => m }.get
  }

  /**
   * The managers built from the otoroshi certificates of a tls config. The certificates of an `MtlsConfig` are resolved
   * once per instance, so each new connection resolves those of a copy, and the managers are built again only when they
   * changed: a certificate renewed, or not loaded yet when the client was created. The global tls settings the managers
   * depend on are part of the identity, so changing them applies to the next connection too.
   */
  final class MtlsConfigManagers(config: MtlsConfig, env: Env) {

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
   * Checks the peer certificates with the current trust manager. `rejected` is told why a server certificate is
   * refused, for the clients that drop the cause of a failed handshake.
   */
  final class CurrentTrustManager(
      manager: () => X509TrustManager,
      rejected: (Array[X509Certificate], String, CertificateException) => Unit = (_, _, _) => ()
  ) extends X509ExtendedTrustManager {

    private def checking(chain: Array[X509Certificate], peer: => String)(check: => Unit): Unit = {
      try {
        check
      } catch {
        case e: CertificateException =>
          rejected(chain, peer, e)
          throw e
      }
    }

    private def peerOf(engine: SSLEngine): String = Option(engine).map(e => s"${e.getPeerHost}:${e.getPeerPort}").getOrElse("")

    private def peerOf(socket: Socket): String = Option(socket).map(s => s"${s.getInetAddress}:${s.getPort}").getOrElse("")

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
      checking(chain, "")(manager().checkServerTrusted(chain, authType))

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      checking(chain, peerOf(socket)) {
        manager() match {
          case m: X509ExtendedTrustManager => m.checkServerTrusted(chain, authType, socket)
          case m                           => m.checkServerTrusted(chain, authType)
        }
      }

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      checking(chain, peerOf(engine)) {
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
  final class CurrentKeyManager(manager: () => X509KeyManager) extends X509ExtendedKeyManager {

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
