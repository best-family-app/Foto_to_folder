package cz.cermak.fotodoslozky

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.location.Geocoder
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Údaje o fotce nebo videu pro panel Podrobnosti. */
class MediaInfo(
    val uri: Uri,
    val name: String,
    val folder: String,
    val size: Long,
    val isVideo: Boolean,
    val date: Long,
    val width: Int,
    val height: Int,
    val model: String,
    /** ISO, ohnisko, clona, čas – jen vyplněné. */
    val shot: List<String>,
    val durationMs: Long,
    val lat: Double?,
    val lon: Double?,
    /** Čteno z originálu; jinak mohl systém polohu skrýt a úprava by ji smazala. */
    val original: Boolean
) {
    /** Datum a poloha jdou měnit jen v JPEG načteném z originálu (jinak jen název). */
    val exifEditable get() = original && jpeg
    val jpeg get() = !isVideo && name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg")
}

/** Požadovaná změna; null = beze změny. */
class MediaChange(val newName: String?, val newDate: Long?, val gps: GpsChange?)

/** [lat]/[lon] null = polohu z fotky odstranit. */
class GpsChange(val lat: Double?, val lon: Double?)

object MediaDetails {
    private val CS = Locale("cs", "CZ")
    private fun exifFormat() = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)

    fun load(ctx: Context, uri: Uri, name: String, folder: String, size: Long, modified: Long, isVideo: Boolean): MediaInfo =
        if (isVideo) loadVideo(ctx, uri, name, folder, size, modified) else loadPhoto(ctx, uri, name, folder, size, modified)

    private fun loadPhoto(ctx: Context, uri: Uri, name: String, folder: String, size: Long, modified: Long): MediaInfo {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) } }
        val orig = runCatching { Originals.openOriginal(ctx, uri)?.use { ExifInterface(it) } }.getOrNull()
        val ex = orig ?: runCatching { Originals.open(ctx, uri)?.use { ExifInterface(it) } }.getOrNull()
        val turned = ex?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) in 5..8
        val shot = mutableListOf<String>()
        if (ex != null) {
            val iso = ex.getAttribute("PhotographicSensitivity") ?: ex.getAttribute("ISOSpeedRatings")
            iso?.toIntOrNull()?.takeIf { it > 0 }?.let { shot += "ISO $it" }
            ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 }?.let { shot += "$it mm" }
            ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }?.let { shot += "F" + String.format(CS, "%.1f", it) }
            ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let {
                shot += if (it < 0.4) "1/${(1 / it).roundToInt()} s" else String.format(CS, "%.1f s", it)
            }
        }
        val gps = ex?.let { readGps(it) }
        return MediaInfo(
            uri, name, folder, size, false,
            ex?.let { readDate(it) } ?: modified,
            if (turned) o.outHeight else o.outWidth, if (turned) o.outWidth else o.outHeight,
            ex?.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty(), shot, 0L, gps?.first, gps?.second, orig != null
        )
    }

    private fun loadVideo(ctx: Context, uri: Uri, name: String, folder: String, size: Long, modified: Long): MediaInfo {
        val mmr = MediaMetadataRetriever()
        var w = 0; var h = 0; var dur = 0L
        var lat: Double? = null; var lon: Double? = null
        try {
            Originals.candidates(ctx, uri).firstOrNull { u -> runCatching { mmr.setDataSource(ctx, u) }.isSuccess }
            fun num(k: Int) = mmr.extractMetadata(k)?.toLongOrNull() ?: 0L
            w = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            h = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            if (num(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L) { val t = w; w = h; h = t }
            dur = num(MediaMetadataRetriever.METADATA_KEY_DURATION)
            // ISO 6709, např. „+50.0100+016.6700/“
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)?.let { s ->
                Regex("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").find(s)?.let {
                    lat = it.groupValues[1].toDoubleOrNull(); lon = it.groupValues[2].toDoubleOrNull()
                }
            }
        } catch (e: Exception) {
            // poškozené nebo rozepsané video – jen základní údaje
        } finally {
            runCatching { mmr.release() }
        }
        if (lat == 0.0 && lon == 0.0) { lat = null; lon = null }
        return MediaInfo(uri, name, folder, size, true, modified, w, h, "", emptyList(), dur, lat, lon, Originals.allowed(ctx))
    }

    private fun readDate(ex: ExifInterface): Long? {
        val s = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: ex.getAttribute(ExifInterface.TAG_DATETIME) ?: return null
        return runCatching { exifFormat().parse(s)?.time }.getOrNull()
    }

    private fun readGps(ex: ExifInterface): Pair<Double, Double>? {
        val f = FloatArray(2)
        if (!ex.getLatLong(f) || (f[0] == 0f && f[1] == 0f)) return null
        return f[0].toDouble() to f[1].toDouble()
    }

    fun dateText(ms: Long): String = SimpleDateFormat("EEEE d. MMMM yyyy · H:mm", CS).format(Date(ms))

    fun gpsText(lat: Double, lon: Double): String = String.format(Locale.US, "%.5f, %.5f", lat, lon)

    /** „50.0123, 16.1234“ (jak ho zkopírují Google Mapy); null = nejde přečíst. */
    fun parseGps(t: String): Pair<Double, Double>? {
        val n = Regex("-?\\d+(?:\\.\\d+)?").findAll(t).map { it.value.toDouble() }.toList()
        if (n.size != 2 || abs(n[0]) > 90 || abs(n[1]) > 180) return null
        return n[0] to n[1]
    }

    /**
     * Provede změny a vrátí adresu souboru (po přejmenování může být jiná).
     * Obraz se nepřekódovává: mění se jen EXIF v kopii, ta se zkontroluje a teprve pak zapíše.
     */
    fun apply(ctx: Context, info: MediaInfo, ch: MediaChange): Uri {
        if (info.exifEditable && (ch.newDate != null || ch.gps != null)) writeExif(ctx, info.uri, ch)
        val nn = ch.newName ?: return info.uri
        return try {
            DocumentsContract.renameDocument(ctx.contentResolver, info.uri, nn) ?: info.uri
        } catch (e: Exception) {
            throw IllegalStateException("název nejde změnit (${e.message ?: "možná už existuje"})")
        }
    }

    private fun readAll(ctx: Context, uri: Uri): ByteArray =
        // jen originál: z kopie se skrytou polohou by se poloha při zápisu ztratila
        (Originals.openOriginal(ctx, uri) ?: throw IllegalStateException("systém nevydal originál, fotka zůstala beze změny")).use { it.readBytes() }

    private fun writeExif(ctx: Context, uri: Uri, ch: MediaChange) {
        val orig = readAll(ctx, uri)
        val tmp = File.createTempFile("exif", ".jpg", ctx.cacheDir)
        val out = try {
            tmp.writeBytes(orig)
            val ex = ExifInterface(tmp.path)
            ch.newDate?.let {
                val d = exifFormat().format(Date(it))
                ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, d)
                ex.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, d)
                ex.setAttribute(ExifInterface.TAG_DATETIME, d)
            }
            ch.gps?.let { g ->
                for (t in GPS_TAGS) ex.setAttribute(t, null)
                if (g.lat != null && g.lon != null) {
                    ex.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(g.lat))
                    ex.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (g.lat >= 0) "N" else "S")
                    ex.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(g.lon))
                    ex.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (g.lon >= 0) "E" else "W")
                }
            }
            ex.saveAttributes()
            val edited = tmp.readBytes()
            // vložený náhled musí zůstat (rychlé miniatury na serveru)
            val res = if (ExifInterface(ByteArrayInputStream(edited)).hasThumbnail()) edited else JpegThumb.add(edited)
            verify(orig, res, ch)
            res
        } finally {
            tmp.delete()
        }
        try {
            write(ctx, uri, out)
            if (!readAll(ctx, uri).contentEquals(out)) throw IllegalStateException("zápis se nepovedl")
        } catch (e: Exception) {
            // vrátit původní soubor
            runCatching { write(ctx, uri, orig) }
            throw e
        }
    }

    private fun write(ctx: Context, uri: Uri, data: ByteArray) {
        (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("soubor nelze zapsat")).use { it.write(data) }
    }

    /** Upravená kopie musí mít stejný obraz a požadované údaje, jinak se původní soubor nezmění. */
    private fun verify(orig: ByteArray, out: ByteArray, ch: MediaChange) {
        fun dims(b: ByteArray) = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            .also { BitmapFactory.decodeByteArray(b, 0, b.size, it) }.let { it.outWidth to it.outHeight }
        // konec souboru = obrazová data; musí být bajt po bajtu stejná
        val n = min(orig.size / 2, 256 * 1024)
        val sameTail = out.size > n && (1..n).all { orig[orig.size - it] == out[out.size - it] }
        if (!sameTail || dims(out).first <= 0 || dims(orig) != dims(out)) throw IllegalStateException("kontrola obrazu neprošla, fotka zůstala beze změny")
        val ex = ExifInterface(ByteArrayInputStream(out))
        val dateOk = ch.newDate == null || readDate(ex)?.let { abs(it - ch.newDate) < 1000 } == true
        val g = readGps(ex)
        val gpsOk = when {
            ch.gps == null -> true
            ch.gps.lat == null || ch.gps.lon == null -> g == null
            else -> g != null && abs(g.first - ch.gps.lat) < 0.001 && abs(g.second - ch.gps.lon) < 0.001
        }
        if (!dateOk || !gpsOk) throw IllegalStateException("údaje se nepodařilo zapsat, fotka zůstala beze změny")
    }

    private fun dms(v: Double): String {
        val a = abs(v)
        val d = floor(a).toInt()
        val m = floor((a - d) * 60).toInt()
        val s = (((a - d) * 60 - m) * 60 * 10000).toLong()
        return "$d/1,$m/1,$s/10000"
    }

    private val GPS_TAGS = listOf(
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD, ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_SPEED_REF
    )

    /** Místo v aplikaci Google Mapy (bez ní v prohlížeči). */
    fun openMaps(ctx: Context, lat: Double, lon: Double) {
        val u = Uri.parse(String.format(Locale.US, "https://www.google.com/maps/search/?api=1&query=%.6f,%.6f", lat, lon))
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, u)) }
            .onFailure { Toast.makeText(ctx, "Mapy nejde otevřít", Toast.LENGTH_SHORT).show() }
    }
}

