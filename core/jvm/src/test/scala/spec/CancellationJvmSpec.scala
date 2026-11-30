package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minute, Span}
import org.scalatest.wordspec.AnyWordSpec
import rapid._

import java.util.concurrent.{CountDownLatch, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration._

/**
 * Cancellation / interruption (JVM virtual-thread fibers). `Fiber.cancel`
 * interrupts the carrier thread, so a blocked fiber aborts promptly instead of
 * running its work to completion; `Task.race` / `Task.timeout` build on it.
 *
 * Promptness is shown by what happens, not by the clock: the blocked task waits ten
 * minutes unless interrupted, so the fiber ends only by its interruption (seen by the
 * task itself), and the time limit fails a test whose fiber is never let go. A bound
 * of five seconds on a 30-second sleep measured the same, but by the wall clock.
 */
class CancellationJvmSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  override def timeLimit: Span = Span(1, Minute)

  /** A task that blocks until it is interrupted, counting `started` down once it blocks and `interrupted` when it is. */
  private def blockedUntilInterrupted(started: CountDownLatch, interrupted: CountDownLatch): Task[Int] = Task {
    started.countDown()
    try {
      Thread.sleep(TimeUnit.MINUTES.toMillis(10))
      42
    } catch {
      case e: InterruptedException =>
        interrupted.countDown()
        throw e
    }
  }

  "Fiber.cancel" should {
    "interrupt an in-flight blocking task so the fiber fails fast" in {
      val started = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val fiber = blockedUntilInterrupted(started, interrupted).start.sync()
      started.await() // let it get into the sleep
      fiber.cancel.sync() shouldBe true
      val outcome = fiber.join.attempt.sync()
      withClue(s"outcome=$outcome: ") { outcome.isFailure shouldBe true }
      interrupted.getCount shouldBe 0L
    }

    "return false when cancelling an already-completed fiber" in {
      val fiber = Task { 21 * 2 }.start.sync()
      fiber.join.sync() shouldBe 42
      fiber.cancel.sync() shouldBe false
    }
  }

  "Task.timeout" should {
    "fail a too-slow task with a TimeoutException, promptly" in {
      val started = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val outcome = blockedUntilInterrupted(started, interrupted).timeout(200.millis).attempt.sync()
      withClue(s"outcome=$outcome: ") {
        outcome.isFailure shouldBe true
        outcome.failed.get shouldBe a[TimeoutException]
      }
    }

    "return the value when the task finishes within the limit" in {
      Task { 21 * 2 }.timeout(5.seconds).sync() shouldBe 42
    }
  }

  "Task.race" should {
    "return Left when the first task wins, cancelling the loser" in {
      val loserRan = new AtomicBoolean(false)
      val started = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val fast = Task { started.await(); 1 }
      val slow = blockedUntilInterrupted(started, interrupted).map { v => loserRan.set(true); v }
      Task.race(fast, slow).sync() shouldBe Left(1)
      // The loser was cancelled before it could finish: interrupted in its sleep, so it never ran on.
      interrupted.await(50, TimeUnit.SECONDS) shouldBe true
      loserRan.get() shouldBe false
    }

    "return Right when the second task wins" in {
      val slow = Task { Thread.sleep(30000L); 1 }
      val fast = Task { 2 }
      Task.race(slow, fast).sync() shouldBe Right(2)
    }
  }
}
