package otoroshi.utils

import com.comcast.ip4s.{Ipv4Address, Ipv6Address}
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.*
import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source, Tcp}
import org.apache.pekko.stream.stage.*
import org.apache.pekko.util.ByteString
import otoroshi.utils.syntax.implicits.*
import play.api.{Configuration, Logger}

import java.net.{InetAddress, InetSocketAddress, SocketAddress}
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise}

/**
 * The PROXY protocol (https://www.haproxy.org/download/3.2/doc/proxy-protocol.txt): a tcp load balancer cannot add a
 * header to a request it does not read, so it writes the address of the caller at the very start of the connection,
 * before the tls handshake.
 *
 * This file holds what does not depend on the server: the parsing of the header, the settings, and the flow reading
 * the header of the connections of pekko streams (the main server and the tcp services). The netty server has its own
 * handler, [[otoroshi.netty.ProxyProtocolHandler]].
 */

/** What the first bytes of a connection are. */
sealed trait ProxyProtocolHeader

object ProxyProtocolHeader {

  /**
   * A header of `length` bytes. It has no source when the balancer opened the connection for itself, like for its
   * health checks, or for a caller that has no ip address: the connection keeps its own address then.
   */
  final case class Complete(length: Int, source: Option[InetSocketAddress]) extends ProxyProtocolHeader

  /** The start of a header, or nothing yet. */
  case object Incomplete extends ProxyProtocolHeader

  /** Something else than a header. */
  case object Missing extends ProxyProtocolHeader

  /** Something that starts like a header, but is not a valid one. */
  final case class Invalid(reason: String) extends ProxyProtocolHeader

  private val v1Signature: Array[Byte] = "PROXY ".getBytes(StandardCharsets.US_ASCII)
  private val v2Signature: Array[Byte] = Array(0x0d, 0x0a, 0x0d, 0x0a, 0x00, 0x0d, 0x0a, 0x51, 0x55, 0x49, 0x54, 0x0a)
    .map(_.toByte)

  // the longest header of the version 1, its end of line included
  private val v1MaxLength     = 107
  private val v2PreambleLength = 16

  /** Reads the header at the start of the `size` bytes received so far, `at` giving each of them. */
  def read(size: Int)(at: Int => Byte): ProxyProtocolHeader = {
    if (startsLike(v2Signature, size, at)) {
      if (size < v2PreambleLength) Incomplete else readV2(size, at)
    } else if (startsLike(v1Signature, size, at)) {
      if (size < v1Signature.length) Incomplete else readV1(size, at)
    } else {
      Missing
    }
  }

  // also true when what was received is shorter than the signature, and is its start
  private def startsLike(signature: Array[Byte], size: Int, at: Int => Byte): Boolean = {
    val length = math.min(size, signature.length)
    var i      = 0
    while (i < length && at(i) == signature(i)) i += 1
    i == length
  }

  // PROXY TCP4 192.0.2.1 198.51.100.1 56324 443\r\n
  private def readV1(size: Int, at: Int => Byte): ProxyProtocolHeader = {
    val last = math.min(size, v1MaxLength) - 1
    var end  = v1Signature.length
    while (end < last && !(at(end) == '\r' && at(end + 1) == '\n')) end += 1
    if (end < last) {
      val line = new String(Array.tabulate(end)(at), StandardCharsets.US_ASCII)
      line.split(" ", -1) match {
        case Array(_, "UNKNOWN", _*)                              => Complete(end + 2, None)
        case Array(_, "TCP4", source, destination, sport, dport) =>
          v1Source(end + 2, sport, dport)(for {
            address <- Ipv4Address.fromString(source)
            _       <- Ipv4Address.fromString(destination)
          } yield address.toInetAddress)
        case Array(_, "TCP6", source, destination, sport, dport) =>
          v1Source(end + 2, sport, dport)(for {
            address <- Ipv6Address.fromString(source)
            _       <- Ipv6Address.fromString(destination)
          } yield address.toInetAddress)
        case _                                                    => Invalid("the line of the version 1 is malformed")
      }
    } else if (size >= v1MaxLength) {
      Invalid(s"the line of the version 1 does not end in its first $v1MaxLength bytes")
    } else {
      Incomplete
    }
  }

  private def v1Source(length: Int, sport: String, dport: String)(address: Option[InetAddress]): ProxyProtocolHeader = {
    (address, v1Port(sport), v1Port(dport)) match {
      case (Some(ip), Some(port), Some(_)) => Complete(length, Some(new InetSocketAddress(ip, port)))
      case (None, _, _)                    => Invalid("an address of the version 1 is not valid")
      case _                               => Invalid("a port of the version 1 is not valid")
    }
  }

  private def v1Port(value: String): Option[Int] = {
    if (value.isEmpty || value.length > 5 || !value.forall(c => c >= '0' && c <= '9')) None
    else if (value.length > 1 && value.charAt(0) == '0') None
    else Some(value.toInt).filter(_ <= 65535)
  }

