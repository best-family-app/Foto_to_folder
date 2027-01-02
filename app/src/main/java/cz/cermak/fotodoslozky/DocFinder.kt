package cz.cermak.fotodoslozky

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pozná v malém snímku náhledu list papíru: světlá, málo barevná plocha zhruba tvaru čtyřúhelníku
 * na jiném podkladu a s něčím natištěným. Bez Androidu a bez knihoven.
 */
object DocFinder {
    /** [px] = ARGB w × h (stačí okolo 120 × 160). Vrací rohy x0,y0…x3,y3 jako podíl 0…1, nebo null. */
    fun find(px: IntArray, w: Int, h: Int): FloatArray? {
        val n = w * h
        val lum = IntArray(n)
        val v = IntArray(n)
        val hist = IntArray(256)
        for (i in 0 until n) {
            val c = px[i]
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val hi = max(r, max(g, b)); val lo = min(r, min(g, b))
            lum[i] = (r * 3 + g * 6 + b) / 10
            // papír je světlý a skoro bez barvy
            v[i] = (lum[i] - (hi - lo) / 2).coerceIn(0, 255)
            hist[v[i]]++
        }
        val t = otsu(hist, n)
        // potisk uvnitř papíru zacelit: bod patří k papíru, když je papír většina okolí
        val m = close(BooleanArray(n) { v[it] > t }, w, h)
        val comp = biggest(m, w, h) ?: return null
        val area = comp.size
        if (area < n * 0.10f || area > n * 0.88f) return null
        // list smí přes okraj záběru přesahovat jen jednou stranou (obrazovky a stěny sahají přes víc)
        var l = 0; var r = 0; var u = 0; var d = 0
        for (i in comp) {
            val x = i % w; val y = i / w
            if (x == 0) l++
            if (x == w - 1) r++
            if (y == 0) u++
            if (y == h - 1) d++
        }
        if (listOf(l > h * 0.15f, r > h * 0.15f, u > w * 0.15f, d > w * 0.15f).count { it } > 1) return null
        val hull = hull(comp, w)
        val ha = polyArea(hull)
        if (ha <= 0f || area / ha < 0.80f) return null
        val q = toQuad(hull) ?: return null
        val qa = polyArea(q)
        if (qa / ha < 0.82f || qa > n * 0.95f) return null
        // žádná strana nesmí být titěrná
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]
            if (kotlin.math.hypot(a[0] - b[0], a[1] - b[1]) < w * 0.15f) return null
        }
        // rozdíl proti okolí a potisk uvnitř
        val inside = BooleanArray(n); for (i in comp) inside[i] = true
        var si = 0L; var so = 0L; var ci = 0; var co = 0; var ink = 0; var deep = 0
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x
            if (inside[i]) {
                si += v[i]; ci++
                if (inside[i - 2] && inside[i + 2] && inside[i - 2 * w] && inside[i + 2 * w]) {
                    deep++
                    if (abs(lum[i] - lum[i + 1]) > 14 || abs(lum[i] - lum[i + w]) > 14) ink++
                }
            } else { so += v[i]; co++ }
        }
        if (ci == 0 || co == 0 || deep == 0) return null
        if (si / ci - so / co < 30) return null
        val share = ink.toFloat() / deep
        if (share < 0.02f || share > 0.6f) return null
        val o = FloatArray(8)
        for (i in 0 until 4) { o[2 * i] = (q[i][0] + 0.5f) / w; o[2 * i + 1] = (q[i][1] + 0.5f) / h }
        return o
    }

    private fun otsu(h: IntArray, n: Int): Int {
        var sum = 0.0
        for (i in 0..255) sum += i.toDouble() * h[i]
        var wb = 0; var sb = 0.0; var best = -1.0; var t = 128
        for (i in 0..255) {
            wb += h[i]
            if (wb == 0) continue
            val wf = n - wb
            if (wf == 0) break
            sb += i.toDouble() * h[i]
            val d = sb / wb - (sum - sb) / wf
            val s = wb.toDouble() * wf * d * d
            if (s > best) { best = s; t = i }
        }
        return t
    }

    private fun close(a: BooleanArray, w: Int, h: Int): BooleanArray {
        // většina v okně 7 × 7 přes součtovou tabulku
        val s = IntArray((w + 1) * (h + 1))
        for (y in 0 until h) for (x in 0 until w)
            s[(y + 1) * (w + 1) + x + 1] = s[y * (w + 1) + x + 1] + s[(y + 1) * (w + 1) + x] - s[y * (w + 1) + x] + (if (a[y * w + x]) 1 else 0)
        val r = 3
        return BooleanArray(w * h) { i ->
            val x = i % w; val y = i / w
            val x0 = max(0, x - r); val x1 = min(w, x + r + 1); val y0 = max(0, y - r); val y1 = min(h, y + r + 1)
            val c = s[y1 * (w + 1) + x1] - s[y0 * (w + 1) + x1] - s[y1 * (w + 1) + x0] + s[y0 * (w + 1) + x0]
            c * 2 > (x1 - x0) * (y1 - y0)
        }
    }

    private fun biggest(m: BooleanArray, w: Int, h: Int): IntArray? {
        val seen = BooleanArray(m.size)
        val st = IntArray(m.size)
        var best: IntArray? = null
        for (s in m.indices) {
            if (!m[s] || seen[s]) continue
            var head = 0; var tail = 0
            st[tail++] = s; seen[s] = true
            while (head < tail) {
                val i = st[head++]
                val x = i % w
                if (x > 0 && m[i - 1] && !seen[i - 1]) { seen[i - 1] = true; st[tail++] = i - 1 }
                if (x < w - 1 && m[i + 1] && !seen[i + 1]) { seen[i + 1] = true; st[tail++] = i + 1 }
                if (i >= w && m[i - w] && !seen[i - w]) { seen[i - w] = true; st[tail++] = i - w }
                if (i < w * (h - 1) && m[i + w] && !seen[i + w]) { seen[i + w] = true; st[tail++] = i + w }
            }
            if (best == null || tail > best.size) best = st.copyOf(tail)
        }
        // díry po větším potisku (logo) doplnit po řádcích
        val b = best ?: return null
        val lo = IntArray(h) { w }; val hi = IntArray(h) { -1 }
        for (i in b) { val y = i / w; val x = i % w; if (x < lo[y]) lo[y] = x; if (x > hi[y]) hi[y] = x }
        val out = ArrayList<Int>(b.size)
        for (y in 0 until h) for (x in lo[y]..hi[y]) out += y * w + x
        return out.toIntArray()
    }

    private fun hull(c: IntArray, w: Int): List<FloatArray> {
        val p = c.map { floatArrayOf((it % w).toFloat(), (it / w).toFloat()) }.sortedWith(compareBy({ it[0] }, { it[1] }))
        fun cross(o: FloatArray, a: FloatArray, b: FloatArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        fun half(q: List<FloatArray>): MutableList<FloatArray> {
            val r = ArrayList<FloatArray>()
            for (a in q) {
                while (r.size >= 2 && cross(r[r.size - 2], r[r.size - 1], a) <= 0) r.removeAt(r.size - 1)
                r += a
            }
            r.removeAt(r.size - 1)
            return r
        }
        return half(p) + half(p.reversed())
    }

    private fun polyArea(p: List<FloatArray>): Float {
        var s = 0f
        for (i in p.indices) { val a = p[i]; val b = p[(i + 1) % p.size]; s += a[0] * b[1] - b[0] * a[1] }
        return abs(s) / 2
    }

    /** Postupně vypouští nejméně důležité vrcholy, až zbudou čtyři. */
    private fun toQuad(h: List<FloatArray>): List<FloatArray>? {
        val p = h.toMutableList()
        while (p.size > 4) {
            var bi = 0; var ba = Float.MAX_VALUE
            for (i in p.indices) {
                val a = polyArea(listOf(p[(i + p.size - 1) % p.size], p[i], p[(i + 1) % p.size]))
                if (a < ba) { ba = a; bi = i }
            }
            p.removeAt(bi)
        }
        return if (p.size == 4) p else null
    }
}
