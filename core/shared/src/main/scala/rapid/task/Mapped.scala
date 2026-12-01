package rapid.task

import rapid.Task
import rapid.trace.Trace

/** `input.map(f)`: one task, where it was a `flatMap` to a new task holding a new function each time it ran. */
case class Mapped[Input, +Return](input: Task[Input], f: Input => Return, trace: Trace) extends Task[Return]
