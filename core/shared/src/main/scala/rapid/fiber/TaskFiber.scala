package rapid.fiber

import rapid.task.{Attempt, Completable, FlatMap, HandleError, Mapped, Pure, Sleep, Start, Suspend, Taskable, UnitTask}
import rapid.trace.Trace
import rapid.{Fiber, FiberContext, Platform, Task}

import scala.util.{Failure, Success}

/**
 * Runs a task: rapid's one interpreter, for `sync` and for every kind of fiber.
 *
 * It keeps what is left to do as a stack of the tasks themselves (a `map`, `flatMap`, `handleError` or `attempt`
 * waiting for its input), so a step allocates nothing: a `map` applies its function to the value in hand, and a
 * `flatMap` goes on to the task its function returns. A task whose input is already a value (`Task(x).map(f)`) runs
 * without touching the stack, and the stack itself is made only once a task needs one.
 *
 * Where a task waits, on a completable, another fiber or a sleep, a fiber that `blocking` blocks its thread (`sync`
 * on the JVM and Scala Native, a virtual thread's fiber); any other adds itself to what it waits for and returns,
 * holding no thread, and goes on, on its executor (`dispatch`), once woken. The fiber is its own result
 * ([[Completion]]), its own `join`, its own waiter and its own Runnable, so starting one is this object and its stack.
 *
 * Traces cost nothing to record: the tasks on the stack carry their own, and a `flatMap` whose function has run stays
 * on the stack as a frame (under [[TaskFiber.Frame]]) until the task it returned is done, up to [[Trace.MaxFrames]].
 * A failure reads them to put the tasks it was in on its stack trace.
 */
