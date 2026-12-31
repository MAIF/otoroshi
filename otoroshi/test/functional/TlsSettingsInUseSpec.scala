package functional

import com.typesafe.config.ConfigFactory
import otoroshi.next.models.NgTlsConfig
import play.api.Configuration

import scala.concurrent.duration.*

/**
 * The changes of `tlsSettings.strictBackendServerValidation` on a running instance: nothing else changes, so nothing
 * but the setting can have the tls contexts built again. See TlsKnownDefectsOutboundSpec for the harness.
 *
 * sbt "testOnly functional.TlsSettingsInUseSpec"
 */
class TlsSettingsInUseSpec extends OtoroshiSpec with OutboundTlsHarness {

  import OutboundTlsFixtures.*

  private val cacerts = jvmTrustStore

  override def getTestConfiguration(configuration: Configuration): Configuration =
    Configuration(
      ConfigFactory
        .parseString(s"""
          |otoroshi.ssl.trust.strictBackendServerValidation = "global"
          |otoroshi.ssl.cacert.path = "$cacerts"
          |otoroshi.ssl.cacert.password = "$cacertsPassword"
          |""".stripMargin)
        .resolve()
    ).withFallback(configuration)

  private val client = clientCert("tls-settings-in-use")

  private val plain    = "tls-settings-plain.oto.tools"
  private val identity = "tls-settings-identity.oto.tools"

  "the tls contexts in use" should {
    "warm up" in {
      startOtoroshi()
      register(Seq(client))
      updateTlsSettings(_.copy(strictBackendServerValidation = false))
      await(3.seconds)
    }
    "follow the strict validation of the servers" in {
      withBackend(new ProbeBackend(Some(untrustedServer("localhost")))) { backend =>
        // the global context (the client that reads it), and the one kept for a tls identity
        route(plain, target("localhost", backend.port, NgTlsConfig()), Map("otoroshi-core-use-akka-http-client" -> "true"))
        route(identity, target("localhost", backend.port, NgTlsConfig(enabled = true, certs = Seq(client.id))))
        def statuses = Seq(call(plain).status, call(identity).status)
        def become(expected: Seq[Int]): Unit = {
          val deadline = System.currentTimeMillis() + 20000L
          var last     = statuses
          while (last != expected && System.currentTimeMillis() < deadline) {
            await(500.millis)
            last = statuses
          }
          last mustBe expected
        }
        become(Seq(200, 200))
        updateTlsSettings(_.copy(strictBackendServerValidation = true))
        become(Seq(502, 502))
        updateTlsSettings(_.copy(strictBackendServerValidation = false))
        become(Seq(200, 200))
      }
    }
    "shutdown" in {
      stopAll()
    }
  }
}
