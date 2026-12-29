package functional

import com.typesafe.config.ConfigFactory
import io.netty.buffer.{ByteBuf, Unpooled}
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.channel.{ChannelHandlerContext, ChannelInboundHandlerAdapter}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source, Tcp}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.ByteString
import org.scalatest.{BeforeAndAfterAll, OptionValues}
import otoroshi.netty.ProxyProtocolHandler
import otoroshi.utils.{ProxyProtocolConfig, ProxyProtocolConnections, ProxyProtocolDecision, ProxyProtocolHeader}
import play.api.Configuration

import java.io.InputStream
import java.net.{InetAddress, InetSocketAddress, Socket, SocketAddress}
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** The headers a load balancer writes at the start of its connections. */
object ProxyProtocolHeaders {

  private val signature = ByteString(0x0d, 0x0a, 0x0d, 0x0a, 0x00, 0x0d, 0x0a, 0x51, 0x55, 0x49, 0x54, 0x0a)

  private def short(value: Int): ByteString = ByteString((value >> 8) & 0xff, value & 0xff)

  def v1(line: String): ByteString = ByteString(s"$line\r\n")

  def v1(source: String, port: Int): ByteString = {
    val family = if (source.contains(":")) "TCP6" else "TCP4"
    val local  = if (source.contains(":")) "::1" else "127.0.0.1"
    v1(s"PROXY $family $source $local $port 443")
  }

  /** @param command the version and the command, 0x21 is the version 2 and PROXY, 0x20 the version 2 and LOCAL */
  def v2(command: Int, family: Int, payload: ByteString): ByteString =
    signature ++ ByteString(command, family) ++ short(payload.size) ++ payload

  def v2(source: String, port: Int, tlvs: ByteString = ByteString.empty): ByteString = {
    val address = InetAddress.getByName(source).getAddress
    val local   = if (address.length == 4) "127.0.0.1" else "::1"
    val family  = if (address.length == 4) 0x11 else 0x21
    v2(
      0x21,
      family,
      ByteString(address) ++ ByteString(InetAddress.getByName(local).getAddress) ++ short(port) ++ short(443) ++ tlvs
    )
  }

  /** what `send-proxy-v2-ssl` and the aws balancers add after the addresses: a type, a length, a value */
  def tlv(kind: Int, value: ByteString): ByteString = ByteString(kind) ++ short(value.size) ++ value
}

/**
 * The PROXY protocol without otoroshi around it: the header, the settings, the flow of the pekko servers over real
 * sockets, and the handler of the netty one. See [[ProxyProtocolServersSpec]] for the ports of otoroshi.
 *
 * Run it alone with:
 *   sbt 'testOnly functional.ProxyProtocolSpec'
 */
