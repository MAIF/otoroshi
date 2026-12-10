package otoroshi.netty

import org.apache.pekko.Done
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import com.github.blemale.scaffeine.Scaffeine
import io.netty.buffer.{ByteBuf, Unpooled}
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.{ChannelFuture, ChannelFutureListener, ChannelHandlerContext, ChannelInboundHandlerAdapter}
import io.netty.handler.codec.http.*
import io.netty.handler.ssl.util.SelfSignedCertificate
import io.netty.handler.codec.quic.{BoringSSLContextOption, QuicConnectionPathStats, QuicSslContext, QuicSslContextBuilder}
import io.netty.util.{CharsetUtil, Mapping, ReferenceCountUtil}
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.netty.ImplicitUtils.*
import otoroshi.ssl.{DynamicKeyManager, DynamicSSLEngineProvider}
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.http.{HttpEntity, HttpRequestHandler}
import play.api.libs.json.Json
import play.api.mvc.{EssentialAction, FlashCookieBaker, SessionCookieBaker}
import reactor.core.publisher.{Flux, Sinks}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.{DurationInt, DurationLong}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Try}
import java.time.Instant
import java.time.temporal.TemporalUnit

class Http1RequestHandler(
    handler: HttpRequestHandler,
    sessionCookieBaker: SessionCookieBaker,
    flashCookieBaker: FlashCookieBaker,
    env: Env,
    logger: Logger,
    addressGet: () => String,
    config: ReactorNettyServerConfig
) extends ChannelInboundHandlerAdapter {

  private implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
  private implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

  private val NOT_HANDLED          =
    Unpooled.wrappedBuffer(s"${Json.obj("error" -> "not handled")}\r\n".getBytes(CharsetUtil.US_ASCII))
  private val NOT_ESSENTIAL_ACTION =
    Unpooled.wrappedBuffer(s"${Json.obj("error" -> "not essential action")}\r\n".getBytes(CharsetUtil.US_ASCII))
  private val ERROR                = Unpooled.wrappedBuffer(s"${Json.obj("error" -> "error")}\r\n".getBytes(CharsetUtil.US_ASCII))

  private var keepAlive            = false
  private var request: HttpRequest = scala.compiletime.uninitialized
  private var bodyReceived         = false
  private val hotSource            = Sinks.many().unicast().onBackpressureBuffer[ByteString]()
  private val hotFlux              = hotSource.asFlux()

  private var log_method: String      = "NONE"
  private var log_status: Int         = 0
  private var log_uri: String         = "NONE"
  private var log_start: Long         = 0L
  private var log_contentLength: Long = 0L
  private var log_protocol: String    = "-"

  private def send100Continue(ctx: ChannelHandlerContext): Unit = {
    val response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE, Unpooled.EMPTY_BUFFER)
    ctx.write(response)
  }

  override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit = {
    cause.printStackTrace()
    ctx.close()
    hotSource.tryEmitError(cause)
  }

  private def directResponse(ctx: ChannelHandlerContext, msg: Any, status: HttpResponseStatus, body: ByteBuf): Unit = {
    val response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, body)
    response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes())
    ctx.writeAndFlush(response)
    ReferenceCountUtil.release(msg)
  }

  /**
   * writes the chunks of a response body as they come, and pulls the next chunk only once the previous one is written
   * to the stream, so the body goes at the pace the client reads it instead of piling up in memory. Each write is
   * flushed: netty only queues a write without flush made outside the event loop (`lazyExecute`), and runs it whenever
   * the event loop wakes up for something else, at worst with the last chunk. A chunk that cannot be written (the
   * client is gone) fails the body with a `ResponseBodyWriteException`, which stops reading the backend
   */
  private def writeBody(ctx: ChannelHandlerContext, body: Source[ByteString, ?]): Future[Done] = {
    body
      .filter(_.nonEmpty)
      .mapAsync(1) { chunk =>
        val written = Promise[Done]()
        ctx
          .writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(chunk.toArray)))
          .addListener(new ChannelFutureListener {
            override def operationComplete(future: ChannelFuture): Unit = {
              if (future.isSuccess) written.trySuccess(Done)
              else written.tryFailure(new Http1RequestHandler.ResponseBodyWriteException(future.cause()))
            }
          })
        written.future
      }
      .runWith(Sink.ignore)
  }

  private def appendToBody(chunk: ByteString): Unit = {
    bodyReceived = true
    hotSource.tryEmitNext(chunk)
  }

  private def runOtoroshiRequest(req: HttpRequest, keepAlive: Boolean, ctx: ChannelHandlerContext, msg: Any): Unit = {
    if (request == null) throw new RuntimeException("no request found !!!")
    // the http3 codec of netty marks every request without content-length as chunked, as an http/3 headers frame has
    // no end of stream flag (a client cannot send transfer-encoding over http/3, the codec drops it). The request
    // only runs once its stream input is closed, so here the body is known: a request without any data has no body,
    // like an http/2 request whose headers frame ends the stream
    if (!bodyReceived) req.headers().remove(HttpHeaderNames.TRANSFER_ENCODING)
    // the codec builds an http/1.1 request: the rest of otoroshi gets the real version, like HTTP/2.0 for http/2
    req.setProtocolVersion(Http1RequestHandler.HTTP_3_0)
    val session                  = ctx.channel() match {
      case c: io.netty.handler.codec.quic.QuicChannel       =>
        Option(c)
          .flatMap(p => Option(p.sslEngine()))
          .flatMap(p => Option(p.getSession()))
          .orElse(
            Option(c)
              .flatMap(p => Option(p.sslEngine()))
              .flatMap(p => Option(p.getHandshakeSession()))
          )
      case c: io.netty.handler.codec.quic.QuicStreamChannel =>
        Option(c.parent())
          .flatMap(p => Option(p.sslEngine()))
          .flatMap(p => Option(p.getSession()))
          .orElse(
            Option(c.parent())
              .flatMap(p => Option(p.sslEngine()))
              .flatMap(p => Option(p.getHandshakeSession()))
          )
      case _                                                  => None
    }
    log_protocol = session.map(_.getProtocol).flatMap(TlsVersion.parseSafe).map(_.name).getOrElse("-")
    val rawOtoReq                =
      new NettyRequest(
        config.id,
        req,
        ctx,
        Flux.empty(),
        true,
        session,
        sessionCookieBaker,
        flashCookieBaker,
        addressGet
      )
    val hasBody                  = otoroshi.utils.body.BodyUtils.hasBodyWithoutOrZeroLength(rawOtoReq)._1
    val bodyIn: Flux[ByteString] = if (hasBody) hotFlux else Flux.empty()
    val otoReq                   = rawOtoReq.withBody(bodyIn)
    val (nreq, reqHandler)       = handler.handlerForRequest(otoReq)
    reqHandler match {
      case a: EssentialAction => {
        a.apply(nreq)
          .run(otoReq.body)
          .flatMap { result =>
            log_status = result.header.status
            log_contentLength = result.header.headers.getIgnoreCase("Content-Length").map(_.toLong).getOrElse(-1L)
            val response            = result.body match {
              case HttpEntity.NoEntity          =>
                new DefaultFullHttpResponse(
                  HttpVersion.HTTP_1_1,
                  HttpResponseStatus.valueOf(result.header.status),
                  Unpooled.EMPTY_BUFFER
                )
              case HttpEntity.Strict(data, _)   =>
                new DefaultFullHttpResponse(
                  HttpVersion.HTTP_1_1,
                  HttpResponseStatus.valueOf(result.header.status),
                  Unpooled.copiedBuffer(data.toArray)
                )
              case HttpEntity.Chunked(_, _)     =>
                new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(result.header.status))
              case HttpEntity.Streamed(_, _, _) =>
                new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(result.header.status))
            }
            val trailerHeadersIdOpt = result.header.headers.get("otoroshi-netty-trailers")
            val hasTrailer          = trailerHeadersIdOpt.isDefined
            result.header.headers.foreach { case (key, value) =>
              if (key != "otoroshi-netty-trailers") response.headers().set(key, value)
            }
            if (result.body.contentType.contains("application/grpc")) {
              response.headers().add(HttpHeaderNames.TRAILER, "grpc-status, grpc-message")
            }
            var cookies             = Seq.empty[io.netty.handler.codec.http.cookie.Cookie]
            if (result.newSession.nonEmpty) {
              result.newSession.map { session =>
                val cookie        = sessionCookieBaker.encodeAsCookie(session)
                val sessionCookie = new io.netty.handler.codec.http.cookie.DefaultCookie(cookie.name, cookie.value)
                sessionCookie.setPath(cookie.path)
                sessionCookie.setHttpOnly(cookie.httpOnly)
                sessionCookie.setSecure(cookie.secure)
                cookie.domain.foreach(d => sessionCookie.setDomain(d))
                cookie.maxAge.foreach(d => sessionCookie.setMaxAge(d.toLong))
                cookie.sameSite.foreach {
                  case play.api.mvc.Cookie.SameSite.None   =>
                    sessionCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.None)
                  case play.api.mvc.Cookie.SameSite.Strict =>
                    sessionCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Strict)
                  case play.api.mvc.Cookie.SameSite.Lax    =>
                    sessionCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Lax)
                }
                cookies = cookies :+ sessionCookie
              }
            }
            if (result.newFlash.nonEmpty) {
              result.newFlash.foreach { flash =>
                val cookie      = flashCookieBaker.encodeAsCookie(flash)
                val flashCookie = new io.netty.handler.codec.http.cookie.DefaultCookie(cookie.name, cookie.value)
                flashCookie.setPath(cookie.path)
                flashCookie.setHttpOnly(cookie.httpOnly)
                flashCookie.setSecure(cookie.secure)
                cookie.domain.foreach(d => flashCookie.setDomain(d))
                cookie.maxAge.foreach(d => flashCookie.setMaxAge(d.toLong))
                cookie.sameSite.foreach {
                  case play.api.mvc.Cookie.SameSite.None   =>
                    flashCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.None)
                  case play.api.mvc.Cookie.SameSite.Strict =>
                    flashCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Strict)
                  case play.api.mvc.Cookie.SameSite.Lax    =>
                    flashCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Lax)
                }
                cookies = cookies :+ flashCookie
              }
            }
            if (result.newCookies.nonEmpty) {
              result.newCookies.foreach { cookie =>
                val nettyCookie = new io.netty.handler.codec.http.cookie.DefaultCookie(cookie.name, cookie.value)
                nettyCookie.setPath(cookie.path)
                nettyCookie.setHttpOnly(cookie.httpOnly)
                nettyCookie.setSecure(cookie.secure)
                cookie.domain.foreach(d => nettyCookie.setDomain(d))
                cookie.maxAge.foreach(d => nettyCookie.setMaxAge(d.toLong))
                cookie.sameSite.foreach {
                  case play.api.mvc.Cookie.SameSite.None   =>
                    nettyCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.None)
                  case play.api.mvc.Cookie.SameSite.Strict =>
                    nettyCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Strict)
                  case play.api.mvc.Cookie.SameSite.Lax    =>
                    nettyCookie.setSameSite(io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.Lax)
                }
                cookies = cookies :+ nettyCookie
              }
            }
            cookies.map(cookie =>
              response
                .headers()
                .set(
                  HttpHeaderNames.SET_COOKIE,
                  io.netty.handler.codec.http.cookie.ServerCookieEncoder.LAX.encode(cookie)
                )
            )
            // a long: bodies of 2 GiB and more would get a negative length as an int
            result.body.contentLength.foreach(l => response.headers().set(HttpHeaderNames.CONTENT_LENGTH, l.toString))
            result.body.contentType.foreach(l => response.headers().set(HttpHeaderNames.CONTENT_TYPE, l))
            if (keepAlive) {
              if (!req.protocolVersion().isKeepAliveDefault) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE)
              }
            } else {
              response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
            }
            response.headers().remove("status").remove("Status")
            // logger.debug("write http3 response")
            result.body match {
              case HttpEntity.NoEntity if hasTrailer             =>
                trailerHeadersIdOpt.foreach { trailersId =>
                  otoroshi.netty.NettyRequestAwaitingTrailers.get(trailersId).foreach {
                    case Left(future)    =>
                      // if (logger.isWarnEnabled) logger.warn(s"Unable to get trailer header for request '${trailersId}'")
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val start    = System.nanoTime()
                      val trailers = Await.result(future, 10.seconds)
                      if (logger.isWarnEnabled)
                        logger.warn(
                          s"Blocked thread for ${(System.nanoTime() - start).nanos.toHumanReadable} to get trailer header for request '${trailersId}'"
                        )
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val frtr     = response.asInstanceOf[DefaultFullHttpResponse].trailingHeaders()
                      trailers.foreach { case (name, values) =>
                        try {
                          frtr.add(name, values.asJava)
                        } catch {
                          case e: Throwable =>
                            if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                        }
                      }
                      ctx
                        .writeAndFlush(response)
                        .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                      ReferenceCountUtil.release(msg)
                    case Right(trailers) =>
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val frtr = response.asInstanceOf[DefaultFullHttpResponse].trailingHeaders()
                      trailers.foreach { case (name, values) =>
                        try {
                          frtr.add(name, values.asJava)
                        } catch {
                          case e: Throwable =>
                            if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                        }
                      }
                      ctx
                        .writeAndFlush(response)
                        .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                      ReferenceCountUtil.release(msg)
                  }
                }
                ().vfuture
              case HttpEntity.NoEntity                           =>
                ctx.writeAndFlush(response).applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                ReferenceCountUtil.release(msg)
                ().vfuture
              case HttpEntity.Strict(_, _) if hasTrailer         =>
                trailerHeadersIdOpt.foreach { trailersId =>
                  otoroshi.netty.NettyRequestAwaitingTrailers.get(trailersId).foreach {
                    case Left(future)    =>
                      // if (logger.isWarnEnabled) logger.warn(s"Unable to get trailer header for request '${trailersId}'")
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val start    = System.nanoTime()
                      val trailers = Await.result(future, 10.seconds)
                      if (logger.isWarnEnabled)
                        logger.warn(
                          s"Blocked thread for ${(System.nanoTime() - start).nanos.toHumanReadable} to get trailer header for request '${trailersId}'"
                        )
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val frtr     = response.asInstanceOf[DefaultFullHttpResponse].trailingHeaders()
                      trailers.foreach { case (name, values) =>
                        try {
                          frtr.add(name, values.asJava)
                        } catch {
                          case e: Throwable =>
                            if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                        }
                      }
                      ctx
                        .writeAndFlush(response)
                        .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                      ReferenceCountUtil.release(msg)
                    case Right(trailers) =>
                      otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                      val frtr = response.asInstanceOf[DefaultFullHttpResponse].trailingHeaders()
                      trailers.foreach { case (name, values) =>
                        try {
                          frtr.add(name, values.asJava)
                        } catch {
                          case e: Throwable =>
                            if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                        }
                      }
                      ctx
                        .writeAndFlush(response)
                        .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                      ReferenceCountUtil.release(msg)
                  }
                }
                ().vfuture
              case HttpEntity.Strict(_, _)                       =>
                ctx.writeAndFlush(response).applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                ReferenceCountUtil.release(msg)
                ().vfuture
              case e @ HttpEntity.Chunked(_, _) if hasTrailer    => {
                response.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED)
                ctx.writeAndFlush(response)
                writeBody(ctx, e.dataStream)
                  .map { _ =>
                    trailerHeadersIdOpt.foreach { trailersId =>
                      otoroshi.netty.NettyRequestAwaitingTrailers.get(trailersId).foreach {
                        case Left(future)    =>
                          // if (logger.isWarnEnabled) logger.warn(s"Unable to get trailer header for request '${trailersId}'")
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val start       = System.nanoTime()
                          val trailers    = Await.result(future, 10.seconds)
                          if (logger.isWarnEnabled)
                            logger.warn(
                              s"Blocked thread for ${(System.nanoTime() - start).nanos.toHumanReadable} to get trailer header for request '${trailersId}'"
                            )
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val lastHeaders = new DefaultHttpHeaders()
                          trailers.foreach { case (name, values) =>
                            try {
                              lastHeaders.add(name, values.asJava)
                            } catch {
                              case e: Throwable =>
                                if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                            }
                          }
                          val lastContent = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, lastHeaders)
                          ctx
                            .writeAndFlush(lastContent)
                            .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                          ReferenceCountUtil.release(msg)
                        case Right(trailers) =>
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val lastHeaders = new DefaultHttpHeaders()
                          trailers.foreach { case (name, values) =>
                            try {
                              lastHeaders.add(name, values.asJava)
                            } catch {
                              case e: Throwable =>
                                if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                            }
                          }
                          val lastContent = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, lastHeaders)
                          ctx
                            .writeAndFlush(lastContent)
                            .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                          ReferenceCountUtil.release(msg)
                      }
                    }
                  }
                  .map(_ => ())
              }
              case e @ HttpEntity.Chunked(_, _)                  => {
                response.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED)
                ctx.writeAndFlush(response)
                writeBody(ctx, e.dataStream)
                  .andThen { case _ =>
                    ctx
                      .writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                      .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                    ReferenceCountUtil.release(msg)
                    ().vfuture
                  }
                  .map(_ => ())
              }
              case HttpEntity.Streamed(data, _, _) if hasTrailer => {
                ctx.writeAndFlush(response)
                writeBody(ctx, data)
                  .map { _ =>
                    trailerHeadersIdOpt.foreach { trailersId =>
                      otoroshi.netty.NettyRequestAwaitingTrailers.get(trailersId).foreach {
                        case Left(future)    =>
                          // if (logger.isWarnEnabled) logger.warn(s"Unable to get trailer header for request '${trailersId}'")
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val start       = System.nanoTime()
                          val trailers    = Await.result(future, 10.seconds)
                          if (logger.isWarnEnabled)
                            logger.warn(
                              s"Blocked thread for ${(System.nanoTime() - start).nanos.toHumanReadable} to get trailer header for request '${trailersId}'"
                            )
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val lastHeaders = new DefaultHttpHeaders()
                          trailers.foreach { case (name, values) =>
                            try {
                              lastHeaders.add(name, values.asJava)
                            } catch {
                              case e: Throwable =>
                                if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                            }
                          }
                          val lastContent = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, lastHeaders)
                          ctx
                            .writeAndFlush(lastContent)
                            .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                          ReferenceCountUtil.release(msg)
                        case Right(trailers) =>
                          otoroshi.netty.NettyRequestAwaitingTrailers.remove(trailersId)
                          val lastHeaders = new DefaultHttpHeaders()
                          trailers.foreach { case (name, values) =>
                            try {
                              lastHeaders.add(name, values.asJava)
                            } catch {
                              case e: Throwable =>
                                if (logger.isErrorEnabled) logger.error("error while adding trailer header", e)
                            }
                          }
                          val lastContent = new DefaultLastHttpContent(Unpooled.EMPTY_BUFFER, lastHeaders)
                          ctx
                            .writeAndFlush(lastContent)
                            .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                          ReferenceCountUtil.release(msg)
                      }
                    }
                  }
                  .map(_ => ())
              }
              case HttpEntity.Streamed(data, _, _)               => {
                ctx.writeAndFlush(response)
                writeBody(ctx, data)
                  .andThen { case e =>
                    ctx
                      .writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                      .applyOnIf(keepAlive)(_.addListener(ChannelFutureListener.CLOSE))
                    ReferenceCountUtil.release(msg)
                    ().vfuture
                  }
                  .map(_ => ())
              }
            }
          }
          .andThen {
            // the client is gone while the body was being written: the response is already started, there is nothing
            // to answer, only the stream to close
            case Failure(exception: Http1RequestHandler.ResponseBodyWriteException) => {
              if (logger.isDebugEnabled) logger.debug("unable to write the http3 response body", exception)
              ctx.close()
            }
            case Failure(exception)                                             => {
              logger.error("error while handling http3 request", exception)
              directResponse(ctx, msg, HttpResponseStatus.INTERNAL_SERVER_ERROR, ERROR.retainedDuplicate())
            }
          }
          .andThen { case _ =>
            accessLog()
          }
      }
      case _                  => directResponse(ctx, msg, HttpResponseStatus.NOT_IMPLEMENTED, NOT_ESSENTIAL_ACTION.retainedDuplicate())
    }
  }

  private def accessLog(): Unit = {
    if (config.accessLog) {
      val formattedDate = DateTime.now().toString("dd/MMM/yyyy:HH:mm:ss Z") //"yyyy-MM-dd HH:mm:ss.SSS Z"
      val duration      = System.currentTimeMillis() - log_start
      AccessLogHandler.logger.info(
        s"""${addressGet
          .apply()} - - [${formattedDate}] "${log_method} ${log_uri} HTTP/3.0" ${log_status} ${log_contentLength} ${duration} ${log_protocol}"""
      )
    }
  }

  override def channelRead(ctx: ChannelHandlerContext, msg: Any): Unit = {
    log_start = System.currentTimeMillis()
    msg match {
      case _req: FullHttpRequest       => {
        request = _req
        log_method = request.method().name()
        log_uri = request.uri()
        if (HttpUtil.is100ContinueExpected(request)) {
          send100Continue(ctx)
          hotSource.tryEmitComplete()
          ReferenceCountUtil.release(msg)
        } else {
          keepAlive = HttpUtil.isKeepAlive(request)
          if (msg.isInstanceOf[HttpContent]) {
            val contentMsg = msg.asInstanceOf[HttpContent]
            val content    = contentMsg.content()
            if (content.isReadable()) {
              appendToBody(content.readContentAsByteString())
            }
            if (msg.isInstanceOf[LastHttpContent]) {
              hotSource.tryEmitComplete()
              runOtoroshiRequest(request, keepAlive, ctx, msg)
            }
          } else if (msg.isInstanceOf[LastHttpContent]) {
            hotSource.tryEmitComplete()
            runOtoroshiRequest(request, keepAlive, ctx, msg)
          }
        }
      }
      case _req: HttpRequest           => {
        request = _req
        log_method = request.method().name()
        log_uri = request.uri()
        if (HttpUtil.is100ContinueExpected(request)) {
          send100Continue(ctx)
          ReferenceCountUtil.release(msg)
        } else {
          keepAlive = HttpUtil.isKeepAlive(request)
          if (msg.isInstanceOf[HttpContent]) {
            val contentMsg = msg.asInstanceOf[HttpContent]
            val content    = contentMsg.content()
            if (content.isReadable()) {
              appendToBody(content.readContentAsByteString())
            }
            if (msg.isInstanceOf[LastHttpContent]) {
              hotSource.tryEmitComplete()
              runOtoroshiRequest(request, keepAlive, ctx, msg)
            }
          } else if (msg.isInstanceOf[LastHttpContent]) {
            hotSource.tryEmitComplete()
            runOtoroshiRequest(request, keepAlive, ctx, msg)
          }
        }
      }
      case contentMsg: LastHttpContent => {
        val content = contentMsg.content()
        if (content.isReadable()) {
          appendToBody(content.readContentAsByteString())
        }
        hotSource.tryEmitComplete()
        runOtoroshiRequest(request, keepAlive, ctx, msg)
      }
      case contentMsg: HttpContent     => {
        val content = contentMsg.content()
        if (content.isReadable()) {
          appendToBody(content.readContentAsByteString())
        }
      }
      case _                           => directResponse(ctx, msg, HttpResponseStatus.NOT_IMPLEMENTED, NOT_HANDLED.retainedDuplicate())
    }
  }
}