/**
 * Malý výřez mapy z OpenStreetMap (bez klíče): dlaždice se ukládají do mezipaměti,
 * obarví se do tmava a doprostřed se nakreslí náhled fotky jako špendlík.
 */
object MapThumb {
    private const val ZOOM = 14
    private const val KEEP_MS = 30L * 24 * 3600 * 1000

    fun render(ctx: Context, lat: Double, lon: Double, w: Int, h: Int, photo: Bitmap?): Bitmap? {
        if (w <= 0 || h <= 0 || abs(lat) > 85) return null
        val dens = ctx.resources.displayMetrics.density
        val scale = max(1f, dens / 1.5f)
        val n = 1 shl ZOOM
        val world = n * 256.0
        val px = (lon + 180.0) / 360.0 * world
        val rad = Math.toRadians(lat)
        val py = (1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * world
        // špendlík míří kousek pod střed, aby se náhled vešel
        val cx = w / 2f
        val cy = h * 0.72f
        val left = px - cx / scale
        val top = py - cy / scale
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF1C2430.toInt())
        // světlá mapa → tmavá (obrácený jas s nádechem modré)
        val r = -0.18f; val g = -0.60f; val b = -0.06f
        val dark = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                r, g, b, 0f, 238f,
                r, g, b, 0f, 246f,
                r, g, b, 0f, 258f,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        var drawn = 0
        val x1 = floor((left + w / scale) / 256).toInt()
        val y1 = floor((top + h / scale) / 256).toInt()
        for (ty in floor(top / 256).toInt()..y1) for (tx in floor(left / 256).toInt()..x1) {
            if (ty < 0 || ty >= n) continue
            val t = try { tile(ctx, Math.floorMod(tx, n), ty) } catch (e: Exception) { return null } ?: continue   // bez internetu
            val l = ((tx * 256 - left) * scale).toFloat()
            val u = ((ty * 256 - top) * scale).toFloat()
            c.drawBitmap(t, null, RectF(l, u, l + 256 * scale + 1, u + 256 * scale + 1), dark)
            drawn++
        }
        if (drawn == 0) return null
        pin(c, cx, cy, dens, photo)
        return bmp
    }

