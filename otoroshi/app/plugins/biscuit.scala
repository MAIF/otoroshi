package otoroshi.plugins.biscuit

import org.apache.pekko.http.scaladsl.util.FastFuture
import org.biscuitsec.biscuit.crypto.*
import org.biscuitsec.biscuit.datalog.{RunLimits, SymbolTable}
import org.biscuitsec.biscuit.error.Error
import org.biscuitsec.biscuit.token.builder.Term.Str
import org.biscuitsec.biscuit.token.builder.Utils.{date, fact, s as symbol, string}
import org.biscuitsec.biscuit.token.builder.parser.Parser
import org.biscuitsec.biscuit.token.{Authorizer, Biscuit}
import org.joda.time.DateTime
import otoroshi.env.Env
import otoroshi.models.{ApiKey, PrivateAppsUser, ServiceDescriptor}
import otoroshi.next.plugins.api.{NgPluginCategory, NgPluginVisibility, NgStep}
import otoroshi.script.*
import otoroshi.security.IdGenerator
import otoroshi.utils.cache.Caches
import otoroshi.utils.crypto.Signatures
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.{JsObject, JsValue, Json}
import play.api.mvc.{RequestHeader, Results}

import java.security.SecureRandom
import java.util.{Base64, Date}
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

object vavr_implicits {
  implicit class BetterVavrEither[L, R](val either: io.vavr.control.Either[L, R]) extends AnyVal {
    def asScala: Either[L, R] = {
      if (either.isLeft) {
        Left[L, R](either.getLeft)
      } else {
        Right[L, R](either.get())
      }
    }
  }
}

case class BiscuitConfig(
    publicKey: Option[String],
    checks: Seq[String],
    facts: Seq[String],
    resources: Seq[String],
    rules: Seq[String],
    revocation_ids: Seq[String],
    extractor: String,
    extractorName: String,
    enforce: Boolean
)

object BiscuitConfig {
  val example: JsObject = Json.obj(
    "publicKey"      -> "xxxxxx",
    "checks"         -> Json.arr(),
    "facts"          -> Json.arr(),
    "resources"      -> Json.arr(),
    "rules"          -> Json.arr(),
    "revocation_ids" -> Json.arr(),
    "enforce"        -> false,
    "extractor"      -> Json.obj(
      "type" -> "header",
      "name" -> "Authorization"
    )
  )
}

trait VerificationContext {
  def request: RequestHeader
  def descriptor: ServiceDescriptor
  def apikey: Option[ApiKey]
  def user: Option[PrivateAppsUser]
}

case class PreRoutingVerifierContext(ctx: PreRoutingContext, apk: ApiKey) extends VerificationContext {
  override def request: RequestHeader        = ctx.request
  override def descriptor: ServiceDescriptor = ctx.descriptor
  override def apikey: Option[ApiKey]        = apk.some
  override def user: Option[PrivateAppsUser] = None
}

case class AccessValidatorContext(ctx: AccessContext) extends VerificationContext {
  override def request: RequestHeader        = ctx.request
  override def descriptor: ServiceDescriptor = ctx.descriptor
  override def apikey: Option[ApiKey]        = ctx.apikey
  override def user: Option[PrivateAppsUser] = ctx.user
}

sealed trait BiscuitToken {
  def token: String
}
case class PubKeyBiscuitToken(token: String) extends BiscuitToken
case class SealedBiscuitToken(token: String) extends BiscuitToken

object BiscuitHelper {

  import scala.jdk.CollectionConverters.*

  private val logger     = Logger("otoroshi-plugins-biscuit")
  // an expression that cannot be read is logged once a minute, not for each request
  private val unreadable = Caches.expireAfterWrite[String, Boolean](1.minute, 1000)

  private type Parsed[A] =
    io.vavr.control.Either[org.biscuitsec.biscuit.token.builder.parser.Error, io.vavr.Tuple2[String, A]]

