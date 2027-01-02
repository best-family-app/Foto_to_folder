package cz.cermak.fotodoslozky

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Čtverec pro mřížku náhledů (výška = šířka). */
class SquareFrame(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

/**
 * Obrázek přes celou obrazovku: roztažení prstů = přiblížení (1–5×), tažení = posun,
 * dvojité ťuknutí = přiblížit / zpět, švihnutí do strany (bez přiblížení) = další / předchozí.
 */
class ZoomImageView(context: Context) : ImageView(context) {
    var onSwipe: ((Int) -> Unit)? = null      // +1 další, -1 předchozí
    /** Je v daném směru další fotka? (+1 další, -1 předchozí); null = vždy ano. Na okraji jen mírný posun s odporem. */
    var canSwipe: ((Int) -> Boolean)? = null
    var onTap: (() -> Unit)? = null
    /** Švihnutí nahoru (true) / dolů (false) bez přiblížení – podrobnosti. */
    var onVertical: ((Boolean) -> Unit)? = null

    private val m = Matrix()
    private var zoom = 1f
    // švihnutí: rychlé (fling) i pomalé přetažení přes čtvrtinu šířky – jako běžné galerie
    private var downX = 0f
    private var downY = 0f
    private var multiTouch = false
    private var swiped = false
    private var swipedVert = false
    private var dragged = 0f      // o kolik je fotka posunutá do strany
    private var rawDrag = 0f      // skutečný posun prstu
    private var springAnim: android.animation.ValueAnimator? = null

    private fun allowed(dir: Int) = canSwipe?.invoke(dir) != false

    /** Plynulý návrat fotky na místo (okraj – jako Galerie Samsungu). */
    private fun springBack() {
        val from = dragged
        dragged = 0f
        springAnim?.cancel()
        if (from == 0f) return
        var last = from
        springAnim = android.animation.ValueAnimator.ofFloat(from, 0f).apply {
            duration = 220
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                val v = it.animatedValue as Float
                m.postTranslate(v - last, 0f)
                last = v
                imageMatrix = m
            }
            start()
        }
    }

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        // přizpůsobit hned (jinak se první snímek vykreslí ve špatné velikosti a obrázek poskočí)
        if (width > 0 && height > 0) fit() else post { fit() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    private fun fit() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0) return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        val s = min(width / dw, height / dh)
        zoom = 1f
        m.reset()
        m.postScale(s, s)
        m.postTranslate((width - dw * s) / 2f, (height - dh * s) / 2f)
        imageMatrix = m
    }

    private fun clamp() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        m.mapRect(r)
        val dx = when {
            r.width() <= width -> (width - r.width()) / 2f - r.left
            r.left > 0 -> -r.left
            r.right < width -> width - r.right
            else -> 0f
        }
        val dy = when {
            r.height() <= height -> (height - r.height()) / 2f - r.top
            r.top > 0 -> -r.top
            r.bottom < height -> height - r.bottom
            else -> 0f
        }
        m.postTranslate(dx, dy)
        imageMatrix = m
    }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val nz = (zoom * d.scaleFactor).coerceIn(1f, 5f)
            val f = nz / zoom
            zoom = nz
            m.postScale(f, f, d.focusX, d.focusY)
            clamp()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom > 1.01f) {
                m.postTranslate(-dx, -dy)
                clamp()
            } else if (!multiTouch) {
                // fotka jde za prstem do strany; kde už další fotka není, jen mírně a ztuha
                rawDrag -= dx
                val dir = if (rawDrag < 0) 1 else -1
                val target = if (rawDrag != 0f && !allowed(dir))
                    Math.signum(rawDrag) * min(abs(rawDrag) * 0.3f, width / 8f) else rawDrag
                m.postTranslate(target - dragged, 0f)
                dragged = target
                imageMatrix = m
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom <= 1.01f && !multiTouch && abs(vx) > abs(vy) && abs(vx) > 600) {
                val dir = if (vx < 0) 1 else -1
                if (!allowed(dir)) return false
                swiped = true
                onSwipe?.invoke(dir)
                return true
            }
            if (zoom <= 1.01f && !multiTouch && onVertical != null && abs(vy) > abs(vx) * 1.5f && abs(vy) > 600) {
                swipedVert = true
                onVertical?.invoke(vy < 0)
                return true
            }
            return false
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1.01f) fit() else {
                zoom = 2.5f
                m.postScale(2.5f, 2.5f, e.x, e.y)
                clamp()
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                if (springAnim?.isRunning == true) { springAnim?.cancel(); fit() }
                multiTouch = false; swiped = false; swipedVert = false; dragged = 0f; rawDrag = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
        }
        scaler.onTouchEvent(event)
        if (!scaler.isInProgress) gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val dx = event.x - downX
            val dy = event.y - downY
            if (!swiped && zoom <= 1.01f && !multiTouch && event.actionMasked == MotionEvent.ACTION_UP &&
                abs(dx) > width / 4f && abs(dx) > abs(dy) * 1.5f && allowed(if (dx < 0) 1 else -1)
            ) {
                swiped = true
                onSwipe?.invoke(if (dx < 0) 1 else -1)
            }
            // pomalé tažení nahoru / dolů
            if (!swiped && !swipedVert && zoom <= 1.01f && !multiTouch && event.actionMasked == MotionEvent.ACTION_UP &&
                onVertical != null && abs(dy) > height / 6f && abs(dy) > abs(dx) * 1.5f
            ) {
                swipedVert = true
                onVertical?.invoke(dy < 0)
            }
            // bez přechodu na jinou fotku vrátit fotku plynule na místo
            if (zoom <= 1.01f && dragged != 0f) {
                if (swiped) { dragged = 0f; fit() } else springBack()
            }
        }
        return true
    }
}

