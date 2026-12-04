package functional

import com.sun.net.httpserver.{HttpsConfigurator, HttpsExchange, HttpsParameters, HttpsServer}
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.ssl.TlsNamedGroups
import otoroshi.utils.http.{AhcClientsPerTlsIdentity, WsClientTlsEngineFactory}
import play.api.libs.json.{JsValue, Json}
import play.api.libs.ws.WSRequest
import play.api.libs.ws.ahc.{AhcWSClient, AhcWSClientConfig}
import play.shaded.ahc.org.asynchttpclient.DefaultAsyncHttpClient

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.*
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The tls identities of the default ws client (AHC), without an otoroshi instance: one AHC client per identity built
 * from a main client, against a JDK https server that requires a client certificate and answers with the client
 * certificate it saw, the client port of the connection (to see which connection served the call) and the Host header.
 * The routing of the proxy engine to them is covered by BackendMtlsSpec with `wsTlsIdentities = true`.
 */
class WsClientTlsIdentitiesSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {

  import WsClientTlsIdentitiesSpec.*

  private implicit val system: ActorSystem  = ActorSystem("ws-client-tls-identities")
  private implicit val mat: Materializer    = Materializer(system)
  private implicit val ec: ExecutionContext = system.dispatcher

  // two CAs: one signs the backend server certificate, the other the client certificates the backend accepts
  private val serverCa   = ca("CN=Server CA")
  private val clientCa   = ca("CN=Client CA")
  private val otherCa    = ca("CN=Other CA")
  private val serverCert = leaf("CN=localhost", serverCa, server = true)
  private val alice      = leaf("CN=alice", clientCa, server = false)
  private val bob        = leaf("CN=bob", clientCa, server = false)
  private val mallory    = leaf("CN=mallory", otherCa, server = false)

  private val backend = new EchoTlsBackend(serverCert, clientCa = Some(clientCa))
  private val url     = s"https://localhost:${backend.port}/"

  private val main    = AhcWSClient(AhcWSClientConfig())
  private val clients =
    new AhcClientsPerTlsIdentity(main.underlying[DefaultAsyncHttpClient], 10.minutes, 1000L, system.scheduler)

  override protected def afterAll(): Unit = {
    clients.close()
    main.close()
    backend.stop()
    Await.result(system.terminate(), 10.seconds)
  }

  // what WsClientTlsIdentities builds from a target tls config: an identity key and an engine factory
  private def call(
      key: String,
      client: Option[X509Bundle],
      trusted: Seq[X509Bundle] = Seq(serverCa),
      trustAll: Boolean = false,
      loose: Boolean = false,
      namedGroups: Option[Seq[String]] = None,
      to: String = url
  ): WSRequest = {
    def factory = {
      val ctx = SSLContext.getInstance("TLS")
      ctx.init(
        client.map(_.toKeyManagerFactory().getKeyManagers).orNull,
        if (trustAll) Array[TrustManager](TrustAllManager) else trustManagers(trusted),
        null
      )
      new WsClientTlsEngineFactory(ctx, loose, namedGroups)
    }
    clients.client(key, factory).url(to)
  }

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  private def get(req: WSRequest): JsValue = {
    val resp = await(req.get())
    resp.status shouldBe 200
    Json.parse(resp.body)
  }

  private def failure(req: WSRequest): Throwable =
    Try(await(req.get())).failed.getOrElse(fail("the call should have failed"))

