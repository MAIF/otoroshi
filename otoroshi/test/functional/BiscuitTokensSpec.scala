package functional

import org.biscuitsec.biscuit.crypto.{KeyPair, PublicKey}
import org.biscuitsec.biscuit.datalog.SymbolTable
import org.biscuitsec.biscuit.token.Biscuit
import org.biscuitsec.biscuit.token.builder.Block
import org.biscuitsec.biscuit.token.builder.Utils.*
import org.joda.time.DateTime
import otoroshi.events.GatewayEvent
import otoroshi.models.*
import otoroshi.next.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.*
import otoroshi.next.plugins.api.{NgPlugin, NgPluginHelper}
import otoroshi.plugins.biscuit.{BiscuitHelper, VerificationContext}
import play.api.libs.json.*
import play.api.libs.ws.WSBodyReadables.given
import play.api.libs.ws.WSBodyWritables.*
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest

import java.security.SecureRandom
import java.util.Base64
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.reflect.ClassTag

// the biscuits otoroshi gives and checks: sbt "testOnly functional.BiscuitTokensSpec"
class BiscuitTokensSpec extends PluginsTestSpecBase {

  private val keys   = new KeyPair(new SecureRandom())
  private val pubkey = keys.public_key().toHex

  private val apikey = ApiKey(
    clientId = "biscuit-tokens",
    clientSecret = "biscuit-tokens-secret",
    clientName = "biscuit-tokens",
    authorizedEntities = Seq.empty,
    metadata = Map("biscuit_privkey" -> keys.toHex, "team" -> "one")
  )

