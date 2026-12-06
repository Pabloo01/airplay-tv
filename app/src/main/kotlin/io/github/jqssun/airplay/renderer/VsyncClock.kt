package io.github.jqssun.airplay.renderer

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer

/*
 * the display's vsync grid, measured from Choreographer callbacks on a thread of its own while
 * a mirroring session runs (VsyncEstimator says why it is measured, not read). grid() is safe
 * from any thread and null until the period is known or while stopped
 */
class VsyncClock {

    class Grid(val periodNs: Long, val vsyncNs: Long)

    @Volatile private var grid: Grid? = null
    // the running thread's token; a callback of a stopped thread sees another one and ends
    @Volatile private var active: Any? = null
    private var thread: HandlerThread? = null

    fun grid(): Grid? = grid

    @Synchronized
    fun start() {
        if (thread != null) return
        val token = Any()
        active = token
        val t = HandlerThread("VsyncClock", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        thread = t
        Handler(t.looper).post {
            val estimator = VsyncEstimator()
            // per-thread instance: callbacks run on this looper
            val choreographer = Choreographer.getInstance()
            choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (active !== token) return
                    estimator.onVsync(frameTimeNanos)
                    val p = estimator.periodNs
                    val g = if (p != null && estimator.vsyncNs != VsyncEstimator.NONE) Grid(p, estimator.vsyncNs) else null
                    synchronized(this@VsyncClock) { if (active === token) grid = g }
                    choreographer.postFrameCallback(this)
                }
            })
        }
    }

    @Synchronized
    fun stop() {
        val t = thread ?: return
        active = null
        grid = null
        t.quitSafely()
        thread = null
    }
}
