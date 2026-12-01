package rapid.fiber

import rapid.{Blockable, Task}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration

/** A started task on Scala Native, where there are no virtual threads: it runs on `ec`, and where it waits (on a
  * response, a timer) it holds no thread, going on on `ec` once woken. Only `sync` and `await` block, and only the
  * thread that calls them. (2.9.12 ran it inside a Future that waited for its result, and a ForkJoinPool compensates a
  * waiting worker with a new thread, so every waiting fiber was a thread of its own.) */
class FutureBlockableFiber[Return](task: Task[Return])(implicit ec: ExecutionContext)
  extends TaskFiber[Return](task, false) with Blockable[Return] {

  override protected def dispatch(): Unit = ec.execute(this)

  dispatch()

  override def await(): Return = sync()

  override def await(duration: FiniteDuration): Option[Return] =
    if (Blocking.await(this, duration.toNanos)) Some(outcome) else None
}
