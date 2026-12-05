package app.pupu.watch.client

import kotlin.math.max
import kotlin.math.min

/**
 * §43 (разрез 7): turns measured work — capture encode on the owner, frame decode on the
 * viewer — into the 0..9 [streamLoad] level the §42 ladder and the §43 active cap run on.
 *
 * Work is summed over a one-second WINDOW (nine decodes of 10 ms each are fine as singles
 * and ruinous together — per-frame timing would never notice), and the level moves with
 * hysteresis: two bad windows raise it, three good ones lower it, so a single hiccup never
 * starts a degradation and a single smooth second never cancels a needed one.
 *
 * `nowMs` is injectable — the window arithmetic is a decision, and decisions get tests.
 */
class LoadMeter(
    /** Work per window that still counts as comfortable. */
    private val budgetPerWindowMs: Long = WORK_BUDGET_MS,
    private val windowMs: Long = 1_000L,
    /** Good windows required to drop one level (hysteresis on the way down). */
    private val goodWindowsToDecay: Int = 3,
    /** Bad windows required to raise one level. */
    private val badWindowsToRise: Int = 2,
) {
    private var windowStartMs: Long = Long.MIN_VALUE
    private var windowWorkMs: Long = 0
    private var goodWindows = 0
    private var badWindows = 0

    @Volatile
    var level: Int = 0
        private set

    /** Records [workMs] of work at [nowMs] and returns the current level. */
    fun record(workMs: Long, nowMs: Long = System.currentTimeMillis()): Int {
        if (windowStartMs == Long.MIN_VALUE) windowStartMs = nowMs
        if (nowMs - windowStartMs >= windowMs) {
            evaluateWindow()
            windowStartMs = nowMs
            windowWorkMs = 0
        }
        windowWorkMs += workMs.coerceAtLeast(0L)
        return level
    }

    private fun evaluateWindow() {
        if (windowWorkMs > budgetPerWindowMs) {
            badWindows++
            goodWindows = 0
            if (badWindows >= badWindowsToRise) {
                level = min(MAX_LEVEL, level + 1)
                badWindows = 0
            }
        } else {
            goodWindows++
            badWindows = 0
            if (goodWindows >= goodWindowsToDecay) {
                level = max(0, level - 1)
                goodWindows = 0
            }
        }
    }

    companion object {
        /** §43: over ~30% of a second spent on video frames — the device is struggling. */
        const val WORK_BUDGET_MS = 300L
        const val MAX_LEVEL = 9
    }
}
