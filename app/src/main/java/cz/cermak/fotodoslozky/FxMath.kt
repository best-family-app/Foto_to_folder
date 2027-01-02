package cz.cermak.fotodoslozky

import kotlin.math.max
import kotlin.math.min

/** Barevné filtry a efekty portrétu – čisté výpočty nad body ARGB (bez Androidu). */
object FxMath {
    val FILTERS = listOf("Žádný", "Teplý", "Studený", "Živý", "Jemný", "Film", "Černobílý", "Sépie")

    const val BLUR = 0
    const val COLOR_POINT = 1
    const val HIGH_KEY = 2
    const val LOW_KEY = 3
    const val BACKDROP = 4
    val EFFECTS = listOf("Rozostření", "Barevný bod", "High-key", "Low-key", "Barevné pozadí")

    private val ID = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)

    /** Nejdřív [a], potom [b] (matice 4 × 5 jako android.graphics.ColorMatrix). */
    fun then(a: FloatArray, b: FloatArray): FloatArray {
        val o = FloatArray(20)
        for (r in 0..3) for (c in 0..4) {
            var s = if (c == 4) b[r * 5 + 4] else 0f
            for (k in 0..3) s += b[r * 5 + k] * a[k * 5 + c]
            o[r * 5 + c] = s
        }
        return o
    }

    fun saturation(s: Float): FloatArray {
        val r = 0.213f * (1 - s); val g = 0.715f * (1 - s); val b = 0.072f * (1 - s)
        return floatArrayOf(r + s, g, b, 0f, 0f, r, g + s, b, 0f, 0f, r, g, b + s, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
    }

    private fun contrast(c: Float, lift: Float = 0f): FloatArray {
        val t = 127.5f * (1 - c) + lift
        return floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f)
    }

    private fun gains(r: Float, g: Float, b: Float) =
        floatArrayOf(r, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, b, 0f, 0f, 0f, 0f, 0f, 1f, 0f)

    /** [temp], [con], [sat] = -5…5. Vrací null, když se nic nemění. */
    fun matrix(filter: Int, temp: Int, con: Int, sat: Int): FloatArray? {
        if (filter == 0 && temp == 0 && con == 0 && sat == 0) return null
        var m = when (filter) {
            1 -> then(gains(1.08f, 1.01f, 0.88f), saturation(1.08f))
            2 -> then(gains(0.92f, 1.0f, 1.1f), saturation(1.02f))
            3 -> then(saturation(1.35f), contrast(1.08f))
            4 -> then(saturation(0.85f), contrast(0.9f, 8f))
            5 -> then(then(saturation(0.8f), gains(1.05f, 1.0f, 0.92f)), contrast(0.92f, 6f))
            6 -> then(saturation(0f), contrast(1.1f))
            7 -> then(saturation(0f), gains(1.1f, 0.97f, 0.76f))
            else -> ID
        }
        if (temp != 0) m = then(m, gains(1 + temp * 0.03f, 1f, 1 - temp * 0.035f))
        if (sat != 0) m = then(m, saturation(1 + sat * (if (sat < 0) 0.2f else 0.14f)))
        if (con != 0) m = then(m, contrast(1 + con * 0.07f))
        return m
    }

    fun applyMatrix(px: IntArray, n: Int, m: FloatArray) {
        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16 and 255).toFloat(); val g = (c shr 8 and 255).toFloat(); val b = (c and 255).toFloat()
            px[i] = rgb(
                m[0] * r + m[1] * g + m[2] * b + m[4],
                m[5] * r + m[6] * g + m[7] * b + m[9],
                m[10] * r + m[11] * g + m[12] * b + m[14]
            )
        }
    }

    private fun rgb(r: Float, g: Float, b: Float): Int =
        (255 shl 24) or (clamp(r) shl 16) or (clamp(g) shl 8) or clamp(b)

    private fun clamp(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()

    private fun gray(c: Int) = (c shr 16 and 255) * 0.299f + (c shr 8 and 255) * 0.587f + (c and 255) * 0.114f

    /** Efekt portrétu na řádku [px]; [k] = kde je osoba (0…1), [v] = svislá poloha řádku 0…1, [back] = barva pozadí. */
    fun effectRow(px: IntArray, k: FloatArray, n: Int, effect: Int, v: Float, back: Int) {
        for (i in 0 until n) {
            val c = px[i]
            val a = k[i]
            val g = gray(c)
            when (effect) {
                COLOR_POINT -> {
                    if (a >= 0.999f) continue
                    px[i] = rgb(mix(g, c shr 16 and 255, a), mix(g, c shr 8 and 255, a), mix(g, c and 255, a))
                }
                HIGH_KEY -> {
                    val fg = 255f * pow075(min(1f, g / 255f * 1.08f))
                    val o = fg * a + (244f + g * 0.04f) * (1 - a)
                    px[i] = rgb(o, o, o)
                }
                LOW_KEY -> {
                    val x = g / 255f
                    val fg = 255f * min(1f, x * (0.55f + 0.55f * x) * 1.05f)
                    val o = fg * a + g * 0.03f * (1 - a)
                    px[i] = rgb(o, o, o)
                }
                BACKDROP -> {
                    // jemný přechod: nahoře světlejší
                    val l = 1.12f - 0.3f * v
                    px[i] = rgb(
                        (c shr 16 and 255) * a + (back shr 16 and 255) * l * (1 - a),
                        (c shr 8 and 255) * a + (back shr 8 and 255) * l * (1 - a),
                        (c and 255) * a + (back and 255) * l * (1 - a)
                    )
                }
            }
        }
    }

    private fun mix(g: Float, c: Int, a: Float) = g * (1 - a) + c * a
    private fun pow075(x: Float): Float { val s = kotlin.math.sqrt(x); return s * kotlin.math.sqrt(s) }

    /** Barva pozadí sladěná s oblečením: stejný odstín, tlumenější a středně světlá. */
    fun backdrop(r: Float, g: Float, b: Float): Int {
        val hi = max(r, max(g, b)); val lo = min(r, min(g, b))
        val d = hi - lo
        // téměř šedé oblečení → klidná modrošedá
        if (d < 14f) return rgb(120f, 138f, 158f)
        fun ch(c: Float) = 115f + (c - lo) / d * 62f
        return rgb(ch(r), ch(g), ch(b))
    }

    /** Barevné filtry jen v náhledu: černobílé efekty portrétu se dají naznačit živě. */
    fun previewMatrix(effect: Int, filter: FloatArray?): FloatArray? = when (effect) {
        HIGH_KEY -> then(then(ID, saturation(0f)), contrast(0.95f, 22f)).let { if (filter != null) then(it, filter) else it }
        LOW_KEY -> then(then(ID, saturation(0f)), contrast(1.15f, -22f)).let { if (filter != null) then(it, filter) else it }
        else -> filter
    }
}

