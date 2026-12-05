package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minute, Span}
import org.scalatest.wordspec.AnyWordSpec
import rapid._

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** FiberLocal where threads block: `sync`, fibers' results waited for, and parallel streams, whose workers are threads
  * of their own. */
class FiberLocalBlockingSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  override def timeLimit: Span = Span(1, Minute)

  private val run = FiberLocal[String]("run")

  private def handler(): Option[String] = run.get

  /** A value given later, from another thread, as an HTTP client's callback would. */
  private def later[T](millis: Long, value: T): Task[T] = Task.defer {
    val c = Task.completable[T]
    Platform.scheduleDelay(millis)(() => c.success(value))
    c
  }

  "FiberLocal under sync" should {
    "be seen by a task run with sync, and set back after" in {
      run.let("a")(later(5, ()).map(_ => handler())).sync() shouldBe Some("a")
      handler() shouldBe None
    }
    "be seen by a fiber started within it and waited for with sync" in {
      run.within("a")(later(5, ()).map(_ => handler()).start()).sync() shouldBe Some("a")
      handler() shouldBe None
    }
    "be seen by a task synced inside a task" in {
      run.let("a")(Task(later(5, ()).map(_ => handler()).sync())).sync() shouldBe Some("a")
    }
  }

  "FiberLocal in parallel streams" should {
    "reach par's workers, and what they wait on" in {
      val seen = run.let("a") {
        Stream.emits(1 to 50).par(maxThreads = 4, maxBuffer = 128) { i =>
          later((i % 3).toLong, i).map(_ => handler())
        }.toList
      }.sync()
      seen shouldBe List.fill(50)(Some("a"))
    }
    "reach a par fold's function" in {
      val seen = new ConcurrentLinkedQueue[Option[String]]()
      run.let("a") {
        Stream.emits(1 to 20).par(maxThreads = 4, maxBuffer = 128)(i => Task(i)).fold(0) { (acc, i) =>
          Task {
            seen.add(handler())
            acc + i
          }
        }
      }.sync() shouldBe 210
      seen.asScala.toList shouldBe List.fill(20)(Some("a"))
    }
    "reach parForeach's workers" in {
      val seen = new ConcurrentLinkedQueue[Option[String]]()
      run.let("a") {
        Stream.emits(1 to 30).parForeach(threads = 4) { i =>
          later((i % 4).toLong, i).map(_ => seen.add(handler())).unit
        }
      }.sync()
      seen.asScala.toList shouldBe List.fill(30)(Some("a"))
    }
    "keep two concurrent runs' values apart" in {
      def work(name: String): Task[List[Option[String]]] = run.let(name) {
        Stream.emits(1 to 40).par(maxThreads = 4, maxBuffer = 128) { i =>
          later((i % 5).toLong, i).flatMap(_ => Task.sleep(1.milli)).map(_ => handler())
        }.toList
      }
      val a = work("a").start()
      val b = work("b").start()
      a.sync() shouldBe List.fill(40)(Some("a"))
      b.sync() shouldBe List.fill(40)(Some("b"))
    }
  }
}
