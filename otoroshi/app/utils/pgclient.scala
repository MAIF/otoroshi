package otoroshi.utils.pg

import io.vertx.core.net.{ClientSSLOptions, KeyCertOptions, TrustOptions}
import io.vertx.pgclient.{PgConnectOptions, SslMode}
import otoroshi.env.Env
import otoroshi.ssl.VeryNiceTrustManager
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.tls.ClientTlsManagers.{jdkTrustManager, CurrentKeyManager, CurrentTrustManager, MtlsConfigManagers}
import play.api.Logger

import java.security.cert.{CertificateException, X509Certificate}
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
        sslOptions.setTrustOptions(TrustOptions.wrap(new CurrentTrustManager(() => managers.trustManager, reportRejected)))
        if (mtlsConfig.certs.nonEmpty) {
          sslOptions.setKeyCertOptions(KeyCertOptions.wrap(new CurrentKeyManager(() => managers.keyManager)))
        }
      } else {
        sslOptions.setTrustOptions(TrustOptions.wrap(new CurrentTrustManager(() => jdkTrustManager, reportRejected)))
      }
      options.setSslOptions(sslOptions)
    }
  }

  /** logs why a server certificate is rejected: the pg client only reports `SSL handshake failed` */
  private def reportRejected(chain: Array[X509Certificate], peer: String, e: CertificateException): Unit = {
    val subject = Option(chain).flatMap(_.headOption).map(_.getSubjectX500Principal.getName).getOrElse("none")
    logger.warn(s"the certificate of the postgresql server $peer ($subject) is not trusted: ${e.getMessage}")
  }
}
