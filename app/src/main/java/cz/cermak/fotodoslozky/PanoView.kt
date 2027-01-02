package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Vedení při panoramatu: proužek s postupem, šipka směru a čára, které se má telefon držet. */
class PanoView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var progress = 0f
    private var dir = 0
    private var drift = 0f
    private var warn = false
    /** Otočení telefonu ve stupních (0, 90, -90) – vedení se kreslí ve směru scény. */
    var turn = 0f

    fun update(progress: Float, dir: Int, drift: Float, warn: Boolean) {
        this.progress = progress; this.dir = dir; this.drift = drift; this.warn = warn
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.save()
        c.rotate(turn, width / 2f, height * 0.42f)
        val cx = width / 2f; val cy = height * 0.42f
        val hw = 140 * d; val hh = 26 * d
        p.style = Paint.Style.FILL
        p.color = 0x99000000.toInt()
        c.drawRoundRect(RectF(cx - hw, cy - hh, cx + hw, cy + hh), 12 * d, 12 * d, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f * d
        p.color = 0x80FFFFFF.toInt()
        c.drawLine(cx - hw + 10 * d, cy, cx + hw - 10 * d, cy, p)
        // poloha: od středu, dokud není směr, pak od kraje
        val w = 40 * d
        val span = 2 * hw - w - 16 * d
        val x = when {
            dir > 0 -> cx - hw + 8 * d + span * progress
            dir < 0 -> cx + hw - 8 * d - w - span * progress
            else -> cx - w / 2
        }
        val y = cy + (drift * 120 * d).coerceIn(-12 * d, 12 * d)
        p.color = if (warn) 0xFFFF6B5E.toInt() else Ui.ACCENT
        p.strokeWidth = 2.5f * d
        c.drawRoundRect(RectF(x, y - 14 * d, x + w, y + 14 * d), 5 * d, 5 * d, p)
        fun arrow(ax: Float, s: Int) {
            c.drawLine(ax, y, ax - s * 7 * d, y - 7 * d, p)
            c.drawLine(ax, y, ax - s * 7 * d, y + 7 * d, p)
        }
        if (dir >= 0) arrow(x + w + 14 * d, 1)
        if (dir <= 0) arrow(x - 14 * d, -1)
        c.restore()
        p.color = Color.WHITE
    }
}
