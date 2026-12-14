package otoroshi.next.plugins

import org.apache.pekko.stream.Materializer
import play.api.libs.ws.WSBodyWritables.given
import org.apache.pekko.util.ByteString
import org.joda.time.DateTime
import otoroshi.auth.OAuth2ModuleConfig
import otoroshi.auth.Oauth1AuthModule.encodeURI
import otoroshi.env.Env
import otoroshi.models.{GlobalConfig, PrivateAppsUser, ServiceDescriptor}
import otoroshi.next.models.NgRoute
import otoroshi.next.plugins.api.*
import otoroshi.plugins.authcallers.{ForceRetryException, OAuth2Kind}
import otoroshi.utils.TypedMap
import otoroshi.utils.crypto.Signatures
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.syntax.implicits.{BetterJsReadable, BetterJsValue, BetterString, BetterSyntax}
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.ws.DefaultBodyWritables.writeableOf_urlEncodedSimpleForm
import play.api.mvc.Results.BadRequest
import play.api.mvc.{AnyContent, Request, RequestHeader, Result, Results}
import play.utils.UriEncoding

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Random, Success, Try}

object OAuth1Caller {

  object Keys {
    val consumerKey     = "oauth_consumer_key"
    val consumerSecret  = "oauth_consumer_secret"
    val signatureMethod = "oauth_signature_method"
    val signature       = "oauth_signature"
    val timestamp       = "oauth_timestamp"
    val nonce           = "oauth_nonce"
    val token           = "oauth_token"
    val tokenSecret     = "oauth_token_secret"
  }

  val Algo = Map(
    "HMAC-SHA1"   -> "HmacSHA1",
    "HMAC-SHA256" -> "HmacSHA256",
    "HMAC-SHA384" -> "HmacSHA384",
    "HMAC-SHA512" -> "HmacSHA512",
    "TEXTPLAIN"   -> "TEXTPLAIN"
  )
}

case class OAuth1CallerConfig(
    consumerKey: Option[String] = None,
    consumerSecret: Option[String] = None,
    token: Option[String] = None,
    tokenSecret: Option[String] = None,
    algo: Option[String] = None
) extends NgPluginConfig {
  override def json: JsValue = OAuth1CallerConfig.format.writes(this)
  def applyEl(attrs: TypedMap)(using env: Env): OAuth1CallerConfig = {
    OAuth1CallerConfig.format.reads(json.evaluateElOnStrings(attrs)(using env)).get
  }
}

object OAuth1CallerConfig {
  val format: Format[OAuth1CallerConfig] = new Format[OAuth1CallerConfig] {
    override def writes(o: OAuth1CallerConfig): JsValue = Json.obj(
      "consumerKey"    -> o.consumerKey,
      "consumerSecret" -> o.consumerSecret,
      "token"          -> o.token,
      "tokenSecret"    -> o.tokenSecret,
      "algo"           -> o.algo
    )

    override def reads(json: JsValue): JsResult[OAuth1CallerConfig] = Try {
      OAuth1CallerConfig(
        consumerKey = json.select("consumerKey").asOpt[String],
        consumerSecret = json.select("consumerSecret").asOpt[String],
        token = json.select("token").asOpt[String],
        tokenSecret = json.select("tokenSecret").asOpt[String],
        algo = json.select("algo").asOpt[String]
      )
    } match {
      case Failure(e) => JsError(e.getMessage())
      case Success(v) => JsSuccess(v)
    }
  }
}

class OAuth1Caller extends NgRequestTransformer {