    private fun pin(c: Canvas, x: Float, y: Float, dens: Float, photo: Bitmap?) {
        val s = 48 * dens
        val tip = 7 * dens
        val box = RectF(x - s / 2, y - tip - s, x + s / 2, y - tip)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(box, 6 * dens, 6 * dens, p)
        c.drawPath(Path().apply { moveTo(x - tip, y - tip - 1); lineTo(x + tip, y - tip - 1); lineTo(x, y); close() }, p)
        val inner = RectF(box).apply { inset(3 * dens, 3 * dens) }
        if (photo != null && !photo.isRecycled) {
            val q = min(photo.width, photo.height)
            val src = Rect((photo.width - q) / 2, (photo.height - q) / 2, (photo.width + q) / 2, (photo.height + q) / 2)
            c.drawBitmap(photo, src, inner, p)
        } else c.drawRect(inner, Paint().apply { color = Ui.ACCENT })
    }

    /** Dlaždice z mezipaměti, jinak ze serveru; null = server ji nemá. Chyba spojení = výjimka. */
    private fun tile(ctx: Context, x: Int, y: Int): Bitmap? {
        val dir = File(ctx.cacheDir, "osm").apply { mkdirs() }
        val f = File(dir, "${ZOOM}_${x}_$y.png")
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < KEEP_MS) BitmapFactory.decodeFile(f.path)?.let { return it }
        val con = URL("https://tile.openstreetmap.org/$ZOOM/$x/$y.png").openConnection() as HttpURLConnection
        try {
            con.connectTimeout = 5000
            con.readTimeout = 7000
            con.setRequestProperty("User-Agent", "FotoDoSlozky (+https://github.com/best-family-app/Foto_to_folder)")
            if (con.responseCode != 200) return null
            val data = con.inputStream.use { it.readBytes() }
            val b = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
            runCatching {
                f.writeBytes(data)
                // nejvýš 200 dlaždic, nejstarší pryč
                dir.listFiles()?.takeIf { it.size > 200 }?.sortedBy { it.lastModified() }?.take(50)?.forEach { it.delete() }
            }
            return b
        } finally {
            con.disconnect()
        }
    }
}

