package rapid.fiber

/** What waits on a [[Completion]]: a fiber, a blocked thread or a callback. Waiters are kept as a list through their
  * own `nextWaiter`, so waiting allocates nothing more than the waiter, and a fiber waiting is no allocation at all. */
private[rapid] trait Waiter {
  private[rapid] var nextWaiter: Waiter = null

  /** `from` has its result. */
  private[rapid] def wake(from: Completion[?]): Unit
}