object Http1RequestHandler {
  val HTTP_3_0: HttpVersion = HttpVersion.valueOf("HTTP/3.0")

  /** a chunk of a response body could not be written to the stream: the client is gone, or the stream is closed */
  final class ResponseBodyWriteException(cause: Throwable)
      extends RuntimeException("unable to write a chunk of the response body", cause)
}

object QuicNamedGroups {

  private val supported = new UnboundedTrieMap[String, Boolean]()

  // the key manager of the sni context: the certificates come from the context selected for each domain
  val sniKeyManager: javax.net.ssl.X509ExtendedKeyManager = new javax.net.ssl.X509ExtendedKeyManager {
    override def getClientAliases(keyType: String, issuers: Array[java.security.Principal]): Array[String]       =
      Array.empty[String]
    override def chooseClientAlias(
        keyType: Array[String],
        issuers: Array[java.security.Principal],
        socket: java.net.Socket
    ): String                                                                                                   = null
    override def getServerAliases(keyType: String, issuers: Array[java.security.Principal]): Array[String]       =
      Array.empty[String]
    override def chooseServerAlias(
        keyType: String,
        issuers: Array[java.security.Principal],
        socket: java.net.Socket
    ): String                                                                                                   = null
    override def getCertificateChain(alias: String): Array[java.security.cert.X509Certificate]                   =
      Array.empty[java.security.cert.X509Certificate]
    override def getPrivateKey(alias: String): java.security.PrivateKey                                          = null
  }

