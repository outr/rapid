package rapid

import java.util.concurrent.{ForkJoinPool, ForkJoinWorkerThread}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe.*

/** Threads on Scala Native with names the system knows them by. Scala Native gives a thread's name to Java alone: every
  * thread a program starts shows in `top -H` and /proc as the program's own name, so a thread that leaks cannot be told
  * from the rest. [[name]] names the calling thread for the system as well (Linux: the first 15 bytes; elsewhere it
  * does nothing), and [[pool]] is a ForkJoinPool whose workers are named `<prefix>-<n>`, which rapid runs its fibers on
  * (`rapid-<n>`). */
object NativeThreads {
  /** The calling thread named `name`, for Java and, on Linux, for the system. */
  def name(name: String): Unit = {
    Thread.currentThread().setName(name)
    if (LinktimeInfo.isLinux) Zone.acquire { implicit z =>
      Names.pthread_setname_np(Names.pthread_self(), toCString(name.take(15)))
    }
  }

  /** A ForkJoinPool, FIFO for tasks that are never joined (as Scala's global context is), of daemon workers named
    * `<prefix>-<n>`. */
  def pool(prefix: String, parallelism: Int = Runtime.getRuntime.availableProcessors()): ExecutionContext = {
    val count = new AtomicInteger(0)
    val factory = new ForkJoinPool.ForkJoinWorkerThreadFactory {
      override def newThread(pool: ForkJoinPool): ForkJoinWorkerThread = {
        val worker = new ForkJoinWorkerThread(pool) {
          override def onStart(): Unit = {
            super.onStart()
            NativeThreads.name(getName)
          }
        }
        worker.setName(prefix + "-" + count.incrementAndGet().toString)
        worker.setDaemon(true)
        worker
      }
    }
    ExecutionContext.fromExecutorService(new ForkJoinPool(math.max(1, parallelism), factory, null, true))
  }

  @extern private object Names {
    def pthread_self(): CUnsignedLong = extern
    def pthread_setname_np(thread: CUnsignedLong, name: CString): CInt = extern
  }
}
