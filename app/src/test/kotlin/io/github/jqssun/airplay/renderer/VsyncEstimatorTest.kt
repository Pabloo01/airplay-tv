package io.github.jqssun.airplay.renderer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class VsyncEstimatorTest {

    private val ms = 1_000_000L

    // vsync timestamps of a panel at periodNs, some callbacks missed, a little timestamp noise
    private fun feed(e: VsyncEstimator, periodNs: Double, n: Int, startNs: Long = 5_000 * ms,
                     missEvery: Int = 0, noiseNs: Long = 0, seed: Int = 1): Long {
        val rnd = Random(seed)
        var last = startNs
        for (i in 0 until n) {
            if (missEvery > 0 && i % missEvery == missEvery - 1) continue
            last = startNs + (i * periodNs).toLong()
            e.onVsync(last + if (noiseNs > 0) rnd.nextLong(-noiseNs, noiseNs + 1) else 0L)
        }
        return last
    }

    @Test
    fun measuresTheRealRefreshRateNotTheAdvertisedOne() {
        // the TV advertises 60 Hz but its panel runs at 50 Hz
        val e = VsyncEstimator()
        assertNull(e.periodNs)
        feed(e, 20e6, 200, noiseNs = 200_000L)
        val p = e.periodNs ?: error("no period")
        assertTrue("period $p", abs(p - 20 * ms) < 50_000L)
    }

    @Test
    fun missedCallbacksDoNotChangeThePeriod() {
        val e = VsyncEstimator()
        feed(e, 16_666_667.0, 600, missEvery = 3)
        assertTrue(abs(e.periodNs!! - 16_666_667L) < 20_000L)
    }

    @Test
    fun anchorStaysOnTheGridDespiteALateCallbackTimestamp() {
        val e = VsyncEstimator()
        val last = feed(e, 20e6, 100)
        // a late callback whose timestamp was re-aligned to the advertised 60 Hz: off grid
        e.onVsync(last + 27 * ms)
        assertEquals(last, e.vsyncNs)
        assertTrue(abs(e.periodNs!! - 20 * ms) < 10_000L)
        // the next good one is used again
        e.onVsync(last + 60 * ms)
        assertEquals(last + 60 * ms, e.vsyncNs)
    }

    @Test
    fun followsAModeChange() {
        val e = VsyncEstimator()
        val last = feed(e, 16_666_667.0, 200)
        feed(e, 20e6, 200, startNs = last + 20 * ms)
        assertTrue("period ${e.periodNs}", abs(e.periodNs!! - 20 * ms) < 50_000L)
    }
}
