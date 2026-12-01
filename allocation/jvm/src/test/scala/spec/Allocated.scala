package spec

import java.lang.management.ManagementFactory

/** Bytes allocated, as the JDK counts them: this thread's, and every thread's (a fiber runs on others). */
object Allocated {
  private val bean = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  def here(): Long = bean.getCurrentThreadAllocatedBytes

  def everywhere(): Long = bean.getTotalThreadAllocatedBytes

  def settle(): Unit = ()

  val platform: String = "jvm"
}