/** Načítání náhledů a fotek ze složky v telefonu (se správným otočením podle EXIF). */
object MediaLoader {

    /** Fotka zmenšená tak, aby delší strana byla nejvýš [maxDim] px. */
    fun loadImage(ctx: Context, uri: Uri, maxDim: Int): Bitmap? {
        val cr = ctx.contentResolver
        if (isPdf(uri)) return loadPdf(ctx, uri, maxDim)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (max(o.outWidth, o.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val bmp = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val orientation = runCatching {
            cr.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val deg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg == 0f) return bmp
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        if (r !== bmp) bmp.recycle()
        return r
    }

    fun isPdf(uri: Uri) = uri.toString().endsWith(".pdf", ignoreCase = true)

    /** První stránka naskenovaného dokumentu. */
    private fun loadPdf(ctx: Context, uri: Uri, maxDim: Int): Bitmap? =
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
            android.graphics.pdf.PdfRenderer(fd).use { r ->
                r.openPage(0).use { pg ->
                    val s = maxDim.toFloat() / max(pg.width, pg.height)
                    val b = Bitmap.createBitmap((pg.width * s).toInt().coerceAtLeast(1), (pg.height * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE)
                    pg.render(b, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    b
                }
            }
        }

    /** Snímek z videa. */
    fun loadVideoFrame(ctx: Context, uri: Uri, maxDim: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, uri)
            // snímek rovnou zmenšený (ne celý 4K snímek v paměti)
            val f = (if (Build.VERSION.SDK_INT >= 27) runCatching {
                mmr.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxDim, maxDim)
            }.getOrNull() else null) ?: mmr.frameAtTime ?: return null
            val s = min(1f, maxDim.toFloat() / max(f.width, f.height))
            if (s >= 1f) f else Bitmap.createScaledBitmap(f, (f.width * s).toInt(), (f.height * s).toInt(), true).also { f.recycle() }
        } catch (e: Throwable) {
            null   // i nedostatek paměti – raději bez náhledu než pád aplikace
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** Délka videa v ms (0 = neznámá). */
    fun videoDuration(ctx: Context, uri: Uri): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    /** Malý náhled do mřížky. */
    fun loadThumb(ctx: Context, uri: Uri, isVideo: Boolean, px: Int): Bitmap? = try {
        (if (Build.VERSION.SDK_INT >= 29)
            runCatching { ctx.contentResolver.loadThumbnail(uri, Size(px, px), null) }.getOrNull() else null)
            ?: if (isVideo) loadVideoFrame(ctx, uri, px) else loadImage(ctx, uri, px)
    } catch (e: Throwable) {
        null   // nedostatek paměti apod. – bez náhledu, aplikace nespadne
    }
}
