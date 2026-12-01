package rapid

import rapid.fiber._
import rapid.task.{Attempt, Completable, FlatMap, HandleError, Mapped, Pure, Sleep, Start, Suspend, UnitTask}
import rapid.trace.Trace
import sourcecode.{Enclosing, File, Line}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.annotation.targetName
import scala.collection.BuildFrom
import scala.concurrent.TimeoutException
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.reflect.ClassTag
import scala.util.{Failure, Success, Try}

/**
 * Represents a task that can be executed to produce a result of type `Return`.
 *
 * @tparam Return the type of the result produced by this task
 */
trait Task[+Return] {
  protected def trace: Trace

  protected def exec(mode: ExecutionMode): Fiber[Return] = mode match {
    case ExecutionMode.Synchronous => SynchronousFiber(this)
    case ExecutionMode.Asynchronous => Platform.createFiber(this)
  }

  /**
   * Transforms this task to a pure result.
   *
   * @param value the return value of this Task
   * @tparam T the type of the result produced by the task
   * @return a new task
   */
  def pure[T](value: T): Task[T] =
    FlatMap(this, (_: Return) => Pure(value), Trace.empty)

  /**
   * Defers the execution of the given task.
   *
   * @param task the task to defer
   * @tparam T the type of the result produced by the task
   * @return a new task that defers the execution of the given task
   */
  def defer[T](task: => Task[T])(implicit site: Trace): Task[T] = flatMap(_ => task)

  /**
   * Transforms the result of this task to the result of the supplied function ignoring the previous result.
   *
   * @param f the function to execute
   * @tparam T the type of the result produced by the task
   * @return a new task
   */
  def function[T](f: => T)(implicit site: Trace): Task[T] = map(_ => f)

  /**
   * Transforms the result of the task using the given function.
   *
   * @param f the function to transform the result
   * @tparam T the type of the transformed result
   * @return a new task with the transformed result
   */
  def map[T](f: Return => T)(implicit site: Trace): Task[T] = Mapped(this, f, site)

  /**
   * Similar to map, but does not change the value.
   *
   * @param f the function to apply to underlying value
   * @return Task[Return]
   */
  def foreach(f: Return => Unit)(implicit site: Trace): Task[Return] = map { r =>
    f(r)
    r
  }

  /**
   * Flat maps the result of the task using the given function.
   *
   * @param f the function to transform the result into a new task
   * @tparam T the type of the result of the new task
   * @return a new task with the transformed result
   */
  def flatMap[T](f: Return => Task[T])(implicit site: Trace): Task[T] = FlatMap(this, f, site)

  def forge[R >: Return, T](forge: Forge[R, T])(implicit site: Trace): Task[T] =
    flatMap(forge(_))

  /**
   * Works like flatMap, but ignores the previous value.
   *
   * @param task the next task to process
   * @tparam T the type of the result of the new task
   */
  def next[T](task: => Task[T])(implicit site: Trace): Task[T] =
    flatMap(_ => task)

  /**
   * Similar to flatMap, but ignores the return propagating the current return value on.
   *
   * @param f the function to handle the result
   * @return existing signature
   */
  def flatTap(f: Return => Task[_])(implicit site: Trace): Task[Return] = flatMap { r =>
    f(r).map(_ => r)
  }

  /**
   * Combines the two tasks to execute at the same time
   *
   * @param that the second task to execute
   */
  def and[T](that: Task[T]): Task[(Return, T)] =
    this.start.flatMap { f1 =>
      that.start.flatMap { f2 =>
        f1.join.flatMap { r1 =>
          f2.join.map { r2 =>
            (r1, r2)
          }
        }
      }
    }

  /**
   * Makes this Task execute exactly once. Any future calls to this Task will return the result of the first execution.
   */
  def singleton: Task[Return] = {
    val triggered = new AtomicBoolean(false)
    val completable = Task.completable[Return]

    Task.defer {
      val active = triggered.compareAndSet(false, true)
      if (active) {
        this.flatMap { result =>
          Task {
            completable.success(result)
            result
          }
        }.handleError { e =>
          completable.failure(e)
          Task.error(e)
        }
      } else {
        completable
      }
    }
  }

  /**
   * Works like flatTap, but ignores the previous value.
   */
  def effect[T](task: => Task[T])(implicit site: Trace): Task[Return] = flatTap(_ => task)

  /**
   * Creates a new Completable task.
   *
   * @tparam T the type of the result produced by the task
   * @return a new Completable task
   */
  def withCompletable[T]: Task[Completable[T]] = map(_ => Task.completable)

