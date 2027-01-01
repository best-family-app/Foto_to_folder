package cz.cermak.fotodoslozky

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Zmenšený černobílý snímek náhledu. */
class Gray(val w: Int, val h: Int, val px: FloatArray) {
    fun at(x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, w - 1.001f)
        val cy = y.coerceIn(0f, h - 1.001f)
        val x0 = cx.toInt(); val y0 = cy.toInt()
        val fx = cx - x0; val fy = cy - y0
        val i = y0 * w + x0
        val a = px[i] + (px[i + 1] - px[i]) * fx
        val b = px[i + w] + (px[i + w + 1] - px[i + w]) * fx
        return a + (b - a) * fy
    }

    /** Lehce rozostřený snímek – potlačí šum při slabém světle. */
    fun soft(): Gray {
        val t = FloatArray(px.size); val o = FloatArray(px.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w
            t[i + x] = (px[i + max(x - 1, 0)] + 2 * px[i + x] + px[i + min(x + 1, w - 1)]) / 4
        }
        for (y in 0 until h) for (x in 0 until w) {
            o[y * w + x] = (t[max(y - 1, 0) * w + x] + 2 * t[y * w + x] + t[min(y + 1, h - 1) * w + x]) / 4
        }
        return Gray(w, h, o)
    }
}

/**
 * Sledování místa v obraze porovnáváním výřezu (normalizovaná korelace – nevadí jí změna jasu).
 * Bez Androidu a bez knihoven; volá se z jednoho vlákna.
 */
class PatchTracker {
    enum class State { TRACKING, SEARCHING, LOST }

    /** Poloha středu a zvětšení proti začátku (v bodech zmenšeného snímku). */
    var x = 0f; private set
    var y = 0f; private set
    var scale = 1f; private set
    var score = 0f; private set

    private var step = 2
    private var n = 0
    private var first = FloatArray(0)    // výřez ze začátku – proti ujíždění
    private var last = FloatArray(0)     // průběžně obnovovaný výřez
    private var vx = 0f
    private var vy = 0f
    private var misses = 0
    private var age = 0

    /** Začne sledovat místo; false = není tam nic, čeho by se šlo chytit. */
    fun start(g: Gray, px: Float, py: Float): Boolean {
        x = px; y = py; scale = 1f; vx = 0f; vy = 0f; misses = 0; score = 1f; age = 0
        // na hladké ploše vzít i širší okolí
        for (h in HALVES) {
            step = if (h <= 28) 2 else h / 12
            n = 2 * (h / step) + 1
            first = sample(g, x, y, 1f)
            if (norm(first) >= MIN_CONTRAST && distinct(g)) { last = first.copyOf(); return true }
        }
        return false
    }