  private def plugin[T <: NgPlugin](config: JsValue)(using ct: ClassTag[T]): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[T], config = NgPluginInstanceConfig(config.as[JsObject]))

  private lazy val aRoute = NgFakeRoute.route("biscuit-tokens")

  // what a validation with this configuration answers for this token
  private def check(token: String, config: JsObject): Int = {
    val context = new VerificationContext {
      override def request: RequestHeader        = FakeRequest("GET", "/")
      override def descriptor: ServiceDescriptor = aRoute.legacy
      override def apikey: Option[ApiKey]        = None
      override def user: Option[PrivateAppsUser] = None
    }
    val biscuit = read(token)
    BiscuitHelper.verify(biscuit, biscuit.authorizer(), BiscuitHelper.readConfigFromJson(config), context) match {
      case Right(_)    => 200
      case Left(error) =>
        // tells why in the log of a failed run
        logger.info(error.toString)
        403
    }
  }

  // the status of a call with each of these tokens on a route that validates the biscuits with this configuration
  private def call(tokens: Seq[String], config: JsObject): Seq[Int] = {
    val target = TargetService.jsonFull(None, "/", _ => (200, Json.obj(), List.empty)).await()
    val route  = aRoute.copy(
      frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath("biscuit-tokens.oto.tools"))),
      backend = aRoute.backend.copy(
        targets = Seq(NgTarget(id = "backend", hostname = "127.0.0.1", port = target.port, tls = false)),
        root = "/"
      ),
      plugins = NgPlugins(Seq(plugin[NgBiscuitValidator](Json.obj("public_key" -> pubkey, "enforce" -> true) ++ config)))
    )
    createOtoroshiRoute(route).futureValue._2 mustBe 201
    try tokens.map { token =>
      ws.url(s"http://127.0.0.1:$port/")
        .withHttpHeaders("Host" -> "biscuit-tokens.oto.tools", "Authorization" -> s"Bearer $token")
        .get()
        .futureValue
        .status
    } finally {
      deleteOtoroshiRoute(route).futureValue
      target.stop()
    }
  }

  private def issue(
      key: ApiKey = apikey,
      privkey: Option[String] = None,
      checks: Seq[String] = Seq.empty,
      expiration: FiniteDuration = 1.hour
  ): Either[String, String] = BiscuitHelper.issue(key, privkey, checks, Seq.empty, Seq.empty, expiration, "https://issuer")

  // a token as the client credentials plugins made them, without a check on its end
  private def withoutCheck(end: DateTime): String = {
    val block = new Block()
    block.add_fact(fact("token_exp", Seq(s("authority"), date(end.toDate)).asJava))
    Biscuit.make(new SecureRandom(), keys, block.build(new SymbolTable())).serialize_b64url()
  }

  private def read(token: String): Biscuit = Biscuit.from_b64url(token, new PublicKey(biscuit.format.schema.Schema.PublicKey.Algorithm.Ed25519, pubkey))

  "A biscuit given for an apikey" should {

    "be good until its end only, for any verifier that gives the time" in {
      val token = issue().getOrElse(fail("no token"))
      check(token, Json.obj()) mustBe 200
      val short = issue(expiration = 2.seconds).getOrElse(fail("no token"))
      // without the plugin of otoroshi: the check is in the token
      def verified: Boolean = scala.util.Try(read(short).authorizer().set_time().allow().authorize()).isSuccess
      verified mustBe true
      Thread.sleep(3000)
      verified mustBe false
      check(short, Json.obj()) mustBe 403
    }

    "be refused after its end when it was made without a check" in {
      check(withoutCheck(DateTime.now().plusHours(1)), Json.obj()) mustBe 200
      check(withoutCheck(DateTime.now().minusMinutes(1)), Json.obj()) mustBe 403
    }

    "not be given when one of its checks cannot be read" in {
      issue(checks = Seq("check if operation(\"read\")")).isRight mustBe true
      issue(checks = Seq("check if operation(\"read\");")).isRight mustBe true
      issue(checks = Seq("check if operation(\"read\"), and more")).isLeft mustBe true
      issue(checks = Seq("chek if operation(\"read\")")).isLeft mustBe true
      issue(key = apikey.copy(metadata = apikey.metadata + ("biscuit_checks" -> """["chek if true"]"""))).isLeft mustBe true
      issue(key = apikey.copy(metadata = apikey.metadata + ("biscuit_checks" -> "not json"))).isLeft mustBe true
      issue(key = apikey.copy(metadata = Map.empty)).isLeft mustBe true
      issue(key = apikey.copy(metadata = Map.empty), privkey = Some(keys.toHex)).isRight mustBe true
    }

    "be signed by the key of the former metadata too" in {
      val token = issue(key = apikey.copy(metadata = Map("biscuit_pubkey" -> keys.toHex))).getOrElse(fail("no token"))
      check(token, Json.obj()) mustBe 200
    }
  }

  "The validation of a biscuit" should {

    "refuse the tokens when one of its checks cannot be read" in {
      val token = issue().getOrElse(fail("no token"))
      check(token, Json.obj("checks" -> Json.arr("check if operation(\"read\")"))) mustBe 200
      check(token, Json.obj("checks" -> Json.arr("check if operation(\"write\")"))) mustBe 403
      check(token, Json.obj("checks" -> Json.arr("chek if operation(\"write\")"))) mustBe 403
      check(token, Json.obj("checks" -> Json.arr("check if operation(\"read\"), oops"))) mustBe 403
    }

    "refuse a token by any of its revocation identifiers" in {
      val token      = issue().getOrElse(fail("no token"))
      val identifier = read(token).revocation_identifiers().asScala.head
      val attenuated = {
        val block = new Block()
        block.add_check("check if operation(\"read\")")
        read(token).attenuate(block)
      }
      def refused(id: String, value: String = token): Boolean =
        check(value, Json.obj("revocation_ids" -> Json.arr("other", id))) == 403
      refused("another-one") mustBe false
      refused(identifier.toHex) mustBe true
      refused(identifier.toHex.toUpperCase) mustBe true
      refused(Base64.getEncoder.encodeToString(identifier.getBytes)) mustBe true
      refused(Base64.getUrlEncoder.withoutPadding().encodeToString(identifier.getBytes)) mustBe true
      // the tokens made from a revoked one are revoked too
      refused(identifier.toHex, attenuated.serialize_b64url()) mustBe true
      refused(attenuated.revocation_identifiers().asScala.last.toHex, attenuated.serialize_b64url()) mustBe true
      refused(attenuated.revocation_identifiers().asScala.last.toHex) mustBe false
    }

    "still look at the revocation facts of the issuer" in {
      val block = new Block()
      block.add_fact(fact("revocation_id", Seq(string("given-by-the-issuer")).asJava))
      val token = Biscuit.make(new SecureRandom(), keys, block.build(new SymbolTable())).serialize_b64url()
      check(token, Json.obj("revocation_ids" -> Json.arr("another-one"))) mustBe 200
      check(token, Json.obj("revocation_ids" -> Json.arr("given-by-the-issuer"))) mustBe 403
    }
  }

  "A route that validates the biscuits" should {

    "refuse the revoked tokens and the ones that are over" in {
      val good    = issue().getOrElse(fail("no token"))
      val revoked = issue().getOrElse(fail("no token"))
      val ids     = Json.arr(read(revoked).revocation_identifiers().asScala.head.toHex)
      call(Seq(good, revoked, withoutCheck(DateTime.now().minusMinutes(1))), Json.obj("revocation_ids" -> ids)) mustBe
        Seq(200, 403, 403)
    }
  }

  "The private key of the biscuits" should {

    "not be shown with the metadata of the apikey" in {
      val both = apikey.copy(metadata = apikey.metadata + ("biscuit_pubkey" -> "former-key"))
      (both.lightJson \ "metadata").as[JsObject] mustBe Json.obj("team" -> "one")
      both.metadataJson mustBe Json.obj("team" -> "one")
      ApiKey._fmt.reads(both.toJson).get.metadata mustBe both.metadata
      GatewayEvent.isSecretField("biscuit_privkey") mustBe true
      GatewayEvent.isSecretField("biscuit_pubkey") mustBe true
    }
  }

  "The token endpoint" should {

    "give biscuits that end, and tell when it cannot make one" in {
      def set(config: JsObject): Unit = {
        val current = env.datastores.globalConfigDataStore.latest()
        val plugins = NgPlugins(Seq(plugin[NgClientCredentials](config)))
        val updated = current.copy(plugins =
          current.plugins.copy(enabled = true, config = Json.obj("ng" -> plugins.json))
        )
        env.datastores.globalConfigDataStore.set(updated).futureValue
        Thread.sleep(3000)
      }
      def ask(): (Int, JsValue) = {
        val resp = ws
          .url(s"http://127.0.0.1:$port/.well-known/otoroshi/oauth/token")
          .withHttpHeaders("Host" -> "biscuit-tokens-oauth.oto.tools", "Content-Type" -> "application/json")
          .post(
            Json
              .obj(
                "grant_type"    -> "client_credentials",
                "client_id"     -> apikey.clientId,
                "client_secret" -> apikey.clientSecret,
                "bearer_kind"   -> "biscuit"
              )
              .toString
          )
          .futureValue
        (resp.status, scala.util.Try(Json.parse(resp.body[String])).getOrElse(JsNull))
      }
      env.datastores.apiKeyDataStore.set(apikey)(using env.otoroshiExecutionContext, env).futureValue
      set(Json.obj("secure" -> false, "expiration" -> 3600000))
      val (status, body) = ask()
      withClue(s"$body ") { status mustBe 200 }
      (body \ "expires_in").as[Long] mustBe 3600L
      val token          = (body \ "access_token").as[String]
      read(token).print() must include("check if time(")
      check(token, Json.obj()) mustBe 200
      set(Json.obj("secure" -> false, "biscuit" -> Json.obj("checks" -> Json.arr("chek if true"))))
      ask()._1 mustBe 500
    }
  }
}
