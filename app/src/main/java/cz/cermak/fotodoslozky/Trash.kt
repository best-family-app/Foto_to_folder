package cz.cermak.fotodoslozky

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.time.LocalDate

/**
 * Koš: skrytá složka „.kos“ uvnitř složky s fotkami. Soubor se do ní jen přesune (datum zůstává):
 * .kos/<den smazání>/<původní podsložka>/<původní název> – odkud byl a kdy se má odstranit je poznat ze samotné cesty.
 */
object Trash {
    const val DIR = ".kos"
    const val KEEP_DAYS = 30L

    data class Entry(
        val uri: Uri, val name: String, val dir: String, val size: Long, val modified: Long,
        val isVideo: Boolean, val box: String   // složka dne, např. 2027-01-02 nebo 2027-01-02_2
    )

    class Result(val moved: List<Pair<Entry, Uri>>, val failed: Int)

    /** Den smazání ze jména složky; cizí složka = null (té se koš nedotkne). */
    fun dayOf(box: String): Long? {
        if (!Regex("""\d{4}-\d{2}-\d{2}(_\d+)?""").matches(box)) return null
        return runCatching { LocalDate.parse(box.take(10)).toEpochDay() }.getOrNull()
    }

    /** Kolik dní zbývá do odstranění (0 = odstranit teď). */
    fun daysLeft(box: String, today: Long): Long? = dayOf(box)?.let { (KEEP_DAYS - (today - it)).coerceIn(0, KEEP_DAYS) }

    fun boxName(today: Long, n: Int): String = LocalDate.ofEpochDay(today).toString() + (if (n <= 1) "" else "_$n")

