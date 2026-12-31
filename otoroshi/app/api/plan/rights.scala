package otoroshi.api.plan

import otoroshi.actions.ApiActionContext
import otoroshi.api.Resource
import otoroshi.env.Env
import otoroshi.models.*
import otoroshi.ssl.Cert
import otoroshi.utils.http.DN
import otoroshi.utils.syntax.implicits.*
import play.api.Logger
import play.api.libs.json.*

/**
 * Which entities the author of a write can name in what it writes. The key pair of a certificate, an auth module, a
 * verifier, a backend... work for the entity that names them, and an apikey opens what it is authorized on: the ones of
 * another organization are only named by the users who can read them. The entities of the organization of the author's
 * entity, whatever their team, and the ones shared with all the organizations are named freely.
 *
 * Only what a write adds is checked: what the stored entity names already stays. An id that no entity has is not refused.
 */
object ReferencesRights {

  import ReferenceKinds.*

  private val logger = Logger("otoroshi-references-rights")

  private case class Named(kind: String, id: String)

  // naming them gives nothing: the group a route is in, the listeners it is on, the certificates that are only trusted
  private val freeFields = Set("groups", "bound_listeners", "trusted_certs", "trustedCerts", "trusted_ca_refs", "trustedCAsServer")

  // the fields whose default value is the key pair of the instance made for that
  private val defaultKeyPairFields = Set("default_key_pair", "jwt-sign-keypair")

  private val authorizationFields = Set("authorizations", "authorizedEntities", "authorizedGroup")

  private val Draft = "proxy.otoroshi.io/Draft"

  // a subscription has its own checks (ApiSubscription.refusesAuthor), the location of an entity too
  private val freeKinds = Set(Tenant, Organization, Team, ApiSubscription)

  private def fieldOf(path: String): String =
    path.split('/').filterNot(part => part.isEmpty || part.forall(_.isDigit)).lastOption.getOrElse("")

  private def resources(using env: Env): Seq[Resource] = env.allResources.resources ++ env.adminExtensions.resources()

  private def named(kind: String, json: JsValue)(using env: Env): Set[Named] = kind match {
    case ApiSubscription                 => Set.empty
    case Draft                           => named(draftKind(json), json.select("content").asOpt[JsValue].getOrElse(JsNull))
    case _                               =>
      val references = EntityReferences.of(kind, json).flatMap { ref =>
        val field = fieldOf(ref.path)
        ref.target match {
          case ReferenceTarget.Entity(target, _)
              if !freeKinds.contains(target) && !freeFields.contains(field) &&
              !(kind == Apikey && authorizationFields.exists(f => ref.path.startsWith(s"/$f"))) &&
              !(defaultKeyPairFields.contains(field) && ref.id == Cert.OtoroshiJwtSigning) =>
            Seq(Named(target, ref.id))
          case ReferenceTarget.ApiPlan(api) => Seq(Named(Api, api))
          case _                            => Seq.empty
        }
      }
      (references ++ (if (kind == Apikey) namedByApikey(json) else Seq.empty)).toSet
  }

  // the kind of the entity in a draft, given by its name or by the prefix of its id
  private def draftKind(json: JsValue)(using env: Env): String = {
    val kind = json.select("kind").asOpt[String].getOrElse("")
    resources.find(r => r.groupKind == kind || r.kind == kind || r.singularName == kind).map(_.groupKind).filterNot(_ == Draft).getOrElse(Api)
  }

  private def namedByIdentifier(entity: EntityIdentifier)(using env: Env): Seq[Named] = entity match {
    // the rights an apikey of the admin api can carry are checked with it (ApiActionContext.canUserGrantApikeyRights)
    case admin if ApiKeyHelper.isAdminApi(admin) => Seq.empty
    case ServiceGroupIdentifier(id)              => Seq(Named(ServiceGroup, id))
    // an apikey opens the route, the api or the composition that has this id, whatever the kind it is given
    case other                                   => Seq(Route, Api, RouteComposition).map(kind => Named(kind, other.id))
  }

