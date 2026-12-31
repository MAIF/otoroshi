package functional

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import otoroshi.env.Env
import otoroshi.security.IdGenerator
import otoroshi.storage.drivers.inmemory.{ModernSwappableInMemoryRedis, SwappableInMemoryRedis}
import otoroshi.storage.{KeyPattern, RedisLike}

import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

object KeyPatternScenarios {

  val keys: Seq[String] = Seq(
    "app:one",
    "app:one:a.b",
    "app:one:aXb",
    "app:two:a_b",
    "app:two:a%b",
    "app:two:a+b(c)",
    "app:two:a\\b",
    "other:app:one"
  )

  // a pattern, and the keys it stands for
  val expectations: Seq[(String, Set[String])] = Seq(
    "app:one"        -> Set("app:one"),
    "app"            -> Set.empty,
    "one"            -> Set.empty,
    "app:one*"       -> Set("app:one", "app:one:a.b", "app:one:aXb"),
    "app:one:a.b"    -> Set("app:one:a.b"),
    "app:one:a.*"    -> Set("app:one:a.b"),
    "app:two:a_b"    -> Set("app:two:a_b"),
    "app:two:a%*"    -> Set("app:two:a%b"),
    "app:two:a+b(c)" -> Set("app:two:a+b(c)"),
    "app:two:a|*"    -> Set.empty,
    "app:*:a*b"      -> Set("app:one:a.b", "app:one:aXb", "app:two:a_b", "app:two:a%b", "app:two:a\\b"),
    "*app:one"       -> Set("app:one", "other:app:one"),
    "*:one*"         -> Set("app:one", "app:one:a.b", "app:one:aXb", "other:app:one")
  )
}

// the patterns of keys(...) mean the same thing whatever the datastore: * stands for any characters, everything else for
// itself, and the whole key has to match
trait KeyPatternScenarios { self: OtoroshiSpec =>

  def keysOfPatterns(redis: RedisLike)(using env: Env): Unit = {
    val prefix = s"${env.storageRoot}:tests:patterns:${IdGenerator.uuid}:"
    KeyPatternScenarios.keys.foreach(key => redis.setBS(s"$prefix$key", ByteString("value"), None).futureValue)
    KeyPatternScenarios.expectations.foreach { case (pattern, expected) =>
      withClue(s"pattern '$pattern': ") {
        redis.keys(s"$prefix$pattern").futureValue.toSet.map(_.stripPrefix(prefix)) mustBe expected
      }
    }
    redis.del(KeyPatternScenarios.keys.map(key => s"$prefix$key")*).futureValue
  }
}

class KeyPatternSpec
    extends org.scalatest.wordspec.AnyWordSpec
    with org.scalatest.matchers.must.Matchers
    with BeforeAndAfterAll {

  private val system = ActorSystem("key-pattern-spec")

  override def afterAll(): Unit = Await.result(system.terminate(), 10.seconds)

  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)

  private val stores: Seq[(String, RedisLike)] = Seq(
    "modern" -> new ModernSwappableInMemoryRedis(false, null, system),
    "legacy" -> new SwappableInMemoryRedis(false, null, system)
  )

  "A key pattern" should {

    "match the whole key, with * for any characters and nothing else" in {
      KeyPatternScenarios.expectations.foreach { case (pattern, expected) =>
        val matcher = new KeyPattern(pattern)
        withClue(s"pattern '$pattern': ")(KeyPatternScenarios.keys.filter(matcher.matches).toSet mustBe expected)
      }
    }

    "not use the same characters of a key twice" in {
      new KeyPattern("ab*ba").matches("aba") mustBe false
      new KeyPattern("ab*ba").matches("abba") mustBe true
      new KeyPattern("a*b*b").matches("ab") mustBe false
      new KeyPattern("a*b*b").matches("abb") mustBe true
      new KeyPattern("a**b").matches("ab") mustBe true
      new KeyPattern("*").matches("") mustBe true
      new KeyPattern("").matches("a") mustBe false
      new KeyPattern("").matches("") mustBe true
    }

    "be tried in a short time whatever the pattern and the key" in {
      val start = System.nanoTime()
      new KeyPattern("*a" * 2000 + "*b").matches("a" * 100000) mustBe false
      new KeyPattern("(a+)+*$").matches("a" * 100000) mustBe false
      (System.nanoTime() - start).nanos.toMillis must be < 2000L
    }

    "be escaped for a sql database" in {
      KeyPattern.toSqlLike("""a_b:c%d\e:*""") mustBe """a\_b:c\%d\\e:%"""
    }
  }

  stores.foreach { case (name, store) =>
    s"The $name in-memory store" should {
      "find the keys of a pattern" in {
        KeyPatternScenarios.keys.foreach(key => await(store.set(key, "value")))
        KeyPatternScenarios.expectations.foreach { case (pattern, expected) =>
          withClue(s"pattern '$pattern': ")(await(store.keys(pattern)).toSet mustBe expected)
        }
      }
    }
  }
}
