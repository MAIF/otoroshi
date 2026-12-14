package functional

import io.vertx.pgclient.{PgBuilder, PgConnectOptions, SslMode}
import io.vertx.sqlclient.PoolOptions
import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.env.Env
import otoroshi.models.PostgresExporterSettings
import otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings
import otoroshi.statefulclients.PgStatefulClientConfig
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.pg.PgClientOptions
import play.api.libs.json.*

import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import scala.util.Try

/**
 * The tls options of the postgresql clients otoroshi opens on its own (user analytics exporter, postgresql exporter,
 * `pg` stateful client): with no tls option, the pg client only trusted the jdk truststore and could not run in a
 * verify mode at all (#3024).
 */
class PgClientOptionsSpec extends AnyWordSpec with Matchers {

  // the otoroshi certificates of a tls config are only resolved when a connection is opened, never when the options
  // are built: no case here needs an env
  private given Env = null.asInstanceOf[Env]

  private def options(ssl: Boolean, mode: String, mtls: MtlsConfig = MtlsConfig()): PgConnectOptions =
    PgClientOptions(None, "localhost", 5432, "otoroshi", "otoroshi", "otoroshi", ssl, mode, mtls)

  private def fromUri(uri: String, mtls: MtlsConfig = MtlsConfig()): PgConnectOptions =
    PgClientOptions(Some(uri), "ignored", 0, "ignored", "ignored", "ignored", ssl = false, "require", mtls)

  // what the pg client answers when it tries to connect to nothing: its checks of the tls options passed
  private def connectionError(opts: PgConnectOptions): String = {
    val port = {
      val socket = new ServerSocket(0)
      try socket.getLocalPort
      finally socket.close()
    }
    val pool = PgBuilder.pool().connectingTo(opts.setHost("127.0.0.1").setPort(port)).`with`(new PoolOptions().setMaxSize(1)).build()
    try {
      Try(pool.getConnection.toCompletionStage.toCompletableFuture.get(10, TimeUnit.SECONDS)).failed
        .map(e => Option(e.getCause).getOrElse(e).toString)
        .getOrElse("connected")
    } finally {
      pool.close()
    }
  }

  "PgClientOptions" should {

    "leave a connection without ssl in clear" in {
      val opts = options(ssl = false, mode = "verify-full")
      opts.getSslMode mustBe SslMode.DISABLE
      opts.getSslOptions mustBe null
    }

    "verify the certificate chain in require mode, as before" in {
      val opts = options(ssl = true, mode = "require")
      opts.getSslMode mustBe SslMode.REQUIRE
      opts.getSslOptions.getTrustOptions must not be null
      opts.getSslOptions.getHostnameVerificationAlgorithm mustBe null
      opts.getSslOptions.getKeyCertOptions mustBe null
    }

    "verify the host name in verify-full mode" in {
      val opts = options(ssl = true, mode = "verify-full")
      opts.getSslMode mustBe SslMode.VERIFY_FULL
      opts.getSslOptions.getHostnameVerificationAlgorithm mustBe "HTTPS"
      opts.getSslOptions.getTrustOptions must not be null
    }

    "read the mode of the uri" in {
      fromUri("postgresql://u:p@db:5432/otoroshi").getSslMode mustBe SslMode.DISABLE
      val opts = fromUri("postgresql://u:p@db:5432/otoroshi?sslmode=verify-full")
      opts.getSslMode mustBe SslMode.VERIFY_FULL
      opts.getSslOptions.getHostnameVerificationAlgorithm mustBe "HTTPS"
      opts.getSslOptions.getTrustOptions must not be null
    }

    "pass the checks of the pg client in every mode" in {
      // before, verify-ca and verify-full ended in a NullPointerException or in 'Trust options must be specified'
      Seq("require", "verify-ca", "verify-full").foreach { mode =>
        withClue(s"$mode: ") {
          connectionError(options(ssl = true, mode = mode)) must include("Connection refused")
          connectionError(fromUri(s"postgresql://u:p@db:5432/otoroshi?sslmode=$mode")) must include("Connection refused")
          connectionError(options(ssl = true, mode = mode, MtlsConfig(mtls = true, trustAll = true))) must include(
            "Connection refused"
          )
        }
      }
    }

    "trust any server certificate with trust all" in {
      val opts = options(ssl = true, mode = "verify-ca", MtlsConfig(mtls = true, trustAll = true))
      opts.getSslOptions.getTrustOptions must not be null
      opts.getSslOptions.getKeyCertOptions mustBe null
    }

    "use the otoroshi certificates of custom tls settings" in {
      val trusted = options(ssl = true, mode = "require", MtlsConfig(trustedCerts = Seq("ca"), mtls = true))
      trusted.getSslOptions.getTrustOptions must not be null
      trusted.getSslOptions.getKeyCertOptions mustBe null
      val client  = options(ssl = true, mode = "require", MtlsConfig(certs = Seq("client"), trustedCerts = Seq("ca"), mtls = true))
      client.getSslOptions.getTrustOptions must not be null
      client.getSslOptions.getKeyCertOptions must not be null
      val uri     = fromUri("postgresql://u:p@db:5432/otoroshi?sslmode=require", MtlsConfig(certs = Seq("client"), mtls = true))
      uri.getSslOptions.getKeyCertOptions must not be null
    }

    "ignore custom tls settings that are not enabled" in {
      val opts = options(ssl = true, mode = "require", MtlsConfig(certs = Seq("client"), trustedCerts = Seq("ca")))
      opts.getSslOptions.getKeyCertOptions mustBe null
    }

    "read a mode as the pg client names it" in {
      PgClientOptions.readSslMode(None) mustBe "require"
      PgClientOptions.readSslMode(Some("")) mustBe "require"
      PgClientOptions.readSslMode(Some("VERIFY-FULL")) mustBe "verify-full"
      PgClientOptions.readSslMode(Some("verify-ca")) mustBe "verify-ca"
      PgClientOptions.readSslMode(Some("unknown")) mustBe "require"
    }
  }