  private val logger = Logger("otoroshi-next-plugins-oauth1-caller-plugin")

  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest, NgStep.TransformResponse)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.ExpressionLanguage)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Authentication)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = false
  override def isTransformRequestAsync: Boolean            = false
  override def isTransformResponseAsync: Boolean           = false
  override def transformsError: Boolean                    = false
  override def defaultConfigObject: Option[NgPluginConfig] = OAuth1CallerConfig().some
  override def name: String                                = "OAuth1 caller"
  override def description: Option[String] = {
    Some(
      s"""This plugin can be used to call api that are authenticated using OAuth1.
         | Consumer key, secret, and OAuth token et OAuth token secret can be pass through the metadata of an api key
         | or via the configuration of this plugin.```
      """.stripMargin
    )
  }

  private def signRequest(
      verb: String,
      path: String,
      params: Seq[(String, String)],
      consumerSecret: String,
      oauthTokenSecret: String,
      algo: String
  ): String = {
    val sortedEncodedParams = encodeURI(
      params.sortBy(_._1).map(t => (t._1, encodeURI(t._2)).productIterator.mkString("=")).mkString("&")
    )
    val encodedURL          = encodeURI(path)

    val base      = s"$verb&$encodedURL&$sortedEncodedParams"
    val key       = s"${encodeURI(consumerSecret)}&${Some(oauthTokenSecret).map(encodeURI).getOrElse("")}"
    val signature = Base64.getEncoder.encodeToString(Signatures.hmac(OAuth1Caller.Algo(algo), base, key))

    encodeURI(signature)
  }

  private def encode(param: String): String = UriEncoding.encodePathSegment(param, StandardCharsets.UTF_8)

  def prepareParameters(params: Seq[(String, String)]): String = params
    .map { case (k, v) => (encode(k), encode(v)) }
    .sortBy(identity)
    .map { case (k, v) => s"$k=$v" }
    .mkString("&")

  def getOauthParams(
      consumerKey: String,
      consumerSecret: String,
      tokenSecret: Option[String] = None,
      signatureMethod: String
  ): Map[String, String] =
    Map(
      OAuth1Caller.Keys.consumerKey     -> consumerKey,
      OAuth1Caller.Keys.signatureMethod -> signatureMethod,
      OAuth1Caller.Keys.signature       -> s"${encodeURI(consumerSecret + "&" + tokenSecret.getOrElse(""))}",
      OAuth1Caller.Keys.timestamp       -> s"${Math.floor((System.currentTimeMillis() / 1000).toDouble).toInt}",
      OAuth1Caller.Keys.nonce           -> s"${Random.nextInt(1000000000)}"
    )

  private def authorization(
      httpMethod: String,
      url: String,
      oauthParams: Map[String, String],
      queryParams: Map[String, String],
      consumerKey: String,
      consumerSecret: String,
      oauthToken: String,
      oauthTokenSecret: String
  ): Seq[(String, String)] = {
    val params: Seq[(String, String)] =
      (queryParams ++ oauthParams + (OAuth1Caller.Keys.token -> oauthToken))
        .map { case (k, v) => (k, v) }
        .toSeq
        .filter { case (k, _) => k != "oauth_signature" }

    val signature =
      if (oauthParams(OAuth1Caller.Keys.signatureMethod) != "TEXTPLAIN")
        signRequest(
          httpMethod,
          url,
          params,
          consumerSecret,
          oauthTokenSecret,
          oauthParams(OAuth1Caller.Keys.signatureMethod)
        )
      else
        oauthParams(OAuth1Caller.Keys.signature)

    Seq(
      OAuth1Caller.Keys.consumerKey     -> consumerKey,
      OAuth1Caller.Keys.token           -> oauthToken,
      OAuth1Caller.Keys.signatureMethod -> oauthParams(OAuth1Caller.Keys.signatureMethod),
      OAuth1Caller.Keys.timestamp       -> oauthParams(OAuth1Caller.Keys.timestamp),
      OAuth1Caller.Keys.nonce           -> oauthParams(OAuth1Caller.Keys.nonce),
      OAuth1Caller.Keys.signature       -> signature
    )
  }

  private def getOrElse(config: Option[String], metadata: Map[String, String], key: String): Either[Result, String] = {
    metadata.get(key) match {
      case Some(value) => Right(value)
      case None        =>
        config match {
          case None        => Left(BadRequest(Json.obj("error" -> "Bad parameters")))
          case Some(value) => Right(value)
        }
    }
  }

  override def transformRequestSync(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Either[Result, NgPluginHttpRequest] = {
    val oAuth1CallerConfig =
      ctx.cachedConfig(internalName)(OAuth1CallerConfig.format).getOrElse(OAuth1CallerConfig()).applyEl(ctx.attrs)

    val metadata         = ctx.attrs.get(otoroshi.plugins.Keys.ApiKeyKey).map(_.metadata).getOrElse(Map.empty)
    val consumerKey      = getOrElse(oAuth1CallerConfig.consumerKey, metadata, OAuth1Caller.Keys.consumerKey)
    val consumerSecret   = getOrElse(oAuth1CallerConfig.consumerSecret, metadata, OAuth1Caller.Keys.consumerSecret)
    val oauthToken       = getOrElse(oAuth1CallerConfig.token, metadata, OAuth1Caller.Keys.token)
    val oauthTokenSecret = getOrElse(oAuth1CallerConfig.tokenSecret, metadata, OAuth1Caller.Keys.tokenSecret)

    (consumerKey, consumerSecret, oauthToken, oauthTokenSecret) match {
      case (Right(key), Right(secret), Right(token), Right(tokenSecret)) =>
        val signature_method = oAuth1CallerConfig.algo.getOrElse("HmacSHA512")

        if (logger.isDebugEnabled) {
          logger.debug(s"Algo used : $signature_method")
        }

        val inParams = getOauthParams(key, secret, Some(tokenSecret), signature_method)

        val params: String = authorization(
          ctx.otoroshiRequest.method,
          ctx.otoroshiRequest.url,
          inParams,
          ctx.otoroshiRequest.queryString.map(_.asInstanceOf[Map[String, String]]).getOrElse(Map.empty[String, String]),
          key,
          secret,
          token,
          tokenSecret
        )
          .map { case (k, v) => s"""$k="$v"""" }
          .mkString(",")

        ctx.otoroshiRequest
          .copy(headers = ctx.otoroshiRequest.headers + ("Authorization" -> s"OAuth $params"))
          .right

      case _ =>
        if (logger.isDebugEnabled) {
          logger.debug(s"""
               |Consumer key : ${consumerKey.getOrElse("missing")}
               |OAuth token : ${oauthToken.getOrElse("missing")}
               |OAuth token secret : ${oauthTokenSecret.getOrElse("missing")}
               |""".stripMargin)
        }
        BadRequest(Json.obj("error" -> "Bad parameters")).left
    }
  }
}

case class OAuth2CallerConfig(
    kind: OAuth2Kind = OAuth2Kind.ClientCredentials,
    authModRef: Option[String] = None,
    url: String = "https://127.0.0.1:8080/oauth/token",
    method: String = "POST",
    headerName: String = "Authorization",
    headerValueFormat: String = "Bearer %s",
    jsonPayload: Boolean = false,
    clientId: String = "the client_id",
    clientSecret: String = "the client_secret",
    scope: Option[String] = None,
    audience: Option[String] = None,
    resource: Option[String] = None,
    user: Option[String] = None,
    password: Option[String] = None,
    cacheTokenSeconds: FiniteDuration = (10L * 60L).seconds,
    tlsConfig: MtlsConfig = MtlsConfig()
) extends NgPluginConfig {
  override def json: JsValue = OAuth2CallerConfig.format.writes(this)
  def applyEl(attrs: TypedMap)(using env: Env): OAuth2CallerConfig = {
    OAuth2CallerConfig.format.reads(json.evaluateElOnStrings(attrs)(using env)).get
  }
}

object OAuth2CallerConfig {
  val format = new Format[OAuth2CallerConfig] {
    override def writes(o: OAuth2CallerConfig): JsValue = Json.obj(
      "kind"              -> o.kind.name,
      "url"               -> o.url,
      "method"            -> o.method,
      "headerName"        -> o.headerName,
      "headerValueFormat" -> o.headerValueFormat,
      "jsonPayload"       -> o.jsonPayload,
      "clientId"          -> o.clientId,
      "clientSecret"      -> o.clientSecret,
      "scope"             -> o.scope,
      "audience"          -> o.audience,
      "resource"          -> o.resource,
      "user"              -> o.user,
      "password"          -> o.password,
      "cacheTokenSeconds" -> o.cacheTokenSeconds.toMillis,
      "tlsConfig"         -> MtlsConfig.format.writes(o.tlsConfig),
      "authModRef"        -> o.authModRef
    )

    override def reads(json: JsValue): JsResult[OAuth2CallerConfig] = Try {
      OAuth2CallerConfig(
        kind = json
          .select("kind")
          .asOpt[String]
          .map {
            case "client_credentials"       => OAuth2Kind.ClientCredentials
            case "auth_module"              => OAuth2Kind.AuthModule
            case "password_with_basic_auth" => OAuth2Kind.PasswordWithBasicAuth
            case _                          => OAuth2Kind.Password
          }
          .getOrElse(OAuth2Kind.ClientCredentials),
        authModRef = json.select("authModRef").asOpt[String],
        url = json.select("url").asOpt[String].getOrElse("https://127.0.0.1:8080/oauth/token"),
        method = json.select("method").asOpt[String].getOrElse("POST"),
        headerName = json.select("headerName").asOpt[String].getOrElse("Authorization"),
        headerValueFormat = json.select("headerValueFormat").asOpt[String].getOrElse("Bearer %s"),
        jsonPayload = json.select("jsonPayload").asOpt[Boolean].getOrElse(false),
        clientId = json.select("clientId").asOpt[String].getOrElse("--"),
        clientSecret = json.select("clientSecret").asOpt[String].getOrElse("--"),
        scope = json.select("scope").asOpt[String].filter(_.nonEmpty),
        audience = json.select("audience").asOpt[String].filter(_.nonEmpty),
        resource = json.select("resource").asOpt[String].filter(_.nonEmpty),
        user = json.select("user").asOpt[String].filter(_.nonEmpty),
        password = json.select("password").asOpt[String].filter(_.nonEmpty),
        cacheTokenSeconds = json.select("cacheTokenSeconds").asOpt[Long].getOrElse(10L * 60000L).millis,
        tlsConfig = MtlsConfig.read(json.select("tlsConfig").asOpt[JsValue])
      )
    } match {
      case Failure(e) => JsError(e.getMessage())
      case Success(v) => JsSuccess(v)
    }
  }
}

class OAuth2Caller extends NgRequestTransformer {

  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.ExpressionLanguage, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Authentication)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = true
  override def isTransformRequestAsync: Boolean            = true
  override def isTransformResponseAsync: Boolean           = false
  override def transformsError: Boolean                    = false
  override def defaultConfigObject: Option[NgPluginConfig] = OAuth2CallerConfig().some

  override def name: String = "OAuth2 caller"

  override def description: Option[String] =
    s"""This plugin can be used to call api that are authenticated using OAuth2 client_credential/password flow.
       |Do not forget to enable client retry to handle token generation on expire.
       |""".stripMargin.some

  def getToken(key: String, config: OAuth2CallerConfig)(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[(String, Int), String]] = {
    val body: String = config.kind match {
      case OAuth2Kind.ClientCredentials if config.jsonPayload     =>
        Json
          .obj(
            "client_id"     -> config.clientId,
            "client_secret" -> config.clientSecret,
            "grant_type"    -> "client_credentials"
          )
          .applyOnWithOpt(config.scope) { (json, scope) => json ++ Json.obj("scope" -> scope) }
          .applyOnWithOpt(config.audience) { (json, audience) => json ++ Json.obj("audience" -> audience) }
          .applyOnWithOpt(config.resource) { (json, resource) => json ++ Json.obj("resource" -> resource) }
          .stringify
      case OAuth2Kind.Password if config.jsonPayload              =>
        val user: String     = config.user.getOrElse("--")
        val password: String = config.password.getOrElse("--")
        Json
          .obj(
            "client_id"     -> config.clientId,
            "client_secret" -> config.clientSecret,
            "grant_type"    -> "password",
            "username"      -> user,
            "password"      -> password
          )
          .applyOnWithOpt(config.scope) { (json, scope) => json ++ Json.obj("scope" -> scope) }
          .applyOnWithOpt(config.audience) { (json, audience) => json ++ Json.obj("audience" -> audience) }
          .applyOnWithOpt(config.resource) { (json, resource) => json ++ Json.obj("resource" -> resource) }
          .stringify
      case OAuth2Kind.PasswordWithBasicAuth if config.jsonPayload =>
        val user: String     = config.user.getOrElse("--")
        val password: String = config.password.getOrElse("--")
        Json
          .obj(
            "grant_type" -> "password",
            "username"   -> user,
            "password"   -> password
          )
          .applyOnWithOpt(config.scope) { (json, scope) => json ++ Json.obj("scope" -> scope) }
          .applyOnWithOpt(config.audience) { (json, audience) => json ++ Json.obj("audience" -> audience) }
          .applyOnWithOpt(config.resource) { (json, resource) => json ++ Json.obj("resource" -> resource) }
          .stringify
      case OAuth2Kind.ClientCredentials                           =>
        s"client_id=${config.clientId}&client_secret=${config.clientSecret}&grant_type=client_credentials${config.scope
          .map(s => s"&scope=$s")
          .getOrElse("")}${config.audience.map(s => s"&audience=$s").getOrElse("")}${config.resource
          .map(s => s"&resource=$s")
          .getOrElse("")}"
      case OAuth2Kind.AuthModule if config.authModRef.isDefined   =>
        val authMod = env.proxyState.authModule(config.authModRef.get).get.asInstanceOf[OAuth2ModuleConfig]
        s"client_id=${authMod.clientId}&client_secret=${authMod.clientSecret}&grant_type=client_credentials&scope=${authMod.scope}"
      case OAuth2Kind.PasswordWithBasicAuth                       =>
        s"grant_type=password&username=${config.user
          .getOrElse("--")}&password=${config.password.getOrElse("--")}${config.scope
          .map(s => s"&scope=$s")
          .getOrElse("")}${config.audience.map(s => s"&audience=$s").getOrElse("")}${config.resource
          .map(s => s"&resource=$s")
          .getOrElse("")}"
      case OAuth2Kind.Password                                    =>
        s"client_id=${config.clientId}&client_secret=${config.clientSecret}&grant_type=password&username=${config.user
          .getOrElse("--")}&password=${config.password.getOrElse("--")}${config.scope
          .map(s => s"&scope=$s")
          .getOrElse("")}${config.audience.map(s => s"&audience=$s").getOrElse("")}${config.resource
          .map(s => s"&resource=$s")
          .getOrElse("")}"
      case other => throw new IllegalStateException(s"unreachable case: $other")
    }
    val ctype        = if (config.jsonPayload) "application/json" else "application/x-www-form-urlencoded"
    val authMod      = config.authModRef
      .flatMap(env.proxyState.authModule)
      .map(_.asInstanceOf[OAuth2ModuleConfig])
      .filter(_ => config.kind == OAuth2Kind.AuthModule)
    val url          = authMod.map(_.tokenUrl).getOrElse(config.url)
    val tlsConfig    = authMod.map(_.mtlsConfig).getOrElse(config.tlsConfig)
    val method       = authMod.map(_ => "POST").getOrElse(config.method)
    env.MtlsWs
      .url(url, tlsConfig)
      .withMethod(method)
      .withHttpHeaders("Content-Type" -> ctype)
      .applyOnIf(config.kind == OAuth2Kind.PasswordWithBasicAuth) { b =>
        b.addHttpHeaders("Authorization" -> s"Basic ${Base64.getEncoder
          .encodeToString(s"${config.clientId}:${config.clientSecret}".getBytes(StandardCharsets.UTF_8))}")
      }
      .withBody(body)
      .execute()
      .flatMap { resp =>
        val respBody = resp.body
        if (resp.status == 200) {
          if (resp.contentType.toLowerCase().startsWith("application/x-www-form-urlencoded")) {
            val body             = resp.body
              .split("&")
              .map { p =>
                val parts = p.split("=")
                (parts.head, parts.last)
              }
              .toMap
            val jsonBody         = JsObject(body.view.mapValues(JsString.apply).toMap)
            val token            = body.getOrElse("access_token", "--")
            val expires_in: Long = body.getOrElse("expires_in", config.cacheTokenSeconds.toSeconds.toString).toLong
            val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
            val newjsonBody      = jsonBody.as[JsObject] ++ Json.obj("expiration_date" -> expiration_date)
            env.datastores.rawDataStore
              .set(key, ByteString(newjsonBody.stringify), expires_in.seconds.toMillis.some)
              .map { _ =>
                Right(token)
              }
          } else {
            val bodyJson         = resp.json
            val token            = bodyJson.select("access_token").as[String]
            val expires_in: Long =
              bodyJson.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
            val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
            val newjsonBody      = bodyJson.as[JsObject] ++ Json.obj("expiration_date" -> expiration_date)
            env.datastores.rawDataStore
              .set(key, ByteString(newjsonBody.stringify), expires_in.seconds.toMillis.some)
              .map { _ =>
                Right(token)
              }
          }
        } else {
          Left((respBody, resp.status)).future
        }
      }
  }

  def fetchRefreshTheToken(
      refreshToken: String,
      config: OAuth2CallerConfig
  )(using env: Env, ec: ExecutionContext): Future[JsValue] = {
    val ctype     = if (config.jsonPayload) "application/json" else "application/x-www-form-urlencoded"
    val authMod   = config.authModRef
      .flatMap(env.proxyState.authModule)
      .map(_.asInstanceOf[OAuth2ModuleConfig])
      .filter(_ => config.kind == OAuth2Kind.AuthModule)
    val url       = authMod.map(_.tokenUrl).getOrElse(config.url)
    val tlsConfig = authMod.map(_.mtlsConfig).getOrElse(config.tlsConfig)
    val method    = authMod.map(_ => "POST").getOrElse(config.method)
    val builder   =
      env.MtlsWs
        .url(url, tlsConfig)
        .withMethod(method)
        .withHttpHeaders("Content-Type" -> ctype)
    val future1   = config.kind match {
      case OAuth2Kind.AuthModule   => {
        builder.post(
          Map(
            "refresh_token" -> refreshToken,
            "grant_type"    -> "refresh_token",
            "client_id"     -> authMod.get.clientId,
            "client_secret" -> authMod.get.clientSecret,
            "scope"         -> authMod.get.scope
          )
        )(using writeableOf_urlEncodedSimpleForm)
      }
      case _ if config.jsonPayload => {
        builder.post(
          Json
            .obj(
              "refresh_token" -> refreshToken,
              "grant_type"    -> "refresh_token",
              "client_id"     -> config.clientId,
              "client_secret" -> config.clientSecret
            )
            .applyOnWithOpt(config.scope) { (json, scope) => json ++ Json.obj("scope" -> scope) }
            .applyOnWithOpt(config.audience) { (json, audience) => json ++ Json.obj("audience" -> audience) }
            .applyOnWithOpt(config.resource) { (json, resource) => json ++ Json.obj("resource" -> resource) }
        )
      }
      case _                       => {
        builder.post(
          Map(
            "refresh_token" -> refreshToken,
            "grant_type"    -> "refresh_token",
            "client_id"     -> config.clientId,
            "client_secret" -> config.clientSecret
          )
            .applyOnWithOpt(config.scope) { (json, scope) => json ++ Map("scope" -> scope) }
            .applyOnWithOpt(config.audience) { (json, audience) => json ++ Map("audience" -> audience) }
            .applyOnWithOpt(config.resource) { (json, resource) => json ++ Map("resource" -> resource) }
        )(using writeableOf_urlEncodedSimpleForm)
      }
    }
    // TODO: check status code
    future1.map(_.json).map { json =>
      val rtok      = json.select("refresh_token").asOpt[String].getOrElse(refreshToken)
      val tokenbody = json.as[JsObject] ++ Json.obj("refresh_token" -> rtok)
      tokenbody
    }
  }

  def tryRenewToken(key: String, config: OAuth2CallerConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Either[String, String]] = {
    env.datastores.rawDataStore.get(key).flatMap {
      case None            => Left("no token found !").vfuture
      case Some(tokenBody) => {
        val tokenBodyJson = tokenBody.utf8String.parseJson.asObject
        tokenBodyJson.select("refresh_token").asOpt[String] match {
          case None               => Left("no refresh_token found !").vfuture
          case Some(refreshToken) =>
            fetchRefreshTheToken(refreshToken, config).flatMap { newTokenBody =>
              val rtok             = newTokenBody.select("refresh_token").asOpt[String].getOrElse(refreshToken)
              val expires_in: Long =
                newTokenBody.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
              val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
              val newnewTokenBody  =
                newTokenBody.as[JsObject] ++ Json.obj("refresh_token" -> rtok, "expiration_date" -> expiration_date)
              val token            = newnewTokenBody.select("access_token").as[String]
              env.datastores.rawDataStore
                .set(key, ByteString(newnewTokenBody.stringify), expires_in.seconds.toMillis.some)
                .map { _ =>
                  Right(token)
                }
            }
        }
      }
    }
  }

  def isAlmostComplete(tokenBody: JsValue, config: OAuth2CallerConfig): Boolean = {
    val expires_in = tokenBody.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
    val limit      = expires_in.toDouble * 0.1
    tokenBody.select("expiration_date").asOpt[Long] match {
      case None                      => false
      case Some(expiration_date_lng) => {
        val expiration_date = new DateTime(expiration_date_lng)
        val dur             = new org.joda.time.Duration(DateTime.now(), expiration_date)
        dur.toStandardSeconds.getSeconds <= limit
      }
    }
  }

  def computeKey(env: Env, config: OAuth2CallerConfig, route: NgRoute): String =
    s"${env.storageRoot}:plugins:oauth-caller-plugin:${config.kind.name}:${config.url}:${config.clientId}:${config.user
      .getOrElse("--")}:${config.password.map(_.sha256).getOrElse("--")}:${route.id}"

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val rawConfig = ctx.cachedConfig(internalName)(OAuth2CallerConfig.format)

    rawConfig match {
      case None          => Left(BadRequest(Json.obj("error" -> "bad configuration"))).vfuture
      case Some(_config) =>
        val config = _config.applyEl(ctx.attrs)
        val key    = computeKey(env, config, ctx.route)
        env.datastores.rawDataStore.get(key).flatMap {
          case Some(tokenBody) =>
            val jsonToken = tokenBody.utf8String.parseJson
            val token     = jsonToken.select("access_token").asString
            if (isAlmostComplete(jsonToken, config)) {
              tryRenewToken(key, config)
            }
            Right(
              ctx.otoroshiRequest
                .copy(headers =
                  ctx.otoroshiRequest.headers + (config.headerName -> config.headerValueFormat.format(token))
                )
            ).future
          case None            =>
            getToken(key, config).map {
              case Left((body, status)) =>
                Left(
                  Results.Unauthorized(
                    Json.obj("error" -> "unauthorized", "error_description" -> body, "error_status" -> status)
                  )
                )
              case Right(token)         =>
                Right(
                  ctx.otoroshiRequest.copy(headers =
                    ctx.otoroshiRequest.headers + (config.headerName -> config.headerValueFormat.format(token))
                  )
                )
            }
        }
    }
  }

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val rawConfig = ctx.cachedConfig(internalName)(OAuth2CallerConfig.format)

    rawConfig match {
      case None          => Left(BadRequest(Json.obj("error" -> "bad configuration"))).vfuture
      case Some(_config) =>
        val config = _config.applyEl(ctx.attrs)
        val key    = computeKey(env, config, ctx.route)
        if (ctx.otoroshiResponse.status == 401) {
          tryRenewToken(key, config).flatMap {
            case Left(_)      => {
              getToken(key, config).flatMap {
                case Left((body, status)) =>
                  Left(
                    Results.Unauthorized(
                      Json.obj("error" -> "unauthorized", "error_description" -> body, "error_status" -> status)
                    )
                  ).vfuture
                case Right(token)         => Future.failed[Either[Result, NgPluginHttpResponse]](new ForceRetryException(token))
              }
            }
            case Right(token) => Future.failed[Either[Result, NgPluginHttpResponse]](new ForceRetryException(token))
          }
        } else {
          Right(ctx.otoroshiResponse).future
        }
    }
  }
}

