package io.github.jqssun.airplay.renderer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.random.Random

class VsyncCadenceTest {

    private val ms = 1_000_000L

    /*
     * a movie of `fps` mirrored by an iPhone whose screen runs at `senderHz`: each movie frame is
     * captured (and timestamped) at the first sender vsync after it is due, so a 24 fps film on a
     * 60 Hz phone arrives with the 3:2 pattern (50, 33, 50, 33 ms) baked into its timestamps.
     * target = when the frame should light up on the TV (timestamp + delay), plus jitter
     */
    private fun mirroredTargets(
        seconds: Double, fps: Double = 24.0, senderHz: Double = 60.0, jitterNs: Long = 0L,
        clockRatio: Double = 1.0, startNs: Long = 1_000_000_000L, seed: Int = 1,
    ): List<Long> {
        val rnd = Random(seed)
        val senderVsync = 1e9 / senderHz
        val frames = (seconds * fps).toInt()
        return (0 until frames).map { k ->
            val due = k * 1e9 / fps
            val captured = ceil(due / senderVsync - 1e-9) * senderVsync
            val jitter = if (jitterNs > 0) rnd.nextLong(-jitterNs, jitterNs + 1) else 0L
            startNs + (captured * clockRatio).toLong() + jitter
        }
    }

    private class Display(val periodNs: Long, val phaseNs: Long = 3_141_592L)

    private fun place(c: VsyncCadence, targets: List<Long>, d: Display): List<Long> =
        targets.map { c.place(it, d.periodNs, d.phaseNs) }

    // on-screen duration of each frame, in vsyncs
    private fun holds(placed: List<Long>, d: Display): List<Long> =
        placed.zipWithNext { a, b -> (b - a + d.periodNs / 2) / d.periodNs }

