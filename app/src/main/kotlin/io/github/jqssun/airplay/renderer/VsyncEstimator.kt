package io.github.jqssun.airplay.renderer

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * the display's real vsync grid (period and one vsync time) from vsync callback timestamps.
 * pure kotlin (unit tested), single thread.
 *
 * measured, not read from Display.getRefreshRate(): some TVs advertise a 60 Hz mode while the
 * panel scans out at 50 Hz. callbacks may be missed (a sample spans several vsyncs) and a late
 * one can carry a timestamp re-aligned to the advertised rate (Choreographer's jitter fix): such
 * off-grid samples are ignored. a run of them means the mode really changed: learned afresh
 */
class VsyncEstimator {

    var periodNs: Long? = null; private set
    // latest vsync on the grid, mono ns
    var vsyncNs = NONE; private set

    private var periodExact = 0.0
    private var lastNs = NONE
    private val learn = LongArray(LEARN_SAMPLES)
    private var learnCount = 0
    private var misfits = 0

    fun reset() {
        periodNs = null
        vsyncNs = NONE
        periodExact = 0.0
        lastNs = NONE
        learnCount = 0
        misfits = 0
    }

    fun onVsync(timestampNs: Long) {
        val prev = lastNs
        lastNs = timestampNs
        if (prev == NONE) return
        val d = timestampNs - prev
        if (d <= 0) return
        val p = periodNs
        if (p == null) {
            // smallest steady step is one vsync: median of single-vsync-looking samples
            if (d in MIN_PERIOD_NS..MAX_PERIOD_NS) learn[learnCount++] = d
            if (learnCount == LEARN_SAMPLES) {
                Arrays.sort(learn)
                periodExact = learn[LEARN_SAMPLES / 2].toDouble()
                periodNs = periodExact.roundToLong()
                vsyncNs = timestampNs
                learnCount = 0
            }
            return
        }
        val base = if (vsyncNs != NONE) vsyncNs else prev
        val since = timestampNs - base
        val k = (since / periodExact).roundToLong()
        if (!_fits(since, k)) {
            if (++misfits >= MISFITS_TO_RELEARN) {
                reset()
                lastNs = timestampNs
            }
            return
        }
        // on the grid, but the step from the previous callback also has to be, or the grid
        // only lines up now and then (60 Hz grid vs a 50 Hz panel: every 100 ms)
        if (_fits(d, (d / periodExact).roundToLong())) misfits = 0
        // a sample over k vsyncs: k times the weight of one, period error shrinks with k
        if (k <= MAX_SPAN_VSYNCS) periodExact += (since.toDouble() / k - periodExact) * SMOOTHING
        periodNs = periodExact.roundToLong()
        vsyncNs = timestampNs
    }

    private fun _fits(spanNs: Long, k: Long) = k >= 1 && abs(spanNs - k * periodExact) <= periodExact * FIT_TOLERANCE

    companion object {
        const val NONE = Long.MIN_VALUE
        private const val MS = 1_000_000L
        private const val MIN_PERIOD_NS = 4 * MS    // 240 Hz
        private const val MAX_PERIOD_NS = 45 * MS   // 22 Hz
        private const val LEARN_SAMPLES = 15
        private const val FIT_TOLERANCE = 0.15
        private const val MISFITS_TO_RELEARN = 10
        private const val MAX_SPAN_VSYNCS = 8
        private const val SMOOTHING = 1.0 / 32
    }
}
