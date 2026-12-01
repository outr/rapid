package spec

/** What each operation may allocate, in bytes, on Scala Native: about half again what 2.10.0 allocates, and well under
  * 2.9.13 (measured 2026-11-30, a release build with no collector; 2.9.13 → 2.10.0 beside each). */
object Budgets {
  val apply: Long = 96 // 216 → 64
  val map: Long = 72 // 240 → 48
  val flatMap: Long = 72 // 200 → 48
  val syncApply: Long = 96 // 1,232 → 64
  val mapRun: Long = 128 // 360 → 84
  val flatMapRun: Long = 176 // 272 → 116
  val completable: Long = 300 // 1,528 → 200
  val startSync: Long = 1400 // 4,019 → 918 (Scala Native's park and ForkJoinPool are most of it)
  val startJoin: Long = 1800 // 5,272 → 1,226
}