  // the signature, a byte for the version and the command, one for the family and the transport, two for the length
  // of what follows: the addresses, then optional fields (TLVs) that are skipped
  private def readV2(size: Int, at: Int => Byte): ProxyProtocolHeader = {
    def byte(i: Int): Int          = at(i) & 0xff
    def port(i: Int): Int          = (byte(i) << 8) | byte(i + 1)
    val version                    = byte(12) >> 4
    val command                    = byte(12) & 0x0f
    val family                     = byte(13) >> 4
    val transport                  = byte(13) & 0x0f
    val payload                    = port(14)
    val length                     = v2PreambleLength + payload
    // the size of an address, when it is one of a caller over tcp
    val addressSize                = if (transport != 1) 0 else if (family == 1) 4 else if (family == 2) 16 else 0
    if (version != 2) {
      Invalid(s"the version $version does not exist")
    } else if (command == 0) {
      if (size < length) Incomplete else Complete(length, None)
    } else if (command != 1) {
      Invalid(s"the command $command does not exist")
    } else if (family > 3 || transport > 2) {
      Invalid(s"the family $family or the transport $transport does not exist")
    } else if (addressSize > 0 && payload < addressSize * 2 + 4) {
      Invalid("it is too short to hold its addresses")
    } else if (size < length) {
      Incomplete
    } else if (addressSize == 0) {
      Complete(length, None)
    } else {
      val address = InetAddress.getByAddress(Array.tabulate(addressSize)(i => at(v2PreambleLength + i)))
      Complete(length, Some(new InetSocketAddress(address, port(v2PreambleLength + addressSize * 2))))
    }
  }
}

/** What to do with a connection, from its first bytes. */
sealed trait ProxyProtocolDecision

object ProxyProtocolDecision {
  case object Wait                                                          extends ProxyProtocolDecision
  final case class Refuse(reason: String)                                   extends ProxyProtocolDecision
  final case class Accept(headerLength: Int, source: Option[InetSocketAddress]) extends ProxyProtocolDecision
}

/**
 * The PROXY protocol settings of the instance, `otoroshi.options.proxyProtocol`.
 *
 * @param from the addresses the header is read from: ip addresses, cidr ranges or wildcards. A client can write a
 *             header too, so the one of any other address is left in the connection, as if this protocol did not exist
 * @param required whether a connection of one of these addresses is closed when it has no header
 * @param timeout how long the header can take to come, a connection without a complete one is closed then
 */
case class ProxyProtocolConfig(
    from: Seq[String],
    required: Boolean = true,
    timeout: FiniteDuration = ProxyProtocolConfig.defaultTimeout
) {

  private val matcher = IpAddressMatcher(from)

  def enabled: Boolean = matcher.nonEmpty

  def concerns(remote: SocketAddress): Boolean = remote match {
    case address: InetSocketAddress if enabled && address.getAddress != null =>
      matcher.matches(address.getAddress.getHostAddress)
    case _                                                                   => false
  }

  def decide(size: Int)(at: Int => Byte): ProxyProtocolDecision = {
    ProxyProtocolHeader.read(size)(at) match {
      case ProxyProtocolHeader.Incomplete               => ProxyProtocolDecision.Wait
      case ProxyProtocolHeader.Complete(length, source) => ProxyProtocolDecision.Accept(length, source)
      case ProxyProtocolHeader.Invalid(reason)          => ProxyProtocolDecision.Refuse(s"its header is not valid, $reason")
      case ProxyProtocolHeader.Missing if required      => ProxyProtocolDecision.Refuse("it does not start with a header")
      case ProxyProtocolHeader.Missing                  => ProxyProtocolDecision.Accept(0, None)
    }
  }
}

object ProxyProtocolConfig {

  val logger: Logger = Logger("otoroshi-proxy-protocol")

  val defaultTimeout: FiniteDuration = 10.seconds

  def apply(configuration: Configuration): ProxyProtocolConfig = {
    ProxyProtocolConfig(
      from = configuration
        .getOptionalWithFileSupport[String]("otoroshi.options.proxyProtocol.from")
        .toSeq
        .flatMap(_.split(','))
        .map(_.trim)
        .filter(_.nonEmpty),
      required =
        configuration.getOptionalWithFileSupport[Boolean]("otoroshi.options.proxyProtocol.required").getOrElse(true)
    )
  }

  private[otoroshi] def logRefused(remote: SocketAddress, reason: String): Unit = {
    if (logger.isWarnEnabled) logger.warn(s"PROXY protocol: closing a connection of $remote, $reason")
  }
}

private class ProxyProtocolException(message: String) extends RuntimeException(message) {
  override def fillInStackTrace(): Throwable = this
}

/**
 * Takes the header out of what a connection receives, and gives the address it holds once it is read. Nothing goes
 * through before that, and everything does after.
 */
