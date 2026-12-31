package cz.cermak.fotodoslozky

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pravítko zoomu: ryska stojí uprostřed a stupnice se posouvá pod ní.
 * Tažení doleva přibližuje, doprava oddaluje; počítá se jen pohyb prstu, ne kde drží.
 * Stupnice je logaritmická (stejný pohyb = stejný poměr přiblížení).
 */
class ZoomRuler @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    /** Změna prstem: nová hodnota zoomu. */
    var onZoom: ((Float) -> Unit)? = null
    /** true = prst na pravítku, false = puštěno. */
    var onTouch: ((Boolean) -> Unit)? = null
    /** Místo vpravo pro křížek (stupnice tam nesahá). */
    var endSpace = 0
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    /** Šířka dvojnásobku zoomu. */
    private val octave = 55 * d
    private var min = 1f
    private var max = 1f
    private var stops: List<Float> = emptyList()
    private var value = 1f
    private var lastX = 0f
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    var dragging = false
        private set

    private fun oct(v: Float) = (ln(v / min) / ln(2f))

    fun setRange(min: Float, max: Float, stops: List<Float>) {
        this.min = min
        this.max = kotlin.math.max(max, min)
        this.stops = stops
        invalidate()
    }

    fun setValue(v: Float) {
        value = v.coerceIn(min, max)
        invalidate()
    }

    fun startDrag(rawX: Float) {
        lastX = rawX
        dragging = true
    }

    fun drag(rawX: Float) {
        if (!dragging) return
        val dx = rawX - lastX
        lastX = rawX
        if (dx == 0f) return
        val old = value
        val nv = (value * 2f.pow(-dx / octave)).coerceIn(min, max)
        if (nv == old) return
        value = nv
        // lehké cvaknutí při přejetí předvolby nebo na konci stupnice
        if (nv == min || nv == max || stops.any { (old < it) != (nv < it) }) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        onZoom?.invoke(nv)
    }

    fun endDrag() { dragging = false }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val cx = width / 2f
        val cy = height / 2f
        val left = 14 * d
        val right = width - 14 * d - endSpace
        val cur = oct(value)
        // dílky po osmině dvojnásobku
        line.strokeWidth = 1.2f * d
        line.color = 0x80FFFFFF.toInt()
        val n = (oct(max) * 8).roundToInt()
        for (i in 0..n) {
            val x = cx + (i / 8f - cur) * octave
            if (x in left..right) c.drawLine(x, cy - 5 * d, x, cy + 5 * d, line)
        }
        // předvolby výrazně
        line.strokeWidth = 2f * d
        line.color = Color.WHITE
        for (s in stops) {
            val x = cx + (oct(s) - cur) * octave
            if (x in left..right) c.drawLine(x, cy - 7 * d, x, cy + 7 * d, line)
        }
        line.strokeWidth = 2.5f * d
        line.color = Ui.ACCENT
        c.drawLine(cx, cy - 11 * d, cx, cy + 11 * d, line)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startDrag(e.rawX); onTouch?.invoke(true) }
            MotionEvent.ACTION_MOVE -> drag(e.rawX)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { endDrag(); onTouch?.invoke(false) }
        }
        return true
    }
}
