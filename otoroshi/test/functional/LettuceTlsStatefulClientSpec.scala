package functional

import com.dimafeng.testcontainers.GenericContainer
import com.dimafeng.testcontainers.GenericContainer.FileSystemBind
import io.lettuce.core.api.StatefulRedisConnection
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.wait.strategy.Wait
import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.statefulclients.*
import otoroshi.storage.drivers.lettuce.LettuceRedis
import otoroshi.utils.http.MtlsConfig
import play.api.Configuration

import java.nio.file.{Files, Path, Paths}
import scala.concurrent.duration.DurationInt
import scala.util.{Failure, Success, Try}

/**
 * The redis stateful clients with tls settings (#3026), against redis instances only accepting TLS with a certificate
 * signed by a test authority, that the jvm truststore does not know:
 *
 *   - one checks the client certificate when one is presented, without requiring it
 *   - one requires a client certificate signed by the test authority
 *
 * The test authority and the client certificate are otoroshi certificates. The dedicated redis of the distributed rate
 * limiter is the one requiring a client certificate, with its tls settings in the configuration. The trust is strict,
 * as on a fresh install, so the trusted certificates are the only ones the server certificate is checked against.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.LettuceTlsStatefulClientSpec'
 */
class LettuceTlsStatefulClientSpec extends OtoroshiSpec with BeforeAndAfterAll {

  private val redisPort    = 6379
  private val caId         = "redis-tls-test-ca"
  private val clientCertId = "redis-tls-test-client"

  private def certPath(name: String): Path =
    Paths.get(getClass.getResource(s"/certificates/redis-tls/$name").toURI)

  private def certPem(name: String): String = Files.readString(certPath(name))

  // the directory of the test material is mounted: a classpath resource mapping is copied to the container with
  // commons-compress, which fails on the commons-lang3 of the test classpath
  private def certsBind: FileSystemBind =
    FileSystemBind(certPath("ca-cert.pem").getParent.toString, "/certs", BindMode.READ_ONLY)

  private def redisContainer(authClients: String): GenericContainer = GenericContainer(
    dockerImage = "redis:7-alpine",
    exposedPorts = Seq(redisPort),
    command = Seq(
      "redis-server",
      "--port",
      "0",
      "--tls-port",
      redisPort.toString,
      "--tls-cert-file",
      "/certs/server-cert.pem",
      "--tls-key-file",
      "/certs/server-key.pem",
      "--tls-ca-cert-file",
      "/certs/ca-cert.pem",
      "--tls-auth-clients",
      authClients
    ),
    waitStrategy = Wait.forLogMessage(".*Ready to accept connections.*\\n", 1),
    fileSystemBind = Seq(certsBind)
  )

  private lazy val clientCertOptional = redisContainer("optional")
  private lazy val clientCertRequired = redisContainer("yes")

