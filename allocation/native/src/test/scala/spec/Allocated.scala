package spec

/** Bytes allocated, as Scala Native's no-collector heap counts them: every byte allocated, by every thread. */
object Allocated {
  def here(): Long = scala.scalanative.runtime.GC.getUsedHeapSize().toLong

  def everywhere(): Long = here()

  def settle(): Unit = ()

  val platform: String = "native"
}
