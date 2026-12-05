package functional

import org.scalatest.exceptions.{TestFailedException, TestPendingException}
import org.scalatest.{Informing, Tag}

/** the tag of the tests that prove a known defect still to fix: `-n otoroshi.ToFix` runs them, `-l` skips them */
object ToFixTag extends Tag("otoroshi.ToFix")

/**
 * Marks a test that proves a known defect, still to fix. The body asserts the CORRECT behaviour:
 *
 *   - while the defect is there, the body fails on one of its assertions: the test is reported pending, and the
 *     failure message is reported with it, as the proof of the defect;
 *   - any other exception means the test itself is broken (setup, fixtures...): it is rethrown and the test fails;
 *   - once the defect is fixed, the body passes: the test then fails, so that the marker gets removed and the test
 *     becomes a regular regression test.
 *
 * `ref` names the defect, e.g. "tls-stack-review #10" for manual/_doc-research/tls-stack-review-2026-12.md.
 */
trait ToFix { self: Informing =>

  def toFix(ref: String)(body: => Any): Unit = {
    val failure =
      try {
        body
        None
      } catch {
        case e: TestFailedException => Some(e)
      }
    failure match {
      case Some(e) =>
        info(s"to fix ($ref): ${e.getMessage}")
        throw new TestPendingException
      case None    =>
        throw new TestFailedException(
          s"$ref looks fixed: remove its toFix marker so the test guards against a regression",
          0
        )
    }
  }
}
