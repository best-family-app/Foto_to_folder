package cz.cermak.fotodoslozky

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Skládání panoramatu ze snímků náhledu při otáčení telefonem do strany.
 * Posun se hledá porovnáním překryvu s posledním vloženým snímkem; vkládá se vždy část od středu
 * (nejméně zkreslená) s měkkým přechodem. Bez Androidu a bez knihoven.
 */
class PanoStitcher(private val w: Int, private val h: Int, private val maxW: Int) {
    enum class State { WAIT, ADDED, LOST, FULL }

    private class Small(val w: Int, val h: Int, val px: FloatArray)
    private class Key(val mid: Small, val low: Small)

    private val mid = max(2, (w / 360f).roundToInt())
    private var key: Key? = null
    private var first: IntArray? = null
    private var canvas: IntArray? = null
    /** Směr: 1 = doprava, -1 = doleva, 0 = ještě neznámý. */
    var dir = 0; private set
    private var x = 0f
    private var y = 0f
    private var left = 0
    private var right = 0
    private var top = 0
    private var bottom = h
    /** Aktuální svislá odchylka proti začátku (podíl výšky, kladná = telefon je moc nízko). */
    val drift get() = y / h
    val length get() = right - left
    val progress get() = ((length - w).toFloat() / (maxW - w)).coerceIn(0f, 1f)

    private fun shrink(src: IntArray, sw: Int, sh: Int, f: Int): Small {
        val nw = sw / f; val nh = sh / f
        val o = FloatArray(nw * nh)
        for (j in 0 until nh) for (i in 0 until nw) {
            var s = 0f
            var c = 0
            var yy = j * f
            while (yy < j * f + f) {
                var xx = i * f
                while (xx < i * f + f) {
                    val p = src[yy * sw + xx]
                    s += (p shr 16 and 255) * 0.3f + (p shr 8 and 255) * 0.59f + (p and 255) * 0.11f
                    c++; xx += 2
                }
                yy += 2
            }
            o[j * nw + i] = s / c
        }
        return Small(nw, nh, o)
    }

    private fun shrink(g: Small, f: Int): Small {
        val nw = g.w / f; val nh = g.h / f
        return Small(nw, nh, FloatArray(nw * nh) { k ->
            var s = 0f
            for (b in 0 until f) for (a in 0 until f) s += g.px[(k / nw * f + b) * g.w + k % nw * f + a]
            s / (f * f)
        })
    }

    /** Shoda nového snímku posunutého o dx, dy: new(x, y) ≈ key(x + dx, y + dy). */
    private fun ncc(k: Small, n: Small, dx: Int, dy: Int, step: Int): Float {
        val x0 = max(0, -dx); val x1 = min(k.w, k.w - dx)
        // okraje nahoře a dole jsou nejvíc zkreslené
        val m = k.h / 8
        val y0 = max(m, m - dy); val y1 = min(k.h - m, k.h - m - dy)
        if (x1 - x0 < k.w / 3 || y1 - y0 < k.h / 3) return -1f
        var c = 0; var sa = 0f; var sb = 0f; var aa = 0f; var bb = 0f; var ab = 0f
        var j = y0
        while (j < y1) {
            var i = x0
            while (i < x1) {
                val a = k.px[(j + dy) * k.w + i + dx] - 128f
                val b = n.px[j * n.w + i] - 128f
                sa += a; sb += b; aa += a * a; bb += b * b; ab += a * b; c++
                i += step
            }
            j += step
        }
        val va = aa - sa * sa / c; val vb = bb - sb * sb / c
        if (va < c * 2f || vb < c * 2f) return 0f
        return (ab - sa * sb / c) / sqrt(va * vb)
    }

