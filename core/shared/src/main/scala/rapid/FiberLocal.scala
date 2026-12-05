package rapid

import rapid.trace.Trace

/**
 * A value that belongs to a fiber rather than a thread: set with [[let]] for the length of a task, it is seen by that
 * task wherever it runs, by every fiber it starts (`start`, `startUnit`, `par`, a parallel stream's workers), and by
 * plain code those call on their threads, such as a log handler, through [[get]]. A fiber sees the value it was made
 * with; one set later in its parent does not reach it.
 *
 * {{{
 * val runId = FiberLocal[String]("runId")
 * runId.let("run-1") {
 *   Task.sleep(1.second).map(_ => runId.get)   // Some("run-1"), on whichever thread woke it
 * }
 * }}}
 *
 * The values are kept in a [[FiberContext]] per fiber. Each `FiberLocal` is its own key, compared by identity.
 */
final class FiberLocal[T] private (val name: String) {
  /** The value for the calling fiber, or the calling thread outside of one. */
  def get: Option[T] = {
    val c = FiberContext.current
    if (c eq null) None else c.lookup(this).asInstanceOf[Option[T]]
  }

  def getOrElse[U >: T](default: => U): U = get match {
    case Some(v) => v
    case None => default
  }

  def isSet: Boolean = get.nonEmpty

  /** The value, read when the task runs. */
  def value(implicit site: Trace): Task[Option[T]] = Task(get)

  /** `task` run with this set to `value`, then set back to what it was, whether `task` succeeds or fails. */
  def let[R](value: T)(task: => Task[R])(implicit site: Trace): Task[R] = Task {
    val previous = get
    FiberContext.install(FiberContext.updated(FiberContext.current, this, Some(value)))
    previous
  }.flatMap { previous =>
    task.guarantee(Task(FiberContext.install(FiberContext.updated(FiberContext.current, this, previous))))
  }

  /** `f` run on this thread with this set to `value`, then set back: for code outside of a task, whose fibers made
    * inside `f` take the value. */
  def within[R](value: T)(f: => R): R = {
    val previous = get
    FiberContext.install(FiberContext.updated(FiberContext.current, this, Some(value)))
    try f
    finally FiberContext.install(FiberContext.updated(FiberContext.current, this, previous))
  }

  override def toString: String = s"FiberLocal($name)"
}

object FiberLocal {
  def apply[T](name: String): FiberLocal[T] = new FiberLocal[T](name)
}
