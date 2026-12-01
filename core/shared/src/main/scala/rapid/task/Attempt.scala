package rapid.task

import rapid.Task
import rapid.trace.Trace

import scala.util.Try

/** `task.attempt`: its result as a `Success`, or its failure as a `Failure`. */
case class Attempt[Return](task: Task[Return], trace: Trace) extends Task[Try[Return]]
