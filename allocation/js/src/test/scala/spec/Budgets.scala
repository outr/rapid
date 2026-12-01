package spec

/** What each operation may allocate, in bytes, on Scala.js: about half again what 2.10.0 allocates, and well under
  * 2.9.13 (measured 2026-11-30, Node 26 without its optimizing compilers; 2.9.13 → 2.10.0 beside each). */
object Budgets {
  val apply: Long = 192 // 281 → 129
  val map: Long = 80 // 353 → 49
  val flatMap: Long = 80 // 201 → 49
  val syncApply: Long = 192 // 930 → 129
  val mapRun: Long = 168 // 696 → 112
  val flatMapRun: Long = 192 // 393 → 128
  val completable: Long = 320 // 955 → 210
  val startSync: Long = 240 // 1,469 → 156
  val startJoin: Long = 840 // 2,342 → 560
}