///////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
// OAuth2 Caller from auth. module
///////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////

case class OAuth2AuthModuleCallerConfig(
    ref: Option[String] = None,
    headerName: String = "Authorization",
    headerValueFormat: String = "Bearer %s",
    jsonPayload: Boolean = false,
    cacheTokenSeconds: FiniteDuration = (10L * 60L).seconds
) extends NgPluginConfig {
  override def json: JsValue = OAuth2AuthModuleCallerConfig.format.writes(this)
  def applyEl(attrs: TypedMap)(using env: Env): OAuth2AuthModuleCallerConfig = {
    OAuth2AuthModuleCallerConfig.format.reads(json.evaluateElOnStrings(attrs)(using env)).get
  }
}

object OAuth2AuthModuleCallerConfig {
  val configFlow: Seq[String] = Seq(
    "ref",
    "headerName",
    "headerValueFormat",
    "jsonPayload",
    "cacheTokenSeconds"
  )

  val configSchema: Option[JsObject] = Some(
    Json.obj(
      "ref"               -> Json.obj(
        "type"  -> "select",
        "label" -> "Auth. module",
        "props" -> Json.obj(
          "optionsFrom"        -> "/bo/api/proxy/apis/security.otoroshi.io/v1/auth-modules",
          "optionsTransformer" -> Json.obj(
            "label" -> "name",
            "value" -> "id"
          )
        )
      ),
      "headerName"        -> Json.obj(
        "type"  -> "string",
        "label" -> "Header name"
      ),
      "headerValueFormat" -> Json.obj(
        "type"  -> "string",
        "label" -> "Header value formatter"
      ),
      "jsonPayload"       -> Json.obj(
        "type"  -> "bool",
        "label" -> "JSON payload"
      ),
      "cacheTokenSeconds" -> Json.obj(
        "type"  -> "number",
        "label" -> "Cache Token Seconds"
      )
    )
  )

