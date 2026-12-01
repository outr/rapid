package rapid.fiber

/** Waiting by blocking the calling thread, which the JVM and Scala Native can do. */
private[rapid] object Blocking {
  final val canBlock = true

  /** Blocks until `c` is settled. */
  def await(c: Completion[?]): Unit = if (!c.isDone) {
    val w = new ThreadWaiter
    if (c.listen(w)) w.block()
  }

  /** Blocks until `c` is settled or `nanos` pass: whether it was settled. */
  def await(c: Completion[?], nanos: Long): Boolean = c.isDone || {
    val w = new ThreadWaiter
    !c.listen(w) || w.block(nanos)
  }

  def sleep(millis: Long): Unit = if (millis > 0L) Thread.sleep(millis)
}
