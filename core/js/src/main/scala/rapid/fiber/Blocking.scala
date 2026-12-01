package rapid.fiber

/** Scala.js has one thread, which cannot wait: a result is either here or not. */
private[rapid] object Blocking {
  final val canBlock = false

  def await(c: Completion[?]): Unit = if (!c.isDone) {
    throw new UnsupportedOperationException(
      "Cannot synchronously await an incomplete fiber on Scala.js. Use .toFuture or .runAsync instead."
    )
  }

  def await(c: Completion[?], nanos: Long): Boolean = {
    await(c)
    true
  }

  def sleep(millis: Long): Unit = throw new UnsupportedOperationException("Cannot block on Scala.js.")
}
