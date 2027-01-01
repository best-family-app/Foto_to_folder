package cz.cermak.fotodoslozky

import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import kotlin.math.max

/**
 * Sleduje v náhledu místo, na které se ťuklo: bere zmenšené snímky náhledu (~15× za sekundu)
 * a hledá v nich stejný výřez ([PatchTracker]). Nepotřebuje další výstup kamery, funguje i při videu.
 */
class TapTracker(
    private val preview: PreviewView,
    private val area: () -> RectF,
    private val zoom: () -> Float,
    /** Poloha rámečku v náhledu; null = místo teď není vidět, hledá se. */
    private val onMove: (RectF?) -> Unit,
    private val onLost: () -> Unit
) {
    private val ui = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    @Volatile private var gen = 0
    var active = false; private set

    private class Run(val gen: Int, val x: Float, val y: Float, val box: Float, val bmp: Bitmap) {
        val tracker = PatchTracker()
        val px = IntArray(bmp.width * bmp.height)
        var started = false
        var zoom = 0f
        var failures = 0
    }

    /** [x], [y] v souřadnicích náhledu, [box] = velikost rámečku. */
    fun start(x: Float, y: Float, box: Float): Boolean {
        stop()
        val a = area()
        if (a.width() < 1 || a.height() < 1 || surface() == null) return false
        if (thread == null) {
            thread = HandlerThread("sledovani").apply { start() }
            bg = Handler(thread!!.looper)
        }
        val h = (W * a.height() / a.width()).toInt().coerceIn(60, 400)
        active = true
        grab(Run(gen, x, y, box, Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888)))
        return true
    }

    fun stop() {
        gen++
        active = false
    }

    fun close() {
        stop()
        thread?.quitSafely()
        thread = null; bg = null
    }

    /** Plocha, do které se kreslí náhled; null = nejde číst nebo je otočená (pak se nesleduje). */
    private fun surface(): android.view.View? {
        fun find(g: ViewGroup): android.view.View? {
            for (i in 0 until g.childCount) {
                val v = g.getChildAt(i)
                if (v is TextureView || v is SurfaceView) return v
                if (v is ViewGroup) find(v)?.let { return it }
            }
            return null
        }
        val v = find(preview) ?: return null
        if (v is TextureView && (!v.isAvailable || !v.getTransform(null).isIdentity)) return null
        if (v is SurfaceView && !v.holder.surface.isValid) return null
        return v
    }

    /** Volá se na hlavním vlákně. */
    private fun grab(r: Run) {
        if (r.gen != gen) return
        val b = bg ?: return
        val at = SystemClock.uptimeMillis()
        val z = zoom()
        val v = surface()
        val ok = when (v) {
            is TextureView -> runCatching { v.getBitmap(r.bmp); b.post { step(r, z, at) } }.isSuccess
            is SurfaceView -> runCatching {
                PixelCopy.request(v, r.bmp, { res -> if (res == PixelCopy.SUCCESS) step(r, z, at) else failed(r) }, b)
            }.isSuccess
            else -> false
        }
        if (!ok) failed(r)
    }

    private fun failed(r: Run) {
        r.failures++
        if (r.failures > 8) lost(r) else ui.postDelayed({ grab(r) }, 120)
    }

    private fun lost(r: Run) {
        ui.post {
            if (r.gen == gen) {
                stop()
                onLost()
            }
        }
    }

    /** Zpracování snímku na vlastním vlákně. */
    private fun step(r: Run, z: Float, at: Long) {
        if (r.gen != gen) return
        r.failures = 0
        val w = r.bmp.width; val h = r.bmp.height
        r.bmp.getPixels(r.px, 0, w, 0, 0, w, h)
        val g = Gray(w, h, FloatArray(w * h) {
            val c = r.px[it]
            (c shr 16 and 255) * 0.3f + (c shr 8 and 255) * 0.59f + (c and 255) * 0.11f
        }).soft()
        val state: PatchTracker.State
        if (!r.started) {
            val a = area()
            r.started = true
            state = if (r.tracker.start(g, (r.x - a.left) / a.width() * w, (r.y - a.top) / a.height() * h))
                PatchTracker.State.TRACKING else PatchTracker.State.LOST
        } else {
            state = r.tracker.update(g, if (r.zoom > 0f && z > 0f) z / r.zoom else 1f)
        }
        r.zoom = z
        if (state == PatchTracker.State.LOST) { lost(r); return }
        val tx = r.tracker.x / w; val ty = r.tracker.y / h; val s = r.tracker.scale
        ui.post {
            if (r.gen != gen) return@post
            if (state == PatchTracker.State.SEARCHING) onMove(null)
            else {
                val a = area()
                val half = r.box / 2 * s.coerceIn(0.6f, 2f)
                val cx = a.left + tx * a.width(); val cy = a.top + ty * a.height()
                onMove(RectF(cx - half, cy - half, cx + half, cy + half))
            }
            ui.postDelayed({ grab(r) }, max(5L, FRAME_MS - (SystemClock.uptimeMillis() - at)))
        }
    }

    private companion object {
        const val W = 160
        const val FRAME_MS = 66L
    }
}
