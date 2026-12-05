package functional

import com.typesafe.config.ConfigFactory
import io.netty.bootstrap.Bootstrap
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.{Channel, ChannelHandlerContext, ChannelInboundHandlerAdapter, ChannelInitializer, MultiThreadIoEventLoopGroup}
import io.netty.handler.codec.http3.*
import io.netty.handler.codec.quic.*
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.pkitesting.CertificateBuilder.{Algorithm, KeyUsage}
import io.netty.pkitesting.{CertificateBuilder, X509Bundle}
import io.netty.util.ReferenceCountUtil
import io.netty.util.concurrent.GenericFutureListener
import org.scalatest.BeforeAndAfterAll
import otoroshi.models.Target
import otoroshi.netty.NettyHttp3Client
import otoroshi.next.models.NgPluginInstance
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{NgHasClientCertValidator, XForwardedHeaders}
import otoroshi.security.IdGenerator
import otoroshi.ssl.{Cert, DynamicSSLEngineProvider}
import otoroshi.utils.http.MtlsConfig
import play.api.Configuration
import play.api.libs.json.Json

import java.io.{BufferedReader, InputStreamReader}
import java.net.*
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.security.{KeyPairGenerator, SecureRandom}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}
import javax.crypto.{Cipher, Mac}
import javax.net.ssl.*
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

/**
 * End to end proofs of the HTTP/3 (QUIC) defects found by the TLS stack review of 2026-12-04, still to fix: see
 * manual/_doc-research/tls-stack-review-2026-12.md, the numbers of the tests are the ones of the review.
 *
 * One otoroshi instance runs the experimental netty server with HTTP/3 (no client auth), and an http listener entity
 * with tls + http3 + clientAuth Need. The tests drive QUIC with a raw netty HTTP/3 client (full control over the
 * source address, the client certificate and the early data), with otoroshi's own `NettyHttp3Client` (#20), and with
 * hand-made QUIC Initial packets (#14).
 *
 * #13 (0-RTT) does not reproduce end to end: the tests of its section send a real 0-RTT request and show that netty
 * only hands the request streams of a connection to otoroshi once its handshake is complete (the server QuicChannel
 * starts reading on channelActive), so the tls protocol is known and a replayed first flight never reaches otoroshi.
 *
 * Every `toFix` test asserts the correct behaviour, so it is reported pending while the defect is there (with the
 * failure message as the proof), and fails once the defect is fixed, to have its marker removed. The other tests are
 * controls: they check that the harness works, so that a pending test cannot come from a broken harness.
 */
class TlsKnownDefectsHttp3Spec extends OtoroshiSpec with BeforeAndAfterAll with ToFix {

  // -------------------------------------------------------------------------------------------------
  // ports, domains
  // -------------------------------------------------------------------------------------------------

  /** a port free for tcp AND udp: the https listeners and their http3 twin share the number */
  private def freeTcpAndUdpPort: Int = {
    var found = -1
    while (found == -1) {
      val candidate = TargetService.freePort
      if (Try(new DatagramSocket(candidate)).map(_.close()).isSuccess) found = candidate
    }
    found
  }

  private val nettyHttpsPort: Int = freeTcpAndUdpPort
  private val http3Port: Int      = freeTcpAndUdpPort
  private val needPort: Int       = freeTcpAndUdpPort

  private val mtlsDomain     = "h3-tofix-mtls.oto.tools"   // plain route, served on the Need listener
  private val pluginDomain   = "h3-tofix-plugin.oto.tools" // route requiring a client certificate (plugin)
  private val ipDomain       = "h3-tofix-ip.oto.tools"     // route forwarding the client ip (X-Forwarded-For)
  private val earlyDomain    = "h3-tofix-early.oto.tools"  // route for the 0-RTT requests
  private val looseDomain    = "h3-tofix-loose.oto.tools"  // the name of the certificate the #20 calls get
  private val mismatchDomain = "h3-tofix-mismatch.example" // a name no certificate holds (defaultDomain fallback)

  // the paths the backend of the 0-RTT route received
  private val earlyPaths = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  private val caId     = "tofix-h3-ca"
  private val serverId = "tofix-h3-server"

  override def getTestConfiguration(configuration: Configuration): Configuration = {
    Configuration(
      ConfigFactory
        .parseString(s"""
           |otoroshi.next.state-sync-interval = 5
           |otoroshi.ssl.trust.strictBackendServerValidation = "strict"
           |otoroshi.next.experimental.netty-server.enabled = true
           |otoroshi.next.experimental.netty-server.http-port = -1
           |otoroshi.next.experimental.netty-server.https-port = $nettyHttpsPort
           |otoroshi.next.experimental.netty-server.native.enabled = false
           |otoroshi.next.experimental.netty-server.http3.enabled = true
           |otoroshi.next.experimental.netty-server.http3.port = $http3Port
           |otoroshi.next.experimental.netty-server.http3.exposedPort = $http3Port
           |otoroshi.admin-extensions.configurations.otoroshi_extensions_httplisteners.enabled = true
           |""".stripMargin)
        .resolve()
    ).withFallback(configuration)
  }

  // -------------------------------------------------------------------------------------------------
  // certificates (netty pkitesting): a CA trusted by otoroshi, a server certificate, a client certificate
  // -------------------------------------------------------------------------------------------------

  private def builder(): CertificateBuilder =
    new CertificateBuilder()
      .notBefore(Instant.now().minus(1, ChronoUnit.DAYS))
      .notAfter(Instant.now().plus(365, ChronoUnit.DAYS))

