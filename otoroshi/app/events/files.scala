package otoroshi.events

import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.syntax.implicits.*
import play.api.Logger

import java.nio.file.{Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The files the data exporters write. The super admins put them where they want, the other admins only in the directories
 * of `app.events.exportersAllowedDirectories`. The exporters that are already somewhere else still work.
 */
object ExportedFiles {

  private val logger = Logger("otoroshi-exported-files")

  private val setting = "app.events.exportersAllowedDirectories"

  // the path of each exporter, once it has been checked
  private val checked = new UnboundedTrieMap[String, String]()

  private def pathOf(config: Exporter): Option[String] = config match {
    case file: FileSettings         => file.path.some
    case file: GoReplayFileSettings => file.path.some
    case _                          => None
  }

  private def withDates(path: String): Path = {
    val now = DateTime.now()
    Paths.get(
      path
        .replace("{date}", now.toString("yyyy-MM-dd"))
        .replace("{year}", now.toString("yyyy"))
        .replace("{month}", now.toString("MM"))
        .replace("{day}", now.toString("dd"))
        .replace("{hour}", now.toString("HH"))
        .replace("{time}", now.toString("hh:mm:ss.SSS"))
    )
  }

  // with its links followed, a part of the path may not exist yet
  private def real(path: Path): Path =
    Try(path.toRealPath()).getOrElse(path.getParent match {
      case null   => path
      case parent => real(parent).resolve(path.getFileName)
    })

  // the file is under one of the directories. A reference to a vault can be anything, once it has its value
  def isAllowed(path: String)(using env: Env): Boolean =
    env.exportersAllowedDirectories.nonEmpty && !path.contains("${") && Try {
      val asked = withDates(path)
      val file  = real(asked.toAbsolutePath)
      !asked.iterator().asScala.exists(_.toString == "..") &&
      env.exportersAllowedDirectories.map(directory => real(Paths.get(directory).toAbsolutePath.normalize())).exists { directory =>
        file.startsWith(directory) && file != directory
      }
    }.getOrElse(false)

  // why a user cannot write a data exporter
  def refusal(exporter: DataExporterConfig, user: BackOfficeUser)(using env: Env): Option[String] =
    pathOf(exporter.config) match {
      case Some(path) if !env.bypassUserRightsCheck && !user.rights.superAdmin && !isAllowed(path) =>
        logger.warn(
          s"'${user.email}' cannot write the data exporter '${exporter.id}': '$path' is not in a directory of '$setting'"
        )
        s"only a super admin can write a data exporter for the file '$path', it is not in a directory of '$setting'".some
      case _                                                                                      => None
    }

  // the file an exporter writes now
  def fileOf(exporter: DataExporterConfig, path: String)(using env: Env): Path = {
    if (!checked.put(exporter.id, path).contains(path) && !isAllowed(path)) {
      logger.warn(
        s"the data exporter '${exporter.name}' (${exporter.id}) writes to '$path', which is not in a directory of '$setting': only a super admin can change it"
      )
    }
    withDates(path)
  }
}