  private def namedByApikey(json: JsValue)(using env: Env): Seq[Named] = ApiKey._fmt.reads(json).asOpt.toSeq.flatMap { apikey =>
    apikey.authorizedEntities.flatMap(namedByIdentifier) ++ apikey.metadata.get("jwt-sign-keypair").filterNot(_ == Cert.OtoroshiJwtSigning).map(id => Named(Certificate, id))
  }

  // the certificates are found by their id, by the id they will have once renewed, or by their DN
  private def certificates(id: String)(using env: Env): Seq[Cert] = env.proxyState.certificate(id) match {
    case Some(cert) => Seq(cert)
    case None       =>
      val dn = if (id.contains("=")) DN(id).some else None
      env.proxyState.allCertificates().filter { cert =>
        cert.entityMetadata.get("nextCertificate").contains(id) || dn.exists { wanted =>
          cert.certificate.exists(c => wanted.isEqualsTo(DN(c.getSubjectX500Principal.getName)))
        }
      }
  }

  private def stored(name: Named)(using env: Env): Seq[EntityLocationSupport] =
    if (name.kind == Certificate) certificates(name.id)
    else resources.find(r => r.groupKind == name.kind).flatMap(_.access.one(name.id)).toSeq

  private def canName(name: Named, tenant: TenantId, user: BackOfficeUser)(using env: Env): Boolean =
    // the value of a vault is not known here
    !name.id.contains("${vault://") && stored(name).forall { entity =>
      entity.location.tenant == tenant || entity.location.tenant == TenantId.all ||
      ApiActionContext.canUserReadAt(entity.location, EntityKind.of(entity), user)
    }

  // a certificate is renewed by its authority for the names it has: with other ones, it asks for something new
  private def sameSubject(kind: String, before: JsValue, after: JsValue): Boolean =
    kind != Certificate || before.select("chain").asOpt[String].map(_.trim) == after.select("chain").asOpt[String].map(_.trim)

  // a new apikey, authorized by default on the group `default`, with only what the user can authorize it on
  def ofTemplate(apikey: ApiKey, user: BackOfficeUser)(using env: Env): ApiKey = apikey.copy(
    authorizedEntities = apikey.authorizedEntities.filter { entity =>
      user.rights.superAdmin || namedByIdentifier(entity).forall(name => canName(name, apikey.location.tenant, user))
    }
  )

  def canWrite(item: EntityLocationSupport, user: BackOfficeUser)(using env: Env): Boolean = item match {
    // only a location, see canWriteJson. And what a legacy service descriptor names is in the route it comes from
    case _: FakeEntityLocationSupport => true
    case _: ServiceDescriptor         => true
    case _                            => canWriteJson(item.json, EntityKind.of(item), user)
  }

  def canWriteJson(json: JsValue, kinds: Seq[EntityKind], user: BackOfficeUser)(using env: Env): Boolean =
    resources.find(r => EntityKind.of(r).exists(kinds.contains)).forall { resource =>
      val kind  = ReferenceKinds.canonical(resource.groupKind)
      val names = named(kind, json)
      names.isEmpty || {
        val id     = json.select(resource.access.idFieldName()).asOpt[String].getOrElse("")
        // a draft starts with what its live entity names
        val live   = if (kind == Draft) resources.find(_.groupKind == draftKind(json)).flatMap(_.access.oneJson(id)) else None
        val before = resource.access.oneJson(id).filter(old => sameSubject(kind, old, json)).toSet.flatMap(old => named(kind, old)) ++
          live.toSet.flatMap(old => named(draftKind(json), old))
        val tenant = EntityLocation.readFromKey(json).tenant
        (names -- before).find(name => !canName(name, tenant, user)) match {
          case None       => true
          case Some(name) =>
            logger.warn(
              s"'${user.email}' cannot write the ${resource.singularName} '$id': it names the ${name.kind.split('/').last} '${name.id}' of another organization"
            )
            false
        }
      }
    }
}
