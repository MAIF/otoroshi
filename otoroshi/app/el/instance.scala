package otoroshi.el

import com.typesafe.config.ConfigUtil
import otoroshi.env.Env
import otoroshi.utils.cache.Caches
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * What the entities (expressions, vaults, workflows, wasm plugins) can read from the instance: its configuration and its
 * environment variables, without the secrets of the instance itself (its signing keys, the credentials of its datastore,
 * of its admin api, of its vaults...). `otoroshi.elSettings.allowInstanceSecrets` gives them too.
 */
class InstanceValues(env: Env) {

  import InstanceValues.*

  private val logger = Logger("otoroshi-instance-values")

  private val pathsCache = Caches.bounded[String, Boolean](1000)
  private val warned     = Caches.bounded[String, Boolean](1000)

  // the values of the secrets of the configuration, without the ones everybody knows
  private lazy val secrets: Set[String] = {
    def collect(path: Seq[String], value: JsValue): Seq[String] = value match {
      case JsObject(fields)                           => fields.toSeq.flatMap { case (key, v) => collect(path :+ key, v) }
      case JsArray(values)                            => values.toSeq.flatMap(v => collect(path, v))
      case JsString(str) if isSecretLeaf(path, value) =>
        // the value can be a path to a file, see getOptionalWithFileSupport
        val content = if (str.startsWith("file://")) env.configuration.getOptionalWithFileSupport[String](render(path)) else None
        Seq(str) ++ content
      case _                                          => Seq.empty
    }
    collect(Seq.empty, env.configurationJson).map(_.trim).filterNot(v => v.isEmpty || publicValues.contains(v)).toSet
  }

  // a variable can also hold a secret among other things: an url, java options...
  private lazy val longSecrets: Set[String] = secrets.filter(_.length >= 12)

  private lazy val configurationWithoutSecrets: JsObject = {
    // a secret, or a copy of it somewhere else in the configuration
    def hidden(path: Seq[String], value: JsValue): Boolean =
      isSecretLeaf(path, value) || value.asOpt[String].exists(v => secrets.contains(v.trim))
    def clean(path: Seq[String], value: JsValue): JsValue = value match {
      case JsObject(fields) =>
        JsObject(fields.toSeq.collect { case (key, v) if !hidden(path :+ key, v) => (key, clean(path :+ key, v)) })
      case JsArray(values)  => JsArray(values.filterNot(v => hidden(path, v)).map(v => clean(path, v)))
      case v                => v
    }
    clean(Seq.empty, env.configurationJson).as[JsObject]
  }

  private def isSecretLeaf(path: Seq[String], value: JsValue): Boolean = value match {
    case JsString("true" | "false") => false
    case JsString(str)              => isSecretPath(path) || isInstancePath(path) && hasCredentials(str)
    case JsNumber(_)                => isSecretPath(path)
    case _                          => false
  }

  private def refuse(what: String): Unit = {
    if (warned.getIfPresent(what).isEmpty) {
      warned.put(what, true)
      logger.warn(
        s"$what is a secret of this instance: it cannot be read by an entity unless otoroshi.elSettings.allowInstanceSecrets is enabled"
      )
    }
  }

  // true when the value is, or holds, a secret of the instance
  def isSecret(value: String): Boolean =
    !env.elSettings.allowInstanceSecrets && {
      val trimmed = value.trim
      secrets.contains(trimmed) || longSecrets.exists(s => trimmed.contains(s))
    }

  // the configuration, as json
  def configurationJson: JsObject =
    if (env.elSettings.allowInstanceSecrets) env.configurationJson else configurationWithoutSecrets

  def environment(name: String): Option[String] = {
    Option(System.getenv(name)).filter { value =>
      val refused = !env.elSettings.allowInstanceSecrets && (name.startsWith(vaultVariables) || isSecret(value))
      if (refused) refuse(s"the environment variable '$name'")
      !refused
    }
  }

  def config(path: String): Option[String] = {
    def read(): Option[String] = env.configuration
      .getOptionalWithFileSupport[String](path)
      .orElse(env.configuration.getOptionalWithFileSupport[Int](path).map(_.toString))
      .orElse(env.configuration.getOptionalWithFileSupport[Double](path).map(_.toString))
      .orElse(env.configuration.getOptionalWithFileSupport[Long](path).map(_.toString))
      .orElse(env.configuration.getOptionalWithFileSupport[Boolean](path).map(_.toString))
    if (env.elSettings.allowInstanceSecrets) {
      read()
    } else {
      // the segments of a path can be quoted
      val secretPath   = pathsCache.get(path, p => Try(ConfigUtil.splitPath(p).asScala.toSeq).toOption.exists(isSecretPath))
      val instancePath = path.takeWhile(_ != '.').replace("\"", "").trim
      read().filter { value =>
        val refused = (secretPath && value != "true" && value != "false") || secrets.contains(value.trim) ||
          (instanceRoots.contains(instancePath) && hasCredentials(value))
        if (refused) refuse(s"the configuration key '$path'")
        !refused
      }
    }
  }
}

object InstanceValues {

  // the environment variables that define vaults, see Vaults
  val vaultVariables = "OTOROSHI_VAULTS_INSTANCES_"

  // the sections of the configuration read by otoroshi and its libraries. the other ones belong to the user
  private val instanceRoots =
    Set("app", "otoroshi", "play", "pekko", "akka", "datastax-java-driver", "rediscala", "ssl-config")

  private val secretSuffixes = Seq("password", "passphrase", "secret", "key", "token", "credential", "credentials")
  private val secretNames    = Set("access", "keypass", "authorization", "cookie")

  // default values, and values that say nothing
  private val publicValues = Set("secret", "otoroshi", "changeit", "none", "admin", "password", "root", "true", "false")

  // scheme://user:password@host
  private val credentials = "://[^/@\\s]+@".r

  private def hasCredentials(value: String): Boolean = value.contains("@") && credentials.findFirstIn(value).isDefined

  private def render(path: Seq[String]): String = ConfigUtil.joinPath(path*)

  private def isInstancePath(path: Seq[String]): Boolean = path.headOption.exists(instanceRoots.contains)

  def isSecretPath(path: Seq[String]): Boolean = isInstancePath(path) && path.size > 1 && {
    path(1) match {
      case "vaults"  => true
      // the names of the headers
      case "headers" => false
      case _         =>
        val name = path.last.toLowerCase.filterNot(c => c == '-' || c == '_')
        secretNames.contains(name) || secretSuffixes.exists(suffix => name.endsWith(suffix))
    }
  }
}
