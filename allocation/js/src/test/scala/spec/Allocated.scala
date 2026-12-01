package spec

import scala.scalajs.js

/** Bytes allocated, as V8's young generation grows between collections: gc() first, then the young generation's
  * used size, which a measurement's allocations fill and nothing else empties (Node runs these with 256 MB of it, and
  * with collection on one thread, so no sweeping elsewhere changes a count while it is taken). */
object Allocated {
  private val v8 = js.Dynamic.global.require("v8")

  private def youngUsed(): Long = {
    val spaces = v8.getHeapSpaceStatistics().asInstanceOf[js.Array[js.Dynamic]]
    spaces.find(_.space_name.asInstanceOf[String] == "new_space").map(_.space_used_size.asInstanceOf[Double].toLong).getOrElse(0L)
  }

  def here(): Long = youngUsed()

  def everywhere(): Long = youngUsed()

  def settle(): Unit = js.Dynamic.global.gc()

  val platform: String = "js"
}
