package rapid.task

import rapid.Task
import rapid.fiber.Promised
import rapid.trace.Trace

import scala.util.{Failure, Success, Try}

/** A task that waits for its result to be given: `success`, `failure` or `complete`, the first of which wins. A fiber
  * waiting on it holds no thread. Its state is one atomic field (`Promised`), with no lock. */
case class Completable[+Return](trace: Trace) extends Task[Return] {
  private[rapid] val promised: Promised[Return] = new Promised[Return]

  def result: Option[Try[Return]] = promised.resultOption

  def onComplete(cb: Try[Return] => Unit): Unit = promised.onComplete(cb)

  def success[A >: Return](value: A): Unit = promised.settle(value, null)

  def failure(t: Throwable): Unit = promised.settle(null, t)

  def complete[A >: Return](result: Try[A]): Unit = result match {
    case Success(value) => promised.settle(value, null)
    case Failure(t) => promised.settle(null, t)
  }
}
