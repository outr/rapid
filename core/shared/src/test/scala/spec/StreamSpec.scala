package spec

import org.scalatest.concurrent.TimeLimitedTests
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Minutes, Span}
import rapid._

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable.ListBuffer

class StreamSpec extends AnyWordSpec with Matchers with TimeLimitedTests {
  // A guard against a test that never ends, not a bound on how long one takes: Scala.js runs these on one thread,
  // which a loaded machine can starve for minutes.
  override def timeLimit: Span = Span(10, Minutes)

  "Stream" should {
    "run an onErrorFinalize finalizer when the stream's own task fails" in {
      var seen: Option[Throwable] = None
      val boom = new RuntimeException("task failed")
      Stream
        .force(Task.error[Stream[Int]](boom))
        .onErrorFinalize(t => Task { seen = Some(t) })
        .toList
        .attempt
        .map { outcome =>
          outcome.isFailure should be(true)
          seen.map(_.getMessage) should be(Some("task failed"))
        }
    }
        "run a guarantee finalizer when the stream's own task fails" in {
      // A stream whose TASK fails never yields a pull, so a finalizer
      // attached only to the pull never runs — and whatever the
      // finalizer was releasing (a permit, a connection) leaks at
      // exactly the moment the stream failed to start.
      val ran = new AtomicBoolean(false)
      val stream = Stream
        .force[Int](Task.error(new RuntimeException("stream never started")))
        .guarantee(Task(ran.set(true)))
      val outcome = stream.toList.attempt.sync()
      outcome.isFailure should be(true)
      ran.get() should be(true)
    }

    "run a guarantee finalizer exactly once when the task fails" in {
      val count = new AtomicInteger(0)
      val stream = Stream
        .force[Int](Task.error(new RuntimeException("boom")))
        .guarantee(Task(count.incrementAndGet()).unit)
      stream.toList.attempt.sync()
      count.get() should be(1)
    }

    "call close on Pull for normal completion and on error" in {
      @volatile var closed = false
      val base = Pull.fromList(List(1, 2, 3))
      val pull = Pull(base.pull, Task { closed = true })
      // normal completion
      Stream(Task.pure(pull)).toList.sync() shouldEqual List(1, 2, 3)
      closed shouldBe true

      // error path via evalMap that throws
      closed = false
      var i = 0
      val errPull = Pull(Task {
        i += 1
        if (i == 1) Step.Emit(1) else Step.Stop
      }, Task { closed = true })
      val erring = Stream(Task.pure(errPull)).evalMap { _ => Task.error(new RuntimeException("boom")) }

      intercept[RuntimeException] {
        erring.toList.sync()
      }
      closed shouldBe true
    }

    "handleErrorWith — pass through when no error occurs" in {
      Stream.emits(List(1, 2, 3)).handleErrorWith(_ => Stream.emits(List(99))).toList.sync() shouldEqual List(1, 2, 3)
    }
    "handleErrorWith — recover to the fallback when the stream errors before emitting" in {
      val erring = Stream.emit(1).evalMap[Int](_ => Task.error(new RuntimeException("boom")))
      erring.handleErrorWith(_ => Stream.emits(List(7, 8, 9))).toList.sync() shouldEqual List(7, 8, 9)
    }
    "handleErrorWith — preserve the prefix emitted before the error, then append the recovery" in {
      val partial = Stream.emits(List(1, 2, 3)).evalMap[Int](x =>
        if (x == 2) Task.error(new RuntimeException("boom")) else Task.pure(x))
      partial.handleErrorWith(_ => Stream.emits(List(99))).toList.sync() shouldEqual List(1, 99)
    }
    "handleErrorWith — propagate when the recovery stream itself re-raises" in {
      val erring = Stream.emit(1).evalMap[Int](_ => Task.error(new RuntimeException("boom")))
      intercept[RuntimeException] {
        erring.handleErrorWith(t => Stream.emit(()).evalMap[Int](_ => Task.error(t))).toList.sync()
      }
    }
    "handleErrorWith — expose the thrown error to the recovery function" in {
      val erring = Stream.emit(1).evalMap[Int](_ => Task.error(new RuntimeException("the-message")))
      erring.handleErrorWith(t => Stream.emits(List(t.getMessage.length))).toList.sync() shouldEqual List("the-message".length)
    }
    "handleErrorWith — recover from Stream.force(Task.error) under flatMap" in {
      val erring: Stream[Int] = Stream.force(Task.error(new RuntimeException("boom")))
      erring.flatMap(x => Stream.emit(x)).handleErrorWith(_ => Stream.emits(List(1, 2))).toList.sync() shouldEqual List(1, 2)
    }
    "handleErrorWith — close the recovery stream once when the stream is drained" in {
      val closes = new AtomicInteger(0)
      val partial = Stream.emits(List(1, 2, 3)).evalMap[Int](x =>
        if (x == 2) Task.error(new RuntimeException("boom")) else Task.pure(x))
      partial
        .handleErrorWith(_ => Stream.emits(List(7, 8)).guarantee(Task(closes.incrementAndGet()).unit))
        .drain
        .sync()
      closes.get() shouldEqual 1
    }
    "handleErrorWith — close the recovery stream once when an early take stops it" in {
      val closes = new AtomicInteger(0)
      val partial = Stream.emits(List(1, 2, 3)).evalMap[Int](x =>
        if (x == 2) Task.error(new RuntimeException("boom")) else Task.pure(x))
      val taken = partial
        .handleErrorWith(_ => Stream.emits(List(7, 8, 9)).guarantee(Task(closes.incrementAndGet()).unit))
        .take(2)
        .toList
        .sync()
      taken shouldEqual List(1, 7)
      closes.get() shouldEqual 1
    }
    "handleErrorWith — close the recovery stream once when it raises" in {
      val closes = new AtomicInteger(0)
      val erring = Stream.emit(1).evalMap[Int](_ => Task.error(new RuntimeException("boom")))
      val recovery = Stream.emits(List(7, 8)).evalMap[Int](x =>
        if (x == 8) Task.error(new RuntimeException("recovery failed")) else Task.pure(x))
      intercept[RuntimeException] {
        erring
          .handleErrorWith(_ => recovery.guarantee(Task(closes.incrementAndGet()).unit))
          .toList
          .sync()
      }.getMessage shouldEqual "recovery failed"
      closes.get() shouldEqual 1
    }
    "handleErrorWith — recover from an evalMap error in a ++ RHS after a real prefix" in {
      val erring = Stream.emits(List(1)) ++ Stream.emit(()).evalMap[Int](_ => Task.error(new RuntimeException("boom")))
      erring.handleErrorWith(_ => Stream.emits(List(9))).toList.sync() shouldEqual List(1, 9)
    }
    "handleErrorWith — recover from a Concat-nested error (emit then error via ++)" in {
      val tail: Stream[Int] = Stream.force(Task.error(new RuntimeException("boom")))
      val erring = Stream.emit(0).flatMap(_ => Stream.empty[Int]) ++ tail
      erring.handleErrorWith(_ => Stream.emits(List(5, 6))).toList.sync() shouldEqual List(5, 6)
    }

    "correctly map elements" in {
      val stream = Stream.emits(List(1, 2, 3, 4))
      val result = stream.map(_ * 2).toList.sync()
      result shouldEqual List(2, 4, 6, 8)
    }
    "correctly flatMap elements" in {
      val stream = Stream.emits(List(1, 2, 3))
      val result = stream.flatMap(x => Stream.emits(List(x, x * 2))).toList.sync()
      result shouldEqual List(1, 2, 2, 4, 3, 6)
    }
    "filter elements based on a predicate" in {
      val stream = Stream.emits(List(1, 2, 3, 4, 5))
      val result = stream.filter(_ % 2 == 0).toList.sync()
      result shouldEqual List(2, 4)
    }
    "take elements while a condition holds" in {
      val stream = Stream.emits(List(1, 2, 3, 4, 5))
      val result = stream.takeWhile(_ < 4).toList.sync()
      result shouldEqual List(1, 2, 3)
    }
    "evaluate elements sequentially with evalMap" in {
      val stream = Stream.emits(List(1, 2, 3))
      val result = stream.evalMap(x => Task(x * 2)).toList.sync()
      result shouldEqual List(2, 4, 6)
    }
    "chunk a stream with a few items" in {
      val chunks = Stream.emits(0 until 23).chunk(10).toList.sync()
      chunks should be(List(Vector(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), Vector(10, 11, 12, 13, 14, 15, 16, 17, 18, 19), Vector(20, 21, 22)))
    }
    "chunk a stream with no items" in {
      val chunks = Stream[Int]().chunk(10).evalMap { v => Task(v.map(_ * 100)) }.toList.sync()
      chunks should be(Nil)
    }
    "evaluate elements in parallel with par" in {
      val stream = Stream.emits(List(1, 2, 3, 4))
      val result = stream.par(2)(x => Task(x * 2)).toList.sync()
      result.sorted shouldEqual List(2, 4, 6, 8) // Sorting to account for parallel execution order
    }
    "limit parallelism with par" in {
      val stream = Stream.emits(List(1, 2, 3, 4, 5, 6))
      val result = stream.par(3)(x => Task(x * 2)).toList.sync()
      result.sorted shouldEqual List(2, 4, 6, 8, 10, 12) // Sorting to account for parallel execution order
    }
    "append two streams" in {
      val stream1 = Stream.emits(List(1, 2, 3))
      val stream2 = Stream.emits(List(4, 5, 6))
      val result = stream1.append(stream2).toList.sync()
      result shouldEqual List(1, 2, 3, 4, 5, 6)
    }
    "not acquire the appended stream's pull until the left side terminates" in {
      // The right operand's `task` (resource acquisition / effects) must be
      // deferred until the left drains — not run up front when the combined
      // stream starts. A right side whose `task` records when it ran proves
      // the ordering: it must fire only after every left element is pulled.
      val order = new ListBuffer[String]
      val left = Stream.emits(List("a", "b", "c")).map { v =>
        order.synchronized(order += s"left:$v")
        v
      }
      val right = Stream(Task {
        order.synchronized(order += "right:acquire")
        Pull.fromList(List("d"))
      })
      val result = (left ++ right).toList.sync()
      result shouldEqual List("a", "b", "c", "d")
      order.toList shouldEqual List("left:a", "left:b", "left:c", "right:acquire")
    }
    "not acquire the appended stream's pull when the left side is short-circuited" in {
      // If the consumer stops before the left drains, the right side's
      // `task` must never run.
      val acquired = new AtomicBoolean(false)
      val right = Stream(Task {
        acquired.set(true)
        Pull.fromList(List(99))
      })
      val result = (Stream.emits(List(1, 2, 3)) ++ right).take(2).toList.sync()
      result shouldEqual List(1, 2)
      acquired.get() shouldBe false
    }
    "unfoldStreamEval closes each page before fetching the next" in {
      val closed = new AtomicInteger(0)
      val pages = 10

      def mkPage(i: Int): Stream[Int] = {
        val base = Pull.fromList(List(i))
        val pull = Pull(base.pull, Task { closed.incrementAndGet(); () })
        Stream(Task.pure(pull))
      }

      val s = Stream.unfoldStreamEval(0) { i =>
        Task {
          // At the time we are asked to produce page i, all previous pages must already be closed.
          closed.get() shouldEqual i
          if (i >= pages) None else Some(mkPage(i) -> (i + 1))
        }
      }

      s.toList.sync() shouldEqual (0 until pages).toList
      closed.get() shouldEqual pages
    }
    "handle empty streams correctly" in {
      val emptyStream = Stream.empty[Int]
      val result = emptyStream.toList.sync()
      result shouldEqual List.empty[Int]
    }
    "convert a stream to a list" in {
      val stream = Stream.emits(List(1, 2, 3, 4, 5))
      val result = stream.toList.sync()
      result shouldEqual List(1, 2, 3, 4, 5)
    }
    "filter out None from list" in {
      val stream = Stream(Some(1), None, Some(2), None, Some(3))
      val result = stream.unNone.toList.sync()
      result should be(List(1, 2, 3))
    }
    "read bytes into lines" in {
      val stream = Stream.emits(
        """This
          |is
          |multiple
          |lines""".stripMargin.getBytes("UTF-8").toIndexedSeq)
      stream.lines.toList.sync() should be(List("This", "is", "multiple", "lines"))
    }
    "zip with index correctly and handle empty" in {
      Stream.emits(List("a", "b", "c"))
        .zipWithIndex
        .toList
        .sync() shouldEqual List(("a", 0), ("b", 1), ("c", 2))

      Stream.empty[Int]
        .zipWithIndex
        .toList
        .sync() shouldEqual Nil
    }
    "distinct keeps first occurrence and preserves order" in {
      val stream = Stream.emits(List(1, 2, 1, 3, 2, 4, 4, 5))
      val result = stream.distinct.toList.sync()
      result shouldEqual List(1, 2, 3, 4, 5)
    }
    "groupSequential groups adjacent items by key" in {
      // Keys: a a a | b b | a | c c
      val in = List("aa", "a", "aaa", "bb", "b", "a", "cc", "c")
      val stream = Stream.emits(in).groupSequential((s: String) => s.head)
      val groups = stream.toList.sync()
      groups.map(g => g.group -> g.results) should be(List(
        ('a', List("aa", "a", "aaa")),
        ('b', List("bb", "b")),
        ('a', List("a")),
        ('c', List("cc", "c"))
      ))
    }
    "groupSequential completes with nested concats and stateful grouper" in {
      // Build a stream that emits via nested concats (like sorted/indexed sources)
      val s1 = Stream.emits(List("a1", "a2", "b1"))
      val s2 = Stream.emits(List("b2", "b3", "c1", "c2"))
      val merged = Stream.merge(Task(Pull.fromList(List(s1, s2))))
      // Stateful grouper that depends on previous seen key but still terminates
      var last: Option[Char] = None
      val grouped = merged.groupSequential((s: String) => { val k = s.head; last = Some(k); k })
      val out = grouped.toList.sync()
      out.map(g => g.group -> g.results.map(_.head)) shouldEqual List(
        ('a', List('a','a')),
        ('b', List('b','b','b')),
        ('c', List('c','c'))
      )
    }
    "group by separator" in {
      val s = Stream.emits(List(1, 2, 0, 3, 4, 0, 5, 6, 7, 0))
      val groups = s.group(_ == 0).toList.sync()
      groups shouldEqual List(
        List(1, 2),
        List(3, 4),
        List(5, 6, 7)
      )
    }
    "takeWhileWithFirst stops when predicate fails vs first element" in {
      val in = List(10, 11, 12, 19, 20, 21)
      val out = Stream.emits(in).takeWhileWithFirst((first, cur) => (cur - first) < 10).toList.sync()
      out shouldEqual List(10, 11, 12, 19) // 19 - 10 = 9 ok; 20 would be 10 -> stop before 20
    }
    "slice selects a half-open interval and stops" in {
      val out = Stream.emits(0 until 10).slice(3, 7).toList.sync()
      out shouldEqual List(3, 4, 5, 6)
    }
    "sliding with step works at tail boundaries" in {
      val out = Stream.emits(1 to 7).sliding(size = 3, step = 2).toList.sync()
      out shouldEqual List(
        Vector(1, 2, 3),
        Vector(3, 4, 5),
        Vector(5, 6, 7),
        Vector(7)               // tail remainder
      )
    }
    "evalTap runs effects without changing values" in {
      val seen = scala.collection.mutable.ArrayBuffer.empty[Int]
      val out = Stream.emits(List(1, 2, 3))
        .evalTap(i => Task { seen += i })
        .toList
        .sync()
      out shouldEqual List(1, 2, 3)
      seen.toList shouldEqual List(1, 2, 3)
    }
    "zip / zipWith / zipAll behave as expected" in {
      val a = Stream.emits(List(1, 2, 3))
      val b = Stream.emits(List(10, 20))
      a.zip(b).toList.sync() shouldEqual List((1, 10), (2, 20))
      a.zipWith(b)(_ + _).toList.sync() shouldEqual List(11, 22)
      a.zipAll(b, thisElem = -1, otherElem = -2).toList.sync() shouldEqual List(
        (1, 10), (2, 20), (3, -2)
      )
    }
    "exists / forall / find / contains work" in {
      val s = Stream.emits(List(2, 4, 6, 8))
      s.exists(_ == 6).sync() shouldBe true
      s.exists(_ == 5).sync() shouldBe false
      s.forall(_ % 2 == 0).sync() shouldBe true
      s.find(_ > 5).sync() shouldEqual Some(6)
      s.contains(8).sync() shouldBe true
      s.contains(3).sync() shouldBe false
    }
    "reduce folds non-empty and errors on empty" in {
      val s = Stream.emits(List(1, 2, 3, 4))
      s.reduce((a: Int, b: Int) => Task(a + b)).sync() shouldEqual 10

      val empty = Stream.empty[Int]
      val ex = intercept[NoSuchElementException] {
        empty.reduce((a: Int, b: Int) => Task(a + b)).sync()
      }
      ex.getMessage should include ("Stream.reduce on empty stream")
    }
    "first / firstOption / last / lastOption" in {
      val s = Stream.emits(List(7, 8, 9))
      s.first.sync() shouldEqual 7
      s.firstOption.sync() shouldEqual Some(7)
      s.last.sync() shouldEqual 9
      s.lastOption.sync() shouldEqual Some(9)

      val e = Stream.empty[Int]
      e.firstOption.sync() shouldEqual None
      e.lastOption.sync() shouldEqual None
      intercept[NoSuchElementException](e.first.sync())
      intercept[NoSuchElementException](e.last.sync())
    }
    "zipWithIndexAndTotal computes total first then pairs" in {
      val s = Stream.emits(List("a", "b", "c")).zipWithIndexAndTotal
      s.toList.sync() shouldEqual List(
        ("a", 0, 3),
        ("b", 1, 3),
        ("c", 2, 3)
      )
    }
    "materializedCursorEvalMap basic scenario" in {
      // Keep only values not equal to the immediately previous output (simple de-dup)
      val s = Stream.emits(List(1, 1, 2, 2, 2, 3))
      val out =
        s.materializedCursorEvalMap[Int, Int](
          (next, cursor) => {
            val keep = cursor.previous(1).forall(_ != next)
            if (keep) Task.pure(cursor.add(next)) else Task.pure(cursor)
          }
        ).toList.sync()

      out shouldEqual List(1, 2, 3)
    }
    "append ++ alias produces same result" in {
      val s1 = Stream.emits(List(1, 2))
      val s2 = Stream.emits(List(3))
      s1.append(s2).toList.sync() shouldEqual List(1, 2, 3)
      (s1 ++ s2).toList.sync() shouldEqual List(1, 2, 3)
    }
    "evalForge works" in {
      val forge = Forge[Int, Int](i => Task(i * 3))
      Stream.emits(List(2, 3, 4)).evalForge(forge).toList.sync() shouldEqual List(6, 9, 12)
    }
    "take n elements then stop" in {
      val out = Stream.emits(1 to 10).take(3).toList.sync()
      out shouldEqual List(1, 2, 3)
    }
    "drop n elements then emit the rest" in {
      val out = Stream.emits(1 to 5).drop(2).toList.sync()
      out shouldEqual List(3, 4, 5)
    }
    "dropWhile drops until predicate fails then emits everything" in {
      val out = Stream.emits(List(1, 2, 3, 1, 2, 3)).dropWhile(_ < 3).toList.sync()
      out shouldEqual List(3, 1, 2, 3)
    }
    "slice selects half-open range [from, until)" in {
      val out = Stream.emits(0 until 10).slice(4, 8).toList.sync()
      out shouldEqual List(4, 5, 6, 7)
    }
    "sliding windows with default step=1" in {
      val out = Stream.emits(1 to 5).sliding(size = 3).toList.sync()
      out shouldEqual List(
        Vector(1, 2, 3),
        Vector(2, 3, 4),
        Vector(3, 4, 5),
        Vector(4, 5),
        Vector(5)
      )
    }
    "scanLeft accumulates and emits intermediate states" in {
      val out = Stream.emits(List(1, 2, 3, 4))
        .scanLeft(0)(_ + _)
        .toList
        .sync()
      out shouldEqual List(1, 3, 6, 10)
    }
    "fold accumulates via effect and returns final value" in {
      val out = Stream.emits(List(1, 2, 3, 4))
        .fold(0)((acc, n) => Task(acc + n))
        .sync()
      out shouldEqual 10
    }
    "evalFlatMap flattens Option results" in {
      val out = Stream.emits(1 to 6)
        .evalFlatMap(n => Task(if (n % 2 == 0) Some(n * 10) else None))
        .toList
        .sync()
      out shouldEqual List(20, 40, 60)
    }
    "evalForeach (alias evalTap) runs effects without altering stream" in {
      val seen = scala.collection.mutable.ArrayBuffer.empty[Int]
      val out = Stream.emits(List(3, 4))
        .evalForeach(n => Task { seen += n })
        .toList
        .sync()
      out shouldEqual List(3, 4)
      seen.toList shouldEqual List(3, 4)
    }
    "intersperse inserts separators between elements" in {
      val out = Stream.emits(List("a", "b", "c"))
        .intersperse("|")
        .toList
        .sync()
      out shouldEqual List("a", "|", "b", "|", "c")
    }
    "partition splits by predicate into left/right streams" in {
      val (evens, odds) = Stream.emits(1 to 6).partition(_ % 2 == 0)
      evens.toList.sync() shouldEqual List(2, 4, 6)
      odds.toList.sync()  shouldEqual List(1, 3, 5)
    }
    "groupBy builds a Map[K, List[V]] and preserves per-key order" in {
      val out = Stream.emits(List("aa", "a", "bbb", "b", "cc"))
        .groupBy(_.head)
        .sync()
      out('a') shouldEqual List("aa", "a")
      out('b') shouldEqual List("bbb", "b")
      out('c') shouldEqual List("cc")
    }
    "count returns element count" in {
      Stream.emits(1 to 123).count.sync() shouldEqual 123
      Stream.empty[Int].count.sync() shouldEqual 0
    }
    "toVector collects all elements" in {
      Stream.emits(List(5, 6, 7)).toVector.sync() shouldEqual Vector(5, 6, 7)
    }
    "guarantee a result with success" in {
      var triggered = false
      Stream(1, 2, 3).guarantee(Task {
        triggered = true
      }).sum.map { total =>
        total should be(6)
        triggered should be(true)
      }.sync()
    }
    "guarantee a result with failure" in {
      var triggered = false
      Stream(1, 2, 3).guarantee(Task {
        triggered = true
      }).map { i =>
        if (i == 2) throw new RuntimeException("i = 2!")
      }.drain.attempt.map { result =>
        result.isFailure should be(true)
        triggered should be(true)
      }.sync()
    }
    "ParallelStream toList preserves input order and filters None" in {
      val in  = 1 to 20
      val ps  = Stream.emits(in).par(maxThreads = 4, maxBuffer = 64) { i =>
        Task.pure(i * 10) // plain value
      }.collect { case x if (x / 10) % 2 == 0 => x } // keep evens
      ps.toList.sync() shouldEqual in.filter(_ % 2 == 0).map(_ * 10).toList
    }
    "ParallelStream collect applies PartialFunction after forge" in {
      val ps = Stream.emits(1 to 10)
        .par(maxThreads = 3) { i => Task.pure(i) }     // plain value
        .collect { case x if x % 3 == 0 => x * 2 }
      ps.toList.sync() shouldEqual List(6, 12, 18)
    }
    "ParallelStream count counts only Some results" in {
      val ps = Stream.emits(1 to 10)
        .par(maxThreads = 2) { i => Task.pure(i) }
        .collect { case i if i <= 7 => i }
      ps.count.sync() shouldEqual 7
    }
    "ParallelStream fold accumulates effectfully" in {
      val ps = Stream.emits(1 to 5).par(maxThreads = 2) { i => Task.pure(i) }
      val sum = ps.fold(0)((acc, r) => Task.pure(acc + r)).sync()
      sum shouldEqual 15
    }
    "ParallelStream drain runs side effects exactly once per kept element" in {
      val seen = new java.util.concurrent.atomic.AtomicInteger(0)
      val ps = Stream.emits(1 to 50).par(maxThreads = 4) { i =>
        Task.pure(i) // no filtering here
      }
      ps.drain.sync()
      seen.get() shouldEqual 0
      val kept = Stream.emits(1 to 50).par(maxThreads = 4) { i =>
        Task {
          if (i % 5 == 0) seen.incrementAndGet()
          i
        }
      }.collect { case i if i % 5 == 0 => i }
      kept.toList.sync() shouldEqual List(5, 10, 15, 20, 25, 30, 35, 40, 45, 50)
      seen.get() shouldEqual 10
    }
    "ParallelStream handles empty stream" in {
      val ps = Stream.empty[Int].par(maxThreads = 4)(i => Task.pure(i * 2))
      ps.toList.sync() shouldEqual Nil
      ps.count.sync() shouldEqual 0
    }
    "ParallelStream basic stress (large input)" in {
      val n  = 100_000
      val ps = Stream.emits(0 until n).par(maxThreads = 8, maxBuffer = 4096) { i =>
        Task.pure(i)
      }.collect { case i if (i & 1) == 0 => i }
      val out = ps.toList.sync()
      out.size shouldEqual n / 2
      out.headOption shouldEqual Some(0)
      out.lastOption shouldEqual Some(n - (if (n % 2 == 0) 2 else 1))
    }
    "ParallelStream propagates worker failure (first error wins)" in {
      val ps = Stream.emits(1 to 10).par(maxThreads = 4) { i =>
        if (i == 7) Task.error(new RuntimeException("boom"))
        else Task.pure(i)
      }
      val ex = intercept[RuntimeException] {
        ps.toList.sync()
      }
      ex.getMessage shouldBe "boom"
    }
    "ParallelStream completes with exactly 24 records using defaults" in {
      val in = 1 to 24
      val out = Stream.emits(in).par() { i => Task.pure(i) }.toList.sync()
      out shouldEqual in.toList
    }
    "ParallelStream with records == default threads completes" in {
      val n = ParallelStream.DefaultMaxThreads
      val out = Stream.emits(1 to n).par() { i => Task.pure(i) }.toList.sync()
      out.sorted shouldEqual (1 to n).toList
    }
    "ParallelStream over chunked single batch of 24 using par(24) runs forge exactly once" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      val seenSize = new java.util.concurrent.atomic.AtomicInteger(0)
      Stream.emits(1 to 24)
        .chunk(24)
        .par(maxThreads = 24) { vec =>
          Task {
            seenSize.set(vec.size)
            counter.incrementAndGet()
          }
        }
        .drain
        .sync()
      counter.get() shouldBe 1
      seenSize.get() shouldBe 24
    }
    "ParallelStream chunk(24).par(32).drain completes and runs forge" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      val seenSize = new java.util.concurrent.atomic.AtomicInteger(0)
      Stream.emits(1 to 24)
        .chunk(24)
        .par(maxThreads = 32) { vec =>
          Task {
            seenSize.set(vec.size)
            counter.incrementAndGet()
          }
        }
        .drain
        .sync()
      counter.get() shouldBe 1
      seenSize.get() shouldBe 24
    }
    "ParallelStream chunk(64 > n).par(32).drain completes and runs forge once" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      val seenSize = new java.util.concurrent.atomic.AtomicInteger(0)
      Stream.emits(1 to 24)
        .chunk(64)
        .par(maxThreads = 32) { vec =>
          Task {
            seenSize.set(vec.size)
            counter.incrementAndGet()
          }
        }
        .drain
        .sync()
      counter.get() shouldBe 1
      seenSize.get() shouldBe 24
    }
    "verify onFinalize executes properly" in {
      var finalized = false
      val s = Stream.emits(1 to 10).onFinalize(Task {
        finalized = true
      }).fold(0)((total, i) => Task.pure(total + i))
      finalized should be(false)
      s.sync() should be(55)
      finalized should be(true)
    }
    "take does not pull past the last value it needs" in {
      val pulled = new AtomicInteger(0)
      val stream = Stream(Task(Pull(Task[Step[Int]](Step.Emit(pulled.incrementAndGet())))))
      stream.take(3).toList.sync() should be(List(1, 2, 3))
      pulled.get() should be(3)
      stream.take(0).toList.sync() should be(Nil)
      pulled.get() should be(3)
    }
    "a stream gives the same values each time it runs" in {
      val numbers = Stream.emits(List(1, 2, 2, 3, 4))
      val streams = List[(String, Stream[Any])](
        "take" -> numbers.take(3),
        "takeWhile" -> numbers.takeWhile(_ < 3),
        "takeWhileWithFirst" -> numbers.takeWhileWithFirst((first, next) => next - first < 2),
        "drop" -> numbers.drop(2),
        "dropWhile" -> numbers.dropWhile(_ < 3),
        "slice" -> numbers.slice(1, 4),
        "zipWithIndex" -> numbers.zipWithIndex,
        "scanLeft" -> numbers.scanLeft(0)(_ + _),
        "distinct" -> numbers.distinct,
        "distinctOn" -> numbers.distinctOn(_ % 2),
        "intersperse" -> numbers.intersperse(0),
        "sliding" -> numbers.sliding(2),
        "chunk" -> numbers.chunk(2),
        "groupSequential" -> numbers.groupSequential((i: Int) => i / 2),
        "group" -> numbers.group(_ == 2)
      )
      val runs = streams.map { case (name, stream) => (name, stream.toList.sync(), stream.toList.sync()) }
      runs.filter { case (_, first, second) => first != second }.map(_._1) should be(Nil)
    }
    "take ends a stream made with flatMap at every depth" in {
      val opened = new AtomicInteger(0)
      val stream = Stream.emits(1 to 100).flatMap { i =>
        opened.incrementAndGet()
        Stream.emits(List(i, i))
      }
      stream.take(3).toList.sync() should be(List(1, 1, 2))
      opened.get() should be(2)
    }
    "takeWhile ends a stream made with flatMap at the first value refused" in {
      Stream.emits(List(1, 2, 3)).flatMap(i => Stream.emits(List(i, 10, i)))
        .takeWhile(_ < 5).toList.sync() should be(List(1))
      Stream.emits(List(1, 2, 3)).flatMap(i => Stream.emits(List(i, 10, i)))
        .takeWhileWithFirst((first, next) => next - first < 5).toList.sync() should be(List(1))
    }
    "take gives n values to the workers of parForeach" in {
      val seen = new AtomicInteger(0)
      Stream.emits(1 to 10000).take(1000).parForeach(8)(_ => Task(seen.incrementAndGet()).unit).sync()
      seen.get() should be(1000)
    }
    "flatMap closes each inner stream once, before the next one opens" in {
      val events = ListBuffer.empty[String]
      def inner(i: Int): Stream[Int] = Stream(Task {
        events += s"open $i"
        Pull.fromList(List(i, i)).onClose(Task { events += s"close $i"; () })
      })
      Stream.emits(List(1, 2)).flatMap(inner).toList.sync() should be(List(1, 1, 2, 2))
      events.toList should be(List("open 1", "close 1", "open 2", "close 2"))
    }
    "flatMap closes the inner stream when what reads it stops early or fails" in {
      val opened = new AtomicInteger(0)
      val closed = new AtomicInteger(0)
      def inner(i: Int): Stream[Int] = Stream(Task {
        opened.incrementAndGet()
        Pull.fromList(List(i, i)).onClose(Task { closed.incrementAndGet(); () })
      })
      val nested = Stream.emits(1 to 3).flatMap(i => Stream.emits(1 to 3).flatMap(_ => inner(i)))
      nested.take(1).toList.sync() should be(List(1))
      closed.get() should be(opened.get())
      nested.first.sync() should be(1)
      closed.get() should be(opened.get())
      nested.evalMap(_ => Task.error[Int](new RuntimeException("boom"))).drain.attempt.sync().isFailure should be(true)
      closed.get() should be(opened.get())
      opened.get() should be(3)
    }
    "flatMap keeps an inner stream open while a worker of parForeach reads it" in {
      val opened = new AtomicInteger(0)
      val closed = new AtomicInteger(0)
      val readAfterClose = new AtomicInteger(0)
      def inner(i: Int): Stream[Int] = Stream(Task {
        opened.incrementAndGet()
        val isClosed = new AtomicBoolean(false)
        Pull.fromList(List.fill(20)(i))
          .transform[Int](_.map { step =>
            if (isClosed.get()) readAfterClose.incrementAndGet()
            step
          })
          .onClose(Task { isClosed.set(true); closed.incrementAndGet(); () })
      })
      val seen = new AtomicInteger(0)
      Stream.emits(1 to 500).flatMap(inner).parForeach(8)(_ => Task(seen.incrementAndGet()).unit).sync()
      seen.get() should be(10000)
      opened.get() should be(500)
      closed.get() should be(500)
      readAfterClose.get() should be(0)
    }
  }
}