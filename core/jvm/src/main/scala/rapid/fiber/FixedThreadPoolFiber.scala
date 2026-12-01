package rapid.fiber

import rapid.Task

import java.util.concurrent.{LinkedBlockingQueue, ScheduledFuture, ScheduledThreadPoolExecutor, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import scala.compiletime.uninitialized

/** A fiber on rapid's thread pool, as every fiber runs where the runtime has no virtual threads (Android, a JVM before
  * 21): it holds a thread only while it runs, and waits (on a sleep, a completable, another fiber) holding none. */
class FixedThreadPoolFiber[Return](task: Task[Return]) extends TaskFiber[Return](task, false) {
  // The pool thread currently running this fiber, or null when the fiber is suspended (released to the pool) or
  // complete. `cancel` interrupts it.
  @volatile private var runningThread: Thread = uninitialized
  // The timer of a `Sleep` this fiber is waiting out, or null. `cancel` cancels it, as an interrupt ends a thread's
  // sleep.
  @volatile private var sleeping: ScheduledFuture[?] = uninitialized
  // Whether `cancel` was asked for: a fiber not yet sleeping when it came (not started, or between steps) raises the
  // interrupt when it reaches its sleep, rather than waiting the sleep out.
  @volatile private var cancelRequested: Boolean = false
  // An interrupt raised where the fiber slept, set by `cancel` and thrown when the fiber next runs.
  @volatile private var pendingInterrupt: Throwable = uninitialized

  /** Interrupt the pool thread currently running this fiber, so an in-flight blocking op aborts; a fiber waiting out a
    * sleep has its timer cancelled and fails there with an `InterruptedException`, as a sleeping thread would. A fiber
    * not yet sleeping fails at its next sleep. Best-effort: a fiber suspended onto an external callback has no carrier
    * thread to interrupt, and its result is simply discarded by whoever cancelled it. Returns false if already
    * complete. */
  override def cancel: Task[Boolean] = Task {
    if (isDone) false
    else {
      // Set before the timer is read, as the fiber sets its timer before reading this: one of the two sees the other.
      cancelRequested = true
      val t = runningThread
      if (t ne null) t.interrupt()
      // Waiting out a sleep, or just set to: the timer is cancelled and the fiber woken with the interrupt a sleeping
      // thread gets, so the timer no longer holds the fiber, or what waits on it, until it would have fired.
      val s = sleeping
      if ((s ne null) && s.cancel(false)) {
        sleeping = null
        pendingInterrupt = new InterruptedException("sleep cancelled")
        dispatch()
      }
      true
    }
  }

  override protected def dispatch(): Unit = FixedThreadPoolFiber.executor.execute(this)

  override protected def sleepAsync(millis: Long): Unit = {
    if (cancelRequested) throw new InterruptedException("sleep cancelled")
    val timer = FixedThreadPoolFiber.scheduler.schedule(new Runnable {
      override def run(): Unit = {
        sleeping = null
        dispatch()
      }
    }, millis, TimeUnit.MILLISECONDS)
    sleeping = timer
    // A cancel that came while the timer was being set found no timer to cancel.
    if (cancelRequested && timer.cancel(false)) {
      sleeping = null
      throw new InterruptedException("sleep cancelled")
    }
  }

  override protected def interruption(): Throwable = {
    val i = pendingInterrupt
    if (i ne null) pendingInterrupt = null
    i
  }

  override def run(): Unit = {
    runningThread = Thread.currentThread()
    try super.run()
    finally {
      // The fiber has either suspended (released to the pool) or completed; this thread no longer carries it, so a
      // later `cancel` must not interrupt it while it serves another fiber.
      runningThread = null
    }
  }

  dispatch()
}

object FixedThreadPoolFiber {
  private lazy val threadFactory = new ThreadFactory {
    override def newThread(r: Runnable): Thread = {
      val thread = new Thread(r, "rapid-v2-worker")
      thread.setDaemon(true)
      thread
    }
  }

  private[fiber] lazy val executor: ThreadPoolExecutor = new ThreadPoolExecutor(
    Math.max(Runtime.getRuntime.availableProcessors() * 2, 8),
    Math.max(Runtime.getRuntime.availableProcessors() * 2, 8),
    60L,
    TimeUnit.SECONDS,
    new LinkedBlockingQueue[Runnable](32768),
    threadFactory,
    new ThreadPoolExecutor.CallerRunsPolicy()
  )

  // A cancelled timer leaves the queue at once, rather than holding what it would have run until its time.
  private lazy val scheduler: ScheduledThreadPoolExecutor = {
    val s = new ScheduledThreadPoolExecutor(
      Math.max(Runtime.getRuntime.availableProcessors(), 4),
      new ThreadFactory {
        override def newThread(r: Runnable): Thread = {
          val t = new Thread(r, "rapid-v2-scheduler")
          t.setDaemon(true)
          t
        }
      }
    )
    s.setRemoveOnCancelPolicy(true)
    s
  }

  /** Public entry to schedule a runnable onto the fiber executor. */
  def execute(runnable: Runnable): Unit = executor.execute(runnable)

  /** ExecutionContext view of the fiber executor for use by Platform. */
  lazy val executionContext: scala.concurrent.ExecutionContext =
    scala.concurrent.ExecutionContext.fromExecutor(executor)
}
