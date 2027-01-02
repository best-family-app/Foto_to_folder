package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.Preview
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Rámečky kolem obličejů; žlutý = na ten se ostří. */
class FaceOverlay @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var boxes: List<RectF> = emptyList()
    private var active = -1
    private var track: RectF? = null
    private var quads: List<FloatArray> = emptyList()

    /** Bílé rohy kolem dokumentu a QR kódu; každý prvek = 4 body x, y v náhledu. */
    fun marks(q: List<FloatArray>) {
        if (q.isEmpty() && quads.isEmpty()) return
        quads = q
        invalidate()
    }

    /** Rámeček sledovaného místa (ťuknutí do náhledu); null = skrýt. */
    fun track(r: RectF?) {
        if (r == null && track == null) return
        track = r
        invalidate()
    }

    fun inTrack(x: Float, y: Float) = track?.contains(x, y) == true

    fun show(b: List<RectF>, activeIdx: Int) {
        if (b.isEmpty() && boxes.isEmpty()) return
        boxes = b
        active = activeIdx
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        boxes.forEachIndexed { i, r ->
            paint.color = if (i == active) Ui.ACCENT else 0xB3FFFFFF.toInt()
            paint.strokeWidth = (if (i == active) 2f else 1.3f) * d
            c.drawRoundRect(r, 10 * d, 10 * d, paint)
        }
        if (quads.isNotEmpty()) {
            paint.color = 0xFFFFFFFF.toInt()
            paint.strokeWidth = 2.5f * d
            paint.strokeCap = Paint.Cap.ROUND
            for (q in quads) for (i in 0 until 4) {
                val x = q[2 * i]; val y = q[2 * i + 1]
                for (k in intArrayOf((i + 1) % 4, (i + 3) % 4)) {
                    val dx = q[2 * k] - x; val dy = q[2 * k + 1] - y
                    val len = kotlin.math.hypot(dx, dy)
                    if (len < 1f) continue
                    val s = min(len * 0.3f, 24 * d) / len
                    c.drawLine(x, y, x + dx * s, y + dy * s, paint)
                }
            }
        }
        track?.let { r ->
            paint.color = Ui.ACCENT
            paint.strokeWidth = 1f * d
            c.drawRoundRect(r, 3 * d, 3 * d, paint)
            // silnější rohy
            paint.strokeWidth = 2.5f * d
            paint.strokeCap = Paint.Cap.ROUND
            val l = r.width() * 0.22f
            for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) {
                val x = if (sx < 0) r.left else r.right
                val y = if (sy < 0) r.top else r.bottom
                c.drawLine(x, y, x - sx * l, y, paint)
                c.drawLine(x, y, x, y - sy * l, paint)
            }
        }
    }

    /** Index obličeje pod prstem, -1 = žádný. */
    fun hit(x: Float, y: Float): Int {
        val m = 12 * d
        return boxes.indices.filter {
            val b = boxes[it]
            x in (b.left - m)..(b.right + m) && y in (b.top - m)..(b.bottom + m)
        }.minByOrNull { boxes[it].width() } ?: -1
    }
}

