package cz.cermak.fotodoslozky

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Jedno otevřené spojení se serverem pro prohlížení (jen čtení).
 * Úkoly běží postupně na vlastním vlákně; spojení se drží, dokud přicházejí úkoly (max. 30 s nečinnosti).
 * Pořadí: [NOW] (právě zobrazená fotka, výpis složky) → [NEXT] (předem stahovaná sousední fotka)
 * → [THUMB] (miniatury); v rámci stejné priority mají přednost novější úkoly.
 */
class RemoteSession(private val ctx: Context, private val cfg: ServerCfg) {
    private class Task(val run: (Uploader) -> Unit, val fail: (Exception) -> Unit, val prio: Int, val seq: Long)

    companion object {
        const val NOW = 0
        const val NEXT = 1
        const val THUMB = 2
        const val THUMB_FULL = 3   // miniatura z celé fotky (když nemá vložený náhled)
    }

    private val seq = AtomicLong()
    private val queue = PriorityBlockingQueue<Task>(32, compareBy<Task> { it.prio }.thenByDescending { it.seq })
    @Volatile private var closed = false
    private var thread: Thread? = null

    fun submit(run: (Uploader) -> Unit, prio: Int = NOW, fail: (Exception) -> Unit = {}) {
        if (closed) return
        queue.put(Task(run, fail, prio, seq.incrementAndGet()))
        ensureThread()
    }

    @Synchronized
    private fun ensureThread() {
        if (thread?.isAlive == true) return
        thread = Thread { loop() }.apply { isDaemon = true; name = "prohlizeni-serveru"; start() }
    }

    private fun loop() {
        Transfer.quiet.set(true)   // tlačítko Zastavit odesílání se tohoto spojení netýká
        while (!closed) {
            var current: Task? = queue.poll(30, TimeUnit.SECONDS) ?: return
            try {
                Transfer.open(ctx, cfg) { up ->
                    while (current != null && !closed) {
                        val t = current!!
                        try {
                            t.run(up)
                            current = null
                        } catch (e: IOException) {
                            current = null
                            t.fail(e)
                            throw e          // spojení je nejspíš přerušené → příště znovu připojit
                        } catch (e: Exception) {
                            current = null
                            t.fail(e)
                        }
                        current = queue.poll(30, TimeUnit.SECONDS)
                    }
                }
            } catch (e: InterruptedException) {
                return                              // zavřeno – spojení už je odpojené
            } catch (e: Exception) {
                if (closed) return
                // nepodařilo se připojit: úkol, který čekal, dostane chybu
                val err = if ((e.message ?: "").contains("530") && (e.message ?: "").contains("maximum", true))
                    IOException("Server má plno připojení (limit počtu klientů). Zavři jiné připojení, např. CX File Explorer, a zkus to znovu.")
                else e
                current?.let { t -> runCatching { t.fail(err) } }
            }
        }
    }

    /** Ukončí prohlížení a spojení se serverem zavře hned (servery mívají limit počtu připojení). */
    fun close() {
        closed = true
        queue.clear()
        thread?.interrupt()
    }
}

/** Vložený náhled (EXIF) ze začátku JPEG souboru, otočený podle orientace; null = fotka náhled nemá. */
fun exifThumb(head: ByteArray): android.graphics.Bitmap? = runCatching {
    val ex = android.media.ExifInterface(java.io.ByteArrayInputStream(head))
    val b = ex.thumbnailBitmap ?: return null
    val deg = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    if (deg == 0f) b else android.graphics.Bitmap.createBitmap(
        b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(deg) }, true
    )
}.getOrNull()

/** Mezipaměť stažených souborů ze serveru (max. ~300 MB, nejstarší se mažou). */
object RemoteCache {
    private const val LIMIT = 300L * 1024 * 1024

    private fun dir(ctx: Context) = File(ctx.cacheDir, "remote").apply { mkdirs() }

    /** Jako [fetch], navíc vrací dobu stahování v ms (-1 = soubor byl v mezipaměti). */
    fun fetchMeasured(
        ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry, up: Uploader,
        progress: ((Int) -> Unit)? = null
    ): Pair<File, Long> {
        val t0 = System.currentTimeMillis()
        val cached = file(ctx, cfg, subDir, e).let { it.exists() && it.length() > 0 }
        val f = fetch(ctx, cfg, subDir, e, up, progress)
        return f to (if (cached) -1L else System.currentTimeMillis() - t0)
    }

    private fun file(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry): File {
        val key = (cfg.id + "|" + cfg.basePath + "|" + subDir + "|" + e.name + "|" + e.size + "|" + e.modified).hashCode().toUInt().toString(16)
        return File(dir(ctx), key + "." + e.name.substringAfterLast('.', "bin"))
    }

    /** Vrátí soubor z mezipaměti, nebo ho stáhne. Volat jen z vlákna [RemoteSession]. */
    fun fetch(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry, up: Uploader, progress: ((Int) -> Unit)? = null): File {
        val key = (cfg.id + "|" + cfg.basePath + "|" + subDir + "|" + e.name + "|" + e.size + "|" + e.modified).hashCode().toUInt().toString(16)
        val ext = e.name.substringAfterLast('.', "bin")
        val f = File(dir(ctx), "$key.$ext")
        if (f.exists() && f.length() > 0) {
            f.setLastModified(System.currentTimeMillis())
            return f
        }
        val tmp = File(dir(ctx), "$key.part")
        progress?.invoke(0)   // stahování začalo
        try {
            tmp.outputStream().buffered(256 * 1024).use { raw ->
                val out = if (progress == null || e.size <= 0) raw else object : java.io.FilterOutputStream(raw) {
                    var n = 0L
                    var last = -1
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len)
                        n += len
                        val p = (n * 100 / e.size).toInt().coerceIn(0, 100)
                        if (p / 5 != last / 5) { last = p; progress?.invoke(p) }
                    }
                    override fun write(b: Int) { out.write(b); n++ }
                }
                up.download(subDir, e.name, out)
                out.flush()
            }
            if (!tmp.renameTo(f)) throw IOException("Uložení do mezipaměti selhalo")
        } finally {
            tmp.delete()
        }
        prune(ctx)
        return f
    }

    /** Soubor, pokud už je v mezipaměti (jinak null). */
    fun cachedFile(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry): File? =
        file(ctx, cfg, subDir, e).takeIf { it.exists() && it.length() > 0 }

    /** Velikost mezipaměti v bajtech. */
    fun size(ctx: Context): Long = dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L

    /** Smaže celou mezipaměť. */
    fun clear(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
    }

    private fun prune(ctx: Context) {
        val files = dir(ctx).listFiles()?.filter { it.isFile && !it.name.endsWith(".part") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= LIMIT) return
        for (f in files.sortedBy { it.lastModified() }) {
            total -= f.length()
            f.delete()
            if (total <= LIMIT * 8 / 10) break
        }
    }
}