  // an expression is read as a whole: a parser can stop at the first thing it does not know, and give back the rest
  private def read[A](kind: String, text: String, parser: String => Parsed[A]): Either[String, A] = {
    val result = Try(parser(text.trim.stripSuffix(";"))) match {
      case Failure(e)                     => Left(e.getMessage)
      case Success(res) if res.isLeft     => Left(res.getLeft.toString)
      case Success(res)                   =>
        val rest = res.get()._1.trim
        if (rest.isEmpty) Right(res.get()._2) else Left(s"unexpected text '$rest'")
    }
    result.left.map { error =>
      if (unreadable.getIfPresent(s"$kind-$text").isEmpty) {
        unreadable.put(s"$kind-$text", true)
        logger.error(s"the biscuit $kind '$text' cannot be read: $error")
      }
      s"the $kind '$text' cannot be read"
    }
  }

  // the checks are what restricts a token: all of them have to be read, or none is used
  def readChecks(checks: Seq[String]): Either[String, Seq[org.biscuitsec.biscuit.token.builder.Check]] =
    checks.foldLeft[Either[String, Seq[org.biscuitsec.biscuit.token.builder.Check]]](Right(Seq.empty)) {
      case (Left(error), _)     => Left(error)
      case (Right(seq), check)  => read("check", check, Parser.check).map(c => seq :+ c)
    }

  // a missing fact or a missing rule gives nothing more to the holder of a token
  def readFacts(facts: Seq[String]): Seq[org.biscuitsec.biscuit.token.builder.Fact] =
    facts.flatMap(f => read("fact", f, Parser.fact).toOption)

  def readRules(rules: Seq[String]): Seq[org.biscuitsec.biscuit.token.builder.Rule] =
    rules.flatMap(r => read("rule", r, Parser.rule).toOption)

  def readConfigFromJson(rawConfig: JsValue): BiscuitConfig = {
    BiscuitConfig(
      publicKey = (rawConfig \ "publicKey").asOpt[String].orElse((rawConfig \ "public_key").asOpt[String]),
      checks = (rawConfig \ "checks").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      facts = (rawConfig \ "facts").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      resources = (rawConfig \ "resources").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      rules = (rawConfig \ "rules").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      revocation_ids = (rawConfig \ "revocation_ids").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      extractor = (rawConfig \ "extractor" \ "type").asOpt[String].getOrElse("header"),
      extractorName = (rawConfig \ "extractor" \ "name").asOpt[String].getOrElse("Authorization"),
      enforce = (rawConfig \ "enforce").asOpt[Boolean].getOrElse(false)
    )
  }

  def readConfig(name: String, ctx: ContextWithConfig): BiscuitConfig = {
    val rawConfig = ctx.configFor(name)
    readConfigFromJson(rawConfig)
  }

  def readOrWrite(method: String): String =
    method match {
      case "DELETE"  => "write"
      case "GET"     => "read"
      case "HEAD"    => "read"
      case "OPTIONS" => "read"
      case "PATCH"   => "write"
      case "POST"    => "write"
      case "PUT"     => "write"
      case _         => "none"
    }

  def extractToken(req: RequestHeader, config: BiscuitConfig): Option[BiscuitToken] = {
    (config.extractor match {
      case "header" => req.headers.get(config.extractorName)
      case "query"  => req.getQueryString(config.extractorName)
      case "cookie" => req.cookies.get(config.extractorName).map(_.value)
      case _        => None
    }).map { token =>
      val tokenValue = token
        .replace("Bearer ", "")
        .replace("Biscuit ", "")
        .replace("biscuit: ", "")
        .replace("sealed-biscuit: ", "")
        .trim
      PubKeyBiscuitToken(tokenValue)
    }
  }

  // the end of the tokens made by the client credentials plugins, that have no check on it when they were made before
  // the plugins added one
  private val expirationRule = org.biscuitsec.biscuit.token.builder.Utils.rule(
    "token_exp_res",
    Seq(org.biscuitsec.biscuit.token.builder.Utils.`var`("end")).asJava,
    Seq(
      org.biscuitsec.biscuit.token.builder.Utils.pred(
        "token_exp",
        Seq(symbol("authority"), org.biscuitsec.biscuit.token.builder.Utils.`var`("end")).asJava
      )
    ).asJava
  )

  private val revocationRule = org.biscuitsec.biscuit.token.builder.Utils.rule(
    "revocation_id_res",
    Seq(org.biscuitsec.biscuit.token.builder.Utils.`var`("id")).asJava,
    Seq(
      org.biscuitsec.biscuit.token.builder.Utils.pred(
        "revocation_id",
        Seq(org.biscuitsec.biscuit.token.builder.Utils.`var`("id")).asJava
      )
    ).asJava
  )