  val format: Format[OAuth2AuthModuleCallerConfig] = new Format[OAuth2AuthModuleCallerConfig] {
    override def writes(o: OAuth2AuthModuleCallerConfig): JsValue = Json.obj(
      "ref"               -> o.ref.map(JsString.apply).getOrElse(JsNull).asValue,
      "headerName"        -> o.headerName,
      "headerValueFormat" -> o.headerValueFormat,
      "jsonPayload"       -> o.jsonPayload,
      "cacheTokenSeconds" -> o.cacheTokenSeconds.toMillis
    )

    override def reads(json: JsValue): JsResult[OAuth2AuthModuleCallerConfig] = Try {
      OAuth2AuthModuleCallerConfig(
        ref = json.select("ref").asOpt[String].filter(_.nonEmpty),
        headerName = json.select("headerName").asOpt[String].getOrElse("Authorization"),
        headerValueFormat = json.select("headerValueFormat").asOpt[String].getOrElse("Bearer %s"),
        jsonPayload = json.select("jsonPayload").asOpt[Boolean].getOrElse(false),
        cacheTokenSeconds = json.select("cacheTokenSeconds").asOpt[Long].getOrElse(10L * 60000L).millis
      )
    } match {
      case Failure(e) => JsError(e.getMessage())
      case Success(v) => JsSuccess(v)
    }
  }
}

