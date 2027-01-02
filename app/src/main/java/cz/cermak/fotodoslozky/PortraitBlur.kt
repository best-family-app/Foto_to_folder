package cz.cermak.fotodoslozky

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Softwarový portrét (záloha, když telefon neumí rozmazání pozadí přes CameraX Extensions):
 * ML Kit najde osobu, pozadí se rozmaže. Funguje hlavně u lidí.
 */
object PortraitBlur {

    private val segmenter by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
    }

    /** Kde je na fotce osoba (0…1). */
    class Mask(private val m: FloatArray, private val mw: Int, private val mh: Int) {
        /** Hodnoty pro řádek [y] obrázku [w] × [h] do [out] ([n] bodů přes celou šířku), okraje měkké. */
        fun row(y: Int, w: Int, h: Int, out: FloatArray, n: Int = w) {
            val fx = mw.toFloat() / n
            val my = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh - 1).toFloat())
            val y0 = my.toInt()
            val y1 = min(y0 + 1, mh - 1)
            val ty = my - y0
            for (x in 0 until n) {
                val mx = ((x + 0.5f) * fx - 0.5f).coerceIn(0f, (mw - 1).toFloat())
                val x0 = mx.toInt()
                val x1 = min(x0 + 1, mw - 1)
                val tx = mx - x0
                val a = (m[y0 * mw + x0] * (1 - tx) + m[y0 * mw + x1] * tx) * (1 - ty) +
                    (m[y1 * mw + x0] * (1 - tx) + m[y1 * mw + x1] * tx) * ty
                // smoothstep 0,3 … 0,7
                val t = ((a - 0.3f) / 0.4f).coerceIn(0f, 1f)
                out[x] = t * t * (3 - 2 * t)
            }
        }
    }

    /** Najde osobu na vzpřímené fotce; null = není tam. Volat mimo hlavní vlákno. */
    fun mask(src: Bitmap): Mask? {
        val scale = 512f / max(src.width, src.height)
        val sw = max(1, (src.width * scale).toInt())
        val sh = max(1, (src.height * scale).toInt())
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 30, TimeUnit.SECONDS)
        val mw = mask.width
        val mh = mask.height
        val buf = mask.buffer
        buf.rewind()
        val m = FloatArray(mw * mh)
        var person = 0
        for (i in m.indices) {
            val v = buf.float
            m[i] = v
            if (v > 0.5f) person++
        }
        if (small !== src) small.recycle()
        return if (person < m.size / 100) null else Mask(m, mw, mh)   // méně než 1 % = osoba nenalezena
    }

    /**
     * Vrátí nový obrázek s rozmazaným pozadím, nebo null, když na snímku není osoba.
     * [strength] 0 (bez rozmazání) … 7 (nejsilnější). Volat mimo hlavní vlákno.
     */
    fun apply(src: Bitmap, strength: Int): Bitmap? {
        val w = src.width
        val h = src.height
        val mask = mask(src) ?: return null
        if (strength <= 0) return src.copy(Bitmap.Config.ARGB_8888, true)

        // 2) rozmazané pozadí: zmenšit, rozmazat, zvětšit zpět
        val factor = 6 + strength.coerceIn(1, 7) * 3
        val tw = max(1, w / factor)
        val th = max(1, h / factor)
        val tiny = Bitmap.createScaledBitmap(src, tw, th, true)
        val px = IntArray(tw * th)
        tiny.getPixels(px, 0, tw, 0, 0, tw, th)
        repeat(3) { boxBlur(px, tw, th, 2) }
        val tinyBlur = Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888)
        tiny.recycle()
        val blurred = Bitmap.createScaledBitmap(tinyBlur, w, h, true)
        tinyBlur.recycle()

        // 3) složení po řádcích podle masky (měkký přechod na okrajích)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val brow = IntArray(w)
        val ks = FloatArray(w)
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            blurred.getPixels(brow, 0, w, 0, y, w, 1)
            mask.row(y, w, h, ks)
            for (x in 0 until w) {
                val k = ks[x]
                if (k >= 0.999f) continue
                val f = row[x]
                val b = brow[x]
                if (k <= 0.001f) {
                    row[x] = b
                    continue
                }
                val r = ((f shr 16 and 0xFF) * k + (b shr 16 and 0xFF) * (1 - k)).toInt()
                val g = ((f shr 8 and 0xFF) * k + (b shr 8 and 0xFF) * (1 - k)).toInt()
                val bl = ((f and 0xFF) * k + (b and 0xFF) * (1 - k)).toInt()
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        blurred.recycle()
        return out
    }

    /** Jednoduché rozmazání (vodorovně a svisle) v poli pixelů. */
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        val div = 2 * r + 1
        // vodorovně
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (k in -r..r) {
                    val c = px[y * w + (x + k).coerceIn(0, w - 1)]
                    sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
                }
                tmp[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
            }
        }
        // svisle
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (k in -r..r) {
                    val c = tmp[(y + k).coerceIn(0, h - 1) * w + x]
                    sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
                }
                px[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
            }
        }
    }
}