/** Přenesení údajů EXIF do znovu zabaleného JPEG (bez knihoven). */
object ExifBytes {
    private fun segments(d: ByteArray): Pair<IntArray?, Int> {
        var i = 2
        var exif: IntArray? = null
        while (i + 4 <= d.size && d[i] == 0xFF.toByte()) {
            val m = d[i + 1].toInt() and 255
            if (m == 0xDA) break
            val len = ((d[i + 2].toInt() and 255) shl 8) or (d[i + 3].toInt() and 255)
            if (len < 2 || i + 2 + len > d.size) break
            if (m == 0xE1 && len > 16 && d[i + 4] == 'E'.code.toByte() && d[i + 5] == 'x'.code.toByte()) { exif = intArrayOf(i, 2 + len); break }
            i += 2 + len
        }
        return exif to i
    }

    /**
     * Vloží EXIF z [from] do [to]. Starý náhled se odpojí (nesouhlasil by s obrazem);
     * při [upright] se otočení nastaví na „normální“ a zapíšou se nové rozměry.
     */
    fun transplant(from: ByteArray, to: ByteArray, upright: Boolean, w: Int, h: Int): ByteArray = try {
        val seg = segments(from).first
        if (seg == null || to.size < 4) to else {
            val e = from.copyOfRange(seg[0], seg[0] + seg[1])
            patch(e, upright, w, h)
            val own = segments(to).first
            val rest = if (own == null) to.copyOfRange(2, to.size)
            else to.copyOfRange(2, own[0]) + to.copyOfRange(own[0] + own[1], to.size)
            byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + e + rest
        }
    } catch (t: Throwable) { to }

    private fun patch(e: ByteArray, upright: Boolean, w: Int, h: Int) {
        val t = 10   // FFE1 + délka + "Exif\0\0"
        val le = e[t] == 'I'.code.toByte()
        fun u8(i: Int) = e[t + i].toInt() and 255
        fun u16(i: Int) = if (le) u8(i) or (u8(i + 1) shl 8) else (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int) = if (le) u16(i) or (u16(i + 2) shl 16) else (u16(i) shl 16) or u16(i + 2)
        fun put(i: Int, v: Int, n: Int) { for (k in 0 until n) e[t + i + k] = (v shr (8 * (if (le) k else n - 1 - k))).toByte() }
        fun set(entry: Int, v: Int) { if (u16(entry + 2) == 3) { put(entry + 8, v, 2) } else put(entry + 8, v, 4) }
        val ifd0 = u32(4)
        val n = u16(ifd0)
        var sub = 0
        for (k in 0 until n) {
            val p = ifd0 + 2 + k * 12
            when (u16(p)) {
                0x0112 -> if (upright) set(p, 1)
                0x0100 -> if (upright) set(p, w)
                0x0101 -> if (upright) set(p, h)
                0x8769 -> sub = u32(p + 8)
            }
        }
        put(ifd0 + 2 + n * 12, 0, 4)   // odpojit IFD1 se starým náhledem
        if (upright && sub > 0) for (k in 0 until u16(sub)) {
            val p = sub + 2 + k * 12
            when (u16(p)) { 0xA002 -> set(p, w); 0xA003 -> set(p, h) }
        }
    }
}
