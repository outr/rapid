package rapid.fiber

import rapid.{Blockable, Fiber, Task}

import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.concurrent.{Await, ExecutionContext, Future, Promise, TimeoutException}
import scala.util.{Failure, Success, Try}

/** A started task on Scala Native, where there are no virtual threads. The task runs on `ec` as a [[SynchronousFiber]],
  * which suspends at a sleep or a completable and is resumed by its callback, so a fiber that waits (on a response, a
  * timer) holds no thread: only `sync` and `await` block, and only the thread that calls them. It used to run the fiber
  * inside a `Future` that waited for the result, holding a thread for as long as the task took. A ForkJoinPool worker
  * waiting on a lock's condition is compensated with a new thread, so every waiting fiber became a thread of its own,
  * and an app with a few thousand tasks in hand had a few thousand threads, each a stack the collector scans. */
class FutureBlockableFiber[Return](task: Task[Return])(implicit ec: ExecutionContext)
  extends Fiber[Return] with Blockable[Return] {

  private val promise = Promise[Return]()
  private val fut: Future[Return] = promise.future

  ec.execute(() =>
    try SynchronousFiber(task).onComplete(r => promise.tryComplete(r))
    catch { case t: Throwable => promise.tryFailure(t) }
  )

  override def sync(): Return = Await.result(fut, Duration.Inf)

  override def await(): Return = sync()

  override def await(duration: FiniteDuration): Option[Return] =
    try Some(Await.result(fut, duration))
    catch { case _: TimeoutException => None }

  override def join: Task[Return] = {
    val c = Task.completable[Return]
    onComplete {
      case Success(v) => c.success(v)
      case Failure(t) => c.failure(t)
    }
    c
  }

  override def onComplete(f: Try[Return] => Unit): Unit = {
    fut.onComplete(f)(ec)
  }
}
