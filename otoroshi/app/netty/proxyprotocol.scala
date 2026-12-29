package otoroshi.netty

import io.netty.buffer.ByteBuf
import io.netty.channel.{Channel, ChannelHandlerContext}
import io.netty.handler.codec.ByteToMessageDecoder
import io.netty.util.AttributeKey
import otoroshi.utils.{ProxyProtocolConfig, ProxyProtocolDecision}

import java.net.InetSocketAddress
import java.util.concurrent.{ScheduledFuture, TimeUnit}

/**
 * Takes the PROXY protocol header out of what a connection receives, and keeps the address it holds on the channel.
 * It has to be the first handler of the pipeline, before the tls one, and leaves it once the header is read: what
 * follows the header then goes to the next handlers.
 *
 * reactor-netty can read this header too, but knows nothing of the addresses it can be read from, and is told by
 * `.secure()` where the tls is, which otoroshi does not use.
 */
class ProxyProtocolHandler(config: ProxyProtocolConfig) extends ByteToMessageDecoder {

  private var timeout: ScheduledFuture[?] = scala.compiletime.uninitialized

  override def handlerAdded(ctx: ChannelHandlerContext): Unit = {
    timeout = ctx
      .executor()
      .schedule(
        (() => refuse(ctx, s"no complete header after ${config.timeout}")): Runnable,
        config.timeout.toMillis,
        TimeUnit.MILLISECONDS
      )
  }

  override protected def handlerRemoved0(ctx: ChannelHandlerContext): Unit = {
    timeout.cancel(false)
  }

  private def refuse(ctx: ChannelHandlerContext, reason: String): Unit = {
    ProxyProtocolConfig.logRefused(ctx.channel().remoteAddress(), reason)
    ctx.close()
  }

  override protected def decode(ctx: ChannelHandlerContext, in: ByteBuf, out: java.util.List[Object]): Unit = {
    val start = in.readerIndex()
    config.decide(in.readableBytes())(i => in.getByte(start + i)) match {
      case ProxyProtocolDecision.Wait                         => ()
      case ProxyProtocolDecision.Refuse(reason)               => {
        in.skipBytes(in.readableBytes())
        refuse(ctx, reason)
      }
      case ProxyProtocolDecision.Accept(headerLength, source) => {
        in.skipBytes(headerLength)
        source.foreach(address => ctx.channel().attr(ProxyProtocolHandler.sourceKey).set(address))
        // the next handlers have seen nothing yet, and the channel does not read by itself
        if (!in.isReadable) ctx.read()
        ctx.pipeline().remove(this)
      }
    }
  }
}

object ProxyProtocolHandler {

  private val sourceKey: AttributeKey[InetSocketAddress] = AttributeKey.valueOf("otoroshi-proxy-protocol-source")

  /** The address the header of a connection gave, if it had one. A http2 stream has a channel of its own. */
  def sourceOf(channel: Channel): Option[InetSocketAddress] = {
    if (channel.hasAttr(sourceKey)) Option(channel.attr(sourceKey).get())
    else Option(channel.parent()).filter(_.hasAttr(sourceKey)).flatMap(parent => Option(parent.attr(sourceKey).get()))
  }

  /** To call last on the pipeline of a new connection, as it has to come before the other handlers. */
  def addTo(channel: Channel, config: ProxyProtocolConfig): Unit = {
    if (config.concerns(channel.remoteAddress())) channel.pipeline().addFirst(new ProxyProtocolHandler(config))
  }
}
