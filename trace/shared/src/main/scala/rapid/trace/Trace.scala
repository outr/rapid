package rapid.trace

import sourcecode.{Enclosing, File, Line}

/**
 * Where a task was made: the definition it was made in, its file and its line, as one String the compiler writes at
 * the call site (`Trace.here`). The String is a constant, so a trace costs nothing to make and nothing to keep: a
 * `map` or `flatMap` carries one as a field, and a fiber records its pending frames by leaving the tasks on its stack.
 * Only a failure reads them, building its stack elements then.
 *
 * It was three sourcecode values and a trace object at every call, about 80 bytes on the JVM and 200 on Scala Native,
 * so a `map` cost several times what its task did. What a task is (an `apply`, a `map`, a `flatMap`) comes from the
 * task itself now, not from the trace.
 */
final class Trace(val site: String) extends AnyVal {
  def isEmpty: Boolean = site eq null

  def nonEmpty: Boolean = site ne null

  /** This site as a stack element, its method `<task>` (or the kind it was made with). */
  def toSTE: Option[StackTraceElement] = toSTE(null)

  /** This site as a stack element whose method is `<kind>`. */
  def toSTE(kind: String): Option[StackTraceElement] = if (isEmpty) None else Some(Trace.element(site, kind))

  override def toString: String = if (isEmpty) "Trace.empty" else site.replace(Trace.Separator, ' ')
}

object Trace {
  /** Whether fibers record the tasks they are in, for a failure's stack trace. Recording costs no allocation. */
  var Enabled: Boolean = true

  /**
   * How many finished-but-pending task frames one fiber remembers, at most.
   *
   * A `flatMap` stays a frame of what its function returns until that task is done, so a failure inside it names the
   * `flatMap` too. A task that loops - `work.flatMap(_ => loop)` - enters the next frame without ever finishing the
   * last, so with no limit every iteration leaves one behind for the life of the fiber: a long-lived loop becomes a
   * heap leak. Measured in a server on 2026-10-26, after seven days up: 220,709,707 of them, 17.6GB of a 24GB heap,
   * growing by 946 a second.
   *
   * Past this many frames the interpreter stops recording new ones, so a trace keeps the innermost frames and loses
   * the outermost. A loop loses nothing, since its frames are all the same frame and collapse into one in the trace
   * either way; a deep finite chain loses whatever is beyond the sixty-fourth frame, which nobody reads.
   */
  var MaxFrames: Int = 64

  val empty: Trace = new Trace(null)

  /** The trace of the call site: a String constant the compiler writes there. */
  implicit inline def here: Trace = ${ TraceMacro.here }

  private[rapid] final val Separator = '\u0000'

  /** A trace from sourcecode's values, for code that has them. */
  def apply(file: File, line: Line, enclosing: Enclosing): Trace = if (Enabled) {
    new Trace(s"${enclosing.value}$Separator${fileName(file.value)}$Separator${line.value}")
  } else {
    empty
  }

  /** A trace from sourcecode's values, `kind` naming it where its task does not. */
  def apply(file: File, line: Line, enclosing: Enclosing, kind: String): Trace = if (Enabled) {
    new Trace(s"${apply(file, line, enclosing).site}$Separator$kind")
  } else {
    empty
  }

  private[rapid] def fileName(path: String): String = {
    val i = math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    if (i >= 0) path.substring(i + 1) else path
  }

  /** `enclosing<0>file<0>line[<0>kind]` as a stack element, its method `<kind>`. */
  private[rapid] def element(site: String, kind: String): StackTraceElement = {
    val a = site.indexOf(Separator)
    val b = site.indexOf(Separator, a + 1)
    val c = site.indexOf(Separator, b + 1)
    val cls = site.substring(0, a)
    val file = site.substring(a + 1, b)
    val line = (if (c < 0) site.substring(b + 1) else site.substring(b + 1, c)).toInt
    val k = if (kind ne null) kind else if (c >= 0) site.substring(c + 1) else "task"
    new StackTraceElement(cls, s"<$k>", file, line)
  }

  private def isInterpreterFrame(ste: StackTraceElement): Boolean = ste.getClassName.startsWith("rapid.fiber.")

  def update(throwable: Throwable, traceList: List[Trace]): Throwable =
    if (Enabled) update(throwable, traceList.flatMap(_.toSTE).toArray) else throwable

  /** Puts the task frames after the frame that threw, and drops the interpreter's own frames. */
  private[rapid] def update(throwable: Throwable, tasks: Array[StackTraceElement]): Throwable = {
    val original = throwable.getStackTrace
    if (original.nonEmpty && tasks.nonEmpty) {
      val first = original(0)
      val rest = original.drop(1).filterNot(isInterpreterFrame)
      val ste = new Array[StackTraceElement](1 + tasks.length + rest.length)
      ste(0) = first
      System.arraycopy(tasks, 0, ste, 1, tasks.length)
      System.arraycopy(rest, 0, ste, 1 + tasks.length, rest.length)
      throwable.setStackTrace(ste)
    }
    throwable
  }
}