/** Panel Podrobnosti pod fotkou: údaje, mapa a Upravit. Tažením dolů (nahoře v seznamu) se zavře. */
@SuppressLint("ViewConstructor")
class DetailsPanel(private val act: Activity) : ScrollView(act) {
    var onClose: (() -> Unit)? = null
    var onEdit: ((MediaInfo) -> Unit)? = null
    /** Požádat o povolení číst polohu ve fotkách. */
    var onAllow: (() -> Unit)? = null

    private val io = Executors.newSingleThreadExecutor()
    private val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var key = ""
    private var token = 0
    private var downX = 0f
    private var downY = 0f
    private var fromTop = false

    private fun dp(v: Int) = Ui.dp(act, v)

    init {
        setBackgroundColor(Color.BLACK)
        isFillViewport = true
        isClickable = true
        col.setPadding(dp(20), dp(18), dp(20), dp(24))
        addView(col, LayoutParams(-1, -2))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; fromTop = scrollY == 0 }
            MotionEvent.ACTION_POINTER_DOWN -> fromTop = false
            MotionEvent.ACTION_UP -> {
                val dy = ev.rawY - downY
                if (fromTop && scrollY == 0 && dy > dp(60) && dy > abs(ev.rawX - downX) * 1.5f) {
                    // aby puštění prstu nespustilo tlačítko pod ním
                    val c = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(c)
                    c.recycle()
                    onClose?.invoke()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    fun release() {
        token++
        io.shutdownNow()
    }

    /** Zapomene načtené údaje (po úpravě souboru). */
    fun invalidateInfo() { key = "" }

    fun bind(uri: Uri, name: String, folder: String, size: Long, modified: Long, isVideo: Boolean, thumb: Bitmap?) {
        val k = "$uri|$name|$size"
        if (k == key || io.isShutdown) return
        key = k
        val t = ++token
        scrollTo(0, 0)
        io.execute {
            if (t != token) return@execute
            val info = runCatching { MediaDetails.load(act, uri, name, folder, size, modified, isVideo) }.getOrNull()
            act.runOnUiThread { if (t == token) { if (info != null) show(info, thumb, t) else col.removeAllViews() } }
        }
    }

    private fun text(s: String, sizeSp: Float, color: Int, bold: Boolean = false, top: Int = 0) = TextView(act).apply {
        text = s; textSize = sizeSp; setTextColor(color)
        if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    }

    private fun show(i: MediaInfo, thumb: Bitmap?, t: Int) {
        col.removeAllViews()
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(MediaDetails.dateText(i.date), 16f, Color.WHITE, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        head.addView(TextView(act).apply {
            text = "Upravit"; textSize = 16f; setTextColor(Ui.ACCENT)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(10), 0, dp(10))
            setOnClickListener { onEdit?.invoke(i) }
        })
        col.addView(head)
        col.addView(text(i.name, 14f, Ui.TEXT2, top = 2))
        col.addView(text(i.folder, 14f, Ui.TEXT2, top = 2))
        if (i.model.isNotEmpty()) col.addView(text(i.model, 15f, Color.WHITE, true, top = 18))
        val cs = Locale("cs", "CZ")
        val a = mutableListOf(String.format(cs, "%.2f MB", i.size / 1e6))
        if (i.width > 0) {
            a += "${i.width}×${i.height}"
            if (!i.isVideo) a += "${(i.width.toLong() * i.height / 1e6).roundToInt()} MPx"
        }
        if (i.durationMs > 0) { val s = i.durationMs / 1000; a += String.format(Locale.US, "%d:%02d", s / 60, s % 60) }
        col.addView(text(a.joinToString("   |   "), 14f, Ui.TEXT2, top = if (i.model.isEmpty()) 18 else 4))
        if (i.shot.isNotEmpty()) col.addView(text(i.shot.joinToString("   |   "), 14f, Ui.TEXT2, top = 4))
        if (i.lat != null && i.lon != null) addMap(i.lat, i.lon, thumb, t)
        else if (i.original) col.addView(text("Bez polohy", 14f, Ui.TEXT2, top = 18))
        else if (Originals.allowed(act)) col.addView(text("Polohu se nepodařilo načíst.", 14f, Ui.TEXT2, top = 18))
        else {
            col.addView(text("Polohu ve fotkách skrývá systém. Bez povolení se neukáže a nepřenese se ani na server.", 14f, Ui.TEXT2, top = 18))
            col.addView(TextView(act).apply {
                text = "Povolit"; textSize = 16f; setTextColor(Ui.ACCENT)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, dp(10), dp(20), dp(10))
                setOnClickListener { onAllow?.invoke() }
            })
        }
    }

    private fun addMap(lat: Double, lon: Double, thumb: Bitmap?, t: Int) {
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(act, Ui.SURFACE, 12)
            contentDescription = "Otevřít v Google Mapách"
            isFocusable = true
            setOnClickListener { MediaDetails.openMaps(act, lat, lon) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
        }
        Ui.clipRound(card, 12)
        val frame = FrameLayout(act).apply { visibility = View.GONE }
        val map = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(map, FrameLayout.LayoutParams(-1, dp(120)))
        frame.addView(TextView(act).apply {
            text = "© OpenStreetMap"; textSize = 10f; setTextColor(0xCCFFFFFF.toInt())
            setPadding(dp(8), 0, 0, dp(4))
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        card.addView(frame)
        val gpsText = MediaDetails.gpsText(lat, lon)
        val addr = text(gpsText, 14f, Color.WHITE).apply { setPadding(dp(12), dp(10), dp(12), dp(2)) }
        card.addView(addr)
        val sub = text("Otevřít v Google Mapách ↗", 13f, Ui.ACCENT).apply { setPadding(dp(12), 0, dp(12), dp(10)) }
        card.addView(sub)
        col.addView(card)

        val w = (resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(dp(200))
        io.execute {
            if (t != token) return@execute
            // adresa (služba telefonu); bez internetu zůstanou souřadnice
            val a = runCatching {
                @Suppress("DEPRECATION")
                Geocoder(act, Locale("cs", "CZ")).getFromLocation(lat, lon, 1)?.firstOrNull()?.getAddressLine(0)
            }.getOrNull()
            act.runOnUiThread {
                if (t == token && !a.isNullOrBlank()) { addr.text = a; sub.text = "$gpsText   ·   Google Mapy ↗" }
            }
            if (t != token) return@execute
            val b = runCatching { MapThumb.render(act, lat, lon, w, dp(120), thumb) }.getOrNull()
            act.runOnUiThread { if (t == token && b != null) { map.setImageBitmap(b); frame.visibility = View.VISIBLE } }
        }
    }
}

/** Okno Upravit: název, u JPEG i datum s časem a poloha. */
object DetailsEditor {
    @SuppressLint("SetTextI18n")
    fun open(act: Activity, i: MediaInfo, onSave: (MediaChange) -> Unit) {
        fun dp(v: Int) = Ui.dp(act, v)
        fun label(t: String) = TextView(act).apply { text = t; textSize = 13f; setTextColor(Ui.TEXT2); setPadding(0, dp(12), 0, 0) }
        val ext = i.name.substringAfterLast('.', "")
        val base = if (ext.isEmpty()) i.name else i.name.removeSuffix(".$ext")
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(4), dp(24), 0) }
        val name = EditText(act).apply { setText(base); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS }
        box.addView(label("Název")); box.addView(name)

        val cal = Calendar.getInstance().apply { timeInMillis = i.date }
        var dateChanged = false
        val gps = EditText(act).apply {
            if (i.lat != null && i.lon != null) setText(MediaDetails.gpsText(i.lat, i.lon))
            hint = "např. 50.08750, 14.42130"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val gpsOrig = gps.text.toString()
        if (i.exifEditable) {
            val date = Button(act).apply { isAllCaps = false; text = MediaDetails.dateText(cal.timeInMillis) }
            date.setOnClickListener {
                DatePickerDialog(act, { _, y, m, d ->
                    TimePickerDialog(act, { _, h, min ->
                        cal.set(y, m, d, h, min)
                        dateChanged = true
                        date.text = MediaDetails.dateText(cal.timeInMillis)
                    }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
                }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
            }
            box.addView(label("Datum a čas")); box.addView(date)
            box.addView(label("Poloha (šířka, délka; prázdné = odstranit)")); box.addView(gps)
            box.addView(TextView(act).apply {
                text = "V Google Mapách podrž prst na místě a zkopíruj souřadnice."
                textSize = 12f; setTextColor(Ui.TEXT2)
            })
        } else box.addView(label(if (i.jpeg) "Datum a polohu jde měnit až po povolení polohy ve fotkách." else "U tohoto souboru jde změnit jen název."))

        val dlg = AlertDialog.Builder(act).setTitle("Upravit").setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("Uložit", null).setNegativeButton("Zrušit", null).create()
        dlg.show()
        // vlastní obsluha: při chybě okno zůstane otevřené
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val nb = name.text.toString().replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().trimStart('.')
            if (nb.isEmpty()) { name.error = "Vyplň název"; return@setOnClickListener }
            var g: GpsChange? = null
            val gt = gps.text.toString().trim()
            if (i.exifEditable && gt != gpsOrig) {
                g = if (gt.isEmpty()) GpsChange(null, null) else {
                    val p = MediaDetails.parseGps(gt)
                    if (p == null) { gps.error = "Zadej dvě čísla s tečkou, např. 50.08750, 14.42130"; return@setOnClickListener }
                    GpsChange(p.first, p.second)
                }
            }
            val nn = if (nb == base) null else if (ext.isEmpty()) nb else "$nb.$ext"
            val nd = if (dateChanged) cal.timeInMillis / 1000 * 1000 else null
            dlg.dismiss()
            if (nn != null || nd != null || g != null) onSave(MediaChange(nn, nd, g))
        }
    }
}