class OAuth2AuthModuleCaller extends NgRequestTransformer {

  override def steps: Seq[NgStep]                          = Seq(NgStep.TransformRequest)
  override def flags: Seq[NgPluginFlag]                    = Seq(NgPluginFlag.ExpressionLanguage, NgPluginFlag.ExternalCalls, NgPluginFlag.DatastoreAccess)
  override def categories: Seq[NgPluginCategory]           = Seq(NgPluginCategory.Authentication)
  override def visibility: NgPluginVisibility              = NgPluginVisibility.NgUserLand
  override def multiInstance: Boolean                      = true
  override def core: Boolean                               = true
  override def usesCallbacks: Boolean                      = false
  override def transformsRequest: Boolean                  = true
  override def transformsResponse: Boolean                 = true
  override def isTransformRequestAsync: Boolean            = true
  override def isTransformResponseAsync: Boolean           = false
  override def transformsError: Boolean                    = false
  override def defaultConfigObject: Option[NgPluginConfig] = OAuth2AuthModuleCallerConfig().some

  override def name: String = "OAuth2 caller (auth. module)"

  override def description: Option[String] =
    s"""This plugin can be used to call api that are authenticated using OAuth2 client_credentials flow, where the OAuth2 settings (client_id, client_secret, token_url, scope, mtls config) are read from a referenced OAuth2 auth. module.
       |Do not forget to enable client retry to handle token generation on expire.
       |""".stripMargin.some

