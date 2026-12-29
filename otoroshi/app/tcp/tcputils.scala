package org.apache.pekko

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.{MatchResult, Pattern}

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.io.Inet.SocketOption
import org.apache.pekko.stream.scaladsl.Tcp.{IncomingConnection, ServerBinding}
import org.apache.pekko.stream.scaladsl.{BidiFlow, Flow, Sink, Source, TLS, Tcp}
import org.apache.pekko.stream.{IgnoreComplete, TLSClosing, TLSProtocol}
import org.apache.pekko.util.ByteString
import javax.net.ssl.{SSLEngine, SSLSession}

import scala.collection.immutable
import scala.concurrent.duration.Duration
import scala.concurrent.{Future, Promise}
import scala.util.Try

case class AwesomeIncomingConnection(underlying: IncomingConnection, domain: Future[String]) {
  def localAddress: InetSocketAddress             = underlying.localAddress
  def remoteAddress: InetSocketAddress            = underlying.remoteAddress
  def flow: Flow[ByteString, ByteString, NotUsed] = underlying.flow
}

object TcpUtils {

  val domainNamePattern                                                                                                = Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9][a-z0-9-]{0,61}[a-z0-9]")
  private val tlsWrapping: BidiFlow[ByteString, TLSProtocol.SendBytes, TLSProtocol.SslTlsInbound, ByteString, NotUsed] =
    BidiFlow.fromFlows(
      Flow[ByteString].map(TLSProtocol.SendBytes.apply),
      Flow[TLSProtocol.SslTlsInbound].collect { case sb: TLSProtocol.SessionBytes =>
        sb.bytes
      // ignore other kinds of inbounds (currently only Truncated)
      }
    )
  def bindTlsWithSSLEngine(
      interface: String,
      port: Int,
      createSSLEngine: () => SSLEngine,
      backlog: Int = 100,
      options: immutable.Seq[SocketOption] = Nil,
      idleTimeout: Duration = Duration.Inf,
      verifySession: SSLSession => Try[Unit],
      closing: TLSClosing = IgnoreComplete,
      beforeTls: Flow[IncomingConnection, IncomingConnection, NotUsed] = Flow[IncomingConnection]
  )(using system: ActorSystem): Source[IncomingConnection, Future[ServerBinding]] = {
    // what Tcp().bindWithTls does, which gives no access to the connections before the tls
    val tls = tlsWrapping.atop(TLS(createSSLEngine, verifySession, closing)).reversed
    Tcp().bind(interface, port, backlog, options, true, idleTimeout).via(beforeTls).map { incomingConnection =>
      incomingConnection.copy(flow = incomingConnection.flow.join(tls))
    }
  }

  def bindTlsWithSSLEngineAndSNI(
      interface: String,
      port: Int,
      createSSLEngine: () => SSLEngine,
      backlog: Int = 100,
      options: immutable.Iterable[SocketOption] = Nil,
      idleTimeout: Duration = Duration.Inf,
      verifySession: SSLSession => Try[Unit],
      closing: TLSClosing = IgnoreComplete,
      beforeTls: Flow[IncomingConnection, IncomingConnection, NotUsed] = Flow[IncomingConnection]
  )(using system: ActorSystem): Source[AwesomeIncomingConnection, Future[ServerBinding]] = {
    val tls = tlsWrapping.atop(TLS(createSSLEngine, verifySession, closing)).reversed
    val tcp = Tcp()
    tcp.bind(interface, port, backlog, options, true, idleTimeout).via(beforeTls).map { incomingConnection =>
      val promise    = Promise[String]()
      val firstChunk = new AtomicBoolean(false)
      AwesomeIncomingConnection(
        incomingConnection.copy(
          flow = incomingConnection.flow
            .alsoTo(Sink.foreach { bs =>
              if (firstChunk.compareAndSet(false, true)) {
                val packetString = bs.utf8String
                val matcher      = domainNamePattern.matcher(packetString)
                while (matcher.find()) {
                  val matchResult: MatchResult = matcher.toMatchResult
                  val expression: String       = matchResult.group()
                  promise.trySuccess(expression)
                }
                if (!promise.isCompleted) {
                  promise.tryFailure(new RuntimeException("SNI not found !"))
                }
              }
            })
            .join(tls)
        ),
        promise.future
      )
    }
  }
}