  private lazy val testCa: X509Bundle = builder()
    .subject("CN=ToFix H3 CA, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setIsCertificateAuthority(true)
    .setKeyUsage(true, KeyUsage.keyCertSign, KeyUsage.cRLSign)
    .buildSelfSigned()

  private lazy val serverBundle: X509Bundle = builder()
    .subject(s"CN=$looseDomain, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .addSanDnsName(looseDomain)
    .addSanDnsName(mtlsDomain)
    .addSanDnsName(pluginDomain)
    .addSanDnsName(ipDomain)
    .addSanDnsName(earlyDomain)
    .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyEncipherment)
    .addExtendedKeyUsageServerAuth()
    .buildIssuedBy(testCa)

  private lazy val clientBundle: X509Bundle = builder()
    .subject("CN=tofix-h3-client, O=Otoroshi Test")
    .algorithm(Algorithm.rsa2048)
    .setKeyUsage(true, KeyUsage.digitalSignature)
    .addExtendedKeyUsageClientAuth()
    .buildIssuedBy(testCa)

  private def subjectOf(certs: Seq[java.security.cert.Certificate]): String =
    certs.headOption.collect { case c: X509Certificate => c.getSubjectX500Principal.getName }.getOrElse("--")

  // -------------------------------------------------------------------------------------------------
  // raw netty HTTP/3 client: one udp endpoint per connection, so that the source address is chosen
  // -------------------------------------------------------------------------------------------------

  private lazy val clientGroup = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory())

  private case class H3Response(status: Int, headers: Map[String, String], body: String) {
    // compact, for the clues: the error pages of otoroshi are html, their message is in a header
    override def toString: String = {
      val error = headers.get("otoroshi-error-msg").map(m => s", otoroshi-error-msg: $m").getOrElse("")
      val shown = if (body.trim.startsWith("<")) "<html page>" else body.trim.take(200)
      s"H3Response($status$error, $shown)"
    }
  }

  private def quicClientContext(clientCert: Option[X509Bundle] = None, earlyData: Boolean = false): QuicSslContext = {
    val b = QuicSslContextBuilder
      .forClient()
      .trustManager(InsecureTrustManagerFactory.INSTANCE)
      .applicationProtocols(Http3.supportedApplicationProtocols()*)
      .earlyData(earlyData)
    clientCert.foreach(c => b.keyManager(c.toKeyManagerFactory(), null))
    b.build()
  }

  /** an udp channel bound to `local`, carrying a quic client codec whose engines send `sni` */
  private def udpEndpoint(local: InetSocketAddress, ssl: QuicSslContext, sni: String, port: Int): Channel = {
    val codec = Http3
      .newQuicClientCodecBuilder()
      .sslEngineProvider(new java.util.function.Function[QuicChannel, QuicSslEngine] {
        override def apply(q: QuicChannel): QuicSslEngine = ssl.newEngine(q.alloc(), sni, port)
      })
      .maxIdleTimeout(15000, TimeUnit.MILLISECONDS)
      .initialMaxData(10000000)
      .initialMaxStreamDataBidirectionalLocal(1000000)
      .initialMaxStreamDataBidirectionalRemote(1000000)
      .initialMaxStreamsBidirectional(100)
      .initialMaxStreamsUnidirectional(100)
      .initialMaxStreamDataUnidirectional(1000000)
      .build()
    new Bootstrap()
      .group(clientGroup)
      .channel(classOf[NioDatagramChannel])
      .handler(codec)
      .bind(local)
      .sync()
      .channel()
  }

  private def scalaFuture[A](f: io.netty.util.concurrent.Future[A]): Future[A] = {
    val p = Promise[A]()
    f.addListener(new GenericFutureListener[io.netty.util.concurrent.Future[A]] {
      override def operationComplete(fu: io.netty.util.concurrent.Future[A]): Unit =
        if (fu.isSuccess) p.trySuccess(fu.getNow) else p.tryFailure(fu.cause())
    })
    p.future
  }

  private def connectQuic(
      udp: Channel,
      remote: InetSocketAddress,
      extra: Option[ChannelInboundHandlerAdapter] = None
  ): Future[QuicChannel] = {
    val init = new ChannelInitializer[QuicChannel] {
      override def initChannel(ch: QuicChannel): Unit = {
        extra.foreach(h => ch.pipeline().addLast(h))
        ch.pipeline().addLast(new Http3ClientConnectionHandler())
      }
    }
    scalaFuture(QuicChannel.newBootstrap(udp).handler(init).remoteAddress(remote).connect())
  }

