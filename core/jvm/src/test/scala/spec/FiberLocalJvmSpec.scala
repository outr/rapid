package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minute, Span}
import org.scalatest.wordspec.AnyWordSpec
import rapid._

import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** FiberLocal on both kinds of JVM fiber: a virtual thread's, which blocks where it waits, and the pool's, which goes on
  * on whichever pool thread is free once woken. */
class FiberLocalJvmSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  override def timeLimit: Span = Span(1, Minute)

  private val run = FiberLocal[String]("run")

  private def handler(): Option[String] = run.get

  private val callbacks = Executors.newFixedThreadPool(2, r => {
    val t = new Thread(r, "fiber-local-spec-callback")
    t.setDaemon(true)
    t
  })

  /** A value given later, from a thread rapid does not own, as an HTTP client's callback would. */
  private def later[T](millis: Long, value: T): Task[T] = Task.defer {
    val c = Task.completable[T]
    callbacks.execute(() => {
      Thread.sleep(millis)
      c.success(value)
    })
    c
  }

  private def withFibers[T](virtual: Boolean)(f: => T): T = {
    val was = Task.Virtual
    Task.Virtual = virtual
    try f
    finally Task.Virtual = was
  }

  /** One run's work: every way a fiber waits, each line it would log recorded with the run it read. */
  private def runWork(name: String, lines: ConcurrentLinkedQueue[(String, Option[String])]): Task[Unit] = {
    def log(): Unit = lines.add(name -> handler())
    run.let(name) {
      for {
        _ <- Task(log())
        _ <- later(3, ())
        _ <- Task(log())
        _ <- Task.sleep(2.millis)
        _ <- Task(log())
        child <- later(2, ()).map(_ => log()).start
        _ <- child.join
        _ <- Task(log())
        _ <- (1 to 6).toList.map(i => later(i.toLong, ()).map(_ => log())).tasksPar
        _ <- Stream.emits(1 to 12).par(maxThreads = 3, maxBuffer = 128)(i => later((i % 3).toLong, ()).map(_ => log())).drain
        _ <- Task(log())
      } yield ()
    }
  }

  List(true -> "virtual-thread fibers", false -> "pool fibers").foreach { case (virtual, kind) =>
    s"FiberLocal on $kind" should {
      "follow each of several concurrent runs through all of its waits" in withFibers(virtual) {
        val lines = new ConcurrentLinkedQueue[(String, Option[String])]()
        val fibers = (1 to 4).toList.map(i => runWork(s"run-$i", lines).start())
        fibers.foreach(_.sync())
        val all = lines.asScala.toList
        all.size shouldBe 4 * (5 + 1 + 6 + 12)
        all.filter { case (name, seen) => !seen.contains(name) } shouldBe Nil
      }
      "leave the pool's threads carrying nothing once its fibers have waited and ended" in withFibers(virtual) {
        val lines = new ConcurrentLinkedQueue[(String, Option[String])]()
        runWork("run-1", lines).start().sync()
        val unset = withFibers(virtual = false) {
          (1 to 64).toList.map(_ => Task.sleep(1.milli).map(_ => handler()).start()).map(_.sync())
        }
        unset.distinct shouldBe List(None)
      }
    }
  }

  "FiberLocal and SingleThreadAgent" should {
    "carry the caller's values to the agent's thread" in {
      val agent = SingleThreadAgent("fiber-local-spec")(Task(()))
      try run.let("a")(Task.defer(agent(_ => handler()))).sync() shouldBe Some("a")
      finally agent.dispose().sync()
    }
  }
}
