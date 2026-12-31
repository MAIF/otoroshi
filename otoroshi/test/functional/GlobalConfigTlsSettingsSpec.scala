package functional

import otoroshi.api.WriteAction
import otoroshi.models.GlobalConfig
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*

// what the writes of the global config do of a field of the tls settings they do not have
class GlobalConfigTlsSettingsSpec extends PluginsTestSpecBase {

  private val typed   = "/api/globalconfig"
  private val generic = "/apis/config.otoroshi.io/v1/global-configs/global"

  private def stored: GlobalConfig = env.datastores.globalConfigDataStore.findById("global").futureValue.get
  private def strict: Boolean      = stored.tlsSettings.strictBackendServerValidation

  private def store(value: Boolean): Unit = {
    val config = stored
    config.copy(tlsSettings = config.tlsSettings.copy(strictBackendServerValidation = value)).save().futureValue
    strict mustBe value
  }

  private def config: JsObject        = stored.toJson.as[JsObject]
  private def withoutField: JsObject  =
    config ++ Json.obj("tlsSettings" -> ((config \ "tlsSettings").as[JsObject] - "strictBackendServerValidation"))
  private def withoutObject: JsObject = config - "tlsSettings"
  private def withNull: JsObject      = config ++ Json.obj("tlsSettings" -> JsNull)

  private def put(path: String, body: JsObject): JsValue = {
    val (json, status) = otoroshiApiCall("PUT", path, Some(body)).futureValue
    withClue(json)(status mustBe 200)
    json
  }

  "A write of the global config" should {

    "keep the stored value of a field it does not have" in {
      Seq(true, false).foreach { value =>
        Seq(typed, generic).foreach { path =>
          Seq(withoutField, withoutObject, withNull).foreach { body =>
            store(value)
            withClue(s"$path, $value, ${(body \ "tlsSettings").toOption}: ") {
              val answer = put(path, body)
              strict mustBe value
              (answer \ "tlsSettings" \ "strictBackendServerValidation").as[Boolean] mustBe value
            }
          }
        }
      }
    }

    "write the value of the field" in {
      Seq(typed, generic).foreach { path =>
        Seq(true, false).foreach { value =>
          store(!value)
          put(path, config.deepMerge(Json.obj("tlsSettings" -> Json.obj("strictBackendServerValidation" -> value))))
          withClue(s"$path, $value: ")(strict mustBe value)
        }
      }
    }

    "keep the other fields as they are read" in {
      store(true)
      put(typed, withoutField.deepMerge(Json.obj("tlsSettings" -> Json.obj("randomIfNotFound" -> true))))
      stored.tlsSettings.randomIfNotFound mustBe true
      put(generic, withoutObject)
      stored.tlsSettings.randomIfNotFound mustBe false
      strict mustBe true
    }

    "keep the stored value when it does not know the stored config" in {
      store(true)
      val resource = env.allResources.resources.find(_.pluralName == "global-configs").get
      resource.access
        .create("v1", resource.singularName, Some("global"), withoutField, WriteAction.Update, None)
        .futureValue
        .isRight mustBe true
      strict mustBe true
    }

    // the last one: everything is written again
    "keep the stored value when it is an import" in {
      Seq(true, false).foreach { value =>
        store(value)
        val exported = env.datastores.globalConfigDataStore.fullExport().futureValue.as[JsObject]
        env.datastores.globalConfigDataStore.fullImport(exported ++ Json.obj("config" -> withoutField)).futureValue
        strict mustBe value
      }
    }
  }
}