  // the ones of the library, with more than its 5 ms: a good token is refused when they are over, which a pause of the
  // garbage collector is enough for
  private def limits: RunLimits = new RunLimits(1000, 100, java.time.Duration.ofMillis(50))

  private def isExpired(verifier: Authorizer): Boolean = {
    val now = System.currentTimeMillis() / 1000L
    verifier.query(expirationRule, limits).asScala.flatMap(_.terms().asScala.headOption).exists {
      case end: org.biscuitsec.biscuit.token.builder.Term.Date => end.getValue <= now
      case _                                                   => false
    }
  }

  // a token is revoked by one of its identifiers, made from the signature of each of its blocks and written in
  // hexadecimal or in base64, or by a `revocation_id` fact written by its issuer
  private def isRevoked(biscuit: Biscuit, verifier: Authorizer, revocationIds: Seq[String]): Boolean = {
    revocationIds.nonEmpty && {
      val facts = verifier.query(revocationRule, limits).asScala.flatMap(_.terms().asScala.headOption).collect {
        case id: Str => id.getValue
      }
      revocationIds.exists(id => facts.contains(id)) || biscuit.revocation_identifiers().asScala.exists { identifier =>
        val hex    = identifier.toHex
        val base64 = Base64.getUrlEncoder.withoutPadding().encodeToString(identifier.getBytes)
        revocationIds.map(_.trim).exists { id =>
          id.equalsIgnoreCase(hex) || id.replace('+', '-').replace('/', '_').replace("=", "") == base64
        }
      }
    }
  }

  def verify(biscuit: Biscuit, verifier: Authorizer, config: BiscuitConfig, ctx: VerificationContext)(using
      env: Env
  ): Either[org.biscuitsec.biscuit.error.Error, Unit] = {
    readChecks(config.checks) match {
      case Left(error)   => Left(new Error.FormatError.DeserializationError(error))
      case Right(checks) =>
        Try(authorize(biscuit, verifier, config, checks, ctx)) match {
          case Success(result)                                            => result
          case Failure(err: org.biscuitsec.biscuit.error.Error)           => Left(err)
          case Failure(_)                                                 => Left(new Error.InternalError())
        }
    }
  }

  private def authorize(
      biscuit: Biscuit,
      verifier: Authorizer,
      config: BiscuitConfig,
      checks: Seq[org.biscuitsec.biscuit.token.builder.Check],
      ctx: VerificationContext
  )(using env: Env): Either[org.biscuitsec.biscuit.error.Error, Unit] = {
    verifier.set_time()
    verifier.add_fact(s"""operation("${readOrWrite(ctx.request.method)}")""")
    verifier.add_fact(
      fact(
        "resource",
        Seq(
          string(ctx.request.method.toLowerCase()),
          string(ctx.request.theDomain),
          string(ctx.request.thePath)
        ).asJava
      )
    )
    verifier.add_fact(fact("req_path", Seq(string(ctx.request.thePath)).asJava))
    verifier.add_fact(fact("req_domain", Seq(string(ctx.request.theDomain)).asJava))
    verifier.add_fact(fact("req_method", Seq(string(ctx.request.method.toLowerCase())).asJava))
    verifier.add_fact(fact("descriptor_id", Seq(string(ctx.descriptor.id)).asJava))
    ctx.apikey.foreach { apikey =>
      apikey.tags.foreach(tag => verifier.add_fact(fact("apikey_tag", Seq(string(tag)).asJava)))
      apikey.visibleMetadata.foreach(tuple =>
        verifier.add_fact(fact("apikey_meta", Seq(string(tuple._1), string(tuple._2)).asJava))
      )
    }
    ctx.user.foreach { user =>
      user.metadata.foreach(tuple =>
        verifier.add_fact(fact("user_meta", Seq(string(tuple._1), string(tuple._2)).asJava))
      )
    }
    config.resources.foreach(r => verifier.add_fact(s"""resource("${r}")"""))
    checks.foreach(r => verifier.add_check(r))
    readFacts(config.facts).foreach(r => verifier.add_fact(r))
    readRules(config.rules).foreach(r => verifier.add_rule(r))
    if (isRevoked(biscuit, verifier, config.revocation_ids)) {
      Left(new Error.FormatError.DeserializationError("revoked token"))
    } else if (isExpired(verifier)) {
      Left(new Error.FormatError.DeserializationError("expired token"))
    } else {
      // TODO: here, add rules from config, query some stuff, etc ..
      Try(verifier.allow().authorize(limits)).toEither match {
        case Left(err: org.biscuitsec.biscuit.error.Error) => Left(err)
        case Left(err)                                     => Left(new org.biscuitsec.biscuit.error.Error.InternalError())
        case Right(_)                                      => Right(())
      }
    }
  }

