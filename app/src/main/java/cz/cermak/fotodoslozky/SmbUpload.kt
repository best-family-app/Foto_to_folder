package cz.cermak.fotodoslozky

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.MutableLiveData
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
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

/**
 * Stav synchronizace: neodeslané = všechny fotky a videa ve vybrané složce v telefonu (i v podsložkách),
 * které ještě nebyly odeslány ani ručně zrušeny.
 */
object SyncStore {
    data class Item(
        val uri: Uri,
        val name: String,
        val dir: String,        // relativní cesta podsložky, např. "Zakázka 12/2026-12-02"
        val size: Long,
        val modified: Long,
        val isVideo: Boolean
    )

    private const val FILE = "sync_state.json"
    private const val WORK_LEGACY = "smb-upload"
    private const val WORK = "smb-upload-manual"

    val pending = MutableLiveData(0)
    val running = MutableLiveData(false)
    val status = MutableLiveData<String?>(null)
    /** Zvýší se po každé změně – seznam se podle toho obnoví. */
    val changed = MutableLiveData(0)

    private var sent: MutableSet<String>? = null
    private var skipped: MutableSet<String>? = null

    @Synchronized
    private fun ensure(ctx: Context) {
        if (sent != null) return
        sent = mutableSetOf(); skipped = mutableSetOf()
        val f = ctx.applicationContext.filesDir.resolve(FILE)
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            o.optJSONArray("sent")?.let { a -> for (i in 0 until a.length()) sent!!.add(a.getString(i)) }
            o.optJSONArray("skip")?.let { a -> for (i in 0 until a.length()) skipped!!.add(a.getString(i)) }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun save(ctx: Context) {
        val o = JSONObject()
            .put("sent", JSONArray(sent!!.toList()))
            .put("skip", JSONArray(skipped!!.toList()))
        ctx.applicationContext.filesDir.resolve(FILE).writeText(o.toString())
    }

    @Synchronized
    fun isDone(ctx: Context, uri: Uri): Boolean {
        ensure(ctx)
        val k = uri.toString()
        return k in sent!! || k in skipped!!
    }

    @Synchronized
    fun markSent(ctx: Context, uri: Uri) {
        ensure(ctx); sent!!.add(uri.toString()); save(ctx)
    }

    @Synchronized
    fun markSkipped(ctx: Context, uris: Collection<Uri>) {
        ensure(ctx); uris.forEach { skipped!!.add(it.toString()) }; save(ctx)
    }

    private fun treeUri(ctx: Context): Uri? {
        val s = ctx.getSharedPreferences("nastaveni", Context.MODE_PRIVATE).getString("tree", null) ?: return null
        val uri = Uri.parse(s)
        val ok = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return if (ok) uri else null
    }

    /** Projde složku v telefonu (rekurzivně) a vrátí neodeslané fotky a videa, nejnovější první. */
    fun scan(ctx: Context): List<Item> {
        val tree = treeUri(ctx) ?: return emptyList()
        val out = mutableListOf<Item>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        fun walk(docId: String, rel: String, depth: Int) {
            if (depth > 8) return
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val c = try {
                ctx.contentResolver.query(children, cols, null, null, null)
            } catch (e: Exception) {
                null
            } ?: return
            c.use {
                while (it.moveToNext()) {
                    val id = it.getString(0) ?: continue
                    val name = it.getString(1) ?: continue
                    val mime = it.getString(2) ?: ""
                    if (name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(id, if (rel.isEmpty()) name else "$rel/$name", depth + 1)
                        continue
                    }
                    val isImg = mime.startsWith("image/")
                    val isVid = mime.startsWith("video/")
                    if (!isImg && !isVid) continue
                    val size = if (it.isNull(3)) 0L else it.getLong(3)
                    if (size <= 0L) continue // právě se zapisuje
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    if (isDone(ctx, uri)) continue
                    out += Item(uri, name, rel, size, if (it.isNull(4)) 0L else it.getLong(4), isVid)
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), "", 0)
        return out.sortedByDescending { it.modified }
    }

    /** Přepočítá počet neodeslaných (volat mimo hlavní vlákno). */
    fun refresh(ctx: Context) {
        pending.postValue(scan(ctx).size)
        changed.postValue((changed.value ?: 0) + 1)
    }

    fun cancelLegacy(ctx: Context) {
        WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(WORK_LEGACY)
    }

    /** Odeslání jen na pokyn uživatele: všechny neodeslané, nebo vybrané položky. Bez automatického opakování. */
    fun start(ctx: Context, uris: List<Uri>? = null) {
        running.value = true
        val data = Data.Builder()
            .putBoolean("all", uris == null)
            .putStringArray("uris", (uris ?: emptyList()).map { it.toString() }.toTypedArray())
            .build()
        val req = OneTimeWorkRequestBuilder<UploadWorker>().setInputData(data).build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }
}

class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        try {
            val cfg = ServerSettings.load(ctx)
            if (!cfg.isValid) {
                SyncStore.status.postValue("Server není nastavený – soubory zůstávají v telefonu.")
                return Result.success()
            }
            val all = inputData.getBoolean("all", false)
            val wanted = inputData.getStringArray("uris")?.toSet() ?: emptySet()
            val items = SyncStore.scan(ctx).filter { all || it.uri.toString() in wanted }
            if (items.isEmpty()) {
                SyncStore.status.postValue("Nic k odeslání.")
                return Result.success()
            }
            var done = 0
            Smb.withShare(cfg) { share ->
                for ((i, item) in items.withIndex()) {
                    if (SyncStore.isDone(ctx, item.uri)) continue
                    SyncStore.status.postValue("Odesílám ${i + 1}/${items.size}: ${item.name}")
                    val input: InputStream? = try {
                        ctx.contentResolver.openInputStream(item.uri)
                    } catch (e: FileNotFoundException) {
                        null
                    } catch (e: SecurityException) {
                        null
                    }
                    if (input == null) continue
                    input.use { Smb.upload(share, cfg, item.dir, item.name, it) }
                    SyncStore.markSent(ctx, item.uri)
                    if (cfg.deleteAfter) runCatching { DocumentFile.fromSingleUri(ctx, item.uri)?.delete() }
                    done++
                    SyncStore.refresh(ctx)
                }
            }
            SyncStore.status.postValue("✔ Odesláno na server: $done")
            return Result.success()
        } catch (e: Exception) {
            SyncStore.status.postValue(errorText(e))
            return Result.failure()
        } finally {
            SyncStore.refresh(ctx)
            SyncStore.running.postValue(false)
        }
    }

    companion object {
        /** Srozumitelná hláška; u chyb přihlášení výslovně varovat před dalšími pokusy. */
        fun errorText(e: Exception): String {
            val m = e.message ?: e.javaClass.simpleName
            return when {
                m.contains("ACCOUNT_LOCKED") || m.contains("0xc0000234", true) ->
                    "✘ Účet je zamčený (příliš mnoho chybných pokusů). Počkej na odemčení nebo kontaktuj IT."
                m.contains("LOGON_FAILURE") || m.contains("WRONG_PASSWORD") || m.contains("PASSWORD_EXPIRED") ||
                    m.contains("ACCOUNT_DISABLED") || m.contains("Authentication failed") ->
                    "✘ Přihlášení odmítnuto – zkontroluj doménu, jméno a heslo (ne PIN). Opakované pokusy mohou účet zamknout."
                m.contains("ACCESS_DENIED") ->
                    "✘ Přístup odepřen – účet nemá právo zápisu do sdílené složky."
                m.contains("failed to connect", true) || m.contains("timed out", true) ->
                    "✘ Server nedostupný – je telefon ve správné síti? Soubory zůstávají v telefonu."
                else -> "✘ Odeslání selhalo: $m"
            }
        }
    }
}
