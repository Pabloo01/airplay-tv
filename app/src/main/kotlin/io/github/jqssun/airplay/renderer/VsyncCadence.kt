package io.github.jqssun.airplay.renderer

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/*
 * which vsync of the TV each mirrored frame is shown on. pure kotlin (unit tested), not thread
 * safe: VideoRenderer calls it under its queue lock, in decode order. times are mono ns.
 *
 * the sender timestamps a frame when its own screen showed it, so a 24 fps film mirrored from a
 * 60 Hz iPhone arrives already pulled down to 50, 33, 50, 33 ms. showing each frame whenever it
 * happens to be ready re-quantizes that onto the TV's vsync grid a second time; on a 50 Hz panel
 * the two grids beat and, depending on their drifting phase, frames are held 20 ms and 60 ms side
 * by side (judder). here:
 *
 *  - the content's own frame period is measured (the mean interval cancels the pulldown) and
 *    each frame's target is pulled onto that even timeline (content clock);
 *  - holds (vsyncs per frame) are dealt like a Bresenham line of slope period / vsync: 24 fps on
 *    50 Hz is held 2, 2, ... 2, 3 with the 3 every 12th frame, 24 fps on 60 Hz 3, 2, 3, 2, 25 fps
 *    on 50 Hz always 2: the steadiest cadence the panel can show, independent of timing noise;
 *  - drift between the cadence and the content clock (clock rate offsets, a slewing lip-sync
 *    delay) is corrected once it passes half a vsync plus hysteresis, by giving one frame the
 *    other of its two possible holds: never a 1-vsync flash or a 4-vsync stall for a 2-or-3 film;
 *  - a frame off the content grid (the phone also sends one whenever something else changes
 *    between two film frames: a subtitle appears, the player's controls fade) is shown at the
 *    vsync nearest its own target but leaves the cadence and the period alone;
 *  - only when the target moved more than a vsync away (pause, stall) or the content changed
 *    pace (film <-> 60 fps interface) does the cadence restart at the vsync nearest the target.
 */
class VsyncCadence {

    enum class Kind { RESTART, CADENCE, OFF_GRID }

    // the content's frame period, null until enough frames
    var contentPeriodNs: Long? = null; private set
    // how the last frame was placed, and totals of restarts after the target moved away,
    // half-vsync corrections and off-grid frames (diagnostics)
    var lastKind = Kind.RESTART; private set
    var resyncs = 0; private set
    var corrections = 0; private set
    var offGridFrames = 0; private set

    private val intervals = LongArray(WINDOW)
    private var intervalCount = 0
    private var intervalNext = 0
    private var intervalSum = 0L
    // consecutive off-grid frames, and which of the last RECENT placed frames were off grid
    private var offGrid = 0
    private var offGridMask = 0
    // the last RECENT raw steps between frames, newest at recentNext - 1
    private val recent = LongArray(RECENT)
    private var recentCount = 0
    private var recentNext = 0

    private var lastTargetNs = NONE
    // the last on-grid frame: its target, its place on the content clock, its vsync
    private var gridTargetNs = NONE
    private var contentNs = NONE
    private var cadenceNs = NONE
    // latest vsync handed out (on-grid or not): nothing is placed before it
    private var lastPlacedNs = NONE
    // the cadence's ideal line at the last on-grid frame (ns, unquantized)
    private var lineNs = 0.0

    fun reset() {
        contentPeriodNs = null
        lastKind = Kind.RESTART
        resyncs = 0
        corrections = 0
        offGridFrames = 0
        _clearIntervals()
        recentCount = 0
        recentNext = 0
        lastTargetNs = NONE
        _restartRun()
        lastPlacedNs = NONE
    }

