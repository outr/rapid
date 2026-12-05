package rapid.fiber

import rapid.Task

/** A fiber on a virtual thread of its own: where its task waits, the thread blocks, which unmounts it from its carrier,
  * so a waiting fiber holds no platform thread. */
class VirtualThreadFiber[Return](task: Task[Return]) extends TaskFiber[Return](task, true) {
  override protected def ownsThread: Boolean = true

  private val thread: Thread = Thread.ofVirtual().start(this)

  /** Interrupt the virtual thread carrying this fiber: whether it is running the work (interrupting an in-flight
    * blocking op) or waiting (a sleep, a completable, another fiber), it raises an InterruptedException where it is,
    * so cancel ends the fiber promptly. No-op if already complete. */
  override def cancel: Task[Boolean] = Task {
    if (!isDone) {
      thread.interrupt()
      true
    } else false
  }
}
