package otoroshi.utils.http

import otoroshi.env.Env
import otoroshi.utils.RegexPool
import otoroshi.utils.crypto.Signatures

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object Redirections {

  // the host of a http url: only the characters of a domain name are accepted, a browser reads the others its own way
  private val httpUrl = "(?i)https?://([a-z0-9._-]+)(:[0-9]{1,5})?([/?#].*)?".r
  private val anyUrl  = "(?i)([a-z][a-z0-9+.-]*):.*".r

  // a logout sends back to a path of the current domain, or to a url of the current domain, of a domain served by
  // otoroshi, or of one of app.logoutRedirections.allowedDomains. it can also open a mobile application, whose scheme is
  // one of app.logoutRedirections.allowedSchemes
  def isAllowed(url: String, currentDomain: String)(using env: Env): Boolean = {
    if (url.exists(c => c.isControl || c == '\\')) {
      false
    } else {
      url match {
        case path if path.startsWith("/") => !path.startsWith("//")
        case httpUrl(domain, _, _)        => isAllowedDomain(domain.toLowerCase, currentDomain.toLowerCase)
        case anyUrl(scheme)               => env.logoutRedirectionsAllowedSchemes.contains(scheme.toLowerCase)
        case _                            => false
      }
    }
  }

  private def isAllowedDomain(domain: String, currentDomain: String)(using env: Env): Boolean = {
    domain == currentDomain ||
    env.exposedDomains.contains(domain) ||
    env.logoutRedirectionsAllowedDomains.exists(allowed => RegexPool(allowed.toLowerCase).matches(domain)) ||
    env.proxyState.namesDomain(domain)
  }
}

// the page of the private apps domain that ends the logout of a route: the redirection is signed, as the domain of the
// route is not known there
object LogoutRedirection {

  private def signature(url: String)(using env: Env): String = env.sign(s"logout-redirection:$url")

  def query(url: String, host: String, cookiePrefix: String)(using env: Env): String = {
    def encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    s"?redirectTo=${encode(url)}&host=${encode(host)}&cp=${encode(cookiePrefix)}&hash=${signature(url)}"
  }

  def isAllowed(url: String, hash: Option[String], currentDomain: String)(using env: Env): Boolean =
    hash.exists(value => Signatures.constantTimeEquals(signature(url), value)) || Redirections.isAllowed(url, currentDomain)
}