    /** Volný název: a.jpg → a_1.jpg, a_2.jpg… */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (taken("${base}_$n$ext")) n++
        return "${base}_$n$ext"
    }

    fun today(): Long = LocalDate.now().toEpochDay()

    private class Kid(val uri: Uri, val name: String, val mime: String, val size: Long, val modified: Long) {
        val isDir get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    /** Složky a jejich obsah načtené jednou pro celou akci. */
    private class Tree(val ctx: Context, val tree: Uri) {
        private val dirs = HashMap<String, Uri>()
        private val kids = HashMap<String, MutableMap<String, Kid>>()
        private val cr = ctx.contentResolver

        fun list(dir: Uri): List<Kid>? = runCatching {
            val q = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            cr.query(q, cols, null, null, null)?.use { c ->
                val out = ArrayList<Kid>()
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    out += Kid(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, c.getString(2) ?: "",
                        if (c.isNull(3)) 0L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4))
                }
                out
            }
        }.getOrNull()

        // úložiště telefonu nerozlišuje velká a malá písmena
        fun names(rel: String, dir: Uri): MutableMap<String, Kid> = kids.getOrPut(rel) {
            val l = list(dir) ?: throw IllegalStateException("složku nejde přečíst")
            l.associateByTo(HashMap()) { it.name.lowercase() }
        }

        /** Složka podle relativní cesty; chybějící případně vytvoří. */
        fun dir(rel: String, create: Boolean): Uri? {
            dirs[rel]?.let { return it }
            if (rel.isEmpty()) {
                return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)).also { dirs[rel] = it }
            }
            val up = rel.substringBeforeLast('/', "")
            val name = rel.substringAfterLast('/')
            val parent = dir(up, create) ?: return null
            val there = names(up, parent)
            val known = there[name.lowercase()]
            if (known != null) return if (known.isDir) known.uri.also { dirs[rel] = it } else null
            if (!create) return null
            val mime = DocumentsContract.Document.MIME_TYPE_DIR
            val made = DocumentsContract.createDocument(cr, parent, mime, name) ?: return null
            // úložiště mohlo název změnit → takovou složku nepoužívat
            val madeId = DocumentsContract.getDocumentId(made)
            val real = list(parent)?.firstOrNull { DocumentsContract.getDocumentId(it.uri) == madeId }?.name
            if (real != name) {
                if (list(made)?.isEmpty() == true) runCatching { DocumentsContract.deleteDocument(cr, made) }
                return null
            }
            there[name.lowercase()] = Kid(made, name, mime, 0, 0)
            dirs[rel] = made
            return made
        }

        /** Opravdový přesun (nikdy nekopíruje). Při obsazeném názvu v cíli přejmenuje. */
        fun move(uri: Uri, name: String, fromRel: String, toRel: String): Uri {
            val from = dir(fromRel, false) ?: throw IllegalStateException("původní složka nenalezena")
            val to = dir(toRel, true) ?: throw IllegalStateException("složku nejde vytvořit")
            val src = names(fromRel, from)
            val dst = names(toRel, to)
            val free = freeName(name) { n -> n.lowercase() in dst || (n != name && n.lowercase() in src) }
            var cur = uri
            if (free != name) cur = DocumentsContract.renameDocument(cr, cur, free) ?: throw IllegalStateException("přejmenování selhalo")
            val moved = runCatching { DocumentsContract.moveDocument(cr, cur, from, to) }.getOrNull() ?: run {
                if (free != name) runCatching { DocumentsContract.renameDocument(cr, cur, name) }
                throw IllegalStateException("přesun selhal")
            }
            src.remove(name.lowercase())
            dst[free.lowercase()] = Kid(moved, free, "", 0, 0)
            return moved
        }
    }

    private fun join(vararg p: String) = p.filter { it.isNotEmpty() }.joinToString("/")

    /** Přesune soubory do koše. Stav odeslání jde s nimi. Volat mimo hlavní vlákno. */
    fun put(ctx: Context, tree: Uri, items: List<SyncStore.Item>, progress: (Int) -> Unit = {}): Result {
        val t = Tree(ctx, tree)
        val day = today()
        val moved = ArrayList<Pair<Entry, Uri>>()
        var failed = 0
        for ((i, it) in items.withIndex()) {
            progress(i)
            try {
                // stejný název smazaný ten den už jednou → vedlejší složka dne, název se nemění
                var n = 1
                while (true) {
                    val rel = join(DIR, boxName(day, n), it.dir)
                    val d = t.dir(rel, false) ?: break
                    if (it.name.lowercase() !in t.names(rel, d)) break
                    n++
                }
                val box = boxName(day, n)
                val u = t.move(it.uri, it.name, it.dir, join(DIR, box, it.dir))
                moved += Entry(u, it.name, it.dir, it.size, it.modified, it.isVideo, box) to it.uri
            } catch (_: Exception) {
                failed++
            }
        }
        SyncStore.moveStates(ctx, moved.map { (e, old) -> old to e.uri })
        return Result(moved, failed)
    }

    /** Vrátí soubory do původních složek. */
    fun restore(ctx: Context, tree: Uri, list: List<Entry>, progress: (Int) -> Unit = {}): Result {
        val t = Tree(ctx, tree)
        val moved = ArrayList<Pair<Entry, Uri>>()
        var failed = 0
        for ((i, e) in list.withIndex()) {
            progress(i)
            try {
                moved += e to t.move(e.uri, e.name, join(DIR, e.box, e.dir), e.dir)
            } catch (_: Exception) {
                failed++
            }
        }
        SyncStore.moveStates(ctx, moved.map { (e, now) -> e.uri to now })
        tidy(ctx, tree)
        return Result(moved, failed)
    }

    /** Odstraní soubory natrvalo; vrací odstraněné. */
    fun remove(ctx: Context, tree: Uri, list: List<Entry>): List<Entry> {
        val gone = list.filter { runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, it.uri) }.getOrDefault(false) }
        tidy(ctx, tree)
        return gone
    }

    /** Obsah koše, nejnovější smazané první. Null = nejde přečíst. */
    fun list(ctx: Context, tree: Uri): List<Entry>? {
        val t = Tree(ctx, tree)
        val out = ArrayList<Entry>()
        var ok = true
        fun walk(dir: Uri, box: String, rel: String) {
            val kids = t.list(dir) ?: run { ok = false; return }
            for (k in kids) {
                if (k.isDir) walk(k.uri, box, join(rel, k.name))
                else out += Entry(k.uri, k.name, rel, k.size, k.modified, k.mime.startsWith("video/"), box)
            }
        }
        val root = try { t.dir(DIR, false) } catch (_: Exception) { return null } ?: return emptyList()
        for (b in t.list(root) ?: return null) if (b.isDir && dayOf(b.name) != null) walk(b.uri, b.name, "")
        if (!ok && out.isEmpty()) return null
        return out.sortedWith(compareByDescending<Entry> { dayOf(it.box) }.thenByDescending { it.modified })
    }

    /** Po 30 dnech odstranit. Vrací počet odstraněných souborů. */
    fun expire(ctx: Context, tree: Uri): Int {
        val now = today()
        val old = (list(ctx, tree) ?: return 0).filter { daysLeft(it.box, now) == 0L }
        return if (old.isEmpty()) 0 else remove(ctx, tree, old).size
    }

    /** Uklidí prázdné složky koše (nikdy nemaže složku, ve které něco je nebo kterou nejde přečíst). */
    private fun tidy(ctx: Context, tree: Uri) {
        val t = Tree(ctx, tree)
        fun clean(dir: Uri): Boolean {
            val kids = t.list(dir) ?: return false
            var empty = true
            for (k in kids) if (!k.isDir || !clean(k.uri)) empty = false
            return empty && runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, dir) }.getOrDefault(false)
        }
        runCatching { t.dir(DIR, false)?.let { clean(it) } }
    }
}