/**
 * Ostření a měření světla na obličeje podle rozpoznání přímo v kameře telefonu (bez další knihovny).
 * Kamera zůstává v průběžném ostření, mění se jen oblast, na kterou se dívá – obraz proto „nepumpuje“.
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class FaceFocus(private val ctx: Context, private val overlay: FaceOverlay) {
    /** Plocha obrazu v náhledu a poměr stran (delší/kratší). */
    var previewRect: () -> RectF = { RectF() }
    var ratio: () -> Float = { 4f / 3f }
    /** Smí se teď řídit ostření / expozice (ne při zámku a ručním nastavení)? */
    var allowAf: () -> Boolean = { true }
    var allowAe: () -> Boolean = { true }
    /** Vrátí nastavení kamery bez oblastí obličeje. */
    var restore: () -> Unit = {}

    private val ui = Handler(Looper.getMainLooper())
    private var camera: Camera? = null
    private var gen = 0
    private var front = false
    private var orientation = 90
    private var sensor: Rect? = null
    private var maxAf = 0
    private var maxAe = 0
    @Volatile private var lastPost = 0L

    private var faces: List<Rect> = emptyList()
    private var target: Rect? = null
    private var userPicked = false
    private var applied: Rect? = null
    private var appliedAt = 0L
    private var pausedUntil = 0L
    /** Výřez snímače, který je vidět v náhledu (mění se zoomem). */
    private var crop: Rect? = null
    /** Ostří se na sledované místo – obličeje teď ostření neřídí. */
    private var tracking = false

    private val lost = Runnable { clear() }

    private fun chars(isFront: Boolean): CameraCharacteristics? = runCatching {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val facing = if (isFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        cm.cameraIdList.map { cm.getCameraCharacteristics(it) }.firstOrNull { it.get(CameraCharacteristics.LENS_FACING) == facing }
    }.getOrNull()

    private fun faceMode(ch: CameraCharacteristics): Int? {
        if ((ch.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0) <= 0) return null
        val m = ch.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: return null
        return when {
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE in m -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL in m -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
            else -> null
        }
    }

    /** Nabízí telefon rozpoznání obličejů aplikacím? */
    fun supported(isFront: Boolean): Boolean = chars(isFront)?.let { faceMode(it) } != null

    /** Připojí se k náhledu; volat před jeho sestavením. [detect] = rozpoznávat obličeje. */
    fun attach(builder: Preview.Builder, isFront: Boolean, detect: Boolean) {
        val ch = chars(isFront) ?: return
        val fm = if (detect) faceMode(ch) else null
        front = isFront
        orientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        sensor = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxAf = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        maxAe = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val g = gen
        val ext = Camera2Interop.Extender(builder)
        if (fm != null) ext.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, fm)
        ext.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                // nejvýš ~10× za sekundu
                val now = SystemClock.uptimeMillis()
                if (now - lastPost < 100) return
                lastPost = now
                val crop = res.get(CaptureResult.SCALER_CROP_REGION) ?: sensor ?: return
                ui.post { if (g == gen) this@FaceFocus.crop = crop }
                if (fm == null) return
                val f = res.get(CaptureResult.STATISTICS_FACES) ?: return
                val rects = f.filter { it.score >= 20 && it.bounds.width() > 0 && it.bounds.height() > 0 }.map { Rect(it.bounds) }
                ui.post { if (g == gen) onFaces(rects, crop) }
            }
        })
    }

    /** Nové spuštění kamery: zahodit vše ze staré. */
    fun reset() {
        gen++
        ui.removeCallbacks(lost)
        camera = null
        sensor = null
        crop = null
        tracking = false
        overlay.track(null)
        faces = emptyList(); target = null; applied = null; userPicked = false
        pausedUntil = 0L
        overlay.show(emptyList(), -1)
    }

    fun bound(cam: Camera) { camera = cam }

    /** Ruční ostření ťuknutím mimo obličej má na [ms] přednost. */
    fun pause(ms: Long) {
        pausedUntil = SystemClock.uptimeMillis() + ms
        userPicked = false
        release()
    }

    /** Umí kamera ostřit na pohybující se místo? */
    fun canTrack() = camera != null && crop != null && maxAf > 0 && allowAf()

    /** Ostřit na místo v náhledu; volá se opakovaně, jak se místo hýbe. */
    fun follow(box: RectF) {
        val c = crop ?: return
        if (!tracking) {
            tracking = true
            userPicked = false
            applied = null
        }
        drive(toSensor(box, c))
    }

    /** Konec sledování: zpět na celý obraz nebo obličeje. */
    fun unfollow() {
        if (!tracking) return
        tracking = false
        release()
    }

    /** Ťuknutí na obličej: vybere ho. Vrací false, když pod prstem žádný není. */
    fun pick(x: Float, y: Float): Boolean {
        val f = faces.getOrNull(overlay.hit(x, y)) ?: return false
        tracking = false
        target = f
        userPicked = true
        pausedUntil = 0L
        applied = null
        camera?.cameraControl?.cancelFocusAndMetering()
        drive(f)
        return true
    }

    private fun onFaces(list: List<Rect>, crop: Rect) {
        if (list.isEmpty()) {
            // krátký výpadek rozpoznání nevadí
            faces = emptyList()
            return
        }
        ui.removeCallbacks(lost)
        ui.postDelayed(lost, 1200)
        faces = list
        val biggest = list.maxByOrNull { area(it) } ?: return
        val old = target
        val same = old?.let { o -> list.filter { near(it, o) }.minByOrNull { dist(it, o) } }
        // vybraný obličej se drží, jinak největší (přeskočí jen na výrazně větší)
        target = when {
            same == null -> { userPicked = false; biggest }
            userPicked -> same
            area(biggest) > area(same) * 1.5f -> biggest
            else -> same
        }
        val t = target ?: return
        val paused = tracking || SystemClock.uptimeMillis() < pausedUntil || !(allowAf() || allowAe())
        overlay.show(list.map { toView(it, crop) }, if (paused) -1 else list.indexOf(t))
        if (paused) release() else drive(t)
    }

    private fun area(r: Rect) = r.width().toFloat() * r.height()
    private fun dist(a: Rect, b: Rect) = hypot(a.exactCenterX() - b.exactCenterX(), a.exactCenterY() - b.exactCenterY())
    private fun near(a: Rect, b: Rect) = dist(a, b) < 1.2f * max(max(a.width(), a.height()), max(b.width(), b.height()))

    /** Předá kameře oblast obličeje, jen když se znatelně pohnul nebo změnil velikost. */
    private fun drive(f: Rect) {
        val cam = camera ?: return
        val now = SystemClock.uptimeMillis()
        val a = applied
        if (a != null) {
            val moved = dist(f, a) > 0.25f * a.width() || abs(f.width() - a.width()) > 0.25f * a.width()
            // občas zopakovat: ruční nastavení PRO oblasti přepíše
            if (now - appliedAt < (if (moved) 250 else 2000)) return
        }
        val b = CaptureRequestOptions.Builder()
        var any = false
        val lim = sensor
        val r = Rect(f)
        if (lim != null && !r.intersect(Rect(0, 0, lim.width(), lim.height()))) return
        val m = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX))
        if (maxAf > 0 && allowAf()) { b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, m); any = true }
        if (maxAe > 0 && allowAe()) { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, m); any = true }
        if (!any) return
        if (runCatching { Camera2CameraControl.from(cam.cameraControl).addCaptureRequestOptions(b.build()) }.isSuccess) {
            applied = Rect(f)
            appliedAt = now
        }
    }

    /** Vrátí kameře měření z celého obrazu. */
    private fun release() {
        if (tracking || applied == null) return
        applied = null
        if (camera != null) restore()
    }

    private fun clear() {
        faces = emptyList()
        target = null
        userPicked = false
        overlay.show(emptyList(), -1)
        release()
    }

    /** Obráceně k [toView]: místo v náhledu → souřadnice snímače. */
    private fun toSensor(r: RectF, crop: Rect): Rect {
        val asp = ratio()
        var w = crop.width().toFloat()
        var h = crop.height().toFloat()
        if (asp > w / h) h = w / asp else w = h * asp
        val l = crop.exactCenterX() - w / 2
        val t = crop.exactCenterY() - h / 2
        val p = previewRect()
        fun map(x: Float, y: Float): Pair<Float, Float> {
            val a0 = ((x - p.left) / p.width()).coerceIn(0f, 1f)
            val b = ((y - p.top) / p.height()).coerceIn(0f, 1f)
            val a = if (front) 1 - a0 else a0
            return if (orientation == 270) 1 - b to a else b to 1 - a
        }
        val a = map(r.left, r.top)
        val b = map(r.right, r.bottom)
        return Rect(
            (l + min(a.first, b.first) * w).toInt(), (t + min(a.second, b.second) * h).toInt(),
            (l + max(a.first, b.first) * w).toInt(), (t + max(a.second, b.second) * h).toInt()
        )
    }

    /** Souřadnice snímače → náhled: výřez zoomu, ořez na poměr stran, otočení a zrcadlení přední kamery. */
    private fun toView(r: Rect, crop: Rect): RectF {
        val asp = ratio()
        var w = crop.width().toFloat()
        var h = crop.height().toFloat()
        if (asp > w / h) h = w / asp else w = h * asp
        val l = crop.exactCenterX() - w / 2
        val t = crop.exactCenterY() - h / 2
        val u0 = (r.left - l) / w; val u1 = (r.right - l) / w
        val v0 = (r.top - t) / h; val v1 = (r.bottom - t) / h
        fun map(u: Float, v: Float): Pair<Float, Float> {
            val p = if (orientation == 270) v to 1 - u else 1 - v to u
            return if (front) 1 - p.first to p.second else p
        }
        val a = map(u0, v0)
        val b = map(u1, v1)
        val p = previewRect()
        val out = RectF(
            p.left + min(a.first, b.first) * p.width(), p.top + min(a.second, b.second) * p.height(),
            p.left + max(a.first, b.first) * p.width(), p.top + max(a.second, b.second) * p.height()
        )
        // rámeček nepřesahuje obraz
        out.left = out.left.coerceIn(p.left, p.right); out.right = out.right.coerceIn(p.left, p.right)
        out.top = out.top.coerceIn(p.top, p.bottom); out.bottom = out.bottom.coerceIn(p.top, p.bottom)
        return out
    }
}