    /** Přidá snímek (ARGB, w × h, už ve směru scény). */
    fun add(f: IntArray): State {
        val m = shrink(f, w, h, mid)
        val cur = Key(m, shrink(m, 4))
        val k = key
        if (k == null) {
            key = cur
            first = f.copyOf()
            right = w
            return State.ADDED
        }
        // hrubě na malém snímku
        var bx = 0; var by = 0; var bs = -2f
        val rx = (cur.low.w * 0.6f).toInt(); val ry = max(3, cur.low.h / 8)
        for (dy in -ry..ry) for (dx in -rx..rx) {
            if (dir != 0 && dx * dir < -3) continue
            val s = ncc(k.low, cur.low, dx, dy, 2)
            if (s > bs) { bs = s; bx = dx; by = dy }
        }
        if (bs < 0.55f) return State.LOST
        // přesně na středním snímku
        var fx = bx * 4; var fy = by * 4; var fs = -2f
        for (dy in by * 4 - 4..by * 4 + 4) for (dx in bx * 4 - 4..bx * 4 + 4) {
            val s = ncc(k.mid, cur.mid, dx, dy, 3)
            if (s > fs) { fs = s; fx = dx; fy = dy }
        }
        if (fs < 0.6f) return State.LOST
        fun peak(a: Float, b: Float, c: Float): Float { val d = a - 2 * b + c; return if (abs(d) < 1e-6f) 0f else (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f) }
        val sx = (fx + peak(ncc(k.mid, cur.mid, fx - 1, fy, 3), fs, ncc(k.mid, cur.mid, fx + 1, fy, 3))) * mid
        val sy = (fy + peak(ncc(k.mid, cur.mid, fx, fy - 1, 3), fs, ncc(k.mid, cur.mid, fx, fy + 1, 3))) * mid
        if (abs(sx) < w * 0.06f) return State.WAIT
        if (dir == 0) {
            dir = if (sx > 0) 1 else -1
            val c = IntArray(maxW * h)
            val x0 = if (dir > 0) 0 else maxW - w
            val ff = first!!
            for (r in 0 until h) System.arraycopy(ff, r * w, c, r * maxW + x0, w)
            canvas = c
            first = null
            x = x0.toFloat(); left = x0; right = x0 + w
        }
        if (sx * dir <= 0) return State.WAIT
        val nx = x + sx
        if (nx < 0 || nx + w > maxW) return State.FULL
        paste(f, x.roundToInt() + w / 2, nx.roundToInt(), (y + sy).roundToInt())
        x = nx; y += sy
        left = min(left, nx.roundToInt()); right = max(right, nx.roundToInt() + w)
        top = max(top, y.roundToInt()); bottom = min(bottom, y.roundToInt() + h)
        key = cur
        return State.ADDED
    }

    private fun paste(f: IntArray, seam: Int, ox: Int, oy: Int) {
        val c = canvas!!
        val fe = max(8, w / 40)
        val from = if (dir > 0) seam - fe else ox
        val to = if (dir > 0) ox + w else seam + fe
        for (r in 0 until h) {
            val yy = r + oy
            if (yy < 0 || yy >= h) continue
            for (cx in max(from, ox)until min(to, ox + w)) {
                val p = f[r * w + cx - ox]
                val i = yy * maxW + cx
                val d = if (dir > 0) cx - (seam - fe) else seam + fe - 1 - cx
                val old = c[i]
                if (d >= 2 * fe || old == 0) { c[i] = p; continue }
                val a = (d + 0.5f) / (2 * fe)
                fun ch(s: Int) = ((p shr s and 255) * a + (old shr s and 255) * (1 - a) + 0.5f).toInt()
                c[i] = (255 shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
    }

    class Result(val w: Int, val h: Int, val px: IntArray)

    /** Hotové panorama oříznuté na společnou výšku; null = telefon se neotočil. */
    fun finish(): Result? {
        val c = canvas ?: return null
        val rw = right - left; val rh = bottom - top
        if (rw < w * 1.15f || rh < h / 3) return null
        val o = IntArray(rw * rh)
        for (r in 0 until rh) System.arraycopy(c, (r + top) * maxW + left, o, r * rw, rw)
        canvas = null
        return Result(rw, rh, o)
    }
}