  "UserAnalyticsExporterSettings" should {

    val format = UserAnalyticsExporterSettings.format

    "read a config saved before the tls settings" in {
      val settings = format.reads(Json.obj("host" -> "db", "ssl" -> true)).get
      settings.ssl mustBe true
      settings.sslMode mustBe "require"
      settings.mtlsConfig mustBe MtlsConfig()
    }

    "round trip the tls settings" in {
      val settings = UserAnalyticsExporterSettings(
        ssl = true,
        sslMode = "verify-full",
        mtlsConfig = MtlsConfig(certs = Seq("client"), trustedCerts = Seq("ca"), mtls = true)
      )
      val json     = format.writes(settings)
      (json \ "ssl_mode").as[String] mustBe "verify-full"
      (json \ "mtlsConfig" \ "trustedCerts").as[Seq[String]] mustBe Seq("ca")
      format.reads(json).get mustBe settings
    }

    "still be built and copied with the signatures from before the tls settings" in {
      val mtls     = MtlsConfig(trustedCerts = Seq("ca"), mtls = true)
      val built    = UserAnalyticsExporterSettings(None, "db", 5432, "otoroshi", "u", "p", "public", "t", 10, true, 30, 30000, false, Seq.empty)
      built mustBe UserAnalyticsExporterSettings(host = "db", user = "u", password = "p", tablePrefix = "t", ssl = true)
      built mustBe new UserAnalyticsExporterSettings(None, "db", 5432, "otoroshi", "u", "p", "public", "t", 10, true, 30, 30000, false, Seq.empty)
      val settings = built.copy(sslMode = "verify-full", mtlsConfig = mtls)
      // the copy from before keeps the tls settings
      val copied   = settings.copy(None, "other", 5432, "otoroshi", "u", "p", "public", "t", 10, true, 30, 30000, false, Seq.empty)
      copied mustBe settings.copy(host = "other")
      copied.mtlsConfig mustBe mtls
    }
  }

  "PostgresExporterSettings" should {

    val format = PostgresExporterSettings.format

    "read a config saved before the tls settings" in {
      val settings = format.reads(Json.obj("host" -> "db", "ssl" -> true)).get
      settings.sslMode mustBe "require"
      settings.mtlsConfig mustBe MtlsConfig()
    }

    "round trip the tls settings" in {
      val settings = PostgresExporterSettings(
        ssl = true,
        sslMode = "verify-ca",
        mtlsConfig = MtlsConfig(trustedCerts = Seq("ca"), mtls = true)
      )
      format.reads(format.writes(settings)).get mustBe settings
    }

    "still be built and copied with the signatures from before the tls settings" in {
      val built    = PostgresExporterSettings(None, "db", 5432, "otoroshi", "u", "p", "public", "t", 5, true, 0)
      built mustBe PostgresExporterSettings(host = "db", user = "u", password = "p", schema = "public", table = "t", ssl = true)
      built mustBe new PostgresExporterSettings(None, "db", 5432, "otoroshi", "u", "p", "public", "t", 5, true, 0)
      val settings = built.copy(sslMode = "verify-ca", mtlsConfig = MtlsConfig(trustedCerts = Seq("ca"), mtls = true))
      settings.copy(None, "other", 5432, "otoroshi", "u", "p", "public", "t", 5, true, 0) mustBe settings.copy(host = "other")
    }
  }

  "PgStatefulClientConfig" should {

    "read a config declared before the tls settings" in {
      val config = PgStatefulClientConfig(Json.obj("id" -> "pg", "kind" -> "pg", "uri" -> "postgresql://db/otoroshi"))
      config.uri mustBe "postgresql://db/otoroshi"
      config.poolSize mustBe 10
      config.mtlsConfig mustBe MtlsConfig()
    }

    "read its tls settings" in {
      val config = PgStatefulClientConfig(
        Json.obj("uri" -> "postgresql://db/otoroshi", "poolSize" -> 2, "mtlsConfig" -> Json.obj("mtls" -> true, "trustedCerts" -> Json.arr("ca")))
      )
      config.mtlsConfig mustBe MtlsConfig(trustedCerts = Seq("ca"), mtls = true)
    }

    "still be built as before" in {
      val built = PgStatefulClientConfig("postgresql://db/otoroshi", 2)
      built mustBe new PgStatefulClientConfig("postgresql://db/otoroshi", 2)
      built mustBe PgStatefulClientConfig("postgresql://db/otoroshi", 2, MtlsConfig())
      PgStatefulClientConfig("postgresql://db/otoroshi").poolSize mustBe 10
      // the copy from before keeps the tls settings
      val mtls  = MtlsConfig(trustedCerts = Seq("ca"), mtls = true)
      val tls   = PgStatefulClientConfig("postgresql://db/otoroshi", 2, mtls)
      tls.copy("postgresql://db/other", 3) mustBe PgStatefulClientConfig("postgresql://db/other", 3, mtls)
      tls.copy(poolSize = 4) mustBe PgStatefulClientConfig("postgresql://db/otoroshi", 4, mtls)
    }

    "be another config when its tls settings change" in {
      val plain = PgStatefulClientConfig("postgresql://db/otoroshi", 2)
      plain.isSameConfig(PgStatefulClientConfig("postgresql://db/otoroshi", 2)) mustBe true
      plain.isSameConfig(plain.copy(mtlsConfig = MtlsConfig(trustedCerts = Seq("ca"), mtls = true))) mustBe false
    }
  }
}
