package otoroshi.utils.http

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.util.ByteString
import otoroshi.utils.syntax.implicits.*
import play.api.inject.ApplicationLifecycle
import play.api.libs.ws.ahc.*
import play.api.libs.ws.{WSClient, WSConfigParser}
import play.api.{Configuration, Environment}
import play.shaded.ahc.io.netty.channel.Channel
import play.shaded.ahc.io.netty.handler.codec.http.HttpHeaders
import play.shaded.ahc.org.asynchttpclient.*
import play.shaded.ahc.org.asynchttpclient.handler.StreamedAsyncHandler
import play.shaded.ahc.org.asynchttpclient.netty.request.NettyRequest

import java.net.InetSocketAddress
import javax.net.ssl.SSLSession
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NoStackTrace

class HttpClientResponseTooLargeException(server: String, max: Long)
    extends RuntimeException(s"the response of '$server' is larger than $max bytes")
    with NoStackTrace

object HttpClientResponses {

  // the largest response an http client of otoroshi can read whole in memory. 0 for no limit
  def maxSize(configuration: Configuration): Long = {
    val max = configuration
      .getOptionalWithFileSupport[Long]("otoroshi.options.maxHttpClientResponseInMemory")
      .getOrElse(64L * 1024L * 1024L)
    if (max <= 0L) Long.MaxValue else max
  }

  def limited[A](server: String, max: Long)(f: Future[A])(using ec: ExecutionContext): Future[A] =
    f.recoverWith { case _: StreamLimitReachedException =>
      Future.failed(new HttpClientResponseTooLargeException(server, max))
    }

  def read(body: Source[ByteString, ?], server: String, max: Long)(using
      ec: ExecutionContext,
      mat: Materializer
  ): Future[ByteString] = limited(server, max) {
    body.limitWeighted(max)(_.size.toLong).runFold(ByteString.empty)(_ ++ _)
  }
}

object BoundedAsyncHttpClient {

  // the default client of play (see AsyncHttpClientProvider)
  def fromPlay(
      environment: Environment,
      configuration: Configuration,
      lifecycle: ApplicationLifecycle
  ): BoundedAsyncHttpClient = {
    val wsConfig  = new WSConfigParser(configuration.underlying, environment.classLoader).parse()
    val ahcConfig = new AhcWSClientConfigParser(wsConfig, configuration.underlying, environment.classLoader).parse()
    val client    =
      new BoundedAsyncHttpClient(new AhcConfigBuilder(ahcConfig).build(), HttpClientResponses.maxSize(configuration))
    lifecycle.addStopHook(() => Future.successful(client.close()))
    client
  }

  def wsClient(config: AhcWSClientConfig, maxResponseSize: Long)(using mat: Materializer): WSClient =
    new AhcWSClient(
      new StandaloneAhcWSClient(new BoundedAsyncHttpClient(new AhcConfigBuilder(config).build(), maxResponseSize))
    )
}

/**
 * An AHC client that reads a response whole in memory (`get()`, `execute()`, ...) up to a maximum size: beyond it, the
 * call fails and its connection is closed. A response read as a stream (`stream()`) has no maximum size.
 */
class BoundedAsyncHttpClient(config: AsyncHttpClientConfig, maxResponseSize: Long)
    extends DefaultAsyncHttpClient(config) {

  override def executeRequest[T](request: Request, handler: AsyncHandler[T]): ListenableFuture[T] = {
    val bounded = handler match {
      case _: StreamedAsyncHandler[?]            => handler
      case _ if maxResponseSize == Long.MaxValue => handler
      case _                                     => new BoundedAsyncHandler[T](handler, request.getUri.getHost, maxResponseSize)
    }
    super.executeRequest(request, bounded)
  }
}

private class BoundedAsyncHandler[T](handler: AsyncHandler[T], server: String, max: Long) extends AsyncHandler[T] {

  // only used by the event loop of the connection
  private var received = 0L

  override def onStatusReceived(status: HttpResponseStatus): AsyncHandler.State = {
    // called again after a redirection or a retry
    received = 0L
    handler.onStatusReceived(status)
  }

  override def onBodyPartReceived(part: HttpResponseBodyPart): AsyncHandler.State = {
    received += part.length()
    // the client gives this error to onThrowable, and closes the connection
    if (received > max) throw new HttpClientResponseTooLargeException(server, max)
    handler.onBodyPartReceived(part)
  }

  override def onHeadersReceived(headers: HttpHeaders): AsyncHandler.State         = handler.onHeadersReceived(headers)
  override def onTrailingHeadersReceived(headers: HttpHeaders): AsyncHandler.State =
    handler.onTrailingHeadersReceived(headers)
  override def onThrowable(t: Throwable): Unit                                     = handler.onThrowable(t)
  override def onCompleted(): T                                                    = handler.onCompleted()

  override def onHostnameResolutionAttempt(name: String): Unit                      = handler.onHostnameResolutionAttempt(name)
  override def onHostnameResolutionSuccess(name: String, addresses: java.util.List[InetSocketAddress]): Unit =
    handler.onHostnameResolutionSuccess(name, addresses)
  override def onHostnameResolutionFailure(name: String, cause: Throwable): Unit    =
    handler.onHostnameResolutionFailure(name, cause)
  override def onTcpConnectAttempt(address: InetSocketAddress): Unit                = handler.onTcpConnectAttempt(address)
  override def onTcpConnectSuccess(address: InetSocketAddress, channel: Channel): Unit =
    handler.onTcpConnectSuccess(address, channel)
  override def onTcpConnectFailure(address: InetSocketAddress, cause: Throwable): Unit =
    handler.onTcpConnectFailure(address, cause)
  override def onTlsHandshakeAttempt(): Unit                                        = handler.onTlsHandshakeAttempt()
  override def onTlsHandshakeSuccess(session: SSLSession): Unit                     = handler.onTlsHandshakeSuccess(session)
  override def onTlsHandshakeFailure(cause: Throwable): Unit                        = handler.onTlsHandshakeFailure(cause)
  override def onConnectionPoolAttempt(): Unit                                      = handler.onConnectionPoolAttempt()
  override def onConnectionPooled(channel: Channel): Unit                           = handler.onConnectionPooled(channel)
  override def onConnectionOffer(channel: Channel): Unit                            = handler.onConnectionOffer(channel)
  override def onRequestSend(request: NettyRequest): Unit                           = handler.onRequestSend(request)
  override def onRetry(): Unit                                                      = handler.onRetry()
}
