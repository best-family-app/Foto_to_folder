package cz.cermak.fotodoslozky

/** Pořadí režimů ve spodním řádku a v panelu DALŠÍ (bez Androidu, aby šlo vyzkoušet zvlášť). */
object ModeOrder {
    /**
     * Přesune [m] do řádku nebo do panelu na místo [over] (null = na konec).
     * Plný řádek → výměna s [over]. Vrací nové pořadí, nebo null, když to nejde.
     */
    fun move(row: List<String>, more: List<String>, m: String, toRow: Boolean, over: String?, fixed: String, max: Int): Pair<List<String>, List<String>>? {
        val r = row.toMutableList(); val p = more.toMutableList()
        if (m == over) return row to more
        fun put(l: MutableList<String>, at: Int) { l.add(at.coerceIn(0, l.size), m) }
        if (toRow) {
            if (m in r) {
                val at = if (over in r) r.indexOf(over) else r.size - 1
                r.remove(m); put(r, at)
            } else {
                if (r.size >= max) {
                    if (over == null || over == fixed || over !in r) return null
                    val i = p.indexOf(m)
                    r[r.indexOf(over)] = m
                    p[i] = over
                } else {
                    p.remove(m)
                    put(r, if (over in r) r.indexOf(over) else r.size)
                }
            }
        } else {
            if (m in r) {
                if (m == fixed) return null
                r.remove(m)
                put(p, if (over in p) p.indexOf(over) else p.size)
            } else {
                val at = if (over in p) p.indexOf(over) else p.size - 1
                p.remove(m); put(p, at)
            }
        }
        return r to p
    }
}
