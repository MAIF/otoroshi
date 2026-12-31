package functional

import org.apache.pekko.http.scaladsl.model.HttpRequest
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig}
import otoroshi.next.plugins.NgClientCertChainHeader
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.wrappers.RequestTransformerWrapper
import otoroshi.plugins.clientcert.ClientCertChainHeader
import otoroshi.utils.syntax.implicits.BetterSyntax
import play.api.libs.json.{JsObject, Json}
import play.api.libs.ws.WSBodyReadables.given

// the headers about the client certificate that reach the backend when the caller has none, the calls with a certificate
// are in NgClientCertChainHeaderTests: sbt "testOnly functional.ClientCertHeadersSpec"
class ClientCertHeadersSpec extends PluginsTestSpecBase {

  private val names = Seq("X-Client-Cert-Pem", "X-Client-Cert-DNs", "X-Client-Cert-Chain", "X-Custom-Pem")

  // the names of the headers a backend gets from a caller that writes all of them
  private def received(plugin: NgPluginInstance): Set[String] = {
    val route = createLocalRoute(
      Seq(plugin),
      result = (req: HttpRequest) => Json.toJson(req.headers.map(_.name().toLowerCase()))
    ).futureValue
    val resp  = ws
      .url(s"http://127.0.0.1:$port/api")
      .withHttpHeaders((Seq("Host" -> route.frontend.domains.head.domain) ++ names.map(_.toLowerCase() -> "me"))*)
      .get()
      .futureValue
    resp.status mustBe 200
    deleteOtoroshiRoute(route).futureValue
    Json.parse(resp.body[String]).as[Set[String]].intersect(names.map(_.toLowerCase()).toSet)
  }

  private def current(config: JsObject): NgPluginInstance =
    NgPluginInstance(plugin = NgPluginHelper.pluginId[NgClientCertChainHeader], config = NgPluginInstanceConfig(config))

  private def former(config: JsObject): NgPluginInstance = NgPluginInstance(
    plugin = NgPluginHelper.pluginId[RequestTransformerWrapper],
    config = NgPluginInstanceConfig(
      Json.obj("plugin" -> NgPluginHelper.pluginId[ClientCertChainHeader], "ClientCertChain" -> config)
    )
  )

  "The client certificate header plugin" should {

    "remove its headers written by the caller, the ones it does not send included" in {
      received(current(Json.obj("send_pem" -> true))) mustBe Set("x-custom-pem")
      received(current(Json.obj("send_pem" -> true, "pem_header_name" -> "X-Custom-Pem"))) mustBe Set("x-client-cert-pem")
    }
  }

  "The former client certificate header plugin" should {

    "remove its headers written by the caller, the ones it does not send included" in {
      val config = former(ClientCertHeadersSpec.formerConfig("X-Client-Cert-Pem"))
      received(config) mustBe Set("x-custom-pem")
      received(former(ClientCertHeadersSpec.formerConfig("X-Custom-Pem"))) mustBe Set("x-client-cert-pem")
    }
  }
}

object ClientCertHeadersSpec {
  def formerConfig(pem: String): JsObject = Json.obj(
    "pem"   -> Json.obj("send" -> true, "header" -> pem),
    "dns"   -> Json.obj("send" -> false, "header" -> "X-Client-Cert-DNs"),
    "chain" -> Json.obj("send" -> true, "header" -> "X-Client-Cert-Chain")
  )
}
