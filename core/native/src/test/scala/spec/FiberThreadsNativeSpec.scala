package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minute, Span}
import org.scalatest.wordspec.AnyWordSpec
import rapid._

import scala.concurrent.duration._

/** A started fiber on Scala Native holds no thread while its task waits: a thousand fibers waiting on completables, or
  * on sleeps, leave the process's thread count where it was, and each still completes with its own result. */
class FiberThreadsNativeSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  override def timeLimit: Span = Span(1, Minute)

  private def threads(): Int = Option(new java.io.File("/proc/self/task").list()).map(_.length).getOrElse(0)

  "Started fibers" should {
    "hold no thread while they wait on a completable" in {
      // the pool's own workers up first, so what is counted after is only what the waiting fibers cost
      (1 to 64).map(i => Task(i).start()).foreach(_.sync())
      val before = threads()
      val waits = (1 to 1000).map(_ => Task.completable[Int])
      val fibers = waits.map(c => c.map(_ * 2).start())
      Task.sleep(500.millis).sync()
      val during = threads()
      waits.zipWithIndex.foreach { case (c, i) => c.success(i) }
      fibers.map(_.sync()) shouldBe (0 until 1000).map(_ * 2)
      (during - before) should be < 32
    }
    "hold no thread while they sleep" in {
      val before = threads()
      val fibers = (1 to 1000).map(i => Task.sleep(300.millis).map(_ => i).start())
      Task.sleep(100.millis).sync()
      val during = threads()
      fibers.map(_.sync()) shouldBe (1 to 1000)
      (during - before) should be < 32
    }
    "run on threads the system knows as rapid's" in {
      def comm(): String = {
        val in = new java.io.BufferedReader(new java.io.FileReader("/proc/thread-self/comm"))
        try in.readLine().trim finally in.close()
      }
      Task(comm()).start().sync() should startWith("rapid-")
      Task.sleep(10.millis).map(_ => comm()).start().sync() should startWith("rapid-")
    }
    "fail with what failed the task" in {
      val waiting = Task.completable[Int]
      val started = waiting.map(_ + 1).start()
      waiting.failure(new RuntimeException("no"))
      an[RuntimeException] should be thrownBy started.sync()
    }
  }
}
