package functional

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.libs.ws.WSAuthScheme

import java.time.Instant
import scala.concurrent.duration.DurationInt
import scala.util.Try

// what the rights of an admin and of its apikey reach on the admin api: sbt "testOnly functional.AdminApiScopesSpec"
class AdminApiScopesSpec extends PluginsTestSpecBase {

  private given currentEnv: Env = env

  private def right(tenant: String, teams: String*): UserRight =
    UserRight(TenantAccess(tenant), teams.map(t => TeamAccess(t)))

  private def user(rights: UserRight*): BackOfficeUser = BackOfficeUser(
    randomId = "scopes",
    name = "scopes",
    email = "scopes@otoroshi.io",
    profile = Json.obj(),
    authConfigId = "basic",
    simpleLogin = true,
    tags = Seq.empty,
    metadata = Map.empty,
    rights = UserRights(rights),
    adminEntityValidators = Map.empty
  )

  private def token(user: BackOfficeUser): String = JWT
    .create()
    .withClaim("user", Json.stringify(user.toJson))
    .withExpiresAt(Instant.now().plusSeconds(60))
    .sign(Algorithm.HMAC512(env.otoroshiSecret))

  private def get(path: String, apikey: ApiKey, user: Option[BackOfficeUser], tenant: String = "default"): (Int, JsValue) = {
    val headers = Seq("Host" -> "otoroshi-api.oto.tools", "Otoroshi-Tenant" -> tenant) ++
      user.map(u => "Otoroshi-BackOffice-User" -> token(u))
    val resp    = ws
      .url(s"http://127.0.0.1:$port$path")
      .withHttpHeaders(headers*)
      .withAuth(apikey.clientId, apikey.clientSecret, WSAuthScheme.BASIC)
      .get()
      .futureValue
    (resp.status, Try(resp.json).getOrElse(JsNull))
  }

  private def adminApikey(id: String, metadata: Map[String, String]): ApiKey = ApiKey(
    clientId = id,
    clientSecret = s"$id-secret",
    clientName = id,
    authorizedEntities = Seq(ServiceGroupIdentifier(env.backOfficeGroupId)),
    metadata = metadata
  )

  private def withRights(id: String, rights: UserRight*): ApiKey =
    adminApikey(id, Map(ApiKey.accessRightsMetadataKey -> Json.stringify(UserRights(rights).json)))

  private def withApikeys[A](apikeys: ApiKey*)(f: => A): A = {
    apikeys.foreach(_.save()(using ec, env).futureValue)
    await(3.seconds)
    try f
    finally apikeys.foreach(_.delete()(using ec, env).futureValue)
  }

  private def withRoutes[A](f: => A): A = {
    val routes = Seq("team-a", "team-b").map { team =>
      NgFakeRoute
        .route(s"scopes-$team")
        .copy(location = EntityLocation(TenantId("default"), Seq(TeamId(team))))
    }
    routes.foreach(route => createOtoroshiRoute(route).futureValue._2 mustBe 201)
    await(2.seconds)
    try f
    finally routes.foreach(route => deleteOtoroshiRoute(route).futureValue)
  }

  private def ids(json: JsValue): Set[String] =
    json.as[Seq[JsObject]].map(o => (o \ "id").as[String]).filter(_.startsWith("scopes-")).toSet

  private def route(team: String, params: String = "") = s"/apis/proxy.otoroshi.io/v1/routes/scopes-$team$params"
  private val routes                                   = "/apis/proxy.otoroshi.io/v1/routes"

