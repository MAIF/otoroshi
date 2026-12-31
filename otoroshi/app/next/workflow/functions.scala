package otoroshi.next.workflow

import org.apache.pekko.util.ByteString
import play.api.libs.ws.WSBodyWritables.given
import io.otoroshi.wasm4s.scaladsl.{WasmFunctionParameters, WasmSource, WasmSourceKind}
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.AnalyticEvent
import otoroshi.next.models.NgTlsConfig
import otoroshi.next.plugins.BodyHelper
import otoroshi.utils.mailer.*
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.http.ResponseImplicits.*
import otoroshi.wasm.WasmConfig
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme

import java.io.File
import java.nio.file.Files
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

object WorkflowFunctionsInitializer {
  def initDefaults(): Unit = {
    WorkflowFunction.registerFunction("core.log", new LogFunction())
    WorkflowFunction.registerFunction("core.hello", new HelloFunction())
    WorkflowFunction.registerFunction("core.http_client", new HttpClientFunction())
    WorkflowFunction.registerFunction("core.wasm_call", new WasmCallFunction())
    WorkflowFunction.registerFunction("core.workflow_call", new WorkflowCallFunction())
    WorkflowFunction.registerFunction("core.system_call", new SystemCallFunction())
    WorkflowFunction.registerFunction("core.store_keys", new StoreKeysFunction())
    WorkflowFunction.registerFunction("core.store_mget", new StoreMgetFunction())
    WorkflowFunction.registerFunction("core.store_get_all", new StoreGetAllFunction())
    WorkflowFunction.registerFunction("core.store_match", new StoreMatchFunction())
    WorkflowFunction.registerFunction("core.store_get", new StoreGetFunction())
    WorkflowFunction.registerFunction("core.store_set", new StoreSetFunction())
    WorkflowFunction.registerFunction("core.store_del", new StoreDelFunction())
    WorkflowFunction.registerFunction("core.emit_event", new EmitEventFunction())
    WorkflowFunction.registerFunction("core.file_read", new FileReadFunction())
    WorkflowFunction.registerFunction("core.file_write", new FileWriteFunction())
    WorkflowFunction.registerFunction("core.file_del", new FileDeleteFunction())
    WorkflowFunction.registerFunction("core.state_get_all", new StateGetAllFunction())
    WorkflowFunction.registerFunction("core.state_get", new StateGetOneFunction())
    WorkflowFunction.registerFunction("core.send_mail", new SendMailFunction())
    WorkflowFunction.registerFunction("core.env_get", new EnvGetFunction())
    WorkflowFunction.registerFunction("core.config_read", new ConfigReadFunction())
    WorkflowFunction.registerFunction("core.compute_resume_token", new ComputeResumeTokenFunction())
    WorkflowFunction.registerFunction("core.memory_get", new MemoryGetFunction())
    WorkflowFunction.registerFunction("core.memory_set", new MemorySetFunction())
    WorkflowFunction.registerFunction("core.memory_del", new MemoryDelFunction())
    WorkflowFunction.registerFunction("core.memory_rename", new MemoryRenameFunction())

//    WorkflowFunction.registerFunction("integrations.jira", new JiraWorkflowFunction())
  }
}

class MemoryRenameFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.memory_rename"
  override def documentationDisplayName: String           = "Rename a value in the memory"
  override def documentationIcon: String                  = "fas fa-layer-group"
  override def documentationDescription: String           = "This function renames a value in the memory"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("old_name", "new_name"),
      "properties" -> Json.obj(
        "old_name" -> Json.obj("type" -> "string", "description" -> "The old name of the memory"),
        "new_name" -> Json.obj("type" -> "string", "description" -> "The new name of the memory")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.memory_rename",
      "args"     -> Json.obj(
        "old_name" -> "my_memory",
        "new_name" -> "my_new_memory"
      )
    )
  )
  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    val oldName = args.select("old_name").asString
    val newName = args.select("new_name").asString
    if (wfr.memory.contains(oldName)) {
      wfr.memory.set(newName, wfr.memory.get(oldName).get)
      wfr.memory.remove(oldName)
    }
    JsNull.rightf
  }
}

class MemoryDelFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.memory_del"
  override def documentationDisplayName: String           = "Delete a value from the memory"
  override def documentationIcon: String                  = "fas fa-layer-group"
  override def documentationDescription: String           = "This function deletes a value from the memory"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("name"),
      "properties" -> Json.obj(
        "name" -> Json.obj("type" -> "string", "description" -> "The name of the memory")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.memory_del",
      "args"     -> Json.obj(
        "name" -> "my_memory"
      )
    )
  )
  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    val name = args.select("name").asString
    wfr.memory.remove(name)
    JsNull.rightf
  }
}

class MemorySetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.memory_set"
  override def documentationDisplayName: String           = "Set a value in the memory"
  override def documentationIcon: String                  = "fas fa-layer-group"
  override def documentationDescription: String           = "This function sets a value in the memory"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("name", "value"),
      "properties" -> Json.obj(
        "name"  -> Json.obj("type" -> "string", "description" -> "The name of the memory"),
        "value" -> Json.obj("description" -> "The value to set in the memory")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.memory_set",
      "args"     -> Json.obj(
        "name"  -> "my_memory",
        "value" -> "my_value"
      )
    )
  )
  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    val name  = args.select("name").asString
    val value = args.select("value").asValue
    wfr.memory.set(name, value)
    JsNull.rightf
  }
}

class MemoryGetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.memory_get"
  override def documentationDisplayName: String           = "Get a value from the memory"
  override def documentationIcon: String                  = "fas fa-layer-group"
  override def documentationDescription: String           = "This function gets a value from the memory"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("name"),
      "properties" -> Json.obj(
        "name" -> Json.obj("type" -> "string", "description" -> "The name of the memory"),
        "path" -> Json.obj("type" -> "string", "description" -> "The path of the memory")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.memory_get",
      "args"     -> Json.obj(
        "name" -> "my_memory",
        "path" -> "my_path"
      )
    )
  )
  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    val name  = args.select("name").asString
    val path  = args.select("path").asOptString
    val value = wfr.memory.get(name) match {
      case None                          => JsNull
      case Some(value) if path.isEmpty   => value
      case Some(value) if path.isDefined => value.at(path.get).asValue
      case other => throw new IllegalStateException(s"unreachable case: $other")
    }
    value.rightf
  }
}

class ComputeResumeTokenFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.compute_resume_token"
  override def documentationDisplayName: String           = "Compute a resume token for the current workflow"
  override def documentationIcon: String                  = "fas fa-cogs"
  override def documentationDescription: String           = "This function computes a resume token for the next pause of the current workflow"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj()
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.compute_resume_token",
      "args"     -> Json.obj()
    )
  )

  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    wfr.resumeToken(env).json.rightf
  }
}

class ConfigReadFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.config_read"
  override def documentationDisplayName: String           = "Read from Otoroshi config."
  override def documentationIcon: String                  = "fas fa-cogs"
  override def documentationDescription: String           = "This function retrieves values from otoroshi config."
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq.empty[String],
      "properties" -> Json.obj(
        "path" -> Json.obj("type" -> "string", "description" -> "The path of the config. to read")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.config_read",
      "args"     -> Json.obj(
        "path" -> "otoroshi.domain"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val path = args.select("path").asOptString.getOrElse("foo")
    env.instanceValues.configurationJson.at(path).asOpt[JsValue].filterNot(_ == JsNull) match {
      case None        => WorkflowError.apply("no value found", None, None).leftf
      case Some(value) => value.rightf
    }
  }
}

class EnvGetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.env_get"
  override def documentationDisplayName: String           = "Get environment variable"
  override def documentationIcon: String                  = "fas fa-leaf"
  override def documentationDescription: String           = "This function retrieves values from environment variables"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq.empty[String],
      "properties" -> Json.obj(
        "name" -> Json.obj("type" -> "string", "description" -> "The environment variable name")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.env_get",
      "args"     -> Json.obj(
        "name" -> "OPENAI_APIKEY"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val name = args.select("name").asOptString.getOrElse("--")
    env.instanceValues.environment(name) match {
      case None        => WorkflowError.apply("no value found", None, None).leftf
      case Some(value) => value.json.rightf
    }
  }
}

class SendMailFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.send_mail"
  override def documentationDisplayName: String           = "Send an email"
  override def documentationIcon: String                  = "fas fa-envelope"
  override def documentationDescription: String           = "This function sends an email"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("from", "to", "subject", "html", "mailer_config"),
      "properties" -> Json.obj(
        "from"          -> Json.obj("type" -> "string", "description" -> "The sender email address"),
        "to"            -> Json.obj("type" -> "array", "description" -> "The recipient email addresses"),
        "subject"       -> Json.obj("type" -> "string", "description" -> "The email subject"),
        "html"          -> Json.obj("type" -> "string", "description" -> "The email HTML content"),
        "mailer_config" -> Json.obj("type" -> "object", "description" -> "The mailer configuration")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.send_mail",
      "args"     -> Json.obj(
        "from"          -> "sender@example.com",
        "to"            -> Seq("recipient@example.com"),
        "subject"       -> "Test email",
        "html"          -> "Hello, this is a test email",
        "mailer_config" -> Json.obj(
          "kind"    -> "mailgun",
          "api_key" -> "your_api_key",
          "domain"  -> "your_domain"
        )
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val config                 = args.select("mailer_config").asOpt[JsObject].getOrElse(Json.obj())
    val from: EmailLocation    = EmailLocation.format.reads(args.select("from").asValue).get
    val to: Seq[EmailLocation] =
      args.select("to").asOpt[Seq[JsValue]].map(_.map(v => EmailLocation.format.reads(v).get)).getOrElse(Seq.empty).toSeq
    val subject                = args.select("subject").asString
    val html                   = args.select("html").asString

    def sendMail(mailer: Mailer) = {
      mailer.send(from, to, subject, html).map { _ =>
        Json.obj("sent" -> true).right
      }
    }

    args.select("mailer_config").select("kind").asOptString.getOrElse("mailgun").toLowerCase match {
      case "mailgun"  => {
        val mailer = new MailgunMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          MailgunSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case "mailjet"  => {
        val mailer = new MailjetMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          MailjetSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case "sendgrid" => {
        val mailer = new SendgridMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          SendgridSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case "scaleway" => {
        val mailer = new ScalewayTEMMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          ScalewayTEMSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case "mailpace" => {
        val mailer = new MailPaceMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          MailPaceSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case "generic"  => {
        val mailer = new GenericMailer(
          env,
          env.datastores.globalConfigDataStore.latest(),
          GenericMailerSettings.format.reads(config).get
        )
        sendMail(mailer)
      }
      case v          => WorkflowError(s"mailer '${v}' not supported", None, None).leftf
    }
  }
}

class StateGetAllFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.state_get_all"
  override def documentationDisplayName: String           = "Get all resources from the state"
  override def documentationIcon: String                  = "fas fa-layer-group"
  override def documentationDescription: String           = "This function gets all resources from the state"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("name"),
      "properties" -> Json.obj(
        "name"    -> Json.obj("type" -> "string", "description" -> "The name of the resource"),
        "group"   -> Json.obj("type" -> "string", "description" -> "The group of the resource"),
        "version" -> Json.obj("type" -> "string", "description" -> "The version of the resource")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.state_get_all",
      "args"     -> Json.obj(
        "name"    -> "my_resource",
        "group"   -> "my_group",
        "version" -> "my_version"
      )
    )
  )

  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val name    = args.select("name").asString
    val group   = args.select("group").asOptString.getOrElse("any")
    val version = args.select("version").asOptString.getOrElse("any")
    env.allResources.resources.find { res =>
      res.group == group && res.version.name == version && res.pluralName == name
    } match {
      case None           =>
        WorkflowError(
          s"resources not found",
          Some(Json.obj("name" -> name, "group" -> group, "version" -> version)),
          None
        ).leftf
      case Some(resource) => JsArray(resource.access.allJson()).rightf
    }
  }
}

class StateGetOneFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.state_get"
  override def documentationDisplayName: String           = "Get a resource from the state"
  override def documentationIcon: String                  = "fas fa-cube"
  override def documentationDescription: String           = "This function gets a resource from the state"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("id", "name"),
      "properties" -> Json.obj(
        "id"      -> Json.obj("type" -> "string", "description" -> "The ID of the resource"),
        "name"    -> Json.obj("type" -> "string", "description" -> "The name of the resource"),
        "group"   -> Json.obj("type" -> "string", "description" -> "The group of the resource"),
        "version" -> Json.obj("type" -> "string", "description" -> "The version of the resource")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.state_get",
      "args"     -> Json.obj(
        "id"      -> "my_id",
        "name"    -> "my_resource",
        "group"   -> "my_group",
        "version" -> "my_version"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val id      = args.select("id").asString
    val name    = args.select("name").asString
    val group   = args.select("group").asOptString.getOrElse("any")
    val version = args.select("version").asOptString.getOrElse("any")
    env.allResources.resources.find { res =>
      res.group == group && res.version.name == version && res.singularName == name
    } match {
      case None           =>
        WorkflowError(
          s"resources not found",
          Some(Json.obj("name" -> name, "group" -> group, "version" -> version)),
          None
        ).leftf
      case Some(resource) => resource.access.oneJson(id).getOrElse(JsNull).rightf
    }
  }
}

class FileDeleteFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.file_del"
  override def documentationDisplayName: String           = "Delete a file"
  override def documentationIcon: String                  = "fas fa-trash"
  override def documentationDescription: String           = "This function deletes a file"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("path"),
      "properties" -> Json.obj(
        "path" -> Json.obj("type" -> "string", "description" -> "The path of the file to delete")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.file_del",
      "args"     -> Json.obj(
        "path" -> "/path/to/file.txt"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val path = args.select("path").asString
    try {
      val f = new File(path)
      f.delete()
      Json.obj("file_path" -> f.getAbsolutePath).rightf
    } catch {
      case t: Throwable => WorkflowError(t.getMessage, None, None).leftf
    }
  }
}

class FileReadFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.file_read"
  override def documentationDisplayName: String           = "Read a file"
  override def documentationIcon: String                  = "fas fa-file-alt"
  override def documentationDescription: String           = "This function reads a file"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("path"),
      "properties" -> Json.obj(
        "path"          -> Json.obj("type" -> "string", "description" -> "The path of the file to read"),
        "parse_json"    -> Json.obj("type" -> "boolean", "description" -> "Whether to parse the file as JSON"),
        "encode_base64" -> Json.obj(
          "type"        -> "boolean",
          "description" -> "Whether to encode the file content in base64"
        )
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.file_read",
      "args"     -> Json.obj(
        "path"          -> "/path/to/file.txt",
        "parse_json"    -> true,
        "encode_base64" -> true
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val path         = args.select("path").asString
    val parseJson    = args.select("parse_json").asOptBoolean.getOrElse(false)
    val encodeBase64 = args.select("encode_base64").asOptBoolean.getOrElse(false)
    try {
      val content = Files.readAllBytes(new File(path).toPath)
      if (parseJson) {
        Json.parse(content).rightf
      } else if (encodeBase64) {
        ByteString(content).encodeBase64.utf8String.json.rightf
      } else {
        ByteString(content).utf8String.json.rightf
      }
    } catch {
      case t: Throwable => WorkflowError(t.getMessage, None, None).leftf
    }
  }
}

class FileWriteFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.file_write"
  override def documentationDisplayName: String           = "Write a file"
  override def documentationIcon: String                  = "fas fa-file-signature"
  override def documentationDescription: String           = "This function writes a file"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("value"),
      "properties" -> Json.obj(
        "path"        -> Json.obj("type" -> "string", "description" -> "The path of the file to write"),
        "value"       -> Json.obj("type" -> "string", "description" -> "The value to write"),
        "prettify"    -> Json.obj("type" -> "boolean", "description" -> "Whether to prettify the JSON"),
        "from_base64" -> Json.obj("type" -> "boolean", "description" -> "Whether to decode the base64 content")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.file_write",
      "args"     -> Json.obj(
        "path"        -> "/path/to/file.txt",
        "value"       -> "my_value",
        "prettify"    -> true,
        "from_base64" -> true
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val path         =
      args.select("path").asOptString.getOrElse(Files.createTempFile("llm-ext-fw-", ".tmp").toFile.getAbsolutePath)
    val value        = args.select("value").asValue
    val prettify     = args.select("prettify").asOptBoolean.getOrElse(false)
    val decodeBase64 = args.select("from_base64").asOptBoolean.getOrElse(false)
    try {
      val f = new File(path)
      if (!f.exists()) {
        f.createNewFile()
      }
      if (prettify) {
        Files.writeString(f.toPath, value.prettify)
        Json.obj("file_path" -> f.getAbsolutePath).rightf
      } else if (decodeBase64) {
        Files.write(f.toPath, value.asString.byteString.decodeBase64.toArray)
        Json.obj("file_path" -> f.getAbsolutePath).rightf
      } else {
        Files.writeString(
          f.toPath,
          value match {
            case JsString(s)  => s
            case JsNumber(s)  => s.toString()
            case JsBoolean(s) => s.toString()
            case JsArray(_)   => value.stringify
            case JsObject(_)  => value.stringify
            case JsNull       => "null"
          }
        )
        Json.obj("file_path" -> f.getAbsolutePath).rightf
      }
    } catch {
      case t: Throwable => WorkflowError(t.getMessage, None, None).leftf
    }
  }
}

class EmitEventFunction extends WorkflowFunction {
  override def documentationName: String                 = "core.emit_event"
  override def documentationDisplayName: String          = "Emit an event"
  override def documentationIcon: String                 = "fas fa-bullhorn"
  override def documentationDescription: String          = "This function emits an event"
  override def documentationFormSchema: Option[JsObject] = Some(
    Json.obj(
      "event" -> Json.obj(
        "type"  -> "object",
        "label" -> "Event",
        "props" -> Json.obj(
          "description" -> "The event to emit"
        )
      )
    )
  )

  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("event"),
      "properties" -> Json.obj(
        "event" -> Json.obj("type" -> "object", "description" -> "The event to emit")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.emit_event",
      "args"     -> Json.obj(
        "event" -> Json.obj(
          "type"       -> "object",
          "properties" -> Json.obj(
            "name" -> Json.obj("type" -> "string", "description" -> "The name of the event")
          )
        )
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val event = args.select("event").asOpt[JsObject].getOrElse(Json.obj())
    WorkflowEmitEvent(event, env).toAnalytics()
    JsNull.rightf
  }
}

object LogFunction {
  val logger = Logger("otoroshi-workflow-log")
}

class LogFunction extends WorkflowFunction {

  override def documentationName: String                  = "core.log"
  override def documentationDisplayName: String           = "Log a message"
  override def documentationIcon: String                  = "fas fa-clipboard-list"
  override def documentationDescription: String           = "This function writes whatever the user want to the otoroshi logs"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "message" -> Json.obj(
        "type"  -> "string",
        "label" -> "Message",
        "props" -> Json.obj(
          "description" -> "The message to log"
        )
      ),
      "params"  -> Json.obj(
        "type"  -> "array",
        "props" -> Json.obj(
          "description" -> "The parameters to log"
        ),
        "label" -> "Parameters"
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("message"),
      "properties" -> Json.obj(
        "message" -> Json.obj("type" -> "string", "description" -> "The message to log"),
        "params"  -> Json.obj("type" -> "array", "items" -> Json.obj(), "description" -> "The parameters to log")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.log",
      "args"     -> Json.obj(
        "message" -> "Hello",
        "params"  -> Json.arr("World")
      )
    )
  )

  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val message = args.select("message").asOptString.getOrElse("no message")
    val params  = args.select("params").asOpt[Seq[JsValue]].getOrElse(Seq.empty).toSeq.map(_.stringify).mkString(" ")
    LogFunction.logger.info(message + " " + params)
    JsNull.rightf
  }
}

class HelloFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.hello"
  override def documentationDisplayName: String           = "Hello function"
  override def documentationIcon: String                  = "fas fa-hand-paper"
  override def documentationDescription: String           = "This function returns a hello message"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "name" -> Json.obj(
        "type"  -> "string",
        "label" -> "Name",
        "props" -> Json.obj(
          "description" -> "The name of the person to great"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq.empty[String],
      "properties" -> Json.obj(
        "name" -> Json.obj("type" -> "string", "description" -> "The name of the person to greet")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.hello",
      "args"     -> Json.obj(
        "name" -> "Otoroshi"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val name    = args.select("name").asOptString.getOrElse("Stranger")
    val message = s"Hello ${name} !"
    message.json.rightf
  }
}

class HttpClientFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.http_client"
  override def documentationDisplayName: String           = "HTTP client"
  override def documentationIcon: String                  = "fas fa-network-wired"
  override def documentationDescription: String           = "This function makes a HTTP request"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "url"               -> Json.obj("label" -> "URL", "type" -> "string", "props" -> Json.obj("description" -> "The URL to call")),
      "method"            -> Json
        .obj("label" -> "Method", "type" -> "string", "props" -> Json.obj("description" -> "The HTTP method to use")),
      "headers"           -> Json
        .obj("label" -> "Headers", "type" -> "object", "props" -> Json.obj("description" -> "The headers to send")),
      "timeout"           -> Json.obj(
        "label" -> "Timeout",
        "type"  -> "number",
        "props" -> Json.obj("description" -> "The timeout in milliseconds")
      ),
      "body"              -> Json.obj(
        "label" -> "Body",
        "type"  -> "any",
        "props" -> Json.obj(
          "height"      -> 100,
          "description" -> "The body (string) to send"
        )
      ),
      // "body_str"          -> Json.obj(
      //   "label" -> "String Body",
      //   "type"  -> "string",
      //   "props" -> Json.obj("description" -> "The body (string) to send")
      // ),
      "body_json"         -> Json.obj(
        "label" -> "JSON Body",
        "type"  -> "any",
        "props" -> Json.obj(
          "language"    -> "json",
          "height"      -> 100,
          "description" -> "The body (json) to send"
        )
      ),
      //"body_bytes"        -> Json.obj(
      //  "label" -> "Bytes Body",
      //  "type"  -> "array",
      //  "props" -> Json.obj("description" -> "The body (bytes array) to send")
      //),
      "body_base64"       -> Json.obj(
        "label" -> "Base64 body",
        "type"  -> "any",
        "props" -> Json.obj(
          "height"      -> 100,
          "description" -> "The body (base64) to send"
        )
      ),
      "tls_config"        -> Json.obj(
        "label" -> "TLS Configuration",
        "type"  -> "object",
        "props" -> Json.obj("description" -> "The TLS configuration")
      ),
      "response_selector" -> Json.obj(
        "label" -> "Response selector",
        "type"  -> "string",
        "props" -> Json.obj("description" -> "Response selector")
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("url"),
      "properties" -> Json.obj(
        "url"               -> Json.obj("type" -> "string", "description" -> "The URL to call"),
        "method"            -> Json.obj("type" -> "string", "description" -> "The HTTP method to use"),
        "headers"           -> Json.obj("type" -> "object", "description" -> "The headers to send"),
        "timeout"           -> Json.obj("type" -> "number", "description" -> "The timeout in milliseconds"),
        "body"              -> Json.obj("type" -> "string", "description" -> "The body (string) to send"),
        //"body_str"          -> Json.obj("type" -> "string", "description" -> "The body (string) to send"),
        "body_json"         -> Json.obj("type" -> "object", "description" -> "The body (json) to send"),
        "body_bytes"        -> Json.obj("type" -> "array", "description" -> "The body (bytes array) to send"),
        "body_base64"       -> Json.obj("type" -> "string", "description" -> "The body (base64) to send"),
        "tls_config"        -> Json.obj("type" -> "object", "description" -> "The TLS configuration"),
        "response_selector" -> Json.obj("type" -> "string", "description" -> "Response selector")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.http_client",
      "args"     -> Json.obj(
        "url"       -> "https://httpbin.org/get",
        "method"    -> "GET",
        "headers"   -> Json.obj(
          "User-Agent" -> "Otoroshi"
        ),
        "timeout"   -> 30000,
        "body_json" -> Json.obj("foo" -> "bar")
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val url               = args.select("url").asString
    val response_selector = args.select("response_selector").asOptString
    val method            = args.select("method").asOptString.getOrElse("GET")
    val headers           = args.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty)
    val timeout           = args.select("timeout").asOpt[Long].map(_.millis).getOrElse(30.seconds)
    val body              = BodyHelper.extractBodyFromOpt(args)
    val tlsConfig         =
      args.select("tls_config").asOpt[JsObject].flatMap(v => NgTlsConfig.format.reads(v).asOpt).getOrElse(NgTlsConfig())
    env.MtlsWs
      .url(url, tlsConfig.legacy)
      .withRequestTimeout(timeout)
      .withMethod(method)
      .withHttpHeaders(headers.toSeq*)
      .applyOnWithOpt(body) { case (builder, body) =>
        builder.withBody(body)
      }
      .execute()
      .map { resp =>
        val body_str: String   = resp.body
        val body_json: JsValue = if (resp.contentType.contains("application/json")) body_str.parseJson else JsNull
        val response           = Json
          .obj(
            "status"    -> resp.status,
            "headers"   -> resp.headers,
            "cookies"   -> JsArray(resp.safeCookies(env).toSeq.map(_.json)),
            "body_str"  -> body_str,
            "body_json" -> body_json
          )
        response_selector match {
          case None           => response.right
          case Some(selector) => response.at(selector).asOpt[JsValue].getOrElse(JsNull).right
        }
      }
      .recover { case t: Throwable =>
        WorkflowError(s"caught exception on http call", None, Some(t)).left
      }
  }
}

class WorkflowCallFunction extends WorkflowFunction {

  override def documentationName: String                  = "core.workflow_call"
  override def documentationDisplayName: String           = "Call a workflow"
  override def documentationIcon: String                  = "fas fa-project-diagram"
  override def documentationDescription: String           = "This function calls another workflow stored in otoroshi"
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("workflow_id"),
      "properties" -> Json.obj(
        "workflow_id" -> Json.obj("type" -> "string", "description" -> "The ID of the workflow to call"),
        "input"       -> Json.obj("type" -> "object", "description" -> "The input of the workflow")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.workflow_call",
      "args"     -> Json.obj(
        "workflow_id" -> "my_workflow_id",
        "input"       -> Json.obj(
          "foo" -> "bar"
        )
      )
    )
  )

  override def callWithRun(
      args: JsObject
  )(using env: Env, ec: ExecutionContext, wfr: WorkflowRun): Future[Either[WorkflowError, JsValue]] = {
    val workflowId = args.select("workflow_id").asString
    val input      = args.selectAsOptObject("input").getOrElse(Json.obj())
    val extension  = env.adminExtensions.extension[WorkflowAdminExtension].get
    extension.states.workflow(workflowId) match {
      case None           => Left(WorkflowError("workflow not found", Some(Json.obj("workflow_id" -> workflowId)), None)).vfuture
      case Some(workflow) => {
        val node = Node.from(workflow.config)
        extension.engine.run(workflowId, node, input, wfr.attrs, workflow.functions).map {
          case res if res.hasError => Left(res.error.get)
          case res                 => Right(res.returned.get)
        }
      }
    }
  }
}

class SystemCallFunction extends WorkflowFunction {

  import scala.sys.process.*

  override def documentationName: String                  = "core.system_call"
  override def documentationDisplayName: String           = "System call"
  override def documentationIcon: String                  = "fas fa-terminal"
  override def documentationDescription: String           = "This function calls a system command"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "async"   -> Json.obj(
        "type"  -> "boolean",
        "label" -> "async",
        "props" -> Json.obj(
          "description" -> "Do not block until the end of the process"
        )
      ),
      "command" -> Json.obj(
        "type"  -> "array",
        "label" -> "Command",
        "props" -> Json.obj(
          "description" -> "The command to execute"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("command"),
      "properties" -> Json.obj(
        "command" -> Json
          .obj("type" -> "array", "items" -> Json.obj("type" -> "string"), "description" -> "The command to execute"),
        "async"   -> Json.obj("type" -> "boolean", "description" -> "Run the command in async mode")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.system_call",
      "args"     -> Json.obj(
        "command" -> Seq("ls", "-l")
      )
    )
  )

  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    try {
      var stdout        = ""
      var stderr        = ""
      val command       = args.select("command").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
      val async         = args.select("async").asOpt[Boolean].getOrElse(false)
      val processLogger = ProcessLogger(
        out => {
          stdout = stdout + out
          println(s"[stdout] $out")
        },
        err => {
          stderr = stderr + err
          println(s"[stderr] $err")
        }
      )
      if (async) {
        command.run(processLogger)
        Json.obj("running" -> true).rightf
      } else {
        val code = command.!(processLogger)
        Json.obj("stdout" -> stdout, "stderr" -> stderr, "code" -> code).rightf
      }
    } catch {
      case t: Throwable => Left(WorkflowError(t.getMessage, None, None)).vfuture
    }
  }
}

class WasmCallFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.wasm_call"
  override def documentationDisplayName: String           = "Wasm call"
  override def documentationIcon: String                  = "fas fa-cube"
  override def documentationDescription: String           = "This function calls a wasm function"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "wasm_plugin" -> Json.obj(
        "type"  -> "string",
        "label" -> "Wasm Plugin",
        "props" -> Json.obj(
          "description" -> "The wasm plugin to user"
        )
      ),
      "function"    -> Json.obj(
        "type"  -> "string",
        "label" -> "Function",
        "props" -> Json.obj(
          "description" -> "The function to call"
        )
      ),
      "params"      -> Json.obj(
        "type"  -> "string",
        "label" -> "Parameters",
        "props" -> Json.obj(
          "description" -> "The parameters to passed to the function"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("wasm_plugin"),
      "properties" -> Json.obj(
        "wasm_plugin" -> Json.obj("type" -> "string", "description" -> "The wasm plugin to use"),
        "function"    -> Json.obj("type" -> "string", "description" -> "The function to call"),
        "params"      -> Json.obj("type" -> "object", "description" -> "The parameters to passed to the function")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.wasm_call",
      "args"     -> Json.obj(
        "wasm_plugin" -> "my_wasm_plugin",
        "function"    -> "my_function",
        "params"      -> Json.obj(
          "foo" -> "bar"
        )
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val wasmSource   = args.select("wasm_plugin").asString
    val functionName = args.select("function").asOptString.getOrElse("call")
    val params       = args.select("params").asValue.stringify

    env.wasmIntegration
      .wasmVmFor(
        WasmConfig(
          WasmSource(WasmSourceKind.Local, wasmSource, Json.obj())
        )
      )
      .flatMap {
        case None                    => WorkflowError(s"wasm plugin not found", Some(Json.obj("wasm_plugin" -> wasmSource)), None).leftf
        case Some((vm, localConfig)) =>
          vm.call(
            WasmFunctionParameters.ExtismFuntionCall(
              functionName,
              params
            ),
            None
          ).map {
            case Right(res)  => Right(Json.parse(res._1))
            case Left(value) =>
              WorkflowError(
                s"error while calling wasm function",
                Some(Json.obj("wasm_plugin" -> wasmSource, "function" -> functionName, "error" -> value)),
                None
              ).left
          }.andThen { case _ =>
            vm.release()
          }
      }
  }
}

class StoreDelFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_del"
  override def documentationDisplayName: String           = "Datastore delete"
  override def documentationIcon: String                  = "fas fa-eraser"
  override def documentationDescription: String           = "This function deletes keys from the store"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "keys" -> Json.obj(
        "type"  -> "array",
        "label" -> "Wasm Plugin",
        "props" -> Json.obj(
          "description" -> "The keys to delete"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("keys"),
      "properties" -> Json.obj(
        "keys" -> Json.obj("type" -> "array", "description" -> "The keys to delete")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_del",
      "args"     -> Json.obj(
        "keys" -> Seq("key1", "key2")
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val keys = args.select("keys").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
    env.datastores.rawDataStore.del(keys).map { r =>
      Right(r.json)
    }
  }
}

class StoreGetAllFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_get_all"
  override def documentationDisplayName: String           = "Datastore get all"
  override def documentationIcon: String                  = "fas fa-download"
  override def documentationDescription: String           = "This function gets keys and values from the store"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "keys" -> Json.obj(
        "type"  -> "array",
        "label" -> "Key",
        "props" -> Json.obj(
          "description" -> "The keys to get"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("keys"),
      "properties" -> Json.obj(
        "keys" -> Json.obj(
          "type"        -> "array",
          "items"       -> Json.obj("type" -> "string"),
          "description" -> "The keys to get"
        )
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_get_all",
      "args"     -> Json.obj(
        "keys" -> Json.arr("my_key")
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val keys = args.select("keys").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
    Future
      .sequence(keys.map(key => env.datastores.rawDataStore.get(key)))
      .map(values =>
        keys
          .zip(values)
          .foldLeft(Json.obj()) { case (acc, (key, value)) =>
            acc ++ Json.obj(key -> value)
          }
          .right
      )
  }
}

class StoreGetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_get"
  override def documentationDisplayName: String           = "Datastore get"
  override def documentationIcon: String                  = "fas fa-download"
  override def documentationDescription: String           = "This function gets keys from the store"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "key" -> Json.obj(
        "type"  -> "string",
        "label" -> "Key",
        "props" -> Json.obj(
          "description" -> "The key to get"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq.empty[String],
      "properties" -> Json.obj(
        "key" -> Json.obj("type" -> "string", "description" -> "The key to get")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_get",
      "args"     -> Json.obj(
        "key" -> "my_key"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    args.select("key").asOptString match {
      case None      => Right(JsNull).vfuture
      case Some(key) =>
        env.datastores.rawDataStore.get(key).map {
          case None        => Right(JsNull)
          case Some(value) => Right(value.utf8String.json)
        }
    }
  }
}

class StoreSetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_set"
  override def documentationDisplayName: String           = "Datastore set"
  override def documentationIcon: String                  = "fas fa-upload"
  override def documentationDescription: String           = "This function sets a key in the datastore"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "key"   -> Json.obj(
        "type"  -> "string",
        "label" -> "Key",
        "props" -> Json.obj(
          "description" -> "The key to set"
        )
      ),
      "value" -> Json.obj(
        "type"  -> "string",
        "label" -> "Value",
        "props" -> Json.obj(
          "description" -> "The value to set"
        )
      ),
      "ttl"   -> Json.obj(
        "type"  -> "number",
        "label" -> "TTL",
        "props" -> Json.obj(
          "description" -> "The optional time to live in milliseconds"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("key", "value"),
      "properties" -> Json.obj(
        "key"   -> Json.obj("type" -> "string", "description" -> "The key to set"),
        "value" -> Json.obj("type" -> "string", "description" -> "The value to set"),
        "ttl"   -> Json.obj("type" -> "number", "description" -> "The optional time to live in milliseconds")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_set",
      "args"     -> Json.obj(
        "key"   -> "my_key",
        "value" -> "my_value",
        "ttl"   -> 60000
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val key   = args.select("key").asString
    val value = args.select("value").asValue
    val ttl   = args.select("ttl").asOptLong
    env.datastores.rawDataStore.set(key, value.stringify.byteString, ttl).map { _ =>
      Right(JsNull)
    }
  }
}

class StoreKeysFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_keys"
  override def documentationDisplayName: String           = "Datastore list keys"
  override def documentationIcon: String                  = "fas fa-key"
  override def documentationDescription: String           = "This function lists keys from the datastore"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "pattern" -> Json.obj(
        "type"  -> "string",
        "label" -> "Pattern",
        "props" -> Json.obj(
          "description" -> "The pattern to match"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("pattern"),
      "properties" -> Json.obj(
        "pattern" -> Json.obj("type" -> "string", "description" -> "The pattern to match")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_keys",
      "args"     -> Json.obj(
        "pattern" -> "my_pattern:*"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val pattern = args.select("pattern").asString
    env.datastores.rawDataStore.keys(pattern).map { seq =>
      Right(JsArray(seq.map(_.json)))
    }
  }
}

class StoreMgetFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_mget"
  override def documentationDisplayName: String           = "Datastore get multiple keys"
  override def documentationIcon: String                  = "fas fa-boxes"
  override def documentationDescription: String           = "This function gets multiple keys from the datastore"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "keys" -> Json.obj(
        "type"  -> "array",
        "label" -> "Keys",
        "props" -> Json.obj(
          "description" -> "The keys to get"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("keys"),
      "properties" -> Json.obj(
        "keys" -> Json.obj("type" -> "array", "description" -> "The keys to get")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_mget",
      "args"     -> Json.obj(
        "keys" -> Seq("key1", "key2")
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val keys = args.select("keys").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
    env.datastores.rawDataStore.mget(keys).map { seq =>
      Right(JsArray(seq.collect { case Some(bs) => bs.utf8String.json }))
    }
  }
}

class StoreMatchFunction extends WorkflowFunction {
  override def documentationName: String                  = "core.store_match"
  override def documentationDisplayName: String           = "Datastore matching keys"
  override def documentationIcon: String                  = "fas fa-search"
  override def documentationDescription: String           = "This function gets keys from the datastore matching a pattern"
  override def documentationFormSchema: Option[JsObject]  = Json
    .obj(
      "pattern" -> Json.obj(
        "type"  -> "string",
        "label" -> "Pattern",
        "props" -> Json.obj(
          "description" -> "The pattern to match"
        )
      )
    )
    .some
  override def documentationInputSchema: Option[JsObject] = Some(
    Json.obj(
      "type"       -> "object",
      "required"   -> Seq("pattern"),
      "properties" -> Json.obj(
        "pattern" -> Json.obj("type" -> "string", "description" -> "The pattern to match")
      )
    )
  )
  override def documentationExample: Option[JsObject]     = Some(
    Json.obj(
      "kind"     -> "call",
      "function" -> "core.store_match",
      "args"     -> Json.obj(
        "pattern" -> "my_pattern:*"
      )
    )
  )
  override def call(args: JsObject)(using env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
    val pattern = args.select("pattern").asString
    env.datastores.rawDataStore.allMatching(pattern).map { seq =>
      Right(JsArray(seq.map(_.utf8String.json)))
    }
  }
}

//class JiraWorkflowFunction extends WorkflowFunction {
//
//  override def documentationName: String = "integrations.jira"
//  override def documentationDisplayName: String = "Jira Software"
//  override def documentationIcon: String = "fas fa-ticket-alt"
//  override def documentationDescription: String = "This function interacts with Jira Software API to manage issues, attachments, comments and users"
//
//  override def documentationFormSchema: Option[JsObject] = Json.obj(
//    "jira_url" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Jira URL",
//      "props" -> Json.obj(
//        "description" -> "Base URL of your Jira instance (e.g., https://your-domain.atlassian.net)"
//      )
//    ),
//    "username" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Username",
//      "props" -> Json.obj(
//        "description" -> "Jira username or email"
//      )
//    ),
//    "token" -> Json.obj(
//      "type" -> "string",
//      "label" -> "API Token",
//      "props" -> Json.obj(
//        "description" -> "Jira API token or password",
//        "type" -> "password"
//      )
//    ),
//    "resource" -> Json.obj(
//      "type" -> "select",
//      "label" -> "Resource",
//      "props" -> Json.obj(
//        "options" -> Json.arr(
//          Json.obj("label" -> "Issue", "value" -> "issue"),
//          Json.obj("label" -> "Issue Attachment", "value" -> "issueAttachment"),
//          Json.obj("label" -> "Issue Comment", "value" -> "issueComment"),
//          Json.obj("label" -> "User", "value" -> "user")
//        )
//      )
//    ),
//    "operation" -> Json.obj(
//      "type" -> "select",
//      "label" -> "Operation",
//      "props" -> Json.obj(
//        "options" -> Json.arr(
//          Json.obj("label" -> "Create", "value" -> "create"),
//          Json.obj("label" -> "Update", "value" -> "update"),
//          Json.obj("label" -> "Get", "value" -> "get"),
//          Json.obj("label" -> "Get All", "value" -> "getAll"),
//          Json.obj("label" -> "Delete", "value" -> "delete")
//        )
//      )
//    ),
//    "project_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Project ID",
//      "props" -> Json.obj(
//        "description" -> "Project ID (for issue creation)"
//      )
//    ),
//    "issue_type_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Issue Type ID",
//      "props" -> Json.obj(
//        "description" -> "Issue type ID"
//      )
//    ),
//    "issue_key" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Issue Key",
//      "props" -> Json.obj(
//        "description" -> "Issue key (e.g., PROJ-123)"
//      )
//    ),
//    "summary" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Summary",
//      "props" -> Json.obj(
//        "description" -> "Issue summary"
//      )
//    ),
//    "description" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Description",
//      "props" -> Json.obj(
//        "description" -> "Issue description"
//      )
//    ),
//    "assignee_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Assignee ID",
//      "props" -> Json.obj(
//        "description" -> "Assignee account ID"
//      )
//    ),
//    "priority_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Priority ID",
//      "props" -> Json.obj(
//        "description" -> "Priority ID"
//      )
//    ),
//    "labels" -> Json.obj(
//      "type" -> "array",
//      "label" -> "Labels",
//      "props" -> Json.obj(
//        "description" -> "Issue labels"
//      )
//    ),
//    "comment" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Comment",
//      "props" -> Json.obj(
//        "description" -> "Comment text"
//      )
//    ),
//    "comment_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Comment ID",
//      "props" -> Json.obj(
//        "description" -> "Comment ID"
//      )
//    ),
//    "attachment_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Attachment ID",
//      "props" -> Json.obj(
//        "description" -> "Attachment ID"
//      )
//    ),
//    "account_id" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Account ID",
//      "props" -> Json.obj(
//        "description" -> "User account ID"
//      )
//    ),
//    "email_address" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Email Address",
//      "props" -> Json.obj(
//        "description" -> "User email address"
//      )
//    ),
//    "display_name" -> Json.obj(
//      "type" -> "string",
//      "label" -> "Display Name",
//      "props" -> Json.obj(
//        "description" -> "User display name"
//      )
//    ),
//    "jql" -> Json.obj(
//      "type" -> "string",
//      "label" -> "JQL Query",
//      "props" -> Json.obj(
//        "description" -> "JQL query for issue search"
//      )
//    ),
//    "max_results" -> Json.obj(
//      "type" -> "number",
//      "label" -> "Max Results",
//      "props" -> Json.obj(
//        "description" -> "Maximum results to return"
//      ),
//      "default" -> 50
//    )
//  ).some
//
//  override def documentationInputSchema: Option[JsObject] = Some(
//    Json.obj(
//      "type" -> "object",
//      "required" -> Seq("jira_url", "username", "token", "resource", "operation"),
//      "properties" -> Json.obj(
//        "jira_url" -> Json.obj("type" -> "string", "description" -> "Base URL of Jira instance"),
//        "username" -> Json.obj("type" -> "string", "description" -> "Jira username"),
//        "token" -> Json.obj("type" -> "string", "description" -> "API token"),
//        "resource" -> Json.obj("type" -> "string", "enum" -> Json.arr("issue", "issueAttachment", "issueComment", "user")),
//        "operation" -> Json.obj("type" -> "string", "enum" -> Json.arr("create", "update", "get", "getAll", "delete")),
//        "project_id" -> Json.obj("type" -> "string", "description" -> "Project ID (for issue creation)"),
//        "issue_type_id" -> Json.obj("type" -> "string", "description" -> "Issue type ID"),
//        "issue_key" -> Json.obj("type" -> "string", "description" -> "Issue key (e.g., PROJ-123)"),
//        "summary" -> Json.obj("type" -> "string", "description" -> "Issue summary"),
//        "description" -> Json.obj("type" -> "string", "description" -> "Issue description"),
//        "assignee_id" -> Json.obj("type" -> "string", "description" -> "Assignee account ID"),
//        "priority_id" -> Json.obj("type" -> "string", "description" -> "Priority ID"),
//        "labels" -> Json.obj("type" -> "array", "items" -> Json.obj("type" -> "string"), "description" -> "Issue labels"),
//        "comment" -> Json.obj("type" -> "string", "description" -> "Comment text"),
//        "comment_id" -> Json.obj("type" -> "string", "description" -> "Comment ID"),
//        "attachment_id" -> Json.obj("type" -> "string", "description" -> "Attachment ID"),
//        "account_id" -> Json.obj("type" -> "string", "description" -> "User account ID"),
//        "email_address" -> Json.obj("type" -> "string", "description" -> "User email address"),
//        "display_name" -> Json.obj("type" -> "string", "description" -> "User display name"),
//        "jql" -> Json.obj("type" -> "string", "description" -> "JQL query for issue search"),
//        "max_results" -> Json.obj("type" -> "number", "description" -> "Maximum results to return", "default" -> 50)
//      )
//    )
//  )
//
//  override def documentationExample: Option[JsObject] = Some(
//    Json.obj(
//      "kind" -> "call",
//      "function" -> "integrations.jira",
//      "args" -> Json.obj(
//        "jira_url" -> "https://your-domain.atlassian.net",
//        "username" -> "user@example.com",
//        "token" -> "your-api-token",
//        "resource" -> "issue",
//        "operation" -> "create",
//        "project_id" -> "10001",
//        "issue_type_id" -> "10004",
//        "summary" -> "Test issue from Otoroshi",
//        "description" -> "This is a test issue created via Otoroshi workflow"
//      )
//    )
//  )
//
//  override def call(args: JsObject)(implicit env: Env, ec: ExecutionContext): Future[Either[WorkflowError, JsValue]] = {
//
//    val jiraUrl = args.select("jira_url").asString
//    val username = args.select("username").asString
//    val token = args.select("token").asString
//    val resource = args.select("resource").asString
//    val operation = args.select("operation").asString
//
//    if (jiraUrl.isEmpty || username.isEmpty || token.isEmpty) {
//      return Future.successful(Left(WorkflowError(
//        "Missing required Jira credentials",
//        Some(Json.obj("resource" -> resource, "operation" -> operation)),
//        None
//      )))
//    }
//
//    val baseUrl = if (jiraUrl.endsWith("/")) jiraUrl.dropRight(1) else jiraUrl
//    val wsClient = env.Ws
//
//    def makeRequest(endpoint: String, method: String = "GET", body: Option[JsValue] = None): Future[Either[WorkflowError, JsValue]] = {
//      val url = s"$baseUrl$endpoint"
//      val request = wsClient.url(url)
//        .withAuth(username, token, WSAuthScheme.BASIC)
//        .withHttpHeaders("Content-Type" -> "application/json", "Accept" -> "application/json")
//
//      val finalRequest = method.toUpperCase match {
//        case "GET" => request.get()
//        case "POST" => request.post(body.getOrElse(Json.obj()))
//        case "PUT" => request.put(body.getOrElse(Json.obj()))
//        case "DELETE" => request.delete()
//        case _ => request.get()
//      }
//
//      finalRequest.map { response =>
//        if (response.status >= 200 && response.status < 300) {
//          Try(response.json) match {
//            case Success(json) => Right(json)
//            case Failure(_) => Right(Json.obj("success" -> true, "status" -> response.status))
//          }
//        } else {
//          Left(WorkflowError(
//            s"Jira API error: ${response.status} - ${response.body}",
//            Some(Json.obj("status" -> response.status, "url" -> url)),
//            None
//          ))
//        }
//      }.recover {
//        case ex: Exception => Left(WorkflowError(
//          s"Request failed: ${ex.getMessage}",
//          Some(Json.obj("url" -> url, "method" -> method, "exception" -> ex.getClass.getSimpleName)),
//          None
//        ))
//      }
//    }
//
//    (resource, operation) match {
//
//      // Issue operations
//      case ("issue", "create") =>
//        val projectId = args.select("project_id").asString
//        val issueTypeId = args.select("issue_type_id").asString
//        val summary = args.select("summary").asString
//
//        if (projectId.isEmpty || issueTypeId.isEmpty || summary.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for issue creation",
//            Some(Json.obj("required" -> Json.arr("project_id", "issue_type_id", "summary"))),
//            None
//          )))
//        } else {
//          val fields = Json.obj(
//            "project" -> Json.obj("key" -> projectId),
//            "issuetype" -> Json.obj("id" -> issueTypeId),
//            "summary" -> summary
//          ) ++ {
//            val description = args.select("description")
//              .asOpt[String]
//              .map(d => Json.obj("description" -> d))
//              .getOrElse(Json.obj())
//
//            val assigneeId = args.select("assignee_id")
//              .asOpt[String]
//              .map(a => Json.obj("assignee" -> Json.obj("id" -> a)))
//              .getOrElse(Json.obj())
////            val priorityId = args.select("priority_id")
////              .asOpt[String]
////              .map(p => Json.obj("priority" -> Json.obj("id" -> p)))
////              .getOrElse(Json.obj())
//            val labels = args.select("labels")
//              .asOpt[JsArray]
//              .map(l => Json.obj("labels" -> l))
//              .getOrElse(Json.obj())
//
//            description ++ assigneeId ++ labels
//          }
//
//          val body = Json.obj("fields" -> fields)
//          println(body)
//          makeRequest("/rest/api/2/issue", "POST", Some(body))
//        }
//
//      case ("issue", "update") =>
//        val issueKey = args.select("issue_key").asString
//        if (issueKey.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for issue update",
//            Some(Json.obj("required" -> "issue_key", "operation" -> "update")),
//            None
//          )))
//        } else {
//          val fields = Json.obj() ++ {
//            val updates = Json.obj()
//            args.select("summary").asOpt[String].foreach(s => updates.asInstanceOf[JsObject] + ("summary" -> JsString(s)))
//            args.select("description").asOpt[String].foreach(d => updates.asInstanceOf[JsObject] + ("description" -> JsString(d)))
//            args.select("assignee_id").asOpt[String].foreach(a => updates.asInstanceOf[JsObject] + ("assignee" -> Json.obj("id" -> a)))
//            args.select("priority_id").asOpt[String].foreach(p => updates.asInstanceOf[JsObject] + ("priority" -> Json.obj("id" -> p)))
//            args.select("labels").asOpt[JsArray].foreach(l => updates.asInstanceOf[JsObject] + ("labels" -> l))
//            updates
//          }
//
//          val body = Json.obj("fields" -> fields)
//          makeRequest(s"/rest/api/2/issue/$issueKey", "PUT", Some(body))
//        }
//
//      case ("issue", "get") =>
//        val issueKey = args.select("issue_key").asString
//        if (issueKey.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for issue retrieval",
//            Some(Json.obj("required" -> "issue_key", "operation" -> "get")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/2/issue/$issueKey")
//        }
//
//      case ("issue", "getAll") =>
//        val jql = args.select("jql").asOpt[String].getOrElse("created >= \"1970-01-01\"")
//        val maxResults = args.select("max_results").asOpt[Int].getOrElse(50)
//        val body = Json.obj(
//          "jql" -> jql,
//          "maxResults" -> maxResults,
//          "fields" -> Json.arr("*navigable")
//        )
//        makeRequest("/rest/api/2/search", "POST", Some(body))
//
//      case ("issue", "delete") =>
//        val issueKey = args.select("issue_key").asString
//        if (issueKey.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for issue deletion",
//            Some(Json.obj("required" -> "issue_key", "operation" -> "delete")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/2/issue/$issueKey", "DELETE")
//        }
//
//      // Issue Comment operations
//      case ("issueComment", "create") =>
//        val issueKey = args.select("issue_key").asString
//        val comment = args.select("comment").asString
//        if (issueKey.isEmpty || comment.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for comment creation",
//            Some(Json.obj("required" -> Json.arr("issue_key", "comment"))),
//            None
//          )))
//        } else {
//          val body = Json.obj(
//            "body" -> Json.obj(
//              "type" -> "doc",
//              "version" -> 1,
//              "content" -> Json.arr(
//                Json.obj(
//                  "type" -> "paragraph",
//                  "content" -> Json.arr(
//                    Json.obj("type" -> "text", "text" -> comment)
//                  )
//                )
//              )
//            )
//          )
//          makeRequest(s"/rest/api/3/issue/$issueKey/comment", "POST", Some(body))
//        }
//
//      case ("issueComment", "get") =>
//        val issueKey = args.select("issue_key").asString
//        val commentId = args.select("comment_id").asString
//        if (issueKey.isEmpty || commentId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for comment retrieval",
//            Some(Json.obj("required" -> Json.arr("issue_key", "comment_id"))),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/issue/$issueKey/comment/$commentId")
//        }
//
//      case ("issueComment", "getAll") =>
//        val issueKey = args.select("issue_key").asString
//        if (issueKey.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for comment retrieval",
//            Some(Json.obj("required" -> "issue_key")),
//            None
//          )))
//        } else {
//          val maxResults = args.select("max_results").asOpt[Int].getOrElse(50)
//          makeRequest(s"/rest/api/3/issue/$issueKey/comment?maxResults=$maxResults")
//        }
//
//      case ("issueComment", "update") =>
//        val issueKey = args.select("issue_key").asString
//        val commentId = args.select("comment_id").asString
//        val comment = args.select("comment").asString
//        if (issueKey.isEmpty || commentId.isEmpty || comment.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for comment update",
//            Some(Json.obj("required" -> Json.arr("issue_key", "comment_id", "comment"))),
//            None
//          )))
//        } else {
//          val body = Json.obj(
//            "body" -> Json.obj(
//              "type" -> "doc",
//              "version" -> 1,
//              "content" -> Json.arr(
//                Json.obj(
//                  "type" -> "paragraph",
//                  "content" -> Json.arr(
//                    Json.obj("type" -> "text", "text" -> comment)
//                  )
//                )
//              )
//            )
//          )
//          makeRequest(s"/rest/api/3/issue/$issueKey/comment/$commentId", "PUT", Some(body))
//        }
//
//      case ("issueComment", "delete") =>
//        val issueKey = args.select("issue_key").asString
//        val commentId = args.select("comment_id").asString
//        if (issueKey.isEmpty || commentId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for comment deletion",
//            Some(Json.obj("required" -> Json.arr("issue_key", "comment_id"))),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/issue/$issueKey/comment/$commentId", "DELETE")
//        }
//
//      // User operations
//      case ("user", "get") =>
//        val accountId = args.select("account_id").asString
//        if (accountId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for user retrieval",
//            Some(Json.obj("required" -> "account_id")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/user?accountId=$accountId")
//        }
//
//      case ("user", "create") =>
//        val emailAddress = args.select("email_address").asString
//        val displayName = args.select("display_name").asString
//        if (emailAddress.isEmpty || displayName.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required fields for user creation",
//            Some(Json.obj("required" -> Json.arr("email_address", "display_name"))),
//            None
//          )))
//        } else {
//          val body = Json.obj(
//            "emailAddress" -> emailAddress,
//            "displayName" -> displayName
//          )
//          makeRequest("/rest/api/3/user", "POST", Some(body))
//        }
//
//      case ("user", "delete") =>
//        val accountId = args.select("account_id").asString
//        if (accountId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for user deletion",
//            Some(Json.obj("required" -> "account_id")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/user?accountId=$accountId", "DELETE")
//        }
//
//      // Issue Attachment operations
//      case ("issueAttachment", "get") =>
//        val attachmentId = args.select("attachment_id").asString
//        if (attachmentId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for attachment retrieval",
//            Some(Json.obj("required" -> "attachment_id")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/attachment/$attachmentId")
//        }
//
//      case ("issueAttachment", "getAll") =>
//        val issueKey = args.select("issue_key").asString
//        if (issueKey.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for attachment retrieval",
//            Some(Json.obj("required" -> "issue_key")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/2/issue/$issueKey?fields=attachment").map {
//            case Right(response) =>
//              (response \ "fields" \ "attachment").asOpt[JsArray] match {
//                case Some(attachments) => Right(attachments)
//                case None => Right(Json.arr())
//              }
//            case Left(error) => Left(error)
//          }
//        }
//
//      case ("issueAttachment", "delete") =>
//        val attachmentId = args.select("attachment_id").asString
//        if (attachmentId.isEmpty) {
//          Future.successful(Left(WorkflowError(
//            "Missing required field for attachment deletion",
//            Some(Json.obj("required" -> "attachment_id")),
//            None
//          )))
//        } else {
//          makeRequest(s"/rest/api/3/attachment/$attachmentId", "DELETE")
//        }
//
//      case _ =>
//        Future.successful(Left(WorkflowError(
//          s"Unsupported resource or operation",
//          Some(Json.obj("resource" -> resource, "operation" -> operation)),
//          None
//        )))
//    }
//  }
//}

case class WorkflowEmitEvent(
    payload: JsObject,
    env: Env
) extends AnalyticEvent {

  val `@id`: String                 = env.snowflakeGenerator.nextIdStr()
  val `@timestamp`: DateTime        = DateTime.now()
  val fromOrigin: Option[String]    = None
  val fromUserAgent: Option[String] = None
  val `@type`: String               = "WorkflowEmitEvent"
  val `@service`: String            = "Otoroshi"
  val `@serviceId`: String          = ""

  override def toJson(using _env: Env): JsValue = {
    Json.obj(
      "@id"        -> `@id`,
      "@timestamp" -> play.api.libs.json.JodaWrites.JodaDateTimeNumberWrites.writes(`@timestamp`),
      "@type"      -> "WorkflowEmitEvent",
      "@product"   -> _env.eventsName,
      "@serviceId" -> "",
      "@service"   -> "Otoroshi",
      "@env"       -> env.env
    ) ++ payload
  }
}
