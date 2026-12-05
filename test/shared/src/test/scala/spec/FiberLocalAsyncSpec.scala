package spec

import org.scalatest.concurrent.AsyncTimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minutes, Span}
import org.scalatest.wordspec.AsyncWordSpec
import rapid._

import scala.concurrent.duration._

class FiberLocalAsyncSpec extends AsyncWordSpec with AsyncTaskSpec with Matchers with AsyncTimeLimitedTests {
  override def timeLimit: Span = Span(10, Minutes)

  private val run = FiberLocal[String]("run")
  private val step = FiberLocal[Int]("step")

  /** What code that knows nothing of rapid (a log handler) reads. */
  private def handler(): Option[String] = run.get

  /** A value given later, from a timer's thread, as an HTTP client's callback would. */
  private def later[T](millis: Long, value: T): Task[T] = Task.defer {
    val c = Task.completable[T]
    Platform.scheduleDelay(millis)(() => c.success(value))
    c
  }

  "FiberLocal" should {
    "be unset outside of let" in {
      run.value.map(_ shouldBe None)
    }
    "be seen by the task let runs" in {
      run.let("a")(Task(handler())).map(_ shouldBe Some("a"))
    }
    "be set back once let's task ends" in {
      run.let("a")(Task.unit).flatMap(_ => run.value).map(_ shouldBe None)
    }
    "be set back when let's task fails" in {
      run.let("a")(Task.error[Unit](new RuntimeException("boom")))
        .attempt
        .flatMap(_ => run.value)
        .map(_ shouldBe None)
    }
    "nest, the inner value hiding the outer for its task only" in {
      run.let("outer") {
        for {
          inner <- run.let("inner")(run.value)
          after <- run.value
        } yield (inner, after)
      }.map(_ shouldBe (Some("inner"), Some("outer")))
    }
    "keep separate locals apart" in {
      run.let("a")(step.let(7)(Task((run.get, step.get)))).map(_ shouldBe (Some("a"), Some(7)))
    }
    "survive a sleep" in {
      run.let("a")(Task.sleep(20.millis).map(_ => handler())).map(_ shouldBe Some("a"))
    }
    "survive a completable given its value on another thread" in {
      run.let("a")(later(20, 1).map(_ => handler())).map(_ shouldBe Some("a"))
    }
    "be inherited by a started fiber, and read after joining it" in {
      run.let("a") {
        for {
          fiber <- Task.sleep(5.millis).map(_ => handler()).start
          child <- fiber.join
          after <- Task(handler())
        } yield (child, after)
      }.map(_ shouldBe (Some("a"), Some("a")))
    }
    "be inherited by tasks run in parallel" in {
      run.let("a") {
        (1 to 8).toList.map(i => later(i.toLong * 3, i).map(_ => handler())).tasksPar
      }.map(_ shouldBe List.fill(8)(Some("a")))
    }
    "not reach a fiber started before it was set" in {
      val gate = Task.completable[Unit]
      for {
        fiber <- gate.map(_ => handler()).start
        _ <- run.let("a")(Task(gate.success(())))
        seen <- fiber.join
      } yield seen shouldBe None
    }
    "keep concurrent fibers' values apart across their waits" in {
      def work(name: String): Task[List[Option[String]]] = run.let(name) {
        (1 to 20).toList.map { i =>
          later((i % 5).toLong, i).flatMap(_ => Task.sleep(1.milli)).map(_ => handler())
        }.tasksPar
      }
      for {
        a <- work("a").start
        b <- work("b").start
        seenA <- a.join
        seenB <- b.join
      } yield {
        seenA shouldBe List.fill(20)(Some("a"))
        seenB shouldBe List.fill(20)(Some("b"))
      }
    }
    "stay unset after let ends, across later waits" in {
      run.let("a")(later(5, ())).flatMap(_ => later(5, ())).map(_ => handler() shouldBe None)
    }
  }

  "FiberContext" should {
    "carry a fiber's values to code run on another thread" in {
      run.let("a")(Task(FiberContext.capture())).flatMap { context =>
        val c = Task.completable[Option[String]]
        Platform.scheduleDelay(5)(() => c.success(context.within(handler())))
        c
      }.map(_ shouldBe Some("a"))
    }
    "give fibers made within it its values" in {
      run.within("a")(Task.sleep(5.millis).map(_ => handler()).start.sync().join).map(_ shouldBe Some("a"))
    }
  }
}