  /** a GET on a new request stream of `quic`, the response is complete when the stream input is closed */
  private def sendRequest(quic: QuicChannel, authority: String, path: String = "/api"): Future[H3Response] = {
    val result  = Promise[H3Response]()
    val handler = new Http3RequestStreamInboundHandler() {
      private var status                       = -1
      private var headers: Map[String, String] = Map.empty
      private val body                         = new StringBuilder()
      override def channelRead(ctx: ChannelHandlerContext, frame: Http3HeadersFrame): Unit = {
        if (status == -1) {
          status = Option(frame.headers().status()).map(_.toString.toInt).getOrElse(-1)
          headers = frame.headers().iterator().asScala.map(e => e.getKey.toString -> e.getValue.toString).toMap
        }
        ReferenceCountUtil.release(frame)
      }
      override def channelRead(ctx: ChannelHandlerContext, frame: Http3DataFrame): Unit = {
        body.append(frame.content().toString(StandardCharsets.UTF_8))
        ReferenceCountUtil.release(frame)
      }
      override def channelInputClosed(ctx: ChannelHandlerContext): Unit = {
        if (status == -1) result.tryFailure(new RuntimeException("the request stream was closed without any response"))
        else result.trySuccess(H3Response(status, headers, body.toString))
        ctx.close()
      }
      override def handleQuicException(ctx: ChannelHandlerContext, exception: QuicException): Unit = {
        result.tryFailure(exception)
      }
      override def handleHttp3Exception(ctx: ChannelHandlerContext, exception: Http3Exception): Unit = {
        result.tryFailure(exception)
      }
      override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit = {
        result.tryFailure(cause)
        ctx.close()
      }
      override def channelInactive(ctx: ChannelHandlerContext): Unit = {
        result.tryFailure(new RuntimeException(s"the request stream became inactive before the end of the response (status $status)"))
        super.channelInactive(ctx)
      }
    }
    scalaFuture(Http3.newRequestStream(quic, handler)).foreach { stream =>
      val frame = new DefaultHttp3HeadersFrame()
      // like NettyHttp3Client: without content-length, the server turns the request into a chunked one
      frame.headers().method("GET").path(path).authority(authority).scheme("https").add("content-length", "0")
      stream.writeAndFlush(frame).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT)
    }(using scala.concurrent.ExecutionContext.parasitic)
    result.future
  }

  /** one connection from `local` to `remote`, one request, everything closed after */
  private def oneShot(
      local: InetSocketAddress,
      remote: InetSocketAddress,
      sni: String,
      ssl: QuicSslContext = quicClientContext(),
      timeout: FiniteDuration = 15.seconds
  ): Try[H3Response] = {
    val udp = udpEndpoint(local, ssl, sni, remote.getPort)
    try {
      Try(Await.result(connectQuic(udp, remote), timeout)).flatMap { quic =>
        try Try(Await.result(sendRequest(quic, sni), timeout))
        finally Try(quic.close().sync())
      }
    } finally Try(udp.close().sync())
  }

  private def localhost4(port: Int = 0): InetSocketAddress = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
  private def localhost6(port: Int = 0): InetSocketAddress = new InetSocketAddress(InetAddress.getByName("::1"), port)

  /**
   * a second local ipv4 address an HTTP/3 request can come from: 127.0.0.2 (linux), else an address of an up
   * interface (macos only has 127.0.0.1 on its loopback), the first one an HTTP/3 request from itself to itself works
   */
  private lazy val secondIpv4: Option[InetAddress] = {
    def bindable(a: InetAddress): Boolean = Try(new DatagramSocket(new InetSocketAddress(a, 0))).map(_.close()).isSuccess
    def works(a: InetAddress): Boolean    =
      oneShot(new InetSocketAddress(a, 0), new InetSocketAddress(a, http3Port), ipDomain, timeout = 3.seconds)
        .map(_.status) == Success(200)
    val loopback2 = InetAddress.getByName("127.0.0.2")
    val others    = NetworkInterface.getNetworkInterfaces.asScala.toSeq
      .filter(i => Try(i.isUp && !i.isLoopback && !i.isPointToPoint).getOrElse(false))
      .flatMap(_.getInetAddresses.asScala.toSeq)
      .collect { case a: Inet4Address if !a.isLoopbackAddress && !a.isLinkLocalAddress => a }
    (loopback2 +: others).filter(bindable).find(works)
  }

  private lazy val ipv6Loopback: Boolean =
    Try(new DatagramSocket(localhost6())).map(_.close()).isSuccess

  // -------------------------------------------------------------------------------------------------
  // raw tcp tls probe (TLS 1.2: client auth Need is enforced during the handshake)
  // -------------------------------------------------------------------------------------------------

  private def tcpGet(port: Int, sni: String, clientCert: Option[X509Bundle]): Either[String, (Int, String)] = {
    val ctx    = SSLContext.getInstance("TLS")
    ctx.init(
      clientCert.map(_.toKeyManagerFactory().getKeyManagers).orNull,
      InsecureTrustManagerFactory.INSTANCE.getTrustManagers,
      new SecureRandom()
    )
    val socket = ctx.getSocketFactory.createSocket().asInstanceOf[SSLSocket]
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(10000)
      socket.setEnabledProtocols(Array("TLSv1.2"))
      val params = socket.getSSLParameters
      params.setServerNames(java.util.List.of[SNIServerName](new SNIHostName(sni)))
      socket.setSSLParameters(params)
      socket.startHandshake()
      val served = subjectOf(socket.getSession.getPeerCertificates.toSeq)
      val out    = socket.getOutputStream
      out.write(s"GET /api HTTP/1.1\r\nHost: $sni\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8))
      out.flush()
      val in     = new BufferedReader(new InputStreamReader(socket.getInputStream))
      Option(in.readLine()).flatMap(l => Try(l.split(" ")(1).toInt).toOption) match {
        case Some(status) => Right((status, served))
        case None         => Left(s"no http response (served certificate: $served)")
      }
    } catch {
      case e: Throwable => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
    } finally {
      Try(socket.close())
    }
  }

  /** the subject of the certificate served over QUIC for `sni` */
  private def quicServed(port: Int, sni: String): Try[String] = {
    val udp = udpEndpoint(localhost4(), quicClientContext(), sni, port)
    try {
      Try(Await.result(connectQuic(udp, localhost4(port)), 10.seconds)).map { quic =>
        try subjectOf(quic.sslEngine().getSession.getPeerCertificates.toSeq)
        finally Try(quic.close().sync())
      }
    } finally Try(udp.close().sync())
  }

  // -------------------------------------------------------------------------------------------------
  // hand-made QUIC v1 Initial packets (RFC 9000 / RFC 9001), to send a chosen address validation token
  // -------------------------------------------------------------------------------------------------

  private object QuicInitial {

    private val random = new SecureRandom()

    def randomBytes(n: Int): Array[Byte] = {
      val b = new Array[Byte](n)
      random.nextBytes(b)
      b
    }

    def hex(s: String): Array[Byte] = s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
    def toHex(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString

    private val salt = hex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

    private def hmac(key: Array[Byte], data: Array[Byte]): Array[Byte] = {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(new SecretKeySpec(key, "HmacSHA256"))
      mac.doFinal(data)
    }

    // HKDF-Expand-Label of TLS 1.3, for an output of 32 bytes at most (one HMAC block)
    private def expandLabel(secret: Array[Byte], label: String, length: Int): Array[Byte] = {
      val full = ("tls13 " + label).getBytes(StandardCharsets.US_ASCII)
      val info = u16(length) ++ Array(full.length.toByte) ++ full ++ Array(0.toByte)
      hmac(secret, info ++ Array(1.toByte)).take(length)
    }

    case class Keys(secret: Array[Byte], key: Array[Byte], iv: Array[Byte], hp: Array[Byte])

    def clientKeys(dcid: Array[Byte]): Keys = {
      val client = expandLabel(hmac(salt, dcid), "client in", 32)
      Keys(client, expandLabel(client, "quic key", 16), expandLabel(client, "quic iv", 12), expandLabel(client, "quic hp", 16))
    }

    def u8(n: Int): Array[Byte]  = Array(n.toByte)
    def u16(n: Int): Array[Byte] = Array((n >> 8).toByte, n.toByte)
    def u24(n: Int): Array[Byte] = Array((n >> 16).toByte, (n >> 8).toByte, n.toByte)

    def varint(v: Long): Array[Byte] =
      if (v < 64L) Array(v.toByte)
      else if (v < 16384L) Array((0x40 | (v >> 8)).toByte, v.toByte)
      else Array((0x80 | (v >> 24)).toByte, (v >> 16).toByte, (v >> 8).toByte, v.toByte)

    private def readVarint(b: Array[Byte], off: Int): (Long, Int) = {
      val first = b(off) & 0xff
      val len   = 1 << (first >> 6)
      var v     = (first & 0x3f).toLong
      (1 until len).foreach(i => v = (v << 8) | (b(off + i) & 0xff))
      (v, len)
    }

    private def ext(tpe: Int, data: Array[Byte]): Array[Byte] = u16(tpe) ++ u16(data.length) ++ data

    /** a TLS 1.3 ClientHello for QUIC: x25519, ALPN h3, the transport parameters with initial_source_connection_id */
    def clientHello(sni: String, scid: Array[Byte]): Array[Byte] = {
      val kpg       = KeyPairGenerator.getInstance("X25519")
      val pub       = kpg.generateKeyPair().getPublic.getEncoded.takeRight(32)
      val name      = sni.getBytes(StandardCharsets.US_ASCII)
      val transport =
        varint(0x0f) ++ varint(scid.length) ++ scid ++               // initial_source_connection_id
        varint(0x04) ++ varint(4) ++ varint(1048576) ++              // initial_max_data
        varint(0x01) ++ varint(4) ++ varint(30000)                   // max_idle_timeout
      val extensions =
        ext(0x0000, u16(name.length + 3) ++ u8(0) ++ u16(name.length) ++ name) ++                  // server_name
        ext(0x000a, u16(2) ++ u16(0x001d)) ++                                                     // supported_groups
        ext(0x000d, u16(12) ++ u16(0x0804) ++ u16(0x0403) ++ u16(0x0805) ++ u16(0x0503) ++ u16(0x0401) ++ u16(0x0807)) ++
        ext(0x0033, u16(36) ++ u16(0x001d) ++ u16(32) ++ pub) ++                                  // key_share
        ext(0x002b, u8(2) ++ u16(0x0304)) ++                                                      // supported_versions
        ext(0x0010, u16(3) ++ u8(2) ++ "h3".getBytes(StandardCharsets.US_ASCII)) ++               // alpn
        ext(0x0039, transport)                                                                    // quic transport parameters
      val body       =
        u16(0x0303) ++ randomBytes(32) ++ u8(0) ++ u16(2) ++ u16(0x1301) ++ u8(1) ++ u8(0) ++ u16(extensions.length) ++ extensions
      u8(1) ++ u24(body.length) ++ body
    }

    /** a protected Initial packet (packet number 0), padded to 1200 bytes, carrying the ClientHello in a CRYPTO frame */
    def packet(dcid: Array[Byte], scid: Array[Byte], token: Array[Byte], hello: Array[Byte]): Array[Byte] = {
      val keys       = clientKeys(dcid)
      val pnLen      = 4
      val frames     = u8(0x06) ++ varint(0) ++ varint(hello.length) ++ hello
      val headStart  =
        u8(0xc0 | (pnLen - 1)) ++ Array[Byte](0, 0, 0, 1) ++ u8(dcid.length) ++ dcid ++ u8(scid.length) ++ scid ++
        varint(token.length) ++ token
      val overhead   = headStart.length + 2 + pnLen + 16
      val payloadLen = math.max(frames.length, 1200 - overhead)
      val payload    = frames ++ new Array[Byte](payloadLen - frames.length) // PADDING frames
      val length     = pnLen + payloadLen + 16
      val header     = headStart ++ Array((0x40 | (length >> 8)).toByte, length.toByte) ++ new Array[Byte](pnLen)
      val aead       = Cipher.getInstance("AES/GCM/NoPadding")
      aead.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keys.key, "AES"), new GCMParameterSpec(128, keys.iv))
      aead.updateAAD(header)
      val packet     = header ++ aead.doFinal(payload)
      val pnOffset   = header.length - pnLen
      val ecb        = Cipher.getInstance("AES/ECB/NoPadding")
      ecb.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keys.hp, "AES"))
      val mask       = ecb.doFinal(packet.slice(pnOffset + 4, pnOffset + 4 + 16))
      packet(0) = (packet(0) ^ (mask(0) & 0x0f)).toByte
      (0 until pnLen).foreach(i => packet(pnOffset + i) = (packet(pnOffset + i) ^ mask(1 + i)).toByte)
      packet
    }

    /** the packets of a datagram: type, and for a Retry its source cid and token (only header fields, never decrypted) */
    case class ServerPacket(tpe: String, scid: Array[Byte] = Array.empty, token: Array[Byte] = Array.empty)

    def parse(datagram: Array[Byte]): Seq[ServerPacket] = {
      var off    = 0
      var result = Seq.empty[ServerPacket]
      while (off < datagram.length) {
        val first = datagram(off) & 0xff
        if ((first & 0x80) == 0) {
          // a short header packet (1-RTT) has the fixed bit, the rest is the padding of the datagram
          if ((first & 0x40) != 0) result = result :+ ServerPacket("1-rtt")
          off = datagram.length
        } else {
          val version = ((datagram(off + 1) & 0xff) << 24) | ((datagram(off + 2) & 0xff) << 16) |
            ((datagram(off + 3) & 0xff) << 8) | (datagram(off + 4) & 0xff)
          var p       = off + 5
          val dcidLen = datagram(p) & 0xff
          p += 1 + dcidLen
          val scidLen = datagram(p) & 0xff
          val scid    = datagram.slice(p + 1, p + 1 + scidLen)
          p += 1 + scidLen
          if (version == 0) {
            result = result :+ ServerPacket("version-negotiation")
            off = datagram.length
          } else {
            (first & 0x30) >> 4 match {
              case 3 =>
                result = result :+ ServerPacket("retry", scid, datagram.slice(p, datagram.length - 16))
                off = datagram.length
              case tpe =>
                if (tpe == 0) {
                  val (tokenLen, l) = readVarint(datagram, p)
                  p += l + tokenLen.toInt
                }
                val (length, l) = readVarint(datagram, p)
                result = result :+ ServerPacket(tpe match {
                  case 0 => "initial"
                  case 1 => "0-rtt"
                  case _ => "handshake"
                })
                off = p + l + length.toInt
            }
          }
        }
      }
      result
    }

    /** sends one Initial from a fresh socket bound to 127.0.0.1, returns the packets of the datagrams received */
    def exchange(port: Int, dcid: Array[Byte], scid: Array[Byte], token: Array[Byte], sni: String): Seq[ServerPacket] = {
      val socket = new DatagramSocket(localhost4())
      try {
        val bytes = packet(dcid, scid, token, clientHello(sni, scid))
        socket.send(new DatagramPacket(bytes, bytes.length, localhost4(port)))
        receive(socket)
      } finally socket.close()
    }

    /** same, but on a given socket (the Retry flow needs the same source address and port) */
    def exchangeOn(socket: DatagramSocket, port: Int, dcid: Array[Byte], scid: Array[Byte], token: Array[Byte], sni: String): Seq[ServerPacket] = {
      val bytes = packet(dcid, scid, token, clientHello(sni, scid))
      socket.send(new DatagramPacket(bytes, bytes.length, localhost4(port)))
      receive(socket)
    }

    private def receive(socket: DatagramSocket): Seq[ServerPacket] = {
      var packets = Seq.empty[ServerPacket]
      socket.setSoTimeout(3000)
      var waiting = true
      while (waiting) {
        val buffer = new Array[Byte](65535)
        val dp     = new DatagramPacket(buffer, buffer.length)
        Try(socket.receive(dp)) match {
          case Success(_) =>
            packets = packets ++ parse(buffer.take(dp.getLength))
            socket.setSoTimeout(500) // the rest of the flight comes right after
          case Failure(_) => waiting = false
        }
      }
      packets
    }
  }

  /**
   * An udp relay to the HTTP/3 listener that only lets through the client datagrams made of Initial and 0-RTT packets:
   * the client never completes its handshake (its Finished is in a Handshake packet). It is what an attacker replaying
   * the first flight of a 0-RTT client gets.
   */
  private final class FirstFlightRelay(serverPort: Int) {
    private val front                         = new DatagramSocket(localhost4())
    private val back                          = new DatagramSocket(localhost4())
    @volatile private var client: SocketAddress = scala.compiletime.uninitialized
    @volatile var forwarded: Seq[String]      = Seq.empty
    @volatile var dropped: Seq[String]        = Seq.empty
    val port: Int                             = front.getLocalPort

    private def loop(body: => Unit): Thread = {
      val t = new Thread(() => while (!front.isClosed && !back.isClosed) Try(body))
      t.setDaemon(true)
      t.start()
      t
    }
    loop {
      val buffer = new Array[Byte](65535)
      val dp     = new DatagramPacket(buffer, buffer.length)
      front.receive(dp)
      client = dp.getSocketAddress
      val data   = buffer.take(dp.getLength)
      val types  = QuicInitial.parse(data).map(_.tpe)
      if (types.forall(t => t == "initial" || t == "0-rtt")) {
        forwarded = forwarded :+ types.mkString("+")
        back.send(new DatagramPacket(data, data.length, localhost4(serverPort)))
      } else dropped = dropped :+ types.mkString("+")
    }
    loop {
      val buffer = new Array[Byte](65535)
      val dp     = new DatagramPacket(buffer, buffer.length)
      back.receive(dp)
      if (client != null) front.send(new DatagramPacket(buffer, dp.getLength, client))
    }
    def close(): Unit = {
      Try(front.close())
      Try(back.close())
    }
  }

  // -------------------------------------------------------------------------------------------------
  // setup
  // -------------------------------------------------------------------------------------------------

  private def awaitCond(timeout: FiniteDuration)(cond: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + timeout.toMillis
    while (!cond && System.currentTimeMillis() < deadline) await(500.millis)
    if (!cond) throw new RuntimeException("condition not met within timeout")
  }

  override def beforeAll(): Unit = {
    startOtoroshi()
    getOtoroshiRoutes().futureValue // warm up
    val ca     = Cert(caId, testCa.getCertificatePEM, testCa.getPrivateKeyPEM).copy(id = caId, name = caId, ca = true)
    val server = Cert(serverId, serverBundle.getCertificatePEM + testCa.getCertificatePEM, serverBundle.getPrivateKeyPEM)
      .copy(id = serverId, name = serverId)
    Seq(ca, server).foreach { cert =>
      val (body, status) = createOtoroshiCertificate(cert).futureValue
      if (status != 200 && status != 201) throw new RuntimeException(s"cannot create certificate ${cert.id}: $status $body")
    }
    // the listener entity (a static listener of the configuration would start before env.tlsNamedGroups is set)
    val (listenerBody, listenerStatus) = otoroshiApiCall(
      "POST",
      "/apis/http-listeners.proxy.otoroshi.io/v1/http-listeners",
      Some(
        Json.obj(
          "id"          -> "http-listener_tofix-h3-need",
          "name"        -> "tofix-h3-need",
          "description" -> "tls + http3 + clientAuth Need",
          "tags"        -> Json.arr(),
          "metadata"    -> Json.obj(),
          "config"      -> Json.obj(
            "enabled"     -> true,
            "tls"         -> true,
            "http1"       -> true,
            "http2"       -> false,
            "http3"       -> true,
            "port"        -> needPort,
            "exposedPort" -> needPort,
            "clientAuth"  -> "Need"
          )
        )
      )
    ).futureValue
    if (listenerStatus != 200 && listenerStatus != 201)
      throw new RuntimeException(s"cannot create the listener: $listenerStatus $listenerBody")
    val env    = otoroshiComponents.env
    awaitCond(60.seconds) {
      DynamicSSLEngineProvider.certificates.contains(caId) && DynamicSSLEngineProvider.certificates.contains(serverId) &&
      env.proxyState.allCertificates().exists(_.id == serverId)
    }
    createLocalRoute(rawDomain = Some(mtlsDomain), result = _ => Json.obj("route" -> "mtls")).futureValue
    createLocalRoute(
      rawDomain = Some(pluginDomain),
      result = _ => Json.obj("route" -> "plugin"),
      plugins = Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[NgHasClientCertValidator]))
    ).futureValue
    createLocalRoute(
      rawDomain = Some(ipDomain),
      result = r => Json.obj("xff" -> r.headers.find(_.is("x-forwarded-for")).map(_.value()).getOrElse("--")),
      plugins = Seq(NgPluginInstance(plugin = NgPluginHelper.pluginId[XForwardedHeaders]))
    ).futureValue
    createLocalRoute(
      rawDomain = Some(earlyDomain),
      result = r => {
        earlyPaths.add(r.uri.path.toString)
        Json.obj("route" -> "early")
      }
    ).futureValue
    createLocalRoute(rawDomain = Some(mismatchDomain), result = _ => Json.obj("route" -> "mismatch")).futureValue
    createLocalRoute(rawDomain = Some(looseDomain), result = _ => Json.obj("route" -> "loose")).futureValue
    // the http3 listeners pick the certificate from the proxy state, the tcp ones from the ssl provider
    awaitCond(60.seconds) {
      quicServed(http3Port, ipDomain).toOption.exists(_.contains(looseDomain)) &&
      quicServed(needPort, mtlsDomain).toOption.exists(_.contains(looseDomain)) &&
      tcpGet(needPort, mtlsDomain, Some(clientBundle)).toOption.exists(_._1 == 200)
    }
  }

  override def afterAll(): Unit = {
    Try(clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync())
    stopAll()
  }

  // -------------------------------------------------------------------------------------------------
  // tests
  // -------------------------------------------------------------------------------------------------

  "the HTTP/3 listener" should {

    "(control) serve a route over quic to the raw client, with the test certificate" in {
      quicServed(http3Port, ipDomain).get must include(looseDomain)
      val resp = oneShot(localhost4(), localhost4(http3Port), ipDomain)
      withClue(s"$resp ") {
        resp.map(_.status) mustBe Success(200)
        resp.get.body must include("\"xff\":\"127.0.0.1\"")
      }
    }
  }

  "a listener with clientAuth Need and http3" should {

    "(control) refuse a tcp client without certificate, serve one with a trusted certificate" in {
      val without = tcpGet(needPort, mtlsDomain, None)
      withClue(s"without certificate: $without ") {
        without.isLeft mustBe true
      }
      val withCert = tcpGet(needPort, pluginDomain, Some(clientBundle))
      withClue(s"with a trusted certificate, route requiring one: $withCert ") {
        withCert.map(_._1) mustBe Right(200)
      }
    }

    "(control) serve an HTTP/3 client presenting a trusted certificate on a route without requirement" in {
      val resp = oneShot(localhost4(), localhost4(needPort), mtlsDomain, quicClientContext(Some(clientBundle)))
      withClue(s"$resp ") {
        resp.map(_.status) mustBe Success(200)
      }
    }

    "[to fix #3] refuse an HTTP/3 client without certificate, like over tcp" taggedAs ToFixTag in toFix(
      "tls-stack-review #3"
    ) {
      val resp = oneShot(localhost4(), localhost4(needPort), mtlsDomain)
      withClue(s"HTTP/3 request without client certificate on a clientAuth=Need listener: $resp ") {
        resp.isFailure mustBe true
      }
    }

    "[to fix #3] receive the client certificate presented over HTTP/3" taggedAs ToFixTag in toFix(
      "tls-stack-review #3"
    ) {
      // the same certificate and route as the tcp control, which answers 200
      val resp = oneShot(localhost4(), localhost4(needPort), pluginDomain, quicClientContext(Some(clientBundle)))
      withClue(s"HTTP/3 request with a trusted client certificate, route requiring one: $resp ") {
        resp.map(_.status) mustBe Success(200)
      }
    }
  }

  "the client ip of an HTTP/3 request" should {

    "[to fix #4] be the address of its own connection, not the one of the last connection" taggedAs ToFixTag in toFix(
      "tls-stack-review #4"
    ) {
      val other  = secondIpv4.orElse(if (ipv6Loopback) Some(InetAddress.getByName("::1")) else None)
      assume(other.isDefined, "no second local address to connect from")
      val udpA   = udpEndpoint(localhost4(), quicClientContext(), ipDomain, http3Port)
      val udpB   = udpEndpoint(new InetSocketAddress(other.get, 0), quicClientContext(), ipDomain, http3Port)
      try {
        val quicA  = Try(Await.result(connectQuic(udpA, localhost4(http3Port)), 15.seconds)) match {
          case Success(q) => q
          case Failure(e) => throw new IllegalStateException(s"connection A from 127.0.0.1 failed: $e", e)
        }
        val before = Try(Await.result(sendRequest(quicA, ipDomain), 15.seconds))
        // precondition: the first request of connection A, the last connection opened, sees its own address
        if (!before.toOption.exists(r => r.status == 200 && r.body.contains("\"xff\":\"127.0.0.1\"")))
          throw new IllegalStateException(s"connection A (127.0.0.1), before B: $before")
        val quicB  =
          Try(Await.result(connectQuic(udpB, new InetSocketAddress(other.get, http3Port)), 15.seconds)) match {
            case Success(q) => q
            case Failure(e) =>
              throw new IllegalStateException(s"connection B from ${other.get.getHostAddress} failed: $e", e)
          }
        val after  = Try(Await.result(sendRequest(quicA, ipDomain), 15.seconds))
        Try(quicA.close().sync())
        Try(quicB.close().sync())
        withClue(
          s"connection A (127.0.0.1), after connection B (${other.get.getHostAddress}) was opened, nothing sent on B: $after "
        ) {
          after.map(_.status) mustBe Success(200)
          after.get.body must include("\"xff\":\"127.0.0.1\"")
        }
      } finally {
        Try(udpA.close().sync())
        Try(udpB.close().sync())
      }
    }

    "[to fix #4] be read for an IPv6 client" taggedAs ToFixTag in toFix("tls-stack-review #4") {
      assume(ipv6Loopback, "no ipv6 loopback")
      val resp = oneShot(localhost6(), localhost6(http3Port), ipDomain)
      withClue(s"HTTP/3 request from [::1]: $resp ") {
        resp.map(_.status) mustBe Success(200)
        resp.get.body must include("\"xff\":\"0:0:0:0:0:0:0:1\"")
      }
    }
  }

  "an HTTP/3 0-RTT request (review #13 does not reproduce)" should {

    /**
     * Writes the request as soon as the resumed session allows early data. The write is scheduled after the event:
     * written from the event itself, netty sends it with the second flight (1-RTT), not in a 0-RTT packet.
     */
    final class EarlyRequest(authority: String, path: String) extends ChannelInboundHandlerAdapter {
      val earlyDataReady      = new AtomicBoolean(false)
      val sentBeforeHandshake = new AtomicBoolean(false)
      val response            = Promise[H3Response]()
      override def userEventTriggered(ctx: ChannelHandlerContext, evt: Any): Unit = {
        if (evt.isInstanceOf[SslEarlyDataReadyEvent] && earlyDataReady.compareAndSet(false, true)) {
          val quic = ctx.channel().asInstanceOf[QuicChannel]
          quic
            .eventLoop()
            .execute(() => {
              sentBeforeHandshake.set(!quic.isActive)
              response.completeWith(sendRequest(quic, authority, path))
            })
        }
        ctx.fireUserEventTriggered(evt)
      }
    }

    /** a client context holding the session ticket of a first full handshake, a ticket that allows early data */
    def primed(): QuicSslContext = {
      val ssl   = quicClientContext(earlyData = true)
      val first = oneShot(localhost4(), localhost4(http3Port), earlyDomain, ssl)
      if (first.map(_.status) != Success(200)) throw new IllegalStateException(s"the first (full) handshake failed: $first")
      ssl
    }

    /** a resumed connection to `via`, the request written in early data */
    def early(ssl: QuicSslContext, via: InetSocketAddress, path: String): (EarlyRequest, Try[H3Response]) = {
      // the engine is created for the http3 port whatever `via` is: the session cache is keyed by sni and port
      val udp     = udpEndpoint(localhost4(), ssl, earlyDomain, http3Port)
      val handler = new EarlyRequest(earlyDomain, path)
      try {
        val quic = Try(Await.result(connectQuic(udp, via, Some(handler)), 15.seconds))
        val resp = Try(Await.result(handler.response.future, 8.seconds))
        quic.foreach(q => Try(q.close().sync()))
        (handler, resp)
      } finally Try(udp.close().sync())
    }

    "(control) succeed on a resumed connection when sent after the handshake" in {
      val resp = oneShot(localhost4(), localhost4(http3Port), earlyDomain, primed())
      withClue(s"resumed connection, request after the handshake: $resp ") {
        resp.map(_.status) mustBe Success(200)
      }
    }

    "be answered: netty hands it to otoroshi once the handshake is complete, the tls protocol is then known" in {
      val path            = s"/api/early-${IdGenerator.uuid}"
      val (handler, resp) = early(primed(), localhost4(http3Port), path)
      withClue(
        s"early data offered by the session = ${handler.earlyDataReady.get}, request written before the end of the handshake = ${handler.sentBeforeHandshake.get}, response: $resp "
      ) {
        handler.earlyDataReady.get mustBe true
        handler.sentBeforeHandshake.get mustBe true
        resp.map(_.status) mustBe Success(200)
        earlyPaths.asScala.count(_ == path) mustBe 1
      }
    }

    "never reach otoroshi when the handshake does not complete, like a replayed first flight" in {
      val relay = new FirstFlightRelay(http3Port)
      val path  = s"/api/replay-${IdGenerator.uuid}"
      try {
        val (handler, resp) = early(primed(), localhost4(relay.port), path)
        await(3.seconds)
        withClue(
          s"early data offered = ${handler.earlyDataReady.get}, relayed client datagrams: ${relay.forwarded}, dropped: ${relay.dropped}, response: $resp, paths received by the backend: ${earlyPaths.asScala.toSeq} "
        ) {
          handler.earlyDataReady.get mustBe true
          relay.forwarded.exists(_.contains("0-rtt")) mustBe true
          relay.dropped.exists(_.contains("handshake")) mustBe true
          earlyPaths.asScala.toSeq must not contain path
        }
      } finally relay.close()
    }
  }

  "the QUIC address validation" should {

    val sni = earlyDomain

    "(control) the Initial packet protection of the test matches the RFC 9001 test vectors" in {
      val keys = QuicInitial.clientKeys(QuicInitial.hex("8394c8f03e515708"))
      QuicInitial.toHex(keys.secret) mustBe "c00cf151ca5be075ed0ebfb5c80323c42d6b7db67881289af4008f1f6c357aea"
      QuicInitial.toHex(keys.key) mustBe "1f369613dd76d5467730efcbe3b1a22d"
      QuicInitial.toHex(keys.iv) mustBe "fa044b2f42a3fd3b46fb255c"
      QuicInitial.toHex(keys.hp) mustBe "9f50449e04a0e810283a1e9933adedd2"
    }

    "(control) answer a hand-made Initial with a handshake, after a Retry when it sends one" in {
      val socket = new DatagramSocket(localhost4())
      try {
        val scid    = QuicInitial.randomBytes(8)
        val first   = QuicInitial.exchangeOn(socket, http3Port, QuicInitial.randomBytes(20), scid, Array.empty, sni)
        val packets = first.find(_.tpe == "retry") match {
          case None        => first
          case Some(retry) => QuicInitial.exchangeOn(socket, http3Port, retry.scid, scid, retry.token, sni)
        }
        withClue(s"first answer: ${first.map(_.tpe)}, final answer: ${packets.map(_.tpe)} ") {
          packets.map(_.tpe) must contain("handshake")
        }
      } finally socket.close()
    }

    "(control) drop an Initial whose token names another address" in {
      val token   = "netty".getBytes(StandardCharsets.US_ASCII) ++ InetAddress.getByName("10.1.2.3").getAddress ++
        QuicInitial.randomBytes(20)
      val packets = QuicInitial.exchange(http3Port, QuicInitial.randomBytes(20), QuicInitial.randomBytes(8), token, sni)
      withClue(s"answer: ${packets.map(_.tpe)} ") {
        packets.map(_.tpe) must not contain "handshake"
      }
    }

    "[to fix #14] not accept as address validation a token it never issued" taggedAs ToFixTag in toFix(
      "tls-stack-review #14"
    ) {
      // what InsecureQuicTokenHandler checks: "netty", then the client address, then any original connection id.
      // Anyone can build it for any address, without ever receiving a Retry
      val token   = "netty".getBytes(StandardCharsets.US_ASCII) ++ InetAddress.getByName("127.0.0.1").getAddress ++
        QuicInitial.randomBytes(20)
      val packets = QuicInitial.exchange(http3Port, QuicInitial.randomBytes(20), QuicInitial.randomBytes(8), token, sni)
      withClue(
        s"Initial from 127.0.0.1 carrying the self-made token '${QuicInitial.toHex(token)}' (\"netty\" + 127.0.0.1 + 20 random bytes), answer: ${packets.map(_.tpe)} "
      ) {
        packets.map(_.tpe) must not contain "handshake"
      }
    }
  }

  "the HTTP/3 client" should {

    // the listeners serve the certificate of the default domain for a name no certificate holds: the calls below get
    // a certificate signed by the trusted CA, issued for another name. Set once, by the first test that needs it
    lazy val defaultDomainServed: Try[String] = {
      val gc = getOtoroshiConfig().futureValue
      updateOtoroshiConfig(gc.copy(tlsSettings = gc.tlsSettings.copy(defaultDomain = Some(looseDomain)))).futureValue
      awaitCond(30.seconds)(quicServed(http3Port, mismatchDomain).toOption.exists(_.contains(looseDomain)))
      quicServed(http3Port, mismatchDomain)
    }

    /** a call through a new client (its codecs and channels are cached per host, port and tls settings) */
    def call(host: String, tls: MtlsConfig): Try[(Int, String)] = {
      val client = new NettyHttp3Client(otoroshiComponents.env)
      try {
        Try(
          Await.result(
            client
              .url(s"https://$host:$http3Port/api")
              .withTarget(Target(host = s"$host:$http3Port", ipAddress = Some("127.0.0.1")))
              .withTlsConfig(tls)
              .withRequestTimeout(15.seconds)
              .get(),
            20.seconds
          )
        ).map(r => (r.status, r.body))
      } finally Try(client.close())
    }

    "(control) the HTTP/3 listener serves the default domain certificate for an unknown name" in {
      defaultDomainServed.get must include(looseDomain)
    }

    "(control) trust the CA of a target and check the name: matching name ok, other name refused when not loose" in {
      defaultDomainServed
      val trusted  = MtlsConfig(mtls = true, trustedCerts = Seq(caId))
      val matching = call(looseDomain, trusted)
      withClue(s"name of the certificate: $matching ") {
        matching.map(_._1) mustBe Success(200)
      }
      val other    = call(mismatchDomain, trusted)
      withClue(s"other name, loose = false: $other ") {
        other.isFailure mustBe true
      }
    }

    "[to fix #20] skip the hostname verification when the target tls config is loose" taggedAs ToFixTag in toFix(
      "tls-stack-review #20"
    ) {
      defaultDomainServed
      val resp = call(mismatchDomain, MtlsConfig(mtls = true, trustedCerts = Seq(caId), loose = true))
      withClue(s"certificate for $looseDomain signed by the trusted CA, called as $mismatchDomain with loose = true: $resp ") {
        resp.map(_._1) mustBe Success(200)
      }
    }
  }
}
