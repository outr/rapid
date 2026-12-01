package rapid.fiber

import rapid.Task

/** A fiber that starts on the thread that makes it, running until its task first waits, and goes on on the platform's
  * executor from there. */
class SynchronousFiber[Return](task: Task[Return]) extends TaskFiber[Return](task, false) {
  run()
}

object SynchronousFiber {
  def apply[Return](task: Task[Return]): SynchronousFiber[Return] = new SynchronousFiber(task)
}
