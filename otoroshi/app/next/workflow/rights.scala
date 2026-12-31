package otoroshi.next.workflow

import otoroshi.env.Env
import otoroshi.models.BackOfficeUser
import otoroshi.utils.RegexPool
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// the functions only the super admins can use in a workflow, and the ones nobody can use. they can have wildcards
case class WorkflowFunctionsSettings(superAdminOnly: Seq[String], denied: Seq[String]) {
  def isSuperAdminOnly(name: String): Boolean = superAdminOnly.exists(pattern => RegexPool(pattern).matches(name))
  def isDenied(name: String): Boolean         = denied.exists(pattern => RegexPool(pattern).matches(name))
}

object WorkflowFunctionsRights {

  private val superAdminOnlySetting = "otoroshi.workflows.functions.superAdminOnly"
  private val deniedSetting         = "otoroshi.workflows.functions.denied"

  // the function the ${file://...} expressions of the old workflows are the same as
  private val fileRead = "core.file_read"

  // the functions the nodes call, at any depth
  private def called(value: JsValue): Seq[String] = value match {
    case obj: JsObject =>
      val nested = obj.value.values.toSeq.flatMap(called)
      // the name of a function of a wasm plugin is in the arguments of a node, not in a node
      if (obj.select("kind").asOpt[String].isEmpty) nested
      else obj.select("function").asOpt[String].toSeq ++ nested
    case arr: JsArray  => arr.value.toSeq.flatMap(called)
    case _             => Seq.empty
  }

  // the functions of a workflow left to the super admins. a name that is only known once the secrets are read is one
  def superAdminOnly(parts: JsValue*)(using env: Env): Seq[String] =
    if (env.workflowFunctions.superAdminOnly.isEmpty) Seq.empty
    else
      parts.flatMap(called).filter(name => name.contains("${") || env.workflowFunctions.isSuperAdminOnly(name)).distinct

  // why a user cannot write or test a workflow
  def refusal(user: BackOfficeUser, parts: JsValue*)(using env: Env): Option[String] =
    if (env.bypassUserRightsCheck || user.rights.superAdmin) None
    else {
      val functions = superAdminOnly(parts*)
      if (functions.isEmpty) None
      else
        s"only a super admin can write or test a workflow that uses ${functions.mkString(", ")} (see '$superAdminOnlySetting')".some
    }

  // why nobody can write a workflow
  def denial(parts: JsValue*)(using env: Env): Option[String] =
    if (env.workflowFunctions.denied.isEmpty) None
    else {
      val functions = parts.flatMap(called).filter(env.workflowFunctions.isDenied).distinct
      if (functions.isEmpty) None
      else s"a workflow cannot use ${functions.mkString(", ")} (see '$deniedSetting')".some
    }

  // the parts of the json of a workflow that run. its orphans do not
  def partsOf(workflow: JsValue): Seq[JsValue] =
    Seq("config", "functions").flatMap(name => workflow.select(name).asOpt[JsValue])

  // the old workflows are in the configuration of a plugin, in any entity that has plugins
  def writesFileExpression(json: JsValue, user: BackOfficeUser)(using env: Env): Boolean =
    if (env.bypassUserRightsCheck || user.rights.superAdmin || !env.workflowFunctions.isSuperAdminOnly(fileRead)) false
    else {
      val text = json.stringify
      text.contains("otoroshi.plugins.workflow.WorkflowEndpoint") && text.contains("${file:")
    }

  val fileExpressionError: String =
    s"only a super admin can write a workflow that reads files (see '$superAdminOnlySetting')"

  def deniesFileExpressions(using env: Env): Boolean = env.workflowFunctions.isDenied(fileRead)
}