  private def uri(container: GenericContainer): String =
    s"rediss://${container.host}:${container.mappedPort(redisPort)}/0"

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration
      .from(
        Map(
          "otoroshi.ssl.trust.strictBackendServerValidation"            -> "strict",
          "otoroshi.rate-limiter.distributed-redis.enabled"             -> true,
          "otoroshi.rate-limiter.distributed-redis.urisStr"             -> uri(clientCertRequired),
          "otoroshi.rate-limiter.distributed-redis.tls.enabled"         -> true,
          "otoroshi.rate-limiter.distributed-redis.tls.trustedCertsStr" -> caId,
          "otoroshi.rate-limiter.distributed-redis.tls.certsStr"        -> clientCertId
        )
      )
      .withFallback(configuration)
  }

  override def beforeAll(): Unit = {
    clientCertOptional.start()
    clientCertRequired.start()
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    given env: Env = otoroshiComponents.env
    // the authority of an internal pki is imported without its private key
    val ca         = Cert("redis tls test ca", certPem("ca-cert.pem"), "").copy(id = caId)
    val clientCert = Cert("redis tls test client", certPem("client-cert.pem"), certPem("client-key.pem"))
      .copy(id = clientCertId, client = true)
    ca.save()(using env.otoroshiExecutionContext, env).futureValue
    clientCert.save()(using env.otoroshiExecutionContext, env).futureValue
    // the certificate store is fed from the proxy state, which syncs periodically
    def inStore: Boolean = Seq(caId, clientCertId).forall(DynamicSSLEngineProvider.certificates.contains)
    var waited           = 0
    while (!inStore && waited < 60) {
      await(500.millis)
      waited += 1
    }
    withClue("the test certificates never showed up in the store ") {
      inStore mustBe true
    }
  }

  override def afterAll(): Unit = {
    stopAll()
    clientCertOptional.stop()
    clientCertRequired.stop()
  }

  private def ping(config: StatefulClientConfig[StatefulRedisConnection[String, ByteString]]): Try[String] = Try {
    otoroshiComponents.env.statefulClientsManager.client(s"redis-tls-test-${IdGenerator.uuid}", config).sync().ping()
  }

  private def causes(result: Try[?]): String = result match {
    case Success(value) => s"connected: $value"
    case Failure(e)     =>
      Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).map(_.toString).mkString(" <- ")
  }

  private def trusting(ids: String*): MtlsConfig = MtlsConfig(trustedCerts = ids, mtls = true)

  "The redis stateful clients" should {

    "not trust the internal authority without tls settings: the jvm truststore does not know it" in {
      val result = ping(LettuceStatefulClientConfig(uri(clientCertOptional)))
      withClue(causes(result)) {
        result.isFailure mustBe true
        causes(result) must include("PKIX")
      }
    }

    "trust the internal authority from the otoroshi certificates" in {
      val result = ping(LettuceTlsStatefulClientConfig(uri(clientCertOptional), trusting(caId)))
      withClue(causes(result)) {
        result mustBe Success("PONG")
      }
    }

    "ignore the otoroshi certificates when the custom tls settings are off" in {
      val result = ping(
        LettuceTlsStatefulClientConfig(uri(clientCertOptional), MtlsConfig(trustedCerts = Seq(caId), mtls = false))
      )
      withClue(causes(result)) {
        result.isFailure mustBe true
        causes(result) must include("PKIX")
      }
    }

    "not trust a server certificate the trusted certificates did not sign" in {
      val result = ping(LettuceTlsStatefulClientConfig(uri(clientCertOptional), trusting(Cert.OtoroshiCA)))
      withClue(causes(result)) {
        result.isFailure mustBe true
      }
    }

    "trust any server certificate with trust all" in {
      val result =
        ping(LettuceTlsStatefulClientConfig(uri(clientCertOptional), MtlsConfig(mtls = true, trustAll = true)))
      withClue(causes(result)) {
        result mustBe Success("PONG")
      }
    }

    "present the client certificate a redis requires" in {
      val result = ping(
        LettuceTlsStatefulClientConfig(
          uri(clientCertRequired),
          MtlsConfig(certs = Seq(clientCertId), trustedCerts = Seq(caId), mtls = true)
        )
      )
      withClue(causes(result)) {
        result mustBe Success("PONG")
      }
    }

    "be refused by a redis requiring a client certificate when none is presented" in {
      val result = ping(LettuceTlsStatefulClientConfig(uri(clientCertRequired), trusting(caId)))
      withClue(causes(result)) {
        result.isFailure mustBe true
      }
    }

    "reach a redis requiring a client certificate from the client of the distributed rate limiter" in {
      given env: Env = otoroshiComponents.env
      env.rateLimiter.distributedRedisTls mustBe MtlsConfig(
        certs = Seq(clientCertId),
        trustedCerts = Seq(caId),
        mtls = true
      )
      val redis = env.rateLimiter.globalRateLimiterRedis
      redis mustBe a[LettuceRedis]
      val key   = s"redis-tls-test:${IdGenerator.uuid}"
      redis.set(key, "hello").futureValue mustBe true
      redis.get(key).futureValue.map(_.utf8String) mustBe Some("hello")
      redis.del(key).futureValue mustBe 1L
    }
  }
}
