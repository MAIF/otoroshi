package otoroshi.utils

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.impl.engine.http2.TelemetrySpi
import org.apache.pekko.http.scaladsl.ConnectionContext
import org.apache.pekko.http.scaladsl.model.{HttpRequest, HttpResponse}
import org.apache.pekko.http.scaladsl.settings.ServerSettings
import org.apache.pekko.io.Inet
import org.apache.pekko.stream.scaladsl.{BidiFlow, Flow, Tcp}
import org.apache.pekko.stream.SystemMaterializer
import play.api.{Configuration, Logger}
import play.core.server.{PekkoHttpServer, ServerProvider}

import java.net.{DatagramSocket, ServerSocket, Socket, SocketException}

/**
 * Applies a socket option to an accepted connection without letting a dead peer take the listener down.
 *
 * pekko applies the configured socket options to every accepted socket before announcing the connection, and
 * does not guard that call. On macOS, setting an option on a socket the peer has already reset fails with
 * `SocketException: Invalid argument`: the connection actor dies before sending `Connected`, and the listener,
 * which only resumes accepting once a connection has been announced, never accepts again. A single client that
 * resets its connection right after the handshake is enough to freeze the port for good, with no log and no
 * busy thread.
 *
 * Swallowing the failure is safe: the socket is already dead, and the connection fails on its first read like
 * any other reset connection, which releases it normally.
 */
final case class ResetTolerantSocketOption(underlying: Inet.SocketOption) extends Inet.SocketOption {
  override def beforeDatagramBind(ds: DatagramSocket): Unit   = underlying.beforeDatagramBind(ds)
  override def beforeServerSocketBind(ss: ServerSocket): Unit = underlying.beforeServerSocketBind(ss)
  override def beforeConnect(s: Socket): Unit                 = underlying.beforeConnect(s)
  override def afterConnect(s: Socket): Unit                  =
    try underlying.afterConnect(s)
    catch {
      case e: SocketException =>
        ResetTolerantSocketOption.logger.debug(s"could not apply $underlying on an incoming connection: ${e.getMessage}")
    }
}

object ResetTolerantSocketOption {

  private val logger = Logger("otoroshi-server-socket-options")

  // a SocketOptionV2 also has afterBind hooks this wrapper does not forward, so it is kept as is. None of the
  // options pekko-http reads from its configuration is one
  def wrap(option: Inet.SocketOption): Inet.SocketOption = option match {
    case v2: Inet.SocketOptionV2 => v2
    case other                   => ResetTolerantSocketOption(other)
  }
}

/**
 * Reads the PROXY protocol header of the connections of the main server.
 *
 * pekko-http has no support for it, and gives no access to the connections it accepts, except to its telemetry: when
 * http2 is enabled, every connection goes through `serverBinding` before anything reads it, tls included. The rest of
 * the telemetry does nothing here, like the default one.
 *
 * Selected by `pekko.http.http2-telemetry-class`, and instantiated by pekko-http, which falls back silently to its
 * default one if that fails: nothing may fail here before `serverBinding`, see [[OtoroshiPekkoHttpServer]].
 */
class ProxyProtocolServerBinding(system: ActorSystem) extends TelemetrySpi {

  override def client: BidiFlow[HttpRequest, HttpRequest, HttpResponse, HttpResponse, NotUsed] = BidiFlow.identity

  override def serverConnection: BidiFlow[HttpResponse, HttpResponse, HttpRequest, HttpRequest, NotUsed] =
    BidiFlow.identity

  // called once per port
  override def serverBinding: Flow[Tcp.IncomingConnection, Tcp.IncomingConnection, NotUsed] = {
    val config = system.settings.config
    ProxyProtocolConnections.flow(
      ProxyProtocolConfig(Configuration(config)),
      config.getInt("pekko.http.server.max-connections")
    )(using SystemMaterializer(system).materializer)
  }
}

/**
 * The Play server, with the configured socket options made safe to apply on a connection that is already gone, and the
 * PROXY protocol, see [[ProxyProtocolServerBinding]].
 */
class OtoroshiPekkoHttpServer(context: PekkoHttpServer.Context) extends PekkoHttpServer(context) {

  // the header would silently be taken for a request
  locally {
    val config        = Configuration(context.actorSystem.settings.config)
    val proxyProtocol = ProxyProtocolConfig(config)
    if (proxyProtocol.enabled) {
      val http2     = pekkoHttpConfig.getBoolean("pekko.http.server.enable-http2")
      val telemetry = config.getOptional[String]("pekko.http.http2-telemetry-class").getOrElse("--")
      if (http2 && telemetry == classOf[ProxyProtocolServerBinding].getName) {
        ProxyProtocolConfig.logger.info(
          s"the PROXY protocol header is read on the connections from ${proxyProtocol.from.mkString(", ")}, " +
            s"it is ${if (proxyProtocol.required) "required" else "optional"}"
        )
      } else {
        ProxyProtocolConfig.logger.error(
          "the main http and https ports cannot read the PROXY protocol header: it needs http2 to be enabled " +
            s"(http2.enabled is $http2) and pekko.http.http2-telemetry-class to be left as it is (it is $telemetry). " +
            "The connections starting with this header will fail"
        )
      }
    }
  }

  // called from the parent constructor, while the ports are being bound: nothing here may read a field of this class
  override protected def createServerSettings(
      port: Int,
      connectionContext: ConnectionContext,
      secure: Boolean
  ): ServerSettings = {
    val settings = super.createServerSettings(port, connectionContext, secure)
    settings.withSocketOptions(settings.socketOptions.map(ResetTolerantSocketOption.wrap))
  }
}

/** Selected by `play.server.provider`, so that `ProdServerStart` builds an [[OtoroshiPekkoHttpServer]]. */
class OtoroshiPekkoHttpServerProvider extends ServerProvider {
  override def createServer(context: ServerProvider.Context): PekkoHttpServer =
    new OtoroshiPekkoHttpServer(PekkoHttpServer.Context.fromServerProviderContext(context))
}
