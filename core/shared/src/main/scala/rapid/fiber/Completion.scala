package rapid.fiber

import rapid.Task
import rapid.trace.Trace

import java.util.concurrent.atomic.AtomicReference
import scala.util.{Failure, Success, Try}

/**
 * A result to come, and the task that waits for it: a fiber's (its `join`), or a completable's.
 *
 * Its state is one atomic field, this object itself: null while nothing waits, the first of a list of [[Waiter]]s
 * while some do, and [[Completion.Done]] once it is settled; the result is two plain fields written before `Done` is.
 * Settling takes the list and wakes each, in the order of a stack (the last to wait first), and the first settle wins.
 * It replaces a lock and its condition per fiber, an `Option` and a `Try` of the result, and a closure per callback.
 */
private[rapid] abstract class Completion[+Return] extends AtomicReference[AnyRef] with Task[Return] {
  private var value: Any = null
  private var error: Throwable = null

  override protected def trace: Trace = Trace.empty

  final def isDone: Boolean = get() eq Completion.Done

  /** The value, once done and succeeded. */
  private[rapid] final def resultValue: Any = value

  /** The failure, once done and failed; null if it succeeded. */
  private[rapid] final def resultError: Throwable = error

  /** Settles with `value`, or with `error` if it is not null. False if it was settled already. */
  private[rapid] final def settle(value: Any, error: Throwable): Boolean = {
    while (true) {
      val s = get()
      if ((s eq Completion.Done) || (s eq Completion.Settling)) return false
      if (compareAndSet(s, Completion.Settling)) {
        this.value = value
        this.error = error
        set(Completion.Done)
        var w = s.asInstanceOf[Waiter]
        while (w ne null) {
          val next = w.nextWaiter
          w.nextWaiter = null
          try w.wake(this)
          catch { case _: Throwable => () }
          w = next
        }
        return true
      }
    }
    false
  }

  /** Adds `w` to be woken once this is settled; false, adding nothing, if it already is. */
  private[rapid] final def listen(w: Waiter): Boolean = {
    while (true) {
      val s = get()
      if (s eq Completion.Done) return false
      if (s eq Completion.Settling) {
        rapid.Platform.yieldNow()
      } else {
        w.nextWaiter = s.asInstanceOf[Waiter]
        if (compareAndSet(s, w)) return true
      }
    }
    false
  }

  /** The value, or the failure thrown: only once done. */
  private[rapid] final def outcome: Return = {
    val e = error
    if (e ne null) throw e
    value.asInstanceOf[Return]
  }

  private[rapid] final def toTry: Try[Return] = {
    val e = error
    if (e ne null) Failure(e) else Success(value.asInstanceOf[Return])
  }

  final def resultOption: Option[Try[Return]] = if (isDone) Some(toTry) else None

  def onComplete(f: Try[Return] => Unit): Unit = if (!listen(new CallbackWaiter(f))) f(toTry)

  /** Waits for the result (on Scala.js, which cannot wait, fails unless it is here). */
  override def sync(): Return = {
    Blocking.await(this)
    outcome
  }
}

private[rapid] object Completion {
  private[fiber] object Done
  private[fiber] object Settling
}
