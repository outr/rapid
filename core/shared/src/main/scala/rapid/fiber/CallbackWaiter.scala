package rapid.fiber

import scala.util.Try

/** A callback given to `onComplete`. */
private[rapid] final class CallbackWaiter[Return](f: Try[Return] => Unit) extends Waiter {
  override private[rapid] def wake(from: Completion[?]): Unit = f(from.toTry.asInstanceOf[Try[Return]])
}
