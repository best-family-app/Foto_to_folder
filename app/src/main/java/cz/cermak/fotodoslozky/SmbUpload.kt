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
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.SftpException
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

// =====================================================================
//  Profily serverů
// =====================================================================

enum class Proto(val label: String, val scheme: String, val defPort: Int, val hint: String) {
    SMB("SMB – sdílená složka Windows", "smb", 445, "\\\\192.168.x.x\\sdileni\\slozka"),
    FTP("FTP", "ftp", 21, "192.168.x.x/fotky   (jiný port: 192.168.x.x:2121/fotky)"),
    FTPS("FTPS – FTP šifrované TLS", "ftps", 21, "server.cz/fotky"),
    SFTP("SFTP – přes SSH", "sftp", 22, "192.168.x.x/home/uzivatel/fotky");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.name == s } ?: SMB
    }
}

/**
 * Jeden cílový server.
 * Adresa: SMB \\server\sdileni\slozka, ostatní server[:port]/cesta (předpona smb:// ftp:// … je volitelná).
 */
data class ServerCfg(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val proto: Proto = Proto.SMB,
    val address: String = "",
    val domain: String = "",
    val user: String = "",
    val password: String = "",
    val deleteAfter: Boolean = false,
    val wifiOnly: Boolean = true,
    val trustAll: Boolean = false,   // FTPS: přijmout i certifikát, který nejde ověřit (self-signed)
    val hostKey: String = "",        // SFTP: otisk klíče serveru zapamatovaný při prvním spojení
    val keepDateDirs: Boolean = false // na serveru ponechat podsložky podle data (2026-12-26)
) {
    private val parts: List<String>
        get() = address.trim()
            .replace(Regex("^[a-zA-Z]+://"), "")
            .trimStart('\\', '/')
            .split('\\', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private val hostPort get() = parts.getOrNull(0) ?: ""
    val host get() = hostPort.substringBefore(':')
    val port get() = hostPort.substringAfter(':', "").toIntOrNull() ?: proto.defPort
    val share get() = if (proto == Proto.SMB) parts.getOrNull(1) ?: "" else ""
    /** Cesta na serveru (SMB uvnitř sdílené složky, oddělovač \; jinak s /). */
    val basePath get() = if (proto == Proto.SMB) parts.drop(2).joinToString("\\") else parts.drop(1).joinToString("/")
    val isValid get() = host.isNotEmpty() && (proto != Proto.SMB || share.isNotEmpty())

    val display: String
        get() = when (proto) {
            Proto.SMB -> "\\\\" + listOf(host, share, basePath).filter { it.isNotEmpty() }.joinToString("\\")
            else -> proto.scheme + "://" + host + (if (port != proto.defPort) ":$port" else "") +
                "/" + basePath
        }

    val title get() = name.ifBlank { display }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("proto", proto.name).put("address", address)
        .put("domain", domain).put("user", user).put("password", password)
        .put("deleteAfter", deleteAfter).put("wifiOnly", wifiOnly)
        .put("trustAll", trustAll).put("hostKey", hostKey).put("keepDateDirs", keepDateDirs)

    companion object {
        fun fromJson(o: JSONObject) = ServerCfg(
            id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
            name = o.optString("name"),
            proto = Proto.of(o.optString("proto")),
            address = o.optString("address"),
            domain = o.optString("domain"),
            user = o.optString("user"),
            password = o.optString("password"),
            deleteAfter = o.optBoolean("deleteAfter", false),
            wifiOnly = o.optBoolean("wifiOnly", true),
            trustAll = o.optBoolean("trustAll", false),
            hostKey = o.optString("hostKey"),
            keepDateDirs = o.optBoolean("keepDateDirs", false)
        )
    }
}

/** Profily serverů v zašifrovaném úložišti telefonu. */
object ServerSettings {
    private const val FILE = "server"
    const val LEGACY_ID = "legacy"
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

    @Synchronized
    fun all(ctx: Context): List<ServerCfg> {
        val p = prefs(ctx)
        val raw = p.getString("profiles", null)
        if (raw == null) {
            // převod nastavení z verze 1.2–1.4 (jeden SMB server)
            val addr = p.getString("address", "") ?: ""
            if (addr.isBlank()) return emptyList()
            val legacy = ServerCfg(
                id = LEGACY_ID, name = "Server", proto = Proto.SMB, address = addr,
                domain = p.getString("domain", "") ?: "", user = p.getString("user", "") ?: "",
                password = p.getString("password", "") ?: "",
                deleteAfter = p.getBoolean("deleteAfter", false), wifiOnly = p.getBoolean("wifiOnly", true)
            )
            write(ctx, listOf(legacy))
            p.edit().putString("active", LEGACY_ID).apply()
            return listOf(legacy)
        }
        return try {
            val a = JSONArray(raw)
            List(a.length()) { ServerCfg.fromJson(a.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun write(ctx: Context, list: List<ServerCfg>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        prefs(ctx).edit().putString("profiles", a.toString()).apply()
    }

    @Synchronized
    fun save(ctx: Context, cfg: ServerCfg) {
        val l = all(ctx).toMutableList()
        val i = l.indexOfFirst { it.id == cfg.id }
        if (i >= 0) l[i] = cfg else l += cfg
        write(ctx, l)
    }

    @Synchronized
    fun delete(ctx: Context, id: String) {
        write(ctx, all(ctx).filter { it.id != id })
        if (activeId(ctx) == id) setActive(ctx, all(ctx).firstOrNull()?.id)
    }

    fun activeId(ctx: Context): String? = prefs(ctx).getString("active", null)

    fun setActive(ctx: Context, id: String?) {
        prefs(ctx).edit().putString("active", id).apply()
    }

    fun active(ctx: Context): ServerCfg? {
        val l = all(ctx)
        val id = activeId(ctx)
        return l.firstOrNull { it.id == id } ?: l.firstOrNull()
    }

    fun byId(ctx: Context, id: String?): ServerCfg? = all(ctx).firstOrNull { it.id == id }

    /** Aktivní server, nebo prázdný (neplatný) profil. */
    fun load(ctx: Context): ServerCfg = active(ctx) ?: ServerCfg(id = "")
}

// =====================================================================
//  Přenos: SMB / FTP / FTPS / SFTP
// =====================================================================

/** Otevřené spojení se serverem. Cesty v [subDir] používají „/“. */
interface Uploader {
    /**
     * Nahraje soubor (nejdřív jako .part, pak přejmenuje; při shodě názvu přidá (1), (2)…). Vrací cestu na serveru.
     * [mtime] = čas pořízení (ms); když ho server umí nastavit, soubor ho dostane místo času odeslání.
     */
    fun upload(subDir: String, fileName: String, input: InputStream, mtime: Long = 0L): String
    /** Velikost souboru na serveru, null = neexistuje. Jen čte. */
    fun size(subDir: String, fileName: String): Long?
    /** Obsah složky na serveru (jen čte). */
    fun list(subDir: String): List<RemoteEntry>
    /** Stáhne soubor ze serveru do [out] (jen čte). */
    fun download(subDir: String, fileName: String, out: java.io.OutputStream)
    /** Přečte jen začátek souboru (nejvýš [max] bajtů) – pro vložený náhled fotky. */
    fun head(subDir: String, fileName: String, max: Int): ByteArray
    /** Vytvoří cílovou složku, zapíše a smaže zkušební soubor. */
    fun probe()
    /** Vytvoří složku [name] ve složce [subDir]; když už existuje (složka i soubor), IOException – nic nepřepíše. */
    fun mkdir(subDir: String, name: String)
    /** Přejmenuje složku [from] → [to] ve složce [subDir]; když cíl existuje, IOException – nic nepřepíše. */
    fun renameDir(subDir: String, from: String, to: String)
}

/** Položka ve složce na serveru. */
data class RemoteEntry(val name: String, val isDir: Boolean, val size: Long, val modified: Long)

object Transfer {

    /** Přečte z proudu nejvýš [max] bajtů. */
    fun readUpTo(ins: InputStream, max: Int): ByteArray {
        val buf = ByteArray(max)
        var n = 0
        while (n < max) {
            val r = ins.read(buf, n, max - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }

    /** Spojení pro prohlížení serveru nesmí převzít tlačítko Zastavit odesílání. */
    val quiet: ThreadLocal<Boolean> = ThreadLocal()

    /** Uzavře právě otevřené spojení (tlačítko Zastavit) – přeruší i zablokovaný přenos. */
    @Volatile
    var abortHook: (() -> Unit)? = null

    fun abort() {
        abortHook?.let { runCatching { it() } }
    }

    private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** Cílová podsložka na serveru – bez složek podle data, pokud je profil nemá ponechat. */
    fun remoteDir(cfg: ServerCfg, dir: String): String =
        if (cfg.keepDateDirs) dir
        else dir.split('/').filter { it.isNotEmpty() && !DATE.matches(it) }.joinToString("/")

    /** Otevře spojení podle typu serveru, předá [Uploader] a vše zase zavře. [step] hlásí průběh. */
    fun <T> open(ctx: Context, cfg: ServerCfg, step: (String) -> Unit = {}, block: (Uploader) -> T): T {
        require(cfg.isValid) { "Chybí adresa serveru" }
        try {
            return when (cfg.proto) {
                Proto.SMB -> Smb.open(cfg, step, block)
                Proto.FTP, Proto.FTPS -> Ftp.open(cfg, step, block)
                Proto.SFTP -> Sftp.open(ctx, cfg, step, block)
            }
        } finally {
            if (quiet.get() != true) abortHook = null
        }
    }

    /** Test spojení a zápisu. U SFTP vrací i otisk klíče serveru (uloží se s profilem). */
    fun test(ctx: Context, cfg: ServerCfg): Pair<String, String?> {
        var key: String? = null
        open(ctx, cfg) { up ->
            up.probe()
            if (up is Sftp.Up) key = up.fingerprint
        }
        val extra = if (key != null) "\nOtisk klíče serveru: $key" else ""
        return "Připojeno k ${cfg.display}, zápis funguje.$extra" to key
    }

    fun splitName(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) to fileName.substring(dot) else fileName to ""
    }

    fun parts(vararg p: String) = p.flatMap { it.split('\\', '/') }.filter { it.isNotEmpty() }
}

/** Sdílená složka Windows (SMB 2/3). */
object Smb {

    private fun client() = SMBClient(
        SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .withSecurityProvider(BCSecurityProvider())
            .build()
    )

    private fun join(vararg p: String) = Transfer.parts(*p).joinToString("\\")

    fun <T> open(cfg: ServerCfg, step: (String) -> Unit, block: (Uploader) -> T): T {
        return client().use { c ->
            if (Transfer.quiet.get() != true) Transfer.abortHook = { c.close() }
            step("Připojuji k ${cfg.host}…")
            c.connect(cfg.host, cfg.port).use { conn ->
                step("Přihlašuji…")
                val auth = if (cfg.user.isEmpty()) AuthenticationContext.anonymous()
                else AuthenticationContext(cfg.user, cfg.password.toCharArray(), cfg.domain.ifEmpty { null })
                val session = conn.authenticate(auth)
                try {
                    val share = session.connectShare(cfg.share) as? DiskShare
                        ?: throw IllegalStateException("${cfg.share} není sdílená složka")
                    share.use { block(Up(share, cfg)) }
                } finally {
                    runCatching { session.close() }
                }
            }
        }
    }

    private fun ensureDirs(share: DiskShare, path: String) {
        var cur = ""
        for (part in Transfer.parts(path)) {
            cur = if (cur.isEmpty()) part else "$cur\\$part"
            if (!share.folderExists(cur)) share.mkdir(cur)
        }
    }

    private class Up(val share: DiskShare, val cfg: ServerCfg) : Uploader {
        override fun upload(subDir: String, fileName: String, input: InputStream, mtime: Long): String {
            val dir = join(cfg.basePath, subDir)
            ensureDirs(share, dir)
            val (base, ext) = Transfer.splitName(fileName)
            var finalName = fileName
            var n = 1
            while (share.fileExists(join(dir, finalName))) finalName = "$base ($n)$ext".also { n++ }
            share.openFile(
                join(dir, "$fileName.part"),
                setOf(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null
            ).use { f ->
                f.outputStream.use { out -> input.copyTo(out, 1 shl 16) }
                f.rename(join(dir, finalName))
                if (mtime > 0) runCatching {
                    val t = com.hierynomus.msdtyp.FileTime.ofEpochMillis(mtime)
                    val keep = com.hierynomus.msdtyp.FileTime(0)   // 0 = neměnit
                    f.setFileInformation(com.hierynomus.msfscc.fileinformation.FileBasicInformation(t, keep, t, keep, 0L))
                }
            }
            return "\\\\" + cfg.host + "\\" + cfg.share + "\\" + join(dir, finalName)
        }

        override fun list(subDir: String): List<RemoteEntry> =
            share.list(join(cfg.basePath, subDir)).filter { it.fileName != "." && it.fileName != ".." }.map {
                RemoteEntry(
                    it.fileName,
                    (it.fileAttributes and 0x10L) != 0L,
                    it.endOfFile,
                    it.lastWriteTime.toEpochMillis()
                )
            }

        override fun head(subDir: String, fileName: String, max: Int): ByteArray =
            share.openFile(
                join(cfg.basePath, subDir, fileName), setOf(AccessMask.GENERIC_READ), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null
            ).use { f -> f.inputStream.use { Transfer.readUpTo(it, max) } }

        override fun download(subDir: String, fileName: String, out: java.io.OutputStream) {
            share.openFile(
                join(cfg.basePath, subDir, fileName), setOf(AccessMask.GENERIC_READ), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null
            ).use { f -> f.inputStream.use { it.copyTo(out, 1 shl 16) } }
        }

        override fun size(subDir: String, fileName: String): Long? {
            val p = join(cfg.basePath, subDir, fileName)
            return try {
                if (!share.fileExists(p)) null
                else share.getFileInformation(p).standardInformation.endOfFile
            } catch (e: com.hierynomus.mssmb2.SMBApiException) {
                null   // složka neexistuje apod.
            }
        }

        override fun probe() {
            ensureDirs(share, cfg.basePath)
            val p = join(cfg.basePath, ".foto_do_slozky_test")
            share.openFile(
                p, setOf(AccessMask.GENERIC_WRITE, AccessMask.DELETE), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OVERWRITE_IF, null
            ).use { it.outputStream.use { o -> o.write("ok".toByteArray()) } }
            share.rm(p)
        }

        override fun mkdir(subDir: String, name: String) {
            val p = join(cfg.basePath, subDir, name)
            if (share.folderExists(p) || share.fileExists(p)) throw IOException("„$name“ už existuje")
            share.mkdir(p)
        }

        override fun renameDir(subDir: String, from: String, to: String) {
            val src = join(cfg.basePath, subDir, from)
            val dst = join(cfg.basePath, subDir, to)
            if (share.folderExists(dst) || share.fileExists(dst)) throw IOException("„$to“ už existuje")
            share.openDirectory(
                src, setOf(AccessMask.DELETE, AccessMask.GENERIC_READ), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null
            ).use { it.rename(dst) }
        }
    }
}

/** FTP a FTPS (explicitní TLS). Pasivní režim, binární přenos, UTF-8 názvy. */
object Ftp {

    fun <T> open(cfg: ServerCfg, step: (String) -> Unit, block: (Uploader) -> T): T {
        val c: FTPClient = if (cfg.proto == Proto.FTPS) FTPSClient(false).apply {
            if (cfg.trustAll) setTrustManager(TrustManagerUtils.getAcceptAllTrustManager())
        } else FTPClient()
        c.controlEncoding = "UTF-8"
        c.setConnectTimeout(20_000)
        c.setDefaultTimeout(60_000)
        // bez přenosu dat déle než 60 s = chyba (dřív se mohlo čekat donekonečna)
        c.setDataTimeout(Duration.ofSeconds(60))
        // velké bloky – výchozí 1 kB je výrazně pomalejší
        c.bufferSize = 256 * 1024
        c.setSendDataSocketBufferSize(256 * 1024)
        if (Transfer.quiet.get() != true) Transfer.abortHook = { c.disconnect() }
        try {
            step("Připojuji k ${cfg.host}:${cfg.port}…")
            c.connect(cfg.host, cfg.port)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) throw IOException("FTP server odmítl spojení: ${c.replyString.trim()}")
            c.soTimeout = 60_000
            step("Přihlašuji…")
            val user = cfg.user.ifEmpty { "anonymous" }
            val pass = if (cfg.user.isEmpty()) "foto@" else cfg.password
            if (!c.login(user, pass)) throw IOException("FTP přihlášení: ${c.replyString.trim()}")
            if (c is FTPSClient) {
                c.execPBSZ(0)
                c.execPROT("P")
            }
            runCatching { c.sendCommand("OPTS UTF8 ON") }
            c.enterLocalPassiveMode()
            c.setFileType(FTP.BINARY_FILE_TYPE)
            return block(Up(c, cfg))
        } finally {
            runCatching { if (c.isConnected) c.logout() }
            runCatching { if (c.isConnected) c.disconnect() }
        }
    }

    private class Up(val c: FTPClient, val cfg: ServerCfg) : Uploader {
        private val home: String = c.printWorkingDirectory() ?: "/"

        /** Cesta z adresy se bere od kořene serveru; bez cesty = domovská složka po přihlášení. */
        private fun dirPath(subDir: String): String {
            val root = if (cfg.basePath.isEmpty()) home.trimEnd('/') else ""
            return root + "/" + Transfer.parts(cfg.basePath, subDir).joinToString("/")
        }

        private fun ensureDirs(path: String) {
            if (c.changeWorkingDirectory(path)) return
            var cur = if (path.startsWith("/")) "" else "."
            for (part in Transfer.parts(path)) {
                cur = "$cur/$part"
                if (!c.changeWorkingDirectory(cur)) {
                    if (!c.makeDirectory(cur)) throw IOException("Složku $cur nelze vytvořit: ${c.replyString.trim()}")
                }
            }
            if (!c.changeWorkingDirectory(path)) throw IOException("Složka $path není dostupná: ${c.replyString.trim()}")
        }

        override fun upload(subDir: String, fileName: String, input: InputStream, mtime: Long): String {
            val dir = dirPath(subDir)
            ensureDirs(dir)
            // existence ověřit dotazem SIZE na konkrétní soubor (výpis složky přes datové spojení se u některých serverů zasekne)
            val (base, ext) = Transfer.splitName(fileName)
            var finalName = fileName
            var n = 1
            while (n < 100 && exists(finalName)) finalName = "$base ($n)$ext".also { n++ }
            val tmp = "$fileName.part"
            if (!c.storeFile(tmp, input)) throw IOException("Zápis $fileName selhal: ${c.replyString.trim()}")
            if (!c.rename(tmp, finalName)) throw IOException("Přejmenování $fileName selhalo: ${c.replyString.trim()}")
            if (mtime > 0) runCatching {
                // MFMT – čas pořízení (server ho nemusí podporovat, pak zůstane čas odeslání)
                val f = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US)
                f.timeZone = java.util.TimeZone.getTimeZone("UTC")
                c.setModificationTime(finalName, f.format(java.util.Date(mtime)))
            }
            return dir.trimEnd('/') + "/" + finalName
        }

        /** 213 = soubor existuje; cokoli jiného (550, nepodporováno) = bereme jako neexistuje. */
        private fun exists(name: String): Boolean = try {
            c.sendCommand("SIZE", name) == 213
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            false
        }

        override fun list(subDir: String): List<RemoteEntry> {
            val dir = dirPath(subDir)
            if (!c.changeWorkingDirectory(dir)) throw IOException("Složka $dir není dostupná: ${c.replyString.trim()}")
            return c.listFiles().filterNotNull().filter { it.name != "." && it.name != ".." }.map {
                RemoteEntry(it.name, it.isDirectory, it.size, it.timestamp?.timeInMillis ?: 0L)
            }
        }

        override fun head(subDir: String, fileName: String, max: Int): ByteArray {
            val path = dirPath(subDir).trimEnd('/') + "/" + fileName
            val ins = c.retrieveFileStream(path) ?: throw IOException("Čtení $fileName selhalo: ${c.replyString.trim()}")
            val data = try { Transfer.readUpTo(ins, max) } finally { runCatching { ins.close() } }
            // přenos byl přerušen předčasně – server odpoví 426 (někdy ještě 226);
            // přebytečné odpovědi dočíst, jinak by se rozhodily odpovědi dalších příkazů
            runCatching { c.completePendingCommand() }
            var synced = false
            for (i in 0 until 3) {
                if (runCatching { c.sendNoOp() }.getOrDefault(false)) { synced = true; break }
            }
            if (!synced) throw IOException("Spojení se po načtení náhledu rozhodilo")   // → nové připojení
            return data
        }

        override fun download(subDir: String, fileName: String, out: java.io.OutputStream) {
            val path = dirPath(subDir).trimEnd('/') + "/" + fileName
            if (!c.retrieveFile(path, out)) throw IOException("Stažení $fileName selhalo: ${c.replyString.trim()}")
        }

        override fun size(subDir: String, fileName: String): Long? {
            val path = dirPath(subDir).trimEnd('/') + "/" + fileName
            return if (c.sendCommand("SIZE", path) == 213)
                c.replyString.trim().substringAfterLast(' ').toLongOrNull() ?: -1L
            else null
        }

        override fun probe() {
            ensureDirs(dirPath(""))
            val name = ".foto_do_slozky_test"
            if (!c.storeFile(name, ByteArrayInputStream("ok".toByteArray())))
                throw IOException("Zkušební zápis selhal: ${c.replyString.trim()}")
            c.deleteFile(name)
        }

        /** Existuje složka nebo soubor s plnou cestou [p]? */
        private fun existsPath(p: String): Boolean {
            val cwd = c.printWorkingDirectory()
            val dir = c.changeWorkingDirectory(p)
            if (dir && cwd != null) c.changeWorkingDirectory(cwd)
            return dir || runCatching { c.sendCommand("SIZE", p) == 213 }.getOrDefault(false)
        }

        override fun mkdir(subDir: String, name: String) {
            val p = dirPath(subDir).trimEnd('/') + "/" + name
            if (existsPath(p)) throw IOException("„$name“ už existuje")
            if (!c.makeDirectory(p)) throw IOException("Složku nelze vytvořit: ${c.replyString.trim()}")
        }

        override fun renameDir(subDir: String, from: String, to: String) {
            val d = dirPath(subDir).trimEnd('/')
            if (existsPath("$d/$to")) throw IOException("„$to“ už existuje")
            if (!c.rename("$d/$from", "$d/$to")) throw IOException("Přejmenování selhalo: ${c.replyString.trim()}")
        }
    }
}

/** SFTP přes SSH. Klíč serveru se při prvním spojení zapamatuje a pak se kontroluje. */
object Sftp {

    fun <T> open(ctx: Context, cfg: ServerCfg, step: (String) -> Unit, block: (Uploader) -> T): T {
        val jsch = JSch()
        val session = jsch.getSession(cfg.user.ifEmpty { "anonymous" }, cfg.host, cfg.port)
        session.setPassword(cfg.password)
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        session.setUserInfo(object : com.jcraft.jsch.UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String = cfg.password
            override fun promptPassword(message: String?) = true
            override fun promptPassphrase(message: String?) = false
            override fun promptYesNo(message: String?) = false
            override fun showMessage(message: String?) {}
            override fun promptKeyboardInteractive(
                destination: String?, name: String?, instruction: String?,
                prompt: Array<out String>?, echo: BooleanArray?
            ): Array<String> = Array(prompt?.size ?: 0) { cfg.password }
        })
        session.timeout = 60_000
        if (Transfer.quiet.get() != true) Transfer.abortHook = { session.disconnect() }
        try {
            step("Připojuji k ${cfg.host}:${cfg.port} a přihlašuji…")
            session.connect(20_000)
            val fp = session.hostKey.getFingerPrint(jsch)
            if (cfg.hostKey.isNotEmpty() && cfg.hostKey != fp) {
                throw IOException(
                    "Klíč serveru se změnil (očekáván ${cfg.hostKey}, server poslal $fp). " +
                        "Pokud jde o stejný server (např. reinstalace), smaž a znovu ulož profil."
                )
            }
            if (cfg.hostKey.isEmpty() && cfg.id.isNotEmpty() && ServerSettings.byId(ctx, cfg.id) != null) {
                ServerSettings.save(ctx, cfg.copy(hostKey = fp))   // důvěra při prvním spojení
            }
            val ch = session.openChannel("sftp") as ChannelSftp
            ch.connect(20_000)
            try {
                return block(Up(ch, cfg, fp))
            } finally {
                runCatching { ch.disconnect() }
            }
        } finally {
            runCatching { session.disconnect() }
        }
    }

    class Up(private val ch: ChannelSftp, private val cfg: ServerCfg, val fingerprint: String) : Uploader {
        private val home: String = ch.home

        /** Cesta z adresy se bere od kořene serveru; bez cesty = domovská složka uživatele. */
        private fun dirPath(subDir: String): String {
            val root = if (cfg.basePath.isEmpty()) home.trimEnd('/') else ""
            return root + "/" + Transfer.parts(cfg.basePath, subDir).joinToString("/")
        }

        private fun exists(path: String): Boolean = try {
            ch.stat(path); true
        } catch (e: SftpException) {
            false
        }

        private fun ensureDirs(path: String) {
            var cur = if (path.startsWith("/")) "" else "."
            for (part in Transfer.parts(path)) {
                cur = "$cur/$part"
                if (!exists(cur)) ch.mkdir(cur)
            }
        }

        override fun upload(subDir: String, fileName: String, input: InputStream, mtime: Long): String {
            val dir = dirPath(subDir)
            ensureDirs(dir)
            val (base, ext) = Transfer.splitName(fileName)
            var finalName = fileName
            var n = 1
            while (exists("$dir/$finalName")) finalName = "$base ($n)$ext".also { n++ }
            val tmp = "$dir/$fileName.part"
            ch.put(input, tmp, ChannelSftp.OVERWRITE)
            ch.rename(tmp, "$dir/$finalName")
            if (mtime > 0) runCatching { ch.setMtime("$dir/$finalName", (mtime / 1000).toInt()) }
            return "$dir/$finalName"
        }

        override fun list(subDir: String): List<RemoteEntry> {
            @Suppress("UNCHECKED_CAST")
            val v = ch.ls(dirPath(subDir)) as java.util.Vector<ChannelSftp.LsEntry>
            return v.filter { it.filename != "." && it.filename != ".." }.map {
                RemoteEntry(it.filename, it.attrs.isDir, it.attrs.size, it.attrs.mTime * 1000L)
            }
        }

        override fun download(subDir: String, fileName: String, out: java.io.OutputStream) {
            ch.get(dirPath(subDir).trimEnd('/') + "/" + fileName, out)
        }

        override fun head(subDir: String, fileName: String, max: Int): ByteArray =
            ch.get(dirPath(subDir).trimEnd('/') + "/" + fileName).use { Transfer.readUpTo(it, max) }

        override fun size(subDir: String, fileName: String): Long? = try {
            ch.stat(dirPath(subDir).trimEnd('/') + "/" + fileName).size
        } catch (e: SftpException) {
            null
        }

        override fun probe() {
            val dir = dirPath("")
            ensureDirs(dir)
            val p = "$dir/.foto_do_slozky_test"
            ch.put(ByteArrayInputStream("ok".toByteArray()), p, ChannelSftp.OVERWRITE)
            ch.rm(p)
        }

        override fun mkdir(subDir: String, name: String) {
            val p = dirPath(subDir).trimEnd('/') + "/" + name
            if (exists(p)) throw IOException("„$name“ už existuje")
            ch.mkdir(p)
        }

        override fun renameDir(subDir: String, from: String, to: String) {
            val d = dirPath(subDir).trimEnd('/')
            if (exists("$d/$to")) throw IOException("„$to“ už existuje")
            ch.rename("$d/$from", "$d/$to")
        }
    }
}

// =====================================================================
//  Stav synchronizace a odesílání
// =====================================================================

/**
 * Neodeslané = všechny fotky a videa ve vybrané složce v telefonu (i v podsložkách),
 * které na daný server ještě nebyly odeslány ani pro něj nebyly zrušeny. Stav se vede zvlášť pro každý server.
 */
object SyncStore {
    data class Item(
        val uri: Uri,
        val name: String,
        val dir: String,        // relativní cesta podsložky, např. "Zakázka 12/2026-12-02"
        val size: Long,
        val modified: Long,
        val isVideo: Boolean,
        val sentTo: String? = null,    // u odeslaných: podsložka na serveru, kam soubor šel (null = neznámo)
        val skipped: Boolean = false   // označeno „Neodesílat“ – zůstává v galerii, Odeslat vše ho přeskočí
    )

    /** Seznam bez serveru: všechny fotky a videa ve složce. */
    const val LOCAL = "_local"
    private const val FILE = "sync_state.json"
    private const val WORK_LEGACY = "smb-upload"
    private const val WORK = "smb-upload-manual"

    /** Průběh odesílání pro seznam a tlačítko (null = nic se neodesílá). */
    data class Progress(
        val uri: String,        // právě odesílaný soubor
        val pct: Int,           // jeho průběh 0–100
        val speed: String,      // např. „2,1 MB/s“
        val index: Int,         // pořadí (od 1)
        val total: Int,         // počet souborů v dávce
        val overallPct: Int     // celkem 0–100 podle velikosti
    )

    val pending = MutableLiveData(0)
    val running = MutableLiveData(false)
    val progress = MutableLiveData<Progress?>(null)
    val status = MutableLiveData<String?>(null)
    /** Zvýší se po každé změně – seznam se podle toho obnoví. */
    val changed = MutableLiveData(0)
    /** Nejnovější neodeslaný soubor (miniatura vlevo od spouště); null = nic neodeslaného. */
    val newest = MutableLiveData<Item?>(null)

    /** fp = „název|velikost“ souboru – podle něj se stav najde i po ručním přesunu do jiné složky. */
    private class State(
        val sent: MutableSet<String> = mutableSetOf(),
        val skip: MutableSet<String> = mutableSetOf(),
        val fp: MutableMap<String, String> = mutableMapOf(),
        /** Kam na server soubor šel: „podsložka/název“ (přesun ani přejmenování v telefonu to nemění). */
        val dst: MutableMap<String, String> = mutableMapOf()
    )

    private var state: MutableMap<String, State>? = null

    @Synchronized
    private fun ensure(ctx: Context): MutableMap<String, State> {
        state?.let { return it }
        val m = mutableMapOf<String, State>()
        val f = ctx.applicationContext.filesDir.resolve(FILE)
        if (f.exists()) try {
            val o = JSONObject(f.readText())
            fun arr(a: JSONArray?, into: MutableSet<String>) {
                if (a != null) for (i in 0 until a.length()) into.add(a.getString(i))
            }
            val p = o.optJSONObject("p")
            if (p != null) {
                for (k in p.keys()) {
                    val s = State()
                    arr(p.getJSONObject(k).optJSONArray("sent"), s.sent)
                    arr(p.getJSONObject(k).optJSONArray("skip"), s.skip)
                    p.getJSONObject(k).optJSONObject("fp")?.let { f -> for (u in f.keys()) s.fp[u] = f.getString(u) }
                    p.getJSONObject(k).optJSONObject("dst")?.let { f -> for (u in f.keys()) s.dst[u] = f.getString(u) }
                    m[k] = s
                }
            } else {
                // formát verze 1.4 – jeden server
                val s = State()
                arr(o.optJSONArray("sent"), s.sent)
                arr(o.optJSONArray("skip"), s.skip)
                m[ServerSettings.LEGACY_ID] = s
            }
        } catch (_: Exception) {
        }
        state = m
        return m
    }

    @Synchronized
    private fun save(ctx: Context) {
        val p = JSONObject()
        ensure(ctx).forEach { (k, s) ->
            val fp = JSONObject()
            s.fp.forEach { (u, v) -> fp.put(u, v) }
            val dst = JSONObject()
            s.dst.forEach { (u, v) -> dst.put(u, v) }
            p.put(k, JSONObject().put("sent", JSONArray(s.sent.toList())).put("skip", JSONArray(s.skip.toList())).put("fp", fp).put("dst", dst))
        }
        ctx.applicationContext.filesDir.resolve(FILE).writeText(JSONObject().put("v", 2).put("p", p).toString())
    }

    @Synchronized
    private fun of(ctx: Context, profileId: String) = ensure(ctx).getOrPut(profileId) { State() }

    @Synchronized
    fun isDone(ctx: Context, profileId: String, uri: Uri): Boolean {
        val s = of(ctx, profileId)
        val k = uri.toString()
        return k in s.sent || k in s.skip
    }

    @Synchronized
    fun isSent(ctx: Context, profileId: String, uri: Uri): Boolean = uri.toString() in of(ctx, profileId).sent

    @Synchronized
    fun isSkipped(ctx: Context, profileId: String, uri: Uri): Boolean = uri.toString() in of(ctx, profileId).skip

    /** „název|velikost“ souboru (null = nejde zjistit). */
    private fun fpOf(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE),
            null, null, null
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) "${c.getString(0)}|${c.getLong(1)}" else null }
    }.getOrNull()

    @Synchronized
    fun markSent(ctx: Context, profileId: String, uri: Uri, remoteDir: String, name: String) {
        val s = of(ctx, profileId)
        s.dst[uri.toString()] = "$remoteDir/$name"
        s.sent.add(uri.toString())
        s.skip.remove(uri.toString())
        fpOf(ctx, uri)?.let { s.fp[uri.toString()] = it }
        save(ctx)
    }

    /** Vrátit soubory do seznamu k odeslání (Odeslat znovu, na serveru chybí). */
    @Synchronized
    fun unmarkSent(ctx: Context, profileId: String, uris: Collection<Uri>) {
        val s = of(ctx, profileId)
        var changed = false
        uris.forEach { if (s.sent.remove(it.toString())) changed = true; s.dst.remove(it.toString()) }
        if (changed) save(ctx)
    }

    /**
     * Zkontroluje, jestli odeslané soubory na serveru pořád jsou (jen čte).
     * Chybějící vrátí k odeslání. [onStep] hlásí (hotovo, celkem). Vrací počet chybějících.
     */
    fun checkServer(ctx: Context, cfg: ServerCfg, items: List<Item>, onStep: (Int, Int) -> Unit, stopped: () -> Boolean): Int {
        val missing = mutableListOf<Uri>()
        try {
            Transfer.open(ctx, cfg) { up ->
                for ((i, it) in items.withIndex()) {
                    if (stopped()) break
                    // hledat tam, kam soubor opravdu šel (v telefonu mohl být přesunutý nebo přejmenovaný)
                    val dst = sentPath(ctx, cfg.id, it.uri)
                    val dir = dst?.substringBeforeLast('/') ?: Transfer.remoteDir(cfg, it.dir)
                    if (up.size(dir, dst?.substringAfterLast('/') ?: it.name) == null) missing += it.uri
                    onStep(i + 1, items.size)
                }
            }
        } finally {
            Transfer.abortHook = null
            if (missing.isNotEmpty()) unmarkSent(ctx, cfg.id, missing)
        }
        return missing.size
    }

    @Synchronized
    private fun sentPath(ctx: Context, profileId: String, uri: Uri): String? = of(ctx, profileId).dst[uri.toString()]

    /** Byl soubor odeslaný na některý server? */
    @Synchronized
    fun isSentAnywhere(ctx: Context, uri: Uri): Boolean = ensure(ctx).values.any { uri.toString() in it.sent }

    /** Soubor přesunutý v aplikaci: stav (odesláno / neodesílat) přejde na nové umístění. */
    /** Převod stavu pro víc přesunutých souborů najednou (jedno uložení). */
    @Synchronized
    fun moveStates(ctx: Context, pairs: List<Pair<Uri, Uri>>) {
        if (pairs.isEmpty()) return
        var changed = false
        val states = ensure(ctx).values
        for ((from, to) in pairs) {
            val a = from.toString(); val b = to.toString()
            for (s in states) {
                if (s.sent.remove(a)) { s.sent.add(b); changed = true }
                if (s.skip.remove(a)) { s.skip.add(b); changed = true }
                s.fp.remove(a)?.let { s.fp[b] = it; changed = true }
                s.dst.remove(a)?.let { s.dst[b] = it; changed = true }
            }
        }
        if (changed) save(ctx)
    }

    @Synchronized
    fun moveState(ctx: Context, from: Uri, to: Uri) {
        val a = from.toString(); val b = to.toString()
        var changed = false
        for (s in ensure(ctx).values) {
            if (s.sent.remove(a)) { s.sent.add(b); changed = true }
            if (s.skip.remove(a)) { s.skip.add(b); changed = true }
            s.fp.remove(a)?.let { s.fp[b] = it; changed = true }
            s.dst.remove(a)?.let { s.dst[b] = it; changed = true }
        }
        if (changed) save(ctx)
    }

    /** Soubor nalezený při procházení složky. */
    private class Raw(val uri: Uri, val name: String, val rel: String, val size: Long, val modified: Long, val isVideo: Boolean) {
        val fp get() = "$name|$size"
    }

    /**
     * Ručně přesunuté soubory (Soubory, PC): soubor zmizel z původního místa a jinde se objevil
     * se stejným názvem a velikostí → převzít jeho stav. Jen když se složku podařilo projít celou.
     */
    @Synchronized
    private fun reconcile(ctx: Context, files: List<Raw>) {
        val seen = files.map { it.uri.toString() }.toHashSet()
        var changed = false
        for (s in ensure(ctx).values) {
            // otisky známých souborů
            for (f in files) {
                val k = f.uri.toString()
                if ((k in s.sent || k in s.skip) && s.fp[k] != f.fp) { s.fp[k] = f.fp; changed = true }
            }
            // zmizelé soubory se známým otiskem
            val orphans = HashMap<String, ArrayDeque<String>>()
            for (k in s.sent + s.skip) {
                if (k in seen) continue
                val fp = s.fp[k] ?: continue
                orphans.getOrPut(fp) { ArrayDeque() }.add(k)
            }
            if (orphans.isEmpty()) continue
            for (f in files) {
                val k = f.uri.toString()
                if (k in s.sent || k in s.skip) continue
                val old = orphans[f.fp]?.removeFirstOrNull() ?: continue
                if (s.sent.remove(old)) s.sent.add(k)
                if (s.skip.remove(old)) s.skip.add(k)
                s.fp.remove(old)
                s.fp[k] = f.fp
                s.dst.remove(old)?.let { d -> s.dst[k] = d }
                changed = true
            }
        }
        if (changed) save(ctx)
    }

    /** Označit / odznačit „Neodesílat“ (soubor zůstává v galerii). */
    @Synchronized
    fun setSkipped(ctx: Context, profileId: String, uris: Collection<Uri>, skip: Boolean) {
        val s = of(ctx, profileId)
        uris.forEach {
            if (skip) {
                s.skip.add(it.toString())
                if (it.toString() !in s.fp) fpOf(ctx, it)?.let { f -> s.fp[it.toString()] = f }
            } else s.skip.remove(it.toString())
        }
        save(ctx)
    }

    @Synchronized
    fun forget(ctx: Context, profileId: String) {
        ensure(ctx).remove(profileId); save(ctx)
    }

    private fun treeUri(ctx: Context): Uri? {
        val s = ctx.getSharedPreferences("nastaveni", Context.MODE_PRIVATE).getString("tree", null) ?: return null
        val uri = Uri.parse(s)
        val ok = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return if (ok) uri else null
    }

    /** Projde složku v telefonu (rekurzivně) a vrátí soubory neodeslané na daný server, nejnovější první. */
    fun scan(ctx: Context, profileId: String?, sent: Boolean = false): List<Item> {
        if (profileId.isNullOrEmpty()) return emptyList()
        val tree = treeUri(ctx) ?: return emptyList()
        val raw = mutableListOf<Raw>()
        var complete = true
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
            } ?: run { complete = false; return }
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
                    if (!isImg && !isVid && mime != "application/pdf") continue   // PDF = naskenovaný dokument
                    val size = if (it.isNull(3)) 0L else it.getLong(3)
                    if (size <= 0L) continue // právě se zapisuje
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    raw += Raw(uri, name, rel, size, if (it.isNull(4)) 0L else it.getLong(4), isVid)
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), "", 0)
        if (complete) reconcile(ctx, raw)
        return raw.filter { isSent(ctx, profileId, it.uri) == sent }
            .map { Item(it.uri, it.name, it.rel, it.size, it.modified, it.isVideo,
                if (sent) sentPath(ctx, profileId, it.uri)?.substringBeforeLast('/') else null,
                isSkipped(ctx, profileId, it.uri)) }
            .sortedByDescending { it.modified }
    }

    /** Všechny soubory ve složce (i podsložkách); null = složku se nepodařilo celou projít. */
    private fun allUris(ctx: Context): Set<String>? {
        val tree = treeUri(ctx) ?: return null
        val out = HashSet<String>()
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE)
        fun walk(docId: String, depth: Int): Boolean {
            if (depth > 8) return true
            val c = try {
                ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId), cols, null, null, null)
            } catch (e: Exception) {
                null
            } ?: return false
            c.use {
                while (it.moveToNext()) {
                    val id = it.getString(0) ?: continue
                    if (it.getString(1) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!walk(id, depth + 1)) return false
                    } else out += DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
                }
            }
            return true
        }
        return if (walk(DocumentsContract.getTreeDocumentId(tree), 0)) out else null
    }

    /**
     * Odebere ze seznamu odeslaných / neodesílat soubory, které už ve složce nejsou.
     * Když se složku nepodaří celou projít, nic nemaže. Vrací true, když proběhlo.
     */
    @Synchronized
    fun prune(ctx: Context): Boolean {
        val existing = allUris(ctx) ?: return false
        val m = ensure(ctx)
        var changed = false
        for (st in m.values) {
            if (st.sent.retainAll(existing)) changed = true
            if (st.skip.retainAll(existing)) changed = true
            if (st.fp.keys.retainAll(existing)) changed = true
            if (st.dst.keys.retainAll(existing)) changed = true
        }
        if (changed) save(ctx)
        return true
    }

    /** Přepočítá počet neodeslaných na aktivní server (volat mimo hlavní vlákno). */
    fun refresh(ctx: Context) {
        val active = ServerSettings.active(ctx)?.takeIf { it.isValid }
        // bez serveru se počítají všechny fotky a videa ve složce (prohlížení a mazání)
        val list = scan(ctx, active?.id ?: LOCAL)
        pending.postValue(list.count { !it.skipped })
        newest.postValue(list.firstOrNull())
        changed.postValue((changed.value ?: 0) + 1)
    }

    /** Při startu aplikace: zrušit automatické pokusy z verze 1.2 i případné zaseknuté odesílání. */
    fun cancelLegacy(ctx: Context) {
        val wm = WorkManager.getInstance(ctx.applicationContext)
        wm.cancelUniqueWork(WORK_LEGACY)
        wm.cancelUniqueWork(WORK)
        running.postValue(false)
    }

    /** Tlačítko Zastavit: zrušit frontu odesílání a přerušit právě běžící přenos. */
    fun stop(ctx: Context) {
        WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(WORK)
        Transfer.abort()
        running.value = false
        progress.value = null
        status.value = "Odesílání zastaveno – soubory zůstávají v seznamu."
    }

    /** Odeslání jen na pokyn uživatele: všechny neodeslané, nebo vybrané položky. Bez automatického opakování. */
    fun start(ctx: Context, profileId: String, uris: List<Uri>? = null) {
        running.value = true
        // seznam souborů do souboru v aplikaci – WorkManager unese jen ~10 kB dat
        // (stovky adres se tam nevejdou a aplikace by spadla)
        val listFile = if (uris.isNullOrEmpty()) null else runCatching {
            val f = java.io.File(ctx.filesDir, "odeslat_${System.currentTimeMillis()}.txt")
            f.writeText(uris.joinToString("\n") { it.toString() })
            f.path
        }.getOrNull()
        val data = Data.Builder()
            .putString("profile", profileId)
            .putBoolean("all", uris == null)
            .putString("urisFile", listFile ?: "")
            .build()
        val req = OneTimeWorkRequestBuilder<UploadWorker>().setInputData(data).build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    const val WORK_AUTO = "auto_upload"

    /** Jen při nabíjení a na Wi-Fi (neměřená síť). */
    fun autoConstraints(): androidx.work.Constraints = androidx.work.Constraints.Builder()
        .setRequiredNetworkType(androidx.work.NetworkType.UNMETERED)
        .setRequiresCharging(true)
        .build()

    /** Volitelné automatické odesílání: zhruba jednou za hodinu, když se telefon nabíjí na Wi-Fi. */
    fun scheduleAuto(ctx: Context, on: Boolean) {
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (!on) { wm.cancelUniqueWork(WORK_AUTO); return }
        val req = androidx.work.PeriodicWorkRequestBuilder<AutoUploadWorker>(1, TimeUnit.HOURS)
            .setConstraints(autoConstraints())
            .build()
        wm.enqueueUniquePeriodicWork(WORK_AUTO, androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Spustí odeslání všech neodeslaných z pozadí (běžící ruční odesílání se nepřeruší). */
    fun startAuto(ctx: Context, profileId: String) {
        val data = Data.Builder()
            .putString("profile", profileId)
            .putBoolean("all", true)
            .putStringArray("uris", emptyArray())
            .build()
        val req = OneTimeWorkRequestBuilder<UploadWorker>().setInputData(data).setConstraints(autoConstraints()).build()
        running.postValue(true)
        WorkManager.getInstance(ctx.applicationContext).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req)
    }
}

/** Automatické odesílání (zapíná se v Nastavení): odešle neodeslané, když se telefon nabíjí na Wi-Fi. */
class AutoUploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!ctx.getSharedPreferences("nastaveni", Context.MODE_PRIVATE).getBoolean("autoUpload", false)) return Result.success()
        val cfg = ServerSettings.active(ctx)?.takeIf { it.isValid } ?: return Result.success()
        if (SyncStore.running.value == true) return Result.success()
        if (SyncStore.scan(ctx, cfg.id).none { !it.skipped }) return Result.success()
        SyncStore.startAuto(ctx, cfg.id)
        return Result.success()
    }
}

