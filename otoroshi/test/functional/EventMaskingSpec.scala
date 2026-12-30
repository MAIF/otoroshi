package functional

import otoroshi.events.{GatewayEvent, Header}
import otoroshi.models.HSAlgoSettings
import play.api.libs.json.Json

// the masking applied to exported gateway events: credential header values, and the secret fields of the
// configurations an event embeds. the wiring in GatewayEvent.writes is checked by GatewayEventSecretsSpec
class EventMaskingSpec extends org.scalatest.wordspec.AnyWordSpec with org.scalatest.matchers.must.Matchers {

  "GatewayEvent.maskHeaders" should {

    "mask the values of the credential headers, whatever their case, and keep the others" in {
      val headers = Seq(Header("Authorization", "Bearer abc"), Header("Cookie", "session=x"), Header("X-Trace", "t1"))
      GatewayEvent.maskHeaders(headers, Set("authorization", "cookie")) mustBe Seq(
        Header("Authorization", GatewayEvent.masked),
        Header("Cookie", GatewayEvent.masked),
        Header("X-Trace", "t1")
      )
    }
  }

  "GatewayEvent.maskSecrets" should {

    "mask secret fields at any depth, in objects and arrays" in {
      val json = Json.obj(
        "id"      -> "route-1",
        "plugins" -> Json.arr(
          Json.obj("config" -> Json.obj("secret" -> "s3cr3t", "ttl" -> 10)),
          Json.obj("config" -> Json.obj("client_secret" -> "cs", "clientSecret" -> "cs2", "client_id" -> "id"))
        ),
        "backend" -> Json.obj("client" -> Json.obj("proxy" -> Json.obj("host" -> "p", "password" -> "pw")))
      )
      GatewayEvent.maskSecrets(json) mustBe Json.obj(
        "id"      -> "route-1",
        "plugins" -> Json.arr(
          Json.obj("config" -> Json.obj("secret" -> GatewayEvent.masked, "ttl" -> 10)),
          Json.obj(
            "config" -> Json.obj(
              "client_secret" -> GatewayEvent.masked,
              "clientSecret"  -> GatewayEvent.masked,
              "client_id"     -> "id"
            )
          )
        ),
        "backend" -> Json.obj("client" -> Json.obj("proxy" -> Json.obj("host" -> "p", "password" -> GatewayEvent.masked)))
      )
    }

    "mask the secret of a jwt verifier" in {
      (GatewayEvent.maskSecrets(HSAlgoSettings(512, "verifier-secret").asJson) \ "secret").as[String] mustBe
      GatewayEvent.masked
    }

    "keep empty values, and values that are not strings, as they are" in {
      GatewayEvent.maskSecrets(Json.obj("secret" -> "", "token" -> 42, "password" -> Json.obj("x" -> 1))) mustBe
      Json.obj("secret" -> "", "token" -> 42, "password" -> Json.obj("x" -> 1))
    }

    "recognise the secret fields by the end of their name" in {
      Seq(
        "secret", "clientSecret", "client_secret", "Otoroshi-Client-Secret", "nextSecret", "consumerSecret", "password",
        "adminPassword", "userPassword", "privateKey", "private_key", "token", "access_token", "refreshToken", "bearer",
        "apikey", "api_key", "apiKeyPrivate", "secretKey", "clientCertKey", "triggerKey", "keyPass", "authorization"
      ).foreach(name => withClue(name)(GatewayEvent.isSecretField(name) mustBe true))
      Seq(
        "id", "client_id", "tokenUrl", "secretName", "passwordPolicy", "publicKey", "key", "headerName", "oauth_token_uri"
      ).foreach(name => withClue(name)(GatewayEvent.isSecretField(name) mustBe false))
    }
  }

  "GatewayEvent.maskUrl" should {

    "mask the values of the secret parameters, and keep the rest as it is" in {
      val m = GatewayEvent.masked
      GatewayEvent.maskUrl("/a?password=p%26w&b=c&access_token=t&d") mustBe s"/a?password=$m&b=c&access_token=$m&d"
      GatewayEvent.maskUrl("https://foo.bar/a?client%5Fsecret=s#token=x") mustBe s"https://foo.bar/a?client%5Fsecret=$m#token=x"
      Seq("/a", "/a?", "/a?b=c", "/a?password=", "/a?password", "/password=a?&&=x", "", "/a?%zz=1").foreach { url =>
        withClue(url)(GatewayEvent.maskUrl(url) mustBe url)
      }
    }
  }
}
