package cz.cermak.fotodoslozky

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewView
    private lateinit var flash: View
    private lateinit var folderText: TextView
    private lateinit var countText: TextView
    private lateinit var lastText: TextView
    private lateinit var torchBtn: Button

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var torchOn = false
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private var shots = 0
    private val subDirCache = HashMap<String, DocumentFile>()

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera()
        else lastText.text = "Bez povolení kamery nejde fotit. Povol ho v Nastavení telefonu → Aplikace → Foto do složky."
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            // uvolnit staré oprávnění, ať se nehromadí
            prefs.getString(KEY_TREE, null)?.let { old ->
                if (old != uri.toString()) runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(old), flags) }
            }
            contentResolver.takePersistableUriPermission(uri, flags)
            prefs.edit().putString(KEY_TREE, uri.toString()).apply()
            subDirCache.clear()
            updateFolderLabel()
        } else if (treeUri() == null) {
            lastText.text = "Vyber složku, kam se mají fotky ukládat (tlačítko Nastavení)."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("nastaveni", MODE_PRIVATE)

        preview = findViewById(R.id.preview)
        flash = findViewById(R.id.flash)
        folderText = findViewById(R.id.folder)
        countText = findViewById(R.id.count)
        lastText = findViewById(R.id.last)
        torchBtn = findViewById(R.id.torch)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        findViewById<View>(R.id.shutter).setOnClickListener { takePhoto() }
        findViewById<Button>(R.id.settings).setOnClickListener { showSettings() }
        torchBtn.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            torchBtn.alpha = if (torchOn) 1f else 0.6f
        }

        orientation.enable()
        updateFolderLabel()
        updateCount()

        if (treeUri() == null) pickFolder.launch(null)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        updateFolderLabel()
    }

    override fun onDestroy() {
        orientation.disable()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    /** Tlačítka hlasitosti fungují jako spoušť. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) takePhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- kamera ----------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val ic = ImageCapture.Builder()
                .setCaptureMode(
                    if (prefs.getBoolean(KEY_FAST, true)) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                    else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                )
                .setJpegQuality(prefs.getInt(KEY_JPEG, 92))
                .build()
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, ic)
                imageCapture = ic
                torchBtn.visibility = if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.GONE
                if (torchOn) camera?.cameraControl?.enableTorch(true)
            } catch (e: Exception) {
                lastText.text = "Kameru se nepodařilo spustit: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) return
                val rot = when (deg) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rot
            }
        }
    }

    // ---------- focení a ukládání ----------

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val tree = treeDir()
        if (tree == null) {
            Toast.makeText(this, "Nejdřív vyber složku", Toast.LENGTH_SHORT).show()
            pickFolder.launch(null)
            return
        }
        blink()
        pending.incrementAndGet()
        updateCount()

        val name = fileName(Date())
        val target: DocumentFile
        val out: OutputStream
        try {
            val dir = targetDir(tree)
            // bez přípony – Android doplní .jpg a při shodě názvu přidá (1), (2)…
            target = dir.createFile("image/jpeg", name) ?: throw IllegalStateException("soubor nelze vytvořit")
            out = contentResolver.openOutputStream(target.uri) ?: throw IllegalStateException("soubor nelze otevřít")
        } catch (e: Exception) {
            pending.decrementAndGet()
            updateCount()
            lastText.text = "Neuloženo: ${e.message}. Zkus znovu vybrat složku v Nastavení."
            return
        }

        val opts = ImageCapture.OutputFileOptions.Builder(out).build()
        ic.takePicture(opts, ioExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                runCatching { out.close() }
                runOnUiThread {
                    pending.decrementAndGet()
                    shots++
                    updateCount()
                    lastText.text = "Uloženo: ${target.name ?: "$name.jpg"}"
                    if (prefs.getBoolean(KEY_VIBRATE, true)) vibrate()
                }
            }

            override fun onError(e: ImageCaptureException) {
                runCatching { out.close() }
                runCatching { target.delete() }
                runOnUiThread {
                    pending.decrementAndGet()
                    updateCount()
                    lastText.text = "Chyba při focení: ${e.message}"
                }
            }
        })
    }

    private fun fileName(d: Date): String {
        val prefix = prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" }.safe()
        return prefix + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(d)
    }

    private fun subName(): String {
        val custom = prefs.getString(KEY_SUB, "")!!.trim().safe()
        val byDate = prefs.getBoolean(KEY_BY_DATE, false)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return listOf(custom, if (byDate) date else "").filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun targetDir(tree: DocumentFile): DocumentFile {
        val sub = subName()
        if (sub.isEmpty()) return tree
        subDirCache[sub]?.let { if (it.exists()) return it }
        var dir = tree
        for (part in sub.split("/")) {
            dir = dir.findFile(part)?.takeIf { it.isDirectory }
                ?: dir.createDirectory(part)
                ?: throw IllegalStateException("podsložku $part nelze vytvořit")
        }
        subDirCache[sub] = dir
        return dir
    }

    private fun treeUri(): Uri? {
        val s = prefs.getString(KEY_TREE, null) ?: return null
        val uri = Uri.parse(s)
        val ok = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        return if (ok) uri else null
    }

    private fun treeDir(): DocumentFile? = treeUri()?.let { DocumentFile.fromTreeUri(this, it) }

    // ---------- UI ----------

    private fun updateFolderLabel() {
        val tree = treeDir()
        val sub = subName()
        folderText.text = when {
            tree == null -> "Složka není vybraná"
            sub.isEmpty() -> tree.name ?: "Vybraná složka"
            else -> "${tree.name} / $sub"
        }
    }

    private fun updateCount() {
        val p = pending.get()
        val word = when {
            shots == 1 -> "fotka"
            shots in 2..4 -> "fotky"
            else -> "fotek"
        }
        countText.text = "$shots $word" + if (p > 0) " · ukládám $p" else ""
    }

    private fun blink() {
        flash.animate().cancel()
        flash.alpha = 0.7f
        flash.animate().alpha(0f).setDuration(180).start()
    }

    private fun vibrate() {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
        v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 0) }

        val prefix = EditText(this).apply {
            setText(prefs.getString(KEY_PREFIX, "foto")); hint = "foto"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val sub = EditText(this).apply {
            setText(prefs.getString(KEY_SUB, "")); hint = "např. Zakázka 1234 (prázdné = žádná)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val byDate = CheckBox(this).apply { text = "Podsložka podle data (2026-12-02)"; isChecked = prefs.getBoolean(KEY_BY_DATE, false) }
        val fast = CheckBox(this).apply { text = "Rychlé focení (vypnuto = vyšší kvalita, pomalejší)"; isChecked = prefs.getBoolean(KEY_FAST, true) }
        val vib = CheckBox(this).apply { text = "Zavibrovat po uložení"; isChecked = prefs.getBoolean(KEY_VIBRATE, true) }
        val folderBtn = Button(this).apply {
            text = "Změnit složku…"
            setOnClickListener { pickFolder.launch(treeUri()) }
        }

        box.addView(label("Složka: " + (treeDir()?.name ?: "nevybraná")))
        box.addView(folderBtn)
        box.addView(label("Začátek názvu souboru"))
        box.addView(prefix)
        box.addView(label("Podsložka"))
        box.addView(sub)
        box.addView(byDate)
        box.addView(fast)
        box.addView(vib)

        AlertDialog.Builder(this)
            .setTitle("Nastavení")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Uložit") { _, _ ->
                val fastChanged = fast.isChecked != prefs.getBoolean(KEY_FAST, true)
                prefs.edit()
                    .putString(KEY_PREFIX, prefix.text.toString().trim())
                    .putString(KEY_SUB, sub.text.toString().trim())
                    .putBoolean(KEY_BY_DATE, byDate.isChecked)
                    .putBoolean(KEY_FAST, fast.isChecked)
                    .putBoolean(KEY_VIBRATE, vib.isChecked)
                    .apply()
                subDirCache.clear()
                updateFolderLabel()
                if (fastChanged) startCamera()
            }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    private fun String.safe() = replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim()

    companion object {
        const val KEY_TREE = "tree"
        const val KEY_PREFIX = "prefix"
        const val KEY_SUB = "sub"
        const val KEY_BY_DATE = "byDate"
        const val KEY_FAST = "fast"
        const val KEY_VIBRATE = "vibrate"
        const val KEY_JPEG = "jpeg"
    }
}
