package cz.cermak.fotodoslozky

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.apache.commons.imaging.Imaging
import org.apache.commons.imaging.formats.jpeg.JpegImageMetadata
import org.apache.commons.imaging.formats.jpeg.exif.ExifRewriter
import org.apache.commons.imaging.formats.tiff.JpegImageData
import org.apache.commons.imaging.formats.tiff.constants.TiffDirectoryConstants
import org.apache.commons.imaging.formats.tiff.constants.TiffTagConstants
import org.apache.commons.imaging.formats.tiff.write.TiffOutputDirectory
import org.apache.commons.imaging.formats.tiff.write.TiffOutputSet

/**
 * Vložený náhled (EXIF miniatura, IFD1) do JPEG – stejně jako fotoaparát Samsungu.
 * Obrazová data fotky se nemění (mění se jen hlavička EXIF). Při jakékoli chybě nebo
 * neúspěšné kontrole se vrátí původní bajty beze změny – fotka se nikdy nepoškodí.
 */
object JpegThumb {
    private const val MAX_SIDE = 512             // jako fotoaparát Samsungu (512 × 384)
    private const val MAX_BYTES = 60_000          // segment EXIF má limit 64 kB
    private val IFD1 = TiffDirectoryConstants.DIRECTORY_TYPE_ROOT + 1   // IFD1 = adresář s náhledem

    fun add(jpeg: ByteArray): ByteArray = try {
        addOrNull(jpeg) ?: jpeg
    } catch (t: Throwable) {
        jpeg
    }

    private fun addOrNull(jpeg: ByteArray): ByteArray? {
        // náhled už fotka má (kamera ho vložila sama) → nic neměnit
        if (android.media.ExifInterface(ByteArrayInputStream(jpeg)).hasThumbnail()) return null
        val thumb = makeThumb(jpeg) ?: return null

        val exif = (Imaging.getMetadata(jpeg) as? JpegImageMetadata)?.exif
        val set = exif?.outputSet ?: TiffOutputSet()
        set.getOrCreateRootDirectory()
        if (set.findDirectory(IFD1) != null) return null
        val dir = TiffOutputDirectory(IFD1, set.byteOrder)
        dir.add(TiffTagConstants.TIFF_TAG_COMPRESSION, 6.toShort())   // 6 = JPEG
        dir.setJpegImageData(JpegImageData(0, thumb.size, thumb))
        set.addDirectory(dir)

        val out = ByteArrayOutputStream(jpeg.size + thumb.size + 8192)
        ExifRewriter().updateExifMetadataLossless(jpeg, out, set)
        val res = out.toByteArray()

        // kontrola: náhled je čitelný a obrazová data jsou bajt po bajtu stejná
        if (!android.media.ExifInterface(ByteArrayInputStream(res)).hasThumbnail()) return null
        if (!sameImageData(jpeg, res)) return null
        return res
    }

    /** Zmenšenina fotky (delší strana 512 px) jako JPEG, bez otočení – stejně jako fotka (orientace platí pro obojí). */
    private fun makeThumb(jpeg: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= MAX_SIDE) sample *= 2
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val scale = MAX_SIDE.toFloat() / maxOf(src.width, src.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(
            src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true
        ) else src
        if (bmp !== src) src.recycle()
        try {
            for (q in intArrayOf(85, 70, 55)) {
                val o = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, q, o)
                if (o.size() <= MAX_BYTES) return o.toByteArray()
            }
            return null
        } finally {
            bmp.recycle()
        }
    }

    /** Obrazová data (od značky SOS do konce) musí zůstat beze změny. */
    private fun sameImageData(a: ByteArray, b: ByteArray): Boolean {
        val sa = sosOffset(a)
        val sb = sosOffset(b)
        if (sa < 0 || sb < 0) return false
        if (a.size - sa != b.size - sb) return false
        for (i in 0 until a.size - sa) if (a[sa + i] != b[sb + i]) return false
        return true
    }

    private fun sosOffset(d: ByteArray): Int {
        if (d.size < 4 || d[0] != 0xFF.toByte() || d[1] != 0xD8.toByte()) return -1
        var i = 2
        while (i + 4 <= d.size) {
            if (d[i] != 0xFF.toByte()) return -1
            val m = d[i + 1].toInt() and 0xFF
            if (m == 0xFF) { i++; continue }            // výplňový bajt
            if (m == 0xDA) return i
            val len = ((d[i + 2].toInt() and 0xFF) shl 8) or (d[i + 3].toInt() and 0xFF)
            if (len < 2) return -1
            i += 2 + len
        }
        return -1
    }
}