  override def noJsForm: Boolean              = true
  override def configFlow: Seq[String]        = OAuth2AuthModuleCallerConfig.configFlow
  override def configSchema: Option[JsObject] = OAuth2AuthModuleCallerConfig.configSchema

  private def authModuleOf(
      config: OAuth2AuthModuleCallerConfig
  )(using env: Env): Option[OAuth2ModuleConfig] = {
    config.ref.flatMap(env.proxyState.authModule).collect { case m: OAuth2ModuleConfig => m }
  }

  private def buildBody(authMod: OAuth2ModuleConfig, jsonPayload: Boolean): String = {
    if (jsonPayload) {
      Json
        .obj(
          "client_id"     -> authMod.clientId,
          "client_secret" -> authMod.clientSecret,
          "grant_type"    -> "client_credentials",
          "scope"         -> authMod.scope
        )
        .stringify
    } else {
      s"client_id=${authMod.clientId}&client_secret=${authMod.clientSecret}&grant_type=client_credentials&scope=${authMod.scope}"
    }
  }

  def getToken(key: String, config: OAuth2AuthModuleCallerConfig, authMod: OAuth2ModuleConfig)(using
      env: Env,
      ec: ExecutionContext,
      mat: Materializer
  ): Future[Either[(String, Int), String]] = {
    val ctype = if (config.jsonPayload) "application/json" else "application/x-www-form-urlencoded"
    val body  = buildBody(authMod, config.jsonPayload)
    env.MtlsWs
      .url(authMod.tokenUrl, authMod.mtlsConfig)
      .withMethod("POST")
      .withHttpHeaders("Content-Type" -> ctype)
      .withBody(body)
      .execute()
      .flatMap { resp =>
        val respBody = resp.body
        if (resp.status == 200) {
          if (resp.contentType.toLowerCase().startsWith("application/x-www-form-urlencoded")) {
            val parsed           = resp.body
              .split("&")
              .map { p =>
                val parts = p.split("=")
                (parts.head, parts.last)
              }
              .toMap
            val jsonBody         = JsObject(parsed.view.mapValues(JsString.apply).toMap)
            val token            = parsed.getOrElse("access_token", "--")
            val expires_in: Long = parsed.getOrElse("expires_in", config.cacheTokenSeconds.toSeconds.toString).toLong
            val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
            val newjsonBody      = jsonBody.as[JsObject] ++ Json.obj("expiration_date" -> expiration_date)
            env.datastores.rawDataStore
              .set(key, ByteString(newjsonBody.stringify), expires_in.seconds.toMillis.some)
              .map { _ => Right(token) }
          } else {
            val bodyJson         = resp.json
            val token            = bodyJson.select("access_token").as[String]
            val expires_in: Long =
              bodyJson.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
            val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
            val newjsonBody      = bodyJson.as[JsObject] ++ Json.obj("expiration_date" -> expiration_date)
            env.datastores.rawDataStore
              .set(key, ByteString(newjsonBody.stringify), expires_in.seconds.toMillis.some)
              .map { _ => Right(token) }
          }
        } else {
          Left((respBody, resp.status)).future
        }
      }
  }