class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    // přehled po složkách pro oznámení a okno „Poslední odeslání“
    private var totals: Map<String, Int> = emptyMap()
    private val sentPer = HashMap<String, Int>()
    private var serverTitle = ""

    override fun doWork(): Result {
        val ctx = applicationContext
        try {
            val cfg = ServerSettings.byId(ctx, inputData.getString("profile"))
            if (cfg == null || !cfg.isValid) {
                SyncStore.status.postValue("Server není nastavený – soubory zůstávají v telefonu.")
                return Result.success()
            }
            val all = inputData.getBoolean("all", false)
            val listFile = inputData.getString("urisFile").orEmpty()
            val wanted = (inputData.getStringArray("uris")?.toSet() ?: emptySet()) +
                (if (listFile.isNotEmpty()) runCatching { java.io.File(listFile).readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList()) else emptyList())
            val items = SyncStore.scan(ctx, cfg.id).filter { if (all) !it.skipped else it.uri.toString() in wanted }
            serverTitle = cfg.title
            totals = items.groupingBy { it.dir }.eachCount()
            if (items.isEmpty()) {
                SyncStore.status.postValue("Nic k odeslání.")
                return Result.success()
            }
            var done = 0
            var already = 0
            var lastPath = ""
            // obnova seznamů nejvýš jednou za 3 s (ne po každém souboru – u stovek souborů zbytečná zátěž)
            var lastRefresh = 0L
            fun maybeRefresh() {
                val now = System.currentTimeMillis()
                if (now - lastRefresh > 3000) { lastRefresh = now; SyncStore.refresh(ctx) }
            }
            val totalBytes = items.sumOf { it.size }.coerceAtLeast(1L)
            var bytesBefore = 0L
            // služba v popředí: přenos běží dál i po přepnutí do jiné aplikace
            foreground("Připojuji k ${cfg.title}…", -1)
            Transfer.open(ctx, cfg, step = {
                SyncStore.status.postValue("${cfg.title}: $it")
                foreground(it, -1)
            }) { up ->
                for ((i, item) in items.withIndex()) {
                    if (isStopped) throw IOException("Zastaveno")
                    if (SyncStore.isSent(ctx, cfg.id, item.uri)) continue
                    val label = "${cfg.title}: ${i + 1}/${items.size} ${item.name}"
                    SyncStore.status.postValue("$label – začínám…")
                    val raw: InputStream? = try {
                        Originals.open(ctx, item.uri)   // i s polohou ve fotce
                    } catch (e: FileNotFoundException) {
                        null
                    } catch (e: SecurityException) {
                        null
                    }
                    if (raw == null) {
                        bytesBefore += item.size
                        continue
                    }
                    var lastPct = -1
                    var lastTime = 0L
                    val started = System.currentTimeMillis()
                    val buffered = java.io.BufferedInputStream(raw, 64 * 1024)
                    val input = ProgressInputStream(buffered, { isStopped }) { read ->
                        val pct = if (item.size > 0) (read * 100 / item.size).toInt().coerceIn(0, 100) else 0
                        val now = System.currentTimeMillis()
                        if (pct != lastPct && (now - lastTime > 500 || pct == 100)) {
                            lastPct = pct; lastTime = now
                            val secs = ((now - started) / 1000.0).coerceAtLeast(0.1)
                            val speed = String.format(java.util.Locale("cs", "CZ"), "%.1f MB/s", read / 1e6 / secs)
                            SyncStore.status.postValue("$label – $pct % · $speed")
                            val overall = ((bytesBefore + read) * 100 / totalBytes).toInt().coerceIn(0, 100)
                            SyncStore.progress.postValue(
                                SyncStore.Progress(item.uri.toString(), pct, speed, i + 1, items.size, overall)
                            )
                            foreground("${i + 1}/${items.size} ${item.name} · $speed", pct)
                        }
                    }
                    SyncStore.progress.postValue(SyncStore.Progress(item.uri.toString(), 0, "", i + 1, items.size,
                        (bytesBefore * 100 / totalBytes).toInt().coerceIn(0, 100)))
                    // na serveru bez podsložek podle data (pokud není v profilu zapnuto jinak)
                    val remoteDir = Transfer.remoteDir(cfg, item.dir)
                    // stejný soubor (název i velikost) už na serveru je → nic nenahrávat, nepřepisovat
                    if (up.size(remoteDir, item.name) == item.size) {
                        input.close()
                        bytesBefore += item.size
                        SyncStore.markSent(ctx, cfg.id, item.uri, remoteDir, item.name)
                        sentPer[item.dir] = (sentPer[item.dir] ?: 0) + 1
                        already++
                        done++
                        maybeRefresh()
                        continue
                    }
                    lastPath = input.use { up.upload(remoteDir, item.name, it, item.modified) }
                    bytesBefore += item.size
                    // při shodě názvu dostal soubor na serveru jiný název – „foto (1).jpg“
                    SyncStore.markSent(ctx, cfg.id, item.uri, remoteDir, lastPath.substringAfterLast('/').substringAfterLast('\\'))
                    sentPer[item.dir] = (sentPer[item.dir] ?: 0) + 1
                    if (cfg.deleteAfter) runCatching { DocumentFile.fromSingleUri(ctx, item.uri)?.delete() }
                    done++
                    maybeRefresh()
                }
            }
            SyncStore.status.postValue(
                when {
                    done == 0 -> "${cfg.title}: nic se neodeslalo (soubory v telefonu už nejsou)."
                    already == done -> "✔ ${cfg.title}: vše už na serveru je ($already) – nic se nepřepsalo."
                    done == 1 -> "✔ Odesláno: $lastPath"
                    else -> "✔ ${cfg.title}: odesláno $done, poslední $lastPath" +
                        (if (already > 0) " (už na serveru: $already)" else "")
                }
            )
            saveResult(null)
            if (done > 0) notifyDone("Odesláno na ${cfg.title}", null)
            return Result.success()
        } catch (e: Exception) {
            SyncStore.status.postValue(
                if (isStopped) "Odesílání zastaveno – soubory zůstávají v seznamu." else errorText(e)
            )
            val why = if (isStopped) "Odesílání bylo zastaveno." else errorText(e).removePrefix("✘ ")
            saveResult(why)
            if (!isStopped) notifyDone("Odeslání nedokončeno", why)
            return Result.failure()
        } finally {
            inputData.getString("urisFile")?.takeIf { it.isNotEmpty() }?.let { runCatching { java.io.File(it).delete() } }
            SyncStore.progress.postValue(null)
            SyncStore.refresh(ctx)
            SyncStore.running.postValue(false)
        }
    }

    override fun onStopped() {
        Transfer.abort()
    }

    /** Řádky „složka – odesláno z celkem“. */
    private fun lines(): List<String> = totals.entries.sortedBy { it.key.lowercase() }.map { (dir, total) ->
        "${dir.ifEmpty { "hlavní složka" }} – ${sentPer[dir] ?: 0} z $total"
    }

    /** Výsledek pro okno „Poslední odeslání“ v aplikaci. */
    private fun saveResult(error: String?) {
        runCatching {
            val total = totals.values.sum()
            val sent = sentPer.values.sum()
            val o = org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("server", serverTitle)
                .put("error", error ?: "")
                .put("remaining", (total - sent).coerceAtLeast(0))
                .put("lines", org.json.JSONArray(lines()))
            applicationContext.getSharedPreferences("nastaveni", Context.MODE_PRIVATE)
                .edit().putString(LAST_RESULT, o.toString()).apply()
        }
    }

    /** Oznámení s výsledkem po složkách (zůstane i po zavření aplikace); ťuknutí otevře „Poslední odeslání“. */
    private fun notifyDone(title: String, error: String?) {
        try {
            val ctx = applicationContext
            if (!androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_DONE) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(CHANNEL_DONE, "Výsledek odesílání", android.app.NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = android.app.PendingIntent.getActivity(
                ctx, 1,
                android.content.Intent(ctx, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_LAST_RESULT, true),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val rows = lines()
            val style = androidx.core.app.NotificationCompat.InboxStyle().setBigContentTitle(title)
            rows.take(6).forEach { style.addLine(it) }
            if (rows.size > 6) style.addLine("… a další ${rows.size - 6}")
            if (error != null) style.addLine("⚠ $error")
            val n = androidx.core.app.NotificationCompat.Builder(ctx, CHANNEL_DONE)
                .setSmallIcon(if (error == null) android.R.drawable.stat_sys_upload_done else android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(if (error != null) "⚠ $error" else rows.joinToString(" · "))
                .setStyle(style)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            nm.notify(NOTIF_ID + 1, n)
        } catch (e: Exception) {
            // bez oznámení – výsledek je vidět v aplikaci (Galerie → Poslední odeslání)
        }
    }

    /** Oznámení s průběhem; zároveň drží přenos jako službu v popředí. pct < 0 = neurčitý průběh. */
    private fun foreground(text: String, pct: Int) {
        try {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(CHANNEL, "Odesílání na server", android.app.NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = android.app.PendingIntent.getActivity(
                applicationContext, 0,
                android.content.Intent(applicationContext, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val stop = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
            val n = androidx.core.app.NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Foto do složky – odesílám")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(open)
                .setProgress(100, pct.coerceAtLeast(0), pct < 0)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Zastavit", stop)
                .build()
            val info = if (android.os.Build.VERSION.SDK_INT >= 29)
                androidx.work.ForegroundInfo(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else androidx.work.ForegroundInfo(NOTIF_ID, n)
            setForegroundAsync(info).get()
        } catch (e: Exception) {
            // bez oznámení / služby v popředí přenos pokračuje (jen ho systém může na pozadí brzdit)
        }
    }

    companion object {
        const val CHANNEL = "upload"
        const val CHANNEL_DONE = "upload_done"
        const val LAST_RESULT = "lastUploadResult"
        const val EXTRA_LAST_RESULT = "showLastUpload"
        const val NOTIF_ID = 4711

        /** Srozumitelná hláška; u chyb přihlášení výslovně varovat před dalšími pokusy. */
        fun errorText(e: Throwable): String {
            val m = e.message ?: e.javaClass.simpleName
            return when {
                m.contains("ACCOUNT_LOCKED") || m.contains("0xc0000234", true) ->
                    "✘ Účet je zamčený (příliš mnoho chybných pokusů). Počkej na odemčení nebo kontaktuj IT."
                m.contains("LOGON_FAILURE") || m.contains("WRONG_PASSWORD") || m.contains("PASSWORD_EXPIRED") ||
                    m.contains("ACCOUNT_DISABLED") || m.contains("Authentication failed") ||
                    m.contains("Auth fail", true) || m.contains("přihlášení: 530") || m.contains(" 530 ") ->
                    "✘ Přihlášení odmítnuto – zkontroluj jméno a heslo (ne PIN). Opakované pokusy mohou účet zamknout."
                m.contains("Klíč serveru se změnil") -> "✘ $m"
                m.contains("ACCESS_DENIED") || m.contains("Permission denied", true) || m.contains(": 550") ->
                    "✘ Přístup odepřen – účet nemá právo zápisu do cílové složky. ($m)"
                m.contains("certificate", true) || m.contains("SSLHandshake", true) || m.contains("CertPath", true) ->
                    "✘ Certifikát serveru nejde ověřit. Pokud serveru věříš, zapni u profilu „Přijmout neověřený certifikát“."
                m.contains("failed to connect", true) || m.contains("timed out", true) || m.contains("timeout", true) ||
                    m.contains("refused", true) || m.contains("UnknownHost", true) || m.contains("unreachable", true) ->
                    "✘ Server nedostupný – je telefon ve správné síti? Soubory zůstávají v telefonu. ($m)"
                else -> "✘ Odeslání selhalo: $m"
            }
        }
    }
}

/** Počítá přečtené bajty (průběh v %) a umožní přenos přerušit. */
class ProgressInputStream(
    private val inner: InputStream,
    private val cancelled: () -> Boolean,
    private val onRead: (Long) -> Unit
) : java.io.FilterInputStream(inner) {
    private var total = 0L

    private fun check() {
        if (cancelled()) throw IOException("Zastaveno")
    }

    override fun read(): Int {
        check()
        val b = inner.read()
        if (b >= 0) { total++; onRead(total) }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        check()
        val n = inner.read(b, off, len)
        if (n > 0) { total += n; onRead(total) }
        return n
    }
}
