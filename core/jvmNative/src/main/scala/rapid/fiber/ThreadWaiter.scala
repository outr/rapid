package rapid.fiber

import java.util.concurrent.locks.LockSupport

/** A thread blocked until a [[Completion]] is settled: parked, so a virtual thread gives up its carrier while it
  * waits. Used once: a thread interrupted while it waits leaves it in the list, where settling wakes nobody. */
private[rapid] final class ThreadWaiter extends Waiter {
  private val thread: Thread = Thread.currentThread()
  @volatile private var woken: Boolean = false

  override private[rapid] def wake(from: Completion[?]): Unit = {
    woken = true
    LockSupport.unpark(thread)
  }

  /** Parks until woken; an interrupt raises InterruptedException, as a lock's condition did. */
  def block(): Unit = while (!woken) {
    LockSupport.park(this)
    if (Thread.interrupted()) throw new InterruptedException
  }

  /** Parks until woken or `nanos` pass: whether it was woken. */
  def block(nanos: Long): Boolean = {
    val deadline = System.nanoTime() + nanos
    while (!woken) {
      val left = deadline - System.nanoTime()
      if (left <= 0L) return false
      LockSupport.parkNanos(this, left)
      if (Thread.interrupted()) throw new InterruptedException
    }
    true
  }
}
