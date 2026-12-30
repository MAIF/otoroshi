package plugins

import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.models.{EntityLocation, TeamId, TenantId}
import otoroshi.next.models.NgTreeRouter_Test.NgFakeRoute
import otoroshi.next.plugins.Fail2BanState

import scala.concurrent.duration.*

// pure logic: the counters and the bans of the fail2ban plugin
class Fail2BanStateSpec extends AnyWordSpec with Matchers {

  private def now: Long = System.currentTimeMillis()

  "The state of the fail2ban plugin" should {

    "be kept by organization and identifier" in {
      val route = NgFakeRoute.route("fail2ban-a")
      val other = route.copy(location = EntityLocation(TenantId("other"), Seq(TeamId("default"))))
      Fail2BanState.keyOf(route, "jane") mustBe Fail2BanState.keyOf(NgFakeRoute.route("fail2ban-b"), "jane")
      Fail2BanState.keyOf(route, "jane") must not be Fail2BanState.keyOf(other, "jane")
      Fail2BanState.keyOf(route, "jane") must not be Fail2BanState.keyOf(route, "john")
    }

    "ban until the given date" in {
      val key = s"ban-${System.nanoTime()}"
      Fail2BanState.isBanned(key, now) mustBe false
      Fail2BanState.ban(key, (now + 400).millis)
      Fail2BanState.isBanned(key, now) mustBe true
      Thread.sleep(600)
      Fail2BanState.isBanned(key, now) mustBe false
      Fail2BanState.ban(key, (now + 30000).millis)
      Fail2BanState.remainingBanSeconds(key, now) must (be > 25L and be <= 30L)
    }

    "count during the detection window, and forget after it" in {
      val key = s"count-${System.nanoTime()}"
      Fail2BanState.counterFor(key, 10.seconds).increment(now, 10000) mustBe 1
      // a route with a shorter window does not shorten the one of the others
      Fail2BanState.counterFor(key, 200.millis).increment(now, 10000) mustBe 2
      Thread.sleep(400)
      Fail2BanState.counterFor(key, 200.millis).increment(now, 10000) mustBe 3
      val short = s"short-${System.nanoTime()}"
      val first = Fail2BanState.counterFor(short, 200.millis)
      Fail2BanState.counterFor(short, 200.millis) must be theSameInstanceAs first
      Thread.sleep(400)
      Fail2BanState.counterFor(short, 200.millis) must not be theSameInstanceAs(first)
    }
  }
}
