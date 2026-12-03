package cz.cermak.fotodoslozky

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewView
    private lateinit var grid: GridOverlay
    private lateinit var focusRing: View
    private lateinit var flash: View
    private lateinit var folderText: TextView
    private lateinit var countText: TextView
    private lateinit var uploadBtn: TextView
    private lateinit var lastText: TextView
    private lateinit var recText: TextView
    private lateinit var torchBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var flashBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var flipBtn: TextView
    private lateinit var shutter: View
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var exposureRow: View
    private lateinit var exposureBar: SeekBar
    private lateinit var exposureText: TextView

    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var camera: Camera? = null
    private var torchOn = false
    private var videoMode = false
    private var rotation = Surface.ROTATION_0
    private var zoomStops: List<Float> = emptyList()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val thumbExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private val pending = AtomicInteger(0)
    private var shots = 0
    private var videos = 0
    private val subDirCache = HashMap<String, DocumentFile>()
    private val ui = Handler(Looper.getMainLooper())
    private val hideExposure = Runnable {
        exposureRow.visibility = View.GONE
        focusRing.visibility = View.INVISIBLE
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera()
        else lastText.text = "Bez povolení kamery nejde fotit. Povol ho v Nastavení telefonu → Aplikace → Foto do složky."
    }

    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) lastText.text = "Bez povolení mikrofonu se videa nahrají bez zvuku."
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("nastaveni", MODE_PRIVATE)

        preview = findViewById(R.id.preview)
        grid = findViewById(R.id.grid)
        focusRing = findViewById(R.id.focus_ring)
        flash = findViewById(R.id.flash)
        folderText = findViewById(R.id.folder)
        countText = findViewById(R.id.count)
        uploadBtn = findViewById(R.id.upload)
        lastText = findViewById(R.id.last)
        recText = findViewById(R.id.rec)
        torchBtn = findViewById(R.id.torch)
        settingsBtn = findViewById(R.id.settings)
        flashBtn = findViewById(R.id.flash_mode)
        ratioBtn = findViewById(R.id.ratio)
        gridBtn = findViewById(R.id.grid_toggle)
        flipBtn = findViewById(R.id.flip)
        shutter = findViewById(R.id.shutter)
        modePhoto = findViewById(R.id.mode_photo)
        modeVideo = findViewById(R.id.mode_video)
        zoomRow = findViewById(R.id.zoom_row)
        exposureRow = findViewById(R.id.exposure_row)
        exposureBar = findViewById(R.id.exposure_bar)
        exposureText = findViewById(R.id.exposure_text)

        preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        videoMode = prefs.getBoolean(KEY_VIDEO_MODE, false)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        shutter.setOnClickListener { if (videoMode) toggleRecording() else takePhoto() }
        settingsBtn.setOnClickListener { showSettings() }
        torchBtn.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            updateTorchUi()
        }
        flashBtn.setOnClickListener {
            val next = when (flashMode()) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            prefs.edit().putInt(KEY_FLASH, next).apply()
            imageCapture?.flashMode = next
            updateTopBar()
        }
        ratioBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            prefs.edit().putBoolean(KEY_RATIO_169, !is169()).apply()
            updateTopBar()
            startCamera()
        }
        gridBtn.setOnClickListener {
            prefs.edit().putBoolean(KEY_GRID, !prefs.getBoolean(KEY_GRID, false)).apply()
            updateTopBar()
        }
        flipBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            prefs.edit().putBoolean(KEY_FRONT, !prefs.getBoolean(KEY_FRONT, false)).apply()
            torchOn = false
            startCamera()
        }
        uploadBtn.setOnClickListener { showSyncList() }
        SyncStore.pending.observe(this) { updateUploadBtn() }
        SyncStore.running.observe(this) { updateUploadBtn() }
        SyncStore.status.observe(this) { msg -> if (msg != null) lastText.text = msg }
        SyncStore.cancelLegacy(this)
        modePhoto.setOnClickListener { setMode(false) }
        modeVideo.setOnClickListener { setMode(true) }

        exposureBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val st = camera?.cameraInfo?.exposureState ?: return
                val idx = progress + st.exposureCompensationRange.lower
                camera?.cameraControl?.setExposureCompensationIndex(idx)
                updateExposureText(idx)
                ui.removeCallbacks(hideExposure)
                ui.postDelayed(hideExposure, 4000)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { ui.removeCallbacks(hideExposure) }
            override fun onStopTrackingTouch(sb: SeekBar) { ui.postDelayed(hideExposure, 4000) }
        })

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val zs = camera?.cameraInfo?.zoomState?.value ?: return true
                val r = (zs.zoomRatio * d.scaleFactor).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                camera?.cameraControl?.setZoomRatio(r)
                return true
            }
        })
        val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                focusAt(e.x, e.y)
                return true
            }
        })
        preview.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress && ev.pointerCount == 1) tapDetector.onTouchEvent(ev)
            true
        }

        orientation.enable()
        updateFolderLabel()
        updateTopBar()
        updateModeUi()
        updateCount()

        if (treeUri() == null) pickFolder.launch(null)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        updateFolderLabel()
        refreshPending()
    }

    private fun refreshPending() {
        ioExecutor.execute { SyncStore.refresh(this) }
    }

    override fun onDestroy() {
        orientation.disable()
        recording?.stop()
        ioExecutor.shutdown()
        thumbExecutor.shutdown()
        super.onDestroy()
    }

    /** Tlačítka hlasitosti fungují jako spoušť (u videa start/stop). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) {
                if (videoMode) toggleRecording() else takePhoto()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- kamera ----------

    private fun is169() = prefs.getBoolean(KEY_RATIO_169, false)
    private fun flashMode() = prefs.getInt(KEY_FLASH, ImageCapture.FLASH_MODE_OFF)

    private fun photoStrategy(): ResolutionStrategy {
        val wide = is169()
        return when (prefs.getInt(KEY_PHOTO_RES, 0)) {
            1 -> ResolutionStrategy(
                if (wide) Size(2560, 1440) else Size(2304, 1728),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
            )
            2 -> ResolutionStrategy(
                if (wide) Size(1920, 1080) else Size(1600, 1200),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
            )
            else -> ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
        }
    }

    private fun videoQuality(): Quality = when (prefs.getInt(KEY_VIDEO_Q, 1)) {
        0 -> Quality.UHD
        2 -> Quality.HD
        3 -> Quality.SD
        else -> Quality.FHD
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val wide = is169()
            val ratioStrategy = if (wide) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY

            val pv = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratioStrategy).build())
                .build()
            pv.setSurfaceProvider(preview.surfaceProvider)

            var front = prefs.getBoolean(KEY_FRONT, false)
            if (front && !provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) front = false
            if (!front && !provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) front = true
            val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

            try {
                camera?.cameraInfo?.zoomState?.removeObservers(this)
                provider.unbindAll()
                if (videoMode) {
                    val q = videoQuality()
                    val recorder = Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                        .setAspectRatio(if (wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3)
                        .build()
                    val vc = VideoCapture.withOutput(recorder)
                    vc.targetRotation = rotation
                    camera = provider.bindToLifecycle(this, selector, pv, vc)
                    videoCapture = vc
                    imageCapture = null
                } else {
                    val ic = ImageCapture.Builder()
                        .setCaptureMode(
                            if (prefs.getBoolean(KEY_FAST, true)) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                            else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                        )
                        .setJpegQuality(prefs.getInt(KEY_JPEG, 95))
                        .setFlashMode(flashMode())
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setAspectRatioStrategy(ratioStrategy)
                                .setResolutionStrategy(photoStrategy())
                                .build()
                        )
                        .build()
                    ic.targetRotation = rotation
                    camera = provider.bindToLifecycle(this, selector, pv, ic)
                    imageCapture = ic
                    videoCapture = null
                }
                afterBind()
            } catch (e: Exception) {
                lastText.text = "Kameru se nepodařilo spustit: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun afterBind() {
        val cam = camera ?: return
        val hasFlash = cam.cameraInfo.hasFlashUnit()
        if (!hasFlash) torchOn = false
        torchBtn.visibility = if (hasFlash) View.VISIBLE else View.INVISIBLE
        if (torchOn) cam.cameraControl.enableTorch(true)
        updateTorchUi()

        val ex = cam.cameraInfo.exposureState
        if (ex.isExposureCompensationSupported) {
            exposureBar.max = ex.exposureCompensationRange.upper - ex.exposureCompensationRange.lower
            exposureBar.progress = ex.exposureCompensationIndex - ex.exposureCompensationRange.lower
            updateExposureText(ex.exposureCompensationIndex)
        }
        exposureRow.visibility = View.GONE

        buildZoomButtons()
        cam.cameraInfo.zoomState.observe(this) { updateZoomUi(it.zoomRatio) }
        updateTopBar()
        updateModeUi()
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
                rotation = rot
                imageCapture?.targetRotation = rot
                // během nahrávání se rotace videa už nemění
                if (recording == null) videoCapture?.targetRotation = rot
            }
        }
    }

    // ---------- zoom, ostření, expozice ----------

    private fun buildZoomButtons() {
        zoomRow.removeAllViews()
        val zs = camera?.cameraInfo?.zoomState?.value ?: return
        val stops = mutableListOf<Float>()
        if (zs.minZoomRatio < 0.95f) stops += zs.minZoomRatio
        stops += 1f
        listOf(2f, 5f, 10f).filter { it <= zs.maxZoomRatio + 0.01f }.forEach { stops += it }
        zoomStops = stops
        val size = dp(44)
        for (s in stops) {
            val tv = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.zoom_pill)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = dp(6); marginEnd = dp(6)
                }
                setOnClickListener { camera?.cameraControl?.setZoomRatio(s) }
            }
            zoomRow.addView(tv)
        }
        updateZoomUi(zs.zoomRatio)
    }

    private fun updateZoomUi(ratio: Float) {
        if (zoomStops.isEmpty()) return
        var active = 0
        zoomStops.forEachIndexed { i, s -> if (ratio + 0.01f >= s) active = i }
        for (i in 0 until zoomRow.childCount) {
            val tv = zoomRow.getChildAt(i) as TextView
            if (i == active) {
                tv.text = fmtZoom(ratio)
                tv.setTextColor(ACCENT)
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
            } else {
                tv.text = fmtZoom(zoomStops[i])
                tv.setTextColor(Color.WHITE)
                tv.setTypeface(null, android.graphics.Typeface.NORMAL)
            }
        }
    }

    private fun fmtZoom(v: Float): String {
        val r = (v * 10f).roundToInt() / 10f
        return if (abs(r - r.roundToInt()) < 0.05f) "${r.roundToInt()}×"
        else String.format(Locale("cs", "CZ"), "%.1f×", r)
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(5, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)

        focusRing.x = x - focusRing.width / 2f
        focusRing.y = y - focusRing.height / 2f
        focusRing.visibility = View.VISIBLE
        focusRing.scaleX = 1.4f; focusRing.scaleY = 1.4f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(200).start()

        if (cam.cameraInfo.exposureState.isExposureCompensationSupported) exposureRow.visibility = View.VISIBLE
        ui.removeCallbacks(hideExposure)
        ui.postDelayed(hideExposure, 4000)
    }

    private fun updateExposureText(idx: Int) {
        val step = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat() ?: 0f
        val ev = idx * step
        exposureText.text = if (abs(ev) < 0.05f) "☀ 0" else String.format(Locale("cs", "CZ"), "☀ %+.1f", ev)
    }

    // ---------- režimy ----------

    private fun setMode(video: Boolean) {
        if (recording != null || video == videoMode) return
        videoMode = video
        prefs.edit().putBoolean(KEY_VIDEO_MODE, video).apply()
        if (video && prefs.getBoolean(KEY_AUDIO, true) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) askAudio.launch(Manifest.permission.RECORD_AUDIO)
        updateModeUi()
        startCamera()
    }

    private fun updateModeUi() {
        modePhoto.setTextColor(if (videoMode) Color.WHITE else ACCENT)
        modeVideo.setTextColor(if (videoMode) ACCENT else Color.WHITE)
        modePhoto.setTypeface(null, if (videoMode) android.graphics.Typeface.NORMAL else android.graphics.Typeface.BOLD)
        modeVideo.setTypeface(null, if (videoMode) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        shutter.setBackgroundResource(
            when {
                recording != null -> R.drawable.shutter_rec
                videoMode -> R.drawable.shutter_video
                else -> R.drawable.shutter
            }
        )
        shutter.contentDescription = if (videoMode) "Nahrávat video" else "Vyfotit"
        updateTopBar()
    }

    private fun updateTopBar() {
        val hasFlash = camera?.cameraInfo?.hasFlashUnit() ?: true
        flashBtn.visibility = if (!videoMode && hasFlash) View.VISIBLE else View.GONE
        flashBtn.text = when (flashMode()) {
            ImageCapture.FLASH_MODE_AUTO -> "Blesk: auto"
            ImageCapture.FLASH_MODE_ON -> "Blesk: zap"
            else -> "Blesk: vyp"
        }
        ratioBtn.text = if (is169()) "16:9" else "4:3"
        val gridOn = prefs.getBoolean(KEY_GRID, false)
        gridBtn.alpha = if (gridOn) 1f else 0.6f
        grid.visibility = if (gridOn) View.VISIBLE else View.GONE
        grid.ratio = if (is169()) 16f / 9f else 4f / 3f
        flipBtn.text = if (prefs.getBoolean(KEY_FRONT, false)) "Přední" else "Zadní"
    }

    private fun updateTorchUi() {
        torchBtn.alpha = if (torchOn) 1f else 0.6f
        torchBtn.setTextColor(if (torchOn) ACCENT else Color.WHITE)
    }

    // ---------- focení ----------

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

        val name = fileName(Date(), prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" })
        val remoteDir = subName()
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
                    queueUpload(target, "$name.jpg", remoteDir)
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

    // ---------- video ----------

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        recording?.let {
            it.stop()
            return
        }
        val vc = videoCapture ?: return
        val tree = treeDir()
        if (tree == null) {
            Toast.makeText(this, "Nejdřív vyber složku", Toast.LENGTH_SHORT).show()
            pickFolder.launch(null)
            return
        }
        val prefix = prefs.getString(KEY_PREFIX_VIDEO, "video")!!.ifBlank { "video" }
        val name = fileName(Date(), prefix)
        val remoteDir = subName()
        val target: DocumentFile
        val pfd: ParcelFileDescriptor
        try {
            val dir = targetDir(tree)
            target = dir.createFile("video/mp4", name) ?: throw IllegalStateException("soubor nelze vytvořit")
            pfd = contentResolver.openFileDescriptor(target.uri, "rw") ?: throw IllegalStateException("soubor nelze otevřít")
        } catch (e: Exception) {
            lastText.text = "Neuloženo: ${e.message}. Zkus znovu vybrat složku v Nastavení."
            return
        }

        val wantAudio = prefs.getBoolean(KEY_AUDIO, true)
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var pendingRec = vc.output.prepareRecording(this, FileDescriptorOutputOptions.Builder(pfd).build())
        if (wantAudio && audioOk) pendingRec = pendingRec.withAudioEnabled()

        vc.targetRotation = rotation
        recording = pendingRec.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    recText.text = "● 0:00"
                    recText.visibility = View.VISIBLE
                    lastText.text = if (wantAudio && !audioOk) "Nahrávám bez zvuku – chybí povolení mikrofonu" else "Nahrávám…"
                    setRecordingUi(true)
                }
                is VideoRecordEvent.Status -> {
                    recText.text = "● " + fmtDuration(ev.recordingStats.recordedDurationNanos)
                }
                is VideoRecordEvent.Finalize -> {
                    runCatching { pfd.close() }
                    recording = null
                    recText.visibility = View.GONE
                    setRecordingUi(false)
                    val err = ev.error
                    if (err == VideoRecordEvent.Finalize.ERROR_NONE ||
                        err == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ||
                        err == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED ||
                        err == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                        err == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE
                    ) {
                        videos++
                        updateCount()
                        lastText.text = "Uloženo: ${target.name ?: "$name.mp4"}"
                        queueUpload(target, "$name.mp4", remoteDir)
                        if (prefs.getBoolean(KEY_VIBRATE, true)) vibrate()
                    } else {
                        if (err == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) runCatching { target.delete() }
                        lastText.text = "Chyba videa: ${ev.cause?.message ?: "kód $err"}"
                    }
                }
                else -> {}
            }
        }
    }

    private fun setRecordingUi(rec: Boolean) {
        val en = !rec
        modePhoto.isEnabled = en; modeVideo.isEnabled = en
        flipBtn.isEnabled = en; ratioBtn.isEnabled = en; settingsBtn.isEnabled = en
        val a = if (rec) 0.35f else 1f
        modePhoto.alpha = a; modeVideo.alpha = a; flipBtn.alpha = a; ratioBtn.alpha = a; settingsBtn.alpha = a
        updateModeUi()
    }

    private fun fmtDuration(nanos: Long): String {
        val s = TimeUnit.NANOSECONDS.toSeconds(nanos)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }

    // ---------- soubory ----------

    private fun fileName(d: Date, prefix: String): String =
        prefix.safe() + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(d)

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

    private var serverReady = false

    private fun updateFolderLabel() {
        val tree = treeDir()
        val sub = subName()
        folderText.text = when {
            tree == null -> "Složka není vybraná"
            sub.isEmpty() -> tree.name ?: "Vybraná složka"
            else -> "${tree.name} / $sub"
        }
        serverReady = ServerSettings.active(this)?.isValid == true
        updateUploadBtn()
    }

    private fun updateUploadBtn() {
        val n = SyncStore.pending.value ?: 0
        val busy = SyncStore.running.value == true
        uploadBtn.visibility = if (serverReady || n > 0) View.VISIBLE else View.GONE
        uploadBtn.text = when {
            busy -> "⇪ Odesílám…"
            n > 0 -> "⇪ Odeslat ($n)"
            else -> "⇪ Odesláno"
        }
        uploadBtn.alpha = if (n > 0 || busy) 1f else 0.6f
        uploadBtn.setTextColor(if (n > 0 && !busy) ACCENT else Color.WHITE)
    }

    /** Lze teď odesílat? (server nastaven, případně jen přes Wi-Fi) */
    private fun canSend(): Boolean {
        val cfg = ServerSettings.load(this)
        if (!cfg.isValid) {
            Toast.makeText(this, "Nejdřív nastav server", Toast.LENGTH_SHORT).show()
            showServerSettings()
            return false
        }
        if (cfg.wifiOnly) {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val wifi = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true
            if (!wifi) {
                Toast.makeText(this, "Nejsi na Wi-Fi – odesílání přes data je v nastavení serveru vypnuté.", Toast.LENGTH_LONG).show()
                return false
            }
        }
        return true
    }

    /** Po uložení nového souboru jen přepočítat počet neodeslaných. */
    @Suppress("UNUSED_PARAMETER")
    private fun queueUpload(file: DocumentFile, fallbackName: String, remoteDir: String) {
        refreshPending()
    }

    private fun fmtSize(b: Long): String = when {
        b >= 1_000_000_000L -> String.format(Locale("cs", "CZ"), "%.1f GB", b / 1e9)
        b >= 1_000_000L -> String.format(Locale("cs", "CZ"), "%.1f MB", b / 1e6)
        else -> "${(b / 1000).coerceAtLeast(1)} kB"
    }

    /** Seznam neodeslaných souborů: odeslat / zrušit jednotlivě nebo vše. */
    @SuppressLint("NewApi")
    private fun showSyncList() {
        val profiles = ServerSettings.all(this).filter { it.isValid }
        var target = ServerSettings.active(this)?.takeIf { it.isValid } ?: profiles.firstOrNull()
        if (target == null) {
            Toast.makeText(this, "Nejdřív nastav server", Toast.LENGTH_SHORT).show()
            showServerSettings()
            return
        }
        val items = mutableListOf<SyncStore.Item>()
        val sending = mutableSetOf<String>()
        val thumbs = android.util.LruCache<String, android.graphics.Bitmap>(120)
        val dateFmt = SimpleDateFormat("d.M. HH:mm", Locale("cs", "CZ"))

        val header = TextView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            textSize = 14f
            text = "Načítám…"
        }
        val listView = android.widget.ListView(this)

        class Holder(
            val img: android.widget.ImageView,
            val name: TextView,
            val info: TextView,
            val send: TextView,
            val skip: TextView
        ) { var key: String = "" }

        lateinit var adapter: android.widget.BaseAdapter

        fun updateHeader() {
            val total = items.sumOf { it.size }
            header.text = if (items.isEmpty()) "Vše je odesláno. 👍"
            else "Neodesláno: ${items.size} (${fmtSize(total)})" +
                (if (SyncStore.running.value == true) " · odesílám…" else "")
        }

        fun reload() {
            ioExecutor.execute {
                val list = SyncStore.scan(this, target!!.id)
                runOnUiThread {
                    items.clear(); items.addAll(list)
                    sending.retainAll(list.map { it.uri.toString() }.toSet())
                    updateHeader()
                    adapter.notifyDataSetChanged()
                }
            }
        }

        adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int): Any = items[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val row: View
                val h: Holder
                if (convertView == null) {
                    val img = android.widget.ImageView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(0xFF333333.toInt())
                    }
                    val name = TextView(this@MainActivity).apply { textSize = 14f; setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
                    val info = TextView(this@MainActivity).apply { textSize = 12f; alpha = 0.7f; setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END }
                    val texts = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), 0, dp(4), 0)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        addView(name); addView(info)
                    }
                    fun action(t: String) = TextView(this@MainActivity).apply {
                        text = t; textSize = 14f; gravity = Gravity.CENTER
                        setPadding(dp(10), dp(12), dp(10), dp(12))
                        setTextColor(ACCENT)
                    }
                    val send = action("Odeslat")
                    val skip = action("✕")
                    row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(16), dp(6), dp(8), dp(6))
                        addView(img); addView(texts); addView(send); addView(skip)
                    }
                    h = Holder(img, name, info, send, skip)
                    row.tag = h
                } else {
                    row = convertView
                    h = row.tag as Holder
                }

                val item = items[position]
                val key = item.uri.toString()
                h.key = key
                h.name.text = (if (item.isVideo) "▶ " else "") + item.name
                h.info.text = listOf(
                    item.dir.ifEmpty { "/" },
                    fmtSize(item.size),
                    if (item.modified > 0) dateFmt.format(Date(item.modified)) else ""
                ).filter { it.isNotEmpty() }.joinToString(" · ")

                val isSending = key in sending
                h.send.text = if (isSending) "čeká…" else "Odeslat"
                h.send.isEnabled = !isSending
                h.send.alpha = if (isSending) 0.5f else 1f
                h.send.setOnClickListener {
                    if (!canSend()) return@setOnClickListener
                    sending += key
                    notifyDataSetChanged()
                    SyncStore.start(this@MainActivity, target!!.id, listOf(item.uri))
                }
                h.skip.setOnClickListener {
                    SyncStore.markSkipped(this@MainActivity, target!!.id, listOf(item.uri))
                    items.remove(item)
                    updateHeader()
                    notifyDataSetChanged()
                    refreshPending()
                }

                // náhled
                val cached = thumbs.get(key)
                h.img.setImageBitmap(cached)
                if (cached == null && Build.VERSION.SDK_INT >= 29) {
                    thumbExecutor.execute {
                        val bmp = runCatching {
                            contentResolver.loadThumbnail(item.uri, Size(dp(112), dp(112)), null)
                        }.getOrNull() ?: return@execute
                        thumbs.put(key, bmp)
                        runOnUiThread { if (h.key == key) h.img.setImageBitmap(bmp) }
                    }
                }
                return row
            }
        }
        listView.adapter = adapter

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (profiles.size > 1) {
            // výběr cílového serveru
            val pick = Spinner(this).apply {
                adapter = ArrayAdapter(
                    this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    profiles.map { "Cíl: " + it.title + " (" + it.proto.name + ")" }
                )
                setSelection(profiles.indexOfFirst { it.id == target!!.id }.coerceAtLeast(0))
                setPadding(dp(16), dp(4), dp(16), 0)
                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        val t = profiles[pos]
                        if (t.id == target!!.id) return
                        target = t
                        ServerSettings.setActive(this@MainActivity, t.id)
                        sending.clear()
                        header.text = "Načítám…"
                        reload()
                        refreshPending()
                    }
                    override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
                }
            }
            box.addView(pick)
        } else {
            header.text = "Cíl: ${target!!.title} – načítám…"
        }
        box.addView(header)
        box.addView(listView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(420)))

        val dlg = AlertDialog.Builder(this)
            .setTitle("K odeslání na server")
            .setView(box)
            .setPositiveButton("Odeslat vše", null)
            .setNeutralButton("Zrušit vše", null)
            .setNegativeButton("Zavřít", null)
            .show()

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (items.isEmpty() || !canSend()) return@setOnClickListener
            items.forEach { sending += it.uri.toString() }
            adapter.notifyDataSetChanged()
            SyncStore.start(this, target!!.id)
        }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (items.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setMessage("Zrušit odeslání všech ${items.size} souborů? V telefonu zůstanou, jen se už nebudou nabízet k odeslání.")
                .setPositiveButton("Zrušit vše") { _, _ ->
                    SyncStore.markSkipped(this, target!!.id, items.map { it.uri })
                    items.clear()
                    updateHeader()
                    adapter.notifyDataSetChanged()
                    refreshPending()
                }
                .setNegativeButton("Ponechat", null)
                .show()
        }

        // obnovovat seznam během odesílání
        val obs = androidx.lifecycle.Observer<Int> { reload() }
        SyncStore.changed.observe(this, obs)
        dlg.setOnDismissListener { SyncStore.changed.removeObserver(obs) }
        reload()
    }

    private fun updateCount() {
        val p = pending.get()
        val photoWord = when {
            shots == 1 -> "fotka"
            shots in 2..4 -> "fotky"
            else -> "fotek"
        }
        val videoWord = when {
            videos == 1 -> "video"
            videos in 2..4 -> "videa"
            else -> "videí"
        }
        var t = "$shots $photoWord"
        if (videos > 0) t += " · $videos $videoWord"
        if (p > 0) t += " · ukládám $p"
        countText.text = t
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

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun showSettings() {
        if (recording != null) return
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad, 0, 0) }
        fun spinner(items: List<String>, sel: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(sel.coerceIn(0, items.size - 1))
        }

        val prefix = EditText(this).apply {
            setText(prefs.getString(KEY_PREFIX, "foto")); hint = "foto"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val prefixVideo = EditText(this).apply {
            setText(prefs.getString(KEY_PREFIX_VIDEO, "video")); hint = "video"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val sub = EditText(this).apply {
            setText(prefs.getString(KEY_SUB, "")); hint = "např. Zakázka 1234 (prázdné = žádná)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val byDate = CheckBox(this).apply {
            text = "Podsložka podle data (" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ")"
            isChecked = prefs.getBoolean(KEY_BY_DATE, false)
        }

        val photoRes = spinner(listOf("Maximální", "Střední (~4 MPx)", "Nízká (~2 MPx)"), prefs.getInt(KEY_PHOTO_RES, 0))
        val jpegValues = listOf(100, 95, 90, 85, 75)
        val jpeg = spinner(
            listOf("100 % (nejlepší, největší soubory)", "95 %", "90 %", "85 %", "75 % (nejmenší soubory)"),
            jpegValues.indexOf(prefs.getInt(KEY_JPEG, 95)).let { if (it < 0) 1 else it }
        )
        val fast = CheckBox(this).apply {
            text = "Rychlé focení (vypnuto = vyšší kvalita, pomalejší)"
            isChecked = prefs.getBoolean(KEY_FAST, true)
        }
        val videoQ = spinner(listOf("4K (UHD 2160p)", "Full HD 1080p", "HD 720p", "SD 480p"), prefs.getInt(KEY_VIDEO_Q, 1))
        val audio = CheckBox(this).apply { text = "Nahrávat zvuk u videa"; isChecked = prefs.getBoolean(KEY_AUDIO, true) }
        val vib = CheckBox(this).apply { text = "Zavibrovat po uložení"; isChecked = prefs.getBoolean(KEY_VIBRATE, true) }
        val folderBtn = Button(this).apply {
            text = "Změnit složku…"
            setOnClickListener { pickFolder.launch(treeUri()) }
        }

        val serverBtn = Button(this).apply {
            setOnClickListener { showServerSettings() }
            text = "Servery…"
        }
        box.addView(label("Složka v telefonu: " + (treeDir()?.name ?: "nevybraná")))
        box.addView(folderBtn)
        box.addView(label("Server: " + (ServerSettings.active(this)?.let { it.title + " (" + it.proto.name + ")" } ?: "nenastavený")))
        box.addView(serverBtn)
        box.addView(label("Podsložka"))
        box.addView(sub)
        box.addView(byDate)
        box.addView(label("Začátek názvu fotek"))
        box.addView(prefix)
        box.addView(label("Začátek názvu videí"))
        box.addView(prefixVideo)
        box.addView(label("Rozlišení fotek"))
        box.addView(photoRes)
        box.addView(label("Kvalita JPEG"))
        box.addView(jpeg)
        box.addView(fast)
        box.addView(label("Kvalita videa (když ji telefon neumí, použije nejbližší nižší)"))
        box.addView(videoQ)
        box.addView(audio)
        box.addView(vib)

        AlertDialog.Builder(this)
            .setTitle("Nastavení")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Uložit") { _, _ ->
                prefs.edit()
                    .putString(KEY_PREFIX, prefix.text.toString().trim())
                    .putString(KEY_PREFIX_VIDEO, prefixVideo.text.toString().trim())
                    .putString(KEY_SUB, sub.text.toString().trim())
                    .putBoolean(KEY_BY_DATE, byDate.isChecked)
                    .putInt(KEY_PHOTO_RES, photoRes.selectedItemPosition)
                    .putInt(KEY_JPEG, jpegValues[jpeg.selectedItemPosition])
                    .putBoolean(KEY_FAST, fast.isChecked)
                    .putInt(KEY_VIDEO_Q, videoQ.selectedItemPosition)
                    .putBoolean(KEY_AUDIO, audio.isChecked)
                    .putBoolean(KEY_VIBRATE, vib.isChecked)
                    .apply()
                subDirCache.clear()
                updateFolderLabel()
                if (videoMode && audio.isChecked &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                ) askAudio.launch(Manifest.permission.RECORD_AUDIO)
                startCamera()
            }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    /** Seznam serverových profilů: výběr aktivního, úprava, přidání. */
    private fun showServerSettings() {
        val list = ServerSettings.all(this)
        if (list.isEmpty()) {
            editServer(null)
            return
        }
        val activeId = ServerSettings.active(this)?.id
        val labels = list.map { (if (it.id == activeId) "● " else "○ ") + it.title + "\n   " + it.proto.name + " · " + it.display }
        AlertDialog.Builder(this)
            .setTitle("Servery (● = aktivní)")
            .setItems(labels.toTypedArray()) { _, i ->
                val c = list[i]
                AlertDialog.Builder(this)
                    .setTitle(c.title)
                    .setItems(arrayOf("Nastavit jako aktivní", "Upravit…")) { _, which ->
                        if (which == 0) {
                            ServerSettings.setActive(this, c.id)
                            updateFolderLabel()
                            refreshPending()
                            lastText.text = "Aktivní server: ${c.title}"
                        } else editServer(c)
                    }
                    .show()
            }
            .setPositiveButton("Přidat server…") { _, _ -> editServer(null) }
            .setNegativeButton("Zavřít", null)
            .show()
    }

    /** Úprava / založení profilu serveru (SMB, FTP, FTPS, SFTP). */
    private fun editServer(existing: ServerCfg?) {
        val cfg = existing ?: ServerCfg(name = if (ServerSettings.all(this).isEmpty()) "Firma" else "")
        var learnedKey: String? = cfg.hostKey.ifEmpty { null }
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad, 0, 0) }

        val name = EditText(this).apply {
            setText(cfg.name); hint = "např. Firma, Domů, NAS"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val protos = Proto.entries
        val type = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, protos.map { it.label })
            setSelection(protos.indexOf(cfg.proto))
        }
        val address = EditText(this).apply {
            setText(cfg.address)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val addrHelp = TextView(this).apply { textSize = 12f; alpha = 0.7f }
        val domainLabel = label("Doména (jen SMB, nepovinné)")
        val domain = EditText(this).apply {
            setText(cfg.domain); hint = "např. KOPOSKO"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val user = EditText(this).apply {
            setText(cfg.user); hint = "uživatel (prázdné = host / anonymous)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val pass = EditText(this).apply {
            setText(cfg.password); hint = "heslo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val trust = CheckBox(this).apply {
            text = "Přijmout neověřený certifikát (self-signed)"; isChecked = cfg.trustAll
        }
        val wifi = CheckBox(this).apply { text = "Odesílat jen přes Wi-Fi"; isChecked = cfg.wifiOnly }
        val del = CheckBox(this).apply { text = "Po odeslání smazat z telefonu"; isChecked = cfg.deleteAfter }
        val note = TextView(this).apply {
            text = "Fotky a videa se ukládají do složky v telefonu. Na server je odešle až tlačítko ⇪ Odeslat nahoře – nic se neodesílá samo."
            setPadding(0, pad, 0, 0); textSize = 13f
        }

        fun updateType() {
            val pr = protos[type.selectedItemPosition]
            address.hint = pr.hint
            addrHelp.text = when (pr) {
                Proto.SMB -> "Stejně jako ve Windows: \\\\server\\sdílená_složka\\podsložka"
                Proto.SFTP -> "server[:port]/cesta od kořene serveru; bez cesty = domovská složka. Port výchozí 22."
                else -> "server[:port]/cesta; bez cesty = složka po přihlášení. Port výchozí 21."
            }
            val smb = pr == Proto.SMB
            domainLabel.visibility = if (smb) View.VISIBLE else View.GONE
            domain.visibility = if (smb) View.VISIBLE else View.GONE
            trust.visibility = if (pr == Proto.FTPS) View.VISIBLE else View.GONE
        }
        type.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = updateType()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        box.addView(label("Název"))
        box.addView(name)
        box.addView(label("Typ"))
        box.addView(type)
        box.addView(label("Adresa"))
        box.addView(address)
        box.addView(addrHelp)
        box.addView(domainLabel)
        box.addView(domain)
        box.addView(label("Uživatel"))
        box.addView(user)
        box.addView(label("Heslo"))
        box.addView(pass)
        box.addView(trust)
        box.addView(wifi)
        box.addView(del)
        box.addView(note)
        updateType()

        fun current(): ServerCfg {
            val pr = protos[type.selectedItemPosition]
            val addr = address.text.toString().trim()
            val sameTarget = existing != null && existing.proto == pr && existing.address.trim() == addr
            return cfg.copy(
                name = name.text.toString().trim(),
                proto = pr,
                address = addr,
                domain = if (pr == Proto.SMB) domain.text.toString().trim() else "",
                user = user.text.toString().trim(),
                password = pass.text.toString(),
                trustAll = pr == Proto.FTPS && trust.isChecked,
                wifiOnly = wifi.isChecked,
                deleteAfter = del.isChecked,
                // otisk klíče platí jen pro stejný server
                hostKey = if (pr == Proto.SFTP && (sameTarget || learnedKey != cfg.hostKey)) learnedKey ?: "" else ""
            )
        }

        if (existing != null) {
            box.addView(Button(this).apply {
                text = "Smazat tento server"
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("Smazat server „${existing.title}“? Soubory v telefonu zůstanou.")
                        .setPositiveButton("Smazat") { _, _ ->
                            ServerSettings.delete(this@MainActivity, existing.id)
                            SyncStore.forget(this@MainActivity, existing.id)
                            updateFolderLabel()
                            refreshPending()
                            Toast.makeText(this@MainActivity, "Server smazán", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Ponechat", null)
                        .show()
                }
            })
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Nový server" else "Upravit server")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Uložit", null)
            .setNeutralButton("Vyzkoušet", null)
            .setNegativeButton("Zrušit", null)
            .show()

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val c = current()
            if (!c.isValid) {
                note.text = "✘ Vyplň adresu" + (if (c.proto == Proto.SMB) " ve tvaru \\\\server\\sdílená_složka" else "")
                return@setOnClickListener
            }
            ServerSettings.save(this, c)
            if (existing == null || ServerSettings.all(this).size == 1) ServerSettings.setActive(this, c.id)
            updateFolderLabel()
            refreshPending()
            dlg.dismiss()
        }

        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { btn ->
            val c = current()
            if (!c.isValid) {
                note.text = "✘ Vyplň adresu serveru"
                return@setOnClickListener
            }
            btn.isEnabled = false
            note.text = "Zkouším připojení k ${c.display}…"
            ioExecutor.execute {
                val msg = try {
                    val (m, key) = Transfer.test(this, c)
                    if (key != null) learnedKey = key
                    "✔ $m"
                } catch (e: Exception) {
                    UploadWorker.errorText(e)
                }
                runOnUiThread {
                    btn.isEnabled = true
                    note.text = msg
                }
            }
        }
    }

    private fun String.safe() = replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim()

    companion object {
        val ACCENT: Int = Color.rgb(0xFF, 0xD5, 0x4F)
        const val KEY_TREE = "tree"
        const val KEY_PREFIX = "prefix"
        const val KEY_PREFIX_VIDEO = "prefixVideo"
        const val KEY_SUB = "sub"
        const val KEY_BY_DATE = "byDate"
        const val KEY_FAST = "fast"
        const val KEY_VIBRATE = "vibrate"
        const val KEY_JPEG = "jpeg"
        const val KEY_FLASH = "flash"
        const val KEY_RATIO_169 = "ratio169"
        const val KEY_GRID = "grid"
        const val KEY_FRONT = "front"
        const val KEY_PHOTO_RES = "photoRes"
        const val KEY_VIDEO_Q = "videoQ"
        const val KEY_AUDIO = "audio"
        const val KEY_VIDEO_MODE = "videoMode"
    }
}
