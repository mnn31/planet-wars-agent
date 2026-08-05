package ours.sparring.sebba14

/*
 * Local sparring-partner port of Sebba14's `az/core/TimeBudget.kt` (see Heuristics.kt in this
 * package for source URL / licensing / port-notes header). Copied verbatim.
 */
class TimeBudget(private val totalMs: Long) {
    private val startNs = System.nanoTime()
    fun elapsedMs(): Double = (System.nanoTime() - startNs) / 1e6
    fun remainingMs(): Double = totalMs - elapsedMs()
    /** True once we are within [marginMs] of the deadline (stop launching new work). */
    fun expired(marginMs: Double = 0.0): Boolean = remainingMs() <= marginMs
}
