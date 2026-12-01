package rapid.task

import rapid.{Fiber, Platform, Task}
import rapid.trace.Trace

/** `task.start`: a new fiber running `task`. */
private[rapid] final class Start[Return](val task: Task[Return]) extends Task[Fiber[Return]] {
  override protected def trace: Trace = Trace.empty

  private[rapid] def fork(): Fiber[Return] = Platform.createFiber(task)
}