  def fetchRefreshTheToken(
      refreshToken: String,
      config: OAuth2AuthModuleCallerConfig,
      authMod: OAuth2ModuleConfig
  )(using env: Env, ec: ExecutionContext): Future[JsValue] = {
    val ctype   = if (config.jsonPayload) "application/json" else "application/x-www-form-urlencoded"
    val builder =
      env.MtlsWs
        .url(authMod.tokenUrl, authMod.mtlsConfig)
        .withMethod("POST")
        .withHttpHeaders("Content-Type" -> ctype)
    builder
      .post(
        Map(
          "refresh_token" -> refreshToken,
          "grant_type"    -> "refresh_token",
          "client_id"     -> authMod.clientId,
          "client_secret" -> authMod.clientSecret,
          "scope"         -> authMod.scope
        )
      )(using writeableOf_urlEncodedSimpleForm)
      .map(_.json)
      .map { json =>
        val rtok      = json.select("refresh_token").asOpt[String].getOrElse(refreshToken)
        val tokenbody = json.as[JsObject] ++ Json.obj("refresh_token" -> rtok)
        tokenbody
      }
  }

  def tryRenewToken(key: String, config: OAuth2AuthModuleCallerConfig, authMod: OAuth2ModuleConfig)(using
      env: Env,
      ec: ExecutionContext
  ): Future[Either[String, String]] = {
    env.datastores.rawDataStore.get(key).flatMap {
      case None            => Left("no token found !").vfuture
      case Some(tokenBody) =>
        val tokenBodyJson = tokenBody.utf8String.parseJson.asObject
        tokenBodyJson.select("refresh_token").asOpt[String] match {
          case None               => Left("no refresh_token found !").vfuture
          case Some(refreshToken) =>
            fetchRefreshTheToken(refreshToken, config, authMod).flatMap { newTokenBody =>
              val rtok             = newTokenBody.select("refresh_token").asOpt[String].getOrElse(refreshToken)
              val expires_in: Long =
                newTokenBody.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
              val expiration_date  = DateTime.now().plusSeconds(expires_in.toInt).toDate.getTime
              val newnewTokenBody  =
                newTokenBody.as[JsObject] ++ Json.obj("refresh_token" -> rtok, "expiration_date" -> expiration_date)
              val token            = newnewTokenBody.select("access_token").as[String]
              env.datastores.rawDataStore
                .set(key, ByteString(newnewTokenBody.stringify), expires_in.seconds.toMillis.some)
                .map { _ => Right(token) }
            }
        }
    }
  }

