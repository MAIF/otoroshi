package otoroshi.utils.http

import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.{Materializer, StreamLimitReachedException}
import org.apache.pekko.util.ByteString
import otoroshi.api.OtoroshiEnvHolder
import otoroshi.env.Env
import play.api.mvc.Results

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NoStackTrace

// the proxy engine answers with this status when a plugin fails with this error
sealed abstract class BodyTooLargeException(message: String, val status: Results.Status, val causeId: String)
    extends RuntimeException(message)
    with NoStackTrace

object BodyTooLargeException {
  case object Request
      extends BodyTooLargeException(
        "the body of the request is too large",
        Results.EntityTooLarge,
        "errors.failed.request.entityTooLarge"
      )
  case object Response
      extends BodyTooLargeException(
        "the body of the response is too large",
        Results.BadGateway,
        "errors.failed.response.entityTooLarge"
      )
}

/**
 * Reads a body whole in memory, for the plugins that need all of it, up to a maximum size: the one of the instance
 * (`otoroshi.options.maxRequestBodyInMemory` and `otoroshi.options.maxResponseBodyInMemory`) or the one the plugin gives.
 */
object Bodies {

  def readRequest(body: Source[ByteString, ?])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    read(body, env.maxRequestBodyInMemory, BodyTooLargeException.Request)

  def readRequest(body: Source[ByteString, ?], max: Long)(using ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    read(body, max, BodyTooLargeException.Request)

  def readResponse(body: Source[ByteString, ?])(using env: Env, ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    read(body, env.maxResponseBodyInMemory, BodyTooLargeException.Response)

  def readResponse(body: Source[ByteString, ?], max: Long)(using ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    read(body, max, BodyTooLargeException.Response)

  // the messages of a websocket sent in pieces
  def readBinaryMessage(message: Source[ByteString, ?])(using ec: ExecutionContext, mat: Materializer): Future[ByteString] =
    read(message, maxMessage, BodyTooLargeException.Request)

  def readTextMessage(message: Source[String, ?])(using ec: ExecutionContext, mat: Materializer): Future[String] =
    limited(BodyTooLargeException.Request) {
      message
        .limitWeighted(maxMessage)(_.length.toLong)
        .runFold(new java.lang.StringBuilder())((builder, str) => builder.append(str))
        .map(_.toString)
    }

  private def maxMessage: Long = {
    val env = OtoroshiEnvHolder.get()
    if (env == null) Long.MaxValue else env.maxRequestBodyInMemory
  }

  private def read(body: Source[ByteString, ?], max: Long, error: BodyTooLargeException)(using
      ec: ExecutionContext,
      mat: Materializer
  ): Future[ByteString] = limited(error) {
    body.limitWeighted(max)(_.size.toLong).runFold(ByteString.empty)(_ ++ _)
  }

  private def limited[A](error: BodyTooLargeException)(f: Future[A])(using ec: ExecutionContext): Future[A] =
    f.recoverWith { case _: StreamLimitReachedException => Future.failed(error) }
}
