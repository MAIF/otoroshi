package otoroshi.utils.http

import org.apache.pekko.http.scaladsl.model.Uri
import otoroshi.env.Env
import otoroshi.utils.http.RequestImplicits.*
import play.api.mvc.RequestHeader

import scala.util.Try

object Audiences {

  private val httpUrl = "(?i)(https?)://([^/?#:@\\[\\]]+|\\[[^\\]]+\\])(?::([0-9]{1,5}))?(/[^?#]*)?(?:\\?([^#]*))?".r

  def isUrl(audience: String): Boolean = {
    val value = audience.trim.toLowerCase
    value.startsWith("http://") || value.startsWith("https://")
  }

  // whether a request is for the resource an audience names: the same scheme, the same host, and the path of the audience
  // or one under it. An audience that is not a http url names no resource. The port only counts when the audience gives
  // one, a route answers the same way on all of them
  def matches(audience: String, request: RequestHeader)(using env: Env): Boolean = audience.trim match {
    case httpUrl(scheme, host, port, path, query) =>
      scheme.equalsIgnoreCase(request.theProtocol) &&
      host.equalsIgnoreCase(hostOf(request.theHost)) &&
      (port == null || port.toInt == portOf(request.theHost, request.theSecured)) &&
      matchesPath(path, request.thePath) &&
      (query == null || query == request.rawQueryString)
    case _                                        => false
  }

  private def hostOf(host: String): String = if (host.startsWith("[")) host.takeWhile(_ != ']') + "]" else host.takeWhile(_ != ':')

  private def portOf(host: String, secured: Boolean): Int = {
    val port = host.drop(hostOf(host).length).stripPrefix(":")
    port.toIntOption.getOrElse(if (secured) 443 else 80)
  }

  private def matchesPath(audiencePath: String, path: String): Boolean = {
    if (audiencePath == null || audiencePath == "/") {
      true
    } else {
      // written like the path of the request, with the same characters encoded
      val expected = Try(Uri(audiencePath).path.toString()).getOrElse(audiencePath)
      val under    = if (expected.endsWith("/")) expected else s"$expected/"
      // a path that goes back up can end outside of the one of the audience
      (path == expected || path.startsWith(under)) && !path.split('/').exists(goesUp)
    }
  }

  private def goesUp(segment: String): Boolean = segment.takeWhile(_ != ';') == ".."
}