  // the token the client credentials plugins give for an apikey. Its checks are the ones of the plugin and of the
  // apikey, with the one on its end: every verifier that gives the time then refuses it once it is over
  def issue(
      apikey: ApiKey,
      privkey: Option[String],
      checks: Seq[String],
      facts: Seq[String],
      rules: Seq[String],
      expiration: FiniteDuration,
      issuer: String
  ): Either[String, String] = Try {
    def fromApikey(name: String): Seq[String] =
      apikey.metadata.get(name).map(value => Json.parse(value).as[Seq[String]]).getOrElse(Seq.empty)

    val now = DateTime.now()
    val end = now.plus(expiration.toMillis)
    for {
      key           <- signingKeyOf(apikey).orElse(privkey).toRight("there is no private key to sign the biscuits")
      expiry         = s"check if time($$time), $$time < ${end.toDate.toInstant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)}"
      allChecks     <- readChecks((checks ++ fromApikey("biscuit_checks")) :+ expiry)
    } yield {
      val block = new org.biscuitsec.biscuit.token.builder.Block()
      block.add_fact(fact("token_id", Seq(symbol("authority"), string(IdGenerator.uuid)).asJava))
      block.add_fact(fact("token_exp", Seq(symbol("authority"), date(end.toDate)).asJava))
      block.add_fact(fact("token_iat", Seq(symbol("authority"), date(now.toDate)).asJava))
      block.add_fact(fact("token_nbf", Seq(symbol("authority"), date(now.toDate)).asJava))
      block.add_fact(fact("token_iss", Seq(symbol("authority"), string(issuer)).asJava))
      block.add_fact(fact("token_aud", Seq(symbol("authority"), symbol("otoroshi")).asJava))
      block.add_fact(fact("client_id", Seq(symbol("authority"), string(apikey.clientId)).asJava))
      block.add_fact(
        fact(
          "client_sign",
          Seq(symbol("authority"), string(Signatures.hmacSha256Sign(apikey.clientId, apikey.clientSecret))).asJava
        )
      )
      allChecks.foreach(c => block.add_check(c))
      readFacts(facts ++ fromApikey("biscuit_facts")).foreach(f => block.add_fact(f))
      readRules(rules ++ fromApikey("biscuit_rules")).foreach(r => block.add_rule(r))
      Biscuit.make(new SecureRandom(), new KeyPair(key), block.build(new SymbolTable())).serialize_b64url()
    }
  } match {
    case Success(result) => result
    case Failure(e)      =>
      logger.error(s"no biscuit can be made for the apikey '${apikey.clientId}'", e)
      Left("the biscuit cannot be made")
  }

  // the private key of the biscuits of an apikey, in its metadata
  private def signingKeyOf(apikey: ApiKey): Option[String] =
    apikey.metadata.get(ApiKey.biscuitPrivkeyMetadataKey).orElse {
      apikey.metadata.get(ApiKey.legacyBiscuitPrivkeyMetadataKey).map { key =>
        val name = s"${ApiKey.legacyBiscuitPrivkeyMetadataKey}-${apikey.clientId}"
        if (unreadable.getIfPresent(name).isEmpty) {
          unreadable.put(name, true)
          logger.warn(
            s"the metadata '${ApiKey.legacyBiscuitPrivkeyMetadataKey}' of the apikey '${apikey.clientId}' holds a private key: it was shown with the other metadata of the apikey, use a new key in '${ApiKey.biscuitPrivkeyMetadataKey}'"
          )
        }
        key
      }
    }
}

// MIGRATED
class BiscuitExtractor extends PreRouting {

  import scala.jdk.CollectionConverters.*

