package cz.cermak.fotodoslozky

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs

/**
 * Opravdový přesun souboru v telefonu: mění se jen zařazení do složky, obsah ani datum ne.
 * Nikdy nekopíruje – když přesun nejde (jiné úložiště), soubor zůstane, kde je.
 */
object FileMover {
    class Moved(val from: File, val to: File)
    class Result(val moved: List<Moved>, /** název souboru → důvod */ val failed: List<Pair<String, String>>)

    /** Id složky ze systémového výběru („primary:Pictures/Foto“) → cesta; null = složka není v paměti telefonu. */
    fun pathOf(docId: String, primary: String): String? {
        if (docId.startsWith("raw:")) return docId.substring(4)
        val i = docId.indexOf(':')
        if (i <= 0) return null
        val vol = docId.substring(0, i)
        val rel = docId.substring(i + 1).trim('/')
        val root = when {
            vol == "primary" -> primary
            vol == "home" -> "$primary/Documents"
            Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}").matches(vol) -> "/storage/$vol"
            else -> return null
        }
        return if (rel.isEmpty()) root else "$root/$rel"
    }

    private fun free(dir: File, name: String): File {
        var f = File(dir, name)
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        var n = 1
        while (f.exists()) f = File(dir, if (ext.isEmpty() || base.isEmpty()) "$name ($n)" else "$base ($n).$ext").also { n++ }
        return f
    }

    private fun one(src: File, dst: File) {
        val time = src.lastModified()
        val size = src.length()
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            throw IllegalStateException("je na jiném úložišti (paměťová karta)")
        }
        if (!dst.exists() || dst.length() != size) throw IllegalStateException("přesun se nepovedlo ověřit")
        // datum se přesunem nemění; kdyby ho úložiště přepsalo, vrátit původní
        if (time > 0 && abs(dst.lastModified() - time) > 2000) dst.setLastModified(time)
    }

    /** [dirOf] = cílová složka pro soubor (kvůli třídění podle data). */
    fun move(files: List<File>, dirOf: (File) -> File, progress: (Int) -> Unit = {}): Result {
        val ok = ArrayList<Moved>(); val bad = ArrayList<Pair<String, String>>()
        files.forEachIndexed { i, f ->
            progress(i)
            try {
                if (!f.isFile) throw IllegalStateException("soubor už tu není")
                val dir = dirOf(f)
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("složku nejde vytvořit")
                if (f.parentFile?.canonicalPath == dir.canonicalPath) throw IllegalStateException("už v této složce je")
                val to = free(dir, f.name)
                one(f, to)
                ok += Moved(f, to)
            } catch (e: Exception) {
                bad += f.name to (e.message ?: e.javaClass.simpleName)
            }
        }
        return Result(ok, bad)
    }

    /** Vrátí přesunuté soubory zpět pod původní název. */
    fun undo(list: List<Moved>): Result {
        val ok = ArrayList<Moved>(); val bad = ArrayList<Pair<String, String>>()
        for (m in list) try {
            if (!m.to.isFile) throw IllegalStateException("soubor už tu není")
            val dir = m.from.parentFile ?: throw IllegalStateException("původní složka chybí")
            if (!dir.isDirectory) dir.mkdirs()
            val back = free(dir, m.from.name)
            one(m.to, back)
            ok += Moved(m.to, back)
        } catch (e: Exception) {
            bad += m.to.name to (e.message ?: e.javaClass.simpleName)
        }
        return Result(ok, bad)
    }
}