    /*
     * frame due to light up at targetNs: returns the vsync it is shown on, on the grid of the
     * given period through vsyncNs; never earlier than the previous frame's vsync (two frames on
     * one vsync: the later one is shown)
     */
    fun place(targetNs: Long, vsyncPeriodNs: Long, vsyncNs: Long): Long {
        val v = vsyncPeriodNs
        fun snap(x: Long) = vsyncNs + Math.floorDiv(x - vsyncNs + v / 2, v) * v
        fun hand(placed: Long, kind: Kind): Long {
            val p = if (lastPlacedNs != NONE && placed < lastPlacedNs) lastPlacedNs else placed
            lastPlacedNs = p
            lastKind = kind
            return p
        }

        val step = if (lastTargetNs == NONE) NONE else targetNs - lastTargetNs
        lastTargetNs = targetNs
        if (step == NONE || step <= 0L || step >= GAP_NS) {
            // first frame, pause, stall or timestamps going back: nothing to carry over
            return hand(_restart(targetNs, snap(targetNs)), Kind.RESTART)
        }
        _addRecent(step)

        val period = contentPeriodNs
        if (period == null || contentNs == NONE) {
            // still learning the pace: every step counts, shown where it falls
            _addInterval(step, 1L)
            return hand(_restart(targetNs, snap(targetNs)), Kind.RESTART)
        }
        if (_paceChanged(period)) {
            // e.g. a film after the 60 fps interface: its 33 / 50 ms steps fit "60 fps with
            // skipped frames" too, only their average gives the change away. the average still
            // mixes both paces: learn the new one from the frames that follow
            _clearIntervals()
            return hand(_restart(targetNs, snap(targetNs)), Kind.RESTART)
        }

        // content frames since the last on-grid one, and how far off that grid this one is
        val frames = ((targetNs - contentNs).toDouble() / period).roundToLong()
        val err = targetNs - (contentNs + frames * period)
        val off = frames < 1 || abs(err) > maxOf(period / 3, MIN_OFF_GRID_NS)
        offGridMask = ((offGridMask shl 1) or (if (off) 1 else 0)) and ((1 shl RECENT) - 1)
        if (off) {
            if (++offGrid >= OUTLIERS_TO_RELEARN) {
                // not a stray frame: the content changed pace (film -> 60 fps interface)
                _relearn(offGrid)
                return hand(_restart(targetNs, snap(targetNs)), Kind.RESTART)
            }
            if (Integer.bitCount(offGridMask) >= OUTLIERS_TO_RELEARN) {
                // stray frames are rare: this many means the period itself is wrong (learned
                // while the pace was changing, ~30 fps from interface + film steps: the film's
                // 33 ms steps fit it, its 50 ms ones don't). learn it from the frames that follow
                _clearIntervals()
                return hand(_restart(targetNs, snap(targetNs)), Kind.RESTART)
            }
            offGridFrames++
            return hand(snap(targetNs), Kind.OFF_GRID)
        }
        offGrid = 0
        _addInterval(targetNs - gridTargetNs, frames)
        gridTargetNs = targetNs
        val predicted = contentNs + frames * period
        contentNs = predicted + (err * SMOOTHING).toLong()
        val content = contentNs

        // the ideal, unquantized line advances span vsyncs per frame and each frame is shown on
        // the vsync nearest it (Bresenham), held floor or ceil of span vsyncs. it follows the
        // content clock (the measured period's last digits, the lip-sync delay drifting with
        // the audio pipeline): continuously for an irregular ratio, whose long holds wander
        // through the cadence anyway; for an exact one (25 fps on 50 Hz: always 2) only a whole
        // vsync at a time, past hysteresis, so it never hovers on a rounding boundary
        val raw = frames * period.toDouble() / v
        val span = _exactSpan(raw)
        lineNs += span * v
        var drift = content - lineNs
        if (span == raw) {
            lineNs += drift * LINE_TRACKING
            drift = content - lineNs
        }
        if (drift > v / 2 + HYSTERESIS_NS) {
            lineNs += v
            corrections++
        } else if (drift < -(v / 2 + HYSTERESIS_NS)) {
            lineNs -= v
            corrections++
        }
        val hold = Math.round((lineNs - cadenceNs) / v)
            .coerceIn(floor(span).toLong(), ceil(span).toLong())
            .coerceAtLeast(0L)
        var placed = snap(cadenceNs + hold * v)
        var kind = Kind.CADENCE
        if (abs(placed - content) > v) {
            // the target moved away (lip-sync step): start over where it is now
            placed = snap(content)
            lineNs = content.toDouble()
            resyncs++
            kind = Kind.RESTART
        }
        cadenceNs = placed
        return hand(placed, kind)
    }

