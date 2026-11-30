package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minutes, Span}
import org.scalatest.wordspec.AnyWordSpec
import rapid.Task

class FiberSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  // A guard against a test that never ends, not a bound on how long one takes: Scala.js runs these on one thread,
  // which a loaded machine can starve for minutes.
  override def timeLimit: Span = Span(10, Minutes)

  "Fiber" should {
    "start and await a task" in {
      val task = Task { 5 * 5 }
      val fiber = task.start()
      fiber.sync() shouldEqual 25
    }
    "handle task failures in fibers" in {
      val task = Task { throw new RuntimeException("Failure") }
      val fiber = task.start()
      an[RuntimeException] should be thrownBy fiber.sync()
    }
  }
}