    @Test
    fun filmFromA60HzPhoneOnA50HzPanelHoldsEachFrameTwoOrThreeVsyncs() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val placed = place(c, mirroredTargets(60.0, jitterNs = 2 * ms), d)
        val h = holds(placed, d).drop(48)
        // the bug: raw timestamps put on a 50 Hz grid gave 20 ms and 60 ms frames side by side
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
        // 24 frames over 25 vsync pairs: exactly one 3-vsync frame every 12 frames, evenly spread
        val threes = h.count { it == 3L }
        assertTrue("$threes long frames of ${h.size}", abs(threes - h.size / 12) <= 2)
        val gaps = h.withIndex().filter { it.value == 3L }.map { it.index }.zipWithNext { a, b -> b - a }
        assertTrue("long frames spaced ${gaps.toSet()}", gaps.all { it in 11..13 })
    }

    @Test
    fun filmFromA60HzPhoneOnA60HzPanelKeepsTheThreeTwoPattern() {
        val d = Display(16_666_667L)
        val c = VsyncCadence()
        val h = holds(place(c, mirroredTargets(30.0, jitterNs = 3 * ms), d), d).drop(48)
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
        // strictly alternating, but for at most one phase correction while the period settles
        assertTrue(h.zipWithNext().count { (a, b) -> a == b } <= 1)
    }

    @Test
    fun placedTimesSitOnTheVsyncGridCloseToTheirTarget() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val targets = mirroredTargets(30.0, jitterNs = 2 * ms)
        val placed = place(c, targets, d)
        assertTrue(placed.all { Math.floorMod(it - d.phaseNs, d.periodNs) == 0L })
        assertTrue(placed.zipWithNext().all { (a, b) -> b >= a })
        // lip-sync is kept: on average exactly where the frames should be, and never further off
        // than a vsync plus the sender's own pulldown (half its 60 Hz vsync), which is removed
        val errs = targets.zip(placed).drop(48).map { (t, p) -> p - t }
        val worst = errs.maxOf { abs(it) }
        assertTrue("worst error ${worst / 1e6} ms", worst <= d.periodNs + 8_333_333L)
        // (the pulldown puts the targets ~4 ms after the film's even timeline on average)
        assertTrue("mean error ${errs.average() / 1e6} ms", abs(errs.average()) < 5 * ms)
    }

    @Test
    fun exactRateMatchIsPerfectlyEvenAndDriftIsCorrectedOneVsyncAtATime() {
        // 25 fps content on a 50 Hz panel, sender clock 100 ppm fast: drifts one vsync per ~200 s
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val h = holds(place(c, mirroredTargets(600.0, fps = 25.0, senderHz = 25.0, clockRatio = 1.0001, jitterNs = 1 * ms), d), d)
            .drop(50)
        val odd = h.withIndex().filter { it.value != 2L }
        assertTrue("odd holds $odd", odd.all { it.value == 1L || it.value == 3L })
        // one correction per vsync of drift (~3 in 10 min), never a burst
        assertTrue("${odd.size} corrections", odd.size in 1..6)
        assertTrue(odd.zipWithNext().all { (a, b) -> b.index - a.index > 1000 })
    }

    @Test
    fun sixtyFpsContentOnA50HzPanelShowsEveryVsyncAndSkipsOneInSix() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val h = holds(place(c, mirroredTargets(20.0, fps = 60.0, jitterNs = 1 * ms), d), d).drop(60)
        assertTrue("holds ${h.toSet()}", h.all { it == 0L || it == 1L })
        val shown = h.count { it == 1L }.toDouble() / h.size
        assertTrue("shown share $shown", abs(shown - 50.0 / 60.0) < 0.03)
    }

    @Test
    fun pauseOrStallRestartsAtTheNewTarget() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val first = mirroredTargets(10.0)
        place(c, first, d)
        // three seconds of nothing, then the film resumes with a different phase
        val resumed = mirroredTargets(10.0, startNs = first.last() + 3_007 * ms)
        val placed = place(c, resumed, d)
        assertTrue(abs(placed.first() - resumed.first()) <= d.periodNs / 2)
        val h = holds(placed, d).drop(1)
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
    }

    @Test
    fun delayStepIsFollowedWithinAFewFrames() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val base = mirroredTargets(20.0)
        // lip-sync moves the picture 120 ms later at once (first lock / snap)
        val stepped = base.mapIndexed { i, t -> if (i >= 240) t + 120 * ms else t }
        val placed = place(c, stepped, d)
        val after = stepped.zip(placed).drop(244)
        assertTrue(after.all { (t, p) -> abs(p - t) <= d.periodNs })
    }

    @Test
    fun slowDelaySlewNeverBreaksTheCadence() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        // the pacer slews the delay at most 4 % of a frame interval per frame: here 30 ms over ~2 s
        var shift = 0.0
        val targets = mirroredTargets(30.0, jitterNs = 1 * ms).mapIndexed { i, t ->
            if (i in 240 until 240 + 18) shift += 41.667 * ms * 0.04
            t + shift.toLong()
        }
        val h = holds(place(c, targets, d), d).drop(48)
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
    }

    @Test
    fun noisyTimingStillNeverFlashesOrStalls() {
        // +-5 ms of noise: half the gap between the two grids' beat steps
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val h = holds(place(c, mirroredTargets(120.0, jitterNs = 5 * ms, seed = 9), d), d).drop(48)
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
        val threes = h.count { it == 3L }
        assertTrue("$threes long frames of ${h.size}", abs(threes - h.size / 12) <= 3)
    }

    @Test
    fun filmThenInterfaceThenFilmRelearnsThePace() {
        // touching the phone brings up its controls: 60 fps for a few seconds, then the film again
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val film1 = mirroredTargets(20.0, jitterNs = 1 * ms)
        val ui = mirroredTargets(5.0, fps = 60.0, startNs = film1.last() + 50 * ms, jitterNs = 1 * ms)
        val film2 = mirroredTargets(20.0, startNs = ui.last() + 50 * ms, jitterNs = 1 * ms)
        val p1 = place(c, film1, d)
        val p2 = place(c, ui, d)
        val p3 = place(c, film2, d)
        assertTrue(holds(p1, d).drop(48).all { it == 2L || it == 3L })
        assertTrue(holds(p2, d).drop(20).all { it == 0L || it == 1L })
        val h3 = holds(p3, d).drop(24)
        assertTrue("holds ${h3.toSet()}", h3.all { it == 2L || it == 3L })
        assertTrue(abs(c.contentPeriodNs!! - 41_666_667L) < 1 * ms)
    }

    @Test
    fun extraFramesBetweenFilmFramesDoNotDisturbTheCadence() {
        // the phone also sends a frame whenever something else changes on screen between two
        // film frames (a subtitle appears, the player HUD fades): on its own 60 Hz grid
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val film = mirroredTargets(60.0, jitterNs = 1 * ms)
        val rnd = Random(4)
        val withExtras = ArrayList<Long>()
        val isExtra = ArrayList<Boolean>()
        film.zipWithNext().forEach { (a, b) ->
            withExtras += a; isExtra += false
            // one every ~2 s, one sender vsync after a film frame
            if (rnd.nextInt(48) == 0 && b - a > 40 * ms) { withExtras += a + 16_666_667L; isExtra += true }
        }
        val placed = place(c, withExtras, d)
        val filmPlaced = placed.filterIndexed { i, _ -> !isExtra[i] }
        val h = holds(filmPlaced, d).drop(48)
        assertTrue("film holds ${h.toSet()}", h.all { it == 2L || it == 3L })
        val gaps = h.withIndex().filter { it.value == 3L }.map { it.index }.zipWithNext { a, b -> b - a }
        assertTrue("long frames spaced ${gaps.toSet()}", gaps.all { it in 11..13 })
        // the period is the film's, not dragged faster by the extra frames
        assertTrue(abs(c.contentPeriodNs!! - 41_666_667L) < 300_000L)
        assertTrue(placed.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun aPeriodLearnedFromMixedPacesIsNotKept() {
        // seen on the TV: the controls fade while the film resumes, so the period was learned
        // from 17 ms interface steps mixed with 33 / 50 ms film steps (~30 fps). the film's
        // 33 ms steps fit that grid, its 50 ms ones don't: it must not stay locked there
        val d = Display(20 * ms)
        val c = VsyncCadence()
        val ui1 = mirroredTargets(0.1, fps = 60.0, startNs = 1_000_000_000L)
        val f1 = mirroredTargets(0.3, startNs = ui1.last() + 33 * ms)
        val ui2 = mirroredTargets(0.06, fps = 60.0, startNs = f1.last() + 17 * ms)
        val film = mirroredTargets(30.0, startNs = ui2.last() + 33 * ms, jitterNs = 1 * ms)
        place(c, ui1 + f1 + ui2, d)
        val h = holds(place(c, film, d), d).drop(48)
        assertTrue("holds ${h.toSet()}", h.all { it == 2L || it == 3L })
        assertTrue(abs(c.contentPeriodNs!! - 41_666_667L) < 1 * ms)
    }

    @Test
    fun estimatesTheFilmRateThroughThePulldown() {
        val c = VsyncCadence()
        place(c, mirroredTargets(5.0), Display(20 * ms))
        val p = c.contentPeriodNs ?: error("no content period")
        assertTrue("period ${p / 1e6} ms", abs(p - 41_666_667L) < 1 * ms)
    }

    @Test
    fun resetForgetsTheCadence() {
        val d = Display(20 * ms)
        val c = VsyncCadence()
        place(c, mirroredTargets(5.0), d)
        c.reset()
        assertEquals(null, c.contentPeriodNs)
        // first frame after a reset: the nearest vsync, whatever came before
        val t = 50_000 * ms + 7 * ms
        val nearest = d.phaseNs + Math.floorDiv(t - d.phaseNs + d.periodNs / 2, d.periodNs) * d.periodNs
        assertEquals(nearest, c.place(t, d.periodNs, d.phaseNs))
    }
}