  "The rights of an admin" should {

    "apply to the teams of their own organization" in {
      val rights                     = UserRights(Seq(right("orga-a:rw", "*:rw"), right("orga-b:rw", "team-b:rw")))
      def teams(names: String*)      = names.map(n => TeamId(n))
      val (orgaA, orgaB)             = (TenantId("orga-a"), TenantId("orga-b"))
      rights.canReadTeams(orgaA, teams("team-x")) mustBe true
      rights.canWriteTeams(orgaA, teams("team-x")) mustBe true
      rights.canReadTeams(orgaB, teams("team-b")) mustBe true
      rights.canWriteTeams(orgaB, teams("team-x", "team-b")) mustBe true
      rights.canReadTeams(orgaB, teams("team-x")) mustBe false
      rights.canWriteTeams(orgaB, teams("team-x")) mustBe false
      rights.canReadTeams(TenantId("orga-c"), teams("team-b")) mustBe false
    }

    "write with a right that writes in both" in {
      val rights = UserRights(Seq(right("orga-a:r", "team-a:rw"), right("orga-b:rw", "team-a:r", "team-b:rw")))
      rights.canReadTeams(TenantId("orga-a"), Seq(TeamId("team-a"))) mustBe true
      rights.canWriteTeams(TenantId("orga-a"), Seq(TeamId("team-a"))) mustBe false
      rights.canReadTeams(TenantId("orga-b"), Seq(TeamId("team-a"))) mustBe true
      rights.canWriteTeams(TenantId("orga-b"), Seq(TeamId("team-a"))) mustBe false
      rights.canWriteTeams(TenantId("orga-b"), Seq(TeamId("team-b"))) mustBe true
    }

    "be the ones of the organization on the admin api" in {
      withRoutes {
        val admin = user(right("orga-a:rw", "*:rw"), right("default:rw", "team-b:rw"))
        ids(get(routes, env.backOfficeApiKey, admin.some)._2) mustBe Set("scopes-team-b")
        get(route("team-a"), env.backOfficeApiKey, admin.some)._1 mustBe 401
        get(route("team-b"), env.backOfficeApiKey, admin.some)._1 mustBe 200
      }
    }
  }

  "A call on behalf of an admin" should {

    "not do more than its apikey" in {
      val limited  = withRights("scopes-limited", right("default:rw", "team-a:rw"))
      val open     = adminApikey("scopes-open", Map.empty)
      val personal = adminApikey("scopes-personal", Map(PersonalAdminApikey.ownerMetadataKey -> "scopes@otoroshi.io"))
      val root     = user(UserRight.superAdmin)
      val teamB    = user(right("default:rw", "team-b:rw"))
      withRoutes {
        withApikeys(limited, open, personal) {
          // the apikey of the backoffice and an apikey without rights: the ones of the admin
          Seq(env.backOfficeApiKey, open).foreach { apikey =>
            withClue(s"${apikey.clientId} ") {
              get("/api/globalconfig", apikey, root.some)._1 mustBe 200
              get("/api/globalconfig", apikey, teamB.some)._1 mustBe 403
              ids(get(routes, apikey, root.some)._2) mustBe Set("scopes-team-a", "scopes-team-b")
              ids(get(routes, apikey, teamB.some)._2) mustBe Set("scopes-team-b")
            }
          }
          // an apikey with rights: what both can do
          get("/api/globalconfig", limited, root.some)._1 mustBe 403
          ids(get(routes, limited, None)._2) mustBe Set("scopes-team-a")
          ids(get(routes, limited, root.some)._2) mustBe Set("scopes-team-a")
          ids(get(routes, limited, teamB.some)._2) mustBe Set.empty
          // a personal apikey: the calls are made for its owner only
          get("/api/globalconfig", personal, root.some)._1 mustBe 403
          ids(get(routes, personal, root.some)._2) mustBe Set.empty
        }
      }
    }
  }

  "The entities of the in memory state" should {

    "be read by the super admins only" in {
      val reader  = user(right("default:r", "team-a:r"))
      val limited = withRights("scopes-memory", right("default:rw", "team-a:rw"))
      withRoutes {
        withApikeys(limited) {
          Seq((env.backOfficeApiKey, reader.some), (limited, None)).foreach { case (apikey, admin) =>
            withClue(s"${apikey.clientId} ") {
              get(route("team-a"), apikey, admin)._1 mustBe 200
              get(route("team-a", "?in_mem=true"), apikey, admin)._1 mustBe 403
              get(s"$routes?in_mem=true", apikey, admin)._1 mustBe 403
              get(s"$routes?in_mem=false", apikey, admin)._1 mustBe 200
              val (status, count) = get(s"$routes/_count?in_mem=true", apikey, admin)
              status mustBe 200
              (count \ "count").as[Int] mustBe 1
            }
          }
          Seq(user(UserRight.superAdmin).some, None).foreach { admin =>
            get(route("team-a", "?in_mem=true"), env.backOfficeApiKey, admin)._1 mustBe 200
            ids(get(s"$routes?in_mem=true", env.backOfficeApiKey, admin)._2) mustBe Set("scopes-team-a", "scopes-team-b")
          }
        }
      }
    }
  }
}