    // vsyncs per content frame. a ratio close to a simple fraction (25 fps on 50 Hz: 2, 24 fps on
    // 60 Hz: 5/2, 30 fps on 50 Hz: 5/3) is taken as exact, so the cadence repeats perfectly
    // instead of slipping with the measured period's last digits; the real clocks' difference
    // is left to the phase correction
    private fun _exactSpan(span: Double): Double {
        for (den in 1..MAX_SPAN_DENOMINATOR) {
            val exact = (span * den).roundToLong().toDouble() / den
            if (abs(span - exact) < SPAN_TOLERANCE) return exact
        }
        return span
    }

    // a new run starts with this frame, shown at `placed`
    private fun _restart(targetNs: Long, placed: Long): Long {
        _restartRun()
        gridTargetNs = targetNs
        contentNs = targetNs
        cadenceNs = placed
        lineNs = targetNs.toDouble()
        return placed
    }

    private fun _restartRun() {
        gridTargetNs = NONE
        contentNs = NONE
        cadenceNs = NONE
        lineNs = 0.0
        offGrid = 0
        offGridMask = 0
    }

    // a step that covered `frames` content frames
    private fun _addInterval(stepNs: Long, frames: Long) {
        val ns = stepNs / frames
        if (intervalCount == WINDOW) intervalSum -= intervals[intervalNext] else intervalCount++
        intervals[intervalNext] = ns
        intervalSum += ns
        intervalNext = (intervalNext + 1) % WINDOW
        if (intervalCount >= MIN_INTERVALS) contentPeriodNs = intervalSum / intervalCount
    }

    private fun _addRecent(stepNs: Long) {
        recent[recentNext] = stepNs
        recentNext = (recentNext + 1) % RECENT
        if (recentCount < RECENT) recentCount++
    }

    // the average of the last PACE_STEPS steps (whole pulldown cycles) is far off the learned
    // period: the content slowed down. an off-grid frame splits one step in two, moving a
    // 24 fps average by ~25 %: below PACE_CHANGE
    private fun _paceChanged(period: Long): Boolean {
        if (recentCount < PACE_STEPS) return false
        var sum = 0L
        for (i in 1..PACE_STEPS) sum += recent[Math.floorMod(recentNext - i, RECENT)]
        return abs(sum / PACE_STEPS - period) > period * PACE_CHANGE
    }

    // forget the period and learn it from the newest n raw steps
    private fun _relearn(n: Int) {
        _clearIntervals()
        val k = minOf(n, recentCount)
        for (i in k downTo 1) _addInterval(recent[Math.floorMod(recentNext - i, RECENT)], 1L)
        if (contentPeriodNs == null && intervalCount > 0) contentPeriodNs = intervalSum / intervalCount
    }

    private fun _clearIntervals() {
        intervalCount = 0
        intervalNext = 0
        intervalSum = 0L
        contentPeriodNs = null
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        private const val MS = 1_000_000L
        // ~5 s of film: averages the pulldown and timing noise down to a few us of period error,
        // so a non-dividing cadence needs a phase correction only every few minutes
        private const val WINDOW = 120
        private const val MIN_INTERVALS = 4
        // off-grid frames (consecutive, or among the last RECENT) that mean the content changed
        // pace or the period is wrong
        private const val OUTLIERS_TO_RELEARN = 4
        // raw steps kept, and the short average (two 3:2 pulldown cycles) that reveals a change
        // of pace, and how far off the learned period it must be
        private const val RECENT = 12
        private const val PACE_STEPS = 4
        private const val PACE_CHANGE = 0.4
        // a frame this long after the previous one starts a new run (pause, static screen, stall)
        const val GAP_NS = 250 * MS
        // off the content grid by more than a third of a frame (and this): not a content frame.
        // the sender's pulldown leaves on-grid frames within half its vsync (8 ms at 60 Hz)
        private const val MIN_OFF_GRID_NS = 10 * MS
        // share of a frame's timing error the content clock takes on: averages the pulldown
        // (+-8 ms at 60 Hz) while following a slewing lip-sync delay within a few ms
        private const val SMOOTHING = 0.2
        // beyond half a vsync: a phase correction waits for this much more error, so noise
        // around the boundary can't flip it back and forth
        private const val HYSTERESIS_NS = 3 * MS
        // share of the drift an irregular cadence's line takes on per frame
        private const val LINE_TRACKING = 0.05
        private const val SPAN_TOLERANCE = 0.01
        private const val MAX_SPAN_DENOMINATOR = 4
    }
}