  /**
   * Convenience conditional execution of the Task. If the condition is true, the task will execute the instruction set,
   * but if false, it will immediately return upon execution doing nothing. The return is Some(r) if the condition is
   * met and None if the condition is false.
   */
  def when(condition: => Boolean)
          (implicit site: Trace): Task[Option[Return]] = Task.defer {
    if (condition) {
      this.map(Some.apply)
    } else {
      Task.pure(None)
    }
  }

  /**
   * Convenience conditional execution of the Task. If the condition is true, the task will execute the instruction set,
   * but if false, it will return upon execution returning "default".
   */
  def when[R >: Return](condition: => Boolean, default: => R)
                       (implicit site: Trace): Task[R] = when(condition)
    .map {
      case Some(r) => r
      case None => default
    }

  /**
   * Convenience method to disable a task from executing without removing it entirely.
   *
   * Simply returns Task.unit instead.
   */
  def disabled: Task[Unit] = Task.unit

  /**
   * Chains the task to a Unit result.
   *
   * @return a new task that returns `Unit` after the existing task completes
   */
  def unit(implicit site: Trace): Task[Unit] = map(_ => ())

  /**
   * Effect to get the current time in milliseconds
   */
  def now: Task[Long] = function(System.currentTimeMillis())

  /**
   * Convenience method to get the time elapsed to execute the task along with the return value.
   */
  def elapsed: Task[(Return, Double)] = Task.defer {
    val start = System.currentTimeMillis()
    map { r =>
      val e = (System.currentTimeMillis() - start) / 1000.0
      r -> e
    }
  }

  /**
   * Uses a timer to capture the elapsed time for the execution of the supplied Task. This is useful for multiple
   * concurrent calls to a block to measure hot spots in performance over time.
   *
   * @param timer the timer to use
   * @param task  the task to time
   * @tparam T the return type
   */
  def timed[T](timer: Timer)(task: => Task[T]): Task[T] = Task.defer {
    val start = System.nanoTime()
    task.guarantee(Task {
      val elapsed = System.nanoTime() - start
      timer._elapsed.addAndGet(elapsed)
    })
  }

  /**
   * Chains a sleep to the end of this task.
   *
   * @param duration the duration to sleep
   * @return a new task that sleeps for the given duration after the existing task completes
   */
  def sleep(duration: FiniteDuration)(implicit site: Trace): Task[Return] = effect(Sleep(duration, site))

  /**
   * Convenience functionality wrapping sleep to delay until the timeStamp (in millis).
   *
   * @param timeStamp milliseconds since epoch when this should complete
   */
  def schedule(timeStamp: => Long): Task[Return] = sleep {
    val delay = timeStamp - System.currentTimeMillis()
    delay.millis
  }

  /**
   * Run this task with a time limit. If it doesn't complete within `duration`,
   * the running fiber is cancelled (its carrier thread interrupted — see
   * [[Fiber.cancel]]) and the result fails with a `TimeoutException`. If the
   * task completes first, the timer is cancelled. Built on [[Task.race]], so
   * "cancel the loser" applies to whichever side loses.
   */
  def timeout(duration: FiniteDuration): Task[Return] =
    Task.race(this, Sleep(duration, Trace.empty)).flatMap {
      case Left(value) => Pure(value)
      case Right(_)    => Task.error(new TimeoutException(s"Task timed out after $duration"))
    }

  /**
   * Convenience functionality for repeated execution.
   *
   * @param repeat the Repeat implementation to use
   */
  def repeat[R >: Return](repeat: Repeat[R]): Task[R] = repeat(this)

  /**
   * Sleeps until the condition is met (returns true) or timeout
   *
   * @param condition      the condition that must return true to proceed
   * @param delay          the delay between tests of condition (defaults to 1 second)
   * @param timeout        the timeout before this condition fails (defaults to 24 hours)
   * @param errorOnTimeout whether to throw a TimeoutException on timeout (defaults to true)
   */
  def condition(condition: Task[Boolean],
                delay: FiniteDuration = 1.second,
                timeout: FiniteDuration = 24.hours,
                errorOnTimeout: Boolean = true): Task[Return] = flatTap { _ =>
    val start = System.currentTimeMillis()
    val timeoutTime = start + timeout.toMillis

    def recurse: Task[Unit] = condition.flatMap {
      case true => Task.unit
      case false if System.currentTimeMillis() >= timeoutTime =>
        if (errorOnTimeout) {
          Task.error(new TimeoutException(s"Condition timed out after $timeout"))
        } else {
          Task.unit
        }
      case false => Task.sleep(delay).next(recurse)
    }

    recurse
  }

