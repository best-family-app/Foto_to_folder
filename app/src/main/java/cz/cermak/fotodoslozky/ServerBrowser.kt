package cz.cermak.fotodoslozky

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Jedno otevřené spojení se serverem pro prohlížení (jen čtení).
 * Úkoly běží postupně na vlastním vlákně; spojení se drží, dokud přicházejí úkoly (max. 30 s nečinnosti).
 * Novější úkoly mají přednost (aktuálně zobrazená fotka se načte dřív než starší požadavky).
 */
class RemoteSession(private val ctx: Context, private val cfg: ServerCfg) {
    private class Task(val run: (Uploader) -> Unit, val fail: (Exception) -> Unit)

    private val queue = LinkedBlockingDeque<Task>()
    @Volatile private var closed = false
    private var thread: Thread? = null

    fun submit(run: (Uploader) -> Unit, fail: (Exception) -> Unit = {}) {
        if (closed) return
        queue.putFirst(Task(run, fail))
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
            var current: Task? = queue.pollFirst(30, TimeUnit.SECONDS) ?: return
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
                        current = queue.pollFirst(30, TimeUnit.SECONDS)
                    }
                }
            } catch (e: Exception) {
                // nepodařilo se připojit: úkol, který čekal, dostane chybu
                current?.let { t -> runCatching { t.fail(e) } }
            }
        }
    }

    fun close() {
        closed = true
        queue.clear()
    }
}

/** Mezipaměť stažených souborů ze serveru (max. ~300 MB, nejstarší se mažou). */
object RemoteCache {
    private const val LIMIT = 300L * 1024 * 1024

    private fun dir(ctx: Context) = File(ctx.cacheDir, "remote").apply { mkdirs() }

    /** Jako [fetch], navíc vrací dobu stahování v ms (-1 = soubor byl v mezipaměti). */
    fun fetchMeasured(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry, up: Uploader): Pair<File, Long> {
        val t0 = System.currentTimeMillis()
        val cached = file(ctx, cfg, subDir, e).let { it.exists() && it.length() > 0 }
        val f = fetch(ctx, cfg, subDir, e, up)
        return f to (if (cached) -1L else System.currentTimeMillis() - t0)
    }

    private fun file(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry): File {
        val key = (cfg.id + "|" + subDir + "|" + e.name + "|" + e.size + "|" + e.modified).hashCode().toUInt().toString(16)
        return File(dir(ctx), key + "." + e.name.substringAfterLast('.', "bin"))
    }

    /** Vrátí soubor z mezipaměti, nebo ho stáhne. Volat jen z vlákna [RemoteSession]. */
    fun fetch(ctx: Context, cfg: ServerCfg, subDir: String, e: RemoteEntry, up: Uploader): File {
        val key = (cfg.id + "|" + subDir + "|" + e.name + "|" + e.size + "|" + e.modified).hashCode().toUInt().toString(16)
        val ext = e.name.substringAfterLast('.', "bin")
        val f = File(dir(ctx), "$key.$ext")
        if (f.exists() && f.length() > 0) {
            f.setLastModified(System.currentTimeMillis())
            return f
        }
        val tmp = File(dir(ctx), "$key.part")
        try {
            tmp.outputStream().buffered(256 * 1024).use { up.download(subDir, e.name, it) }
            if (!tmp.renameTo(f)) throw IOException("Uložení do mezipaměti selhalo")
        } finally {
            tmp.delete()
        }
        prune(ctx)
        return f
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