  "the tls identities of the ws client" should {

    "present the client certificate of each identity to the same host:port and keep the connections apart" in {
      val a1 = get(call("alice", Some(alice)))
      val b1 = get(call("bob", Some(bob)))
      val a2 = get(call("alice", Some(alice)))
      val b2 = get(call("bob", Some(bob)))
      Seq(a1, a2).map(r => (r \ "client").as[String]) shouldBe Seq("CN=alice", "CN=alice")
      Seq(b1, b2).map(r => (r \ "client").as[String]) shouldBe Seq("CN=bob", "CN=bob")
      // keep-alive inside an identity, never across identities
      (a1 \ "port").as[Int] shouldBe (a2 \ "port").as[Int]
      (b1 \ "port").as[Int] shouldBe (b2 \ "port").as[Int]
      (a1 \ "port").as[Int] should not be (b1 \ "port").as[Int]
      (a1 \ "host").as[String] shouldBe s"localhost:${backend.port}"
    }

    "be refused by an mtls backend without client certificate, or with one from another CA" in {
      failure(call("nobody", None))
      failure(call("mallory", Some(mallory)))
    }

    "only trust the configured CAs, or anything with trustAll" in {
      failure(call("alice-other-ca", Some(alice), trusted = Seq(otherCa))).getMessage.toLowerCase should include(
        "certification path"
      )
      (get(call("alice-trust-all", Some(alice), trusted = Seq(otherCa), trustAll = true)) \ "client")
        .as[String] shouldBe "CN=alice"
    }

    "verify the hostname of the backend unless loose" in {
      // the server certificate only names localhost
      val byIp = s"https://127.0.0.1:${backend.port}/"
      failure(call("alice", Some(alice), to = byIp)).getMessage.toLowerCase should include("subject alternative")
      (get(call("alice-loose", Some(alice), loose = true, to = byIp)) \ "client").as[String] shouldBe "CN=alice"
    }

    "offer the tls named groups" in {
      assume(TlsNamedGroups.isSupported, s"no post-quantum hybrid groups on JDK ${Runtime.version()}")
      val pq = new EchoTlsBackend(serverCert, clientCa = Some(clientCa), namedGroups = Some(Seq("X25519MLKEM768")))
      try {
        val pqUrl = s"https://localhost:${pq.port}/"
        val hybrid = call("alice-hybrid", Some(alice), namedGroups = Some(Seq("X25519MLKEM768")), to = pqUrl)
        (get(hybrid) \ "client").as[String] shouldBe "CN=alice"
        failure(call("alice-classical", Some(alice), namedGroups = Some(Seq("secp256r1")), to = pqUrl))
      } finally {
        pq.stop()
      }
    }

    "start no thread per identity" in {
      def threads(prefix: String): Int = Thread.getAllStackTraces.keySet.asScala.count(_.getName.startsWith(prefix))
      val start    = System.nanoTime()
      val presents = (1 to 50).map { idx =>
        (get(call(s"many-$idx", Some(if (idx % 2 == 0) alice else bob))) \ "client").as[String]
      }
      val elapsed  = (System.nanoTime() - start).nanos.toMillis
      presents.distinct.sorted shouldBe Seq("CN=alice", "CN=bob")
      clients.size should be >= 50L
      // the identities run on the event loop of the main client (at most 2 threads per core) and share one timer
      threads("AsyncHttpClient") should be <= (Runtime.getRuntime.availableProcessors() * 2 + 1)
      threads("otoroshi-ws-tls-timer") shouldBe 1
      info(s"50 new identities (client + connection + handshake + call): $elapsed ms")
    }
  }
}

object WsClientTlsIdentitiesSpec {

  object TrustAllManager extends X509ExtendedTrustManager {
    def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                    = ()
    def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                    = ()
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit    = ()
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit    = ()
    def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = ()
    def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = ()
    def getAcceptedIssuers: Array[X509Certificate]                                                   = Array.empty
  }

  def trustManagers(cas: Seq[X509Bundle]): Array[TrustManager] = {
    val ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType)
    ks.load(null, null)
    cas.zipWithIndex.foreach { case (ca, idx) => ks.setCertificateEntry(s"ca-$idx", ca.getCertificate) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(ks)
    tmf.getTrustManagers
  }

  def ca(subject: String): X509Bundle =
    new CertificateBuilder().subject(subject).setIsCertificateAuthority(true).ecp256().buildSelfSigned()

  def leaf(subject: String, issuer: X509Bundle, server: Boolean): X509Bundle = {
    val builder = new CertificateBuilder().subject(subject).ecp256()
    if (server) builder.addSanDnsName("localhost").addExtendedKeyUsageServerAuth()
    else builder.addExtendedKeyUsageClientAuth()
    builder.buildIssuedBy(issuer)
  }

  /**
   * A tls backend answering with the client certificate it got, the client port of the connection and the Host
   * header. Requires a client certificate signed by `clientCa` when there is one.
   */
  final class EchoTlsBackend(
      serverCert: X509Bundle,
      clientCa: Option[X509Bundle],
      namedGroups: Option[Seq[String]] = None
  ) {
    private val ctx    = SSLContext.getInstance("TLS")
    ctx.init(serverCert.toKeyManagerFactory().getKeyManagers, clientCa.map(ca => trustManagers(Seq(ca))).orNull, null)
    private val server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.setHttpsConfigurator(new HttpsConfigurator(ctx) {
      override def configure(p: HttpsParameters): Unit = {
        val params = ctx.getDefaultSSLParameters
        params.setNeedClientAuth(clientCa.isDefined)
        namedGroups.foreach(groups => TlsNamedGroups.set(params, groups))
        p.setSSLParameters(params)
      }
    })
    server.createContext(
      "/",
      exchange => {
        val session = exchange.asInstanceOf[HttpsExchange].getSSLSession
        val client  = Try(session.getPeerCertificates.head.asInstanceOf[X509Certificate])
          .map(_.getSubjectX500Principal.getName)
          .getOrElse("none")
        val body    = Json
          .stringify(
            Json.obj(
              "client" -> client,
              "port"   -> exchange.getRemoteAddress.getPort,
              "host"   -> Option(exchange.getRequestHeaders.getFirst("Host")).getOrElse("")
            )
          )
          .getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.length.toLong)
        exchange.getResponseBody.write(body)
        exchange.close()
      }
    )
    server.setExecutor(Executors.newCachedThreadPool())
    server.start()

    def port: Int    = server.getAddress.getPort
    def stop(): Unit = server.stop(0)
  }
}