  /**
   * Attempts to execute the task and returns either the result or an exception.
   *
   * @return either the result of the task or an exception
   */
  def attempt(implicit site: Trace): Task[Try[Return]] = Attempt(this, site)

  /**
   * Creates a new task that raises an error when invoked.
   *
   * @param throwable the exception to raise
   */
  def error[T](throwable: Throwable): Task[T] = next {
    throw throwable
  }

  /**
   * Handles error in task execution.
   *
   * @param f handler
   * @return Task[R]
   */
  def handleError[R >: Return](f: Throwable => Task[R])(implicit site: Trace): Task[R] =
    HandleError(this, f, site)

  /**
   * Guarantees execution even if there's an exception at a higher level
   *
   * @param task the task to guarantee invocation of
   */
  def guarantee(task: => Task[Unit])(implicit site: Trace): Task[Return] =
    attempt.flatMap { primary =>
      task.attempt.map {
        case Success(_) => primary.get
        case Failure(cleanupError) => primary match {
          case Success(_) => throw cleanupError
          case Failure(primaryError) =>
            primaryError.addSuppressed(cleanupError)
            throw primaryError
        }
      }
    }

  /**
   * Synchronously (blocking) executes the task and returns the result.
   *
   * @return the result of the task
   */
  def sync(): Return = TaskFiber.sync(this)

  /**
   * Synonym for sync(). Allows for clean usage with near transparent invocations.
   *
   * @return the result of the task
   */
  final def apply(): Return = sync()

  /**
   * Starts the task and returns a `Fiber` representing the running task.
   */
  final def start: Task[Fiber[Return]] = new Start(this)

  /**
   * Specialized fire-and-forget start that avoids Fiber/latch. Optimized for simple Suspend tasks.
   */
  final def startUnit(): Unit = {
    Platform.runAsync(this)
  }

  /**
   * Fire-and-forget execution: schedule on the async executor without returning a Fiber.
   * Useful in benchmarks or cases where you only need completion side-effects.
   */
  final def runAsync(): Unit = {
    Platform.runAsync(this)
  }

  /**
   * Provides convenience functionality to execute this Task as a scala.concurrent.Future.
   */
  def toFuture(implicit ec: scala.concurrent.ExecutionContext): scala.concurrent.Future[Return] = {
    val p = scala.concurrent.Promise[Return]()
    val fiber = exec(ExecutionMode.Asynchronous)
    fiber.onComplete(r => p.complete(r))
    p.future
  }

  /**
   * Converts a sequence of Task[Return] to a Task that returns a sequence of Return. Generally cleaner usage via the
   * implicit in rapid on seq.tasks.
   */
  def sequence[T, C[_]](tasks: C[Task[T]])
                       (implicit bf: BuildFrom[C[Task[T]], T, C[T]],
                        asIterable: C[Task[T]] => Iterable[Task[T]], site: Trace): Task[C[T]] = flatMap { _ =>
    val taskList = asIterable(tasks).toList
    taskList.foldLeft(Task.pure(bf.newBuilder(tasks))) { (accTask, t) =>
      accTask.flatMap(builder => t.map(v => builder.addOne(v)))
    }.map(_.result())
  }

  /**
   * Converts a sequence of Task[Return] to a Task that returns a sequence of T in parallel. Similar to sequence,
   * but starts a new Task per entry in the sequence. Warning: For large sequences this can be extremely heavy on the
   * CPU. For larger sequences it's recommended to use Stream.par instead.
   */
  def parSequence[T: ClassTag, C[_]](tasks: C[Task[T]])
                                   (implicit bf: BuildFrom[C[Task[T]], T, C[T]],
                                    asIterable: C[Task[T]] => Iterable[Task[T]],
                                    site: Trace): Task[C[T]] = flatMap { _ =>
    val completable = Task.completable[C[T]]
    val taskSeq = asIterable(tasks).toIndexedSeq
    val total = taskSeq.size
    if (total == 0) {
      completable.success(bf.newBuilder(tasks).result())
    } else {
      val results = new Array[T](total)
      val doneCount = new java.util.concurrent.atomic.AtomicInteger(0)
      val completed = new java.util.concurrent.atomic.AtomicBoolean(false)

      var index = 0
      val n = total
      while (index < n) {
        val idx = index
        taskSeq(idx)
          .map { r =>
            results(idx) = r
            if (doneCount.incrementAndGet() == total && completed.compareAndSet(false, true)) {
              completable.success(bf.newBuilder(tasks).addAll(results).result())
            }
          }
          .handleError { t =>
            if (completed.compareAndSet(false, true)) completable.failure(t)
            Task.unit
          }
          .startUnit()
        index += 1
      }
    }
    completable
  }

