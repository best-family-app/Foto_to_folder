package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Mřížka třetin přes oblast náhledu (náhled je FIT_CENTER, takže se počítá jeho skutečný obdélník). */
class GridOverlay @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Poměr delší/kratší strany náhledu, např. 4/3 nebo 16/9. */
    var ratio: Float = 4f / 3f
        set(value) { field = value; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        strokeWidth = resources.displayMetrics.density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        var cw = width.toFloat()
        var ch = cw * ratio
        if (ch > height) {
            ch = height.toFloat()
            cw = ch / ratio
        }
        val left = (width - cw) / 2f
        val top = (height - ch) / 2f
        for (i in 1..2) {
            val x = left + cw * i / 3f
            canvas.drawLine(x, top, x, top + ch, paint)
            val y = top + ch * i / 3f
            canvas.drawLine(left, y, left + cw, y, paint)
        }
    }
}
