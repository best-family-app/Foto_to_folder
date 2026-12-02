package cz.cermak.fotodoslozky

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.MutableLiveData
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Nastavení serveru. Adresa ve tvaru \\server\sdileni\slozka (nebo smb://server/sdileni/slozka). */
data class ServerCfg(
    val address: String,
    val domain: String,
    val user: String,
    val password: String,
    val deleteAfter: Boolean,
    val wifiOnly: Boolean
) {
    private val parts: List<String>
        get() = address.trim()
            .removePrefix("smb://").removePrefix("SMB://")
            .trimStart('\\', '/')
            .split('\\', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    val host get() = parts.getOrNull(0) ?: ""
    val share get() = parts.getOrNull(1) ?: ""
    val basePath get() = parts.drop(2).joinToString("\\")
    val isValid get() = host.isNotEmpty() && share.isNotEmpty()

    /** Pro zobrazení: \\server\sdileni\slozka */
    val display get() = "\\\\" + listOf(host, share, basePath).filter { it.isNotEmpty() }.joinToString("\\")
}

object ServerSettings {
    private const val FILE = "server"
    private var cached: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences {
        cached?.let { return it }
        val p = try {
            EncryptedSharedPreferences.create(
                FILE,
                MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                ctx.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // nouzově (např. poškozené klíče) – soukromé úložiště aplikace
            ctx.applicationContext.getSharedPreferences(FILE + "_plain", Context.MODE_PRIVATE)
        }
        cached = p
        return p
    }

    fun load(ctx: Context): ServerCfg {
        val p = prefs(ctx)
        return ServerCfg(
            address = p.getString("address", "") ?: "",
            domain = p.getString("domain", "") ?: "",
            user = p.getString("user", "") ?: "",
            password = p.getString("password", "") ?: "",
            deleteAfter = p.getBoolean("deleteAfter", false),
            wifiOnly = p.getBoolean("wifiOnly", true)
        )
    }

    fun save(ctx: Context, c: ServerCfg) {
        prefs(ctx).edit()
            .putString("address", c.address.trim())
            .putString("domain", c.domain.trim())
            .putString("user", c.user.trim())
            .putString("password", c.password)
            .putBoolean("deleteAfter", c.deleteAfter)
            .putBoolean("wifiOnly", c.wifiOnly)
            .apply()
    }
}

/** Práce se sdílenou složkou Windows (SMB 2/3). */
object Smb {

    private fun client() = SMBClient(
        SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .withSecurityProvider(BCSecurityProvider())
            .build()
    )

    /** Otevře spojení, předá sdílenou složku a vše zase zavře. */
    fun <T> withShare(cfg: ServerCfg, block: (DiskShare) -> T): T {
        require(cfg.isValid) { "Chybí adresa ve tvaru \\\\server\\sdílená_složka" }
        return client().use { c ->
            c.connect(cfg.host).use { conn ->
                val auth = if (cfg.user.isEmpty()) AuthenticationContext.anonymous()
                else AuthenticationContext(cfg.user, cfg.password.toCharArray(), cfg.domain.ifEmpty { null })
                val session = conn.authenticate(auth)
                try {
                    val share = session.connectShare(cfg.share) as? DiskShare
                        ?: throw IllegalStateException("${cfg.share} není sdílená složka")
                    share.use { block(it) }
                } finally {
                    runCatching { session.close() }
                }
            }
        }
    }

    private fun join(vararg p: String) = p.flatMap { it.split('\\', '/') }.filter { it.isNotEmpty() }.joinToString("\\")

    fun ensureDirs(share: DiskShare, path: String) {
        var cur = ""
        for (part in path.split('\\').filter { it.isNotEmpty() }) {
            cur = if (cur.isEmpty()) part else "$cur\\$part"
            if (!share.folderExists(cur)) share.mkdir(cur)
        }
    }

    /** Nahraje soubor; nejdřív jako .part, po dokončení přejmenuje (při shodě názvu přidá (1), (2)…). */
    fun upload(share: DiskShare, cfg: ServerCfg, subDir: String, fileName: String, input: InputStream): String {
        val dir = join(cfg.basePath, subDir)
        ensureDirs(share, dir)
        val tmp = join(dir, "$fileName.part")
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var finalName = fileName
        var n = 1
        while (share.fileExists(join(dir, finalName))) finalName = "$base ($n)$ext".also { n++ }

        share.openFile(
            tmp,
            setOf(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null
        ).use { f ->
            f.outputStream.use { out -> input.copyTo(out, 1 shl 16) }
            f.rename(join(dir, finalName))
        }
        return finalName
    }

    /** Test: připojení, vytvoření cílové složky a zkušební zápis. */
    fun test(cfg: ServerCfg): String = withShare(cfg) { share ->
        ensureDirs(share, cfg.basePath)
        val probe = join(cfg.basePath, ".foto_do_slozky_test")
        share.openFile(
            probe,
            setOf(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null
        ).use { it.outputStream.use { o -> o.write("ok".toByteArray()) } }
        share.rm(probe)
        "Připojeno k ${cfg.display}, zápis funguje."
    }
}

/** Fronta souborů čekajících na odeslání (přežije zavření aplikace). */
object UploadQueue {
    data class Item(val uri: String, val name: String, val dir: String)

    private const val FILE = "upload_queue.json"
    private const val WORK = "smb-upload"
    val pending = MutableLiveData(0)
    val status = MutableLiveData<String?>(null)

    @Synchronized
    private fun read(ctx: Context): MutableList<Item> {
        val f = ctx.applicationContext.filesDir.resolve(FILE)
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Item(o.getString("uri"), o.getString("name"), o.optString("dir", ""))
            }
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun write(ctx: Context, list: List<Item>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("uri", it.uri).put("name", it.name).put("dir", it.dir)) }
        ctx.applicationContext.filesDir.resolve(FILE).writeText(arr.toString())
        pending.postValue(list.size)
    }

    @Synchronized
    fun add(ctx: Context, item: Item) {
        val l = read(ctx)
        l += item
        write(ctx, l)
        schedule(ctx)
    }

    @Synchronized
    fun peek(ctx: Context): Item? = read(ctx).firstOrNull()

    @Synchronized
    fun remove(ctx: Context, item: Item) {
        val l = read(ctx)
        l.remove(item)
        write(ctx, l)
    }

    @Synchronized
    fun refresh(ctx: Context) {
        val n = read(ctx).size
        pending.postValue(n)
        if (n > 0) schedule(ctx)
    }

    /** replace = true po změně nastavení (nová podmínka Wi-Fi / data platí hned). */
    fun schedule(ctx: Context, replace: Boolean = false) {
        val net = if (ServerSettings.load(ctx).wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val req = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(net).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniqueWork(WORK, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }
}

class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (UploadQueue.peek(ctx) == null) return Result.success()
        val cfg = ServerSettings.load(ctx)
        if (!cfg.isValid) {
            UploadQueue.status.postValue("Server není nastavený – soubory čekají v telefonu.")
            return Result.success()
        }
        return try {
            Smb.withShare(cfg) { share ->
                while (true) {
                    val item = UploadQueue.peek(ctx) ?: break
                    val uri = Uri.parse(item.uri)
                    val input = try {
                        ctx.contentResolver.openInputStream(uri)
                    } catch (e: FileNotFoundException) {
                        null
                    } catch (e: SecurityException) {
                        null
                    }
                    if (input == null) {
                        // soubor v telefonu už není – vyřadit z fronty
                        UploadQueue.remove(ctx, item)
                        continue
                    }
                    val saved = input.use { Smb.upload(share, cfg, item.dir, item.name, it) }
                    UploadQueue.remove(ctx, item)
                    if (cfg.deleteAfter) runCatching { DocumentFile.fromSingleUri(ctx, uri)?.delete() }
                    UploadQueue.status.postValue("Odesláno na server: $saved")
                }
            }
            Result.success()
        } catch (e: Exception) {
            UploadQueue.status.postValue("Server nedostupný (${e.message ?: e.javaClass.simpleName}) – zkusím znovu později.")
            Result.retry()
        }
    }
}