  override def name: String = "Apikey from Biscuit token extractor"

  override def defaultConfig: Option[JsObject] = BiscuitConfig.example.some

  override def description: Option[String] = {
    s"""This plugin extract an from a Biscuit token where the biscuit has an #authority fact 'client_id' containing
       |apikey client_id and an #authority fact 'client_sign' that is the HMAC256 signature of the apikey client_id with the apikey client_secret
       |
       |This plugin can accept the following configuration
       |
       |```json
       |${defaultConfig.get.prettify}
       |```
    """.stripMargin.some
  }

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.PreRoute)

  // TODO: check if it's a bug, first letter is missing in parsed rule (lient_id instead of client_id)
  // val ruleTuple = Parser.rule("client_id($id) <- client_id(#authority, $id) @ []").get()
  val client_id_rule = org.biscuitsec.biscuit.token.builder.Utils.rule(
    "client_id_res",
    Seq(org.biscuitsec.biscuit.token.builder.Utils.`var`("id")).asJava,
    Seq(
      org.biscuitsec.biscuit.token.builder.Utils.pred(
        "client_id",
        Seq(
          org.biscuitsec.biscuit.token.builder.Utils.s("authority"),
          org.biscuitsec.biscuit.token.builder.Utils.`var`("id")
        ).asJava
      )
    ).asJava
  )

  val client_sign_rule = org.biscuitsec.biscuit.token.builder.Utils.rule(
    "client_sign_res",
    Seq(org.biscuitsec.biscuit.token.builder.Utils.`var`("sign")).asJava,
    Seq(
      org.biscuitsec.biscuit.token.builder.Utils.pred(
        "client_sign",
        Seq(
          org.biscuitsec.biscuit.token.builder.Utils.s("authority"),
          org.biscuitsec.biscuit.token.builder.Utils.`var`("sign")
        ).asJava
      )
    ).asJava
  )

  def testing(): Unit = {

    import org.biscuitsec.biscuit.token.builder.Block
    import org.biscuitsec.biscuit.token.builder.Utils.*

    val client_id         = "tdrw4ixcssyvljrq"
    val client_secret     = "pdpzme7xpg58y1za0yqyihycschnq74iu7437qqfjor0h3jeo505n6w4ofg1pa17"
    val signed            = Signatures.hmacSha256Sign(client_id, client_secret)
    val rng               = new SecureRandom()
    val root              = new KeyPair(rng)
    val symbols           = new SymbolTable()
    val authority_builder = new org.biscuitsec.biscuit.token.builder.Block()
    authority_builder.add_fact(fact("client_id", Seq(s("authority"), string(client_id)).asJava))
    authority_builder.add_fact(fact("client_sign", Seq(s("authority"), string(signed)).asJava))
    val biscuit           = Biscuit.make(rng, root, authority_builder.build(symbols))
    // println(s"public_key: ${root.public_key().toHex}")
    // println(s"curl http://biscuit.oto.tools:9999 -H 'Authorization: Bearer ${biscuit.serialize_b64url()}'")
  }

  def unauthorized(error: JsObject): Future[Unit] = {
    FastFuture.failed(PreRoutingErrorWithResult(Results.Unauthorized(error)))
  }

  override def preRoute(ctx: PreRoutingContext)(using env: Env, ec: ExecutionContext): Future[Unit] = {
    val config = BiscuitHelper.readConfig("BiscuitExtractor", ctx)

    def verification(biscuit: Biscuit, verifier: Authorizer): Future[Unit] = {
      val client_id: Option[String]   = Try(verifier.query(client_id_rule)).toOption
        .map(_.asScala)
        .flatMap(_.headOption)
        .filter(_.name() == "client_id_res")
        .map(_.terms().asScala)
        .flatMap(_.headOption)
        .flatMap {
          case str: Str => str.getValue().some
          case _        => None
        }
      val client_sign: Option[String] = Try(verifier.query(client_sign_rule)).toOption
        .map(_.asScala)
        .flatMap(_.headOption)
        .filter(_.name() == "client_sign_res")
        .map(_.terms().asScala)
        .flatMap(_.headOption)
        .flatMap {
          case str: Str => str.getValue().some
          case _        => None
        }
      (client_id, client_sign) match {
        case (Some(client_id), Some(client_sign)) => {
          env.datastores.apiKeyDataStore.findById(client_id).flatMap {
            // an alias key (ApiRef.credential) has no secret of its own to sign with: it is refused like an inactive key
            case Some(apikey) if (apikey.isInactive() || apikey.isAlias) && config.enforce =>
              unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> "bad_apikey"))
            case Some(apikey) if apikey.isInactive() || apikey.isAlias => ().future
            case Some(apikey)                                          => {
              val nextSignedOk = apikey.rotation.nextSecret
                .map(s => Signatures.hmacSha256Sign(client_id, s))
                .contains(client_sign)
              val signed       = Signatures.hmacSha256Sign(client_id, apikey.clientSecret)
              if (signed == client_sign || nextSignedOk) {
                BiscuitHelper.verify(biscuit, verifier, config, PreRoutingVerifierContext(ctx, apikey)) match {
                  case Left(err) if config.enforce =>
                    unauthorized(
                      Json.obj("error" -> "unauthorized", "error_description" -> s"verification error: $err")
                    )
                  case Left(_)                     => ().future
                  case Right(_)                    => {
                    // println(biscuit.print())
                    // println(verifier.print_world())
                    ctx.attrs.put(otoroshi.plugins.Keys.ApiKeyKey -> apikey)
                    ().future
                  }
                }
              } else if (config.enforce) {
                unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> "bad_apikey"))
              } else {
                ().future
              }
            }
            case _                                                     => ().future
          }
        }
        case _                                    => ().future
      }
    }

    BiscuitHelper.extractToken(ctx.request, config) match {
      case Some(PubKeyBiscuitToken(token)) => {
        val pubkey = new PublicKey(biscuit.format.schema.Schema.PublicKey.Algorithm.Ed25519, config.publicKey.get)
        Try(Biscuit.from_b64url(token, pubkey)).toEither match {
          case Left(err) if config.enforce =>
            unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> s"deserialization error: $err"))
          case Left(_)                     => ().future
          case Right(biscuit)              =>
            Try(biscuit.verify(pubkey)).toEither match {
              case Left(err) if config.enforce =>
                unauthorized(Json.obj("error" -> "unauthorized", "error_description" -> s"verifier error: $err"))
              case Left(_)                     => ().future
              case Right(biscuit)              => verification(biscuit, biscuit.authorizer())
            }
        }
      }
      case _                               => ().future
    }
  }
}

