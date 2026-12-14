package otoroshi.models

import org.apache.pekko.stream.scaladsl.{Sink, Source}
import play.api.libs.ws.WSBodyWritables.given
import com.google.common.hash.Hashing
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.events.Exporters.*
import otoroshi.events.*
import io.vertx.pgclient.PgConnectOptions
import otoroshi.next.models.NgTlsConfig
import otoroshi.next.plugins.api.NgPluginCategory
import otoroshi.next.utils.JsonHelpers
import otoroshi.next.workflow.{Node, WorkflowAdminExtension}
import otoroshi.script.*
import otoroshi.storage.drivers.inmemory.S3Configuration
import otoroshi.utils.TypedMap
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.pg.PgClientOptions
import otoroshi.utils.mailer.*
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.WSCookie

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

trait Exporter {
  def toJson: JsValue
}

case object NoneExporter extends Exporter {
  def toJson: JsValue = JsNull
}
object Exporter {}

case class DataExporterConfigFiltering(include: Seq[JsObject] = Seq.empty, exclude: Seq[JsObject] = Seq.empty)

case class CustomDataExporterRefConfig(kind: String, ref: String, config: JsObject = Json.obj()) {
  def json: JsValue = CustomDataExporterRefConfig.format.writes(this)
}

object CustomDataExporterRefConfig {
  val format: Format[CustomDataExporterRefConfig] = new Format[CustomDataExporterRefConfig] {
    override def reads(json: JsValue): JsResult[CustomDataExporterRefConfig] = Try {
      CustomDataExporterRefConfig(
        kind = json.select("kind").asOptString.map(_.toLowerCase).getOrElse("plugin"),
        ref = json.select("ref").asOptString.getOrElse(""),
        config = json.select("config").asOpt[JsObject].getOrElse(Json.obj())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: CustomDataExporterRefConfig): JsValue             = Json.obj(
      "kind"   -> o.kind,
      "ref"    -> o.ref,
      "config" -> o.config
    )
  }
}

case class FileSettings(path: String, maxNumberOfFile: Option[Int], maxFileSize: Long = 10L * 1024L * 1024L)
    extends Exporter {
  override def toJson: JsValue =
    Json.obj(
      "path"            -> path,
      "maxFileSize"     -> maxFileSize,
      "maxNumberOfFile" -> maxNumberOfFile.map(n => JsNumber(n)).getOrElse(JsNull).asValue
    )
}

case class S3ExporterSettings(
    maxFileSize: Long = 10L * 1024L * 1024L,
    maxNumberOfFile: Option[Int],
    config: S3Configuration
) extends Exporter {
  override def toJson: JsValue = config.json.asObject ++ Json.obj(
    "maxFileSize"     -> maxFileSize,
    "maxNumberOfFile" -> maxNumberOfFile.map(n => JsNumber(n)).getOrElse(JsNull).asValue
  )
}

object S3ExporterSettings {
  val format = new Format[S3ExporterSettings] {
    override def reads(json: JsValue): JsResult[S3ExporterSettings] = Try {
      S3ExporterSettings(
        maxFileSize = json.select("maxFileSize").asOpt[Long].getOrElse(10L * 1024L * 1024L),
        maxNumberOfFile = json.select("maxNumberOfFile").asOpt[Int].filter(_ > 0),
        config = S3Configuration.format.reads(json).get
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: S3ExporterSettings): JsValue             = o.toJson
  }
}

case class GoReplayFileSettings(
    path: String,
    maxFileSize: Long = 10L * 1024L * 1024L,
    captureRequests: Boolean,
    captureResponses: Boolean,
    preferBackendRequest: Boolean,
    preferBackendResponse: Boolean,
    methods: Seq[String]
) extends Exporter {
  override def toJson: JsValue =
    Json.obj(
      "path"                  -> path,
      "maxFileSize"           -> maxFileSize,
      "captureRequests"       -> captureRequests,
      "captureResponses"      -> captureResponses,
      "preferBackendRequest"  -> preferBackendRequest,
      "preferBackendResponse" -> preferBackendResponse,
      "methods"               -> JsArray(methods.map(JsString.apply))
    )
}

case class GoReplayS3Settings(
    s3: S3Configuration,
    maxFileSize: Long = 10L * 1024L * 1024L,
    captureRequests: Boolean,
    captureResponses: Boolean,
    preferBackendRequest: Boolean,
    preferBackendResponse: Boolean,
    methods: Seq[String]
) extends Exporter {
  override def toJson: JsValue =
    Json.obj(
      "s3"                    -> s3.json,
      "maxFileSize"           -> maxFileSize,
      "captureRequests"       -> captureRequests,
      "captureResponses"      -> captureResponses,
      "preferBackendRequest"  -> preferBackendRequest,
      "preferBackendResponse" -> preferBackendResponse,
      "methods"               -> JsArray(methods.map(JsString.apply))
    )
}

object HttpCallSettings {
  val format = new Format[HttpCallSettings] {
    override def reads(json: JsValue): JsResult[HttpCallSettings] = Try {
      HttpCallSettings(
        url = json.select("url").asString,
        method = json.select("method").asOpt[String].getOrElse("GET"),
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        cookies = json
          .select("cookies")
          .asOpt[Seq[JsObject]]
          .map(_.map(o => JsonHelpers.cookieFromJson(o)))
          .getOrElse(Seq.empty).toSeq,
        body = json.select("body").asOptString.getOrElse(""),
        timeout = json.select("timeout").asOptLong.map(_.millis).getOrElse(60.seconds),
        tlsConfig = json
          .select("tls_config")
          .asOpt[JsObject]
          .flatMap(v => NgTlsConfig.format.reads(v).asOpt)
          .getOrElse(NgTlsConfig())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: HttpCallSettings): JsValue             = o.toJson
  }
}

case class HttpCallSettings(
    url: String,
    method: String,
    headers: Map[String, String],
    cookies: Seq[WSCookie],
    body: String,
    timeout: FiniteDuration,
    tlsConfig: NgTlsConfig
) extends Exporter {

  override def toJson: JsValue = {
    Json.obj(
      "url"        -> url,
      "method"     -> method,
      "headers"    -> headers,
      "cookies"    -> JsArray(cookies.map(c => JsonHelpers.wsCookieToJson(c))),
      "body"       -> body,
      "timeout"    -> timeout.toMillis,
      "tls_config" -> tlsConfig.json
    )
  }

  def call(events: Seq[JsValue], config: DataExporterConfig, globalConfig: GlobalConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[ExportResult] = {
    val finalBody = body
      .applyOnIf(body.contains("${now_str}")) { str =>
        str.replace("${now_str}", DateTime.now.toString)
      }
      .applyOnIf(body.contains("${now}")) { str =>
        str.replace("${now}", System.currentTimeMillis.toString)
      }
      .applyOnIf(body.contains("${now_epoch}")) { str =>
        str.replace("${now_epoch}", scala.math.BigDecimal(System.currentTimeMillis.toDouble / 1000.0).toString)
      }
      .applyOnIf(body.contains("${events}")) { str =>
        str.replace("${events}", JsArray(events).stringify)
      }
      .applyOnIf(body.contains("${events.stringify}")) { str =>
        str.replace("${events.stringify}", JsArray(events).stringify)
      }
      .applyOnIf(body.contains("${events.prettify}")) { str =>
        str.replace("${events.prettify}", JsArray(events).prettify)
      }
      .applyOnIf(body.contains("${events.nd_stringify}")) { str =>
        str.replace("${events.nd_stringify}", events.map(_.stringify).mkString("\n\n"))
      }
      .applyOnIf(body.contains("${events.nd_prettify}")) { str =>
        str.replace("${events.nd_prettify}", events.map(_.prettify).mkString("\n\n"))
      }
      .applyOnIf(body.contains("${events.length}")) { str =>
        str.replace("${events.length}", events.length.toString)
      }
    env.MtlsWs
      .url(url, tlsConfig.legacy)
      .withRequestTimeout(timeout)
      .withMethod(method)
      .withHttpHeaders(headers.toSeq*)
      .withCookies(cookies*)
      .withBody(finalBody)
      .execute()
      .map { resp =>
        val status = resp.status
        if (resp.status > 199 && resp.status < 300) {
          ExportResult.ExportResultSuccess
        } else {
          ExportResult.ExportResultFailure(s"bad status code: ${status} - ${resp.body}")
        }
      }
      .recover { case t: Throwable =>
        ExportResult.ExportResultFailure(s"caught exception on http call: ${t.getMessage}")
      }
  }
}

object SplunkCallSettings {
  val format = new Format[SplunkCallSettings] {
    override def reads(json: JsValue): JsResult[SplunkCallSettings] = Try {
      SplunkCallSettings(
        url = json.select("url").asString,
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        timeout = json.select("timeout").asOptLong.map(_.millis).getOrElse(60.seconds),
        token = json.select("token").asOptString,
        index = json.select("index").asOptString,
        fields = json.select("fields").asOpt[Map[String, String]].getOrElse(Map.empty),
        // sourceType is the key this format used to write
        sourceType = json.select("source_type").asOptString.orElse(json.select("sourceType").asOptString),
        tlsConfig = json
          .select("tls_config")
          .asOpt[JsObject]
          .flatMap(v => NgTlsConfig.format.reads(v).asOpt)
          .getOrElse(NgTlsConfig())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: SplunkCallSettings): JsValue             = o.toJson
  }
}

case class SplunkCallSettings(
    url: String,
    headers: Map[String, String],
    token: Option[String],
    sourceType: Option[String],
    index: Option[String],
    fields: Map[String, String],
    timeout: FiniteDuration,
    tlsConfig: NgTlsConfig
) extends Exporter {

  override def toJson: JsValue = {
    Json
      .obj(
        "token"      -> token,
        "url"        -> url,
        "headers"    -> headers,
        "timeout"    -> timeout.toMillis,
        "tls_config" -> tlsConfig.json
      )
      .applyOnWithOpt(token) { case (obj, token) =>
        obj ++ Json.obj("token" -> token)
      }
      .applyOnWithOpt(sourceType) { case (obj, sourceType) =>
        obj ++ Json.obj("source_type" -> sourceType)
      }
      .applyOnWithOpt(index) { case (obj, index) =>
        obj ++ Json.obj("index" -> index)
      }
      .applyOnIf(fields.nonEmpty) { obj =>
        obj ++ Json.obj("fields" -> fields)
      }
  }

  def call(events: Seq[JsValue], config: DataExporterConfig, globalConfig: GlobalConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[ExportResult] = {
    env.MtlsWs
      .url(url, tlsConfig.legacy)
      .withRequestTimeout(timeout)
      .withMethod("POST")
      .withHttpHeaders(headers.toSeq.applyOnWithOpt(token) { case (headers, token) =>
        headers :+ ("Authorization" -> s"Splunk ${token}")
      }*)
      .withBody(
        events
          .map { evt =>
            Json
              .obj(
                "time"       -> scala.math.BigDecimal(System.currentTimeMillis.toDouble / 1000.0).toString,
                "host"       -> env.clusterConfig.name,
                "source"     -> "otoroshi",
                "sourcetype" -> sourceType,
                "index"      -> index,
                "fields"     -> fields,
                "event"      -> evt
              )
              .prettify
          }
          .mkString("\n\n")
      )
      .execute()
      .map { resp =>
        val status = resp.status
        if (resp.status > 199 && resp.status < 300) {
          ExportResult.ExportResultSuccess
        } else {
          ExportResult.ExportResultFailure(s"bad status code: ${status} - ${resp.body}")
        }
      }
      .recover { case t: Throwable =>
        ExportResult.ExportResultFailure(s"caught exception on http call: ${t.getMessage}")
      }
  }
}

object DatadogCallSettings {
  val format = new Format[DatadogCallSettings] {
    override def reads(json: JsValue): JsResult[DatadogCallSettings] = Try {
      DatadogCallSettings(
        url = json.select("url").asOptString.getOrElse("https://http-intake.logs.datadoghq.eu/api/v2/logs"),
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        timeout = json.select("timeout").asOptLong.map(_.millis).getOrElse(60.seconds),
        token = json.select("token").asOptString,
        ddsource = json.select("ddsource").asOptString,
        ddtags = json.select("ddtags").asOptString,
        service = json.select("service").asOptString,
        hostname = json.select("hostname").asOptString,
        tlsConfig = json
          .select("tls_config")
          .asOpt[JsObject]
          .flatMap(v => NgTlsConfig.format.reads(v).asOpt)
          .getOrElse(NgTlsConfig())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: DatadogCallSettings): JsValue             = o.toJson
  }
}

case class DatadogCallSettings(
    url: String,
    headers: Map[String, String],
    token: Option[String],
    ddsource: Option[String],
    ddtags: Option[String],
    service: Option[String],
    hostname: Option[String],
    timeout: FiniteDuration,
    tlsConfig: NgTlsConfig
) extends Exporter {

  override def toJson: JsValue = {
    Json
      .obj(
        "token"      -> token,
        "url"        -> url,
        "headers"    -> headers,
        "timeout"    -> timeout.toMillis,
        "tls_config" -> tlsConfig.json
      )
      .applyOnWithOpt(token) { case (obj, token) =>
        obj ++ Json.obj("token" -> token)
      }
      .applyOnWithOpt(ddsource) { case (obj, ddsource) =>
        obj ++ Json.obj("ddsource" -> ddsource)
      }
      .applyOnWithOpt(ddtags) { case (obj, ddtags) =>
        obj ++ Json.obj("ddtags" -> ddtags)
      }
      .applyOnWithOpt(service) { case (obj, service) =>
        obj ++ Json.obj("service" -> service)
      }
      .applyOnWithOpt(hostname) { case (obj, hostname) =>
        obj ++ Json.obj("hostname" -> hostname)
      }
  }

  def call(events: Seq[JsValue], config: DataExporterConfig, globalConfig: GlobalConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[ExportResult] = {
    env.MtlsWs
      .url(url, tlsConfig.legacy)
      .withRequestTimeout(timeout)
      .withMethod("POST")
      .withHttpHeaders(headers.toSeq.applyOnWithOpt(token) { case (headers, token) =>
        headers :+ ("DD-API-KEY" -> token)
      }*)
      .withBody(
        JsArray(
          events
            .map { evt =>
              Json
                .obj(
                  //"time"       -> scala.math.BigDecimal(System.currentTimeMillis.toDouble / 1000.0).toString,
                  "hostname" -> hostname.getOrElse(env.clusterConfig.name).json,
                  "ddsource" -> ddsource.getOrElse("otoroshi").json,
                  "ddtags"   -> ddtags.getOrElse("").json,
                  "service"  -> service.orElse(evt.at("route.name").asOptString).getOrElse("--").json,
                  "message"  -> evt.stringify
                )
            }
        )
      )
      .execute()
      .map { resp =>
        val status = resp.status
        if (resp.status > 199 && resp.status < 300) {
          ExportResult.ExportResultSuccess
        } else {
          ExportResult.ExportResultFailure(s"bad status code: ${status} - ${resp.body}")
        }
      }
      .recover { case t: Throwable =>
        ExportResult.ExportResultFailure(s"caught exception on http call: ${t.getMessage}")
      }
  }
}

case class NewRelicCallSettings(
    url: String,
    headers: Map[String, String],
    token: Option[String],
    logtype: Option[String],
    service: Option[String],
    hostname: Option[String],
    timeout: FiniteDuration,
    tlsConfig: NgTlsConfig
) extends Exporter {

  override def toJson: JsValue = {
    Json
      .obj(
        "token"      -> token,
        "url"        -> url,
        "headers"    -> headers,
        "timeout"    -> timeout.toMillis,
        "tls_config" -> tlsConfig.json
      )
      .applyOnWithOpt(token) { case (obj, token) =>
        obj ++ Json.obj("token" -> token)
      }
      .applyOnWithOpt(logtype) { case (obj, logtype) =>
        obj ++ Json.obj("logtype" -> logtype)
      }
      .applyOnWithOpt(service) { case (obj, service) =>
        obj ++ Json.obj("service" -> service)
      }
      .applyOnWithOpt(hostname) { case (obj, hostname) =>
        obj ++ Json.obj("hostname" -> hostname)
      }
  }

  def call(events: Seq[JsValue], config: DataExporterConfig, globalConfig: GlobalConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[ExportResult] = {
    env.MtlsWs
      .url(url, tlsConfig.legacy)
      .withRequestTimeout(timeout)
      .withMethod("POST")
      .withHttpHeaders(headers.toSeq.applyOnWithOpt(token) { case (headers, token) =>
        headers :+ ("Api-Key" -> token)
      }*)
      .withBody(
        JsArray(
          events
            .map { evt =>
              Json.obj(
                "common" -> Json.obj(
                  "service"  -> service.getOrElse("otoroshi").json,
                  "logtype"  -> logtype.orElse(evt.select("@type").asOptString).getOrElse("accesslogs").json,
                  "hostname" -> hostname.orElse(evt.at("to.host").asOptString).getOrElse("--").json
                ),
                "logs"   -> Json.obj(
                  "timestamp" -> (System.currentTimeMillis() / 1000).json,
                  "message"   -> evt.stringify
                )
              )
            }
        )
      )
      .execute()
      .map { resp =>
        val status = resp.status
        if (resp.status > 199 && resp.status < 300) {
          ExportResult.ExportResultSuccess
        } else {
          ExportResult.ExportResultFailure(s"bad status code: ${status} - ${resp.body}")
        }
      }
      .recover { case t: Throwable =>
        ExportResult.ExportResultFailure(s"caught exception on http call: ${t.getMessage}")
      }
  }
}

object NewRelicCallSettings {
  val format = new Format[NewRelicCallSettings] {
    override def reads(json: JsValue): JsResult[NewRelicCallSettings] = Try {
      NewRelicCallSettings(
        url = json.select("url").asOptString.getOrElse("https://log-api.eu.newrelic.com/log/v1"),
        headers = json.select("headers").asOpt[Map[String, String]].getOrElse(Map.empty),
        timeout = json.select("timeout").asOptLong.map(_.millis).getOrElse(60.seconds),
        token = json.select("token").asOptString,
        logtype = json.select("logtype").asOptString,
        service = json.select("service").asOptString,
        hostname = json.select("hostname").asOptString,
        tlsConfig = json
          .select("tls_config")
          .asOpt[JsObject]
          .flatMap(v => NgTlsConfig.format.reads(v).asOpt)
          .getOrElse(NgTlsConfig())
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: NewRelicCallSettings): JsValue             = o.toJson
  }
}

object WorkflowCallSettings {
  val format = new Format[WorkflowCallSettings] {
    override def reads(json: JsValue): JsResult[WorkflowCallSettings] = Try {
      WorkflowCallSettings(
        ref = json.select("ref").asOptString.getOrElse("")
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(e) => JsSuccess(e)
    }
    override def writes(o: WorkflowCallSettings): JsValue             = o.toJson
  }
}

case class WorkflowCallSettings(ref: String) extends Exporter {

  override def toJson: JsValue = {
    Json.obj(
      "ref" -> ref
    )
  }

  def call(events: Seq[JsValue], config: DataExporterConfig, globalConfig: GlobalConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[ExportResult] = {
    val extension = env.adminExtensions.extension[WorkflowAdminExtension].get
    extension.workflow(ref) match {
      case None           => ExportResult.ExportResultFailure(s"workflow '${ref}' not found").vfuture
      case Some(workflow) => {
        extension.engine
          .run(
            ref,
            Node.from(workflow.config),
            Json.obj("events" -> events, "config" -> config.json),
            TypedMap.empty,
            workflow.functions
          )
          .map { result =>
            if (result.hasError) {
              ExportResult.ExportResultFailure(result.error.get.json.stringify)
            } else {
              ExportResult.ExportResultSuccess
            }
          }
      }
    }
  }
}

case class ExporterRef(ref: String, config: JsValue) extends Exporter {
  override def toJson: JsValue =
    Json.obj(
      "ref"    -> ref,
      "config" -> config
    )
}

case class ConsoleSettings() extends Exporter {
  override def toJson: JsValue = Json.obj()
}

case class MetricsSettings(labels: Map[String, String] = Map()) extends Exporter {
  override def toJson: JsValue =
    Json.obj(
      "labels" -> labels
    )
}

case class TCPExporterSettings(
    host: String,
    port: Int,
    unixSocket: Boolean,
    connectTimeout: FiniteDuration,
    tls: NgTlsConfig
) extends Exporter {
  override def toJson: JsValue = TCPExporterSettings.format.writes(this)
}

object TCPExporterSettings {
  val format = new Format[TCPExporterSettings] {
    override def reads(json: JsValue): JsResult[TCPExporterSettings] = Try {
      TCPExporterSettings(
        host = json.select("host").asOptString.getOrElse("127.0.0.1"),
        port = json.select("port").asOptInt.getOrElse(6514),
        unixSocket = json.select("unix_socket").asOptBoolean.getOrElse(false),
        connectTimeout = json.select("connect_timeout").asOptLong.getOrElse(10000L).millis,
        tls = json
          .select("tls")
          .asOpt[JsObject]
          .flatMap(o => NgTlsConfig.format.reads(o).asOpt)
          .getOrElse(NgTlsConfig.default)
      )
    } match {
      case Failure(e) =>
        e.printStackTrace()
        JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: TCPExporterSettings): JsValue = Json.obj(
      "host"            -> o.host,
      "port"            -> o.port,
      "unix_socket"     -> o.unixSocket,
      "connect_timeout" -> o.connectTimeout.toMillis,
      "tls"             -> o.tls.json
    )
  }
}

case class UDPExporterSettings(host: String, port: Int, unixSocket: Boolean, connectTimeout: FiniteDuration)
    extends Exporter {
  override def toJson: JsValue = UDPExporterSettings.format.writes(this)
}

object UDPExporterSettings {
  val format = new Format[UDPExporterSettings] {
    override def reads(json: JsValue): JsResult[UDPExporterSettings] = Try {
      UDPExporterSettings(
        host = json.select("host").asOptString.getOrElse("127.0.0.1"),
        port = json.select("port").asOptInt.getOrElse(514),
        unixSocket = json.select("unix_socket").asOptBoolean.getOrElse(false),
        connectTimeout = json.select("connect_timeout").asOptLong.getOrElse(10000L).millis
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: UDPExporterSettings): JsValue = Json.obj(
      "host"            -> o.host,
      "port"            -> o.port,
      "unix_socket"     -> o.unixSocket,
      "connect_timeout" -> o.connectTimeout.toMillis
    )
  }
}

case class SyslogExporterSettings(
    tcp: Boolean,
    udp: Boolean,
    host: String,
    port: Int,
    unixSocket: Boolean,
    connectTimeout: FiniteDuration,
    tls: NgTlsConfig
) extends Exporter {
  override def toJson: JsValue = SyslogExporterSettings.format.writes(this)
}

object SyslogExporterSettings {
  val format = new Format[SyslogExporterSettings] {
    override def reads(json: JsValue): JsResult[SyslogExporterSettings] = Try {
      SyslogExporterSettings(
        tcp = json.select("tcp").asOptBoolean.getOrElse(false),
        udp = json.select("udp").asOptBoolean.getOrElse(true),
        host = json.select("host").asOptString.getOrElse("/var/run/syslog"),
        port = json.select("port").asOptInt.getOrElse(514),
        unixSocket = json.select("unix_socket").asOptBoolean.getOrElse(true),
        connectTimeout = json.select("connect_timeout").asOptLong.getOrElse(10000L).millis,
        tls = json
          .select("tls")
          .asOpt[JsObject]
          .flatMap(o => NgTlsConfig.format.reads(o).asOpt)
          .getOrElse(NgTlsConfig.default)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: SyslogExporterSettings): JsValue = Json.obj(
      "tcp"             -> o.tcp,
      "udp"             -> o.udp,
      "host"            -> o.host,
      "port"            -> o.port,
      "unix_socket"     -> o.unixSocket,
      "connect_timeout" -> o.connectTimeout.toMillis,
      "tls"             -> o.tls.json
    )
  }
}

case class JMSExporterSettings(
    url: String,
    name: String,
    topic: Boolean,
    username: Option[String],
    password: Option[String]
) extends Exporter {
  override def toJson: JsValue = JMSExporterSettings.format.writes(this)
}

object JMSExporterSettings {
  val format = new Format[JMSExporterSettings] {
    override def reads(json: JsValue): JsResult[JMSExporterSettings] = Try {
      JMSExporterSettings(
        url = json.select("url").asOptString.getOrElse("tcp://localhost:61616"),
        name = json.select("name").asOptString.getOrElse("otoroshi-events"),
        topic = json.select("topic").asOptBoolean.getOrElse(true),
        username = json.select("username").asOptString.filterNot(_.isEmpty).filterNot(_.isBlank),
        password = json.select("password").asOptString.filterNot(_.isEmpty).filterNot(_.isBlank)
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: JMSExporterSettings): JsValue = Json.obj(
      "url"      -> o.url,
      "name"     -> o.name,
      "topic"    -> o.topic,
      "username" -> o.username.map(_.json).getOrElse(JsNull).asValue,
      "password" -> o.password.map(_.json).getOrElse(JsNull).asValue
    )
  }
}

case class PostgresExporterSettings(
    uri: Option[String] = None,
    host: String = "localhost",
    port: Int = 5432,
    database: String = "otoroshi",
    user: String = "otoroshi",
    password: String = "otoroshi",
    schema: String = "otoroshi",
    table: String = "otoroshi_events",
    poolSize: Int = 5,
    ssl: Boolean = false,
    retentionDays: Int = 0,
    sslMode: String = PgClientOptions.DefaultSslMode,
    mtlsConfig: MtlsConfig = MtlsConfig()
) extends Exporter {

  // the constructor and the copy of the settings before the tls settings, for the code compiled against them: a default
  // value is resolved where the code is compiled, so a new field changes the signature of the generated ones. A copy
  // written by hand replaces the generated one, so the full copy is written too
  def this(
      uri: Option[String],
      host: String,
      port: Int,
      database: String,
      user: String,
      password: String,
      schema: String,
      table: String,
      poolSize: Int,
      ssl: Boolean,
      retentionDays: Int
  ) = this(
    uri,
    host,
    port,
    database,
    user,
    password,
    schema,
    table,
    poolSize,
    ssl,
    retentionDays,
    PgClientOptions.DefaultSslMode,
    MtlsConfig()
  )

  def copy(
      uri: Option[String],
      host: String,
      port: Int,
      database: String,
      user: String,
      password: String,
      schema: String,
      table: String,
      poolSize: Int,
      ssl: Boolean,
      retentionDays: Int
  ): PostgresExporterSettings =
    new PostgresExporterSettings(
      uri,
      host,
      port,
      database,
      user,
      password,
      schema,
      table,
      poolSize,
      ssl,
      retentionDays,
      sslMode,
      mtlsConfig
    )

  def copy(
      uri: Option[String] = this.uri,
      host: String = this.host,
      port: Int = this.port,
      database: String = this.database,
      user: String = this.user,
      password: String = this.password,
      schema: String = this.schema,
      table: String = this.table,
      poolSize: Int = this.poolSize,
      ssl: Boolean = this.ssl,
      retentionDays: Int = this.retentionDays,
      sslMode: String = this.sslMode,
      mtlsConfig: MtlsConfig = this.mtlsConfig
  ): PostgresExporterSettings =
    new PostgresExporterSettings(
      uri,
      host,
      port,
      database,
      user,
      password,
      schema,
      table,
      poolSize,
      ssl,
      retentionDays,
      sslMode,
      mtlsConfig
    )

  override def toJson: JsValue = PostgresExporterSettings.format.writes(this)

  /** the connect options of every pool opened on that database */
  def connectOptions(using env: Env): PgConnectOptions =
    PgClientOptions(uri, host, port, database, user, password, ssl, sslMode, mtlsConfig)
}

object PostgresExporterSettings {

  // the apply of the settings before the tls settings, for the code compiled against it
  def apply(
      uri: Option[String],
      host: String,
      port: Int,
      database: String,
      user: String,
      password: String,
      schema: String,
      table: String,
      poolSize: Int,
      ssl: Boolean,
      retentionDays: Int
  ): PostgresExporterSettings =
    new PostgresExporterSettings(uri, host, port, database, user, password, schema, table, poolSize, ssl, retentionDays)

  val format = new Format[PostgresExporterSettings] {
    override def reads(json: JsValue): JsResult[PostgresExporterSettings] = Try {
      PostgresExporterSettings(
        uri = json.select("uri").asOptString.filterNot(_.isEmpty),
        host = json.select("host").asOptString.getOrElse("localhost"),
        port = json.select("port").asOptInt.getOrElse(5432),
        database = json.select("database").asOptString.getOrElse("otoroshi"),
        user = json.select("user").asOptString.getOrElse("otoroshi"),
        password = json.select("password").asOptString.getOrElse("otoroshi"),
        schema = json.select("schema").asOptString.getOrElse("otoroshi"),
        table = json.select("table").asOptString.getOrElse("otoroshi_events"),
        poolSize = json.select("pool_size").asOptInt.getOrElse(5),
        ssl = json.select("ssl").asOptBoolean.getOrElse(false),
        retentionDays = json.select("retention_days").asOptInt.getOrElse(0),
        sslMode = PgClientOptions.readSslMode(json.select("ssl_mode").asOptString),
        mtlsConfig = MtlsConfig.read(json.select("mtlsConfig").asOpt[JsValue])
      )
    } match {
      case Failure(e) => JsError(e.getMessage)
      case Success(s) => JsSuccess(s)
    }

    override def writes(o: PostgresExporterSettings): JsValue = Json.obj(
      "uri"            -> o.uri.map(v => JsString(v)).getOrElse(JsNull).asValue,
      "host"           -> o.host,
      "port"           -> o.port,
      "database"       -> o.database,
      "user"           -> o.user,
      "password"       -> o.password,
      "schema"         -> o.schema,
      "table"          -> o.table,
      "pool_size"      -> o.poolSize,
      "ssl"            -> o.ssl,
      "ssl_mode"       -> o.sslMode,
      "mtlsConfig"     -> o.mtlsConfig.json,
      "retention_days" -> o.retentionDays
    )
  }
}

object DataExporterConfig {

  import scala.concurrent.duration.*

  private val log = Logger("otoroshi-data-exporter-config")

  def fromJsons(value: JsValue): DataExporterConfig =
    try {
      format.reads(value).get
    } catch {
      case e: Throwable => {
        log.error(s"Try to deserialize ${Json.prettyPrint(value)}")
        throw e
      }
    }

  val format = new Format[DataExporterConfig] {
    override def writes(o: DataExporterConfig): JsValue = {
      o.location.jsonWithKey ++ Json.obj(
        "type"            -> o.typ.name,
        "enabled"         -> o.enabled,
        "id"              -> o.id,
        "name"            -> o.name,
        "desc"            -> o.desc,
        "metadata"        -> o.metadata,
        "tags"            -> JsArray(o.tags.map(JsString.apply)),
        "bufferSize"      -> o.bufferSize,
        "jsonWorkers"     -> o.jsonWorkers,
        "sendWorkers"     -> o.sendWorkers,
        "groupSize"       -> o.groupSize,
        "groupDuration"   -> o.groupDuration.toMillis,
        "projection"      -> o.projection,
        "filtering"       -> Json.obj(
          "include" -> JsArray(o.filtering.include),
          "exclude" -> JsArray(o.filtering.exclude)
        ),
        "customFilter"    -> o.customFilter.map(_.json).getOrElse(JsNull).asValue,
        "customTransform" -> o.customTransform.map(_.json).getOrElse(JsNull).asValue,
        "config"          -> o.config.toJson
      )
    }
    override def reads(json: JsValue): JsResult[DataExporterConfig] = {
      val expType = (json \ "type").as[String]
      Try {
        DataExporterConfig(
          typ = DataExporterConfigType.parse((json \ "type").as[String]),
          location = EntityLocation.readFromKey(json),
          enabled = (json \ "enabled").asOpt[Boolean].getOrElse(false),
          id = (json \ "id").as[String],
          name = (json \ "name").as[String],
          desc = (json \ "desc").asOpt[String].getOrElse("--"),
          metadata = (json \ "metadata").asOpt[Map[String, String]].getOrElse(Map.empty),
          tags = (json \ "tags").asOpt[Seq[String]].getOrElse(Seq.empty[String]).toSeq,
          bufferSize = (json \ "bufferSize").asOpt[Int].getOrElse(5000),
          jsonWorkers = (json \ "jsonWorkers").asOpt[Int].getOrElse(1),
          sendWorkers = (json \ "sendWorkers").asOpt[Int].getOrElse(5),
          groupSize = (json \ "groupSize").asOpt[Int].getOrElse(100),
          groupDuration = (json \ "groupDuration").asOpt[Int].map(_.millis).getOrElse(30.seconds),
          projection = (json \ "projection").asOpt[JsObject].getOrElse(Json.obj()),
          filtering = DataExporterConfigFiltering(
            include = (json \ "filtering" \ "include").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq,
            exclude = (json \ "filtering" \ "exclude").asOpt[Seq[JsObject]].getOrElse(Seq.empty).toSeq
          ),
          customFilter = (json \ "customFilter")
            .asOpt[JsObject]
            .flatMap(o => CustomDataExporterRefConfig.format.reads(o).asOpt)
            .filter(_.ref.trim.nonEmpty),
          customTransform = (json \ "customTransform")
            .asOpt[JsObject]
            .flatMap(o => CustomDataExporterRefConfig.format.reads(o).asOpt)
            .filter(_.ref.trim.nonEmpty),
          config = expType match {
            case "elastic"        => ElasticAnalyticsConfig.format.reads((json \ "config").as[JsObject]).get
            case "webhook"        => Webhook.format.reads((json \ "config").as[JsObject]).get
            case "http"           => HttpCallSettings.format.reads((json \ "config").as[JsObject]).get
            case "splunk"         => SplunkCallSettings.format.reads((json \ "config").as[JsObject]).get
            case "datadog"        => DatadogCallSettings.format.reads((json \ "config").as[JsObject]).get
            case "newrelic"       => NewRelicCallSettings.format.reads((json \ "config").as[JsObject]).get
            case "workflow"       => WorkflowCallSettings.format.reads((json \ "config").as[JsObject]).get
            case "kafka"          => KafkaConfig.format.reads((json \ "config").as[JsObject]).get
            case "pulsar"         => PulsarConfig.format.reads((json \ "config").as[JsObject]).get
            case "file"           =>
              FileSettings(
                path = (json \ "config" \ "path").as[String],
                maxNumberOfFile = (json \ "config" \ "maxNumberOfFile").asOpt[Int].filter(_ > 0),
                maxFileSize = (json \ "config" \ "maxFileSize").as[Long]
              )
            case "s3"             =>
              (json \ "config").as(using S3ExporterSettings.format)
            case "goreplays3"     =>
              GoReplayS3Settings(
                (json \ "config" \ "s3").as(using S3Configuration.format),
                (json \ "config" \ "maxFileSize").asOpt[Long].getOrElse(10L * 1024L * 1024L),
                (json \ "config" \ "captureRequests").asOpt[Boolean].getOrElse(true),
                (json \ "config" \ "captureResponses").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "preferBackendRequest").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "preferBackendResponse").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "methods").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
              )
            case "goreplayfile"   =>
              GoReplayFileSettings(
                (json \ "config" \ "path").as[String],
                (json \ "config" \ "maxFileSize").asOpt[Long].getOrElse(10L * 1024L * 1024L),
                (json \ "config" \ "captureRequests").asOpt[Boolean].getOrElse(true),
                (json \ "config" \ "captureResponses").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "preferBackendRequest").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "preferBackendResponse").asOpt[Boolean].getOrElse(false),
                (json \ "config" \ "methods").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq
              )
            case "mailer"         => MailerSettings.format.reads((json \ "config").as[JsObject]).get
            case "custom"         => ExporterRef((json \ "config" \ "ref").as[String], (json \ "config" \ "config").as[JsValue])
            case "console"        => ConsoleSettings()
            case "metrics"        => MetricsSettings((json \ "config" \ "labels").as[Map[String, String]])
            case "custommetrics"  => CustomMetricsSettings.format.reads((json \ "config").as[JsObject]).get
            case "wasm"           => WasmExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "otlp-metrics"   => OtlpMetricsExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "otlp-logs"      => OtlpLogsExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "tcp"            => TCPExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "udp"            => UDPExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "syslog"         => SyslogExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "jms"            => JMSExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "postgresql"     => PostgresExporterSettings.format.reads((json \ "config").as[JsObject]).get
            case "user-analytics" =>
              otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings.format
                .reads((json \ "config").as[JsObject])
                .get
            case v                => throw new RuntimeException(s"Bad config type: '${v}'")
          }
        )
      } match {
        case Failure(e) =>
          log.error(s"exporter type was: '${expType}' - ${json.prettify}")
          e.printStackTrace()
          JsError(e.getMessage)
        case Success(e) => JsSuccess(e)
      }
    }
  }
}

sealed trait DataExporterConfigType {
  def name: String
}

case object DataExporterConfigTypeTCP extends DataExporterConfigType {
  def name: String = "tcp"
}

case object DataExporterConfigTypeUDP extends DataExporterConfigType {
  def name: String = "udp"
}

case object DataExporterConfigTypeSyslog extends DataExporterConfigType {
  def name: String = "syslog"
}

case object DataExporterConfigTypeJMS extends DataExporterConfigType {
  def name: String = "jms"
}

case object DataExporterConfigTypeKafka extends DataExporterConfigType {
  def name: String = "kafka"
}

case object DataExporterConfigTypePulsar extends DataExporterConfigType {
  def name: String = "pulsar"
}

case object DataExporterConfigTypeElastic extends DataExporterConfigType {
  def name: String = "elastic"
}

case object DataExporterConfigTypeWebhook extends DataExporterConfigType {
  def name: String = "webhook"
}

case object DataExporterConfigTypeHttp extends DataExporterConfigType {
  def name: String = "http"
}

case object DataExporterConfigTypeSplunk extends DataExporterConfigType {
  def name: String = "splunk"
}

case object DataExporterConfigTypeDatadog extends DataExporterConfigType {
  def name: String = "datadog"
}

case object DataExporterConfigTypeNewRelic extends DataExporterConfigType {
  def name: String = "newrelic"
}

case object DataExporterConfigTypeWorkflow extends DataExporterConfigType {
  def name: String = "workflow"
}

case object DataExporterConfigTypeFile extends DataExporterConfigType {
  def name: String = "file"
}

case object DataExporterConfigTypeGoReplayFile extends DataExporterConfigType {
  def name: String = "goreplayfile"
}

case object DataExporterConfigTypeS3File extends DataExporterConfigType {
  def name: String = "s3"
}

case object DataExporterConfigTypeGoReplayS3 extends DataExporterConfigType {
  def name: String = "goreplays3"
}

case object DataExporterConfigTypeMailer extends DataExporterConfigType {
  def name: String = "mailer"
}

case object DataExporterConfigTypeCustom extends DataExporterConfigType {
  def name: String = "custom"
}

case object DataExporterConfigTypeNone extends DataExporterConfigType {
  def name: String = "none"
}

case object DataExporterConfigTypeConsole extends DataExporterConfigType {
  def name: String = "console"
}

case object DataExporterConfigTypeMetrics extends DataExporterConfigType {
  def name: String = "metrics"
}

case object DataExporterConfigTypeCustomMetrics extends DataExporterConfigType {
  def name: String = "custommetrics"
}

case object DataExporterConfigTypeWasm extends DataExporterConfigType {
  def name: String = "wasm"
}

case object DataExporterConfigTypeOtlpLogs extends DataExporterConfigType {
  def name: String = "otlp-logs"
}

case object DataExporterConfigTypeOtlpMetrics extends DataExporterConfigType {
  def name: String = "otlp-metrics"
}

case object DataExporterConfigTypePostgres extends DataExporterConfigType {
  def name: String = "postgresql"
}

case object DataExporterConfigTypeUserAnalytics extends DataExporterConfigType {
  def name: String = "user-analytics"
}

object DataExporterConfigType {

  val Kafka         = DataExporterConfigTypeKafka
  val Pulsar        = DataExporterConfigTypePulsar
  val Elastic       = DataExporterConfigTypeElastic
  val Webhook       = DataExporterConfigTypeWebhook
  val Http          = DataExporterConfigTypeHttp
  val Splunk        = DataExporterConfigTypeSplunk
  val Datadog       = DataExporterConfigTypeDatadog
  val NewRelic      = DataExporterConfigTypeNewRelic
  val Workflow      = DataExporterConfigTypeWorkflow
  val File          = DataExporterConfigTypeFile
  val GoReplayFile  = DataExporterConfigTypeGoReplayFile
  val GoReplayS3    = DataExporterConfigTypeGoReplayS3
  val S3File        = DataExporterConfigTypeS3File
  val Mailer        = DataExporterConfigTypeMailer
  val Custom        = DataExporterConfigTypeCustom
  val Console       = DataExporterConfigTypeConsole
  val Metrics       = DataExporterConfigTypeMetrics
  val CustomMetrics = DataExporterConfigTypeCustomMetrics
  val Wasm          = DataExporterConfigTypeWasm
  val OtlpMetrics   = DataExporterConfigTypeOtlpMetrics
  val OtlpLogs      = DataExporterConfigTypeOtlpLogs
  val None          = DataExporterConfigTypeNone
  val TCP           = DataExporterConfigTypeTCP
  val UDP           = DataExporterConfigTypeUDP
  val Syslog        = DataExporterConfigTypeSyslog
  val JMS           = DataExporterConfigTypeJMS
  val Postgres      = DataExporterConfigTypePostgres
  val UserAnalytics = DataExporterConfigTypeUserAnalytics

  def parse(str: String): DataExporterConfigType = {
    str.toLowerCase() match {
      case "kafka"          => Kafka
      case "pulsar"         => Pulsar
      case "elastic"        => Elastic
      case "webhook"        => Webhook
      case "http"           => Http
      case "workflow"       => Workflow
      case "splunk"         => Splunk
      case "datadog"        => Datadog
      case "newrelic"       => NewRelic
      case "file"           => File
      case "goreplayfile"   => GoReplayFile
      case "goreplays3"     => GoReplayS3
      case "s3"             => S3File
      case "mailer"         => Mailer
      case "none"           => None
      case "custom"         => Custom
      case "console"        => Console
      case "metrics"        => Metrics
      case "custommetrics"  => CustomMetrics
      case "wasm"           => Wasm
      case "otlp-metrics"   => OtlpMetrics
      case "otlp-logs"      => OtlpLogs
      case "tcp"            => TCP
      case "udp"            => UDP
      case "syslog"         => Syslog
      case "jms"            => JMS
      case "postgresql"     => Postgres
      case "user-analytics" => UserAnalytics
      case _                => None
    }
  }
}

case class DataExporterConfig(
    enabled: Boolean,
    typ: DataExporterConfigType,
    id: String,
    name: String,
    desc: String,
    metadata: Map[String, String] = Map.empty,
    tags: Seq[String] = Seq.empty,
    location: EntityLocation = EntityLocation(),
    bufferSize: Int = 5000,
    jsonWorkers: Int = 1,
    sendWorkers: Int = 5,
    groupSize: Int = 100,
    groupDuration: FiniteDuration = 30.seconds,
    filtering: DataExporterConfigFiltering,
    projection: JsObject,
    customFilter: Option[CustomDataExporterRefConfig] = None,
    customTransform: Option[CustomDataExporterRefConfig] = None,
    config: Exporter
) extends EntityLocationSupport {

  override def json: JsValue = DataExporterConfig.format.writes(this)

  override def internalId: String      = id
  def theDescription: String           = desc
  def theMetadata: Map[String, String] = metadata
  def theName: String                  = name
  def theTags: Seq[String]             = tags

  def save()(using ec: ExecutionContext, env: Env): Future[Boolean] = {
    env.datastores.dataExporterConfigDataStore.set(this)
  }

  def exporter()(using ec: ExecutionContext, env: Env): DataExporter = {
    config match {
      case c: KafkaConfig                                                    => new KafkaExporter(this)
      case c: PulsarConfig                                                   => new PulsarExporter(this)
      case c: ElasticAnalyticsConfig                                         => new ElasticExporter(this)
      case c: Webhook                                                        => new WebhookExporter(this)
      case c: HttpCallSettings                                               => new HttpCallExporter(this)
      case c: WorkflowCallSettings                                           => new WorkflowCallExporter(this)
      case c: DatadogCallSettings                                            => new DatadogCallExporter(this)
      case c: NewRelicCallSettings                                           => new NewRelicCallExporter(this)
      case c: SplunkCallSettings                                             => new SplunkCallExporter(this)
      case c: FileSettings                                                   => new FileAppenderExporter(this)
      case c: S3ExporterSettings                                             => new S3Exporter(this)
      case c: GoReplayFileSettings                                           => new GoReplayFileAppenderExporter(this)
      case c: GoReplayS3Settings                                             => new GoReplayS3Exporter(this)
      case c: NoneMailerSettings                                             => new GenericMailerExporter(this)
      case c: ConsoleMailerSettings                                          => new GenericMailerExporter(this)
      case c: MailjetSettings                                                => new GenericMailerExporter(this)
      case c: MailgunSettings                                                => new GenericMailerExporter(this)
      case c: SendgridSettings                                               => new GenericMailerExporter(this)
      case c: ScalewayTEMSettings                                            => new GenericMailerExporter(this)
      case c: MailPaceSettings                                               => new GenericMailerExporter(this)
      case c: GenericMailerSettings                                          => new GenericMailerExporter(this)
      case c: ExporterRef                                                    => new CustomExporter(this)
      case c: ConsoleSettings                                                => new ConsoleExporter(this)
      case c: MetricsSettings                                                => new MetricsExporter(this)
      case c: CustomMetricsSettings                                          => new CustomMetricsExporter(this)
      case c: WasmExporterSettings                                           => new WasmExporter(this)
      case c: OtlpMetricsExporterSettings                                    => new OtlpMetricsExporter(this)
      case c: OtlpLogsExporterSettings                                       => new OtlpLogExporter(this)
      case c: TCPExporterSettings                                            => new TCPExporter(this)
      case c: UDPExporterSettings                                            => new UDPExporter(this)
      case c: SyslogExporterSettings                                         => new SyslogExporter(this)
      case c: JMSExporterSettings                                            => new JMSExporter(this)
      case c: PostgresExporterSettings                                       => new PostgresExporter(this)
      case c: otoroshi.next.analytics.exporter.UserAnalyticsExporterSettings =>
        new otoroshi.next.analytics.exporter.UserAnalyticsExporter(this)
      case _                                                                 => throw new RuntimeException("unsupported exporter type")
    }
  }
}

object DataExporterConfigMigrationJob {

  def cleanupGlobalConfig(env: Env): Future[Unit] = {
    implicit val ev: otoroshi.env.Env = env
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    env.datastores.globalConfigDataStore.findById("global").map {
      case Some(config) =>
        env.datastores.globalConfigDataStore.set(
          config.copy(
            analyticsWebhooks = Seq.empty,
            alertsWebhooks = Seq.empty,
            elasticWritesConfigs = Seq.empty,
            kafkaConfig = None,
            mailerSettings = None
          )
        )
      case None         => ()
    }
  }

  def saveExporters(configs: Seq[DataExporterConfig], env: Env): Future[Unit] = {

    implicit val ev: otoroshi.env.Env = env
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

    Source(configs.toList)
      .mapAsync(1)(ex => {
        env.datastores.dataExporterConfigDataStore.set(ex)
      })
      .runWith(Sink.ignore)
      .map(_ => ())
  }
  def extractExporters(env: Env): Future[Seq[DataExporterConfig]] = {

    implicit val ev: otoroshi.env.Env = env
    implicit val ec: scala.concurrent.ExecutionContext = env.otoroshiExecutionContext
    implicit val mat: org.apache.pekko.stream.Materializer = env.otoroshiMaterializer

    val alertDataExporterConfigFiltering     = DataExporterConfigFiltering(
      include = Seq(Json.obj("@type" -> Json.obj("$regex" -> "Alert.*")))
    )
    val analyticsDataExporterConfigFiltering = DataExporterConfigFiltering(
      include = Seq()
    )

    def toDataExporterConfig(
        name: String,
        ex: Exporter,
        typ: DataExporterConfigType,
        filter: DataExporterConfigFiltering
    ): DataExporterConfig = {
      DataExporterConfig(
        enabled = true,
        id = Hashing.sha256().hashString(name, StandardCharsets.UTF_8).toString,
        name = name,
        desc = "--",
        tags = Seq.empty,
        metadata = Map.empty,
        location = EntityLocation(),
        filtering = filter,
        projection = Json.obj(),
        typ = typ,
        config = ex
      )
    }

    env.datastores.globalConfigDataStore
      .findById("global")
      .map {
        case None               => Seq.empty
        case Some(globalConfig) =>
          val analyticsWebhooksExporters                         = globalConfig.analyticsWebhooks.zipWithIndex.map(t =>
            toDataExporterConfig(
              s"Analytics webhook exporter ${t._2 + 1} from Danger Zone",
              t._1,
              DataExporterConfigType.Webhook,
              analyticsDataExporterConfigFiltering
            )
          )
          val alertsWebhooksExporters: Seq[DataExporterConfig]   = globalConfig.alertsWebhooks.zipWithIndex.map(t =>
            toDataExporterConfig(
              s"Alerts webhook exporter ${t._2 + 1} from Danger Zone",
              t._1,
              DataExporterConfigType.Webhook,
              alertDataExporterConfigFiltering
            )
          )
          val analyticsElasticExporters: Seq[DataExporterConfig] =
            globalConfig.elasticWritesConfigs.zipWithIndex.map(t =>
              toDataExporterConfig(
                s"Elastic exporter ${t._2 + 1} from Danger Zone",
                t._1,
                DataExporterConfigType.Elastic,
                analyticsDataExporterConfigFiltering
              )
            )
          val kafkaExporter: Option[DataExporterConfig]          = globalConfig.kafkaConfig
            .filter(c => c.servers.nonEmpty)
            .filter(c => c.sendEvents)
            .map(c =>
              toDataExporterConfig(
                "Kafka exporter from Danger Zone",
                c,
                DataExporterConfigType.Kafka,
                analyticsDataExporterConfigFiltering
              )
            )
          val alertMailerExporter: Option[DataExporterConfig]    = globalConfig.mailerSettings
            .filter(setting => setting.typ != "none")
            .map(c =>
              toDataExporterConfig(
                "Mail exporter from Danger Zone",
                c,
                DataExporterConfigType.Mailer,
                alertDataExporterConfigFiltering
              )
            )

          analyticsWebhooksExporters ++
          alertsWebhooksExporters ++
          analyticsElasticExporters ++
          kafkaExporter.fold(Seq.empty[DataExporterConfig])(e => Seq(e)) ++
          alertMailerExporter.fold(Seq.empty[DataExporterConfig])(e => Seq(e))
      }
  }
}

class DataExporterConfigMigrationJob extends Job {

  private val logger = Logger("otoroshi-data-exporter-config-migration-job")

  override def categories: Seq[NgPluginCategory] = Seq.empty

  override def uniqueId: JobId = JobId("io.otoroshi.core.models.DataExporterConfigMigrationJob")

  override def name: String = "Otoroshi data exporter config migration job"

  override def jobVisibility: JobVisibility = JobVisibility.Internal

  override def kind: JobKind = JobKind.ScheduledOnce

  override def starting: JobStarting = JobStarting.Automatically

  override def instantiation(ctx: JobContext, env: Env): JobInstantiation =
    JobInstantiation.OneInstancePerOtoroshiCluster

  override def predicate(ctx: JobContext, env: Env): Option[Boolean] = None

  override def jobRun(ctx: JobContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    DataExporterConfigMigrationJob
      .extractExporters(env)
      .flatMap(configs => DataExporterConfigMigrationJob.saveExporters(configs, env))
      .andThen {
        case Success(_) => DataExporterConfigMigrationJob.cleanupGlobalConfig(env)
        case Failure(e) => logger.error("Data exporter migration job failed", e)
      }
  }
}
