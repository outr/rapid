package spec

import org.scalatest.concurrent.AsyncTimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minutes, Span}
import org.scalatest.time.SpanSugar.convertIntToGrainOfTime
import org.scalatest.wordspec.AsyncWordSpec
import rapid._
import rapid.monitor.StatsTaskMonitor

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.duration.FiniteDuration

class BasicsAsyncSpec extends AsyncWordSpec with AsyncTaskSpec with Matchers with AsyncTimeLimitedTests {
  // Guards against a test that never ends, not bounds on how long one takes: on a loaded machine Scala.js's one thread
  // had a few percent of a core, and work of seconds took minutes.
  override def timeLimit: Span = Span(10, Minutes)
  override implicit protected val testTimeout: FiniteDuration = 10.minutes

  /** Flat maps enough to overflow any stack many times over (a few thousand frames on Scala.js) had each been a frame. */
  private val deep = 1_000_000

  "Basics sync" should {
    val monitor = new StatsTaskMonitor

    "set up stats monitor" in {
      // StatsTaskMonitor no longer wired through Task.monitor in this refactor
      // Task.monitor = monitor
      Task.succeed
    }
    "handle a simple task" in {
      val i = Task {
        5 * 5
      }
      i.map { n =>
        n should be(25)
      }
    }
    "handle a simple task mapping" in {
      val i = Task {
        5 * 5
      }
      val s = i.map { v =>
        s"Value: $v"
      }
      s.map { s =>
        s should be("Value: 25")
      }
    }
    "handle flat mapping" in {
      val task = (1 to 10).foldLeft(Task(0))((t, i) => t.flatMap { total =>
        Task(total + i)
      })
      task.map { result =>
        result should be(55)
      }
    }
    "throw an error and recover" in {
      val result = Task[String](throw new RuntimeException("Die Die Die"))
        .handleError { _ =>
          Task.pure("Recovered")
        }
      result map { s =>
        s should be("Recovered")
      }
    }
    "process a list of tasks to a task with a list" in {
      val list = List(
        Task("One"), Task("Two"), Task("Three")
      )
      list.tasks.map { list =>
        list should be(List("One", "Two", "Three"))
      }
    }
    "create a Unique value" in {
      Unique.withLength(32).map { s =>
        s.length should be(32)
      }
    }
    "flatMap a million times without overflowing" in {
      val max = deep
      def count(i: Int): Task[Int] = if (i >= max) {
        Task.pure(i)
      } else {
        Task(i + 1).flatMap(count)
      }
      count(0).map { result =>
        result should be(max)
      }
    }
    "create a recursive flatMap method that runs asynchronously" in {
      val max = deep
      val counter = new AtomicInteger(0)
      def count(i: Int): Task[Int] = if (i >= max) {
        Task.pure(i)
      } else {
        counter.incrementAndGet()
        Task(i + 1).flatMap(count)
      }
      count(0).start()
      def waitForCount(): Task[Unit] = if (counter.get() == max) {
        Task.unit
      } else {
        Task.sleep(100.millis).next(waitForCount())
      }
      waitForCount().map { _ =>
        counter.get() should be(max)
      }
    }
    "write stats out" in {
      println(monitor.report())
      Task.succeed
    }
    "handle condition" in {
      var counter = 0
      Task.condition(Task {
        counter += 1
        if (counter >= 5) {
          true
        } else {
          false
        }
      }, delay = 25.millis).function {
        counter should be(5)
      }
    }
    "verify start and forget functionality with effect" in {
      var condition = false
      Task.sleep(100.millis).effect(Task {
        condition = true
      }).start()
      Task.condition(Task.function(condition), delay = 25.millis).function {
        condition should be(true)
      }
    }
    "verify timed works properly" in {
      // Ten timed runs in parallel. That they overlap is shown by each waiting, inside its timing, until all ten have
      // started: run one at a time, the first would wait for ever. The timer adds up every run's own time, so it holds
      // at least what each measured of itself inside the timing, on the same clock. Wall-clock bounds (each sleep 25 ms,
      // the whole under 250) failed on a loaded machine, and a timer on Scala.js can fire early by its loop's clock.
      val timer = Timer()
      val count = 10
      val started = new AtomicInteger(0)
      val allStarted = Task.completable[Unit]
      val inner = new AtomicLong(0L)
      val timed = Task.timed(timer) {
        Task.defer {
          val begin = System.nanoTime()
          if (started.incrementAndGet() == count) allStarted.success(())
          allStarted.next(Task.sleep(25.millis)).map(_ => inner.addAndGet(System.nanoTime() - begin))
        }
      }
      (0 until count).map(_ => timed).tasksPar.function {
        started.get() should be(count)
        inner.get() should be > 0L
        timer.elapsedNanos should be >= inner.get()
      }
    }
    "verify CompletableTask.onSuccess" in {
      var text = ""
      val completable = Task.completable[String]
      completable.onComplete {
        case scala.util.Success(s) =>
        text = s
        case scala.util.Failure(_) => ()
      }
      completable.success("Test")
      text should be("Test")
    }
    "run Task.and in parallel and return results" in {
      val left = Task.sleep(10.millis).map(_ => 1)
      val right = Task.sleep(10.millis).map(_ => 2)
      val both = left.and(right)
      both.map { case (l, r) =>
        l should be(1)
        r should be(2)
      }
    }
    "preserve original failure when guarantee finalizer fails" in {
      val mainEx = new RuntimeException("main boom")
      val finEx = new RuntimeException("finalizer boom")
      val t = Task.error[String](mainEx).guarantee(Task { throw finEx })
      t.attempt.map {
        case scala.util.Success(_) => fail("expected failure")
        case scala.util.Failure(e) => e should be (mainEx)
      }
    }
    "flatMap from UnitTask into Unit function should not cast Some to Unit" in {
      val t = Task.unit.flatMap { _ => Task.pure(1) }
      t.map { v => v should be (1) }
    }
    "start and wait for four tasks to complete" in {
      // The four run at once: each waits until all four have started, which four run one after another never would.
      // (A bound of a second on four 500 ms sleeps failed on a loaded machine.)
      val started = new AtomicInteger(0)
      val allStarted = Task.completable[Unit]
      def sleeper(n: Int): Task[Int] = Task.defer {
        if (started.incrementAndGet() == 4) allStarted.success(())
        allStarted.next(Task.sleep(50.millis)).map(_ => n)
      }
      val task = for {
        f1 <- sleeper(1).start
        f2 <- sleeper(2).start
        f3 <- sleeper(3).start
        f4 <- sleeper(4).start
        r1 <- f1
        r2 <- f2
        r3 <- f3
        r4 <- f4
      } yield List(r1, r2, r3, r4)
      task.map { results =>
        results should be(List(1, 2, 3, 4))
        started.get() should be(4)
      }
    }
    "verify chunk + fold" in {
      rapid.Stream.emits(0 to 100)
        .chunk(chunkSize = 10)
        .fold(0)((total, values) => Task.pure(total + values.sum))
        .map { total =>
          total should be(5050)
        }
    }
  }
}