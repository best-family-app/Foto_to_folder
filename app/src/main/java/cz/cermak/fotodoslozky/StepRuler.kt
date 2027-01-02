package cz.cermak.fotodoslozky

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pravítko s celými stupni a názvem (intenzita, teplota, kontrast…), ve stylu pravítka zoomu. */
class StepRuler(ctx: Context, private val label: String, private val min: Int, private val max: Int) : View(ctx) {
    var onValue: ((Int) -> Unit)? = null
    private val d = resources.displayMetrics.density
    private val step = 26 * d
    private var pos = 0f
    private var lastX = 0f
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * resources.displayMetrics.scaledDensity }

    var value: Int
        get() = pos.roundToInt()
        set(v) { pos = v.coerceIn(min, max).toFloat(); describe(); invalidate() }

    private fun describe() { contentDescription = "$label: $value" }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val cx = width / 2f
        val base = height - 9 * d
        text.color = 0xB3FFFFFF.toInt(); text.textAlign = Paint.Align.LEFT; text.isFakeBoldText = false
        c.drawText(label, 16 * d, 16 * d, text)
        text.color = Ui.ACCENT; text.textAlign = Paint.Align.CENTER; text.isFakeBoldText = true
        c.drawText("$value", cx, 16 * d, text)
        for (i in min..max) {
            val x = cx + (i - pos) * step
            if (x < 12 * d || x > width - 12 * d) continue
            line.strokeWidth = 2f * d
            // ke krajům slábne
            line.color = Color.argb((255 * (1f - 0.75f * abs(x - cx) / cx)).toInt().coerceIn(40, 255), 255, 255, 255)
            c.drawLine(x, base - 11 * d, x, base, line)
        }
        line.strokeWidth = 2.5f * d
        line.color = Ui.ACCENT
        c.drawLine(cx, base - 16 * d, cx, base, line)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.rawX; parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                val old = value
                pos = (pos - (e.rawX - lastX) / step).coerceIn(min.toFloat(), max.toFloat())
                lastX = e.rawX
                if (value != old) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    describe()
                    onValue?.invoke(value)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { pos = value.toFloat(); invalidate() }
        }
        return true
    }
}

/** Kolečko efektu portrétu: osoba uprostřed na pozadí podle efektu, vybrané má žlutý kroužek. */
class EffectDot(ctx: Context, val effect: Int) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isClickable = true; isFocusable = true; contentDescription = FxMath.EFFECTS[effect] }

    override fun setSelected(s: Boolean) { super.setSelected(s); invalidate() }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val x = width / 2f; val y = height / 2f
        val r = (if (isSelected) 20 else 16) * d
        p.style = Paint.Style.FILL
        p.color = when (effect) {
            FxMath.COLOR_POINT -> 0xFF8A8A8A.toInt()
            FxMath.HIGH_KEY -> 0xFFF2F2F2.toInt()
            FxMath.LOW_KEY -> Color.BLACK
            FxMath.BACKDROP -> 0xFF7C97B8.toInt()
            else -> 0xFF1C1C1E.toInt()
        }
        c.drawCircle(x, y, r, p)
        if (effect == FxMath.BLUR) for (i in 1..4) {
            p.color = Color.argb(28 * i, 255, 255, 255)
            c.drawCircle(x, y, r * (0.85f - 0.11f * i), p)
        }
        p.color = when (effect) {
            FxMath.COLOR_POINT -> 0xFFFF8A4C.toInt()
            FxMath.HIGH_KEY -> 0xFF6E6E6E.toInt()
            else -> Color.WHITE
        }
        c.drawCircle(x, y, r * 0.3f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = (if (isSelected) 2f else 1f) * d
        p.color = if (isSelected) Ui.ACCENT else 0x66FFFFFF
        c.drawCircle(x, y, r + (if (isSelected) 2 * d else 0f), p)
    }
}