  def isAlmostComplete(tokenBody: JsValue, config: OAuth2AuthModuleCallerConfig): Boolean = {
    val expires_in = tokenBody.select("expires_in").asOpt[Long].getOrElse(config.cacheTokenSeconds.toSeconds)
    val limit      = expires_in.toDouble * 0.1
    tokenBody.select("expiration_date").asOpt[Long] match {
      case None                      => false
      case Some(expiration_date_lng) =>
        val expiration_date = new DateTime(expiration_date_lng)
        val dur             = new org.joda.time.Duration(DateTime.now(), expiration_date)
        dur.toStandardSeconds.getSeconds <= limit
    }
  }

  def computeKey(env: Env, authMod: OAuth2ModuleConfig, route: NgRoute): String =
    s"${env.storageRoot}:plugins:oauth-caller-auth-module-plugin:${authMod.id}:${route.id}"

  override def transformRequest(
      ctx: NgTransformerRequestContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpRequest]] = {
    val rawConfig = ctx.cachedConfig(internalName)(OAuth2AuthModuleCallerConfig.format)
    rawConfig match {
      case None          => Left(BadRequest(Json.obj("error" -> "bad configuration"))).vfuture
      case Some(_config) =>
        val config = _config.applyEl(ctx.attrs)
        authModuleOf(config) match {
          case None          =>
            Left(BadRequest(Json.obj("error" -> "auth. module not found or not an OAuth2 module"))).vfuture
          case Some(authMod) =>
            val key = computeKey(env, authMod, ctx.route)
            env.datastores.rawDataStore.get(key).flatMap {
              case Some(tokenBody) =>
                val jsonToken = tokenBody.utf8String.parseJson
                val token     = jsonToken.select("access_token").asString
                if (isAlmostComplete(jsonToken, config)) {
                  tryRenewToken(key, config, authMod)
                }
                Right(
                  ctx.otoroshiRequest.copy(headers =
                    ctx.otoroshiRequest.headers + (config.headerName -> config.headerValueFormat.format(token))
                  )
                ).future
              case None            =>
                getToken(key, config, authMod).map {
                  case Left((body, status)) =>
                    Left(
                      Results.Unauthorized(
                        Json.obj("error" -> "unauthorized", "error_description" -> body, "error_status" -> status)
                      )
                    )
                  case Right(token)         =>
                    Right(
                      ctx.otoroshiRequest.copy(headers =
                        ctx.otoroshiRequest.headers + (config.headerName -> config.headerValueFormat.format(token))
                      )
                    )
                }
            }
        }
    }
  }

  override def transformResponse(
      ctx: NgTransformerResponseContext
  )(using env: Env, ec: ExecutionContext, mat: Materializer): Future[Either[Result, NgPluginHttpResponse]] = {
    val rawConfig = ctx.cachedConfig(internalName)(OAuth2AuthModuleCallerConfig.format)
    rawConfig match {
      case None          => Left(BadRequest(Json.obj("error" -> "bad configuration"))).vfuture
      case Some(_config) =>
        val config = _config.applyEl(ctx.attrs)
        authModuleOf(config) match {
          case None          =>
            Left(BadRequest(Json.obj("error" -> "auth. module not found or not an OAuth2 module"))).vfuture
          case Some(authMod) =>
            val key = computeKey(env, authMod, ctx.route)
            if (ctx.otoroshiResponse.status == 401) {
              tryRenewToken(key, config, authMod).flatMap {
                case Left(_)      =>
                  getToken(key, config, authMod).flatMap {
                    case Left((body, status)) =>
                      Left(
                        Results.Unauthorized(
                          Json.obj("error" -> "unauthorized", "error_description" -> body, "error_status" -> status)
                        )
                      ).vfuture
                    case Right(token)         =>
                      Future.failed[Either[Result, NgPluginHttpResponse]](new ForceRetryException(token))
                  }
                case Right(token) =>
                  Future.failed[Either[Result, NgPluginHttpResponse]](new ForceRetryException(token))
              }
            } else {
              Right(ctx.otoroshiResponse).future
            }
        }
    }
  }
}