  // boringssl tells whether it supports a group only by refusing a list that contains it, so each group is tried alone
  // once, on a client context that needs no certificate
  def isSupported(group: String): Boolean = supported.getOrElseUpdate(
    group,
    Try(QuicSslContextBuilder.forClient().option(BoringSSLContextOption.GROUPS, Array(group)).build()).isSuccess
  )

  def supportedGroups(groups: Seq[String]): Seq[String] = groups.filter(isSupported)
}

class NettyHttp3Server(config: ReactorNettyServerConfig, env: Env) {

  private val logger = Logger("otoroshi-experimental-netty-http3-server")
  private val cache  = Scaffeine().maximumSize(1000).expireAfterWrite(5.seconds).build[String, QuicSslContext]()

  def start(
      handler: HttpRequestHandler,
      sessionCookieBaker: SessionCookieBaker,
      flashCookieBaker: FlashCookieBaker
  ): DisposableNettyHttp3Server = {

    if (config.http3.enabled && config.http3.port != -1) {

      import io.netty.bootstrap.*
      import io.netty.channel.*
      import io.netty.channel.socket.nio.*
      import io.netty.handler.codec.http3.{Http3, Http3ServerConnectionHandler}
      import io.netty.handler.codec.quic.{InsecureQuicTokenHandler, QuicChannel, QuicStreamChannel}

      import java.util.concurrent.TimeUnit

      val now = Instant.now()
      val template = new io.netty.pkitesting.CertificateBuilder()
        .notBefore(now.minus(365, java.time.temporal.ChronoUnit.DAYS)) 
        .notAfter(now.plus(10 * 365, java.time.temporal.ChronoUnit.DAYS))
      val cert = template.copy()
        .subject("CN=otoroshi-default-cert-h3")
        .setKeyUsage(true, io.netty.pkitesting.CertificateBuilder.KeyUsage.digitalSignature, io.netty.pkitesting.CertificateBuilder.KeyUsage.keyCertSign)
        .addExtendedKeyUsage(io.netty.pkitesting.CertificateBuilder.ExtendedKeyUsage.PKIX_KP_SERVER_AUTH)
        .setIsCertificateAuthority(true)
        //.addSanDnsName("*")
        .buildSelfSigned()
      val fakeCtx          = QuicSslContextBuilder
        .forServer(cert.getKeyPair.getPrivate, null, cert.getCertificate)
        .applicationProtocols(Http3.supportedApplicationProtocols()*) 
        .earlyData(true)
        .build()
      // boringssl, the tls stack of quic, refuses the whole list as soon as one group is unknown to it (x448, ffdhe*,
      // the hybrid groups on nist curves), so only the groups it supports are kept. Unlike the jdk tls stack, it does
      // not depend on the jdk version: X25519MLKEM768 is available on every jdk
      val namedGroups: Array[String] = config.namedGroups match {
        case None         => Array.empty[String]
        case Some(groups) =>
          val usable      = QuicNamedGroups.supportedGroups(groups)
          val unsupported = groups.diff(usable)
          if (usable.isEmpty) {
            logger.warn(
              s"none of the TLS named groups (${groups.mkString(", ")}) is supported by the http3 tls stack, using its defaults"
            )
          } else if (unsupported.isEmpty) {
            logger.info(s"Using TLS named groups for http3: ${usable.mkString(", ")}")
          } else {
            logger.info(
              s"Using TLS named groups for http3: ${usable.mkString(", ")} (not supported by the http3 tls stack: ${unsupported.mkString(", ")})"
            )
          }
          usable.toArray
      }
      val sniMapping       = new Mapping[String, QuicSslContext] {
        override def map(domain: String): QuicSslContext = {
          if (logger.isDebugEnabled) logger.debug(s"sni domain: ${domain}")
          if (domain == null) {
            env.datastores.globalConfigDataStore
              .latest()(using env.otoroshiExecutionContext, env)
              .tlsSettings
              .defaultDomain match {
              case None      => fakeCtx
              case Some(dom) => this.map(dom)
            }
          } else {
            cache.get(
              domain,
              _ => {
                val (validCerts, byDomain) =
                  DynamicKeyManager.validCertificatesByDomains(env.proxyState.allCertificates())
                DynamicKeyManager.getServerCertificateForDomain(domain, validCerts, byDomain, env, logger) match {
                  case None       => fakeCtx
                  case Some(cert) => {
                    // logger.debug(s"found cert for domain: ${domain}: ${cert.name}")
                    val keypair = cert.cryptoKeyPair
                    val chain   = cert.certificatesChain
                    if (logger.isDebugEnabled) logger.debug(s"for domain: ${domain}, found ${cert.name} / ${cert.id}")
                    QuicSslContextBuilder
                      .forServer(keypair.getPrivate, cert.password.orNull, chain*)
                      .clientAuth(config.clientAuth match {
                        case otoroshi.ssl.ClientAuth.None => io.netty.handler.ssl.ClientAuth.NONE
                        case otoroshi.ssl.ClientAuth.Want => io.netty.handler.ssl.ClientAuth.OPTIONAL
                        case otoroshi.ssl.ClientAuth.Need => io.netty.handler.ssl.ClientAuth.REQUIRE
                        case otoroshi.ssl.ClientAuth.Dynamic => env.datastores.globalConfigDataStore.latestSafe
                          .map(_.tlsSettings.clientAuth)
                          .map {
                            case otoroshi.ssl.ClientAuth.Want => io.netty.handler.ssl.ClientAuth.OPTIONAL
                            case otoroshi.ssl.ClientAuth.Need => io.netty.handler.ssl.ClientAuth.REQUIRE
                            case _ => io.netty.handler.ssl.ClientAuth.NONE
                          }
                          .getOrElse(io.netty.handler.ssl.ClientAuth.NONE)
                      })
                      .trustManager(DynamicSSLEngineProvider.currentServerTrustManager)
                      .applicationProtocols(Http3.supportedApplicationProtocols()*)
                      .earlyData(true)
                      .build()
                  }
                }
              }
            )
          }
        }
      }
      // same context as QuicSslContextBuilder.buildForServerWithSni, plus the named groups: boringssl negotiates the
      // key exchange with the groups of this context, the ones of the context selected by sni are ignored
      val sslContext       = QuicSslContextBuilder
        .forServer(QuicNamedGroups.sniKeyManager, null)
        .sni(sniMapping)
        .applyOnIf(namedGroups.nonEmpty)(_.option(BoringSSLContextOption.GROUPS, namedGroups))
        .build()
      val codec            = Http3.newQuicServerCodecBuilder
        .sslContext(sslContext)
        .maxIdleTimeout(config.idleTimeout.toMillis, TimeUnit.MILLISECONDS)
        .maxSendUdpPayloadSize(config.http3.maxSendUdpPayloadSize)
        .maxRecvUdpPayloadSize(config.http3.maxRecvUdpPayloadSize)
        .initialMaxData(config.http3.initialMaxData)
        .initialMaxStreamDataBidirectionalLocal(
          config.http3.initialMaxStreamDataBidirectionalLocal
        )
        .initialMaxStreamDataBidirectionalRemote(
          config.http3.initialMaxStreamDataBidirectionalRemote
        )
        .initialMaxStreamsBidirectional(config.http3.initialMaxStreamsBidirectional)
        .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
        .handler(new ChannelInitializer[QuicChannel]() {
          val address                 = new AtomicReference[String]("0.0.0.0")
          def addressAccess(): String = address.get()
          override def initChannel(ch: QuicChannel): Unit = {
            ch.collectPathStats(0).addListener { (fu: io.netty.util.concurrent.Future[QuicConnectionPathStats]) =>
              Option(fu.get())
                .flatMap(v => Try(v.toString).toOption)
                .flatMap(v => Try(v.split("/").last).toOption)
                .flatMap(v => Try(v.split(":").head).toOption)
                .foreach(add => address.set(add))
            }
            ch.pipeline()
              .addLast(
                new Http3ServerConnectionHandler(
                  new ChannelInitializer[QuicStreamChannel]() {
                    override def initChannel(ch: QuicStreamChannel): Unit = {
                      ch.pipeline().addLast(new io.netty.handler.codec.http3.Http3FrameToHttpObjectCodec(true, false))
                      ch.pipeline()
                        .addLast(
                          new Http1RequestHandler(
                            handler,
                            sessionCookieBaker,
                            flashCookieBaker,
                            env,
                            logger,
                            addressAccess,
                            config
                          )
                        )
                    }
                  },
                  null,
                  null,
                  null,
                  config.http3.disableQpackDynamicTable
                )
              )
          }
        })
        .build()
      val group            = new io.netty.channel.MultiThreadIoEventLoopGroup(config.nThread, io.netty.channel.nio.NioIoHandler.newFactory())
      val bs               = new Bootstrap()
      val channel          = bs
        .group(group)
        .channel(classOf[NioDatagramChannel])
        .handler(codec)
        .bind(config.host, config.http3.port)
        .sync()
        .channel()
      channel.closeFuture()
      val disposableServer = DisposableNettyHttp3Server(group.some)
      Runtime.getRuntime.addShutdownHook(new Thread(() => {
        disposableServer.stop()
      }))
      disposableServer
    } else {
      DisposableNettyHttp3Server(None)
    }
  }
}

case class DisposableNettyHttp3Server(group: Option[io.netty.channel.MultiThreadIoEventLoopGroup]) {
  def stop(): Unit = {
    group.foreach(_.shutdownGracefully())
  }
}
