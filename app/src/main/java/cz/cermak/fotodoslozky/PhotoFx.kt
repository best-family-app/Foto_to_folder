package cz.cermak.fotodoslozky

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Co se má s fotkou udělat po vyfocení (efekt portrétu, barvy, zrcadlení selfie). */
class FxSpec(val effect: Int, val matrix: FloatArray?, val mirror: Boolean) {
    val active get() = effect != FxMath.BLUR || matrix != null || mirror
}

object PhotoFx {
    class Result(val jpeg: ByteArray, /** false = efekt portrétu nešel použít, na fotce není osoba */ val person: Boolean)

    /** Upraví hotovou fotku; údaje EXIF (datum, poloha, kamera) zůstanou. Volat mimo hlavní vlákno. */
    fun process(jpeg: ByteArray, spec: FxSpec, quality: Int): Result {
        val o = ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = true })
            ?: throw IllegalStateException("fotku nejde načíst")
        // jen barvy: otočení může zůstat v EXIF; efekt a zrcadlení potřebují fotku „na nohou“
        val upright = spec.effect != FxMath.BLUR || spec.mirror
        if (upright && o > 1) bmp = turned(bmp, orientation(o))
        val (res, person) = render(bmp, spec)
        val out = ByteArrayOutputStream(jpeg.size)
        res.compress(Bitmap.CompressFormat.JPEG, quality, out)
        val w = res.width; val h = res.height
        res.recycle()
        return Result(ExifBytes.transplant(jpeg, out.toByteArray(), upright, w, h), person)
    }

    private fun orientation(o: Int) = Matrix().apply {
        when (o) {
            2 -> postScale(-1f, 1f)
            3 -> postRotate(180f)
            4 -> postScale(1f, -1f)
            5 -> { postRotate(90f); postScale(-1f, 1f) }
            6 -> postRotate(90f)
            7 -> { postRotate(270f); postScale(-1f, 1f) }
            8 -> postRotate(270f)
        }
    }

    private fun turned(b: Bitmap, m: Matrix): Bitmap {
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        if (r !== b) b.recycle()
        return r
    }

    /** Efekt, barvy a zrcadlení na vzpřímené fotce; vstup může být uvolněn. */
    fun render(src: Bitmap, spec: FxSpec): Pair<Bitmap, Boolean> {
        var b = src
        if (!b.isMutable || b.config != Bitmap.Config.ARGB_8888) {
            b = src.copy(Bitmap.Config.ARGB_8888, true)
            src.recycle()
        }
        val w = b.width; val h = b.height
        val mask = if (spec.effect != FxMath.BLUR) PortraitBlur.mask(b) else null
        val person = spec.effect == FxMath.BLUR || mask != null
        val back = if (mask != null && spec.effect == FxMath.BACKDROP) clothes(b, mask) else 0
        if (mask != null || spec.matrix != null) {
            val row = IntArray(w); val k = FloatArray(w)
            for (y in 0 until h) {
                b.getPixels(row, 0, w, 0, y, w, 1)
                if (mask != null) {
                    mask.row(y, w, h, k)
                    FxMath.effectRow(row, k, w, spec.effect, y.toFloat() / h, back)
                }
                spec.matrix?.let { FxMath.applyMatrix(row, w, it) }
                b.setPixels(row, 0, w, 0, y, w, 1)
            }
        }
        if (spec.mirror) b = turned(b, Matrix().apply { postScale(-1f, 1f) })
        return b to person
    }

    /** Průměrná barva oblečení = osoba ve spodní části fotky. */
    private fun clothes(b: Bitmap, m: PortraitBlur.Mask): Int {
        var r = 0f; var g = 0f; var bl = 0f; var c = 0
        val k = FloatArray(40)
        for (j in 0 until 30) {
            val y = (b.height * (0.6f + 0.38f * j / 30)).toInt()
            m.row(y, b.width, b.height, k, 40)
            for (i in 0 until 40) if (k[i] > 0.9f) {
                val p = b.getPixel(((i + 0.5f) / 40 * b.width).toInt(), y)
                r += p shr 16 and 255; g += p shr 8 and 255; bl += p and 255; c++
            }
        }
        return if (c == 0) FxMath.backdrop(0f, 0f, 0f) else FxMath.backdrop(r / c, g / c, bl / c)
    }
}