  /**
   * Parallel sequence with bounded concurrency. Schedules at most `parallelism` tasks at a time,
   * starting a new task as each finishes until all tasks are complete.
   */
  def parSequenceBounded[T: ClassTag, C[_]](tasks: C[Task[T]], parallelism: Int)
                                          (implicit bf: BuildFrom[C[Task[T]], T, C[T]],
                                           asIterable: C[Task[T]] => Iterable[Task[T]],
                                           site: Trace): Task[C[T]] = flatMap { _ =>
    val par = math.max(1, parallelism)
    val completable = Task.completable[C[T]]
    val taskSeq = asIterable(tasks).toIndexedSeq
    val total = taskSeq.size
    if (total == 0) {
      completable.success(bf.newBuilder(tasks).result())
    } else {
      val results = new Array[T](total)
      val doneCount = new java.util.concurrent.atomic.AtomicInteger(0)
      val completed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val index = new java.util.concurrent.atomic.AtomicInteger(0)

      def runWorker(): Unit = {
        val i = index.getAndIncrement()
        if (i >= total) {
          ()
        } else {
          taskSeq(i)
            .map { r =>
              results(i) = r
            }
            .handleError { t =>
              if (completed.compareAndSet(false, true)) completable.failure(t)
              Task.unit
            }
            .map { _ =>
              val doneNow = doneCount.incrementAndGet()
              if (doneNow == total && completed.compareAndSet(false, true)) {
                completable.success(bf.newBuilder(tasks).addAll(results).result())
              } else {
                runWorker()
              }
            }
            .startUnit()
        }
      }

      val workers = math.min(par, total)
      var w = 0
      while (w < workers) { runWorker(); w += 1 }
    }
    completable
  }

  // Code compiled against rapid 2.9 and before passes sourcecode's File, Line and Enclosing where a Trace is passed
  // now. Each method below is one of those under its old JVM signature (`@targetName`), so that code still links, and
  // hidden from source, where `Trace.here` writes the trace. Its trace is made from the three, as before.
  @targetName("defer") private[rapid] def deferSourcecode[T](task: => Task[T])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = defer(task)(Trace(file, line, enclosing))
  @targetName("function") private[rapid] def functionSourcecode[T](f: => T)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = function(f)(Trace(file, line, enclosing))
  @targetName("map") private[rapid] def mapSourcecode[T](f: Return => T)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = map(f)(Trace(file, line, enclosing))
  @targetName("foreach") private[rapid] def foreachSourcecode(f: Return => Unit)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Return] = foreach(f)(Trace(file, line, enclosing))
  @targetName("flatMap") private[rapid] def flatMapSourcecode[T](f: Return => Task[T])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = flatMap(f)(Trace(file, line, enclosing))
  @targetName("forge") private[rapid] def forgeSourcecode[R >: Return, T](forge: Forge[R, T])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = this.forge(forge)(Trace(file, line, enclosing))
  @targetName("next") private[rapid] def nextSourcecode[T](task: => Task[T])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = next(task)(Trace(file, line, enclosing))
  @targetName("flatTap") private[rapid] def flatTapSourcecode(f: Return => Task[?])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Return] = flatTap(f)(Trace(file, line, enclosing))
  @targetName("effect") private[rapid] def effectSourcecode[T](task: => Task[T])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Return] = effect(task)(Trace(file, line, enclosing))
  @targetName("when") private[rapid] def whenSourcecode(condition: => Boolean)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Option[Return]] =
    when(condition)(Trace(file, line, enclosing))
  @targetName("when") private[rapid] def whenSourcecode[R >: Return](condition: => Boolean, default: => R)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[R] = when(condition, default)(Trace(file, line, enclosing))
  @targetName("unit") private[rapid] def unitSourcecode
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Unit] = unit(Trace(file, line, enclosing))
  @targetName("sleep") private[rapid] def sleepSourcecode(duration: FiniteDuration)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Return] = sleep(duration)(Trace(file, line, enclosing))
  @targetName("attempt") private[rapid] def attemptSourcecode
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Try[Return]] = attempt(Trace(file, line, enclosing))
  @targetName("handleError") private[rapid] def handleErrorSourcecode[R >: Return](f: Throwable => Task[R])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[R] = handleError(f)(Trace(file, line, enclosing))
  @targetName("guarantee") private[rapid] def guaranteeSourcecode(task: => Task[Unit])
    (implicit file: File, line: Line, enclosing: Enclosing): Task[Return] = guarantee(task)(Trace(file, line, enclosing))
  @targetName("sequence") private[rapid] def sequenceSourcecode[T, C[_]](tasks: C[Task[T]])
    (implicit bf: BuildFrom[C[Task[T]], T, C[T]], asIterable: C[Task[T]] => Iterable[Task[T]],
     file: File, line: Line, enclosing: Enclosing): Task[C[T]] = sequence(tasks)(bf, asIterable, Trace(file, line, enclosing))
  @targetName("parSequence") private[rapid] def parSequenceSourcecode[T: ClassTag, C[_]](tasks: C[Task[T]])
    (implicit bf: BuildFrom[C[Task[T]], T, C[T]], asIterable: C[Task[T]] => Iterable[Task[T]],
     file: File, line: Line, enclosing: Enclosing): Task[C[T]] =
    parSequence(tasks)(using implicitly[ClassTag[T]], bf, asIterable, Trace(file, line, enclosing))
  @targetName("parSequenceBounded") private[rapid] def parSequenceBoundedSourcecode[T: ClassTag, C[_]](tasks: C[Task[T]], parallelism: Int)
    (implicit bf: BuildFrom[C[Task[T]], T, C[T]], asIterable: C[Task[T]] => Iterable[Task[T]],
     file: File, line: Line, enclosing: Enclosing): Task[C[T]] =
    parSequenceBounded(tasks, parallelism)(using implicitly[ClassTag[T]], bf, asIterable, Trace(file, line, enclosing))
}

