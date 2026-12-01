package spec

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import rapid._

/**
 * What rapid allocates to make a task, run one, and start a fiber, held to budgets ([[Budgets]], per platform), so it
 * can not grow back unnoticed. Each is the bytes an operation allocated on average over a run of many, the least of
 * three runs after a warm-up: a stray allocation elsewhere (a test thread, a collector's bookkeeping) only ever adds,
 * so the least is the one that is the operation's own. The counts are the interpreters', made exact and the same under
 * any load: the JVM's specs run with -Xint and V8 with no optimizing compiler, so neither can remove an allocation in
 * one run and not the next; Scala Native counts every byte with no collector.
 *
 * Measured on 2026-11-30 (2.9.13 → 2.10.0, bytes; JVM -Xint, Scala.js without optimizing tiers, Scala Native's
 * release build): the numbers each budget was set from are in [[Budgets]].
 */
class AllocationBudgetSpec extends AnyWordSpec with Matchers {
  private val Runs = 3

  private def bytesPer(n: Int, everywhere: Boolean)(f: => Any): Long = {
    def measure(): Long = {
      Allocated.settle()
      val before = if (everywhere) Allocated.everywhere() else Allocated.here()
      var i = 0
      while (i < n) {
        f
        i += 1
      }
      val after = if (everywhere) Allocated.everywhere() else Allocated.here()
      (after - before) / n
    }
    measure()
    (1 to Runs).map(_ => measure()).min
  }

  private def check(name: String, bytes: Long, budget: Long) = {
    println(s"[allocation] ${Allocated.platform} $name: $bytes bytes (budget $budget)")
    withClue(s"$name allocated $bytes bytes, over its budget of $budget: ")(bytes should be <= budget)
  }

  private val N = 2000
  private val one: Task[Int] = Task.pure(1)
  private val inc: Int => Int = _ + 1
  private val next: Int => Task[Int] = i => Task.pure(i)
  private def maps(n: Int): Task[Int] = (1 to n).foldLeft(one)((t, _) => t.map(inc))
  private def flatMaps(n: Int): Task[Int] = (1 to n).foldLeft(one)((t, _) => t.flatMap(next))

  "Making a task" should {
    "cost its budget for Task(...)" in check("Task(...)", bytesPer(N, everywhere = false)(Task(1)), Budgets.apply)
    "cost its budget for a map" in check("map", bytesPer(N, everywhere = false)(one.map(inc)), Budgets.map)
    "cost its budget for a flatMap" in check("flatMap", bytesPer(N, everywhere = false)(one.flatMap(next)), Budgets.flatMap)
  }

  "Running a task" should {
    "cost its budget for sync of Task(...)" in
      check("sync of Task(...)", bytesPer(N, everywhere = false)(Task(1).sync()), Budgets.syncApply)
    "cost its budget for each map made and run" in {
      // ten maps more than one: what one more map costs, to make and to run, apart from sync's own
      val each = (bytesPer(N / 4, everywhere = false)(maps(11).sync()) - bytesPer(N, everywhere = false)(maps(1).sync())) / 10
      check("a map made and run", each, Budgets.mapRun)
    }
    "cost its budget for each flatMap made and run" in {
      val each =
        (bytesPer(N / 4, everywhere = false)(flatMaps(11).sync()) - bytesPer(N, everywhere = false)(flatMaps(1).sync())) / 10
      check("a flatMap made and run", each, Budgets.flatMapRun)
    }
    "cost its budget for a completable given its value" in check("completable", bytesPer(N, everywhere = false) {
      val c = Task.completable[Int]
      c.success(1)
      c.sync()
    }, Budgets.completable)
  }

  "Starting a fiber" should {
    "cost its budget, its result waited for" in
      check("start and sync", bytesPer(N / 2, everywhere = true)(one.start.sync().sync()), Budgets.startSync)
    "cost its budget, joined in a task" in
      check("start and join", bytesPer(N / 2, everywhere = true)(one.start.flatMap(_.join).sync()), Budgets.startJoin)
  }
}
