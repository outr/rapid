package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minute, Span}
import org.scalatest.time.SpanSugar.convertIntToGrainOfTime
import org.scalatest.wordspec.AnyWordSpec
import rapid._
import rapid.task.Taskable

import java.util.concurrent.atomic.AtomicInteger

class BasicsSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  override def timeLimit: Span = Span(1, Minute)

  "Basics" should {
    "handle a simple task" in {
      val i = Task {
        5 * 5
      }
      i.sync() should be(25)
    }
    "handle a simple task mapping" in {
      val i = Task {
        5 * 5
      }
      val s = i.map { v =>
        s"Value: $v"
      }
      s.sync() should be("Value: 25")
    }
    "handle flat mapping" in {
      val task = (1 to 10).foldLeft(Task(0))((t, i) => t.flatMap { total =>
        Task(total + i)
      })
      val result = task.sync()
      result should be(55)
    }
    "chain fibers together" in {
      val start = System.nanoTime()
      Task.sleep(250.millis).flatMap(_ => Task.sleep(250.millis)).flatMap(_ => Task.sleep(250.millis)).sync()
      val elapsed = (System.nanoTime() - start) / 1_000_000L
      elapsed should be >= 750L
    }
    "throw an error and recover" in {
      val result = Task[String](throw new RuntimeException("Die Die Die"))
        .handleError { _ =>
          Task.pure("Recovered")
        }
        .sync()
      result should be("Recovered")
    }
    "raise an error and recover" in {
      val result = Task.error(new RuntimeException("Die Die Die"))
        .handleError { _ =>
          Task.pure("Recovered")
        }
        .sync()
      result should be("Recovered")
    }
    "process a list of tasks to a task with a list" in {
      val list = List(
        Task("One"), Task("Two"), Task("Three")
      )
      list.tasks.sync() should be(List("One", "Two", "Three"))
    }
    "verify a singleton task works properly sequentially" in {
      val counter = new AtomicInteger(0)
      val task = Task {
        counter.incrementAndGet()
      }.singleton
      val verify = for {
        one <- task
        two <- task
        three <- task
      } yield {
        one should be(1)
        two should be(1)
        three should be(1)
      }
      verify.sync()
    }
    "verify a singleton task works properly concurrently" in {
      // The task runs only once the three have started and been checked, by a gate rather than a second's sleep, which
      // a stall on a loaded machine could outlast before the check.
      val counter = new AtomicInteger(0)
      val gate = Task.completable[Unit]
      val task = gate.map { _ =>
        counter.incrementAndGet()
      }.singleton
      val verify = for {
        _ <- Task.unit
        f1 = task.start()
        f2 = task.start()
        f3 = task.start()
        _ = counter.get() should be(0)
        _ = gate.success(())
        one <- f1
        two <- f2
        three <- f3
      } yield {
        one should be(1)
        two should be(1)
        three should be(1)
      }
      verify.sync()
    }
    "verify the same task is functionally evaluated" in {
      val task = Task(System.currentTimeMillis()).map(_ / 1000.0)
      val now = System.currentTimeMillis() / 1000.0
      task.sync() shouldBe >=(now)
      Task.sleep(1.second).sync()
      val later = System.currentTimeMillis() / 1000.0
      task.sync() shouldBe >(now)
      task.sync() shouldBe >=(later)
    }
    "verify condition actually delays properly" in {
      val start = System.nanoTime()
      def elapsed: Long = (System.nanoTime() - start) / 1_000_000L
      Task.condition(Task.function(elapsed > 500), delay = 25.millis).sync()
      elapsed should be > 500L
    }
    "verify Taskable works as expected" in {
      class MyTaskable(value: String) extends Taskable[String] {
        override def toTask: Task[String] = Task.sleep(100.millis).pure(value)
      }
      new MyTaskable("Hello").sync() should be("Hello")
    }
    "propagate error when throw is used inside handleError" in {
      val result = Task.error[String](new RuntimeException("original error"))
        .handleError { t =>
          throw t // should behave the same as Task.error(t)
        }
        .attempt
        .sync()
      result.isFailure should be(true)
      result.failed.get.getMessage should be("original error")
    }
    "propagate error when throw is used inside handleError with guarantee" in {
      var guaranteeRan = false
      val result = Task.error[String](new RuntimeException("inner"))
        .guarantee(Task { guaranteeRan = true })
        .handleError { t =>
          throw t
        }
        .attempt
        .sync()
      result.isFailure should be(true)
      guaranteeRan should be(true)
    }
    "propagate error from stream drain through handleError with throw" in {
      val result = rapid.Stream(1, 2, 3)
        .evalMap { i =>
          if (i == 2) Task.error[Int](new RuntimeException("stream element 2 failed"))
          else Task(i)
        }
        .drain
        .map(_ => "ok")
        .handleError { t =>
          throw t
        }
        .attempt
        .sync()
      result.isFailure should be(true)
      result.failed.get.getMessage should be("stream element 2 failed")
    }
  }
}