class ProxyProtocolSpec
    extends org.scalatest.wordspec.AnyWordSpec
    with org.scalatest.matchers.must.Matchers
    with OptionValues
    with BeforeAndAfterAll {

  import ProxyProtocolHeader.*
  import ProxyProtocolHeaders.*

  private given system: ActorSystem = ActorSystem("proxy-protocol-spec")
  private given mat: Materializer   = SystemMaterializer(system).materializer

  override def afterAll(): Unit = Await.result(system.terminate(), 10.seconds)

  private def read(bytes: ByteString): ProxyProtocolHeader = ProxyProtocolHeader.read(bytes.size)(bytes.apply)

  private def address(host: String, port: Int) = new InetSocketAddress(InetAddress.getByName(host), port)

  private val request = ByteString("GET / HTTP/1.1\r\n\r\n")

  "The PROXY protocol header" should {

    "give the address of the caller in version 1" in {
      val ipv4 = v1("PROXY TCP4 192.0.2.1 198.51.100.1 56324 443")
      read(ipv4 ++ request) mustBe Complete(ipv4.size, Some(address("192.0.2.1", 56324)))
      val ipv6 = v1("PROXY TCP6 2001:db8::1 2001:db8::2 56324 443")
      read(ipv6 ++ request) mustBe Complete(ipv6.size, Some(address("2001:db8::1", 56324)))
    }

    "give the address of the caller in version 2" in {
      val ipv4 = v2("192.0.2.1", 56324)
      read(ipv4 ++ request) mustBe Complete(28, Some(address("192.0.2.1", 56324)))
      val ipv6 = v2("2001:db8::1", 56324)
      read(ipv6 ++ request) mustBe Complete(52, Some(address("2001:db8::1", 56324)))
    }

    "skip the optional fields of the version 2" in {
      val fields = tlv(0x02, ByteString("api.oto.tools")) ++ tlv(0xea, ByteString.fromArray(new Array[Byte](300)))
      val header = v2("192.0.2.1", 56324, fields)
      read(header ++ request) mustBe Complete(header.size, Some(address("192.0.2.1", 56324)))
    }

    "keep the address of the connection when the balancer speaks for itself, or for a caller without address" in {
      val unknown     = v1("PROXY UNKNOWN")
      read(unknown ++ request) mustBe Complete(unknown.size, None)
      val unknownLong = v1("PROXY UNKNOWN ffff:f...f:ffff ffff:f...f:ffff 65535 65535")
      read(unknownLong ++ request) mustBe Complete(unknownLong.size, None)
      // LOCAL, whose addresses have to be ignored
      read(v2(0x20, 0x00, ByteString.empty) ++ request) mustBe Complete(16, None)
      read(v2(0x20, 0x11, ByteString.fromArray(new Array[Byte](12))) ++ request) mustBe Complete(28, None)
      // unspecified, udp over ipv4, a unix socket
      read(v2(0x21, 0x00, ByteString.empty) ++ request) mustBe Complete(16, None)
      read(v2(0x21, 0x12, ByteString.fromArray(new Array[Byte](12))) ++ request) mustBe Complete(28, None)
      read(v2(0x21, 0x31, ByteString.fromArray(new Array[Byte](216))) ++ request) mustBe Complete(232, None)
    }

    "wait for its end, wherever the bytes received so far stop" in {
      Seq(
        v1("PROXY TCP4 192.0.2.1 198.51.100.1 56324 443"),
        v1("PROXY UNKNOWN"),
        v2("192.0.2.1", 56324),
        v2("2001:db8::1", 56324, tlv(0x04, ByteString("padding"))),
        v2(0x20, 0x00, ByteString.empty)
      ).foreach { header =>
        (0 until header.size).foreach(size => read(header.take(size)) mustBe Incomplete)
        read(header) mustBe a[Complete]
      }
    }

    "be missing from anything else" in {
      Seq(
        "GET / HTTP/1.1\r\n",
        "POST / HTTP/1.1\r\n",
        "PUT / HTTP/1.1\r\n",
        "PROPFIND / HTTP/1.1\r\n",
        "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n",
        "PROXY\tTCP4",
        "\r\n\r\nGET / HTTP/1.1\r\n"
      ).foreach(start => read(ByteString(start)) mustBe Missing)
      // a tls handshake
      read(ByteString(0x16, 0x03, 0x01, 0x02, 0x00)) mustBe Missing
    }

    "be refused when it is not valid" in {
      Seq(
        "PROXY TCP4 192.0.2.1 198.51.100.1 56324",
        "PROXY TCP4 192.0.2.1 198.51.100.1 56324 443 1",
        "PROXY TCP4  192.0.2.1 198.51.100.1 56324 443",
        "PROXY TCP4 2001:db8::1 2001:db8::2 56324 443",
        "PROXY TCP6 192.0.2.1 198.51.100.1 56324 443",
        "PROXY TCP4 192.0.2.256 198.51.100.1 56324 443",
        "PROXY TCP4 www.oto.tools 198.51.100.1 56324 443",
        "PROXY TCP4 192.0.2.1 198.51.100.1 65536 443",
        "PROXY TCP4 192.0.2.1 198.51.100.1 -1 443",
        "PROXY TCP4 192.0.2.1 198.51.100.1 0443 443",
        "PROXY UDP4 192.0.2.1 198.51.100.1 56324 443",
        "PROXY "
      ).foreach(line => withClue(line)(read(v1(line)) mustBe a[Invalid]))
      // no end of line in the 107 bytes a header can have
      read(ByteString("PROXY TCP4 " + "1" * 95)) mustBe Incomplete
      read(ByteString("PROXY TCP4 " + "1" * 96)) mustBe a[Invalid]
      // the versions 1 and 3, an unknown command, family and transport, addresses that are too short
      read(v2(0x11, 0x11, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
      read(v2(0x31, 0x11, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
      read(v2(0x22, 0x11, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
      read(v2(0x21, 0x41, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
      read(v2(0x21, 0x13, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
      read(v2(0x21, 0x11, ByteString.fromArray(new Array[Byte](11)))) mustBe a[Invalid]
      read(v2(0x21, 0x21, ByteString.fromArray(new Array[Byte](12)))) mustBe a[Invalid]
    }
  }

  "The PROXY protocol settings" should {

    def settings(content: String) = ProxyProtocolConfig(Configuration(ConfigFactory.parseString(content)))

    "be disabled by default" in {
      settings("").enabled mustBe false
      settings("""otoroshi.options.proxyProtocol.from = """"").enabled mustBe false
      settings("""otoroshi.options.proxyProtocol.from = " , """").enabled mustBe false
      settings("").concerns(address("127.0.0.1", 1234)) mustBe false
    }

    "only concern the addresses of the load balancers" in {
      val config = settings("""otoroshi.options.proxyProtocol.from = "10.0.0.0/8, 192.168.1.*,2001:db8::1"""")
      config.enabled mustBe true
      config.required mustBe true
      config.timeout mustBe 10.seconds
      Seq("10.1.2.3", "192.168.1.12", "2001:db8::1")
        .foreach(ip => withClue(ip)(config.concerns(address(ip, 1234)) mustBe true))
      Seq("11.1.2.3", "192.168.2.12", "2001:db8::2")
        .foreach(ip => withClue(ip)(config.concerns(address(ip, 1234)) mustBe false))
      config.concerns(InetSocketAddress.createUnresolved("10.1.2.3", 1234)) mustBe false
    }

    "accept a connection without header only when it is not required" in {
      def decide(config: ProxyProtocolConfig) = config.decide(request.size)(request.apply)
      decide(settings("""otoroshi.options.proxyProtocol.from = "10.0.0.1"""")) mustBe a[ProxyProtocolDecision.Refuse]
      decide(
        settings("""otoroshi.options.proxyProtocol { from = "10.0.0.1", required = "false" }""")
      ) mustBe ProxyProtocolDecision.Accept(0, None)
    }

    "refuse a header that is not valid, even when it is not required" in {
      val header = v1("PROXY TCP4 nope")
      ProxyProtocolConfig(Seq("10.0.0.1"), required = false)
        .decide(header.size)(header.apply) mustBe a[ProxyProtocolDecision.Refuse]
    }
  }

  // answers "<the address of the connection>|", then what it receives, and ends its side when the caller ends its own
  private def withServer[A](config: ProxyProtocolConfig)(test: Int => A): A = {
    val binding = Await.result(
      Tcp()
        .bind("127.0.0.1", 0, halfClose = true)
        .via(ProxyProtocolConnections.flow(config, 8))
        .toMat(Sink.foreach { connection =>
          val remote = connection.remoteAddress
          connection.handleWith(
            Flow[ByteString].prepend(
              Source.single(ByteString(s"${remote.getAddress.getHostAddress}:${remote.getPort}|"))
            )
          )
        })(Keep.left)
        .run(),
      10.seconds
    )
    try test(binding.localAddress.getPort)
    finally Await.result(binding.unbind(), 10.seconds)
  }

  private def withSocket[A](port: Int)(use: Socket => A): A = {
    val socket = new Socket("127.0.0.1", port)
    socket.setSoTimeout(10000)
    socket.setTcpNoDelay(true)
    try use(socket)
    finally Try(socket.close())
  }

  private def send(socket: Socket, bytes: ByteString): Unit = {
    socket.getOutputStream.write(bytes.toArray)
    socket.getOutputStream.flush()
  }

  private def readAll(in: InputStream): String = new String(in.readAllBytes(), StandardCharsets.UTF_8)

  // everything the server answers to these bytes, the caller having ended its side
  private def exchange(port: Int, chunks: ByteString*): String = withSocket(port) { socket =>
    chunks.foreach { chunk =>
      send(socket, chunk)
      if (chunks.size > 1) Thread.sleep(5)
    }
    socket.shutdownOutput()
    readAll(socket.getInputStream)
  }

  // a connection closed by the server has nothing to read, or is reset when the server had not read everything
  private def closedWithoutAnswer(port: Int, bytes: ByteString): Boolean = withSocket(port) { socket =>
    Try {
      send(socket, bytes)
      socket.getInputStream.read()
    }.fold(error => error.isInstanceOf[java.net.SocketException], _ == -1)
  }

  private val fromHere = ProxyProtocolConfig(Seq("127.0.0.1"))

  "The connections of the pekko servers" should {

    "have the address of the caller, and what follows the header" in {
      withServer(fromHere) { port =>
        exchange(port, v1("192.0.2.1", 1234) ++ ByteString("hello")) mustBe "192.0.2.1:1234|hello"
        exchange(port, v2("192.0.2.1", 1234) ++ ByteString("hello")) mustBe "192.0.2.1:1234|hello"
        exchange(port, v2("2001:db8::1", 1234), ByteString("hello")) mustBe "2001:db8:0:0:0:0:0:1:1234|hello"
        exchange(port, v1("192.0.2.1", 1234)) mustBe "192.0.2.1:1234|"
      }
    }

    "read a header that comes byte after byte" in {
      withServer(fromHere) { port =>
        val bytes = v2("192.0.2.1", 1234, tlv(0x04, ByteString("12"))) ++ ByteString("hello")
        exchange(port, bytes.grouped(1).toSeq*) mustBe "192.0.2.1:1234|hello"
      }
    }

    "answer before the caller sends anything else than the header" in {
      withServer(fromHere) { port =>
        withSocket(port) { socket =>
          send(socket, v2("192.0.2.1", 1234))
          new String(socket.getInputStream.readNBytes(15), StandardCharsets.UTF_8) mustBe "192.0.2.1:1234|"
          send(socket, ByteString("hello"))
          new String(socket.getInputStream.readNBytes(5), StandardCharsets.UTF_8) mustBe "hello"
        }
      }
    }

    "go through whole when they are large" in {
      withServer(fromHere) { port =>
        val body   = ByteString("0123456789abcdef" * (1024 * 1024))
        withSocket(port) { socket =>
          val writer = Future {
            send(socket, v2("192.0.2.1", 1234) ++ body)
            socket.shutdownOutput()
          }(using system.dispatcher)
          val answer = readAll(socket.getInputStream)
          Await.result(writer, 10.seconds)
          answer.length mustBe body.size + 15
          answer.endsWith(body.utf8String) mustBe true
        }
      }
    }

    "keep their own address when the balancer opens them for itself" in {
      withServer(fromHere) { port =>
        exchange(port, v2(0x20, 0x00, ByteString.empty) ++ ByteString("hello")) must (
          startWith("127.0.0.1:") and endWith("|hello")
        )
      }
    }

    "be closed without the header they should have, and leave the port open" in {
      withServer(fromHere) { port =>
        closedWithoutAnswer(port, request) mustBe true
        closedWithoutAnswer(port, v1("PROXY TCP4 nope")) mustBe true
        // a tcp probe, then a header that does not end
        withSocket(port)(_ => ())
        exchange(port, v2("192.0.2.1", 1234).take(20)) mustBe ""
        exchange(port, v2("192.0.2.1", 1234) ++ ByteString("hello")) mustBe "192.0.2.1:1234|hello"
      }
    }

    "be closed when the header does not come in time, without holding the other ones" in {
      withServer(fromHere.copy(timeout = 1.second)) { port =>
        withSocket(port) { silent =>
          val start = System.nanoTime()
          exchange(port, v2("192.0.2.1", 1234) ++ ByteString("hello")) mustBe "192.0.2.1:1234|hello"
          Try(silent.getInputStream.read()).getOrElse(-1) mustBe -1
          (System.nanoTime() - start).nanos.toMillis must (be >= 500L and be < 5000L)
        }
        // the time is only for the header
        withSocket(port) { socket =>
          send(socket, v2("192.0.2.1", 1234))
          socket.getInputStream.readNBytes(15)
          Thread.sleep(1500)
          send(socket, ByteString("hello"))
          new String(socket.getInputStream.readNBytes(5), StandardCharsets.UTF_8) mustBe "hello"
        }
      }
    }

    "go through without header when it is not required" in {
      withServer(fromHere.copy(required = false)) { port =>
        exchange(port, request) must (startWith("127.0.0.1:") and endWith("|" + request.utf8String))
        exchange(port, v2("192.0.2.1", 1234) ++ ByteString("hello")) mustBe "192.0.2.1:1234|hello"
      }
    }

    "keep the header a caller writes itself, and their own address" in {
      withServer(ProxyProtocolConfig(Seq("10.0.0.0/8"))) { port =>
        val header = v1("192.0.2.1", 1234)
        exchange(port, header) must (startWith("127.0.0.1:") and endWith("|" + header.utf8String))
      }
      withServer(ProxyProtocolConfig(Seq.empty)) { port =>
        exchange(port, ByteString("hello")) must (startWith("127.0.0.1:") and endWith("|hello"))
      }
    }
  }

  // a channel that says it comes from an address, and keeps the bytes its next handler receives
  private class ProxiedChannel(config: ProxyProtocolConfig, from: String = "127.0.0.1") extends EmbeddedChannel() {
    private val received                       = new ConcurrentLinkedQueue[ByteString]()
    override def remoteAddress0: SocketAddress = address(from, 4321)
    pipeline().addLast(new ChannelInboundHandlerAdapter {
      override def channelRead(ctx: ChannelHandlerContext, msg: Any): Unit = {
        val buffer = msg.asInstanceOf[ByteBuf]
        val bytes  = new Array[Byte](buffer.readableBytes())
        buffer.readBytes(bytes)
        buffer.release()
        received.add(ByteString(bytes))
      }
    })
    ProxyProtocolHandler.addTo(this, config)
    def receive(bytes: ByteString): Unit       = writeInbound(Unpooled.wrappedBuffer(bytes.toArray))
    def text: String                           = received.asScala.foldLeft(ByteString.empty)(_ ++ _).utf8String
    def reading: Boolean                       = pipeline().get(classOf[ProxyProtocolHandler]) != null
  }

  "The channels of the netty server" should {

    "have the address of the caller, and what follows the header" in {
      Seq(v1("192.0.2.1", 1234), v2("192.0.2.1", 1234)).foreach { header =>
        val channel = new ProxiedChannel(fromHere)
        channel.receive(header ++ ByteString("hello"))
        channel.text mustBe "hello"
        channel.reading mustBe false
        ProxyProtocolHandler.sourceOf(channel) mustBe Some(address("192.0.2.1", 1234))
        channel.receive(ByteString(" world"))
        channel.text mustBe "hello world"
        channel.isOpen mustBe true
        channel.finishAndReleaseAll()
      }
    }

    "read a header that comes byte after byte" in {
      val channel = new ProxiedChannel(fromHere)
      (v2("2001:db8::1", 1234) ++ ByteString("hello")).grouped(1).foreach(channel.receive)
      channel.text mustBe "hello"
      ProxyProtocolHandler.sourceOf(channel) mustBe Some(address("2001:db8::1", 1234))
      channel.finishAndReleaseAll()
    }

    "be closed without the header they should have" in {
      Seq(request, v1("PROXY TCP4 nope")).foreach { bytes =>
        val channel = new ProxiedChannel(fromHere)
        channel.receive(bytes)
        channel.isOpen mustBe false
        channel.text mustBe ""
        ProxyProtocolHandler.sourceOf(channel) mustBe None
        channel.finishAndReleaseAll()
      }
    }

    "be closed when the header does not come in time, and only then" in {
      val silent  = new ProxiedChannel(fromHere)
      val channel = new ProxiedChannel(fromHere)
      channel.receive(v2("192.0.2.1", 1234))
      Seq(silent, channel).foreach { c =>
        c.advanceTimeBy(11, java.util.concurrent.TimeUnit.SECONDS)
        c.runScheduledPendingTasks()
      }
      silent.isOpen mustBe false
      channel.isOpen mustBe true
      Seq(silent, channel).foreach(_.finishAndReleaseAll())
    }

    "go through without header when it is not required" in {
      val channel = new ProxiedChannel(fromHere.copy(required = false))
      channel.receive(request)
      channel.text mustBe request.utf8String
      ProxyProtocolHandler.sourceOf(channel) mustBe None
      channel.isOpen mustBe true
      channel.finishAndReleaseAll()
    }

    "keep the header a caller writes itself" in {
      val channel = new ProxiedChannel(fromHere, from = "192.0.2.66")
      channel.reading mustBe false
      val header  = v1("192.0.2.1", 1234)
      channel.receive(header)
      channel.text mustBe header.utf8String
      ProxyProtocolHandler.sourceOf(channel) mustBe None
      channel.finishAndReleaseAll()
    }
  }
}