private[rapid] class TaskFiber[Return](task: Task[Return], blocking: Boolean)
  extends Completion[Return] with Fiber[Return] with Waiter with Runnable {
  private var pending: Task[Any] = task.asInstanceOf[Task[Any]]
  private var stack: Array[AnyRef] = null
  private var sp: Int = 0
  private var frames: Int = 0
  private var lastTrace: Trace = Trace.empty
  private var lastKind: String = null
  // What this fiber waited on, to read its result once woken; null after a sleep.
  private var resumeFrom: Completion[?] = null
  // Its FiberLocal values, taken from the thread that made it (its parent's), put on the thread that runs it each time
  // it goes on, and kept here while it waits; null while it has none.
  private var context: FiberContext = FiberContext.current

  override def join: Task[Return] = this

  /** Goes on, on another thread: the executor's. */
  protected def dispatch(): Unit = Platform.executionContext.execute(this)

  /** Waits out a sleep holding no thread, then goes on. */
  protected def sleepAsync(millis: Long): Unit = Platform.scheduleDelay(millis)(() => dispatch())

  /** An interrupt to raise where the fiber goes on (a cancelled sleep's), or null. */
  protected def interruption(): Throwable = null

  override private[rapid] def wake(from: Completion[?]): Unit = {
    resumeFrom = from
    dispatch()
  }

  /** Whether it runs, start to end, on a new thread of its own (a virtual thread's fiber), which carries no context
    * until the fiber puts its own there and needs none put back. */
  protected def ownsThread: Boolean = false

  override def run(): Unit = {
    val c = context
    if (ownsThread) {
      if (c ne null) FiberContext.install(c)
      resume()
    } else {
      val previous = FiberContext.current
      if (previous ne c) FiberContext.install(c)
      try resume()
      finally if (FiberContext.current ne previous) FiberContext.install(previous)
    }
  }

  /** Keeps the thread's context, which the fiber's task may have changed, as it stops to wait: before what it waits for
    * can wake it, on another thread. */
  private def suspending(): Unit = context = FiberContext.current

  /** Goes on, in the context the thread has: called as it is by `sync`, the fiber is the caller's own work, and what it
    * does to the context is the caller's. */
  private def resume(): Unit = {
    val t = pending
    if (t ne null) {
      pending = null
      loop(t, null, null)
    } else {
      val interrupt = interruption()
      val from = resumeFrom
      resumeFrom = null
      if (interrupt ne null) loop(null, null, interrupt)
      else if (from eq null) loop(null, (), null)
      else {
        val e = from.resultError
        if (e ne null) loop(null, null, e) else loop(null, from.resultValue, null)
      }
    }
  }

  private def push(x: AnyRef): Unit = {
    var s = stack
    if (s eq null) {
      s = new Array[AnyRef](8)
      stack = s
    } else if (sp == s.length) {
      s = java.util.Arrays.copyOf(s, sp * 2)
      stack = s
    }
    s(sp) = x
    sp += 1
  }

  private def pop(): AnyRef = {
    sp -= 1
    val x = stack(sp)
    stack(sp) = null
    x
  }

  /** Keeps `fm` as a frame of the task its function returns, while there is room. */
  private def frame(fm: FlatMap[?, ?]): Unit = if (frames < Trace.MaxFrames) {
    push(fm)
    push(TaskFiber.Frame)
    frames += 1
  }

  private def finish(value: Any, error: Throwable): Unit = {
    stack = null
    settle(value, error)
  }

  private def loop(start: Task[Any], startValue: Any, startError: Throwable): Unit = {
    val tracing = Trace.Enabled
    var cur: Task[Any] = start
    var v: Any = startValue
    var err: Throwable = startError
    while (true) {
      try {
        if (err ne null) {
          val e = if (tracing) traced(err) else err
          err = null
          var handled = false
          while (!handled && sp > 0) {
            pop() match {
              case h: HandleError[?] =>
                try {
                  cur = h.handler(e).asInstanceOf[Task[Any]]
                  handled = true
                } catch {
                  case _: MatchError => // the handler was partial, and not for this: look further out
                  case handlerError: Throwable =>
                    cur = Task.error(handlerError)
                    handled = true
                }
              case _: Attempt[?] =>
                v = Failure(e)
                handled = true
              case TaskFiber.Frame =>
                pop()
                frames -= 1
              case _ =>
            }
          }
          if (!handled) {
            finish(null, e)
            return
          }
        } else if (cur ne null) {
          cur match {
            case p: Pure[?] =>
              v = p.r
              cur = null
            case s: Suspend[?] =>
              if (tracing) { lastTrace = s.trace; lastKind = TaskFiber.Apply }
              v = s.f()
              cur = null
            case m: Mapped[?, ?] =>
              val f = m.f.asInstanceOf[Any => Any]
              m.input match {
                case p: Pure[?] =>
                  if (tracing) { lastTrace = m.trace; lastKind = TaskFiber.Map }
                  v = f(p.r)
                  cur = null
                case s: Suspend[?] =>
                  if (tracing) { lastTrace = s.trace; lastKind = TaskFiber.Apply }
                  val x = s.f()
                  if (tracing) { lastTrace = m.trace; lastKind = TaskFiber.Map }
                  v = f(x)
                  cur = null
                case input =>
                  push(m)
                  cur = input.asInstanceOf[Task[Any]]
              }
            case fm: FlatMap[?, ?] =>
              val f = fm.f.asInstanceOf[Any => Task[Any]]
              fm.input match {
                case p: Pure[?] =>
                  if (tracing) { lastTrace = fm.trace; lastKind = TaskFiber.FlatMap; frame(fm) }
                  cur = f(p.r)
                case s: Suspend[?] =>
                  if (tracing) { lastTrace = s.trace; lastKind = TaskFiber.Apply }
                  val x = s.f()
                  if (tracing) { lastTrace = fm.trace; lastKind = TaskFiber.FlatMap; frame(fm) }
                  cur = f(x)
                case _: UnitTask =>
                  if (tracing) { lastTrace = fm.trace; lastKind = TaskFiber.FlatMap; frame(fm) }
                  cur = f(())
                case input =>
                  if (tracing) { lastTrace = fm.trace; lastKind = TaskFiber.FlatMap }
                  push(fm)
                  cur = input.asInstanceOf[Task[Any]]
              }
            case h: HandleError[?] =>
              if (tracing) { lastTrace = h.trace; lastKind = TaskFiber.HandleError }
              push(h)
              cur = h.task.asInstanceOf[Task[Any]]
            case a: Attempt[?] =>
              if (tracing) { lastTrace = a.trace; lastKind = TaskFiber.Attempt }
              push(a)
              cur = a.task.asInstanceOf[Task[Any]]
            case _: UnitTask =>
              v = ()
              cur = null
            case c: Completable[?] =>
              if (tracing) { lastTrace = c.trace; lastKind = TaskFiber.Completable }
              cur = null
              val p = c.promised
              if (!p.isDone) {
                if (blocking) Blocking.await(p)
                else {
                  suspending()
                  if (p.listen(this)) return
                }
              }
              v = p.outcome
            case c: Completion[?] =>
              cur = null
              if (!c.isDone) {
                if (blocking) Blocking.await(c)
                else {
                  suspending()
                  if (c.listen(this)) return
                }
              }
              v = c.outcome
            case s: Sleep =>
              if (tracing) { lastTrace = s.trace; lastKind = TaskFiber.Sleep }
              cur = null
              v = ()
              val millis = s.duration.toMillis
              if (blocking) Blocking.sleep(millis)
              else {
                suspending()
                sleepAsync(millis)
                return
              }
            case t: Taskable[?] =>
              cur = t.toTask.asInstanceOf[Task[Any]]
            case s: Start[?] =>
              v = s.fork()
              cur = null
            case other =>
              throw new MatchError(other)
          }
        } else if (sp == 0) {
          finish(v, null)
          return
        } else {
          pop() match {
            case TaskFiber.Frame =>
              pop()
              frames -= 1
            case m: Mapped[?, ?] =>
              if (tracing) { lastTrace = m.trace; lastKind = TaskFiber.Map }
              v = m.f.asInstanceOf[Any => Any](v)
            case fm: FlatMap[?, ?] =>
              if (tracing) { lastTrace = fm.trace; lastKind = TaskFiber.FlatMap; frame(fm) }
              cur = fm.f.asInstanceOf[Any => Task[Any]](v)
            case _: Attempt[?] =>
              v = Success(v)
            case _ => // a handler, passed over by a value
          }
        }
      } catch {
        case t: Throwable =>
          err = t
          cur = null
      }
    }
  }

  /** `t` with the tasks it failed in on its stack trace: the last task run, then each on the stack, inner first. */
  private def traced(t: Throwable): Throwable = if (!Trace.Enabled) t else {
    val seen = new java.util.LinkedHashSet[StackTraceElement]
    def add(tr: Trace, kind: String): Unit = if (tr.nonEmpty) seen.add(Trace.element(tr.site, kind))
    add(lastTrace, lastKind)
    var i = sp - 1
    while (i >= 0) {
      stack(i) match {
        case m: Mapped[?, ?] => add(m.trace, TaskFiber.Map)
        case fm: FlatMap[?, ?] => add(fm.trace, TaskFiber.FlatMap)
        case h: HandleError[?] => add(h.trace, TaskFiber.HandleError)
        case a: Attempt[?] => add(a.trace, TaskFiber.Attempt)
        case _ =>
      }
      i -= 1
    }
    Trace.update(t, seen.toArray(new Array[StackTraceElement](seen.size)))
  }

  /** Whether it has finished. */
  def isComplete: Boolean = isDone

  private[rapid] def resultOpt: Option[scala.util.Try[Return]] = resultOption

  private[rapid] def awaitBlocking(): Return = sync()
}