    /** [zoom] = poměr přiblížení proti minulému snímku. */
    fun update(g: Gray, zoom: Float = 1f): State {
        if (zoom != 1f) {
            x = g.w / 2f + (x - g.w / 2f) * zoom
            y = g.h / 2f + (y - g.h / 2f) * zoom
            scale = (scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
        }
        val s: Float
        val best = FloatArray(4)
        if (misses == 0) {
            coarse(g, x + vx, y + vy, RADIUS, 2, best)
            if (best[3] < GOOD) coarse(g, x, y, RADIUS * 2, 3, best, keep = true)
        } else {
            coarse(g, g.w / 2f, g.h / 2f, max(g.w, g.h) / 2, 3, best)
        }
        refine(g, last, best)
        s = best[3]
        // hned na začátku slabá shoda = ve výřezu je hlavně šum, nemá cenu pokračovat
        if (age++ < 4 && s < EARLY) return State.LOST
        val need = if (misses == 0) KEEP else FOUND
        if (s < need || best[0] < 0 || best[1] < 0 || best[0] > g.w || best[1] > g.h) {
            score = s
            vx = 0f; vy = 0f
            misses++
            return if (misses > MAX_MISSES) State.LOST else State.SEARCHING
        }
        // zpřesnit podle původního výřezu, pokud je ještě podobný
        val fix = floatArrayOf(best[0], best[1], best[2], ncc(first, sample(g, best[0], best[1], best[2])))
        refine(g, first, fix)
        val p = if (fix[3] > ANCHOR && abs(fix[0] - best[0]) <= 3f && abs(fix[1] - best[1]) <= 3f) fix else best
        if (misses == 0) {
            vx = (p[0] - x) * 0.7f; vy = (p[1] - y) * 0.7f
        }
        misses = 0
        x = p[0]; y = p[1]; scale = p[2].coerceIn(MIN_SCALE, MAX_SCALE); score = s
        if (s > RENEW) last = sample(g, x, y, scale)
        return State.TRACKING
    }

    /** Liší se výřez od svého okolí všemi směry? Jednolitá plocha nebo rovná hrana ne – po té by sledování klouzalo. */
    private fun distinct(g: Gray): Boolean {
        val d = 3f * step
        var m = -1f
        for ((dx, dy) in listOf(1f to 0f, 0f to 1f, .7f to .7f, .7f to -.7f, .92f to .38f, .38f to .92f, .92f to -.38f, .38f to -.92f)) {
            m = max(m, ncc(first, sample(g, x + dx * d, y + dy * d, 1f)))
            m = max(m, ncc(first, sample(g, x - dx * d, y - dy * d, 1f)))
        }
        return m < MAX_SELF
    }

    private fun sample(g: Gray, cx: Float, cy: Float, s: Float): FloatArray {
        val out = FloatArray(n * n)
        var k = 0
        val r = (n / 2) * step
        for (j in 0 until n) {
            val py = cy + (j * step - r) * s
            for (i in 0 until n) {
                val px = cx + (i * step - r) * s
                // mimo obraz = neznámo
                out[k++] = if (px < 0 || py < 0 || px > g.w - 1 || py > g.h - 1) Float.NaN else g.at(px, py)
            }
        }
        return out
    }

    /** Průměrná odchylka od střední hodnoty (kontrast výřezu, 0–255). */
    private fun norm(a: FloatArray): Float {
        val v = a.filter { !it.isNaN() }
        if (v.size < a.size / 3) return 0f
        val m = v.average().toFloat()
        return sqrt(v.sumOf { ((it - m) * (it - m)).toDouble() } / v.size).toFloat()
    }

    /** Podobnost dvou výřezů –1…1; počítá se jen z části, která je v obou vidět. */
    private fun ncc(a: FloatArray, b: FloatArray): Float {
        var ma = 0f; var mb = 0f; var c = 0
        for (i in a.indices) {
            val u = a[i]; val v = b[i]
            if (u.isNaN() || v.isNaN()) continue
            ma += u; mb += v; c++
        }
        if (c < a.size * 0.3f) return -1f
        ma /= c; mb /= c
        var ab = 0f; var aa = 0f; var bb = 0f
        for (i in a.indices) {
            if (a[i].isNaN() || b[i].isNaN()) continue
            val u = a[i] - ma; val v = b[i] - mb
            ab += u * v; aa += u * u; bb += v * v
        }
        return if (aa < 1f || bb < 1f) 0f else ab / sqrt(aa * bb)
    }

    private fun coarse(g: Gray, cx: Float, cy: Float, r: Int, step: Int, best: FloatArray, keep: Boolean = false) {
        if (!keep) { best[0] = cx; best[1] = cy; best[2] = scale; best[3] = -1f }
        var dy = -r
        while (dy <= r) {
            val py = cy + dy
            if (py >= 0 && py <= g.h) {
                var dx = -r
                while (dx <= r) {
                    val px = cx + dx
                    if (px >= 0 && px <= g.w) {
                        val s = ncc(last, sample(g, px, py, scale))
                        if (s > best[3]) { best[0] = px; best[1] = py; best[3] = s }
                    }
                    dx += step
                }
            }
            dy += step
        }
    }

    /** Doladí polohu na zlomky bodu a velikost. */
    private fun refine(g: Gray, t: FloatArray, b: FloatArray) {
        for (st in STEPS) {
            var moved = true
            var guard = 0
            while (moved && guard++ < 6) {
                moved = false
                val ox = b[0]; val oy = b[1]; val os = b[2]
                fun tryAt(px: Float, py: Float, ps: Float) {
                    val s = ncc(t, sample(g, px, py, ps))
                    if (s > b[3] + 1e-4f) { b[0] = px; b[1] = py; b[2] = ps; b[3] = s; moved = true }
                }
                for (j in -1..1) for (i in -1..1) if (i != 0 || j != 0) tryAt(ox + i * st, oy + j * st, os)
                tryAt(b[0], b[1], min(os * (1 + 0.04f * st), MAX_SCALE))
                tryAt(b[0], b[1], max(os / (1 + 0.04f * st), MIN_SCALE))
            }
        }
    }

    companion object {
        private val HALVES = intArrayOf(14, 20, 28, 42, 60)
        private val STEPS = floatArrayOf(1f, 0.5f, 0.25f)
        private const val MIN_CONTRAST = 3f
        private const val MAX_SELF = 0.9f
        private const val EARLY = 0.8f
        private const val RADIUS = 14
        private const val GOOD = 0.8f
        private const val KEEP = 0.6f
        private const val FOUND = 0.75f
        private const val ANCHOR = 0.7f
        private const val RENEW = 0.8f
        private const val MAX_MISSES = 45   // asi 3 s
        const val MIN_SCALE = 0.35f
        const val MAX_SCALE = 3f
    }
}