object Task extends UnitTask {
  /**
   * If enabled, uses virtual threads. If disabled, uses classic thread-pools.
   *
   * Defaults to true
   */
  var Virtual: Boolean = true

  override def pure[T](value: T): Task[T] = Pure(value)

  def apply[T](f: => T)(implicit site: Trace): Task[T] =
    Suspend(() => f, site)

  /** No-trace constructor to avoid sourcecode implicits in hot paths */
  def suspend[T](f: () => T): Task[T] = Suspend(f, Trace.empty)

  def completable[T](implicit site: Trace): Completable[T] =
    Completable[T](site)

  /**
   * Run two tasks concurrently and return the result of whichever SETTLES
   * first — `Left` if `a` won, `Right` if `b` won. The loser's fiber is
   * cancelled ([[Fiber.cancel]] interrupts its carrier thread). "Settles" means
   * completes OR fails: if the first to finish fails, the race fails with that
   * error (and still cancels the other side). Each task runs on its own fiber,
   * so a blocking task doesn't starve the other.
   */
  def race[A, B](a: Task[A], b: Task[B]): Task[Either[A, B]] =
    a.start.flatMap { fa =>
      b.start.flatMap { fb =>
        val out = completable[Either[A, B]]
        // `out` is first-wins (Completable.complete ignores later calls), so the
        // first fiber to settle determines the result; the other is cancelled.
        fa.onComplete {
          case Success(v) => out.complete(Success(Left(v)));  fb.cancel.startUnit()
          case Failure(t) => out.complete(Failure(t));        fb.cancel.startUnit()
        }
        fb.onComplete {
          case Success(v) => out.complete(Success(Right(v))); fa.cancel.startUnit()
          case Failure(t) => out.complete(Failure(t));        fa.cancel.startUnit()
        }
        out
      }
    }

  /** Runs a task here, as `sync` does, a stream's steps among them: kept small, so a loop calling it has it inlined. */
  private[rapid] def quickEval[T](task: Task[T]): T = task match {
    case s: Suspend[T @unchecked] => s.f()
    case p: Pure[T @unchecked] => p.r
    case _ => TaskFiber.sync(task)
  }

  // Task.apply and Task.completable under their 2.9 JVM signatures (see the methods at the end of Task).
  @targetName("apply") private[rapid] def applySourcecode[T](f: => T)
    (implicit file: File, line: Line, enclosing: Enclosing): Task[T] = apply(f)(Trace(file, line, enclosing))
  @targetName("completable") private[rapid] def completableSourcecode[T]
    (implicit file: File, line: Line, enclosing: Enclosing): Completable[T] = completable[T](Trace(file, line, enclosing))
}