private class ProxyProtocolStage(config: ProxyProtocolConfig)
    extends GraphStageWithMaterializedValue[FlowShape[ByteString, ByteString], Future[Option[InetSocketAddress]]] {

  private val in  = Inlet[ByteString]("ProxyProtocol.in")
  private val out = Outlet[ByteString]("ProxyProtocol.out")

  override val shape: FlowShape[ByteString, ByteString] = FlowShape(in, out)

  override def createLogicAndMaterializedValue(
      attributes: Attributes
  ): (GraphStageLogic, Future[Option[InetSocketAddress]]) = {
    val source = Promise[Option[InetSocketAddress]]()
    val logic  = new TimerGraphStageLogic(shape) with InHandler with OutHandler { self =>

      private var received = ByteString.empty

      private val passThrough = new InHandler with OutHandler {
        override def onPush(): Unit = push(out, grab(in))
        override def onPull(): Unit = pull(in)
      }

      private def refuse(reason: String): Unit = {
        val error = new ProxyProtocolException(reason)
        source.tryFailure(error)
        failStage(error)
      }

      // does not wait for the demand of the other side: it only comes once the address is known
      override def preStart(): Unit = {
        scheduleOnce("timeout", config.timeout)
        pull(in)
      }

      override def onPush(): Unit = {
        received = (received ++ grab(in)).compact
        config.decide(received.size)(received.apply) match {
          case ProxyProtocolDecision.Wait                         => pull(in)
          case ProxyProtocolDecision.Refuse(reason)               => refuse(reason)
          case ProxyProtocolDecision.Accept(headerLength, address) => {
            val rest = received.drop(headerLength)
            received = ByteString.empty
            cancelTimer("timeout")
            setHandlers(in, out, passThrough)
            // an empty chunk would be taken for the first bytes of the connection by the tcp services
            if (rest.nonEmpty) emit(out, rest) else if (isAvailable(out)) pull(in)
            source.trySuccess(address)
          }
        }
      }

      override def onPull(): Unit = ()

      override def onTimer(key: Any): Unit = refuse(s"no complete header after ${config.timeout}")

      // a probe that only opens and closes a connection has nothing to say
      override def onUpstreamFinish(): Unit = {
        if (received.isEmpty) completeStage() else refuse("it was closed before the end of its header")
      }

      override def postStop(): Unit = {
        source.tryFailure(new NoSuchElementException("the connection was closed before its header"))
      }

      setHandlers(in, out, self)
    }
    (logic, source.future)
  }
}

object ProxyProtocolConnections {

  /**
   * Reads the header of the connections coming from the addresses of the settings, and gives them the address it holds.
   * The other connections go through as they are. The ones without the header they should have are closed.
   *
   * To put right after the bind, before the tls.
   *
   * @param parallelism how many connections can wait for their header at the same time
   */
  def flow(config: ProxyProtocolConfig, parallelism: Int)(using
      mat: Materializer
  ): Flow[Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed] = {
    if (!config.enabled) {
      Flow[Tcp.IncomingConnection]
    } else {
      Flow[Tcp.IncomingConnection]
        .mapAsyncUnordered(parallelism) { connection =>
          if (config.concerns(connection.remoteAddress)) readHeader(connection, config)
          else Future.successful(Some(connection))
        }
        .collect { case Some(connection) => connection }
    }
  }

  // the address of a connection has to be known before the server handles it, and the header is only in its bytes. so
  // the connection is run here, and the server gets the two ends of what comes after the header.
  // never fails: that would stop the port
  private def readHeader(connection: Tcp.IncomingConnection, config: ProxyProtocolConfig)(using
      mat: Materializer
  ): Future[Option[Tcp.IncomingConnection]] = {
    given ExecutionContext = mat.executionContext
    // the server only takes its end of the connection once the header is read
    val subscriptionTimeout                = ActorAttributes.streamSubscriptionTimeout(
      config.timeout + 5.seconds,
      StreamSubscriptionTimeoutTerminationMode.cancel
    )
    val ((toCaller, header), fromCaller) = Source
      .asSubscriber[ByteString]
      .via(connection.flow)
      .viaMat(new ProxyProtocolStage(config))(Keep.both)
      .toMat(Sink.asPublisher[ByteString](fanout = false))(Keep.both)
      .addAttributes(subscriptionTimeout)
      .run()
    header
      .map { source =>
        Some(
          connection.copy(
            remoteAddress = source.getOrElse(connection.remoteAddress),
            // not coupled: what ends one way must not end the other one, the connection itself decides that
            flow = Flow.fromSinkAndSource(Sink.fromSubscriber(toCaller), Source.fromPublisher(fromCaller))
          )
        )
      }
      .recover { case error =>
        // nobody will use these two ends
        Source.empty[ByteString].runWith(Sink.fromSubscriber(toCaller))
        Source.fromPublisher(fromCaller).runWith(Sink.cancelled)
        error match {
          case refused: ProxyProtocolException =>
            ProxyProtocolConfig.logRefused(connection.remoteAddress, refused.getMessage)
          case other                           =>
            ProxyProtocolConfig.logger.debug(
              s"PROXY protocol: no header on a connection of ${connection.remoteAddress}: ${other.getMessage}"
            )
        }
        None
      }
  }
}
