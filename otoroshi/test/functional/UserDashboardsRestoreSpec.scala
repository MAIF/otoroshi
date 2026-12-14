package functional

import otoroshi.next.analytics.defaults.DefaultDashboards
import play.api.http.Status
import play.api.libs.json.JsValue

// the default user dashboards created again one by one, from the pages that read elasticsearch (#3020):
// sbt "testOnly functional.UserDashboardsRestoreSpec"
class UserDashboardsRestoreSpec extends PluginsTestSpecBase {

  // the default dashboards of otoroshi in the store, an extension can have its own
  private def defaultIdsInStore(): Seq[String] =
    env.datastores.userDashboardDataStore
      .findAll()
      .futureValue
      .flatMap(_.metadata.get(DefaultDashboards.DefaultIdMetaKey))
      .filter(DefaultDashboards.defaultIds.contains)
      .sorted

  private def restore(query: String): (JsValue, Int) =
    otoroshiApiCall("POST", s"/api/analytics/dashboards/_restore-defaults$query").futureValue

  "the default user dashboards" should {

    "include the ones that stand in for the pages that read elasticsearch" in {
      DefaultDashboards.defaultIds must contain allOf (
        "analytics-default-overview",
        "analytics-default-route",
        "analytics-default-apikey",
        "analytics-default-group",
        "analytics-default-events"
      )
    }

    "be created again one by one, or all the missing ones at once" in {
      defaultIdsInStore() mustBe Seq.empty

      val (one, status) = restore("?default_id=analytics-default-route")
      status mustBe Status.OK
      (one \ "created").as[Seq[String]] mustBe Seq("analytics-default-route")
      defaultIdsInStore() mustBe Seq("analytics-default-route")

      // an existing default dashboard is left as is
      (restore("?default_id=analytics-default-route")._1 \ "created").as[Seq[String]] mustBe Seq.empty

      val (all, _) = restore("")
      (all \ "created").as[Seq[String]].sorted mustBe DefaultDashboards.defaultIds.filterNot(_ == "analytics-default-route").sorted
      defaultIdsInStore() mustBe DefaultDashboards.defaultIds.sorted
    }
  }
}