private[rapid] object TaskFiber {
  /** Marks the task under it as a frame: its function has run, and the task it returned has not finished. */
  private[fiber] object Frame

  private final val Apply = "apply"
  private final val Map = "map"
  private final val FlatMap = "flatMap"
  private final val HandleError = "handleError"
  private final val Attempt = "attempt"
  private final val Sleep = "sleep"
  private final val Completable = "completable"

  /** Runs `task` on this thread and returns its result. Where it waits, the JVM and Scala Native block; Scala.js
    * cannot, and fails as it always has, the task going on without it. */
  def sync[Return](task: Task[Return]): Return = (task match {
    case p: Pure[?] => p.r
    case _: UnitTask => ()
    case s: Start[?] => s.fork()
    case s: Suspend[?] => suspended(s, null)
    case m: Mapped[?, ?] if immediate(m.input) => mapped(m, null)
    case fm: FlatMap[?, ?] if immediate(fm.input) =>
      // what the interpreter does for a flatMap of a value, without it: the task its function returns runs here too if
      // it is as simple, or on a fiber that starts with the flatMap as its frame
      val x = value(fm.input, null)
      val next = try fm.f.asInstanceOf[Any => Task[Any]](x) catch { case t: Throwable => throw traced(t, fm.trace, FlatMap, null) }
      next match {
        case p: Pure[?] => p.r
        case _: UnitTask => ()
        case s: Suspend[?] => suspended(s, fm)
        case m: Mapped[?, ?] if immediate(m.input) => mapped(m, fm)
        case other =>
          val fiber = new TaskFiber[Any](other, Blocking.canBlock)
          if (Trace.Enabled) fiber.frame(fm)
          fiber.resume()
          fiber.sync()
      }
    case _ =>
      val fiber = new TaskFiber[Return](task, Blocking.canBlock)
      fiber.resume()
      fiber.sync()
  }).asInstanceOf[Return]

  /** A task whose value is had by calling, at most, one function: no fiber is needed to run it. */
  private def immediate(t: Task[?]): Boolean = t.isInstanceOf[Pure[?]] || t.isInstanceOf[Suspend[?]] || t.isInstanceOf[UnitTask]

  private def value(t: Task[?], outer: FlatMap[?, ?]): Any = t match {
    case p: Pure[?] => p.r
    case s: Suspend[?] => suspended(s, outer)
    case _ => ()
  }

  private def suspended(s: Suspend[?], outer: FlatMap[?, ?]): Any =
    try s.f() catch { case t: Throwable => throw traced(t, s.trace, Apply, outer) }

  private def mapped(m: Mapped[?, ?], outer: FlatMap[?, ?]): Any = {
    val x = value(m.input, outer)
    try m.f.asInstanceOf[Any => Any](x) catch { case t: Throwable => throw traced(t, m.trace, Map, outer) }
  }

  /** `t` with the trace a fiber would give it: the task that failed, and the flatMap it ran in, if any. */
  private def traced(t: Throwable, trace: Trace, kind: String, outer: FlatMap[?, ?]): Throwable = if (!Trace.Enabled) t else {
    val inner = if (trace.nonEmpty) List(Trace.element(trace.site, kind)) else Nil
    val frame = if ((outer ne null) && outer.trace.nonEmpty) List(Trace.element(outer.trace.site, FlatMap)) else Nil
    val all = (inner ++ frame).distinct
    if (all.isEmpty) t else Trace.update(t, all.toArray)
  }

  /** A fiber that starts on its executor. */
  def dispatched[Return](task: Task[Return]): TaskFiber[Return] = {
    val fiber = new TaskFiber[Return](task, false)
    fiber.dispatch()
    fiber
  }
}
