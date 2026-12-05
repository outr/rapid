package rapid

/**
 * The [[FiberLocal]] values a fiber carries: a fiber takes its parent's when it is made (the context of the thread
 * that makes it, which is the parent fiber's while it runs), puts it on whatever thread runs it each time it goes on,
 * and takes it off again when it waits or ends, so the values follow the fiber across `start`, `join`, sleeps,
 * completables and the threads of a parallel stream rather than staying with a thread.
 *
 * While a fiber runs its context is its thread's (a `ThreadLocal`), so code that knows nothing of rapid, a log
 * handler, reads the values of the fiber that called it with [[FiberLocal.get]]. Immutable: a value is changed by
 * putting a new context on the thread, so a fiber that holds one never sees it change under it.
 *
 * A thread or fiber with no values carries null rather than an empty context, so where nothing is set a fiber pays a
 * field and a `ThreadLocal` read, and allocates nothing.
 */
final class FiberContext private (private val values: Map[FiberLocal[?], Any]) {
  def isEmpty: Boolean = values.isEmpty

  private[rapid] def lookup(local: FiberLocal[?]): Option[Any] = values.get(local)

  /** Runs `f` on this thread with this context, putting back the thread's own after. */
  def within[R](f: => R): R = {
    val previous = FiberContext.current
    FiberContext.install(this)
    try f
    finally FiberContext.install(previous)
  }

  /** `runnable`, to run with this context on whatever thread runs it. */
  def wrap(runnable: Runnable): Runnable = if (isEmpty) runnable else new Runnable {
    override def run(): Unit = within(runnable.run())
  }

  override def toString: String = values.map { case (k, v) => s"${k.name}=$v" }.mkString("FiberContext(", ", ", ")")
}

object FiberContext {
  private val threadContext = new ThreadLocal[FiberContext]

  val empty: FiberContext = new FiberContext(Map.empty)

  /** The calling thread's context: the running fiber's, or what [[within]] or [[FiberLocal.within]] put there. */
  def capture(): FiberContext = {
    val c = threadContext.get()
    if (c eq null) empty else c
  }

  /** The calling thread's context, or null if it carries none. */
  private[rapid] def current: FiberContext = threadContext.get()

  /** Makes `context` the calling thread's: null, or an empty one, clears it. */
  private[rapid] def install(context: FiberContext): Unit =
    threadContext.set(if ((context ne null) && context.isEmpty) null else context)

  /** `context` with `local` set to `value`, or, if `value` is None, `local` removed. */
  private[rapid] def updated(context: FiberContext, local: FiberLocal[?], value: Option[Any]): FiberContext = {
    val values = if (context eq null) Map.empty[FiberLocal[?], Any] else context.values
    val next = value match {
      case Some(v) => values.updated(local, v)
      case None => values - local
    }
    if (next.isEmpty) null else new FiberContext(next)
  }
}
