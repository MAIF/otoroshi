package functional

import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.env.Env
import otoroshi.statefulclients.*
import otoroshi.utils.http.MtlsConfig
import play.api.libs.json.*

/**
 * The tls settings of the redis stateful clients (#3026). The handshakes themselves are exercised against real redis
 * instances by `LettuceTlsStatefulClientSpec`.
 */
class LettuceClientTlsSpec extends AnyWordSpec with Matchers {

  // the otoroshi certificates of a tls config are only resolved at a handshake, never when the options are built: no
  // case here needs an env
  private given Env = null.asInstanceOf[Env]

  private val uri = "rediss://localhost:6380/0"

  "The ssl options of a redis client" should {

    "be the lettuce ones when the custom tls settings are off" in {
      LettuceClientTls.sslOptions(MtlsConfig()) mustBe None
      LettuceClientTls.sslOptions(
        MtlsConfig(certs = Seq("client"), trustedCerts = Seq("ca"), trustAll = true, mtls = false)
      ) mustBe None
    }

    "be the lettuce ones when the custom tls settings give no certificate" in {
      LettuceClientTls.sslOptions(MtlsConfig(mtls = true)) mustBe None
    }

    "trust any server certificate with trust all" in {
      val options = LettuceClientTls.sslOptions(MtlsConfig(mtls = true, trustAll = true))
      options.isDefined mustBe true
      // the context is built, as lettuce does at each connection
      options.get.createSslContextBuilder().build().isClient mustBe true
    }

    "use the otoroshi certificates when the custom tls settings give some" in {
      LettuceClientTls.sslOptions(MtlsConfig(trustedCerts = Seq("ca"), mtls = true)).isDefined mustBe true
      LettuceClientTls.sslOptions(MtlsConfig(certs = Seq("client"), mtls = true)).isDefined mustBe true
    }
  }

  "The redis stateful clients with tls settings" should {

    "be read from the json of a stateful client" in {
      val mtls   = MtlsConfig(certs = Seq("client"), trustedCerts = Seq("ca"), mtls = true)
      val config = LettuceTlsStatefulClientConfig(Json.obj("uri" -> uri, "mtlsConfig" -> mtls.json))
      config mustBe LettuceTlsStatefulClientConfig(uri, mtls)
    }

    "be read without tls settings as the default ones" in {
      LettuceTlsStatefulClientConfig(Json.obj("uri" -> uri)) mustBe LettuceTlsStatefulClientConfig(uri, MtlsConfig())
    }

    "be another config when the tls settings change" in {
      val mtls = MtlsConfig(trustedCerts = Seq("ca"), mtls = true)
      LettuceTlsStatefulClientConfig(uri, mtls).isSameConfig(LettuceTlsStatefulClientConfig(uri, mtls)) mustBe true
      LettuceTlsStatefulClientConfig(uri, mtls)
        .isSameConfig(LettuceTlsStatefulClientConfig(uri, mtls.copy(trustedCerts = Seq("other")))) mustBe false
      LettuceTlsStatefulClientConfig(uri, mtls).isSameConfig(LettuceStatefulClientConfig(uri)) mustBe false
      LettuceStatefulClientConfig(uri).isSameConfig(LettuceTlsStatefulClientConfig(uri, mtls)) mustBe false

      LettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)
        .isSameConfig(LettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)) mustBe true
      LettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)
        .isSameConfig(LettuceClusterTlsStatefulClientConfig(Seq(uri), MtlsConfig())) mustBe false

      DistributedRateLimiterLettuceTlsStatefulClientConfig(uri, mtls)
        .isSameConfig(DistributedRateLimiterLettuceTlsStatefulClientConfig(uri, mtls)) mustBe true
      DistributedRateLimiterLettuceTlsStatefulClientConfig(uri, mtls)
        .isSameConfig(DistributedRateLimiterLettuceStatefulClientConfig(uri)) mustBe false

      DistributedRateLimiterLettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)
        .isSameConfig(DistributedRateLimiterLettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)) mustBe true
      DistributedRateLimiterLettuceClusterTlsStatefulClientConfig(Seq(uri), mtls)
        .isSameConfig(DistributedRateLimiterLettuceClusterStatefulClientConfig(Seq(uri))) mustBe false
    }
  }
}