// MIGRATED
class BiscuitValidator extends AccessValidator {

  override def name: String = "Biscuit token validator"

  override def defaultConfig: Option[JsObject] = BiscuitConfig.example.some

  override def description: Option[String] = {
    s"""This plugin validates a Biscuit token.
       |
       |This plugin can accept the following configuration
       |
       |```json
       |${defaultConfig.get.prettify}
       |```
    """.stripMargin.some
  }

  override def visibility: NgPluginVisibility    = NgPluginVisibility.NgUserLand
  override def categories: Seq[NgPluginCategory] = Seq(NgPluginCategory.AccessControl)
  override def steps: Seq[NgStep]                = Seq(NgStep.ValidateAccess)

  override def canAccess(ctx: AccessContext)(using env: Env, ec: ExecutionContext): Future[Boolean] = {
    val config = BiscuitHelper.readConfig("BiscuitValidator", ctx)
    BiscuitHelper.extractToken(ctx.request, config) match {
      case Some(PubKeyBiscuitToken(token)) => {
        val pubkey = new PublicKey(biscuit.format.schema.Schema.PublicKey.Algorithm.Ed25519, config.publicKey.get)
        Try(Biscuit.from_b64url(token, pubkey)).toEither match {
          case Left(_)        => false.future
          case Right(biscuit) =>
            Try(biscuit.verify(pubkey)).toEither match {
              case Left(_)         => false.future
              case Right(verifier) => {
                BiscuitHelper.verify(verifier, verifier.authorizer(), config, AccessValidatorContext(ctx)) match {
                  case Left(_)  => false.future
                  case Right(_) => true.future
                }
              }
            }
        }
      }
      case _ if config.enforce             => false.future
      case _ if !config.enforce            => true.future
      case other => throw new IllegalStateException(s"unreachable case: $other")
    }
  }
}
