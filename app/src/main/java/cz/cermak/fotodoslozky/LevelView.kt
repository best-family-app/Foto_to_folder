package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Vodováha: čára horizontu uprostřed náhledu. Zezelená, když je telefon vyrovnaný (±1°).
 * Rozhraní je zamčené na výšku, takže se počítá náklon vůči nejbližším 0° / 90° / 180° / 270°.
 */
class LevelView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs), SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var roll = 0f          // náklon telefonu ve stupních (0 = na výšku rovně)
    private var flat = false       // telefon leží (displej nahoru/dolů) – čára nemá smysl
    private var running = false

    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f * d; strokeCap = Paint.Cap.ROUND }
    private val ref = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f * d; color = 0x99FFFFFF.toInt() }

    fun start() {
        if (running) return
        val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
        running = true
        visibility = VISIBLE
    }

    fun stop() {
        if (running) sm.unregisterListener(this)
        running = false
        visibility = GONE
    }

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]
        flat = abs(z) > 8.3f
        val r = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
        // vyhlazení (pozor na přechod přes ±180°)
        var diff = r - roll
        if (diff > 180) diff -= 360
        if (diff < -180) diff += 360
        roll += diff * 0.25f
        if (roll > 180) roll -= 360
        if (roll < -180) roll += 360
        invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!running || flat) return
        val cx = width / 2f
        val cy = height / 2f
        val half = width * 0.18f
        val base = (roll / 90f).roundToInt() * 90f   // nejbližší orientace
        val dev = roll - base
        val level = abs(dev) < 1f

        // pevné značky po stranách (vodorovně vůči držení telefonu)
        canvas.save()
        canvas.rotate(-base, cx, cy)
        canvas.drawLine(cx - half - 28 * d, cy, cx - half - 8 * d, cy, ref)
        canvas.drawLine(cx + half + 8 * d, cy, cx + half + 28 * d, cy, ref)
        canvas.restore()

        // skutečný horizont
        line.color = if (level) Color.rgb(0x66, 0xFF, 0x66) else Color.WHITE
        canvas.save()
        canvas.rotate(-roll, cx, cy)
        canvas.drawLine(cx - half, cy, cx + half, cy, line)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        if (running) sm.unregisterListener(this)
        running = false
        super.onDetachedFromWindow()
    }
}
