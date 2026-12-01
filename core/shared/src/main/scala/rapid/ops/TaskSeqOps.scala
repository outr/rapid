package rapid.ops

import rapid.Task
import rapid.trace.Trace
import sourcecode.{Enclosing, File, Line}

import scala.annotation.targetName
import scala.collection.BuildFrom
import scala.reflect.ClassTag

final case class TaskSeqOps[Return, C[_]](seq: C[Task[Return]]) extends AnyVal {
  def tasks(implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]],
                     asIterable: C[Task[Return]] => Iterable[Task[Return]],
                     site: Trace): Task[C[Return]] =
    Task.sequence(seq)

  def tasksPar(implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]],
                        asIterable: C[Task[Return]] => Iterable[Task[Return]],
                        ct: ClassTag[Return],
                        site: Trace): Task[C[Return]] =
    Task.parSequence(seq)

  def tasksParBounded(parallelism: Int)
                     (implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]],
                      asIterable: C[Task[Return]] => Iterable[Task[Return]],
                      ct: ClassTag[Return],
                      site: Trace): Task[C[Return]] =
    Task.parSequenceBounded(seq, parallelism)

}

object TaskSeqOps {
  // The three under the JVM signatures they had in 2.9, for code compiled against them (see the end of Task): a value
  // class's methods are called as these.
  @targetName("tasks$extension") private[rapid] def tasksSourcecode[Return, C[_]](seq: C[Task[Return]])
    (implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]], asIterable: C[Task[Return]] => Iterable[Task[Return]],
     file: File, line: Line, enclosing: Enclosing): Task[C[Return]] =
    TaskSeqOps(seq).tasks(bf, asIterable, Trace(file, line, enclosing))

  @targetName("tasksPar$extension") private[rapid] def tasksParSourcecode[Return, C[_]](seq: C[Task[Return]])
    (implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]], asIterable: C[Task[Return]] => Iterable[Task[Return]],
     ct: ClassTag[Return], file: File, line: Line, enclosing: Enclosing): Task[C[Return]] =
    TaskSeqOps(seq).tasksPar(bf, asIterable, ct, Trace(file, line, enclosing))

  @targetName("tasksParBounded$extension") private[rapid] def tasksParBoundedSourcecode[Return, C[_]](seq: C[Task[Return]],
    parallelism: Int)(implicit bf: BuildFrom[C[Task[Return]], Return, C[Return]],
    asIterable: C[Task[Return]] => Iterable[Task[Return]], ct: ClassTag[Return], file: File, line: Line,
    enclosing: Enclosing): Task[C[Return]] =
    TaskSeqOps(seq).tasksParBounded(parallelism)(bf, asIterable, ct, Trace(file, line, enclosing))
}
