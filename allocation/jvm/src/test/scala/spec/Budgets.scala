package spec

/** What each operation may allocate, in bytes, on the JVM: about half again what 2.10.0 allocates, and well under
  * 2.9.13 (measured 2026-11-30, -Xint; 2.9.13 → 2.10.0 beside each). */
object Budgets {
  val apply: Long = 32 // 88 → 16
  val map: Long = 40 // 112 → 24
  val flatMap: Long = 40 // 96 → 24
  val syncApply: Long = 48 // 488 → 16
  val mapRun: Long = 64 // 160 → 42
  val flatMapRun: Long = 80 // 128 → 58
  val completable: Long = 144 // 584 → 96
  val startSync: Long = 900 // 1,551 → 591 (a virtual thread is most of it)
  val startJoin: Long = 1100 // 2,007 → 717
}
