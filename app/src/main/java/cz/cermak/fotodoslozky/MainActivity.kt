package cz.cermak.fotodoslozky

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.DocumentsContract
import android.text.InputType
import android.util.Range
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
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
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

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class MainActivity : ComponentActivity() {

    enum class Mode(val label: String) { PRO("PRO"), NIGHT("NOC"), PHOTO("FOTO"), PORTRAIT("PORTRÉT"), VIDEO("VIDEO"), PANO("PANORAMA") }

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewView
    private lateinit var grid: GridOverlay
    private lateinit var level: LevelView
    private lateinit var focusRing: View
    private lateinit var flash: View
    private lateinit var countdownText: TextView
    private lateinit var folderText: TextView
    private lateinit var countText: TextView
    private lateinit var quickBar: View
    private lateinit var quickToggle: android.widget.ImageView
    private lateinit var quickActive: TextView
    private lateinit var zoomBox: View
    private lateinit var pauseBtn: TextView
    private var recPaused = false
    private lateinit var lastText: TextView
    private lateinit var recText: TextView
    private lateinit var lockLabel: TextView
    private lateinit var updatePill: TextView
    private lateinit var palmLabel: TextView
    private val palm by lazy { PalmGesture(this) }
    private lateinit var faceFocus: FaceFocus
    private lateinit var faceOverlay: FaceOverlay
    private lateinit var tapTracker: TapTracker
    /** Do kdy se gesto dlaně ignoruje (odpočet + chvíle po vyfocení). */
    private var palmBlockedUntil = 0L
    private lateinit var torchBtn: TextView
    private lateinit var settingsBtn: TextView
    private lateinit var photosBtn: TextView
    private lateinit var thumbBox: View
    private lateinit var lastThumb: android.widget.ImageView
    private lateinit var thumbBadge: TextView
    private var lastThumbKey: String? = null
    /** Snímek spustil časovač (nebo dlaň) – pro zvuk závěrky platí nastavení časovače. */
    private var timerShot = false
    /** Vlastní zvuky (cvaknutí, pípnutí) – hrají jako oznámení, hlasitost řídí posuvník Oznámení. */
    private val sounds by lazy {
        android.media.SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .build()
    }
    private var soundClick = 0
    private var soundBeep = 0

    private fun loadSounds() {
        if (soundClick != 0) return
        soundClick = sounds.load(this, R.raw.shutter_click, 1)
        soundBeep = sounds.load(this, R.raw.countdown_beep, 1)
    }

    private fun playSound(id: Int) {
        if (id == 0) return
        val v = prefs.getInt(KEY_SOUND_VOL, 80) / 100f
        if (v > 0f) runCatching { sounds.play(id, v, v, 1, 0, 1f) }
    }
    /** Okolní světlo v luxech ze snímače (null = telefon snímač nemá / zatím neměřeno). */
    private var ambientLux: Float? = null
    private val lightListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) { ambientLux = e.values.firstOrNull() }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }
    /** Naplánovaná bliknutí LED během odpočtu (při zrušení se odstraní). */
    private val blinkRuns = mutableListOf<Runnable>()
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var ratioBtn: TextView
    private lateinit var hdrBtn: TextView
    private lateinit var palmBtn: TextView
    private lateinit var resBtn: TextView
    private lateinit var flipBtn: TextView
    private lateinit var shutter: View
    private lateinit var floatShutter: View
    private lateinit var snapBtn: View
    private lateinit var thumbInner: View
    private lateinit var filterBtn: TextView
    private lateinit var scanBtn: TextView
    private lateinit var qrPill: TextView
    private lateinit var scanPill: TextView
    private lateinit var sceneBox: View
    private lateinit var portraitPanel: LinearLayout
    private lateinit var filterPanel: LinearLayout
    private lateinit var panoView: PanoView
    /** Telefon umí měnit sílu rozmazání od výrobce. */
    private var strengthOk = false
    private lateinit var modeRow: LinearLayout
    private lateinit var zoomRow: LinearLayout
    private lateinit var zoomSliderRow: View
    private lateinit var zoomSlider: SeekBar
    private lateinit var zoomSliderText: TextView
    private lateinit var exposureRow: View
    private lateinit var exposureBar: SeekBar
    private lateinit var exposureText: TextView
    private lateinit var proPanel: View
    private lateinit var proChips: LinearLayout
    private lateinit var proBarRow: View
    private lateinit var proBar: SeekBar
    private lateinit var proValue: TextView

    private var cameraProvider: ProcessCameraProvider? = null
    /** Počet otevřených dialogů (nastavení, seznam k odeslání) – kamera mezitím neběží. */
    private var openDialogs = 0
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var camera: Camera? = null
    private var caps: CameraCaps? = null
    private var extensions: ExtensionsManager? = null
    private var extensionsTried = false
    private var bokehAvailable = false
    private var nightAvailable = false
    private var hdrAvailable = false
    /** Portrét právě běží přes rozšíření telefonu (jinak softwarové rozmazání). */
    private var bokehActive = false
    /** Snímek přes rozšíření Samsungu (noc / portrét / HDR) – ukládání trvá déle. */
    private var extActive = false
    /** Probíhá dlouhé ukládání: obraz je zastavený a další snímek nejde spustit. */
    private var savingBusy = false
    private lateinit var busyImage: android.widget.ImageView
    private lateinit var busyText: TextView
    private var mode = Mode.PHOTO
    private val pro = ProState()
    private var proSel = -1
    private var torchOn = false
    private var rotation = Surface.ROTATION_0
    private var zoomStops: List<Float> = emptyList()
    /** Vyšší předvolby (5×, 10×): v pravítku a po ťuknutí na vybraný zoom. */
    private var zoomExtraStops: List<Float> = emptyList()
    private lateinit var zoomExtra: LinearLayout
    private lateinit var ruler: ZoomRuler
    private lateinit var rulerBox: View
    private lateinit var rulerClose: View
    private lateinit var rulerValue: TextView
    private lateinit var rulerPresets: LinearLayout
    private lateinit var modeScroll: View
    /** Páčka zoomu: aktivní, poloha prstu od středu, aktuální hodnota. */
    private var leverActive = false
    private var leverDx = 0f
    /** Prst už je u středu nebo vyrazil směrem ven – teprve pak páčka zoomuje. */
    private var leverArmed = false
    private var leverZoom = 1f
    private var leverLastTick = 0L
    private var leverAtEnd = false
    private var zoomAnimator: ValueAnimator? = null
    private var aeAfLocked = false
    private var countdown: Runnable? = null
    private var shutterHeld = false
    private var longFired = false
    private var quickVideo = false
    private var bursting = false
    private var burstCount = 0
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val thumbExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private val pending = AtomicInteger(0)
    private var shots = 0
    /** Počet fotek a videí v aktuální složce (zobrazuje se nahoře); -1 = ještě nespočítáno. */
    private var folderPhotos = -1
    private var folderVideos = 0
    private var lowSpaceWarned = false
    /** Poslední známá poloha (jen když je v Nastavení zapnutá). */
    @Volatile private var gpsLocation: android.location.Location? = null
    private val gpsListener = object : android.location.LocationListener {
        override fun onLocationChanged(loc: android.location.Location) { gpsLocation = loc }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    private var videos = 0
    private val subDirCache = HashMap<String, DocumentFile>()
    private val ui = Handler(Looper.getMainLooper())
    private val hideExposure = Runnable {
        exposureRow.visibility = View.GONE
        if (!aeAfLocked) focusRing.visibility = View.INVISIBLE
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera()
        else say("Bez povolení kamery nejde fotit. Povol ho v Nastavení telefonu → Aplikace → Foto do složky.", keep = true)
    }

    // oznámení s průběhem odesílání (Android 13+); bez něj odesílání běží dál, jen bez oznámení
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private var onLocationResult: ((Boolean) -> Unit)? = null
    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res.values.any { it }
        onLocationResult?.invoke(ok)
        onLocationResult = null
    }

    private var onMediaPerm: (() -> Unit)? = null
    private val askMediaPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        val cb = onMediaPerm
        onMediaPerm = null
        if (Originals.allowed(this)) cb?.invoke()
        else AlertDialog.Builder(this)
            .setTitle("Poloha zůstává skrytá")
            .setMessage("Povolit ji můžeš v nastavení telefonu: Oprávnění → Fotky a videa → Povolit vždy vše.")
            .setPositiveButton("Otevřít nastavení") { _, _ ->
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
            .setNegativeButton("Teď ne", null)
            .show()
    }

    /** Povolení číst polohu uloženou ve fotkách (podrobnosti, odesílání na server). */
    private fun requestMediaPerm(done: () -> Unit) {
        if (Originals.allowed(this)) { done(); return }
        onMediaPerm = done
        askMediaPerm.launch(Originals.permissions())
    }

    /** Jednou se zeptat, když se poloha do fotek ukládá – jinak by se na server neodeslala. */
    private fun offerMediaPerm() {
        if (!prefs.getBoolean(KEY_GPS, false) || Originals.allowed(this) || prefs.getBoolean(KEY_MEDIA_ASKED, false)) return
        if (openDialogs > 0 || recording != null || isFinishing) return
        prefs.edit().putBoolean(KEY_MEDIA_ASKED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("Poloha ve fotkách")
            .setMessage("Android polohu uloženou ve fotkách před aplikací skrývá. Aby se ukázala v podrobnostech a odeslala se s fotkou i na server, povol přístup k fotkám a videím (Povolit vše).")
            .setPositiveButton("Pokračovat") { _, _ -> requestMediaPerm {} }
            .setNegativeButton("Teď ne", null)
            .show()
    }

    private val exportSettings = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) doExportSettings(uri)
    }
    private val importSettings = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) confirmImportSettings(uri)
    }

    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) say("Bez povolení mikrofonu se videa nahrají bez zvuku.")
    }

    private val scanDoc = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == RESULT_OK) onScanned(res.data)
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
            say("")
        } else if (treeUri() == null) {
            say("Vyber složku, kam se mají fotky ukládat (tlačítko Nastavení).", keep = true)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("nastaveni", MODE_PRIVATE)

        preview = findViewById(R.id.preview)
        // zastavený obraz + „Ukládám… %“ při dlouhém ukládání (noc / portrét / HDR)
        (preview.parent as android.widget.FrameLayout).let { root ->
            busyImage = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_XY
                visibility = View.GONE
            }
            busyText = TextView(this).apply {
                setTextColor(Color.WHITE); textSize = 18f
                gravity = Gravity.CENTER
                setBackgroundColor(0x99000000.toInt())
                setPadding(dp(20), dp(12), dp(20), dp(12))
                visibility = View.GONE
            }
            val at = root.indexOfChild(preview) + 1
            root.addView(busyImage, at, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(busyText, at + 1, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        grid = findViewById(R.id.grid)
        level = findViewById(R.id.level)
        tapTracker = TapTracker(
            preview, { previewRect() }, { camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f },
            onMove = { box ->
                faceOverlay.track(box)
                if (box != null) {
                    focusRing.visibility = View.INVISIBLE
                    faceFocus.follow(box)
                }
            },
            onLost = { stopTracking() }
        )
        focusRing = findViewById(R.id.focus_ring)
        faceOverlay = findViewById(R.id.faces)
        faceFocus = FaceFocus(applicationContext, faceOverlay).apply {
            previewRect = { this@MainActivity.previewRect() }
            ratio = { if (is169()) 16f / 9f else 4f / 3f }
            allowAf = { !aeAfLocked && !(mode == Mode.PRO && pro.manualFocus) }
            allowAe = { !aeAfLocked && !(mode == Mode.PRO && pro.manualExposure) }
            restore = {
                camera?.let { cam ->
                    val c = caps
                    runCatching {
                        if (mode == Mode.PRO && c != null) pro.apply(cam, c)
                        else Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions()
                    }
                }
            }
        }
        flash = findViewById(R.id.flash)
        countdownText = findViewById(R.id.countdown)
        folderText = findViewById(R.id.folder)
        countText = findViewById(R.id.count)
        lastText = findViewById(R.id.last)
        lastText.setOnClickListener { say("") }
        recText = findViewById(R.id.rec)
        lockLabel = findViewById(R.id.lock_label)
        updatePill = findViewById(R.id.update_pill)
        palmLabel = findViewById(R.id.palm_label)
        palmLabel.text = Ui.inline(palmLabel, palmLabel.text.toString())
        updatePill.setOnClickListener { onUpdatePill() }
        torchBtn = findViewById(R.id.torch)
        settingsBtn = findViewById(R.id.settings)
        photosBtn = findViewById(R.id.photos)
        flashBtn = findViewById(R.id.flash_mode)
        timerBtn = findViewById(R.id.timer)
        ratioBtn = findViewById(R.id.ratio)
        hdrBtn = findViewById(R.id.hdr)
        palmBtn = findViewById(R.id.palm_btn)
        resBtn = findViewById(R.id.res_btn)
        flipBtn = findViewById(R.id.flip)
        thumbBox = findViewById(R.id.thumb_box)
        lastThumb = findViewById(R.id.last_thumb)
        thumbBadge = findViewById(R.id.thumb_badge)
        // vzhled: ikony místo emoji, zaoblené plochy
        Ui.startIcon(folderText, R.drawable.ic_folder)
        flipBtn.background = Ui.circleIcon(this, R.drawable.ic_flip, false, 54)
        lastThumb.background = Ui.circle(0xE62C2C2C.toInt())
        Ui.clipRound(lastThumb, 27)
        // záhlaví: Galerie a Nastavení jako ikony vpravo
        Ui.startIcon(photosBtn, R.drawable.ic_photo, Color.WHITE, 24)
        Ui.startIcon(settingsBtn, R.drawable.ic_gear, Color.WHITE, 24)
        findViewById<View>(R.id.photos_box).tooltipText = "Galerie"
        findViewById<View>(R.id.settings_box).tooltipText = "Nastavení"
        // lišta rychlých voleb (⠿ vpravo u zoomu); pamatuje si, zda byla otevřená
        quickBar = findViewById(R.id.quick_bar)
        quickToggle = findViewById(R.id.quick_toggle)
        pauseBtn = findViewById(R.id.pause_btn)
        pauseBtn.background = Ui.circleIcon(this, R.drawable.ic_pause, false, 54)
        quickActive = findViewById(R.id.quick_active)
        zoomBox = findViewById(R.id.zoom_box)
        // otevřená lišta je na místě zoomu (✕ zoom vrátí)
        val quickOpen = prefs.getBoolean(KEY_QUICK_OPEN, false)
        quickBar.visibility = if (quickOpen) View.VISIBLE else View.GONE
        zoomBox.visibility = if (quickOpen) View.GONE else View.VISIBLE
        quickToggle.setOnClickListener { setQuickBar(quickBar.visibility != View.VISIBLE) }
        findViewById<View>(R.id.quick_close).setOnClickListener { setQuickBar(false) }
        pauseBtn.setOnClickListener { togglePause() }
        shutter = findViewById(R.id.shutter)
        floatShutter = findViewById(R.id.float_shutter)
        snapBtn = findViewById(R.id.snap_btn)
        thumbInner = findViewById(R.id.thumb_inner)
        filterBtn = findViewById(R.id.filter_btn)
        scanBtn = findViewById(R.id.scan_btn)
        qrPill = findViewById(R.id.qr_pill)
        portraitPanel = findViewById(R.id.portrait_panel)
        filterPanel = findViewById(R.id.filter_panel)
        panoView = findViewById(R.id.pano)
        scanPill = findViewById(R.id.scan_pill)
        sceneBox = findViewById(R.id.scene_box)
        Ui.startIcon(qrPill, R.drawable.ic_qr, Color.WHITE, 22)
        Ui.startIcon(scanPill, R.drawable.ic_scan, Color.WHITE, 22)
        scanPill.setOnClickListener { hideScene(); startScan() }
        qrPill.setOnClickListener { showQr() }
        filterBtn.setOnClickListener { setQuickBar(false); setFilterPanel(true) }
        scanBtn.setOnClickListener { startScan() }
        snapBtn.setOnClickListener { takeSnapshot() }
        buildFxPanels()
        findViewById<View>(R.id.bottom_box).addOnLayoutChangeListener { _, _, t, _, _, _, ot, _, _ -> if (t != ot) floatShutter.post { placeFloatShutter(); placeScene() } }
        preview.previewStreamState.observe(this) { if (it == PreviewView.StreamState.STREAMING) { applyPreviewFx(); applyStrength() } }
        modeRow = findViewById(R.id.mode_row)
        zoomRow = findViewById(R.id.zoom_row)
        zoomSliderRow = findViewById(R.id.zoom_slider_row)
        zoomExtra = findViewById(R.id.zoom_extra)
        ruler = findViewById(R.id.ruler)
        rulerBox = findViewById(R.id.ruler_box)
        rulerClose = findViewById(R.id.ruler_close)
        rulerValue = findViewById(R.id.ruler_value)
        rulerPresets = findViewById(R.id.ruler_presets)
        modeScroll = findViewById(R.id.mode_scroll)
        rulerClose.setOnClickListener { hideRuler() }
        ruler.onZoom = { v ->
            zoomAnimator?.cancel()
            camera?.cameraControl?.setZoomRatio(v)
            updateRulerUi(v)
        }
        ruler.onTouch = { down ->
            ui.removeCallbacks(closeRuler)
            if (!down) ui.postDelayed(closeRuler, 4000)
        }
        zoomSlider = findViewById(R.id.zoom_slider)
        zoomSliderText = findViewById(R.id.zoom_slider_text)
        exposureRow = findViewById(R.id.exposure_row)
        exposureBar = findViewById(R.id.exposure_bar)
        exposureText = findViewById(R.id.exposure_text)
        proPanel = findViewById(R.id.pro_panel)
        proChips = findViewById(R.id.pro_chips)
        proBarRow = findViewById(R.id.pro_bar_row)
        proBar = findViewById(R.id.pro_bar)
        proValue = findViewById(R.id.pro_value)

        preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        if (savedInstanceState == null) forgetOnStart()
        mode = Mode.entries.firstOrNull { it.name == prefs.getString(KEY_MODE, null) }
            ?: if (prefs.getBoolean(KEY_VIDEO_MODE, false)) Mode.VIDEO else Mode.PHOTO

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        keepNavBar(window, preview.parent as View)
        (preview.parent as View).addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.post { placePreview() } }
        onBackPressedDispatcher.addCallback(this, moreBack)

        setupShutter()
        // ťuknutí kamkoli do poloviny (podklad je rodič textu)
        findViewById<View>(R.id.settings_box).setOnClickListener { if (settingsBtn.isEnabled) showSettings() }
        findViewById<View>(R.id.photos_box).setOnClickListener { if (photosBtn.isEnabled) showSyncList() }
        torchBtn.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            updateTorchUi()
        }
        // každá volba zvlášť; ťuknutí otevře rozbalovací nabídku hodnot (aktuální zaškrtnutá)
        flashBtn.setOnClickListener {
            pickMenu(flashBtn, listOf("Vypnuto", "Auto", "Zapnuto"),
                listOf(ImageCapture.FLASH_MODE_OFF, ImageCapture.FLASH_MODE_AUTO, ImageCapture.FLASH_MODE_ON), flashMode()) { v ->
                prefs.edit().putInt(KEY_FLASH, v).apply()
                imageCapture?.flashMode = v
                updateTopBar()
            }
        }
        timerBtn.setOnClickListener {
            pickMenu(timerBtn, listOf("Vypnuto", "2 s", "5 s", "10 s"), listOf(0, 2, 5, 10), prefs.getInt(KEY_TIMER, 0)) { v ->
                prefs.edit().putInt(KEY_TIMER, v).apply()
                updateTopBar()
            }
        }
        palmBtn.setOnClickListener {
            pickMenu(palmBtn, listOf("Vypnuto", "Zapnuto (ukaž dlaň)"), listOf(0, 1), if (prefs.getBoolean(KEY_PALM, false)) 1 else 0) { v ->
                prefs.edit().putBoolean(KEY_PALM, v == 1).apply()
                updateTopBar()
                startCamera()   // gesto potřebuje analýzu náhledu
            }
        }
        ratioBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            if (mode == Mode.VIDEO) {
                // kvalita videa: jen ty, které kamera umí
                val sup = supportedVideoQualities().sorted()
                val names = listOf("4K (UHD)", "Full HD 1080p", "HD 720p", "SD 480p")
                pickMenu(ratioBtn, sup.map { names[it] }, sup, prefs.getInt(KEY_VIDEO_Q, 1)) { v ->
                    prefs.edit().putInt(KEY_VIDEO_Q, v).apply()
                    updateTopBar(); startCamera()
                }
            } else {
                pickMenu(ratioBtn, listOf("4:3", "16:9"), listOf(0, 1), if (is169()) 1 else 0) { v ->
                    prefs.edit().putBoolean(KEY_RATIO_169, v == 1).apply()
                    updateTopBar(); startCamera()
                }
            }
        }
        resBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            if (mode == Mode.VIDEO) {
                val fpsValues = (caps?.fps?.takeIf { it.isNotEmpty() } ?: listOf(30)).sorted()
                pickMenu(resBtn, fpsValues.map { "$it fps" }, fpsValues, prefs.getInt(KEY_FPS, 30)) { v ->
                    prefs.edit().putInt(KEY_FPS, v).apply()
                    updateTopBar(); startCamera()
                }
            } else {
                pickMenu(resBtn, listOf("Maximální", "Střední (~4 MPx)", "Nízké (~2 MPx)"), listOf(0, 1, 2), prefs.getInt(KEY_PHOTO_RES, 0)) { v ->
                    prefs.edit().putInt(KEY_PHOTO_RES, v).apply()
                    updateTopBar(); startCamera()
                }
            }
        }
        // šipka › jen ukazuje, že lišta pokračuje (posun švihnutím)
        val quickScroll = findViewById<android.widget.HorizontalScrollView>(R.id.quick_scroll)
        val quickMore = findViewById<View>(R.id.quick_more)
        val updMore = { quickMore.visibility = if (quickScroll.canScrollHorizontally(1)) View.VISIBLE else View.INVISIBLE }
        quickScroll.setOnScrollChangeListener { _, _, _, _, _ -> updMore() }
        quickScroll.viewTreeObserver.addOnGlobalLayoutListener { updMore() }
        hdrBtn.setOnClickListener {
            prefs.edit().putBoolean(KEY_HDR, !prefs.getBoolean(KEY_HDR, false)).apply()
            updateTopBar()
            startCamera()
        }
        flipBtn.setOnClickListener { flipCamera() }
        // miniatura vlevo dole: rovnou náhled neodeslaných fotek (jako fotoaparát Samsungu)
        thumbBox.setOnClickListener { if (recording == null) showSyncList(direct = true) }
        findViewById<View>(R.id.folder_box).setOnClickListener { showSubfolderPicker() }
        SyncStore.pending.observe(this) { updateUploadBtn() }
        SyncStore.newest.observe(this) { onNewestChanged(it) }
        SyncStore.changed.observe(this) { refreshFolderCount() }
        SyncStore.running.observe(this) { updateUploadBtn() }
        SyncStore.progress.observe(this) { updateUploadBtn() }
        SyncStore.status.observe(this) { msg ->
            // chyba serveru zůstane, průběh a výsledek zmizí
            if (msg != null) say(msg, keep = msg.startsWith("✘") || msg.startsWith("Server není"))
        }
        SyncStore.cancelLegacy(this)
        cleanupAfterUpdate()
        handleLastUploadIntent(intent)
        ui.postDelayed({ offerCrashReport() }, 800)
        ui.postDelayed({ offerMediaPerm() }, 2500)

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

        proBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) onProBar(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val zs = camera?.cameraInfo?.zoomState?.value ?: return true
                zoomAnimator?.cancel()
                val r = (zs.zoomRatio * d.scaleFactor).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                camera?.cameraControl?.setZoomRatio(r)
                return true
            }
        })
        val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                focusAt(e.x, e.y, lock = false)
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                focusAt(e.x, e.y, lock = true)
            }

            /** Švihnutí doleva / doprava = přepnutí přední ↔ zadní kamery. */
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (abs(dx) > dp(100) && abs(dx) > abs(dy) * 1.5f && abs(vx) > 800) {
                    flipCamera()
                    return true
                }
                return false
            }
        })
        preview.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress && ev.pointerCount == 1) tapDetector.onTouchEvent(ev)
            true
        }

        orientation.enable()
        rebuildModeRow()
        updateFolderLabel()
        updateTopBar()
        updateModeUi()
        updateCount()

        if (treeUri() == null) pickFolder.launch(null)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLastUploadIntent(intent)
    }

    /** Aplikace minule spadla → nabídnout popis chyby ke sdílení (soubor se pak smaže). */
    private fun offerCrashReport() {
        val f = App.crashFile(this)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        if (text.isBlank()) return
        AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Aplikace minule spadla"))
            .setMessage("Popis chyby pomůže najít příčinu. Pošli ho přes Sdílet (např. do chatu s Claude) – nic se neposílá samo.\n\n" +
                text.lineSequence().take(8).joinToString("\n"))
            .setPositiveButton("Sdílet") { _, _ ->
                runCatching {
                    startActivity(Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "Foto do složky – pád aplikace")
                            .putExtra(Intent.EXTRA_TEXT, text),
                        "Sdílet popis chyby"))
                }
            }
            .setNeutralButton("Kopírovat") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Pád aplikace", text))
                Toast.makeText(this, "Popis chyby zkopírován", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Zavřít", null)
            .show()
            .pauseCamera()
    }

    /** Ťuknutí na oznámení po odeslání → okno „Poslední odeslání“. */
    private fun handleLastUploadIntent(i: Intent?) {
        if (i?.getBooleanExtra(UploadWorker.EXTRA_LAST_RESULT, false) != true) return
        i.removeExtra(UploadWorker.EXTRA_LAST_RESULT)
        ui.post { showLastUpload() }
    }

    /** Přehled posledního odeslání po složkách, u chyby důvod a možnost odeslat zbývající. */
    private fun showLastUpload() {
        val raw = prefs.getString(UploadWorker.LAST_RESULT, null)
        if (raw == null) {
            Toast.makeText(this, "Zatím nic neodesláno.", Toast.LENGTH_SHORT).show()
            return
        }
        val o = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return
        val time = SimpleDateFormat("d. M. HH:mm", Locale("cs", "CZ")).format(Date(o.optLong("time")))
        val lines = o.optJSONArray("lines")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()
        val err = o.optString("error")
        val remaining = o.optInt("remaining")
        val msg = buildString {
            append("$time · ${o.optString("server")}\n\n")
            append(lines.joinToString("\n").ifEmpty { "–" })
            if (err.isNotEmpty()) append("\n\n⚠ $err")
            if (remaining > 0) append("\n\nNeodesláno: $remaining – zůstalo v seznamu K odeslání.")
        }
        val b = AlertDialog.Builder(this)
            .setCustomTitle(xTitle(if (err.isEmpty()) "Poslední odeslání" else "Odeslání nedokončeno"))
            .setMessage(msg)
            .setNegativeButton("Zavřít", null)
        if (remaining > 0) b.setPositiveButton("Odeslat zbývající") { _, _ ->
            val cfg = ServerSettings.active(this)?.takeIf { it.isValid }
            if (cfg != null && canSend()) SyncStore.start(this, cfg.id)
        }
        b.show().pauseCamera()
    }

    override fun onResume() {
        super.onResume()
        loadSounds()
        // okolní světlo (pro jas blikání při odpočtu) – snímač je úsporný
        runCatching {
            val sm = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
            sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)?.let {
                sm.registerListener(lightListener, it, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        refreshUpdatePill()
        resumeUpdateDownload()
        loadNewestThumb()
        ui.removeCallbacks(qrTick)
        ui.postDelayed(qrTick, 1500)
        updateFolderLabel()
        refreshPending()
        if (prefs.getBoolean(KEY_LEVEL, false)) level.start() else level.stop()
        startGps()
        // automatické odesílání (pokud je zapnuté) – naplánovat, kdyby plán chyběl
        if (prefs.getBoolean(KEY_AUTO_UPLOAD, false)) SyncStore.scheduleAuto(this, true)
    }

    override fun onPause() {
        runCatching { (getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager).unregisterListener(lightListener) }
        stopGps()
        ui.removeCallbacks(updPoll)
        if (leverActive) stopLever()
        stopTracking()
        finishPano()
        undim()
        ui.removeCallbacks(qrTick)
        hideScene()
        level.stop()
        cancelCountdown()
        hideMoreModes()
        bursting = false
        super.onPause()
    }

    private fun refreshPending() {
        ioExecutor.execute { SyncStore.refresh(this) }
    }

    override fun onDestroy() {
        orientation.disable()
        runCatching { sounds.release() }
        palm.close()
        tapTracker.close()
        grabThread.quitSafely()
        recording?.stop()
        ioExecutor.shutdown()
        thumbExecutor.shutdown()
        super.onDestroy()
    }

    /** Tlačítka hlasitosti fungují jako spoušť (u videa start/stop), včetně samospouště. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            when (prefs.getInt(KEY_VOLUME_KEYS, 0)) {
                1 -> {
                    val zs = camera?.cameraInfo?.zoomState?.value ?: return true
                    zoomAnimator?.cancel()
                    val f = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1.08f else 1 / 1.08f
                    camera?.cameraControl?.setZoomRatio((zs.zoomRatio * f).coerceIn(zs.minZoomRatio, zs.maxZoomRatio))
                }
                2 -> return super.onKeyDown(keyCode, event)
                else -> if (event?.repeatCount == 0) onShutterClick()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- kamera ----------

    private fun is169() = mode != Mode.PANO && prefs.getBoolean(KEY_RATIO_169, false)
    private fun flashMode() = prefs.getInt(KEY_FLASH, ImageCapture.FLASH_MODE_OFF)
    /** Kamera je právě nastavená na video (režim VIDEO nebo rychlé video podržením spouště). */
    private fun boundVideo() = mode == Mode.VIDEO || quickVideo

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
        hideBusy()
        if (openDialogs > 0) return   // spustí se po zavření dialogu
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            if (openDialogs > 0) return@addListener
            // rozšíření Samsungu (portrét / noc / HDR) – zjistit jednou
            if (extensions == null && !extensionsTried) {
                extensionsTried = true
                val ef = ExtensionsManager.getInstanceAsync(this, provider)
                ef.addListener({
                    extensions = runCatching { ef.get() }.getOrNull()
                    startCamera()
                }, ContextCompat.getMainExecutor(this))
                return@addListener
            }
            bind(provider)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bind(provider: ProcessCameraProvider) {
        val wide = is169()
        val ratioStrategy = if (wide) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY

        var front = prefs.getBoolean(KEY_FRONT, false)
        if (front && !provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) front = false
        if (!front && !provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) front = true
        val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

        val ext = extensions
        fun avail(m: Int) = ext != null && runCatching { ext.isExtensionAvailable(base, m) }.getOrDefault(false)
        bokehAvailable = avail(ExtensionMode.BOKEH)
        nightAvailable = avail(ExtensionMode.NIGHT)
        hdrAvailable = avail(ExtensionMode.HDR)
        if (mode == Mode.NIGHT && !nightAvailable) {
            mode = Mode.PHOTO
            prefs.edit().putString(KEY_MODE, mode.name).apply()
        }
        rebuildModeRow()

        // živé barvy umí jen zobrazení přes TextureView
        preview.implementationMode = if (previewMatrix() != null) PreviewView.ImplementationMode.COMPATIBLE
        else PreviewView.ImplementationMode.PERFORMANCE
        strengthOk = false
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratioStrategy).build())
        if (boundVideo()) applyVideoOptions(Camera2Interop.Extender(previewBuilder))
        // obličeje: ne s rozšířeními Samsungu (noc / portrét / HDR), ta obraz řídí sama
        val extUsed = !boundVideo() && (mode == Mode.NIGHT || (mode == Mode.PORTRAIT && bokehAvailable) ||
            (mode == Mode.PHOTO && hdrAvailable && prefs.getBoolean(KEY_HDR, false)))
        tapTracker.stop()
        faceFocus.reset()
        if (!extUsed) runCatching { faceFocus.attach(previewBuilder, front, prefs.getBoolean(KEY_FACES, true)) }
        val pv = previewBuilder.build()
        pv.setSurfaceProvider(preview.surfaceProvider)

        try {
            camera?.cameraInfo?.zoomState?.removeObservers(this)
            provider.unbindAll()
            palmLabel.visibility = View.GONE
            imageCapture = null
            videoCapture = null
            bokehActive = false
            extActive = false
            if (mode == Mode.PANO) {
                camera = provider.bindToLifecycle(this, base, pv)
            } else if (boundVideo()) {
                val q = videoQuality()
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                    .setAspectRatio(if (wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3)
                    .build()
                val vb = VideoCapture.Builder(recorder)
                applyVideoOptions(Camera2Interop.Extender(vb))
                val vc = vb.build()
                vc.targetRotation = rotation
                // k videu i fotka, aby šlo při nahrávání vyfotit; když to telefon nezvládne, jen video
                var cam: Camera? = null
                if (!quickVideo && prefs.getInt(KEY_FPS, 30) <= 30) {
                    val uhd = prefs.getInt(KEY_VIDEO_Q, 1) == 0
                    val size = when {
                        uhd -> Size(3840, 2160)
                        wide -> Size(2560, 1440)
                        else -> Size(2304, 1728)
                    }
                    val still = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setJpegQuality(prefs.getInt(KEY_JPEG, 95))
                        .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setAspectRatioStrategy(ratioStrategy)
                                .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                                .build()
                        )
                        .build()
                    still.targetRotation = rotation
                    cam = runCatching { provider.bindToLifecycle(this, base, pv, vc, still) }
                        .onFailure { provider.unbindAll() }
                        .getOrNull()
                    if (cam != null) imageCapture = still
                }
                camera = cam ?: provider.bindToLifecycle(this, base, pv, vc)
                videoCapture = vc
            } else {
                val icBuilder = ImageCapture.Builder()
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
                // vložený náhled (EXIF) do fotky – rychlé miniatury i na serveru; jen velikost, kterou kamera
                // podporuje, a jen bez rozšíření Samsungu (noc / portrét / HDR)
                val usesExt = mode == Mode.NIGHT || (mode == Mode.PORTRAIT && bokehAvailable) ||
                    (mode == Mode.PHOTO && hdrAvailable && prefs.getBoolean(KEY_HDR, false))
                if (!usesExt) jpegThumbSize(front)?.let {
                    runCatching { Camera2Interop.Extender(icBuilder).setCaptureRequestOption(CaptureRequest.JPEG_THUMBNAIL_SIZE, it) }
                }
                val ic = icBuilder.build()
                ic.targetRotation = rotation
                val extMode = when {
                    mode == Mode.NIGHT -> ExtensionMode.NIGHT
                    mode == Mode.PORTRAIT && bokehAvailable -> ExtensionMode.BOKEH
                    mode == Mode.PHOTO && hdrAvailable && prefs.getBoolean(KEY_HDR, false) -> ExtensionMode.HDR
                    else -> null
                }
                val selector = if (extMode != null && ext != null) ext.getExtensionEnabledCameraSelector(base, extMode) else base
                // focení dlaní: analýza náhledu (ne s rozšířeními Samsungu – ta ji často nepodporují)
                var cam: Camera? = null
                if (prefs.getBoolean(KEY_PALM, false) && extMode == null && palm.available()) {
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                                )
                                .build()
                        )
                        .build()
                    analysis.setAnalyzer(palm.executor) { img -> palm.analyze(img) { runOnUiThread { onPalm() } } }
                    cam = runCatching { provider.bindToLifecycle(this, selector, pv, ic, analysis) }
                        .onFailure { provider.unbindAll() }
                        .getOrNull()
                    if (cam != null) palmLabel.visibility = View.VISIBLE
                }
                camera = cam ?: provider.bindToLifecycle(this, selector, pv, ic)
                imageCapture = ic
                bokehActive = extMode == ExtensionMode.BOKEH
                extActive = extMode != null
            }
            afterBind()
        } catch (e: Exception) {
            say("Kameru se nepodařilo spustit: ${e.message}", keep = true)
            quickVideo = false
        }
    }

    /** Největší podporovaná velikost vloženého náhledu do 320 px (null = kamera nepodporuje). */
    private fun jpegThumbSize(front: Boolean): Size? = runCatching {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val facing = if (front) android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
        else android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == facing
        } ?: return null
        cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES)
            ?.filter { it.width in 1..320 && it.height > 0 }
            ?.maxByOrNull { it.width * it.height }
    }.getOrNull()

        /** Snímková frekvence a stabilizace pro video. */
    private fun applyVideoOptions(ext: Camera2Interop.Extender<*>) {
        val c = caps
        val fps = prefs.getInt(KEY_FPS, 30)
        if (c != null && fps in c.fps) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        }
        if (c != null && c.stabilization && prefs.getBoolean(KEY_STAB, true)) {
            ext.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
        }
    }

    private fun afterBind() {
        val cam = camera ?: return
        val newCaps = runCatching { CameraCaps(cam) }.getOrNull()
        val firstCaps = caps == null && newCaps != null
        caps = newCaps
        val hasFlash = cam.cameraInfo.hasFlashUnit()
        if (!hasFlash) torchOn = false
        torchBtn.visibility = if (hasFlash) View.VISIBLE else View.GONE
        if (torchOn) cam.cameraControl.enableTorch(true)
        updateTorchUi()

        val ex = cam.cameraInfo.exposureState
        if (ex.isExposureCompensationSupported) {
            exposureBar.max = ex.exposureCompensationRange.upper - ex.exposureCompensationRange.lower
            exposureBar.progress = ex.exposureCompensationIndex - ex.exposureCompensationRange.lower
            updateExposureText(ex.exposureCompensationIndex)
        }
        exposureRow.visibility = View.GONE
        aeAfLocked = false
        lockLabel.visibility = View.GONE

        buildZoomButtons()
        cam.cameraInfo.zoomState.observe(this) { updateZoomUi(it.zoomRatio) }
        if (mode == Mode.PRO) {
            caps?.let { pro.apply(cam, it) }
            buildProChips()
        } else {
            runCatching { Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions() }
        }
        faceFocus.bound(cam)
        if (bokehActive) {
            strengthOk = runCatching { extensions?.getCameraExtensionsInfo(cam.cameraInfo)?.isExtensionStrengthAvailable == true }.getOrDefault(false)
            prefs.edit().putInt(KEY_STRENGTH_INFO, if (strengthOk) 1 else 2).apply()
            applyStrength()
        }
        updateTopBar()
        updateModeUi()

        // první spuštění videa ještě neznalo možnosti fps/stabilizace – nastavit znovu
        if (firstCaps && boundVideo() && recording == null &&
            (prefs.getInt(KEY_FPS, 30) != 30 || caps?.stabilization == true)
        ) {
            startCamera()
            return
        }
        // rychlé video podržením spouště: kamera je připravená → začít nahrávat
        if (quickVideo && recording == null) {
            if (shutterHeld) toggleRecording() else { quickVideo = false; startCamera() }
        }
    }

    /** Zastaví kameru, dokud je dialog otevřený (ne během nahrávání videa). */
    /** Nadpis okna s křížkem vpravo nahoře (zavření); napojí se v [pauseCamera]. */
    private fun xTitle(t: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(24), dp(18), dp(10), dp(4))
        addView(TextView(this@MainActivity).apply {
            text = t; textSize = 22f; setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        addView(TextView(this@MainActivity).apply {
            tag = "xclose"
            contentDescription = "Zavřít"
            setCompoundDrawables(Ui.icon(this@MainActivity, R.drawable.ic_close, Color.WHITE, 26), null, null, null)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
        })
    }

    private fun AlertDialog.pauseCamera(onDismiss: (() -> Unit)? = null): AlertDialog {
        window?.decorView?.findViewWithTag<View>("xclose")?.setOnClickListener { dismiss() }
        val paused = recording == null
        if (paused) {
            openDialogs++
            if (openDialogs == 1) {
                cancelCountdown()
                finishPano()
                camera?.cameraInfo?.zoomState?.removeObservers(this@MainActivity)
                cameraProvider?.unbindAll()
                camera = null; imageCapture = null; videoCapture = null
            }
        }
        setOnDismissListener {
            onDismiss?.invoke()
            if (paused) {
                openDialogs = (openDialogs - 1).coerceAtLeast(0)
                // krátká prodleva: při přechodu z jednoho dialogu do druhého se kamera zbytečně nespouští
                ui.postDelayed({ if (openDialogs == 0) startCamera() }, 300)
            }
        }
        return this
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

    // ---------- režimy ----------

    private fun availableModes(): List<Mode> = Mode.entries.filter { it != Mode.NIGHT || nightAvailable }

    private fun modeList(key: String): List<Mode> =
        prefs.getString(key, "")!!.split(',').mapNotNull { n -> Mode.entries.firstOrNull { it.name == n } }.distinct()

    /** Režimy ve spodním řádku: nejvýš tři (aby se vešly celé), FOTO vždy. */
    private fun rowModes(): List<Mode> {
        val saved = modeList(KEY_MODE_ROW)
        return if (Mode.PHOTO in saved && saved.size <= ROW_MAX) saved else listOf(Mode.PORTRAIT, Mode.PHOTO, Mode.VIDEO)
    }

    /** Všechny ostatní v pořadí, jak si je uživatel srovnal (i NOC, kterou telefon zrovna neumí). */
    private fun allMoreModes(): List<Mode> {
        val row = rowModes()
        val saved = modeList(KEY_MODE_MORE).filter { it !in row }
        return saved + listOf(Mode.PRO, Mode.NIGHT, Mode.PANO, Mode.PORTRAIT, Mode.VIDEO).filter { it !in row && it !in saved }
    }

    private fun moreModes(): List<Mode> = allMoreModes().filter { it in availableModes() }

    private fun modeIcon(m: Mode) = when (m) {
        Mode.PRO -> R.drawable.ic_pro
        Mode.NIGHT -> R.drawable.ic_night
        Mode.PHOTO -> R.drawable.ic_camera
        Mode.PORTRAIT -> R.drawable.ic_person
        Mode.VIDEO -> R.drawable.ic_video
        Mode.PANO -> R.drawable.ic_pano
    }

    private fun rebuildModeRow() {
        val row = rowModes().filter { it in availableModes() }
        if (modeRow.tag != row) {
            modeRow.removeAllViews()
            modeRow.tag = row
            fun item(t: Any, label: String, click: () -> Unit) = modeRow.addView(TextView(this).apply {
                text = label
                tag = t
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(dp(14), 0, dp(14), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
                setOnClickListener { click() }
            })
            for (m in row) item(m, m.label) { setMode(m) }
            item(MORE, "DALŠÍ") { showMoreModes() }
        }
        updateModeUi()
    }

    private var morePanel: View? = null
    private var moreEdit = false
    private val moreBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { hideMoreModes() }
    }

    /** Velký panel DALŠÍ nad řádkem režimů, s úpravou pořadí přetažením. */
    @SuppressLint("ClickableViewAccessibility")
    private fun showMoreModes() {
        if (morePanel != null) { hideMoreModes(); return }
        if (recording != null || countdown != null || series != null || pano != null) return
        hideScene()
        setFilterPanel(false)
        moreEdit = false
        val root = preview.parent as android.widget.FrameLayout
        val cover = android.widget.FrameLayout(this)
        val tiles = ArrayList<View>()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(this@MainActivity, 0xF2161618.toInt(), 28, 0x33FFFFFF)
            setPadding(dp(8), dp(20), dp(8), dp(16))
            minimumHeight = dp(270)
        }
        val reset = TextView(this)
        val edit = TextView(this)
        for (b in listOf(reset, edit)) b.apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = Ui.round(this@MainActivity, 0xF21C1C1E.toInt(), 20)
            setPadding(dp(18), 0, dp(18), 0)
            isFocusable = true
        }

        fun dashed() = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x99FFFFFF.toInt(), dp(4).toFloat(), dp(3).toFloat())
        }

        fun fill() {
            tiles.clear()
            card.removeAllViews()
            for (part in moreModes().chunked(4)) {
                val line = LinearLayout(this)
                for (k in 0 until 4) {
                    val m = part.getOrNull(k)
                    val lp = LinearLayout.LayoutParams(0, dp(78), 1f).apply { setMargins(dp(3), 0, dp(3), dp(10)) }
                    line.addView(if (m == null) View(this) else TextView(this).apply {
                        Ui.barButton(this, modeIcon(m), m.label, if (m == mode && !moreEdit) ACCENT else Color.WHITE)
                        if (m != mode || moreEdit) setTextColor(Color.WHITE)
                        setPadding(0, dp(12), 0, 0)
                        tag = m
                        if (moreEdit) background = dashed()
                        else { isFocusable = true; setOnClickListener { hideMoreModes(); setMode(m) } }
                        tiles += this
                    }, lp)
                }
                card.addView(line, LinearLayout.LayoutParams(-1, -2))
            }
            if (moreEdit) card.addView(TextView(this).apply {
                text = "Přetáhni režim na nové místo. Dolů do řádku se vejdou nejvýš $ROW_MAX, FOTO tam zůstává."
                textSize = 13f
                setTextColor(Ui.TEXT2)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), 0)
            })
            edit.text = if (moreEdit) "Hotovo" else "Upravit"
            edit.setTextColor(if (moreEdit) ACCENT else Color.WHITE)
            reset.text = "Výchozí pořadí"
            reset.setTextColor(Color.WHITE)
            reset.visibility = if (moreEdit) View.VISIBLE else View.INVISIBLE
            rebuildModeRow()
            for (i in 0 until modeRow.childCount) modeRow.getChildAt(i).let { it.background = if (moreEdit && it.tag != MORE) dashed() else null }
        }

        edit.setOnClickListener { moreEdit = !moreEdit; fill() }
        reset.setOnClickListener {
            prefs.edit().remove(KEY_MODE_ROW).remove(KEY_MODE_MORE).apply()
            modeRow.tag = null
            fill()
        }

        fun hit(v: View, x: Float, y: Float): Boolean {
            val a = IntArray(2)
            v.getLocationOnScreen(a)
            return x >= a[0] && x < a[0] + v.width && y >= a[1] && y < a[1] + v.height
        }
        fun rowItems() = (0 until modeRow.childCount).map { modeRow.getChildAt(it) }
        fun inRow(y: Float): Boolean { val a = IntArray(2); modeScroll.getLocationOnScreen(a); return y >= a[1] - dp(6) }

        // přetahování řeší podklad: dlaždice i spodní řádek jsou pod ním
        var drag: Mode? = null
        var source: View? = null
        var ghost: TextView? = null
        cover.setOnTouchListener { _, e ->
            val x = e.rawX; val y = e.rawY
            fun moveGhost() {
                val a = IntArray(2)
                cover.getLocationOnScreen(a)
                ghost?.let { it.x = x - a[0] - dp(44); it.y = y - a[1] - dp(64) }
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (moreEdit) {
                    source = (tiles + rowItems()).firstOrNull { it.tag is Mode && hit(it, x, y) }
                    drag = source?.tag as? Mode
                    drag?.let { m ->
                        source?.alpha = 0.3f
                        ghost = TextView(this).apply {
                            Ui.barButton(this, modeIcon(m), m.label, ACCENT)
                            background = Ui.round(this@MainActivity, 0xFF2A2A2D.toInt(), 14)
                            setPadding(0, dp(12), 0, 0)
                        }
                        cover.addView(ghost, android.widget.FrameLayout.LayoutParams(dp(88), dp(72)))
                        moveGhost()
                        source?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    }
                }
                MotionEvent.ACTION_MOVE -> moveGhost()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val m = drag
                    if (!moreEdit) {
                        // ťuknutí do řádku rovnou přepne režim, jinam jen zavře
                        val t = if (e.actionMasked == MotionEvent.ACTION_UP) rowItems().firstOrNull { hit(it, x, y) } else null
                        hideMoreModes()
                        if (t != null && t.tag != MORE) t.performClick()
                    } else if (m != null) {
                        source?.alpha = 1f
                        ghost?.let { cover.removeView(it) }
                        if (e.actionMasked == MotionEvent.ACTION_UP) {
                            val over = (if (inRow(y)) rowItems() else tiles.toList()).firstOrNull { it.tag is Mode && hit(it, x, y) }?.tag as? Mode
                            if (!moveMode(m, inRow(y), over)) Toast.makeText(this, if (m == Mode.PHOTO || over == Mode.PHOTO)
                                "FOTO zůstává ve spodním řádku" else "Pusť režim na ten, se kterým se má vyměnit", Toast.LENGTH_SHORT).show()
                        }
                        fill()
                    }
                    drag = null; source = null; ghost = null
                }
            }
            true
        }

        // spodní okraj panelu těsně nad řádkem režimů
        val a = IntArray(2); val b = IntArray(2)
        root.getLocationInWindow(a); modeScroll.getLocationInWindow(b)
        val below = root.height - root.paddingBottom - (b[1] - a[1])
        val head = LinearLayout(this)
        head.addView(reset, LinearLayout.LayoutParams(-2, dp(38)))
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(edit, LinearLayout.LayoutParams(-2, dp(38)))
        val all = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        all.addView(head, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), dp(10)) })
        all.addView(card, LinearLayout.LayoutParams(-1, -2))
        cover.addView(all, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(dp(10), 0, dp(10), below + dp(6))
        })
        root.addView(cover, android.widget.FrameLayout.LayoutParams(-1, -1))
        morePanel = cover
        moreBack.isEnabled = true
        fill()
    }

    /** Přesune režim a uloží pořadí; false = tam dát nejde. */
    private fun moveMode(m: Mode, toRow: Boolean, over: Mode?): Boolean {
        val r = ModeOrder.move(rowModes().map { it.name }, allMoreModes().map { it.name }, m.name, toRow, over?.name, Mode.PHOTO.name, ROW_MAX)
            ?: return false
        prefs.edit().putString(KEY_MODE_ROW, r.first.joinToString(",")).putString(KEY_MODE_MORE, r.second.joinToString(",")).apply()
        return true
    }

    private fun hideMoreModes() {
        val p = morePanel ?: return
        // nejdřív odpojit: odebrání během dotyku pošle panelu „zrušeno“ a zavřel by se podruhé (pád 1.44)
        morePanel = null
        p.setOnTouchListener(null)
        p.visibility = View.GONE
        p.post { (p.parent as? android.view.ViewGroup)?.removeView(p) }
        moreEdit = false
        moreBack.isEnabled = false
        for (i in 0 until modeRow.childCount) modeRow.getChildAt(i).apply { background = null; alpha = 1f }
        updateModeUi()
    }

    /** Nabídky skenu a QR kódu leží dole v obraze, ale vždy nad ovládáním. */
    private fun placeScene() {
        val root = preview.parent as? android.widget.FrameLayout ?: return
        val h = root.height - root.paddingTop - root.paddingBottom
        if (h <= 0 || preview.height == 0) return
        val image = h - previewRect().bottom.toInt()
        val controls = h - findViewById<View>(R.id.bottom_box).top - dp(24)
        val lp = sceneBox.layoutParams as android.widget.FrameLayout.LayoutParams
        val m = maxOf(image, controls)
        if (lp.bottomMargin != m) { lp.bottomMargin = m; sceneBox.layoutParams = lp }
    }

    /** Obraz 4:3 se posune nahoru pod záhlaví, aby zoom ležel pod ním; 16:9 zůstává na střed. */
    private fun placePreview() {
        val root = preview.parent as? android.widget.FrameLayout ?: return
        val h = root.height - root.paddingTop - root.paddingBottom
        val w = root.width - root.paddingLeft - root.paddingRight
        if (h <= 0 || w <= 0) return
        val head = findViewById<View>(R.id.folder_box)
        val top = (head.parent as View).top + head.bottom
        // vrstvy nad obrazem se zkrátí zespodu stejně → souřadnice dál sedí
        val cut = if (is169() || top <= 0) 0 else (h - w * 4 / 3 - 2 * top).coerceAtLeast(0)
        for (v in listOf<View>(preview, grid, level, faceOverlay, busyImage, panoView, countdownText)) {
            val lp = v.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.bottomMargin != cut) { lp.bottomMargin = cut; v.layoutParams = lp }
        }
        placeScene()
    }

    private fun setMode(m: Mode) {
        if (recording != null || countdown != null || series != null || pano != null || m == mode) return
        mode = m
        setFilterPanel(false)
        prefs.edit().putString(KEY_MODE, m.name).apply()
        if (m == Mode.VIDEO && prefs.getBoolean(KEY_AUDIO, true) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) askAudio.launch(Manifest.permission.RECORD_AUDIO)
        if (m != Mode.PRO) {
            pro.reset()
            proSel = -1
        }
        say(when (m) {
            Mode.PORTRAIT -> if (bokehAvailable) "Portrét: rozmazání pozadí fotoaparátem"
            else "Portrét: pozadí se rozmaže po vyfocení (nejlépe u lidí)"
            Mode.NIGHT -> "Noc: při focení drž telefon v klidu"
            Mode.PRO -> "PRO: ruční ISO, čas, ostření a vyvážení bílé"
            Mode.PANO -> "Panorama: ťukni na spoušť a pomalu otáčej telefonem do strany"
            else -> ""
        })
        updateModeUi()
        startCamera()
    }

    private fun updateModeUi() {
        for (i in 0 until modeRow.childCount) {
            val tv = modeRow.getChildAt(i) as TextView
            val inMore = mode in moreModes()
            if (tv.tag == MORE) {
                tv.text = if (inMore && morePanel == null) "${mode.label} ▾" else "DALŠÍ"
                tv.contentDescription = if (inMore) "Režim ${mode.label}, další režimy" else "Další režimy"
            }
            val sel = if (morePanel != null) tv.tag == MORE else tv.tag == mode || (tv.tag == MORE && inMore)
            tv.setTextColor(if (sel) Color.WHITE else 0x99FFFFFF.toInt())
            tv.setTypeface(null, if (sel) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        val look = when {
            recording != null || pano != null -> R.drawable.shutter_rec
            mode == Mode.VIDEO -> R.drawable.shutter_video
            else -> R.drawable.shutter
        }
        shutter.setBackgroundResource(look)
        floatShutter.setBackgroundResource(look)
        // ve VIDEU posuvná spoušť není (jako u Samsungu)
        floatShutter.visibility = if (prefs.getBoolean(KEY_FLOAT, false) && mode != Mode.VIDEO) View.VISIBLE else View.GONE
        floatShutter.post { placeFloatShutter() }
        updateFxPanels()
        placePreview()
        shutter.contentDescription = if (mode == Mode.VIDEO) "Nahrávat video" else "Vyfotit"
        proPanel.visibility = if (mode == Mode.PRO && caps != null) View.VISIBLE else View.GONE
        updateTopBar()
    }

    private fun updateTopBar() {
        val hasFlash = camera?.cameraInfo?.hasFlashUnit() ?: true
        val photoLike = mode == Mode.PHOTO || mode == Mode.PRO || (mode == Mode.PORTRAIT && !bokehActive)
        flashBtn.visibility = if (photoLike && hasFlash) View.VISIBLE else View.GONE
        when (flashMode()) {
            ImageCapture.FLASH_MODE_AUTO -> Ui.quick(flashBtn, R.drawable.ic_flash, "A", "Blesk: automaticky", true)
            ImageCapture.FLASH_MODE_ON -> Ui.quick(flashBtn, R.drawable.ic_flash, "", "Blesk: zapnutý", true)
            else -> Ui.quick(flashBtn, R.drawable.ic_flash_off, "", "Blesk: vypnutý", false)
        }
        val photoMode = mode != Mode.VIDEO && mode != Mode.PANO
        filterBtn.visibility = if (photoMode) View.VISIBLE else View.GONE
        Ui.quick(filterBtn, R.drawable.ic_filter, "", "Filtry a barvy", fxMatrix() != null)
        scanBtn.visibility = if (photoMode) View.VISIBLE else View.GONE
        Ui.quick(scanBtn, R.drawable.ic_scan, "", "Skenovat dokument", false)
        ratioBtn.visibility = if (mode == Mode.PANO) View.GONE else View.VISIBLE
        resBtn.visibility = ratioBtn.visibility
        val t = prefs.getInt(KEY_TIMER, 0)
        val many = if (t > 0 && photoMode && timerShots() > 1) "×${timerShots()}" else ""
        Ui.quick(timerBtn, R.drawable.ic_timer, if (t == 0) "" else "$t s$many", if (t == 0) "Samospoušť: vypnutá" else "Samospoušť: $t s", t > 0)
        val palmOn = prefs.getBoolean(KEY_PALM, false)
        palmBtn.visibility = if (palmUsable()) View.VISIBLE else View.GONE
        Ui.quick(palmBtn, R.drawable.ic_hand, "", if (palmOn) "Focení gestem: zapnuté" else "Focení gestem: vypnuté", palmOn)
        if (mode == Mode.VIDEO) {
            val q = listOf("4K", "FHD", "HD", "SD")[prefs.getInt(KEY_VIDEO_Q, 1).coerceIn(0, 3)]
            Ui.quick(ratioBtn, null, q, "Kvalita videa: $q", false)
            val fps = "${prefs.getInt(KEY_FPS, 30)} fps"
            Ui.quick(resBtn, null, fps, "Snímková frekvence: $fps", false)
        } else {
            val ra = if (is169()) "16:9" else "4:3"
            Ui.quick(ratioBtn, null, ra, "Poměr stran: $ra", false)
            val rs = listOf("Max", "4M", "2M")[prefs.getInt(KEY_PHOTO_RES, 0).coerceIn(0, 2)]
            Ui.quick(resBtn, null, rs, "Rozlišení fotek: $rs", false)
        }
        val hdrOn = prefs.getBoolean(KEY_HDR, false)
        hdrBtn.visibility = if (mode == Mode.PHOTO && hdrAvailable) View.VISIBLE else View.GONE
        Ui.quick(hdrBtn, null, "HDR", if (hdrOn) "HDR: zapnuté" else "HDR: vypnuté", hdrOn)
        val gridOn = prefs.getBoolean(KEY_GRID, false)
        grid.visibility = if (gridOn) View.VISIBLE else View.GONE
        placePreview()
        grid.ratio = if (is169()) 16f / 9f else 4f / 3f
        flipBtn.contentDescription = if (prefs.getBoolean(KEY_FRONT, false)) "Přepnout na zadní kameru" else "Přepnout na přední kameru"
        updateQuickToggle()
    }

    // ---------- lišta rychlých voleb ⠿ ----------

    private fun setQuickBar(open: Boolean) {
        quickBar.visibility = if (open) View.VISIBLE else View.GONE
        zoomBox.visibility = if (open) View.GONE else View.VISIBLE
        prefs.edit().putBoolean(KEY_QUICK_OPEN, open).apply()
        updateQuickToggle()
    }

    /** Zapnuté volby v záhlaví (např. „⏱5 ✋ ⚡“), aby byly vidět i při zavřené liště. */
    private fun updateQuickToggle() {
        if (!::quickActive.isInitialized) return
        val parts = ArrayList<String>()
        val photoLike = mode == Mode.PHOTO || mode == Mode.PRO || (mode == Mode.PORTRAIT && !bokehActive)
        if (photoLike && flashBtn.visibility == View.VISIBLE) when (flashMode()) {
            ImageCapture.FLASH_MODE_AUTO -> parts += "⚡A"
            ImageCapture.FLASH_MODE_ON -> parts += "⚡"
        }
        val t = prefs.getInt(KEY_TIMER, 0)
        if (t > 0) parts += "⏱$t" + (if (mode != Mode.VIDEO && mode != Mode.PANO && timerShots() > 1) "×${timerShots()}" else "")
        if (mode != Mode.VIDEO && mode != Mode.PANO && fxMatrix() != null) parts += "🎨"
        if (palmUsable() && prefs.getBoolean(KEY_PALM, false)) parts += "✋"
        if (torchOn) parts += "🔦"
        if (mode == Mode.PHOTO && hdrAvailable && prefs.getBoolean(KEY_HDR, false)) parts += "HDR"
        val open = quickBar.visibility == View.VISIBLE
        quickActive.text = if (open) "" else Ui.inline(quickActive, parts.joinToString(" "))
        quickActive.visibility = if (quickActive.text.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Gesto dlaní jde jen ve FOTO, PRO a PORTRÉT (ne ve VIDEU a v NOCI). */
    private fun palmUsable() = mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.PORTRAIT

    /** Standardní rozbalovací nabídka s jednou zaškrtnutou hodnotou. */
    private fun pickMenu(anchor: View, labels: List<String>, values: List<Int>, current: Int, onPick: (Int) -> Unit) {
        val pm = android.widget.PopupMenu(this, anchor)
        labels.forEachIndexed { i, l -> pm.menu.add(1, i, i, l).isChecked = values.getOrNull(i) == current }
        pm.menu.setGroupCheckable(1, true, true)
        pm.setOnMenuItemClickListener { item -> values.getOrNull(item.itemId)?.let(onPick); true }
        pm.show()
    }

    /** Kvalita videa, kterou kamera umí (při chybě všechny – CameraX stejně zvolí nejbližší nižší). */
    private fun supportedVideoQualities(): Set<Int> {
        val all = setOf(0, 1, 2, 3)
        val info = camera?.cameraInfo ?: return all
        return runCatching {
            val sup = Recorder.getVideoCapabilities(info).getSupportedQualities(androidx.camera.core.DynamicRange.SDR)
            val m = mapOf(Quality.UHD to 0, Quality.FHD to 1, Quality.HD to 2, Quality.SD to 3)
            sup.mapNotNull { m[it] }.toSet().ifEmpty { all }
        }.getOrDefault(all)
    }

    /** Přední ↔ zadní kamera (tlačítko nahoře nebo švihnutí do strany). */
    private fun flipCamera() {
        if (recording != null || countdown != null || series != null || pano != null || openDialogs > 0) return
        val front = !prefs.getBoolean(KEY_FRONT, false)
        prefs.edit().putBoolean(KEY_FRONT, front).apply()
        torchOn = false
        zoomAnimator?.cancel()
        say(if (front) "Přední kamera" else "Zadní kamera")
        updateTopBar()
        startCamera()
    }

    private fun updateTorchUi() {
        Ui.quick(torchBtn, R.drawable.ic_torch, "", if (torchOn) "Svítilna: zapnutá" else "Svítilna: vypnutá", torchOn)
        updateQuickToggle()
    }

    // ---------- spoušť: klepnutí, podržení, samospoušť ----------

    private fun setupShutter() {
        attachShutter(shutter, false)
        attachShutter(floatShutter, true)
    }

    /** Obě spouště se chovají stejně; posuvnou jde navíc přetáhnout. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachShutter(shutterView: View, movable: Boolean) {
        var fired = false        // rychlá spoušť: vyfoceno už při dotyku
        var moving = false
        var sx = 0f; var sy = 0f; var vx = 0f; var vy = 0f
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop * 1.5f
        shutterView.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    shutterHeld = true
                    longFired = false
                    moving = false
                    sx = ev.rawX; sy = ev.rawY; vx = v.x; vy = v.y
                    v.isPressed = true
                    fired = !movable && prefs.getBoolean(KEY_QUICK_TAP, false) && mode != Mode.VIDEO && mode != Mode.PANO
                    if (fired) onShutterClick() else ui.postDelayed(shutterLongPress, 450)
                }
                MotionEvent.ACTION_MOVE -> if (movable && !longFired) {
                    if (!moving && kotlin.math.hypot(ev.rawX - sx, ev.rawY - sy) > slop) {
                        moving = true
                        v.isPressed = false
                        ui.removeCallbacks(shutterLongPress)
                    }
                    if (moving) {
                        val a = floatArea()
                        v.x = (vx + ev.rawX - sx).coerceIn(a.left, maxOf(a.left, a.right - v.width))
                        v.y = (vy + ev.rawY - sy).coerceIn(a.top, maxOf(a.top, a.bottom - v.height))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    shutterHeld = false
                    v.isPressed = false
                    ui.removeCallbacks(shutterLongPress)
                    when {
                        moving -> saveFloatShutter()
                        fired -> {}
                        longFired -> endHold()
                        else -> onShutterClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    shutterHeld = false
                    v.isPressed = false
                    ui.removeCallbacks(shutterLongPress)
                    if (moving) saveFloatShutter()
                    if (longFired) endHold()
                }
            }
            true
        }
    }

    /** Kde smí posuvná spoušť být: v obraze kamery mezi záhlavím a spodním ovládáním. */
    private fun floatArea(): RectF {
        val r = previewRect()
        val top = findViewById<View>(R.id.folder_box).let { it.height + dp(36) }.toFloat()
        val bottom = findViewById<View>(R.id.bottom_box).top + dp(20).toFloat()
        r.top = maxOf(r.top, top)
        r.bottom = minOf(r.bottom, bottom).coerceAtLeast(r.top + dp(70))
        return r
    }

    /** Poloha se pamatuje jako podíl plochy, aby seděla i při jiném poměru stran. */
    private fun placeFloatShutter() {
        val v = floatShutter
        if (v.visibility != View.VISIBLE || v.width == 0 || v.isPressed) return
        val a = floatArea()
        v.x = a.left + (a.width() - v.width) * prefs.getFloat(KEY_FLOAT_X, 0.02f)
        v.y = a.top + (a.height() - v.height) * prefs.getFloat(KEY_FLOAT_Y, 0.75f)
    }

    private fun saveFloatShutter() {
        val v = floatShutter
        val a = floatArea()
        prefs.edit()
            .putFloat(KEY_FLOAT_X, ((v.x - a.left) / (a.width() - v.width).coerceAtLeast(1f)).coerceIn(0f, 1f))
            .putFloat(KEY_FLOAT_Y, ((v.y - a.top) / (a.height() - v.height).coerceAtLeast(1f)).coerceIn(0f, 1f))
            .apply()
    }

    private val shutterLongPress = Runnable {
        // podržení jen při běžném focení (FOTO, PRO) bez samospouště
        if ((mode == Mode.PHOTO || mode == Mode.PRO) && recording == null && countdown == null) {
            longFired = true
            startHold()
        }
    }

    private fun startHold() {
        if (prefs.getInt(KEY_HOLD, HOLD_VIDEO) == HOLD_BURST) {
            bursting = true
            burstCount = 0
            burstTick.run()
        } else {
            // rychlé video: přepnout kameru na video a po připojení hned nahrávat
            quickVideo = true
            say("Rychlé video – drž spoušť…")
            startCamera()
        }
    }

    private fun endHold() {
        if (bursting) {
            bursting = false
            say("Série: $burstCount snímků")
            return
        }
        if (quickVideo) {
            if (recording != null) recording?.stop()
            else { quickVideo = false; startCamera() }   // puštěno dřív, než se kamera přepnula
        }
    }

    private val burstTick: Runnable = object : Runnable {
        override fun run() {
            if (!bursting) return
            if (pending.get() < 3) {
                takePhoto()
                burstCount++
            }
            ui.postDelayed(this, 200)
        }
    }

    private fun onShutterClick() {
        if (countdown != null) {
            cancelCountdown()
            say("Samospoušť zrušena")
            return
        }
        if (series != null) {
            cancelSeries()
            say("Série zrušena")
            return
        }
        if (pano != null) {
            finishPano()
            return
        }
        val t = prefs.getInt(KEY_TIMER, 0)
        // samospoušť se nepoužije pro zastavení nahrávání
        if (t > 0 && recording == null) startCountdown(t) else shoot()
    }

    private fun shoot() {
        when (mode) {
            Mode.VIDEO -> toggleRecording()
            Mode.PANO -> startPano()
            Mode.PORTRAIT -> if (bokehActive) takePhoto() else takePortraitSoftware()
            Mode.NIGHT -> {
                say("Noční snímek – drž telefon v klidu…")
                takePhoto()
            }
            else -> takePhoto()
        }
    }

    /** Rozpoznaná otevřená dlaň → odpočet (nastavená samospoušť, jinak 2 s). */
    private fun onPalm() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now < palmBlockedUntil) return
        if (countdown != null || recording != null || openDialogs > 0 || bursting || series != null) return
        if (mode == Mode.VIDEO || quickVideo || imageCapture == null) return
        val t = prefs.getInt(KEY_TIMER, 0).let { if (it > 0) it else 2 }
        // během odpočtu a 2 s po vyfocení další dlaň nic nespustí
        palmBlockedUntil = now + t * 1000L + 2000L + (timerShots() - 1) * timerGap()
        say("✋ Dlaň – fotím za $t s")
        startCountdown(t)
    }

    private fun startCountdown(seconds: Int) {
        var left = seconds
        countdownText.visibility = View.VISIBLE
        val tick = object : Runnable {
            override fun run() {
                if (left <= 0) {
                    countdownText.visibility = View.GONE
                    countdown = null
                    stopBlinks()
                    timerShot = true
                    shoot()
                    timerShot = false
                    if (timerShots() > 1 && mode != Mode.VIDEO && mode != Mode.PANO) startSeries(timerShots())
                    return
                }
                countdownText.text = left.toString()
                // poslední sekunda: 3× rychle, jinak jednou; vše skončí ~0,5 s před snímkem
                val times = if (left == 1) listOf(0L, 170L, 340L) else listOf(0L)
                countdownSignal(times, last = left == 1)
                left--
                ui.postDelayed(this, 1000)
            }
        }
        countdown = tick
        tick.run()
    }

    // ---------- časovač s více fotkami ----------

    private var series: Runnable? = null
    private fun timerShots() = prefs.getInt(KEY_TIMER_SHOTS, 1).coerceIn(1, 7)
    /** Rozestup snímků v ms. */
    private fun timerGap() = prefs.getInt(KEY_TIMER_GAP, 20).coerceIn(10, 30) * 100L

    /** První snímek už vyfotil časovač; zbytek po zvoleném rozestupu (další čeká, až se předchozí uloží). */
    private fun startSeries(total: Int) {
        var done = 1
        val run = object : Runnable {
            override fun run() {
                if (series !== this) return
                if (savingBusy || pending.get() >= 3) { ui.postDelayed(this, 200); return }
                timerShot = true
                shoot()
                timerShot = false
                done++
                if (done < total) ui.postDelayed(this, timerGap()) else series = null
                if (!savingBusy) say("Snímek $done / $total")
            }
        }
        series = run
        ui.postDelayed(run, timerGap())
    }

    private fun cancelSeries() {
        series?.let { ui.removeCallbacks(it) }
        series = null
    }

    private fun cancelCountdown() {
        cancelSeries()
        countdown?.let { ui.removeCallbacks(it) }
        countdown = null
        countdownText.visibility = View.GONE
        stopBlinks()
    }

    /** Zvuk závěrky podle nastavení (běžné focení / časovač); ztlumený telefon = ticho. */
    private fun playShutter() {
        val on = if (timerShot) prefs.getBoolean(KEY_SOUND_TIMER, false) else prefs.getBoolean(KEY_SOUND_SHOT, false)
        if (!on || !soundAllowed()) return
        playSound(soundClick)
    }

    private fun soundAllowed(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        return am.ringerMode == android.media.AudioManager.RINGER_MODE_NORMAL
    }

    /** Pípnutí a bliknutí LED v jedné sekundě odpočtu. */
    private fun countdownSignal(times: List<Long>, last: Boolean) {
        val beep = prefs.getBoolean(KEY_SOUND_TIMER, false) && soundAllowed()
        val led = prefs.getBoolean(KEY_TIMER_BLINK, false) && !prefs.getBoolean(KEY_FRONT, false) &&
            camera?.cameraInfo?.hasFlashUnit() == true && !torchOn
        if (!beep && !led) return
        // délka bliknutí podle okolního světla: v noci krátce (neoslní), ve dne déle (je vidět)
        val lux = ambientLux
        // co nejkratší záblesky (kratší než ~30 ms se svítilna nemusí stihnout rozsvítit)
        val dur = when {
            lux == null -> 40L
            lux < 15f -> 30L
            lux < 300f -> 40L
            else -> 60L
        }.let { if (last) it.coerceAtMost(40L) else it }
        for (t in times) {
            val r = Runnable {
                // pípnutí odpočtu = systémový zvuk fotoaparátu, stejná hlasitost jako cvaknutí
                if (beep) playSound(soundBeep)
                if (led) {
                    camera?.cameraControl?.enableTorch(true)
                    val off = Runnable { if (!torchOn) camera?.cameraControl?.enableTorch(false) }
                    blinkRuns += off
                    ui.postDelayed(off, dur)
                }
            }
            blinkRuns += r
            ui.postDelayed(r, t)
        }
    }

    /** Zrušit naplánovaná bliknutí a vrátit svítilnu do stavu před odpočtem. */
    private fun stopBlinks() {
        blinkRuns.forEach { ui.removeCallbacks(it) }
        blinkRuns.clear()
        if (prefs.getBoolean(KEY_TIMER_BLINK, false)) camera?.cameraControl?.enableTorch(torchOn)
    }

    // ---------- zoom ----------

    private val hideZoomSlider = Runnable {
        zoomSliderRow.visibility = View.GONE
        zoomRow.visibility = View.VISIBLE
        zoomRow.alpha = 1f
    }

    /** Páčka zoomu se používá (VIDEO vždy, FOTO/PRO podle nastavení). */
    private fun useLever() = boundVideo() || prefs.getInt(KEY_ZOOM_HOLD, 0) == 1

    private fun buildZoomButtons() {
        zoomRow.removeAllViews()
        ui.removeCallbacks(hideExtra)
        zoomExtra.visibility = View.GONE
        quickToggle.visibility = View.VISIBLE
        val zs = camera?.cameraInfo?.zoomState?.value ?: return
        val stops = mutableListOf<Float>()
        if (zs.minZoomRatio < 0.95f) stops += zs.minZoomRatio
        stops += 1f
        listOf(2f, 3f, 5f, 10f).filter { it <= zs.maxZoomRatio + 0.01f }.forEach { stops += it }
        zoomExtraStops = stops.filter { it > 3.01f }
        stops.removeAll { it > 3.01f }
        zoomStops = stops
        hideRuler()
        buildZoomExtra()
        // předvolby pořád vidět v jedné pilulce
        val size = dp(38)
        for (s in stops) {
            val tv = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 12.5f
                maxLines = 1
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(size, dp(38))
                contentDescription = "Zoom ${fmtZoom(s)}"
            }
            attachZoomButtonTouch(tv, s)
            zoomRow.addView(tv)
        }
        updateZoomUi(zs.zoomRatio)
    }

    /**
     * Ťuknutí = daný zoom (na vybraný = další předvolby), podržení promění řadu v pravítko, u videa v páčku.
     * Páčka má střed vždy uprostřed displeje, i když se drží tlačítko vlevo (1×) nebo vpravo:
     * zoom stojí, dokud prst nedojede ke středu nebo nevyrazí od místa podržení směrem ven.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachZoomButtonTouch(v: View, stop: Float) {
        var downX = 0f
        var longFired = false
        val longPress = Runnable {
            longFired = true
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            if (useLever()) startLever(downX) else startRuler(downX)
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    longFired = false
                    ui.postDelayed(longPress, 350)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (leverActive) moveLever(e.rawX, downX)
                    else if (ruler.dragging) ruler.drag(e.rawX)
                }
                MotionEvent.ACTION_UP -> {
                    ui.removeCallbacks(longPress)
                    if (leverActive) stopLever()
                    else if (ruler.dragging) releaseRuler()
                    else if (!longFired) tapZoom(stop)
                }
                MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(longPress)
                    if (leverActive) stopLever()
                    else if (ruler.dragging) releaseRuler()
                }
            }
            true
        }
        // čtečka obrazovky
        v.setOnClickListener { zoomTo(stop) }
    }

    private val leverTick = object : Runnable {
        override fun run() {
            if (!leverActive) return
            val cam = camera ?: return
            val zs = cam.cameraInfo.zoomState.value ?: return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = ((now - leverLastTick).coerceIn(1, 100)) / 1000.0
            leverLastTick = now
            val dead = dp(24).toFloat()
            val full = dp(150).toFloat()
            val ad = abs(leverDx)
            val norm = if (leverArmed) ((ad - dead) / (full - dead)).coerceIn(0f, 1f) else 0f
            // ukazatel páčky: střed = stojí
            zoomSlider.progress = (500 + (leverDx / full).coerceIn(-1f, 1f) * 500).toInt()
            if (norm > 0f) {
                // rychlost roste s výchylkou (kvadraticky), plná výchylka = celý rozsah za ~2 s
                val range = Math.log((zs.maxZoomRatio / zs.minZoomRatio).toDouble())
                val rate = range / 2.0 * norm * norm * (if (leverDx > 0) 1 else -1)
                val nz = (leverZoom * Math.exp(rate * dt)).toFloat().coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                val atEnd = nz <= zs.minZoomRatio + 0.001f || nz >= zs.maxZoomRatio - 0.001f
                if (atEnd && !leverAtEnd) zoomRow.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                leverAtEnd = atEnd
                if (nz != leverZoom) {
                    leverZoom = nz
                    cam.cameraControl.setZoomRatio(nz)
                    zoomSliderText.text = fmtZoom(nz)
                }
            } else leverAtEnd = false
            ui.postDelayed(this, 16)
        }
    }

    /** Poloha prstu od středu displeje. */
    private fun moveLever(x: Float, downX: Float) {
        val loc = IntArray(2)
        zoomBox.getLocationOnScreen(loc)
        leverDx = x - (loc[0] + zoomBox.width / 2f)
        if (!leverArmed) {
            val start = downX - (loc[0] + zoomBox.width / 2f)
            val outward = if (start < 0) downX - x else x - downX
            // blízko středu, přejetí přes něj (rychlý pohyb), nebo pohyb ven
            leverArmed = abs(leverDx) < dp(24) || leverDx * start < 0f || outward > dp(10)
        }
    }

    private fun startLever(downX: Float) {
        val zs = camera?.cameraInfo?.zoomState?.value ?: return
        zoomAnimator?.cancel()
        leverActive = true
        leverArmed = false
        moveLever(downX, downX)
        leverAtEnd = false
        leverZoom = zs.zoomRatio
        leverLastTick = android.os.SystemClock.uptimeMillis()
        ui.removeCallbacks(hideZoomSlider)
        zoomSliderText.text = fmtZoom(leverZoom)
        zoomSlider.isEnabled = false
        // tlačítko zůstává (průhledné) a dál přijímá pohyb prstu
        zoomRow.alpha = 0f
        zoomSliderRow.visibility = View.VISIBLE
        ui.post(leverTick)
    }

    private fun stopLever() {
        leverActive = false
        ui.removeCallbacks(leverTick)
        zoomSlider.isEnabled = true
        zoomSliderRow.visibility = View.GONE
        zoomRow.alpha = 1f
        zoomRow.visibility = View.VISIBLE
        camera?.cameraInfo?.zoomState?.value?.let { updateZoomUi(it.zoomRatio) }
    }

    /** Ve videu plynulý přechod (rychlost v nastavení), jinak okamžitě. */
    private fun zoomTo(target: Float) {
        val cam = camera ?: return
        zoomAnimator?.cancel()
        if (!boundVideo()) {
            cam.cameraControl.setZoomRatio(target)
            return
        }
        val from = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
        val ms = when (prefs.getInt(KEY_ZOOM_SPEED, 1)) { 0 -> 2000L; 2 -> 350L; else -> 900L }
        zoomAnimator = ValueAnimator.ofFloat(from, target).apply {
            duration = ms
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { camera?.cameraControl?.setZoomRatio(it.animatedValue as Float) }
            start()
        }
    }

    // ---------- pravítko zoomu a další předvolby ----------

    private val hideExtra = Runnable {
        zoomExtra.visibility = View.GONE
        quickToggle.visibility = View.VISIBLE
    }

    private fun buildZoomExtra() {
        zoomExtra.removeAllViews()
        for (v in zoomExtraStops) zoomExtra.addView(TextView(this).apply {
            text = fmtStop(v)
            gravity = Gravity.CENTER
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.dark_circle)
            contentDescription = "Zoom ${fmtZoom(v)}"
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(5) }
            setOnClickListener { zoomTo(v); ui.removeCallbacks(hideExtra); hideExtra.run() }
        })
    }

    /** Ťuknutí na už vybraný zoom ukáže na chvíli 5× a 10× místo ⠿. */
    private fun tapZoom(stop: Float) {
        val cur = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: return
        if (abs(cur - stop) < 0.05f && zoomExtraStops.isNotEmpty()) {
            quickToggle.visibility = View.INVISIBLE
            zoomExtra.visibility = View.VISIBLE
            ui.removeCallbacks(hideExtra)
            ui.postDelayed(hideExtra, 2500)
        } else zoomTo(stop)
    }

    private val closeRuler = Runnable { hideRuler() }

    private fun startRuler(rawX: Float) {
        val zs = camera?.cameraInfo?.zoomState?.value ?: return
        zoomAnimator?.cancel()
        ui.removeCallbacks(closeRuler)
        ui.removeCallbacks(hideExtra); hideExtra.run()
        val all = zoomStops + zoomExtraStops
        ruler.setRange(zs.minZoomRatio, zs.maxZoomRatio, all)
        ruler.setValue(zs.zoomRatio)
        ruler.endSpace = 0
        rulerPresets.removeAllViews()
        for (v in all) rulerPresets.addView(TextView(this).apply {
            text = fmtStop(v)
            tag = v
            gravity = Gravity.CENTER
            textSize = 14f
            contentDescription = "Zoom ${fmtZoom(v)}"
            layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
            setOnClickListener {
                camera?.cameraControl?.setZoomRatio(v)
                ruler.setValue(v)
                updateRulerUi(v)
                ui.removeCallbacks(closeRuler)
                ui.postDelayed(closeRuler, 4000)
            }
        })
        rulerClose.visibility = View.GONE
        // tlačítko zůstává (průhledné) a dál přijímá pohyb prstu
        zoomRow.alpha = 0f
        rulerBox.visibility = View.VISIBLE
        rulerValue.visibility = View.VISIBLE
        updateRulerUi(zs.zoomRatio)
        ruler.startDrag(rawX)
    }

    /** Puštění po podržení: pravítko zůstane, přibudou předvolby a ✕; samo se zavře po 4 s. */
    private fun releaseRuler() {
        ruler.endDrag()
        ruler.endSpace = dp(36)
        rulerClose.visibility = View.VISIBLE
        modeScroll.visibility = View.GONE
        rulerPresets.visibility = View.VISIBLE
        ui.removeCallbacks(closeRuler)
        ui.postDelayed(closeRuler, 4000)
    }

    private fun hideRuler() {
        ui.removeCallbacks(closeRuler)
        ruler.endDrag()
        rulerBox.visibility = View.GONE
        rulerValue.visibility = View.GONE
        rulerPresets.visibility = View.GONE
        modeScroll.visibility = View.VISIBLE
        if (!leverActive) zoomRow.alpha = 1f
        camera?.cameraInfo?.zoomState?.value?.let { updateZoomUi(it.zoomRatio) }
    }

    private fun updateRulerUi(v: Float) {
        rulerValue.text = String.format(Locale("cs", "CZ"), "%.1f×", v)
        for (i in 0 until rulerPresets.childCount) {
            val tv = rulerPresets.getChildAt(i) as TextView
            val on = abs((tv.tag as Float) - v) < 0.05f
            tv.setTextColor(if (on) ACCENT else Color.WHITE)
            if (on) tv.setBackgroundResource(R.drawable.dark_pill) else tv.background = null
        }
    }

    private fun updateZoomUi(ratio: Float) {
        if (leverActive) return
        // roztažení prstů při otevřeném pravítku
        if (rulerBox.visibility == View.VISIBLE && !ruler.dragging) {
            ruler.setValue(ratio)
            updateRulerUi(ratio)
        }
        if (zoomStops.isEmpty()) return
        var active = 0
        zoomStops.forEachIndexed { i, s -> if (ratio + 0.01f >= s) active = i }
        for (i in 0 until zoomRow.childCount) {
            val tv = zoomRow.getChildAt(i) as TextView
            val on = i == active
            tv.text = if (on) fmtZoom(ratio) else fmtStop(zoomStops[i])
            if (on) tv.setBackgroundResource(R.drawable.zoom_on) else tv.background = null
            tv.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    /** Nevybraná předvolba krátce: „.6“, „2“, „10“. */
    private fun fmtStop(v: Float): String {
        val r = (v * 10f).roundToInt()
        return if (r < 10) ".$r" else if (r % 10 == 0) "${r / 10}" else fmtZoom(v).removeSuffix("×")
    }

    private fun fmtZoom(v: Float): String {
        val r = (v * 10f).roundToInt() / 10f
        return if (abs(r - r.roundToInt()) < 0.05f) "${r.roundToInt()}×"
        else String.format(Locale("cs", "CZ"), "%.1f×", r)
    }

    // ---------- ostření, expozice, zámek ----------

    /** Skutečná plocha obrazu kamery v náhledu (náhled je FIT_CENTER, nahoře/dole mohou být černé pruhy). */
    private fun previewRect(): RectF {
        val w = preview.width.toFloat()
        val h = preview.height.toFloat()
        val ratio = if (is169()) 16f / 9f else 4f / 3f
        var cw = w
        var ch = w * ratio
        if (ch > h) {
            ch = h
            cw = h / ratio
        }
        val left = (w - cw) / 2f
        val top = (h - ch) / 2f
        return RectF(left, top, left + cw, top + ch)
    }

    /** Přestane sledovat ťuknuté místo a vrátí běžné ostření. */
    private fun stopTracking() {
        tapTracker.stop()
        faceOverlay.track(null)
        faceFocus.unfollow()
    }

    private fun focusAt(x: Float, y: Float, lock: Boolean) {
        val cam = camera ?: return
        val r = previewRect()
        if (!r.contains(x, y)) return   // ťuknutí do černého pruhu mimo obraz – nic nedělat

        if (aeAfLocked && !lock) {
            aeAfLocked = false
            lockLabel.visibility = View.GONE
        }
        // ťuknutí do rámečku sledování ho zruší
        val cancel = !lock && faceOverlay.inTrack(x, y)
        stopTracking()
        if (cancel) {
            cam.cameraControl.cancelFocusAndMetering()
            ui.removeCallbacks(hideExposure)
            hideExposure.run()
            return
        }
        // ťuknutí na obličej ho vybere a kamera se ho drží; jinde ostří na místo jako dosud
        if (!lock && faceFocus.pick(x, y)) {
            focusRing.visibility = View.INVISIBLE
            if (cam.cameraInfo.exposureState.isExposureCompensationSupported && !(mode == Mode.PRO && pro.manualExposure)) {
                exposureRow.visibility = View.VISIBLE
            }
            ui.removeCallbacks(hideExposure)
            ui.postDelayed(hideExposure, 4000)
            return
        }
        faceFocus.pause(5000)
        val manualFocus = mode == Mode.PRO && pro.manualFocus
        val manualExp = mode == Mode.PRO && pro.manualExposure
        var flags = 0
        if (!manualFocus) flags = flags or FocusMeteringAction.FLAG_AF
        if (!manualExp) flags = flags or FocusMeteringAction.FLAG_AE
        if (flags != 0) {
            val point = preview.meteringPointFactory.createPoint(x, y)
            val b = FocusMeteringAction.Builder(point, flags)
            // sledování: po doostření převezme kamera průběžné ostření na pohyblivé místo
            val track = !lock && prefs.getBoolean(KEY_TRACK, true) && faceFocus.canTrack() &&
                tapTracker.start(x, y, dp(64).toFloat())
            if (lock) b.disableAutoCancel() else b.setAutoCancelDuration(if (track) 2 else 5, TimeUnit.SECONDS)
            cam.cameraControl.startFocusAndMetering(b.build())
        }
        if (lock) {
            aeAfLocked = true
            lockLabel.visibility = View.VISIBLE
            vibrate()
        }

        // kroužek vždy celý uvnitř obrazu
        val hw = focusRing.width / 2f
        val hh = focusRing.height / 2f
        val cx = x.coerceIn(r.left + hw, r.right - hw)
        val cy = y.coerceIn(r.top + hh, r.bottom - hh)
        focusRing.x = cx - hw
        focusRing.y = cy - hh
        focusRing.visibility = View.VISIBLE
        focusRing.scaleX = 1.4f; focusRing.scaleY = 1.4f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(200).start()

        if (cam.cameraInfo.exposureState.isExposureCompensationSupported && !manualExp) exposureRow.visibility = View.VISIBLE
        ui.removeCallbacks(hideExposure)
        ui.postDelayed(hideExposure, 4000)
    }

    private fun updateExposureText(idx: Int) {
        val step = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat() ?: 0f
        val ev = idx * step
        exposureText.text = if (abs(ev) < 0.05f) "☀ 0" else String.format(Locale("cs", "CZ"), "☀ %+.1f", ev)
    }

    // ---------- režim PRO ----------

    private fun proItems(): List<Pair<String, String>> {
        val c = caps ?: return emptyList()
        val l = mutableListOf<Pair<String, String>>()
        if (c.manualSensor && c.isoValues.isNotEmpty()) l += "ISO" to ProState.fmtIso(pro.iso)
        if (c.manualSensor && c.expValues.isNotEmpty()) l += "ČAS" to ProState.fmtExp(pro.exposureNs)
        if (c.minFocus > 0f) l += "OSTŘENÍ" to ProState.fmtFocus(pro.focus)
        if (c.awbValues.isNotEmpty()) l += "VB" to (c.awbValues.firstOrNull { it.first == pro.awb }?.second ?: "Auto")
        return l
    }

    private fun buildProChips() {
        proChips.removeAllViews()
        val items = proItems()
        if (items.isEmpty()) {
            proChips.addView(TextView(this).apply {
                text = "Telefon nepovoluje ruční nastavení"
                setTextColor(Color.WHITE); textSize = 13f
                setPadding(dp(8), dp(6), dp(8), dp(6))
            })
            proBarRow.visibility = View.GONE
            return
        }
        items.forEachIndexed { i, (key, value) ->
            proChips.addView(TextView(this).apply {
                text = "$key\n$value"
                tag = key
                gravity = Gravity.CENTER
                textSize = 12f
                setTextColor(if (key == proSelKey()) ACCENT else Color.WHITE)
                setTypeface(null, if (key == proSelKey()) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setPadding(0, dp(4), 0, dp(4))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    proSel = if (proSelKey() == key) -1 else i
                    buildProChips()
                }
            })
        }
        val key = proSelKey()
        if (key == null) {
            proBarRow.visibility = View.GONE
            return
        }
        // poloha 0 = Auto
        val c = caps!!
        val (count, pos) = when (key) {
            "ISO" -> c.isoValues.size to (pro.iso?.let { c.isoValues.indexOf(it) + 1 } ?: 0)
            "ČAS" -> c.expValues.size to (pro.exposureNs?.let { c.expValues.indexOf(it) + 1 } ?: 0)
            "OSTŘENÍ" -> FOCUS_STEPS to (pro.focus?.let { (it / c.minFocus * (FOCUS_STEPS - 1)).roundToInt() + 1 } ?: 0)
            else -> c.awbValues.size to (c.awbValues.indexOfFirst { it.first == pro.awb } + 1)
        }
        proBar.max = count
        proBar.progress = pos.coerceIn(0, count)
        proValue.text = items.firstOrNull { it.first == key }?.second ?: ""
        proBarRow.visibility = View.VISIBLE
    }

    private fun proSelKey(): String? = proItems().getOrNull(proSel)?.first

    private fun onProBar(p: Int) {
        val c = caps ?: return
        val cam = camera ?: return
        when (proSelKey()) {
            "ISO" -> pro.iso = if (p == 0) null else c.isoValues[p - 1]
            "ČAS" -> pro.exposureNs = if (p == 0) null else c.expValues[p - 1]
            "OSTŘENÍ" -> pro.focus = if (p == 0) null else c.minFocus * (p - 1) / (FOCUS_STEPS - 1)
            "VB" -> pro.awb = if (p == 0) null else c.awbValues[p - 1].first
            else -> return
        }
        pro.apply(cam, c)
        if (pro.manualExposure) exposureRow.visibility = View.GONE
        // jen texty, ať posuvník při tažení nepřeskakuje
        val items = proItems()
        for (i in 0 until proChips.childCount) {
            val tv = proChips.getChildAt(i) as? TextView ?: continue
            items.firstOrNull { it.first == tv.tag }?.let { tv.text = "${it.first}\n${it.second}" }
        }
        proValue.text = items.firstOrNull { it.first == proSelKey() }?.second ?: ""
    }

    /**
     * Dolní navigační lišta (Zpět / Přehled / Domů) stále vidět, horní stavový řádek skrytý
     * (jako fotoaparát Samsungu). Obsah [content] se odsadí nad navigační lištu.
     */
    private fun keepNavBar(w: android.view.Window, content: View) {
        WindowCompat.setDecorFitsSystemWindows(w, false)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(nb.left, 0, nb.right, nb.bottom)
            insets
        }
        WindowInsetsControllerCompat(w, w.decorView).apply {
            show(WindowInsetsCompat.Type.navigationBars())
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        androidx.core.view.ViewCompat.requestApplyInsets(content)
    }

    // ---------- poloha (GPS) – jen když je zapnutá ----------

    private fun gpsAllowed() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Poloha do fotky / videa; null = vypnuto, bez povolení nebo neznámá (starší než 10 min se nepoužije). */
    private fun currentGps(): android.location.Location? {
        if (!prefs.getBoolean(KEY_GPS, false) || !gpsAllowed()) return null
        val l = gpsLocation ?: return null
        return if (System.currentTimeMillis() - l.time < 10 * 60 * 1000L) l else null
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (!prefs.getBoolean(KEY_GPS, false) || !gpsAllowed()) return
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        for (p in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                if (lm.isProviderEnabled(p)) {
                    lm.getLastKnownLocation(p)?.let { l -> if (gpsLocation == null || l.time > gpsLocation!!.time) gpsLocation = l }
                    lm.requestLocationUpdates(p, 10_000L, 10f, gpsListener, mainLooper)
                }
            }
        }
    }

    private fun stopGps() {
        runCatching { (getSystemService(LOCATION_SERVICE) as android.location.LocationManager).removeUpdates(gpsListener) }
    }

    /** Přepínač Poloha: při zapnutí si řekne o povolení; bez povolení zůstane vypnutý. */
    private fun gpsSwitchRow(list: LinearLayout) {
        val sw = android.widget.Switch(this).apply { isChecked = prefs.getBoolean(KEY_GPS, false) && gpsAllowed() }
        val (r, sum) = Ui.card(this, R.drawable.ic_location, "Ukládat polohu do fotek a videí", sw)
        sum.text = "Na mapě v galerii (např. Synology Photos) – ve výchozím stavu vypnuto"
        sw.setOnCheckedChangeListener { _, on ->
            if (!on) {
                prefs.edit().putBoolean(KEY_GPS, false).apply()
                stopGps(); gpsLocation = null
                return@setOnCheckedChangeListener
            }
            if (gpsAllowed()) {
                prefs.edit().putBoolean(KEY_GPS, true).apply(); startGps()
            } else {
                onLocationResult = { ok ->
                    if (ok) { prefs.edit().putBoolean(KEY_GPS, true).apply(); startGps() }
                    else {
                        sw.isChecked = false
                        Toast.makeText(this, "Bez povolení polohy se poloha neukládá.", Toast.LENGTH_SHORT).show()
                    }
                }
                askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
        }
        r.setOnClickListener { sw.toggle() }
        list.addView(r)
    }

    // ---------- počet fotek ve složce a volné místo ----------

    /** Spočítá fotky a videa v aktuální složce (jedním dotazem) a zkontroluje volné místo v telefonu. */
    private fun refreshFolderCount() {
        ioExecutor.execute {
            var ph = 0; var vi = 0
            runCatching {
                val treeUri = treeUri() ?: return@runCatching
                var dir: DocumentFile? = DocumentFile.fromTreeUri(this, treeUri)
                // podsložka z nastavení (bez složky podle data) – počítají se i její složky podle data
                val custom = prefs.getString(KEY_SUB, "")!!.split('/').map { it.trim().safe() }.filter { it.isNotEmpty() }
                for (part in custom) dir = dir?.findFile(part)?.takeIf { it.isDirectory }
                val d = dir ?: return@runCatching
                val DS = android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                fun count(docId: String, depth: Int) {
                    val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                    contentResolver.query(children, arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                    ), null, null, null)?.use { c ->
                        val dirs = mutableListOf<String>()
                        while (c.moveToNext()) {
                            val id = c.getString(0) ?: continue
                            val raw = c.getString(1) ?: ""
                            val n = raw.lowercase()
                            if (c.getString(2) == DS) { if (depth == 0 && DATE_DIR.matches(raw)) dirs += id; continue }
                            when {
                                n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".heic") || n.endsWith(".png") || n.endsWith(".pdf") -> ph++
                                n.endsWith(".mp4") || n.endsWith(".mov") -> vi++
                            }
                        }
                        dirs.forEach { count(it, depth + 1) }
                    }
                }
                count(android.provider.DocumentsContract.getDocumentId(d.uri), 0)
            }
            val free = runCatching { android.os.StatFs(android.os.Environment.getDataDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)
            runOnUiThread {
                folderPhotos = ph; folderVideos = vi
                updateCount()
                // málo místa: upozornit jednou (znovu až po uvolnění a novém zaplnění)
                if (free < 500L * 1024 * 1024) {
                    if (!lowSpaceWarned) {
                        lowSpaceWarned = true
                        val msg = "⚠ V telefonu zbývá jen ${fmtSize(free)} místa – fotky se brzy nebudou mít kam uložit."
                        say(msg, keep = true)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                } else if (free > 1024L * 1024 * 1024) lowSpaceWarned = false
            }
        }
    }

    // ---------- přenos nastavení do druhého telefonu ----------

    private fun showTransferSettings() {
        AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Přenést nastavení"))
            .setMessage("Uloží servery a nastavení aplikace do souboru (bez hesel a bez složky v telefonu). " +
                "Soubor pošli do druhého telefonu a tam ho načti; hesla k serverům a složku pak doplníš.")
            .setPositiveButton("Uložit do souboru") { _, _ -> exportSettings.launch("foto-do-slozky-nastaveni.json") }
            .setNeutralButton("Načíst ze souboru") { _, _ -> importSettings.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
            .show()
            .pauseCamera()
    }

    /** Klíče, které se nepřenáší (složka v telefonu, stav procházení a aktualizací…). */
    private fun transferable(key: String) = key != KEY_TREE && !key.startsWith("browse") &&
        key !in setOf(KEY_UPD_DL, KEY_UPD_DL_NAME, KEY_HINT_COUNT, KEY_NOTIF_ASKED, KEY_MEDIA_ASKED, KEY_LAST_PRUNE, UploadWorker.LAST_RESULT)

    private fun doExportSettings(uri: Uri) {
        runCatching {
            val servers = org.json.JSONArray()
            ServerSettings.all(this).forEach { servers.put(it.copy(password = "").toJson()) }
            val p = org.json.JSONObject()
            for ((k, v) in prefs.all) {
                if (!transferable(k) || v == null) continue
                val t = when (v) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is String -> "s"; else -> continue }
                p.put(k, org.json.JSONObject().put("t", t).put("v", v))
            }
            val o = org.json.JSONObject()
                .put("app", "FotoDoSlozky").put("format", 1)
                .put("servers", servers)
                .put("active", ServerSettings.activeId(this) ?: "")
                .put("prefs", p)
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(o.toString(2).toByteArray()) }
                ?: throw IllegalStateException("soubor nejde zapsat")
        }.onSuccess {
            Toast.makeText(this, "Nastavení uloženo (bez hesel).", Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(this, "Uložení selhalo: ${it.message ?: it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmImportSettings(uri: Uri) {
        AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Načíst nastavení?"))
            .setMessage("Servery ze souboru se přidají (stejné se aktualizují, uložená hesla zůstanou). " +
                "Ostatní nastavení aplikace se přepíše podle souboru.")
            .setPositiveButton("Načíst") { _, _ -> doImportSettings(uri) }
            .setNegativeButton("Zrušit", null)
            .show()
            .pauseCamera()
    }

    private fun doImportSettings(uri: Uri) {
        runCatching {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalStateException("soubor nejde přečíst")
            val o = org.json.JSONObject(text)
            if (o.optString("app") != "FotoDoSlozky") throw IllegalStateException("to není soubor s nastavením Foto do složky")
            val servers = o.optJSONArray("servers") ?: org.json.JSONArray()
            var missingPwd = 0
            for (i in 0 until servers.length()) {
                val cfg = ServerCfg.fromJson(servers.getJSONObject(i))
                val old = ServerSettings.byId(this, cfg.id)
                val pwd = old?.password ?: ""
                if (pwd.isEmpty() && cfg.user.isNotEmpty()) missingPwd++
                ServerSettings.save(this, cfg.copy(password = pwd))
            }
            o.optString("active").takeIf { it.isNotEmpty() && ServerSettings.byId(this, it) != null }
                ?.let { ServerSettings.setActive(this, it) }
            val p = o.optJSONObject("prefs")
            if (p != null) {
                val e = prefs.edit()
                for (k in p.keys()) {
                    if (!transferable(k)) continue
                    val j = p.getJSONObject(k)
                    when (j.optString("t")) {
                        "b" -> e.putBoolean(k, j.getBoolean("v"))
                        "i" -> e.putInt(k, j.getInt("v"))
                        "l" -> e.putLong(k, j.getLong("v"))
                        "f" -> e.putFloat(k, j.getDouble("v").toFloat())
                        "s" -> e.putString(k, j.getString("v"))
                    }
                }
                e.apply()
            }
            missingPwd
        }.onSuccess { missing ->
            SyncStore.scheduleAuto(this, prefs.getBoolean(KEY_AUTO_UPLOAD, false))
            if (prefs.getBoolean(KEY_GPS, false) && !gpsAllowed()) prefs.edit().putBoolean(KEY_GPS, false).apply()
            subDirCache.clear()
            updateFolderLabel()
            refreshPending()
            startCamera()
            Toast.makeText(this,
                "Nastavení načteno." + (if (missing > 0) " Doplň hesla k serverům (Nastavení → Servery)." else ""),
                Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(this, "Načtení selhalo: ${it.message ?: it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    /** Systémová nabídka Sdílet (fotky a videa); příjemce dostane přístup jen k těmto souborům. */
    private fun shareMedia(list: List<Pair<Uri, Boolean>>) {
        if (list.isEmpty()) return
        val uris = ArrayList(list.map { it.first })
        val mime = when {
            list.all { MediaLoader.isPdf(it.first) } -> "application/pdf"
            list.any { MediaLoader.isPdf(it.first) } -> "*/*"
            list.all { !it.second } -> "image/*"
            list.all { it.second } -> "video/*"
            else -> "*/*"
        }
        val send = if (uris.size == 1)
            Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, "Sdílet").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { Toast.makeText(this, "Sdílení nejde spustit: ${it.message}", Toast.LENGTH_SHORT).show() }
    }

    private var moveDlg: AlertDialog? = null
    private var moveText: TextView? = null

    /** Okno s průběhem při přesunu většího počtu souborů. */
    private fun showMoveProgress(done: Int, total: Int) {
        if (moveDlg == null) {
            val t = TextView(this).apply { textSize = 16f; setPadding(dp(24), dp(16), dp(24), dp(8)) }
            moveText = t
            moveDlg = AlertDialog.Builder(this).setTitle("Přesouvám").setView(t).setCancelable(false).show()
        }
        moveText?.text = "Přesouvám ${done.coerceAtMost(total)} / $total…"
    }

    private fun hideMoveProgress() {
        runCatching { moveDlg?.dismiss() }
        moveDlg = null; moveText = null
    }

    /** Mezipaměť miniatur omezená velikostí (1/8 paměti aplikace), ne počtem – při stovkách fotek nedojde paměť. */
    private fun bitmapCache(): android.util.LruCache<String, Bitmap> {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceAtLeast(16 * 1024)
        return object : android.util.LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap) = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    // ---------- focení ----------

    // ---------- hlášky ----------

    private val fadeMessage = Runnable {
        lastText.animate().alpha(0f).setDuration(600).withEndAction { lastText.visibility = View.GONE }.start()
    }

    /** Hláška nad ovládáním: po 3 s zprůhlední a zmizí; [keep] = zůstane (chyby, probíhající nahrávání). */
    private fun say(text: String, keep: Boolean = false) {
        ui.removeCallbacks(fadeMessage)
        lastText.animate().cancel()
        lastText.text = Ui.inline(lastText, text)
        lastText.alpha = 1f
        lastText.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (text.isNotEmpty() && !keep) ui.postDelayed(fadeMessage, 3000)
    }

    /** Zastaví obraz (poslední snímek náhledu) a ukáže text; náhled se rozběhne v [hideBusy]. */
    private fun showBusy(text: String) {
        savingBusy = true
        busyImage.setImageBitmap(runCatching { preview.bitmap }.getOrNull())
        busyImage.visibility = View.VISIBLE
        busyText.text = text
        busyText.visibility = View.VISIBLE
    }

    private fun hideBusy() {
        if (!::busyImage.isInitialized) return
        savingBusy = false
        busyImage.visibility = View.GONE
        busyImage.setImageDrawable(null)
        busyText.visibility = View.GONE
    }

    private fun takePhoto() {
        val ic = imageCapture ?: return
        if (savingBusy) return
        val tree = treeDir()
        if (tree == null) {
            Toast.makeText(this, "Nejdřív vyber složku", Toast.LENGTH_SHORT).show()
            pickFolder.launch(null)
            return
        }
        blink()
        // při nahrávání by cvaknutí bylo slyšet ve videu
        if (!bursting && recording == null) playShutter()
        pending.incrementAndGet()
        updateCount()

        val name = fileName(Date(), prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" })
        val remoteDir = subName()
        val target: DocumentFile
        try {
            val dir = targetDir(tree)
            // bez přípony – Android doplní .jpg a při shodě názvu přidá (1), (2)…
            target = dir.createFile("image/jpeg", name) ?: throw IllegalStateException("soubor nelze vytvořit")
        } catch (e: Exception) {
            pending.decrementAndGet()
            updateCount()
            say("Neuloženo: ${e.message}. Zkus znovu vybrat složku v Nastavení.", keep = true)
            return
        }

        val fx = fxSpec()
        val quality = prefs.getInt(KEY_JPEG, 95)
        var noPerson = false
        val longSave = extActive || fx.effect != FxMath.BLUR
        if (longSave) showBusy("Ukládám…")
        // fotka nejdřív do paměti, vloží se do ní náhled (EXIF) a do složky se zapíše jednou
        val buf = java.io.ByteArrayOutputStream(6 * 1024 * 1024)
        val opts = ImageCapture.OutputFileOptions.Builder(buf)
            .setMetadata(ImageCapture.Metadata().apply { location = currentGps() })
            .build()
        ic.takePicture(opts, ioExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onCaptureProcessProgressed(progress: Int) {
                if (longSave) runOnUiThread { if (savingBusy) busyText.text = "Ukládám… $progress %" }
            }

            override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                val written = runCatching {
                    var jpg = buf.toByteArray()
                    if (fx.active) jpg = PhotoFx.process(jpg, fx, quality).let { noPerson = !it.person; it.jpeg }
                    val data = JpegThumb.add(jpg)
                    (contentResolver.openOutputStream(target.uri) ?: throw IllegalStateException("soubor nelze otevřít"))
                        .use { it.write(data) }
                }
                if (written.isFailure) {
                    runCatching { target.delete() }
                    runOnUiThread {
                        if (longSave) hideBusy()
                        pending.decrementAndGet()
                        updateCount()
                        say("Neuloženo: ${written.exceptionOrNull()?.message}. Zkus znovu vybrat složku v Nastavení.", keep = true)
                    }
                    return
                }
                runOnUiThread {
                    if (longSave) hideBusy()
                    pending.decrementAndGet()
                    shots++
                    updateCount()
                    if (!bursting) say((if (noPerson) "Uloženo bez efektu (osoba nenalezena): " else "Uloženo: ") + (target.name ?: "$name.jpg"))
                    queueUpload(target, "$name.jpg", remoteDir)
                    if (prefs.getBoolean(KEY_VIBRATE, true) && !bursting) vibrate()
                }
            }

            override fun onError(e: ImageCaptureException) {
                runCatching { target.delete() }
                runOnUiThread {
                    if (longSave) hideBusy()
                    pending.decrementAndGet()
                    updateCount()
                    say("Chyba při focení: ${e.message}", keep = true)
                }
            }
        })
    }

    /** Portrét bez podpory telefonu: vyfotit do paměti, rozmazat pozadí (ML Kit) a uložit. */
    private fun takePortraitSoftware() {
        val ic = imageCapture ?: return
        if (savingBusy) return
        val tree = treeDir()
        if (tree == null) {
            Toast.makeText(this, "Nejdřív vyber složku", Toast.LENGTH_SHORT).show()
            pickFolder.launch(null)
            return
        }
        val name = fileName(Date(), prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" })
        val remoteDir = subName()
        val target: DocumentFile
        try {
            target = targetDir(tree).createFile("image/jpeg", name) ?: throw IllegalStateException("soubor nelze vytvořit")
        } catch (e: Exception) {
            say("Neuloženo: ${e.message}. Zkus znovu vybrat složku v Nastavení.", keep = true)
            return
        }
        blink()
        playShutter()
        pending.incrementAndGet()
        updateCount()
        say("Portrét: zpracovávám…", keep = true)
        showBusy("Ukládám…")
        val strength = prefs.getInt(KEY_BLUR, 3)
        val fx = fxSpec()
        val quality = prefs.getInt(KEY_JPEG, 95)

        ic.takePicture(ioExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                var msg = ""
                var ok = false
                try {
                    val rot = image.imageInfo.rotationDegrees
                    var bmp = image.toBitmap()
                    image.close()
                    if (rot != 0) {
                        val m = Matrix().apply { postRotate(rot.toFloat()) }
                        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                        if (r !== bmp) bmp.recycle()
                        bmp = r
                    }
                    val blurred = if (fx.effect == FxMath.BLUR) PortraitBlur.apply(bmp, strength) else null
                    var found = blurred != null
                    var result = blurred ?: bmp
                    if (fx.active) {
                        if (result !== bmp) bmp.recycle()
                        val (b, p) = PhotoFx.render(result, fx)
                        result = b
                        if (fx.effect != FxMath.BLUR) found = p
                    }
                    val jpg = java.io.ByteArrayOutputStream().also { result.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                    val data = JpegThumb.add(jpg.toByteArray())
                    contentResolver.openOutputStream(target.uri)?.use { it.write(data) }
                        ?: throw IllegalStateException("soubor nelze otevřít")
                    result.recycle()
                    bmp.recycle()
                    ok = true
                    msg = if (!found) "Uloženo bez ${if (fx.effect == FxMath.BLUR) "rozmazání" else "efektu"} (osoba nenalezena): ${target.name ?: "$name.jpg"}"
                    else "Uloženo: ${target.name ?: "$name.jpg"}"
                } catch (e: Throwable) {
                    runCatching { image.close() }
                    runCatching { target.delete() }
                    msg = "Chyba portrétu: ${e.message ?: e.javaClass.simpleName}"
                }
                runOnUiThread {
                    hideBusy()
                    pending.decrementAndGet()
                    if (ok) {
                        shots++
                        queueUpload(target, "$name.jpg", remoteDir)
                        if (prefs.getBoolean(KEY_VIBRATE, true)) vibrate()
                    }
                    updateCount()
                    say(msg, keep = !ok)
                }
            }

            override fun onError(e: ImageCaptureException) {
                runCatching { target.delete() }
                runOnUiThread {
                    hideBusy()
                    pending.decrementAndGet()
                    updateCount()
                    say("Chyba při focení: ${e.message}", keep = true)
                }
            }
        })
    }

    // ---------- barvy a efekty portrétu ----------

    private fun fxMatrix(): FloatArray? = FxMath.matrix(
        prefs.getInt(KEY_FILTER, 0), prefs.getInt(KEY_FX_TEMP, 0), prefs.getInt(KEY_FX_CON, 0), prefs.getInt(KEY_FX_SAT, 0)
    )

    private fun portraitEffect() = if (mode == Mode.PORTRAIT) prefs.getInt(KEY_EFFECT, 0).coerceIn(0, FxMath.EFFECTS.size - 1) else FxMath.BLUR

    /** Co s právě focenou fotkou udělat (při nahrávání videa nic). */
    private fun fxSpec(): FxSpec = if (mode == Mode.VIDEO) FxSpec(FxMath.BLUR, null, false)
    else FxSpec(portraitEffect(), fxMatrix(), prefs.getBoolean(KEY_FRONT, false) && prefs.getBoolean(KEY_SELFIE, false))

    private fun previewMatrix(): FloatArray? =
        if (mode == Mode.VIDEO || mode == Mode.PANO || quickVideo) null else FxMath.previewMatrix(portraitEffect(), fxMatrix())

    private fun applyPreviewFx() {
        val v = PreviewGrab.surface(preview) as? android.view.TextureView ?: return
        val m = previewMatrix()
        v.setLayerPaint(if (m == null) null else android.graphics.Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(m)
        })
    }

    private fun fxChanged() {
        updateTopBar()
        if (previewMatrix() != null && preview.implementationMode == PreviewView.ImplementationMode.PERFORMANCE) {
            preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            startCamera()
        } else applyPreviewFx()
    }

    /** Síla rozmazání od výrobce telefonu: 0–7 → 0–100 %. */
    private fun applyStrength() {
        if (!bokehActive || !strengthOk) return
        val cam = camera ?: return
        runCatching {
            extensions?.getCameraExtensionsControl(cam.cameraControl)?.setExtensionStrength(prefs.getInt(KEY_BLUR, 3).coerceIn(0, 7) * 100 / 7)
        }
    }

    private val effectDots = ArrayList<EffectDot>()
    private var effectName: TextView? = null
    private var intensity: StepRuler? = null
    private val filterChips = ArrayList<TextView>()

    private fun buildFxPanels() {
        // PORTRÉT: název, kolečka, intenzita
        effectName = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(ACCENT); textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setShadowLayer(6f, 0f, 0f, 0xAA000000.toInt())
        }
        portraitPanel.addView(effectName, LinearLayout.LayoutParams(-1, -2))
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        for (e in FxMath.EFFECTS.indices) {
            val dot = EffectDot(this, e)
            dot.setOnClickListener {
                prefs.edit().putInt(KEY_EFFECT, e).apply()
                updateFxPanels()
                fxChanged()
            }
            effectDots += dot
            row.addView(dot, LinearLayout.LayoutParams(dp(54), dp(50)))
        }
        portraitPanel.addView(row, LinearLayout.LayoutParams(-1, -2))
        intensity = StepRuler(this, "Intenzita", 0, 7).apply {
            setBackgroundResource(R.drawable.dark_pill)
            value = prefs.getInt(KEY_BLUR, 3)
            onValue = { v -> prefs.edit().putInt(KEY_BLUR, v).apply(); applyStrength() }
        }
        portraitPanel.addView(intensity, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(6) })

        // filtry a barvy
        val chips = LinearLayout(this).apply { setPadding(dp(10), 0, dp(10), 0) }
        FxMath.FILTERS.forEachIndexed { i, n ->
            val chip = TextView(this).apply {
                text = n
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener {
                    prefs.edit().putInt(KEY_FILTER, i).apply()
                    updateFxPanels()
                    fxChanged()
                }
            }
            filterChips += chip
            chips.addView(chip, LinearLayout.LayoutParams(-2, dp(36)))
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(View(this).apply {
            setBackgroundResource(R.drawable.close_circle)
            contentDescription = "Zavřít filtry"
            isClickable = true
            setOnClickListener { setFilterPanel(false) }
        }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(8) })
        filterPanel.addView(head, LinearLayout.LayoutParams(-1, -2))
        for ((label, key) in listOf("Teplota" to KEY_FX_TEMP, "Kontrast" to KEY_FX_CON, "Sytost" to KEY_FX_SAT)) {
            filterPanel.addView(StepRuler(this, label, -5, 5).apply {
                value = prefs.getInt(key, 0)
                onValue = { v -> prefs.edit().putInt(key, v).apply(); fxChanged() }
            }, LinearLayout.LayoutParams(-1, dp(44)))
        }
        updateFxPanels()
    }

    private fun setFilterPanel(open: Boolean) {
        if (!::filterPanel.isInitialized) return
        filterPanel.visibility = if (open) View.VISIBLE else View.GONE
        updateFxPanels()
    }

    private fun updateFxPanels() {
        val e = portraitEffect()
        // při otevřených filtrech by panely zabraly půl obrazu
        portraitPanel.visibility = if (mode == Mode.PORTRAIT && filterPanel.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        effectName?.text = FxMath.EFFECTS[e].uppercase()
        effectDots.forEach { it.isSelected = it.effect == e }
        // intenzita jen tam, kde opravdu něco mění
        intensity?.visibility = if (if (bokehActive) strengthOk else e == FxMath.BLUR && !bokehAvailable) View.VISIBLE else View.GONE
        val f = prefs.getInt(KEY_FILTER, 0)
        filterChips.forEachIndexed { i, c ->
            c.setTextColor(if (i == f) ACCENT else Color.WHITE)
            c.setTypeface(null, if (i == f) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    // ---------- co si pamatovat po zavření ----------

    private fun forgetOnStart() {
        val e = prefs.edit()
        if (!prefs.getBoolean(KEY_KEEP_MODE, true)) e.putString(KEY_MODE, Mode.PHOTO.name)
        if (!prefs.getBoolean(KEY_KEEP_CAM, true)) e.putBoolean(KEY_FRONT, false)
        if (!prefs.getBoolean(KEY_KEEP_FLASH, true)) e.putInt(KEY_FLASH, ImageCapture.FLASH_MODE_OFF).putInt(KEY_TIMER, 0)
        if (!prefs.getBoolean(KEY_KEEP_FX, true)) e.putInt(KEY_FILTER, 0).putInt(KEY_FX_TEMP, 0).putInt(KEY_FX_CON, 0).putInt(KEY_FX_SAT, 0)
        e.apply()
    }

    // ---------- ukládání hotového souboru ----------

    /** Zapíše soubor do aktuální složky a zařadí ho k odeslání; vrací název. Volat mimo hlavní vlákno. */
    private fun saveFile(mime: String, name: String, write: (java.io.OutputStream) -> Unit): String {
        val tree = treeDir() ?: throw IllegalStateException("není vybraná složka")
        val remoteDir = subName()
        val target = targetDir(tree).createFile(mime, name) ?: throw IllegalStateException("soubor nelze vytvořit")
        try {
            (contentResolver.openOutputStream(target.uri) ?: throw IllegalStateException("soubor nelze otevřít")).use(write)
        } catch (e: Throwable) {
            runCatching { target.delete() }
            throw e
        }
        val shown = target.name ?: name
        runOnUiThread {
            shots++
            updateCount()
            queueUpload(target, shown, remoteDir)
        }
        return shown
    }

    /** Datum a poloha do fotky, která nevznikla přímo z kamery. */
    private fun stampExif(jpeg: ByteArray, gps: android.location.Location?): ByteArray = runCatching {
        val f = java.io.File.createTempFile("stamp", ".jpg", cacheDir)
        try {
            f.writeBytes(jpeg)
            val x = android.media.ExifInterface(f.path)
            val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            x.setAttribute(android.media.ExifInterface.TAG_DATETIME, now)
            x.setAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL, now)
            x.setAttribute(android.media.ExifInterface.TAG_MODEL, Build.MODEL)
            if (gps != null) {
                fun dms(v: Double): String {
                    val a = abs(v)
                    val d = a.toInt()
                    val m = ((a - d) * 60).toInt()
                    return "$d/1,$m/1,${(((a - d) * 60 - m) * 60 * 1000).toInt()}/1000"
                }
                x.setAttribute(android.media.ExifInterface.TAG_GPS_LATITUDE, dms(gps.latitude))
                x.setAttribute(android.media.ExifInterface.TAG_GPS_LATITUDE_REF, if (gps.latitude >= 0) "N" else "S")
                x.setAttribute(android.media.ExifInterface.TAG_GPS_LONGITUDE, dms(gps.longitude))
                x.setAttribute(android.media.ExifInterface.TAG_GPS_LONGITUDE_REF, if (gps.longitude >= 0) "E" else "W")
            }
            x.saveAttributes()
            f.readBytes()
        } finally {
            f.delete()
        }
    }.getOrDefault(jpeg)

    // ---------- focení při nahrávání ----------

    private fun takeSnapshot() {
        if (recording == null) return
        if (imageCapture != null) { takePhoto(); return }
        // telefon fotku vedle videa neumí → snímek z náhledu
        val full = runCatching { preview.bitmap }.getOrNull() ?: return
        val r = previewRect()
        val rot = rotation
        blink()
        val gps = currentGps()
        ioExecutor.execute {
            val res = runCatching {
                val l = r.left.toInt().coerceAtLeast(0); val t = r.top.toInt().coerceAtLeast(0)
                val m = Matrix().apply { postRotate(when (rot) { Surface.ROTATION_90 -> -90f; Surface.ROTATION_270 -> 90f; else -> 0f }) }
                val b = Bitmap.createBitmap(full, l, t, minOf(r.width().toInt(), full.width - l), minOf(r.height().toInt(), full.height - t), m, true)
                val o = java.io.ByteArrayOutputStream()
                b.compress(Bitmap.CompressFormat.JPEG, 95, o)
                val data = JpegThumb.add(stampExif(o.toByteArray(), gps))
                saveFile("image/jpeg", fileName(Date(), prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" })) { it.write(data) }
            }
            runOnUiThread { say(res.fold({ "Uloženo: $it" }, { "Neuloženo: ${it.message}" }), keep = res.isFailure) }
        }
    }

    // ---------- ztmavení displeje při nahrávání ----------

    private var dimmed = false
    private val dimRun = Runnable {
        if (recording != null) {
            dimmed = true
            window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        }
    }

    private fun scheduleDim() {
        ui.removeCallbacks(dimRun)
        val min = prefs.getInt(KEY_DIM, 0)
        if (min > 0 && recording != null) ui.postDelayed(dimRun, min * 60_000L)
    }

    private fun undim() {
        ui.removeCallbacks(dimRun)
        if (!dimmed) return
        dimmed = false
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    private var swallowTouch = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowTouch = dimmed
            if (recording != null) { undim(); scheduleDim() }
        }
        // první ťuknutí jen rozsvítí, aby omylem nezastavilo nahrávání
        if (swallowTouch) return true
        return super.dispatchTouchEvent(ev)
    }

    // ---------- QR kódy ----------

    private val grabThread by lazy { android.os.HandlerThread("nahled").apply { start() } }
    private val grabHandler by lazy { Handler(grabThread.looper) }
    private val qrReader by lazy {
        com.google.mlkit.vision.barcode.BarcodeScanning.getClient(
            com.google.mlkit.vision.barcode.BarcodeScannerOptions.Builder()
                .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                .build()
        )
    }
    private var qrBusy = false
    private var qrText: String? = null
    private var qrBmp: Bitmap? = null
    private var docHits = 0
    private var docQuad: FloatArray? = null
    private var qrQuad: FloatArray? = null
    private val docHide = Runnable { scanPill.visibility = View.GONE; docQuad = null; docHits = 0; showMarks() }
    private val qrHide = Runnable { qrPill.visibility = View.GONE; qrText = null }
    private val qrMarkHide = Runnable { qrQuad = null; showMarks() }

    private fun hideScene() {
        for (r in listOf(docHide, qrHide, qrMarkHide)) { ui.removeCallbacks(r); r.run() }
    }

    private fun showMarks() = faceOverlay.marks(listOfNotNull(docQuad, qrQuad))

    /** Smí se teď něco nabízet? Při nahrávání, odpočtu a panoramatu by to rušilo. */
    private fun sceneAllowed() = !quickVideo && recording == null && countdown == null && series == null && pano == null &&
        !savingBusy && !bursting && openDialogs == 0 && morePanel == null && camera != null && !isFinishing

    /** Zhruba 1,5× za sekundu se podívat, jestli v záběru není dokument nebo QR kód (ve všech režimech). */
    private val qrTick = object : Runnable {
        override fun run() {
            ui.postDelayed(this, 700)
            val docs = prefs.getBoolean(KEY_DOCS, true)
            val codes = prefs.getBoolean(KEY_QR, true)
            if (!sceneAllowed() || (!docs && !codes)) {
                if (docQuad != null || qrText != null) hideScene()
                return
            }
            if (qrBusy) return
            val h = if (is169()) 1280 else 960
            val b = qrBmp?.takeIf { it.height == h } ?: Bitmap.createBitmap(720, h, Bitmap.Config.ARGB_8888).also { qrBmp = it }
            qrBusy = PreviewGrab.grab(preview, b, grabHandler) { ok ->
                val done = { runOnUiThread { qrBusy = false } }
                if (!ok) done()
                else runCatching {
                    if (docs) {
                        val mid = Bitmap.createScaledBitmap(b, 240, h / 3, true)
                        val small = Bitmap.createScaledBitmap(mid, 120, h / 6, true)
                        val px = IntArray(small.width * small.height)
                        small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
                        val q = DocFinder.find(px, small.width, small.height)
                        runOnUiThread { onDoc(q) }
                    }
                    if (codes) qrReader.process(com.google.mlkit.vision.common.InputImage.fromBitmap(b, 0))
                        .addOnSuccessListener { l ->
                            l.firstOrNull { !it.rawValue.isNullOrBlank() }?.let { code ->
                                val p = code.cornerPoints
                                onQr(code.rawValue!!, if (p != null && p.size == 4) FloatArray(8) { k ->
                                    if (k % 2 == 0) p[k / 2].x / 720f else p[k / 2].y / h.toFloat()
                                } else null)
                            }
                        }
                        .addOnCompleteListener { done() }
                    else done()
                }.onFailure { done() }
            }
        }
    }

    /** Podíly 0…1 → body v náhledu. */
    private fun onPreview(q: FloatArray): FloatArray {
        val r = previewRect()
        return FloatArray(8) { k -> if (k % 2 == 0) r.left + q[k] * r.width() else r.top + q[k] * r.height() }
    }

    /** Dokument se nabídne, až když je vidět dvakrát po sobě (ať tlačítko neproblikává). */
    private fun onDoc(q: FloatArray?) {
        if (q == null || !sceneAllowed()) { docHits = 0; return }
        if (++docHits < 2 && docQuad == null) return
        ui.removeCallbacks(docHide)
        ui.postDelayed(docHide, 2000)
        docQuad = onPreview(q)
        showMarks()
        scanPill.visibility = View.VISIBLE
    }

    private fun qrLink(t: String): Uri? = Uri.parse(t.trim()).takeIf { it.scheme?.lowercase() in listOf("http", "https") && !it.host.isNullOrEmpty() }

    private fun onQr(text: String, quad: FloatArray?) {
        if (!sceneAllowed()) return
        ui.removeCallbacks(qrMarkHide)
        ui.postDelayed(qrMarkHide, 1600)
        qrQuad = quad?.let { onPreview(it) }
        showMarks()
        ui.removeCallbacks(qrHide)
        ui.postDelayed(qrHide, 5000)
        if (text == qrText && qrPill.visibility == View.VISIBLE) return
        qrText = text
        qrPill.text = qrLink(text)?.host ?: text.trim().replace('\n', ' ').take(60)
        qrPill.contentDescription = "QR kód: ${qrPill.text}"
        qrPill.visibility = View.VISIBLE
    }

    private fun showQr() {
        val t = qrText ?: return
        val link = qrLink(t)
        val b = AlertDialog.Builder(this).setTitle("QR kód").setMessage(t)
            .setNegativeButton("Zavřít", null)
            .setNeutralButton("Kopírovat") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("QR kód", t))
                say("Zkopírováno")
            }
        if (link != null) b.setPositiveButton("Otevřít") { _, _ ->
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, link)) }.onFailure { say("Odkaz nejde otevřít") }
        }
        b.show()
    }

    // ---------- skenování dokumentů ----------

    private fun startScan() {
        if (recording != null || countdown != null || series != null) return
        if (treeDir() == null) { pickFolder.launch(null); return }
        val o = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(false)
            .setPageLimit(20)
            .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setResultFormats(
                com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
            )
            .build()
        say("Otevírám skenování…")
        com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(o).getStartScanIntent(this)
            .addOnSuccessListener { sender -> scanDoc.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build()) }
            .addOnFailureListener { e -> say("Skenování nejde spustit: ${e.message}", keep = true) }
    }

    private fun onScanned(data: Intent?) {
        val res = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(data) ?: return
        val pages = res.pages?.map { it.imageUri } ?: emptyList()
        val pdf = res.pdf?.uri
        if (pages.isEmpty() && pdf == null) return
        AlertDialog.Builder(this)
            .setTitle("Uložit sken (${pages.size} str.)")
            .setItems(arrayOf("PDF", "Fotky", "PDF i fotky")) { _, w -> saveScan(if (w != 1) pdf else null, if (w != 0) pages else emptyList()) }
            .setNegativeButton("Zahodit", null)
            .setCancelable(false)
            .show()
    }

    private fun saveScan(pdf: Uri?, pages: List<Uri>) {
        val name = fileName(Date(), "sken")
        say("Ukládám sken…", keep = true)
        ioExecutor.execute {
            val r = runCatching {
                fun copy(from: Uri, out: java.io.OutputStream) =
                    (contentResolver.openInputStream(from) ?: throw IllegalStateException("sken nejde načíst")).use { it.copyTo(out) }
                if (pdf != null) saveFile("application/pdf", name) { copy(pdf, it) }
                pages.forEachIndexed { i, p -> saveFile("image/jpeg", if (pages.size > 1) "${name}_${i + 1}" else name) { copy(p, it) } }
            }
            runOnUiThread { say(if (r.isSuccess) "Sken uložen: $name" else "Sken neuložen: ${r.exceptionOrNull()?.message}", keep = r.isFailure) }
        }
    }

    // ---------- panorama ----------

    private class PanoRun(val bmp: Bitmap, val turn: Int, val w: Int, val h: Int) {
        val stitch = PanoStitcher(w, h, minOf(9000, 11_500_000 / h))
        val px = IntArray(bmp.width * bmp.height)
        val frame = if (turn == 0) px else IntArray(px.size)
        var misses = 0
        @Volatile var stop = false
    }
    private var pano: PanoRun? = null

    @androidx.annotation.OptIn(markerClass = [androidx.camera.camera2.interop.ExperimentalCamera2Interop::class])
    private fun startPano() {
        if (pano != null || savingBusy) return
        if (treeDir() == null) {
            Toast.makeText(this, "Nejdřív vyber složku", Toast.LENGTH_SHORT).show()
            pickFolder.launch(null)
            return
        }
        if (PreviewGrab.surface(preview) == null) { say("Kamera se ještě spouští…"); return }
        stopTracking()
        // obraz se skládá ve směru scény i při telefonu na šířku
        val turn = when (rotation) { Surface.ROTATION_90 -> -1; Surface.ROTATION_270 -> 1; else -> 0 }
        val b = Bitmap.createBitmap(1080, 1440, Bitmap.Config.ARGB_8888)
        val r = if (turn == 0) PanoRun(b, 0, 1080, 1440) else PanoRun(b, turn, 1440, 1080)
        pano = r
        // stejný jas a barvy po celé šířce
        camera?.let { c ->
            runCatching {
                Camera2CameraControl.from(c.cameraControl).addCaptureRequestOptions(
                    androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
                        .build()
                )
            }
        }
        panoView.turn = -90f * turn
        panoView.update(0f, 0, 0f, false)
        panoView.visibility = View.VISIBLE
        say("Otáčej pomalu doleva nebo doprava, ťuknutím na spoušť skončíš", keep = true)
        updateModeUi()
        panoGrab(r)
    }

    /** Další snímek náhledu (hlavní vlákno). */
    private fun panoGrab(r: PanoRun) {
        if (pano !== r) return
        if (r.stop || !PreviewGrab.grab(preview, r.bmp, grabHandler) { ok -> panoStep(r, ok) }) grabHandler.post { panoSave(r) }
    }

    private fun panoStep(r: PanoRun, ok: Boolean) {
        if (r.stop) { panoSave(r); return }
        val st = if (!ok) PanoStitcher.State.LOST else {
            val sw = r.bmp.width; val sh = r.bmp.height
            r.bmp.getPixels(r.px, 0, sw, 0, 0, sw, sh)
            if (r.turn != 0) {
                var i = 0
                for (y in 0 until r.h) for (x in 0 until r.w) {
                    r.frame[i++] = if (r.turn < 0) r.px[x * sw + sw - 1 - y] else r.px[(sh - 1 - x) * sw + y]
                }
            }
            r.stitch.add(r.frame)
        }
        r.misses = if (st == PanoStitcher.State.LOST) r.misses + 1 else 0
        if (st == PanoStitcher.State.FULL || r.misses > 30) { panoSave(r); return }
        val p = r.stitch.progress; val d = r.stitch.dir; val y = r.stitch.drift
        runOnUiThread {
            if (pano !== r) return@runOnUiThread
            val warn = r.misses > 2
            panoView.update(p, d, y, warn || abs(y) > 0.12f)
            say(when {
                warn -> "Moc rychle – vrať se kousek zpět"
                y > 0.12f -> "Telefon trochu výš"
                y < -0.12f -> "Telefon trochu níž"
                d > 0 -> "Pokračuj pomalu doprava"
                d < 0 -> "Pokračuj pomalu doleva"
                else -> "Otáčej pomalu doleva nebo doprava"
            }, keep = true)
            panoGrab(r)
        }
    }

    private fun finishPano() { pano?.stop = true }

    /** Složit a uložit (vlákno náhledu). */
    private fun panoSave(r: PanoRun) {
        r.stop = true
        runOnUiThread {
            panoView.visibility = View.GONE
            say("Ukládám panorama…", keep = true)
        }
        val msg = runCatching {
            val p = r.stitch.finish() ?: return@runCatching null
            val b = Bitmap.createBitmap(p.px, p.w, p.h, Bitmap.Config.ARGB_8888)
            val o = java.io.ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, prefs.getInt(KEY_JPEG, 95), o)
            b.recycle()
            val data = JpegThumb.add(stampExif(o.toByteArray(), currentGps()))
            saveFile("image/jpeg", fileName(Date(), "pano")) { it.write(data) }
        }
        runOnUiThread {
            if (pano === r) pano = null
            if (camera != null) faceFocus.restore()
            updateModeUi()
            val e = msg.exceptionOrNull()
            say(when {
                e != null -> "Panorama se nepovedlo: ${e.message ?: e.javaClass.simpleName}"
                msg.getOrNull() == null -> "Panorama neuloženo – telefon se skoro neotočil"
                else -> "Uloženo: ${msg.getOrNull()}"
            }, keep = e != null)
        }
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
            say("Neuloženo: ${e.message}. Zkus znovu vybrat složku v Nastavení.", keep = true)
            return
        }

        val wantAudio = prefs.getBoolean(KEY_AUDIO, true)
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var pendingRec = vc.output.prepareRecording(this,
            FileDescriptorOutputOptions.Builder(pfd).apply { currentGps()?.let { setLocation(it) } }.build())
        if (wantAudio && audioOk) pendingRec = pendingRec.withAudioEnabled()

        vc.targetRotation = rotation
        recording = pendingRec.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    recText.text = "● 0:00"
                    recText.visibility = View.VISIBLE
                    say(if (wantAudio && !audioOk) "Nahrávám bez zvuku – chybí povolení mikrofonu" else "Nahrávám…", keep = true)
                    setRecordingUi(true)
                }
                is VideoRecordEvent.Status -> {
                    recText.text = (if (recPaused) "⏸ " else "● ") + fmtDuration(ev.recordingStats.recordedDurationNanos)
                }
                is VideoRecordEvent.Pause -> {
                    recPaused = true
                    updatePauseUi()
                    say("Pozastaveno", keep = true)
                }
                is VideoRecordEvent.Resume -> {
                    recPaused = false
                    updatePauseUi()
                    say("Nahrávám…", keep = true)
                }
                is VideoRecordEvent.Finalize -> {
                    runCatching { pfd.close() }
                    recording = null
                    recText.visibility = View.GONE
                    setRecordingUi(false)
                    // rychlé video podržením spouště – zpět na focení
                    if (quickVideo) {
                        quickVideo = false
                        startCamera()
                    }
                    val err = ev.error
                    if (err == VideoRecordEvent.Finalize.ERROR_NONE ||
                        err == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ||
                        err == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED ||
                        err == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                        err == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE
                    ) {
                        videos++
                        updateCount()
                        say("Uloženo: ${target.name ?: "$name.mp4"}")
                        queueUpload(target, "$name.mp4", remoteDir)
                        if (prefs.getBoolean(KEY_VIBRATE, true)) vibrate()
                    } else {
                        if (err == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) runCatching { target.delete() }
                        say("Chyba videa: ${ev.cause?.message ?: "kód $err"}", keep = true)
                    }
                }
                else -> {}
            }
        }
    }

    private fun setRecordingUi(rec: Boolean) {
        val en = !rec
        val a = if (rec) 0.35f else 1f
        for (v in listOf<View>(modeRow, flipBtn, ratioBtn, resBtn, palmBtn, settingsBtn, photosBtn, timerBtn,
            findViewById(R.id.settings_box), findViewById(R.id.photos_box))) {
            v.isEnabled = en
            v.alpha = a
        }
        // při nahrávání: místo přepnutí kamery pauza (stop je spoušť), obě bílé
        recPaused = false
        flipBtn.visibility = if (rec) View.INVISIBLE else View.VISIBLE
        pauseBtn.visibility = if (rec) View.VISIBLE else View.GONE
        // vlevo místo galerie focení při nahrávání
        thumbInner.visibility = if (rec) View.GONE else View.VISIBLE
        snapBtn.visibility = if (rec && !quickVideo) View.VISIBLE else View.GONE
        if (rec) scheduleDim() else undim()
        updatePauseUi()
        for (i in 0 until modeRow.childCount) modeRow.getChildAt(i).isEnabled = en
        updateModeUi()
        if (!rec) updateTopBar()
    }

    /** Pauza / pokračování nahrávání (čas se zastaví, ukazatel bliká). */
    private fun togglePause() {
        val r = recording ?: return
        if (recPaused) r.resume() else r.pause()
    }

    private val recBlink = object : Runnable {
        override fun run() {
            if (!recPaused || recording == null) { recText.alpha = 1f; return }
            recText.alpha = if (recText.alpha > 0.5f) 0.25f else 1f
            ui.postDelayed(this, 500)
        }
    }

    private fun updatePauseUi() {
        pauseBtn.background = Ui.circleIcon(this, if (recPaused) R.drawable.ic_rec_dot else R.drawable.ic_pause, false, 54)
        pauseBtn.contentDescription = if (recPaused) "Pokračovat v nahrávání" else "Pozastavit nahrávání"
        ui.removeCallbacks(recBlink)
        recText.alpha = 1f
        if (recPaused) ui.post(recBlink)
    }

    /** Je teď telefon na Wi-Fi (nebo kabelu)? */
    private fun onWifiNow(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** Náhled fotek a videí se otáčí podle telefonu (i pro Smart View na TV); kamera zůstává na výšku. */
    private fun viewerRotation(on: Boolean) {
        requestedOrientation = if (on) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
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

    private fun fileName(d: Date, prefix: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(d)
        // volitelně podsložka (zakázka) na začátku názvu – původ pozná i po přesunutí souboru
        val sub = prefs.getString(KEY_SUB, "")!!.trim().safe().replace(Regex("\\s+"), "_")
        return if (prefs.getBoolean(KEY_SUB_IN_NAME, false) && sub.isNotEmpty())
            "${sub}_${prefix.safe()}_$stamp" else "${prefix.safe()}_$stamp"
    }

    private fun subName(): String {
        val custom = prefs.getString(KEY_SUB, "")!!.split('/').map { it.trim().safe() }.filter { it.isNotEmpty() }.joinToString("/")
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
        val custom = prefs.getString(KEY_SUB, "")!!.trim()
        folderText.text = when {
            tree == null -> "Složka není vybraná"
            custom.isNotEmpty() -> custom
            sub.isEmpty() -> tree.name ?: "Vybraná složka"
            else -> "${tree.name} / $sub"
        }
        serverReady = ServerSettings.active(this)?.isValid == true
        updateUploadBtn()
        refreshFolderCount()
    }

    private fun recentSubs(): List<String> =
        (prefs.getString(KEY_RECENT_SUBS, "") ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Nastaví podsložku (zakázku) a zapíše ji mezi naposledy použité (max. 10). */
    private fun setSub(sub: String) {
        val v = sub.trim()
        val recent = (listOf(v) + recentSubs()).filter { it.isNotEmpty() }.distinct().take(10)
        prefs.edit()
            .putString(KEY_SUB, v)
            .putString(KEY_RECENT_SUBS, recent.joinToString("\n"))
            .apply()
        subDirCache.clear()
        updateFolderLabel()
        say(if (v.isEmpty()) "Ukládám přímo do složky ${treeDir()?.name ?: ""}" else "Ukládám do podsložky: $v")
    }

    /** Rychlý výběr podsložky z hlavní obrazovky (naposledy použité + existující ve složce + nová). */
    private fun showSubfolderPicker() {
        if (recording != null) return
        val current = prefs.getString(KEY_SUB, "")!!.trim()
        ioExecutor.execute {
            // existující podsložky ve složce (bez složek podle data); null = složku nejde přečíst
            val existing: List<String>? = runCatching {
                treeDir()?.listFiles()?.filter { it.isDirectory && !(it.name ?: "").startsWith(".") }
                    ?.mapNotNull { it.name }
                    ?.filter { !Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) }
            }.getOrNull()
            runOnUiThread {
                var recent = recentSubs()
                if (existing != null) {
                    // smazané podsložky vyřadit z naposledy použitých (vybraná zůstává – při focení se vytvoří znovu)
                    val kept = recent.filter { it in existing || it == current }
                    if (kept.size != recent.size) {
                        prefs.edit().putString(KEY_RECENT_SUBS, kept.joinToString("\n")).apply()
                        recent = kept
                    }
                }
                val names = (recent + (existing ?: emptyList()).sortedBy { it.lowercase() }).distinct()
                val labels = mutableListOf("➕ Nová podsložka…", (if (current.isEmpty()) "● " else "○ ") + "Bez podsložky (přímo do ${treeDir()?.name ?: "složky"})")
                names.forEach {
                    val gone = existing != null && it == current && '/' !in it && it !in existing
                    labels += (if (it == current) "● " else "○ ") + it + (if (gone) " (smazaná – při focení se vytvoří znovu)" else "")
                }
                AlertDialog.Builder(this)
                    .setCustomTitle(xTitle("Kam ukládat"))
                    .setItems(labels.toTypedArray()) { _, i ->
                        when (i) {
                            0 -> {
                                val input = EditText(this).apply {
                                    hint = "např. Zakázka 1234"
                                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                                    setSingleLine(true)
                                }
                                AlertDialog.Builder(this)
                                    .setTitle("Nová podsložka")
                                    .setView(LinearLayout(this).apply {
                                        setPadding(dp(20), dp(8), dp(20), 0)
                                        addView(input, LinearLayout.LayoutParams(-1, -2))
                                    })
                                    .setPositiveButton("Použít") { _, _ ->
                                        val v = input.text.toString().trim()
                                        if (v.isNotEmpty()) setSub(v)
                                    }
                                    .setNegativeButton("Zrušit", null)
                                    .show()
                                    .pauseCamera()
                            }
                            1 -> setSub("")
                            else -> setSub(names[i - 2])
                        }
                    }
                    .show()
                    .pauseCamera()
            }
        }
    }

    /** Prohlížení složek a fotek přímo na serveru (jen čte). */
    private fun showServerBrowser(orig: ServerCfg, onShoot: (() -> Unit)? = null) {
        if (!canSend()) return
        // výchozí složka = cesta z nastavení; jít lze i výš (ke kořeni serveru / sdílené složky)
        val baseSegs = Transfer.parts(orig.basePath).toMutableList()
        // FTP/SFTP bez cesty = domovská složka – nad ni se jít nedá (neznáme její umístění)
        val canGoAbove = orig.proto == Proto.SMB || orig.basePath.isNotEmpty()
        fun cfgFor(segs: List<String>): ServerCfg {
            val hp = "${orig.host}:${orig.port}"
            val addr = if (orig.proto == Proto.SMB) "$hp/${orig.share}/" + segs.joinToString("/")
            else "$hp/" + (if (segs.isEmpty()) "." else segs.joinToString("/"))   // "." = kořen serveru
            return orig.copy(address = addr)
        }
        // poslední procházené místo (pro každý server zvlášť) – otevře se příště
        val kBase = "browseBase_${orig.id}"; val kPath = "browsePath_${orig.id}"; val kPhoto = "browsePhoto_${orig.id}"
        val savedBase = prefs.getString(kBase, null)
        if (savedBase != null && canGoAbove) {
            val sb = Transfer.parts(savedBase)
            // jen pokud je uložená složka nad / v rámci původní cesty (stejný server)
            if (sb.size <= baseSegs.size && baseSegs.take(sb.size) == sb) { baseSegs.clear(); baseSegs.addAll(sb) }
        }
        var cfg = if (baseSegs == Transfer.parts(orig.basePath)) orig else cfgFor(baseSegs)
        var session = RemoteSession(this, cfg)
        var path = if (savedBase != null) prefs.getString(kPath, "") ?: "" else ""   // relativně k aktuální výchozí složce
        var highlight: String? = prefs.getString(kPhoto, null)   // naposledy otevřená fotka (zvýraznit)
        var restoring = savedBase != null
        val entries = mutableListOf<RemoteEntry>()
        val thumbs = bitmapCache()
        val wanted = HashSet<String>()                    // miniatury, které jsou právě vidět
        val requested = HashSet<String>()
        val noThumb = HashSet<String>()                   // fotky bez vloženého náhledu (už nezkoušet)
        val thumbTries = HashMap<String, Int>()            // počet neúspěšných pokusů o miniaturu
        // fotky a videa ve složce v telefonu (název|velikost) – stejný soubor na serveru dostane miniaturu z telefonu
        val localIndex = java.util.concurrent.atomic.AtomicReference<Map<String, SyncStore.Item>>(emptyMap())
        // názvy souborů, které jsou právě na obrazovce (+ rezerva) – miniatury jen pro ně
        val visibleNames = java.util.concurrent.atomic.AtomicReference<Set<String>>(emptySet())
        val thumbPx = dp(140)
        var viewerOpen = false                            // při prohlížení fotky miniatury čekají
        val wifi = run {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true
        }
        // miniatury přes mobilní data jen když server není omezen na Wi-Fi
        val loadThumbs = wifi || !cfg.wifiOnly
        fun isImage(n: String) = n.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "heic")
        fun isVideo(n: String) = n.substringAfterLast('.', "").lowercase() in setOf("mp4", "mov", "3gp", "mkv")

        val crumb = TextView(this).apply {
            textSize = 14f; setTextColor(Color.WHITE)
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val up = TextView(this).apply {
            text = "← Zpět"; textSize = 14f; setTextColor(ACCENT)
            setPadding(dp(12), dp(8), dp(4), dp(8))
        }
        val status = TextView(this).apply {
            textSize = 13f; setTextColor(Ui.TEXT2)
            setPadding(dp(20), 0, dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        // nová složka – jen uvnitř složky z nastavení serveru (výš ne: tam mohou ukládat jiné telefony)
        val newDirBtn = TextView(this).apply {
            text = "+ Nová složka"; textSize = 14f; setTextColor(ACCENT)
            setPadding(dp(12), dp(4), dp(20), dp(8))
        }
        val grid = android.widget.GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(3); verticalSpacing = dp(3)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(12), 0, dp(12), 0)
        }
        lateinit var adapter: android.widget.BaseAdapter
        lateinit var load: () -> Unit
        var upStateListener: ((Boolean) -> Unit)? = null
        var shootStateListener: (() -> Unit)? = null
        /** Aktuální složka relativně ke složce z nastavení serveru; null = mimo ni (nad ní). */
        fun relToServerBase(): String? {
            val full = baseSegs + path.split('/').filter { it.isNotEmpty() }
            val def = Transfer.parts(orig.basePath)
            return if (full.size >= def.size && full.take(def.size) == def) full.drop(def.size).joinToString("/") else null
        }

        fun requestThumb(e: RemoteEntry) {
            val key = path + "/" + e.name
            if (thumbs.get(key) != null) return
            // stejný soubor je i v telefonu → miniatura z něj, bez stahování
            localIndex.get()["${e.name}|${e.size}"]?.let { li ->
                if (!requested.add(key)) return
                thumbExecutor.execute {
                    val b = runCatching { MediaLoader.loadThumb(this, li.uri, li.isVideo, thumbPx) }.getOrNull()
                    runOnUiThread {
                        if (b != null) { thumbs.put(key, b); noThumb -= key } else requested.remove(key)
                        adapter.notifyDataSetChanged()
                    }
                }
                return
            }
            if (!loadThumbs || !isImage(e.name) || key in noThumb || !requested.add(key)) return
            val dir = path
            session.submit({ up2 ->
                if (e.name !in visibleNames.get() || viewerOpen) { runOnUiThread { requested.remove(key) }; return@submit }
                // už stažená fotka → miniatura z ní; jinak jen začátek souboru s vloženým náhledem (~72 kB)
                val cached = RemoteCache.cachedFile(this, cfg, dir, e)
                val b = if (cached != null) MediaLoader.loadThumb(this, Uri.fromFile(cached), false, thumbPx)
                else exifThumb(up2.head(dir, e.name, 72 * 1024))
                runOnUiThread {
                    if (b != null) thumbs.put(key, b) else noThumb += key
                    adapter.notifyDataSetChanged()
                }
            }, RemoteSession.THUMB) {
                // chyba spojení: zkusit znovu (nejvýš 3×)
                runOnUiThread {
                    requested.remove(key)
                    val n = (thumbTries[key] ?: 0) + 1
                    thumbTries[key] = n
                    if (n >= 3) noThumb += key
                    ui.postDelayed({ adapter.notifyDataSetChanged() }, 800)
                }
            }
        }

        adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(p: Int) = entries[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, cv: View?, parent: android.view.ViewGroup?): View {
                val e = entries[p]
                val frame = (cv as? SquareFrame) ?: SquareFrame(this@MainActivity).apply {
                    setBackgroundColor(0xFF333333.toInt())
                    Ui.clipRound(this, 12)
                    addView(android.widget.ImageView(this@MainActivity).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    }, android.widget.FrameLayout.LayoutParams(-1, -1))
                    addView(TextView(this@MainActivity).apply {
                        textSize = 11f; setTextColor(Color.WHITE); maxLines = 2
                        setBackgroundColor(0x99000000.toInt())
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                    }, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
                }
                val img = frame.getChildAt(0) as android.widget.ImageView
                val label = frame.getChildAt(1) as TextView
                val key = path + "/" + e.name
                val b = thumbs.get(key)
                when {
                    b != null -> { img.setImageBitmap(b); img.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP }
                    else -> {
                        img.scaleType = android.widget.ImageView.ScaleType.CENTER
                        img.setImageDrawable(Ui.icon(this@MainActivity,
                            when { e.isDir -> R.drawable.ic_folder; isVideo(e.name) -> R.drawable.ic_video; else -> R.drawable.ic_photo },
                            if (e.isDir) ACCENT else Color.WHITE, 36))
                    }
                }
                label.text = if (e.isDir) e.name else "${e.name}\n${fmtSize(e.size)}"
                frame.foreground = if (!e.isDir && e.name == highlight) Ui.round(this@MainActivity, 0, 12, ACCENT).apply {
                    setStroke(dp(3), ACCENT)
                } else null
                if (!e.isDir) { wanted += key; requestThumb(e) }
                return frame
            }
        }
        grid.adapter = adapter
        // index fotek v telefonu (načte se jednou na pozadí)
        ioExecutor.execute {
            val m = runCatching { SyncStore.scan(this, SyncStore.LOCAL).associateBy { "${it.name}|${it.size}" } }.getOrDefault(emptyMap())
            localIndex.set(m)
            runOnUiThread {
                noThumb.clear(); requested.clear()
                adapter.notifyDataSetChanged()
            }
        }
        fun updateVisible() {
            val first = (grid.firstVisiblePosition - 6).coerceAtLeast(0)
            val last = (grid.lastVisiblePosition + 9).coerceAtMost(entries.size - 1)
            visibleNames.set(if (last >= first) (first..last).map { entries[it].name }.toHashSet() else emptySet())
        }
        grid.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, state: Int) {
                updateVisible()
                if (state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE) adapter.notifyDataSetChanged()
            }
            override fun onScroll(v: android.widget.AbsListView?, first: Int, count: Int, total: Int) = updateVisible()
        })

        fun media() = entries.filter { !it.isDir && (isImage(it.name) || isVideo(it.name)) }

        fun openVideo(e: RemoteEntry) {
            status.text = "Stahuji video ${e.name}…"
            val dir = path
            session.submit({ up2 ->
                val f = RemoteCache.fetch(this, cfg, dir, e, up2)
                runOnUiThread {
                    status.text = ""
                    runCatching {
                        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Otevřít v…"))
                    }.onFailure { Toast.makeText(this, "Video nejde přehrát: ${it.message}", Toast.LENGTH_SHORT).show() }
                }
            }) { e2 -> runOnUiThread { status.text = "Chyba: ${e2.message ?: e2.javaClass.simpleName}" } }
        }

        fun openViewer(startName: String) {
            val list = media()
            var idx = list.indexOfFirst { it.name == startName }.coerceAtLeast(0)
            val dir = path
            val full = android.util.LruCache<String, Bitmap>(3)
            val loading = HashSet<String>()
            val stats = HashMap<String, String>()        // měření: rychlost stahování a zpracování
            val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val root = android.widget.FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
            val img = ZoomImageView(this)
            // video ze serveru: stáhne se do mezipaměti a přehraje přímo zde
            val video = VideoPane(this, prefs)
            val vwrap = SwipeFrame(this).apply {
                addView(video, android.widget.FrameLayout.LayoutParams(-1, -1))
                visibility = View.GONE
            }
            val strip = FilmStrip(this)
            val title = TextView(this).apply {
                setTextColor(Color.WHITE); textSize = 14f
                setBackgroundResource(R.drawable.top_shade)
                setPadding(dp(16), dp(28), dp(16), dp(24))
            }
            val close = TextView(this).apply { Ui.barButton(this, R.drawable.ic_close, "Zavřít") ; setPadding(0, dp(4), 0, 0) }
            root.addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(vwrap, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(title, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            // dole: pás miniatur, pod ním Sdílet (otevřená fotka je už stažená v telefonu) + Zavřít
            val share = TextView(this).apply { Ui.barButton(this, R.drawable.ic_share, "Sdílet"); setPadding(0, dp(4), 0, 0) }
            close.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            share.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            val bottom = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bottom_shade)
                setPadding(0, dp(24), 0, dp(56))
                addView(strip, LinearLayout.LayoutParams(-1, -2))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(share); addView(close)
                }, LinearLayout.LayoutParams(-1, -2))
            }
            root.addView(bottom, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            bottom.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (vwrap.paddingBottom != v.height) vwrap.setPadding(0, 0, 0, v.height)
            }
            val maxDim = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)

            var onProgress: ((String, Int) -> Unit)? = null
            val waiters = HashMap<String, MutableList<(Bitmap?) -> Unit>>()   // kdo čeká na fotku
            val queuedPrio = HashMap<String, Int>()
            fun fetchFull(e: RemoteEntry, prio: Int, done: (Bitmap?) -> Unit) {
                full.get(e.name)?.let { done(it); return }
                waiters.getOrPut(e.name) { mutableListOf() } += done
                val was = queuedPrio[e.name]
                // už ve frontě se stejnou nebo vyšší prioritou → jen počkat; jinak zařadit (znovu) s vyšší
                if (was != null && was <= prio) return
                queuedPrio[e.name] = prio
                fun finish(b: Bitmap?) {
                    queuedPrio.remove(e.name)
                    loading.remove(e.name)
                    if (b != null) {
                        full.put(e.name, b)
                        // otevřená fotka → rovnou i miniatura v mřížce (zmenšenina už načteného obrázku)
                        val tk = dir + "/" + e.name
                        if (thumbs.get(tk) == null) {
                            val sc = thumbPx.toFloat() / minOf(b.width, b.height).coerceAtLeast(1)
                            if (sc < 1f) thumbs.put(tk, Bitmap.createScaledBitmap(b, (b.width * sc).toInt().coerceAtLeast(1), (b.height * sc).toInt().coerceAtLeast(1), true))
                            else thumbs.put(tk, b)
                            noThumb -= tk
                            adapter.notifyDataSetChanged()
                        }
                    }
                    waiters.remove(e.name)?.forEach { it(b) }
                }
                session.submit({ up2 ->
                    if (full.get(e.name) != null) { runOnUiThread { finish(full.get(e.name)) }; return@submit }
                    val (f, ms) = RemoteCache.fetchMeasured(this, cfg, dir, e, up2) { p ->
                        runOnUiThread { onProgress?.invoke(e.name, p) }
                    }
                    val t1 = System.currentTimeMillis()
                    val b = MediaLoader.loadImage(this, Uri.fromFile(f), maxDim)
                    val dec = System.currentTimeMillis() - t1
                    val cs = java.util.Locale("cs", "CZ")
                    stats[e.name] = if (ms < 0) "z paměti · zpracování ${String.format(cs, "%.1f", dec / 1000.0)} s"
                    else "staženo ${fmtSize(f.length())} za ${String.format(cs, "%.1f", ms / 1000.0)} s " +
                        "(${String.format(cs, "%.1f", f.length() / 1e6 / (ms.coerceAtLeast(1) / 1000.0))} MB/s) · " +
                        "zpracování ${String.format(cs, "%.1f", dec / 1000.0)} s"
                    runOnUiThread { finish(b) }
                }, prio) { runOnUiThread { finish(null) } }
            }

            fun show() {
                if (list.isEmpty()) { dlg.dismiss(); return }
                idx = idx.coerceIn(0, list.size - 1)
                val e = list[idx]
                highlight = e.name
                prefs.edit().putString(kPhoto, e.name).apply()
                title.text = "${idx + 1} / ${list.size}   ${e.name}\n${fmtSize(e.size)}"
                // pás miniatur: jen už načtené miniatury, nic se kvůli němu nestahuje
                if (strip.count != list.size) strip.setCount(list.size) { i -> isVideo(list[i].name) }
                strip.select(idx)
                if (isVideo(e.name)) {
                    val cached = RemoteCache.cachedFile(this, cfg, dir, e)
                    if (cached != null) {
                        vwrap.visibility = View.VISIBLE
                        video.setVideo(Uri.fromFile(cached), autoplay = false)
                    } else {
                        video.stop()
                        vwrap.visibility = View.GONE
                        thumbs.get(dir + "/" + e.name)?.let { img.setImageBitmap(it) }
                            ?: img.setImageDrawable(Ui.icon(this, R.drawable.ic_video, Color.WHITE, 64))
                        title.append("  · ťukni pro přehrání")
                    }
                    return
                }
                video.stop()
                vwrap.visibility = View.GONE
                val ready = full.get(e.name)
                if (ready != null) {
                    img.setImageBitmap(ready)
                    stats[e.name]?.let { title.append("\n$it") }
                } else {
                    thumbs.get(dir + "/" + e.name)?.let { img.setImageBitmap(it) }
                    title.append("  · čekám na spojení…")
                    val shown = e.name
                    val base = "${idx + 1} / ${list.size}   ${e.name}\n${fmtSize(e.size)}"
                    onProgress = { name, p -> if (name == shown && list.getOrNull(idx)?.name == shown) title.text = "$base  · načítám $p %" }
                    fetchFull(e, RemoteSession.NOW) { b ->
                        if (list.getOrNull(idx)?.name == shown) {
                            if (b != null) img.setImageBitmap(b)
                            title.text = "${idx + 1} / ${list.size}   ${e.name}\n${fmtSize(e.size)}" +
                                (if (b == null) "  · nepodařilo se načíst" else stats[e.name]?.let { "\n$it" } ?: "")
                        }
                    }
                }
                // další a předchozí fotku stáhnout předem → plynulé švihání
                // sousední fotky až po aktuální (nižší priorita)
                list.getOrNull(idx - 1)?.takeIf { isImage(it.name) }?.let { fetchFull(it, RemoteSession.NEXT) {} }
                list.getOrNull(idx + 1)?.takeIf { isImage(it.name) }?.let { fetchFull(it, RemoteSession.NEXT) {} }
            }
            img.onSwipe = { d -> val n = idx + d; if (n in list.indices) { idx = n; show() } }
            img.canSwipe = { d -> (idx + d) in list.indices }
            vwrap.onSwipe = img.onSwipe
            vwrap.canSwipe = img.canSwipe
            img.onTap = {
                val e = list.getOrNull(idx)
                if (e != null && isVideo(e.name)) {
                    // ze serveru jen přes Wi-Fi, pokud v Nastavení není povoleno i přes mobilní data
                    if (!onWifiNow() && !prefs.getBoolean(KEY_REMOTE_VIDEO_DATA, false)) {
                        Toast.makeText(this, "Videa ze serveru se přehrávají jen přes Wi-Fi (lze změnit v Nastavení → Další).", Toast.LENGTH_LONG).show()
                    } else {
                        val shown = e.name
                        val base = "${idx + 1} / ${list.size}   ${e.name}\n${fmtSize(e.size)}"
                        title.text = "$base  · stahuji video…"
                        session.submit({ up2 ->
                            val f = RemoteCache.fetch(this, cfg, dir, e, up2) { p ->
                                runOnUiThread { if (list.getOrNull(idx)?.name == shown) title.text = "$base  · stahuji video $p %" }
                            }
                            runOnUiThread {
                                if (dlg.isShowing && list.getOrNull(idx)?.name == shown) {
                                    title.text = base
                                    vwrap.visibility = View.VISIBLE
                                    video.setVideo(Uri.fromFile(f), autoplay = true)
                                }
                            }
                        }, RemoteSession.NOW) { e2 -> runOnUiThread { title.text = "$base  · chyba: ${e2.message ?: e2.javaClass.simpleName}" } }
                    }
                } else {
                    val v = if (bottom.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    bottom.visibility = v
                    title.visibility = v
                }
            }
            video.onError = { msg ->
                val e = list.getOrNull(idx)
                if (e != null) AlertDialog.Builder(this)
                    .setTitle("Video nejde přehrát")
                    .setMessage(msg)
                    .setPositiveButton("Otevřít v…") { _, _ -> openVideo(e) }
                    .setNegativeButton("Zavřít", null)
                    .show()
            }
            strip.onPick = { i -> if (i in list.indices) { idx = i; show() } }
            strip.bind = { i, iv ->
                val e = list.getOrNull(i)
                if (e != null) {
                    val t = thumbs.get(dir + "/" + e.name)
                    if (t != null) iv.setImageBitmap(t)
                    else {
                        iv.scaleType = android.widget.ImageView.ScaleType.CENTER
                        iv.setImageDrawable(Ui.icon(this, if (isVideo(e.name)) R.drawable.ic_video else R.drawable.ic_photo, 0x99FFFFFF.toInt(), 22))
                    }
                }
            }
            close.setOnClickListener { dlg.dismiss() }
            share.setOnClickListener {
                val e = list.getOrNull(idx) ?: return@setOnClickListener
                val f = RemoteCache.cachedFile(this, cfg, dir, e)
                if (f == null) {
                    Toast.makeText(this, "Fotka se ještě načítá – zkus to za chvíli.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
                shareMedia(listOf(uri to isVideo(e.name)))
            }
            dlg.setContentView(root)
            viewerOpen = true
            dlg.setOnDismissListener {
                video.release()
                viewerRotation(false)
                viewerOpen = false
                requested.clear()
                adapter.notifyDataSetChanged()   // dotáhnout miniatury
            }
            dlg.show()
            viewerRotation(true)
            dlg.window?.let { w -> keepNavBar(w, root) }
            show()
        }

        load = {
            val root = if (orig.proto == Proto.SMB) "\\\\${orig.host}\\${orig.share}" else orig.host
            crumb.text = (listOf(root) + baseSegs + path.split('/').filter { it.isNotEmpty() }).joinToString(" › ")
            up.visibility = if (path.isNotEmpty() || (canGoAbove && baseSegs.isNotEmpty())) View.VISIBLE else View.INVISIBLE
            upStateListener?.invoke(up.visibility == View.VISIBLE)
            shootStateListener?.invoke()
            status.text = "Načítám…"
            prefs.edit().putString(kBase, baseSegs.joinToString("/")).putString(kPath, path).apply()
            entries.clear(); wanted.clear(); requested.clear(); thumbTries.clear()
            adapter.notifyDataSetChanged()
            val dir = path
            session.submit({ up2 ->
                val l = up2.list(dir)
                    .filter { !it.name.startsWith(".") && (it.isDir || isImage(it.name) || isVideo(it.name)) }
                    .sortedWith(compareBy<RemoteEntry>({ !it.isDir }).thenByDescending { if (it.isDir) 0L else it.modified }.thenBy { it.name.lowercase() })
                runOnUiThread {
                    if (path != dir) return@runOnUiThread
                    entries.clear(); entries.addAll(l)
                    restoring = false
                    // po vykreslení sjet na naposledy otevřenou fotku, zjistit, co je vidět, a spustit miniatury
                    val hi = l.indexOfFirst { !it.isDir && it.name == highlight }
                    grid.post {
                        if (hi >= 0) grid.setSelection(hi)
                        grid.post { updateVisible(); adapter.notifyDataSetChanged() }
                    }
                    val n = l.count { !it.isDir }
                    status.text = when {
                        l.isEmpty() -> "Složka je prázdná."
                        else -> "Složek: ${l.count { it.isDir }} · souborů: $n" + (if (!loadThumbs) " · náhledy jen přes Wi-Fi" else "")
                    }
                    adapter.notifyDataSetChanged()
                }
            }) { e ->
                runOnUiThread {
                    if (restoring) {
                        // uložená složka už není dostupná → výchozí složka z nastavení
                        restoring = false
                        prefs.edit().remove(kBase).remove(kPath).remove(kPhoto).apply()
                        highlight = null
                        val def = Transfer.parts(orig.basePath)
                        if (baseSegs != def) {
                            baseSegs.clear(); baseSegs.addAll(def)
                            session.close(); cfg = orig; session = RemoteSession(this, cfg)
                        }
                        path = ""
                        load()
                    } else status.text = "Nepodařilo se načíst: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }

        grid.setOnItemClickListener { _, _, pos, _ ->
            val e = entries.getOrNull(pos) ?: return@setOnItemClickListener
            when {
                e.isDir -> { path = if (path.isEmpty()) e.name else "$path/${e.name}"; load() }
                isVideo(e.name) -> openVideo(e)
                else -> openViewer(e.name)
            }
        }
        up.setOnClickListener {
            if (path.isNotEmpty()) {
                path = path.substringBeforeLast('/', "")
            } else if (canGoAbove && baseSegs.isNotEmpty()) {
                // nad složku z nastavení: nová výchozí složka o úroveň výš (jen pro prohlížení)
                baseSegs.removeAt(baseSegs.size - 1)
                session.close()
                cfg = cfgFor(baseSegs)
                session = RemoteSession(this, cfg)
                thumbs.evictAll()
            } else return@setOnClickListener
            load()
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), 0, dp(12), dp(4))
                addView(crumb)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(status); addView(newDirBtn)
            })
            val gridH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
            addView(grid, LinearLayout.LayoutParams(-1, gridH))
        }
        val bdlg = AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Na serveru"))
            .setView(box)
            .setPositiveButton("← Zpět", null)
            .setNeutralButton("Fotit sem", null)
            .show()
            .pauseCamera { session.close() }
        // Fotit sem: fotky se budou ukládat do stejnojmenné podsložky a odešlou se přesně do této složky na serveru
        val shootBtn = bdlg.getButton(AlertDialog.BUTTON_NEUTRAL)
        shootStateListener = {
            shootBtn.isEnabled = relToServerBase() != null
            newDirBtn.visibility = if (relToServerBase() != null) View.VISIBLE else View.GONE
        }
        shootStateListener?.invoke()
        shootBtn.setOnClickListener {
            val rel = relToServerBase() ?: return@setOnClickListener
            setSub(rel)
            Toast.makeText(this,
                if (rel.isEmpty()) "Fotky půjdou přímo do složky serveru" else "Fotky se budou ukládat do: $rel",
                Toast.LENGTH_LONG).show()
            bdlg.dismiss()
            onShoot?.invoke()
        }
        fun joinRel(a: String, b: String) = if (a.isEmpty()) b else "$a/$b"

        /** Okno s názvem složky; [ok] dostane platný název a vrací true = zavřít okno. */
        fun nameDialog(title: String, initial: String, okText: String, shootOption: Boolean, ok: (String, Boolean) -> Unit) {
            val input = android.widget.EditText(this).apply {
                setText(initial); setSelection(initial.length)
                setSingleLine(true)
                hint = "Název složky"
            }
            val shootBox = android.widget.CheckBox(this).apply {
                text = "Hned fotit sem"; isChecked = true
                visibility = if (shootOption) View.VISIBLE else View.GONE
            }
            val err = TextView(this).apply { textSize = 13f; setTextColor(Color.rgb(0xFF, 0x8A, 0x80)); visibility = View.GONE }
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(4), dp(24), 0)
                addView(input); addView(err); addView(shootBox)
            }
            val d = AlertDialog.Builder(this)
                .setCustomTitle(xTitle(title))
                .setView(v)
                .setPositiveButton(okText, null)
                .setNegativeButton("Zrušit", null)
                .show()
                .pauseCamera()
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = input.text.toString().trim()
                val problem = when {
                    n.isEmpty() -> "Zadej název."
                    n == "." || n == ".." || n.startsWith(".") -> "Název nesmí začínat tečkou."
                    Regex("[\\\\/:*?\"<>|]").containsMatchIn(n) -> "Nepovolené znaky: \\ / : * ? \" < > |"
                    n.endsWith(".") -> "Název nesmí končit tečkou."
                    n.length > 100 -> "Název je moc dlouhý."
                    n == initial -> "Název je stejný."
                    entries.any { it.name.equals(n, ignoreCase = true) } -> "„$n“ už v této složce je."
                    else -> null
                }
                if (problem != null) { err.text = problem; err.visibility = View.VISIBLE; return@setOnClickListener }
                d.dismiss()
                ok(n, shootBox.isChecked)
            }
        }

        newDirBtn.setOnClickListener {
            val rel = relToServerBase() ?: return@setOnClickListener
            nameDialog("Nová složka", "", "Vytvořit", true) { name, shootHere ->
                val dir = path
                status.text = "Vytvářím složku…"
                session.submit({ up2 ->
                    up2.mkdir(dir, name)
                    runOnUiThread {
                        if (shootHere) {
                            val target = joinRel(rel, name)
                            setSub(target)
                            Toast.makeText(this, "Složka vytvořena. Fotky se budou ukládat do: $target", Toast.LENGTH_LONG).show()
                            bdlg.dismiss()
                            onShoot?.invoke()
                        } else {
                            if (path == dir) { path = joinRel(dir, name); load() }
                        }
                    }
                }) { e -> runOnUiThread { status.text = "Složku nelze vytvořit: ${e.message ?: e.javaClass.simpleName}" } }
            }
        }

        // přejmenovat (podržením) – jen prázdnou složku uvnitř složky z nastavení serveru
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            val e = entries.getOrNull(pos) ?: return@setOnItemLongClickListener false
            if (!e.isDir) return@setOnItemLongClickListener false
            val rel = relToServerBase()
            if (rel == null) {
                Toast.makeText(this, "Nad složkou z nastavení serveru se složky nemění.", Toast.LENGTH_SHORT).show()
                return@setOnItemLongClickListener true
            }
            val oldRel = joinRel(rel, e.name)
            // v telefonu nesmí být ve stejné složce fotky (jinak by se odeslaly do původního názvu)
            val localDir: DocumentFile? = runCatching {
                var d = treeDir()
                for (part in oldRel.split('/')) d = d?.findFile(part.safe())?.takeIf { it.isDirectory }
                d
            }.getOrNull()
            if (localDir != null && localDir.listFiles().isNotEmpty()) {
                AlertDialog.Builder(this)
                    .setCustomTitle(xTitle("Nejde přejmenovat"))
                    .setMessage("Složka ${e.name} má v telefonu fotky. Po přejmenování jen na serveru by se odeslaly znovu do původního názvu.")
                    .setPositiveButton("OK", null)
                    .show()
                    .pauseCamera()
                return@setOnItemLongClickListener true
            }
            nameDialog("Přejmenovat složku", e.name, "Přejmenovat", false) { name, _ ->
                val dir = path
                status.text = "Přejmenovávám…"
                session.submit({ up2 ->
                    val inside = up2.list(joinRel(dir, e.name))
                    if (inside.isNotEmpty()) throw IllegalStateException("složka není prázdná (přejmenovat jde jen prázdnou složku)")
                    up2.renameDir(dir, e.name, name)
                    runOnUiThread {
                        val newRel = joinRel(rel, name)
                        // prázdná složka v telefonu i nastavená podsložka pro focení jdou s ní
                        localDir?.let { runCatching { it.renameTo(name.safe()) } }
                        val cur = prefs.getString(KEY_SUB, "")!!.trim()
                        if (cur == oldRel || cur.startsWith("$oldRel/")) setSub(newRel + cur.removePrefix(oldRel))
                        if (path == dir) load()
                    }
                }) { ex -> runOnUiThread { status.text = "Nelze přejmenovat: ${ex.message ?: ex.javaClass.simpleName}" } }
            }
            true
        }

        // Zpět o úroveň výš (okno nezavírá); ve výchozí složce neaktivní
        val backBtn = bdlg.getButton(AlertDialog.BUTTON_POSITIVE)
        backBtn.setOnClickListener { up.performClick() }
        backBtn.isEnabled = up.visibility == View.VISIBLE
        upStateListener = { on -> backBtn.isEnabled = on }
        // systémové gesto zpět: o složku výš, nejvýš zavře okno
        bdlg.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP) {
                if (up.visibility == View.VISIBLE) up.performClick() else bdlg.dismiss()
                true
            } else code == KeyEvent.KEYCODE_BACK
        }
        load()
    }

    // ---------- Přesunout sem: z jiných složek telefonu do naší ----------

    private var afterAllFiles: (() -> Unit)? = null
    private val askAllFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val done = afterAllFiles
        afterAllFiles = null
        if (canMoveFiles()) done?.invoke()
        else Toast.makeText(this, "Bez povolení soubory přesunout nejde", Toast.LENGTH_LONG).show()
    }

    /** Přístup ke všem souborům umí Android 11 a novější. */
    private fun moveInSupported() = Build.VERSION.SDK_INT >= 30
    private fun canMoveFiles() = Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()

    private fun treePath(): java.io.File? {
        val t = treeUri() ?: return null
        return FileMover.pathOf(android.provider.DocumentsContract.getTreeDocumentId(t),
            android.os.Environment.getExternalStorageDirectory().path)?.let { java.io.File(it) }
    }

    private fun openMoveIn(onDone: () -> Unit) {
        if (treeUri() == null) { pickFolder.launch(null); return }
        if (treePath() == null) {
            Toast.makeText(this, "Složka pro ukládání není v paměti telefonu, přesun do ní nejde", Toast.LENGTH_LONG).show()
            return
        }
        if (canMoveFiles()) { showMoveIn(onDone); return }
        AlertDialog.Builder(this)
            .setTitle("Přístup ke všem souborům")
            .setMessage("Aby šlo fotky z jiných složek opravdu přesunout (ne kopírovat) a zachovat jim datum, potřebuje aplikace " +
                "přístup ke všem souborům. Použije ho jen pro Přesunout sem a v nastavení Androidu ho jde kdykoli vypnout.\n\n" +
                "Na další obrazovce zapni přepínač u Foto do složky a vrať se zpět.")
            .setPositiveButton("Pokračovat") { _, _ ->
                afterAllFiles = { showMoveIn(onDone) }
                if (Build.VERSION.SDK_INT >= 30) runCatching {
                    askAllFiles.launch(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                }.onFailure {
                    runCatching { askAllFiles.launch(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
            }
            .setNegativeButton("Teď ne", null)
            .show()
    }

    /** Řádek nebo dlaždice v okně Přesunout sem. */
    private sealed class MoveEntry {
        class Folder(val dir: java.io.File, val name: String, val info: String, val uri: Uri?, val video: Boolean, val album: Boolean) : MoveEntry()
        object Browse : MoveEntry()
        class Media(val file: java.io.File, val uri: Uri, val video: Boolean) : MoveEntry()
    }

    private fun mediaKind(name: String): Int = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp", "dng" -> 1
        "mp4", "mov", "3gp", "mkv", "webm", "avi" -> 2
        "pdf" -> 3
        else -> 0
    }

    /** Složky s fotkami a videi podle databáze telefonu (bez naší složky), nejnovější první. */
    private fun mediaAlbums(own: java.io.File): List<MoveEntry.Folder> {
        class A(var n: Int, val uri: Uri, val video: Boolean)
        val out = LinkedHashMap<String, A>()
        val files = android.provider.MediaStore.Files.getContentUri("external")
        val cols = arrayOf(android.provider.MediaStore.MediaColumns._ID, android.provider.MediaStore.MediaColumns.DATA,
            android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE)
        contentResolver.query(files, cols, "${android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE} IN (1,3)", null,
            "${android.provider.MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(1) ?: continue
                if (path.startsWith(own.path + "/")) continue
                val dir = path.substringBeforeLast('/')
                val a = out[dir]
                if (a != null) a.n++ else out[dir] = A(1, android.content.ContentUris.withAppendedId(files, c.getLong(0)), c.getInt(2) == 3)
            }
        }
        val root = android.os.Environment.getExternalStorageDirectory().path
        return out.map { (d, a) ->
            val rel = d.removePrefix("$root/")
            val name = when (rel) {
                "DCIM/Camera" -> "Fotoaparát"
                "Download" -> "Stažené"
                "DCIM/Screenshots", "Pictures/Screenshots" -> "Snímky obrazovky"
                else -> rel.substringAfterLast('/')
            }
            MoveEntry.Folder(java.io.File(d), name, "${a.n} · $rel", a.uri, a.video, true)
        }
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun showMoveIn(onDone: () -> Unit) {
        val own = treePath() ?: return
        val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        var sub = prefs.getString(KEY_SUB, "")!!.split('/').map { it.trim().safe() }.filter { it.isNotEmpty() }.joinToString("/")
        val entries = ArrayList<MoveEntry>()
        val selected = linkedSetOf<String>()
        var here: java.io.File? = null          // otevřená složka; null = přehled složek
        var browsing = false                    // přišlo se přes Procházet soubory
        var busy = false
        var changed = false
        var lastMoved: List<FileMover.Moved> = emptyList()
        var gen = 0
        val thumbs = bitmapCache()
        val rootDir = android.os.Environment.getExternalStorageDirectory()

        fun label(size: Float, color: Int = Color.WHITE) = TextView(this).apply { textSize = size; setTextColor(color) }
        val back = TextView(this).apply {
            setCompoundDrawables(Ui.icon(this@MainActivity, R.drawable.ic_close, Color.WHITE, 24), null, null, null)
            contentDescription = "Zavřít"
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val title = label(18f).apply {
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(4), dp(10))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val path = label(15f).apply {
            setPadding(dp(16), dp(8), dp(8), dp(8))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val all = label(14f, ACCENT).apply { setPadding(dp(12), dp(10), dp(16), dp(10)) }
        val info = label(14f).apply {
            setPadding(dp(16), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val undo = label(15f, ACCENT).apply {
            text = "Vrátit"
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val doneBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.round(this@MainActivity, Ui.SURFACE2, 16)
            visibility = View.GONE
            addView(info); addView(undo)
        }
        val moveBtn = Button(this).apply { isAllCaps = false; textSize = 16f; visibility = View.GONE }
        Ui.filled(moveBtn)
        val empty = label(15f, Ui.TEXT2).apply { gravity = Gravity.CENTER; text = "Načítám…"; setPadding(dp(32), 0, dp(32), 0) }
        val grid = android.widget.GridView(this).apply {
            verticalSpacing = dp(3)
            horizontalSpacing = dp(3)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(8), 0, dp(8), dp(8))
            clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(0)
        }

        fun media() = entries.filterIsInstance<MoveEntry.Media>()
        fun count(n: Int) = if (n == 1) "1 soubor" else if (n in 2..4) "$n soubory" else "$n souborů"
        fun targetName() = sub.ifEmpty { own.name }
        fun update() {
            title.text = "Přesunout do: ${targetName()} ▾"
            title.contentDescription = "Přesunout do ${targetName()}, ťuknutím změnit složku"
            val h = here
            path.text = if (h == null) "Vyber složku v telefonu" else "‹  " + h.path.removePrefix(rootDir.path).trim('/').ifEmpty { "Paměť telefonu" }
            val m = media()
            all.visibility = if (m.isEmpty()) View.GONE else View.VISIBLE
            all.text = if (selected.size == m.size) "Zrušit výběr" else "Vybrat vše (${m.size})"
            moveBtn.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
            moveBtn.isEnabled = !busy
            if (!busy) moveBtn.text = "Přesunout ${count(selected.size)}"
            doneBar.visibility = if (lastMoved.isNotEmpty() && selected.isEmpty()) View.VISIBLE else View.GONE
        }

        class H(val img: android.widget.ImageView, val check: TextView, val t1: TextView, val t2: TextView, val tile: Boolean) { var key = "" }
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(p: Int) = entries[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(p: Int) = if (entries[p] is MoveEntry.Media && !browsing) 1 else 0

            fun build(tile: Boolean): View {
                val img = android.widget.ImageView(this@MainActivity).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP }
                val check = TextView(this@MainActivity)
                val t1 = label(16f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
                val t2 = label(13f, Ui.TEXT2).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
                val v: View = if (tile) android.widget.FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(Ui.SURFACE2)
                    addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
                    addView(check, android.widget.FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
                    addView(t2.apply {
                        textSize = 11f; setTextColor(Color.WHITE); setBackgroundColor(0x80000000.toInt()); setPadding(dp(5), dp(1), dp(5), dp(1))
                    }, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
                    layoutParams = android.widget.AbsListView.LayoutParams(-1, (resources.displayMetrics.widthPixels - dp(22)) / 3)
                } else LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(6), dp(12), dp(6))
                    Ui.clipRound(img, 10)
                    addView(img, LinearLayout.LayoutParams(dp(56), dp(56)))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14), 0, dp(8), 0)
                        addView(t1); addView(t2)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(check, LinearLayout.LayoutParams(dp(24), dp(24)))
                    layoutParams = android.widget.AbsListView.LayoutParams(-1, -2)
                }
                v.tag = H(img, check, t1, t2, tile)
                return v
            }

            override fun getView(p: Int, old: View?, parent: android.view.ViewGroup): View {
                val e = entries[p]
                val tile = getItemViewType(p) == 1
                val v = old?.takeIf { (it.tag as H).tile == tile } ?: build(tile)
                val h = v.tag as H
                val g = gen
                fun icon(res: Int) {
                    h.key = ""
                    h.img.scaleType = android.widget.ImageView.ScaleType.CENTER
                    h.img.setBackgroundColor(Ui.SURFACE2)
                    h.img.setImageDrawable(Ui.icon(this@MainActivity, res, ACCENT, 26))
                }
                fun thumb(uri: Uri, video: Boolean) {
                    val k = uri.toString()
                    h.key = k
                    h.img.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    h.img.setBackgroundColor(Ui.SURFACE2)
                    val b = thumbs.get(k)
                    h.img.setImageBitmap(b)
                    if (b == null) thumbExecutor.execute {
                        if (g != gen || h.key != k) return@execute
                        val nb = runCatching { MediaLoader.loadThumb(this@MainActivity, uri, video, dp(120)) }.getOrNull() ?: return@execute
                        thumbs.put(k, nb)
                        runOnUiThread { if (h.key == k) h.img.setImageBitmap(nb) }
                    }
                }
                when (e) {
                    is MoveEntry.Browse -> {
                        icon(R.drawable.ic_search)
                        h.t1.text = "Procházet soubory"; h.t2.text = "Všechny složky v telefonu, i PDF"
                        h.check.background = null
                    }
                    is MoveEntry.Folder -> {
                        if (e.uri != null) thumb(e.uri, e.video) else icon(R.drawable.ic_folder)
                        h.t1.text = e.name; h.t2.text = e.info
                        h.check.background = null
                    }
                    is MoveEntry.Media -> {
                        thumb(e.uri, e.video)
                        val on = e.file.path in selected
                        h.check.setBackgroundResource(if (on) R.drawable.check_on else R.drawable.check_off)
                        if (tile) {
                            h.t2.text = if (e.video) "▶" else ""
                            h.t2.visibility = if (e.video) View.VISIBLE else View.GONE
                            h.img.alpha = if (on) 0.6f else 1f
                        } else {
                            h.t1.text = e.file.name
                            h.t2.text = fmtSize(e.file.length()) + " · " + SimpleDateFormat("d. M. yyyy H:mm", Locale.US).format(Date(e.file.lastModified()))
                        }
                        v.contentDescription = e.file.name + (if (on) ", vybráno" else "")
                    }
                }
                return v
            }
        }

        fun load() {
            val my = ++gen
            entries.clear()
            selected.clear()
            adapter.notifyDataSetChanged()
            empty.text = "Načítám…"
            update()
            val dir = here
            val full = browsing
            ioExecutor.execute {
                val list: List<MoveEntry> = runCatching {
                    if (dir == null) mediaAlbums(own) + MoveEntry.Browse
                    else {
                        val kids = dir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
                        val dirs = if (!full) emptyList() else kids.filter { it.isDirectory && it.path != own.path }.sortedBy { it.name.lowercase() }
                            .map { MoveEntry.Folder(it, it.name, "složka", null, false, false) }
                        dirs + kids.filter { it.isFile && mediaKind(it.name) > 0 }.map { it to it.lastModified() }.sortedByDescending { it.second }
                            .map { (f, _) -> MoveEntry.Media(f, Uri.fromFile(f), mediaKind(f.name) == 2) }
                    }
                }.getOrDefault(emptyList())
                runOnUiThread {
                    if (my != gen) return@runOnUiThread
                    grid.numColumns = if (dir != null && !full) 3 else 1
                    entries.addAll(list)
                    grid.adapter = adapter
                    empty.text = "Tady nejsou žádné fotky, videa ani PDF."
                    update()
                }
            }
        }

        /** O úroveň zpět; false = už jsme na začátku. */
        fun up(): Boolean {
            val h = here ?: return false
            if (browsing && h.path != rootDir.path) here = h.parentFile else { here = null; browsing = false }
            load()
            return true
        }

        fun rescan(list: List<FileMover.Moved>) {
            val p = list.flatMap { listOf(it.from.path, it.to.path) }.toTypedArray()
            if (p.isNotEmpty()) android.media.MediaScannerConnection.scanFile(applicationContext, p, null, null)
        }

        fun problems(r: FileMover.Result, what: String) {
            if (r.failed.isEmpty()) return
            AlertDialog.Builder(this)
                .setTitle("$what: ${count(r.failed.size)} ne")
                .setMessage("Zůstaly na původním místě:\n\n" + r.failed.take(10).joinToString("\n") { "${it.first} – ${it.second}" } +
                    (if (r.failed.size > 10) "\n… a další ${r.failed.size - 10}" else ""))
                .setPositiveButton("OK", null)
                .show()
        }

        moveBtn.setOnClickListener {
            val files = media().map { it.file }.filter { it.path in selected }
            if (busy || files.isEmpty()) return@setOnClickListener
            busy = true
            update()
            val base = if (sub.isEmpty()) own else java.io.File(own, sub)
            val byDate = prefs.getBoolean(KEY_BY_DATE, false)
            val to = targetName()
            ioExecutor.execute {
                val r = FileMover.move(files, { f ->
                    // „Podsložka podle data“: podle data souboru, ne podle dneška
                    if (byDate) java.io.File(base, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(f.lastModified()))) else base
                }) { i -> if (i % 10 == 0) runOnUiThread { moveBtn.text = "Přesouvám ${i + 1} / ${files.size}…" } }
                rescan(r.moved)
                runOnUiThread {
                    busy = false
                    if (r.moved.isNotEmpty()) { changed = true; lastMoved = r.moved }
                    val gone = r.moved.map { it.from.path }.toSet()
                    entries.removeAll { it is MoveEntry.Media && it.file.path in gone }
                    selected.clear()
                    info.text = "Přesunuto: ${count(r.moved.size)} do $to"
                    adapter.notifyDataSetChanged()
                    update()
                    subDirCache.clear()
                    refreshPending()
                    refreshFolderCount()
                    problems(r, "Nepřesunuto")
                }
            }
        }
        undo.setOnClickListener {
            if (busy || lastMoved.isEmpty()) return@setOnClickListener
            busy = true
            val l = lastMoved
            lastMoved = emptyList()
            update()
            ioExecutor.execute {
                val r = FileMover.undo(l)
                rescan(r.moved)
                runOnUiThread {
                    busy = false
                    Toast.makeText(this, "Vráceno: ${count(r.moved.size)}", Toast.LENGTH_SHORT).show()
                    load()
                    refreshPending()
                    refreshFolderCount()
                    problems(r, "Nevráceno")
                }
            }
        }
        title.setOnClickListener { if (!busy) pickMoveTarget(1) { s -> sub = s; update() } }
        path.setOnClickListener { if (!busy) up() }
        back.setOnClickListener { dlg.dismiss() }
        all.setOnClickListener {
            val m = media()
            if (busy) return@setOnClickListener
            if (selected.size == m.size) selected.clear() else selected.addAll(m.map { it.file.path })
            adapter.notifyDataSetChanged(); update()
        }
        grid.setOnItemClickListener { _, _, p, _ ->
            if (busy) return@setOnItemClickListener
            when (val e = entries.getOrNull(p)) {
                is MoveEntry.Browse -> { browsing = true; here = rootDir; load() }
                is MoveEntry.Folder -> { here = e.dir; load() }
                is MoveEntry.Media -> {
                    if (!selected.add(e.file.path)) selected.remove(e.file.path)
                    adapter.notifyDataSetChanged(); update()
                }
                null -> {}
            }
        }
        // podržení a tažení vybere souvislou řadu
        var dragFrom = -1
        var base: Set<String> = emptySet()
        grid.setOnItemLongClickListener { _, _, p, _ ->
            val e = entries.getOrNull(p) as? MoveEntry.Media ?: return@setOnItemLongClickListener false
            if (busy) return@setOnItemLongClickListener true
            dragFrom = p
            base = selected.toSet()
            selected.add(e.file.path)
            grid.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            adapter.notifyDataSetChanged(); update()
            true
        }
        grid.setOnTouchListener { v, e ->
            if (dragFrom < 0) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val p = grid.pointToPosition(e.x.toInt(), e.y.toInt())
                    if (p >= 0) {
                        selected.clear(); selected.addAll(base)
                        for (i in minOf(dragFrom, p)..maxOf(dragFrom, p)) (entries.getOrNull(i) as? MoveEntry.Media)?.let { selected.add(it.file.path) }
                        adapter.notifyDataSetChanged(); update()
                    }
                    if (e.y > v.height - dp(60)) grid.smoothScrollBy(dp(40), 80) else if (e.y < dp(60)) grid.smoothScrollBy(-dp(40), 80)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dragFrom = -1; false }
                else -> false
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF121214.toInt())
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(28), dp(8), 0)
                addView(title); addView(back)
            })
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(path); addView(all)
            })
            addView(android.widget.FrameLayout(this@MainActivity).apply {
                addView(grid, android.widget.FrameLayout.LayoutParams(-1, -1))
                addView(empty, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(doneBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(8), dp(12), dp(12)) })
            addView(moveBtn, LinearLayout.LayoutParams(-1, dp(50)).apply { setMargins(dp(12), dp(8), dp(12), dp(12)) })
        }
        grid.emptyView = empty
        dlg.setContentView(root)
        dlg.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK) {
                // během přesunu nezavírat; jinak o úroveň zpět
                if (ev.action == KeyEvent.ACTION_UP && !busy && !up()) dlg.dismiss()
                true
            } else false
        }
        dlg.setOnDismissListener { gen++; if (changed) onDone() }
        dlg.show()
        dlg.window?.let { w -> keepNavBar(w, root) }
        load()
    }

    /** Výběr cílové podsložky pro přesun ("" = hlavní složka). */
    private fun pickMoveTarget(count: Int, onPick: (String) -> Unit) {
        ioExecutor.execute {
            val existing = runCatching {
                treeDir()?.listFiles()?.filter { it.isDirectory && !(it.name ?: "").startsWith(".") }
                    ?.mapNotNull { it.name }
                    ?.filter { !DATE_DIR.matches(it) }
            }.getOrNull() ?: emptyList()
            runOnUiThread {
                val recent = recentSubs().filter { it.safe() in existing }.map { it.safe() }
                val names = (recent + existing.sortedBy { it.lowercase() }).distinct()
                val labels = mutableListOf("➕ Nová podsložka…", "Hlavní složka (${treeDir()?.name ?: "složka"})")
                names.forEach { labels += it }
                AlertDialog.Builder(this)
                    .setCustomTitle(xTitle(if (count == 1) "Přesunout do" else "Přesunout $count souborů do"))
                    .setItems(labels.toTypedArray()) { _, i ->
                        when (i) {
                            0 -> {
                                val input = EditText(this).apply {
                                    hint = "např. Zakázka 1234"
                                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                                    setSingleLine(true)
                                }
                                AlertDialog.Builder(this)
                                    .setTitle("Nová podsložka")
                                    .setView(LinearLayout(this).apply {
                                        setPadding(dp(20), dp(8), dp(20), 0)
                                        addView(input, LinearLayout.LayoutParams(-1, -2))
                                    })
                                    .setPositiveButton("Použít") { _, _ ->
                                        val v = input.text.toString().trim().safe()
                                        if (v.isNotEmpty()) onPick(v)
                                    }
                                    .setNegativeButton("Zrušit", null)
                                    .show()
                                    .pauseCamera()
                            }
                            1 -> onPick("")
                            else -> onPick(names[i - 2])
                        }
                    }
                    .setNegativeButton("Zrušit", null)
                    .show()
                    .pauseCamera()
            }
        }
    }

    private class MenuRow(val icon: Int, val title: String, val info: String, val run: () -> Unit)

    private fun filesWord(n: Int) = if (n == 1) "1 soubor" else if (n in 2..4) "$n soubory" else "$n souborů"

    /** Nabídka rozbalená pod [anchor] ve stejné šířce. */
    private fun dropMenu(anchor: View, rows: List<MenuRow>) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(this@MainActivity, 0xFF3A3A3E.toInt(), 16)
            setPadding(0, dp(6), 0, dp(6))
        }
        val pop = android.widget.PopupWindow(col, anchor.width, -2, true)
        for (r in rows) col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageDrawable(Ui.icon(this@MainActivity, r.icon, ACCENT, 24))
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, 0, 0)
                addView(TextView(this@MainActivity).apply { text = r.title; textSize = 16f; setTextColor(Color.WHITE) })
                if (r.info.isNotEmpty()) addView(TextView(this@MainActivity).apply { text = r.info; textSize = 12.5f; setTextColor(Ui.TEXT2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            isClickable = true
            isFocusable = true
            setOnClickListener { pop.dismiss(); r.run() }
        })
        pop.elevation = dp(8).toFloat()
        // průhledné pozadí: ťuknutí mimo nebo Zpět nabídku zavře
        pop.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        runCatching { pop.showAsDropDown(anchor, 0, dp(4)) }
    }

    private var undoPop: android.widget.PopupWindow? = null
    private var undoId = 0

    /**
     * Proužek „text · Vrátit“ na 6 s. [hosts] = okna od horního ke spodnímu a výška proužku nad jejich spodkem;
     * když se okno zavře (poslední fotka, návrat ke kameře), proužek pokračuje v tom pod ním, nakonec nad kamerou.
     */
    private fun undoBar(hosts: List<Pair<View, Int>>, text: String, onUndo: () -> Unit) {
        runCatching { undoPop?.dismiss() }
        undoPop = null
        val id = ++undoId
        val until = android.os.SystemClock.uptimeMillis() + 6000
        val places = hosts + (window.decorView to dp(250))

        fun place() {
            if (id != undoId || isFinishing || android.os.SystemClock.uptimeMillis() >= until) return
            val (host, up) = places.firstOrNull { it.first.isAttachedToWindow } ?: return
            val bar = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.round(this@MainActivity, 0xFF3A3A3E.toInt(), 16)
            }
            val pop = android.widget.PopupWindow(bar, minOf(resources.displayMetrics.widthPixels - dp(48), dp(420)), -2, false)
            bar.addView(TextView(this).apply {
                this.text = text; textSize = 15f; setTextColor(Color.WHITE)
                setPadding(dp(16), dp(14), dp(8), dp(14))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            bar.addView(TextView(this).apply {
                this.text = "Vrátit"; textSize = 15f; setTextColor(ACCENT)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                setOnClickListener {
                    if (id != undoId) return@setOnClickListener
                    undoId++          // jen jednou
                    undoPop = null
                    runCatching { pop.dismiss() }
                    onUndo()
                }
            })
            pop.elevation = dp(8).toFloat()
            undoPop = pop
            runCatching { pop.showAtLocation(host, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, up) }
            host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    runCatching { pop.dismiss() }
                    if (undoPop === pop) undoPop = null
                    ui.post { place() }
                }
            })
        }
        place()
        ui.postDelayed({
            if (id == undoId) { undoId++; runCatching { undoPop?.dismiss() }; undoPop = null }
        }, 6000)
    }

    /** Koš: smazané soubory, kolik dní zbývá, Obnovit / Odstranit / Vysypat koš. */
    private fun showTrash(onDone: () -> Unit) {
        val tree = treeUri() ?: return
        val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val list = ArrayList<Trash.Entry>()
        val selected = linkedSetOf<String>()
        val thumbs = bitmapCache()
        var busy = false
        var changed = false
        var open = true

        fun label(size: Float, color: Int = Color.WHITE) = TextView(this).apply { textSize = size; setTextColor(color) }
        val info = label(13.5f, Ui.TEXT2).apply {
            setPadding(dp(16), dp(4), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val all = label(14f, ACCENT).apply { setPadding(dp(12), dp(8), dp(16), dp(10)) }
        val empty = label(15f, Ui.TEXT2).apply { gravity = Gravity.CENTER; text = "Načítám…"; setPadding(dp(32), 0, dp(32), 0) }
        val grid = android.widget.GridView(this).apply {
            numColumns = 3
            verticalSpacing = dp(3)
            horizontalSpacing = dp(3)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(8), 0, dp(8), dp(8))
            clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(0)
        }
        fun bar(res: Int, t: String) = label(12f).apply {
            Ui.barButton(this, res, t)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val btnBack = bar(R.drawable.ic_restore, "Obnovit")
        val btnErase = bar(R.drawable.ic_erase, "Odstranit")
        val selBar = LinearLayout(this).apply { addView(btnBack); addView(btnErase) }
        val emptyBtn = label(15f).apply {
            text = "Vysypat koš"
            gravity = Gravity.CENTER
            background = Ui.round(this@MainActivity, Ui.SURFACE2, 22)
        }

        fun days(n: Long) = if (n <= 1L) "1 den" else if (n in 2L..4L) "$n dny" else "$n dní"
        fun update() {
            info.text = if (list.isEmpty()) "Smazané soubory tu zůstanou ${Trash.KEEP_DAYS} dní."
            else if (selected.isNotEmpty()) "Vybráno: ${selected.size}"
            else "${filesWord(list.size)} · ${fmtSize(list.sumOf { it.size })}\nPo ${Trash.KEEP_DAYS} dnech se odstraní samy."
            all.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            all.text = if (selected.size == list.size) "Zrušit výběr" else "Vybrat vše"
            selBar.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
            emptyBtn.visibility = if (selected.isEmpty() && list.isNotEmpty()) View.VISIBLE else View.GONE
            selBar.alpha = if (busy) 0.4f else 1f
        }

        class H(val img: android.widget.ImageView, val check: TextView, val days: TextView, val kind: TextView) { var key = "" }
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = list.size
            override fun getItem(p: Int) = list[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, old: View?, parent: android.view.ViewGroup): View {
                val e = list[p]
                val v = old ?: android.widget.FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(Ui.SURFACE2)
                    val img = android.widget.ImageView(this@MainActivity).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP }
                    val check = TextView(this@MainActivity)
                    fun tag() = label(11f).apply { setBackgroundColor(0x99000000.toInt()); setPadding(dp(5), dp(1), dp(5), dp(1)) }
                    val d = tag(); val k = tag()
                    addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
                    addView(check, android.widget.FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
                    addView(d, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
                    addView(k, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
                    layoutParams = android.widget.AbsListView.LayoutParams(-1, (resources.displayMetrics.widthPixels - dp(22)) / 3)
                    tag = H(img, check, d, k)
                }
                val h = v.tag as H
                val k = e.uri.toString()
                val on = k in selected
                h.check.setBackgroundResource(if (on) R.drawable.check_on else R.drawable.check_off)
                h.img.alpha = if (on) 0.6f else 1f
                val left = days(Trash.daysLeft(e.box, Trash.today()) ?: Trash.KEEP_DAYS)
                h.days.text = left
                h.kind.text = if (e.isVideo) "▶" else "PDF"
                h.kind.visibility = if (e.isVideo || MediaLoader.isPdf(e.uri)) View.VISIBLE else View.GONE
                v.contentDescription = "${e.name}, zbývá $left" + (if (on) ", vybráno" else "")
                h.key = k
                val b = thumbs.get(k)
                h.img.setImageBitmap(b)
                if (b == null) thumbExecutor.execute {
                    if (!open || h.key != k) return@execute
                    val nb = runCatching { MediaLoader.loadThumb(this@MainActivity, e.uri, e.isVideo, dp(120)) }.getOrNull() ?: return@execute
                    thumbs.put(k, nb)
                    runOnUiThread { if (h.key == k) h.img.setImageBitmap(nb) }
                }
                return v
            }
        }
        grid.adapter = adapter

        fun load(say: String? = null) {
            ioExecutor.execute {
                runCatching { Trash.expire(this, tree) }
                val l = Trash.list(this, tree)
                runOnUiThread {
                    hideMoveProgress()
                    busy = false
                    list.clear(); list.addAll(l ?: emptyList())
                    selected.retainAll(list.map { it.uri.toString() }.toSet())
                    empty.text = if (l == null) "Koš nejde přečíst." else "Koš je prázdný."
                    adapter.notifyDataSetChanged()
                    update()
                    if (say != null) Toast.makeText(this, say, Toast.LENGTH_SHORT).show()
                }
            }
        }
        fun picked() = list.filter { it.uri.toString() in selected }
        fun erase(what: List<Trash.Entry>, question: String, yes: String) {
            if (busy || what.isEmpty()) return
            AlertDialog.Builder(this)
                .setMessage("$question Nejde to vrátit." )
                .setPositiveButton(yes) { _, _ ->
                    if (busy) return@setPositiveButton
                    busy = true; changed = true
                    update()
                    ioExecutor.execute {
                        val gone = Trash.remove(this, tree, what).size
                        runOnUiThread { load("Odstraněno: $gone" + (if (gone < what.size) ", nepodařilo se: ${what.size - gone}" else "")) }
                    }
                }
                .setNegativeButton("Ponechat", null)
                .show()
        }
        btnBack.setOnClickListener {
            val what = picked()
            if (busy || what.isEmpty()) return@setOnClickListener
            busy = true; changed = true
            update()
            ioExecutor.execute {
                val r = Trash.restore(this, tree, what) { d -> if (what.size >= 20) runOnUiThread { showMoveProgress(d, what.size) } }
                runOnUiThread { load("Obnoveno: ${r.moved.size}" + (if (r.failed > 0) ", nepodařilo se: ${r.failed}" else "")) }
            }
        }
        btnErase.setOnClickListener {
            val what = picked()
            erase(what, "Odstranit z telefonu ${if (what.size == 1) "soubor ${what[0].name}" else filesWord(what.size)}?", "Odstranit")
        }
        emptyBtn.setOnClickListener { erase(list.toList(), "Vysypat koš a odstranit z telefonu ${filesWord(list.size)}?", "Vysypat") }
        all.setOnClickListener {
            if (busy) return@setOnClickListener
            if (selected.size == list.size) selected.clear() else selected.addAll(list.map { it.uri.toString() })
            adapter.notifyDataSetChanged(); update()
        }
        grid.setOnItemClickListener { _, _, p, _ ->
            val k = list.getOrNull(p)?.uri?.toString()
            if (k != null && !busy) {
                if (!selected.add(k)) selected.remove(k)
                adapter.notifyDataSetChanged(); update()
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF121214.toInt())
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(28), dp(8), 0)
                addView(label(18f).apply {
                    text = "Koš"
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding(dp(16), dp(10), dp(4), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                addView(TextView(this@MainActivity).apply {
                    setCompoundDrawables(Ui.icon(this@MainActivity, R.drawable.ic_close, Color.WHITE, 24), null, null, null)
                    contentDescription = "Zavřít"
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setOnClickListener { dlg.dismiss() }
                })
            })
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(info); addView(all)
            })
            addView(android.widget.FrameLayout(this@MainActivity).apply {
                addView(grid, android.widget.FrameLayout.LayoutParams(-1, -1))
                addView(empty, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(selBar, LinearLayout.LayoutParams(-1, -2))
            addView(emptyBtn, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(12), dp(8), dp(12), dp(12)) })
        }
        grid.emptyView = empty
        dlg.setContentView(root)
        dlg.setOnDismissListener { open = false; if (changed) { onDone(); refreshPending(); refreshFolderCount() } }
        dlg.show()
        dlg.window?.let { w -> keepNavBar(w, root) }
        update()
        load()
    }

    /** Najde (a případně vytvoří) podsložku podle relativní cesty „A/B“. */
    private fun dirFor(tree: DocumentFile, rel: String, create: Boolean): DocumentFile? {
        var dir = tree
        if (rel.isEmpty()) return dir
        for (part in rel.split("/")) {
            dir = dir.findFile(part)?.takeIf { it.isDirectory }
                ?: (if (create) dir.createDirectory(part) else null)
                ?: return null
        }
        return dir
    }

    /**
     * Přesune soubory do podsložky [sub] (složka podle data se zachová). Stejný název v cíli → _1, _2…
     * Vrací (přesunuto, nepodařilo se). Volat mimo hlavní vlákno.
     */
    private fun moveFiles(list: List<SyncStore.Item>, sub: String, progress: (Int, Int) -> Unit = { _, _ -> }): Pair<Int, Int> {
        val tree = treeDir() ?: return 0 to list.size
        var ok = 0
        var fail = 0
        subDirCache.clear()
        // obsah složek načíst jednou (ne pro každý soubor znovu) – rychlé i pro stovky souborů
        val dirs = HashMap<String, DocumentFile?>()
        val names = HashMap<String, MutableSet<String>>()
        fun dir(rel: String, create: Boolean): DocumentFile? =
            dirs[rel] ?: dirFor(tree, rel, create)?.also { dirs[rel] = it }
        fun namesIn(rel: String, d: DocumentFile): MutableSet<String> =
            names.getOrPut(rel) { d.listFiles().mapNotNull { it.name }.toHashSet() }
        val movedPairs = mutableListOf<Pair<Uri, Uri>>()
        for ((i, item) in list.withIndex()) {
            progress(i, list.size)
            try {
                val date = item.dir.substringAfterLast('/').takeIf { DATE_DIR.matches(it) } ?: ""
                val destRel = listOf(sub, date).filter { it.isNotEmpty() }.joinToString("/")
                if (destRel == item.dir) { ok++; continue }
                val src = dir(item.dir, false) ?: throw IllegalStateException("původní složka nenalezena")
                val dest = dir(destRel, true) ?: throw IllegalStateException("cílovou složku nelze vytvořit")
                val destNames = namesIn(destRel, dest)
                val srcNames = namesIn(item.dir, src)
                // volný název v cíli
                var name = item.name
                if (name in destNames) {
                    val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
                    var n = 1
                    do {
                        name = if (ext.isEmpty()) "${base}_$n" else "${base}_$n.$ext"
                        n++
                    } while (name in destNames || (name != item.name && name in srcNames))
                }
                var cur = item.uri
                if (name != item.name) {
                    cur = DocumentsContract.renameDocument(contentResolver, cur, name) ?: throw IllegalStateException("přejmenování selhalo")
                }
                val moved = runCatching { DocumentsContract.moveDocument(contentResolver, cur, src.uri, dest.uri) }.getOrNull()
                    ?: run {
                        // úložiště přesun neumí → zkopírovat a původní smazat
                        val mime = contentResolver.getType(cur) ?: if (item.isVideo) "video/mp4" else if (MediaLoader.isPdf(cur)) "application/pdf" else "image/jpeg"
                        val nf = dest.createFile(mime, name) ?: throw IllegalStateException("kopie selhala")
                        Originals.open(this, cur)!!.use { inp ->
                            contentResolver.openOutputStream(nf.uri)!!.use { o -> inp.copyTo(o, 256 * 1024) }
                        }
                        DocumentsContract.deleteDocument(contentResolver, cur)
                        nf.uri
                    }
                destNames += name
                srcNames -= item.name
                movedPairs += item.uri to moved
                ok++
            } catch (_: Exception) {
                fail++
            }
        }
        // stav odeslání převést najednou (jedno uložení místo stovek)
        SyncStore.moveStates(this, movedPairs)
        progress(list.size, list.size)
        return ok to fail
    }

    private fun updateUploadBtn() {
        val n = SyncStore.pending.value ?: 0
        // počet k odeslání: v počítadle nahoře (☁ n) a odznak na miniatuře
        updateCount()
        thumbBadge.text = if (n > 999) "999+" else n.toString()
        thumbBadge.visibility = if (n > 0 && serverReady) View.VISIBLE else View.GONE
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
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean(KEY_NOTIF_ASKED, false)
        ) {
            prefs.edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        return true
    }

    /** Po uložení nového souboru jen přepočítat počet neodeslaných. */
    @Suppress("UNUSED_PARAMETER")
    private fun queueUpload(file: DocumentFile, fallbackName: String, remoteDir: String) {
        refreshPending()
        showLastThumb(file.uri, fallbackName.endsWith(".mp4"))
    }

    /** Miniatura poslední fotky / videa vlevo od spouště. */
    private fun showLastThumb(uri: Uri, isVideo: Boolean) {
        lastThumbKey = uri.toString()
        val px = dp(108)
        thumbExecutor.execute {
            val b = runCatching { MediaLoader.loadThumb(this, uri, isVideo, px) }.getOrNull()
            runOnUiThread { if (b != null && lastThumbKey == uri.toString()) lastThumb.setImageBitmap(b) }
        }
    }

    /** Při startu: miniatura nejnovějšího neodeslaného souboru (přepočet přes [SyncStore.refresh]). */
    private fun loadNewestThumb() {
        refreshPending()
    }

    /** Miniatura = nejnovější neodeslaná fotka; po smazání / odeslání se aktualizuje, bez neodeslaných je prázdná. */
    private fun onNewestChanged(item: SyncStore.Item?) {
        if (item == null) {
            lastThumbKey = null
            lastThumb.setImageDrawable(null)
            return
        }
        if (lastThumbKey == item.uri.toString()) return
        showLastThumb(item.uri, item.isVideo)
    }

    private fun fmtSize(b: Long): String = when {
        b >= 1_000_000_000L -> String.format(Locale("cs", "CZ"), "%.1f GB", b / 1e9)
        b >= 1_000_000L -> String.format(Locale("cs", "CZ"), "%.1f MB", b / 1e6)
        else -> "${(b / 1000).coerceAtLeast(1)} kB"
    }

    /**
     * Fotky a videa ve složce, které ještě nejsou na serveru (bez serveru všechny):
     * mřížka náhledů, prohlížení přes celou obrazovku, mazání, hromadný výběr, odeslání.
     */
    @SuppressLint("NewApi")
    /** Galerie; [direct] = jen náhled neodeslaných fotek přes celou obrazovku, po zavření zpět ke kameře. */
    private fun showSyncList(direct: Boolean = false) {
        val profiles = ServerSettings.all(this).filter { it.isValid }
        var target: ServerCfg? = ServerSettings.active(this)?.takeIf { it.isValid } ?: profiles.firstOrNull()
        fun listId() = target?.id ?: SyncStore.LOCAL

        val items = mutableListOf<SyncStore.Item>()       // zobrazené (podle filtru podsložky)
        val allItems = mutableListOf<SyncStore.Item>()    // vše ve složce
        var dirFilter: String? = null                     // null = všechny podsložky
        var showSent = false                              // záložka Odeslané
        /** Složka pro třídění: v Odeslaných cílová na serveru, jinak podsložka v telefonu. */
        fun groupOf(it: SyncStore.Item): String {
            val t = target
            return if (showSent && t != null) it.sentTo ?: Transfer.remoteDir(t, it.dir) else it.dir
        }
        var viewerRefresh: (() -> Unit)? = null           // otevřené prohlížení se obnoví po změně seznamu
        var mainBtnRef: Button? = null
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(16), dp(6))
        }
        val chipScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
            visibility = View.GONE
        }
        val selected = linkedSetOf<String>()
        var selecting = false
        val sending = mutableSetOf<String>()
        val thumbs = bitmapCache()
        val durations = HashMap<String, Long>()
        val thumbPx = dp(140)

        val header = TextView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(4))
            textSize = 14f
            text = "Načítám…"
        }
        val hint = TextView(this).apply {
            setPadding(dp(24), 0, dp(24), dp(6))
            textSize = 12f
            alpha = 0.7f
            text = "Ťuknutí = prohlédnout · podržení = vybrat více"
            // nápověda jen při prvních třech otevřeních
            val n = prefs.getInt(KEY_HINT_COUNT, 0)
            if (n >= 3) visibility = View.GONE else prefs.edit().putInt(KEY_HINT_COUNT, n + 1).apply()
        }
        val progress = TextView(this).apply {
            setPadding(dp(24), 0, dp(24), dp(4))
            textSize = 13f
            setTextColor(ACCENT)
            visibility = View.GONE
        }
        val overallBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }

        // lišta hromadného výběru
        fun barBtn(t: String) = TextView(this).apply {
            text = t; textSize = 14f; gravity = Gravity.CENTER
            setTextColor(ACCENT)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val selCount = TextView(this).apply {
            textSize = 14f
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun wide(v: TextView) = v.apply {
            maxLines = 2
            setPadding(dp(2), dp(10), dp(2), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnAll = barBtn("Vše")
        val btnMove = wide(barBtn("")).apply { Ui.barButton(this, R.drawable.ic_move, "Přesun") }
        val btnDel = wide(barBtn("")).apply { Ui.barButton(this, R.drawable.ic_trash, "Smazat") }
        val btnSkip = wide(barBtn("")).apply { Ui.barButton(this, R.drawable.ic_cloud_off, "Neodesílat") }
        val btnShare = wide(barBtn("")).apply { Ui.barButton(this, R.drawable.ic_share, "Sdílet") }
        val btnSendSel = wide(barBtn("")).apply { Ui.barButton(this, R.drawable.ic_cloud, "Odeslat", ACCENT) }
        // stejně jako v prohlížení: bílé „Odeslat“ = půjde na server, žluté „Neodesílat“ = zůstane v telefonu
        val selBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
            visibility = View.GONE
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(selCount); addView(btnAll)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.round(this@MainActivity, Ui.SURFACE2, 20)
                setPadding(dp(4), dp(2), dp(4), dp(2))
                // odeslání vybraných dělá hlavní tlačítko dole
                addView(btnShare); addView(btnMove); addView(btnDel); addView(btnSkip)
            })
        }

        val grid = android.widget.GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(3)
            verticalSpacing = dp(3)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(12), 0, dp(12), 0)
            clipToPadding = false
        }

        class Holder(
            val img: android.widget.ImageView,
            val badge: TextView,
            val check: TextView,
            val status: TextView,
            val bar: android.widget.ProgressBar,
            val skipTag: TextView
        ) { var key: String = "" }

        lateinit var adapter: android.widget.BaseAdapter

        // prázdný seznam: hláška uprostřed místo prázdné plochy
        val emptyText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Ui.TEXT2)
            setPadding(dp(32), 0, dp(32), 0)
            compoundDrawablePadding = dp(12)
            setCompoundDrawablesRelative(null, Ui.icon(this@MainActivity, R.drawable.ic_cloud, Ui.TEXT2, 48), null, null)
            text = "Načítám…"
        }

        fun updateHeader() {
            val total = items.sumOf { it.size }
            val t = target
            header.text = when {
                showSent && t != null -> if (items.isEmpty()) "Žádné odeslané fotky v telefonu."
                    else "Odesláno na ${t.title}: ${items.size} (${fmtSize(total)})"
                items.isEmpty() && dirFilter != null -> "Ve složce ${dirFilter!!.ifEmpty { "hlavní složka" }} nic nezbylo."
                items.isEmpty() && t == null -> "Ve složce nejsou žádné fotky ani videa."
                items.isEmpty() -> "Vše je odesláno na ${t!!.title}. 👍"
                t == null -> "Ve složce: ${items.size} (${fmtSize(total)}) · server není nastavený"
                else -> {
                    val toSend = items.filter { !it.skipped }
                    val skipped = items.size - toSend.size
                    val where = dirFilter?.let { " · ${it.ifEmpty { "hlavní složka" }}" } ?: ""
                    "K odeslání na ${t.title}$where: ${toSend.size} (${fmtSize(toSend.sumOf { it.size })})" +
                        (if (skipped > 0) " · neodesílat: $skipped" else "") +
                        (if (SyncStore.running.value == true) " · odesílám…" else "")
                }
            }
            if (items.isEmpty()) {
                emptyText.text = header.text
                header.visibility = View.GONE
            } else header.visibility = View.VISIBLE
        }

        var mainBtnUpdater: () -> Unit = {}

        fun updateSelBar() {
            if (selected.isEmpty()) selecting = false
            selBar.visibility = if (selecting) View.VISIBLE else View.GONE
            if (selecting) hint.visibility = View.GONE
            selCount.text = "Vybráno: ${selected.size}"
            btnAll.text = if (selected.size == items.size && items.isNotEmpty()) "Zrušit výběr" else "Vybrat vše"
            val server = target != null
            btnSkip.visibility = if (server && !showSent) View.VISIBLE else View.GONE
            btnSendSel.visibility = View.GONE
            mainBtnUpdater()
            Ui.barButton(btnSendSel, R.drawable.ic_cloud, if (showSent) "Odeslat znovu" else "Odeslat", ACCENT)
            val sel = items.filter { it.uri.toString() in selected }
            val allSkipped = sel.isNotEmpty() && sel.all { it.skipped }
            // žlutá = vybrané jsou označené Neodesílat
            Ui.barButton(btnSkip, R.drawable.ic_cloud_off, "Neodesílat", if (allSkipped) ACCENT else Color.WHITE)
        }

        fun updateMainBtn() {
            val b = mainBtnRef ?: return
            val sel = items.filter { it.uri.toString() in selected }
            val selToSend = if (showSent) sel.size else sel.count { !it.skipped }
            val all = items.count { !it.skipped }
            b.text = when {
                target == null -> "Nastavit server…"
                SyncStore.running.value == true -> "Zastavit odesílání"
                selecting && sel.isNotEmpty() -> if (showSent) "Odeslat znovu ($selToSend)" else "Odeslat vybrané ($selToSend)"
                showSent -> "Zkontrolovat server"
                dirFilter != null -> "Odeslat složku ($all)"
                else -> "Odeslat vše ($all)"
            }
            // „Odeslat vše (0)“ / kontrola prázdného seznamu nemá smysl → tlačítko skrýt
            val idle = target != null && SyncStore.running.value != true && !(selecting && sel.isNotEmpty()) &&
                (if (showSent) items.isEmpty() else all == 0)
            b.visibility = if (idle) View.GONE else View.VISIBLE
        }
        mainBtnUpdater = { updateMainBtn() }

        lateinit var refilter: () -> Unit

        // záložky K odeslání / Odeslané
        fun tab(t: String) = TextView(this).apply {
            text = t; textSize = 14f; gravity = Gravity.CENTER
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val tabTodo = tab("K odeslání")
        val tabSent = tab("Odeslané")
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.round(this@MainActivity, Ui.SURFACE2, 20)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(tabTodo); addView(tabSent)
        }
        // „Další“ – rozbalovací nabídka: Přesunout sem, Procházet server, Poslední odeslání, Koš
        val moreRow = TextView(this).apply {
            text = "Další"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawablesRelative(null, null, Ui.icon(this@MainActivity, R.drawable.ic_expand, ACCENT, 22), null)
            background = Ui.round(this@MainActivity, Ui.SURFACE2, 16)
            setPadding(dp(16), dp(12), dp(14), dp(12))
            contentDescription = "Další možnosti, rozbalit"
        }
        var trashCount = 0
        val tabWrap = android.widget.FrameLayout(this).apply {
            setPadding(dp(16), dp(4), dp(16), dp(8))
            addView(tabRow)
        }
        fun styleTabs() {
            for ((v, on) in listOf(tabTodo to !showSent, tabSent to showSent)) {
                v.setTextColor(if (on) Color.BLACK else Ui.TEXT2)
                v.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                v.background = if (on) Ui.round(this@MainActivity, ACCENT, 17) else null
            }
        }
        styleTabs()

        /** Čipy podsložek: „Vše“ + každá podsložka s počtem. */
        fun rebuildChips() {
            chipRow.removeAllViews()
            val groups = allItems.groupBy { groupOf(it) }.toSortedMap()
            // vybraná složka zůstává, i když se vyprázdnila (např. po přesunu fotek jinam)
            val df = dirFilter
            if (df != null && df !in groups) groups[df] = emptyList()
            // vždy vidět, i s jedinou složkou – je jasné, odkud fotky jsou
            chipScroll.visibility = if (groups.isNotEmpty()) View.VISIBLE else View.GONE
            fun chip(label: String, key: String?) = TextView(this).apply {
                text = label
                textSize = 13f
                val sel = key == dirFilter
                setTextColor(if (sel) Color.BLACK else Color.WHITE)
                setBackgroundResource(if (sel) R.drawable.chip_on else R.drawable.pill)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
                setOnClickListener {
                    dirFilter = key
                    selected.clear()
                    refilter()
                }
            }
            if (groups.size > 1) chipRow.addView(chip("Vše (${allItems.size})", null))
            for ((dir, list) in groups) {
                val c = chip("${dir.ifEmpty { "hlavní složka" }} (${list.size})", dir)
                if (groups.size == 1) {
                    // jediná složka: jen informace, zvýrazněná
                    c.setTextColor(Color.BLACK)
                    c.setBackgroundResource(R.drawable.chip_on)
                    c.setOnClickListener(null)
                }
                chipRow.addView(c)
            }
        }

        refilter = {
            items.clear()
            items.addAll(if (dirFilter == null) allItems else allItems.filter { groupOf(it) == dirFilter })
            val keys = items.map { it.uri.toString() }.toSet()
            selected.retainAll(keys)
            rebuildChips()
            updateHeader()
            updateSelBar()
            updateMainBtn()
            adapter.notifyDataSetChanged()
        }

        fun reload(after: () -> Unit = {}) {
            val sentView = showSent
            ioExecutor.execute {
                val list = SyncStore.scan(this, listId(), sentView)
                val inTrash = treeUri()?.let { Trash.list(this, it) }?.size ?: 0
                runOnUiThread {
                    trashCount = inTrash
                    allItems.clear(); allItems.addAll(list)
                    sending.retainAll(list.map { it.uri.toString() }.toSet())
                    refilter()
                    viewerRefresh?.invoke()
                    after()
                }
            }
        }

        /** Přesunout vybrané fotky do jiné podsložky v telefonu (stav odeslání zůstává). */
        fun moveItems(list0: List<SyncStore.Item>, after: () -> Unit = {}) {
            val list = list0.filter { it.uri.toString() !in sending }
            if (list.isEmpty()) {
                Toast.makeText(this, "Soubory se právě odesílají – nejde je přesunout", Toast.LENGTH_SHORT).show()
                return
            }
            pickMoveTarget(list.size) { sub ->
                ioExecutor.execute {
                    val r = moveFiles(list, sub) { d, n ->
                        if (n >= 20) runOnUiThread { showMoveProgress(d, n) }
                    }
                    runOnUiThread { hideMoveProgress() }
                    val sentSomewhere = list.any { SyncStore.isSentAnywhere(this, it.uri) }
                    runOnUiThread {
                        selected.clear()
                        Toast.makeText(
                            this,
                            "Přesunuto: ${r.first}" + (if (r.second > 0) ", nepodařilo se: ${r.second}" else "") +
                                (if (sentSomewhere) "\nNa serveru už odeslané fotky zůstaly na původním místě." else ""),
                            Toast.LENGTH_LONG
                        ).show()
                        reload(after)
                        refreshPending()
                    }
                }
            }
        }

        fun removeLocal(list: List<SyncStore.Item>) {
            val keys = list.map { it.uri.toString() }.toSet()
            allItems.removeAll { it.uri.toString() in keys }
            selected.removeAll(keys)
            refilter()
            refreshPending()
        }

        fun setSkippedLocal(keys: Set<String>, mark: Boolean) {
            for (i in allItems.indices) if (allItems[i].uri.toString() in keys) allItems[i] = allItems[i].copy(skipped = mark)
            refilter()
        }

        val deleting = HashSet<String>()     // právě se přesouvá do koše – druhé rychlé ťuknutí se nepočítá
        /** Smazat = přesunout do koše (jde vrátit). [after] se zavolá po přesunu, [host] = okno nad galerií, kde ukázat „Vrátit“, [onBack] dostane vrácený soubor. */
        fun deleteItems(list0: List<SyncStore.Item>, host: Pair<View, Int>? = null, onBack: (Uri) -> Unit = {}, after: () -> Unit = {}) {
            if (list0.isNotEmpty() && list0.all { it.uri.toString() in deleting }) return
            val list = list0.filter { it.uri.toString() !in sending && it.uri.toString() !in deleting }
            if (list.isEmpty()) {
                Toast.makeText(this, "Soubory se právě odesílají – nejde je smazat", Toast.LENGTH_SHORT).show()
                return
            }
            val tree = treeUri() ?: return
            val keys = list.map { it.uri.toString() }
            deleting += keys
            ioExecutor.execute {
                val r = Trash.put(this, tree, list) { d ->
                    if (list.size >= 20) runOnUiThread { showMoveProgress(d, list.size) }
                }
                val gone = r.moved.map { it.second.toString() }.toSet()
                runOnUiThread {
                    hideMoveProgress()
                    deleting -= keys.toSet()
                    trashCount += gone.size
                    removeLocal(list.filter { it.uri.toString() in gone })
                    after()
                    if (gone.isNotEmpty()) undoBar(listOfNotNull(host, grid to dp(110)),
                        "Přesunuto do koše" + (if (gone.size > 1) ": ${gone.size}" else "")) {
                        ioExecutor.execute {
                            val b = Trash.restore(this, tree, r.moved.map { it.first }) { d ->
                                if (gone.size >= 20) runOnUiThread { showMoveProgress(d, gone.size) }
                            }
                            runOnUiThread {
                                hideMoveProgress()
                                if (b.failed > 0) Toast.makeText(this, "Nepodařilo se vrátit: ${b.failed} – zůstává v koši", Toast.LENGTH_LONG).show()
                                b.moved.firstOrNull()?.let { m -> onBack(m.second) }
                                reload()
                                refreshPending()
                                refreshFolderCount()
                            }
                        }
                    }
                    refreshFolderCount()
                    val rest = list.filter { it.uri.toString() !in gone }
                    if (rest.isNotEmpty()) AlertDialog.Builder(this)
                        .setMessage("Do koše nejde přesunout: ${filesWord(rest.size)}. Odstranit z telefonu natrvalo?")
                        .setPositiveButton("Odstranit") { _, _ ->
                            ioExecutor.execute {
                                val done = rest.filter { runCatching { DocumentsContract.deleteDocument(contentResolver, it.uri) }.getOrDefault(false) }
                                runOnUiThread {
                                    removeLocal(done)
                                    Toast.makeText(this, "Odstraněno: ${done.size}" +
                                        (if (done.size < rest.size) ", nepodařilo se: ${rest.size - done.size}" else ""), Toast.LENGTH_SHORT).show()
                                    after()
                                }
                            }
                        }
                        .setNegativeButton("Ponechat", null)
                        .show()
                }
            }
        }

        /** Přepnout „Neodesílat“: když jsou všechny označené, zrušit označení, jinak označit. Zůstávají v galerii. */
        fun toggleSkip(list: List<SyncStore.Item>) {
            val t = target ?: return
            if (list.isEmpty()) return
            val mark = !list.all { it.skipped }
            SyncStore.setSkipped(this, t.id, list.map { it.uri }, mark)
            setSkippedLocal(list.map { it.uri.toString() }.toSet(), mark)
            refreshPending()
        }

        fun sendItems(list: List<SyncStore.Item>): Boolean {
            val t = target
            if (t == null) {
                showServerSettings()
                return false
            }
            if (list.isEmpty() || !canSend()) return false
            if (showSent) {
                // Odeslat znovu: vrátit k odeslání; co na serveru stejné už je, se přeskočí (nic se nepřepíše)
                SyncStore.unmarkSent(this, t.id, list.map { it.uri })
                SyncStore.start(this, t.id, list.map { it.uri })
                Toast.makeText(this, "Odesílá se znovu: ${list.size}", Toast.LENGTH_SHORT).show()
                reload()
                return true
            }
            list.forEach { sending += it.uri.toString() }
            if (list.any { it.skipped }) {
                SyncStore.setSkipped(this, t.id, list.filter { it.skipped }.map { it.uri }, false)
                setSkippedLocal(list.map { it.uri.toString() }.toSet(), false)
            }
            adapter.notifyDataSetChanged()
            SyncStore.start(this, t.id, list.map { it.uri })
            return true
        }

        fun toggle(key: String) {
            if (!selected.add(key)) selected.remove(key)
            updateSelBar()
            adapter.notifyDataSetChanged()
        }

        /** Prohlížení přes celou obrazovku, švihnutím další / předchozí. */
        fun openViewer(start: Int, onGallery: ((Int) -> Unit)? = null, onClose: (() -> Unit)? = null) {
            var toGallery = false
            var idx = start
            // zobrazená fotka podle klíče – po odeslání / obnovení seznamu se pozice neztratí
            var curKey: String? = items.getOrNull(start)?.uri?.toString()
            fun sync() {
                val k = curKey ?: return
                val i = items.indexOfFirst { it.uri.toString() == k }
                if (i >= 0) idx = i
            }
            val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val root = android.widget.FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
            val img = ZoomImageView(this)
            // video se přehrává přímo v náhledu; vodorovný švih = další položka
            val video = VideoPane(this, prefs)
            val vwrap = SwipeFrame(this).apply {
                addView(video, android.widget.FrameLayout.LayoutParams(-1, -1))
                visibility = View.GONE
            }
            val strip = FilmStrip(this)
            val title = TextView(this).apply {
                setTextColor(Color.WHITE); textSize = 14f
                setBackgroundResource(R.drawable.top_shade)
                setPadding(dp(16), dp(28), dp(16), dp(24))
            }
            fun vBtn(t: String) = TextView(this).apply {
                text = t; textSize = 15f; gravity = Gravity.CENTER
                maxLines = 2
                setTextColor(Color.WHITE)
                setPadding(dp(4), dp(14), dp(4), dp(14))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val vDel = vBtn("").apply { Ui.barButton(this, R.drawable.ic_trash, "Smazat") }
            val vMove = vBtn("").apply { Ui.barButton(this, R.drawable.ic_move, "Přesun") }
            val vSkip = vBtn("").apply { Ui.barButton(this, R.drawable.ic_cloud_off, "Neodesílat") }
            val vSend = vBtn("").apply { Ui.barButton(this, R.drawable.ic_cloud, if (showSent) "Odeslat znovu" else "Odeslat", ACCENT) }
            val vClose = vBtn("").apply { Ui.barButton(this, R.drawable.ic_close, "Zavřít") }
            val vShare = vBtn("").apply { Ui.barButton(this, R.drawable.ic_share, "Sdílet") }
            vShare.setOnClickListener {
                val it = items.getOrNull(idx) ?: return@setOnClickListener
                shareMedia(listOf(it.uri to it.isVideo))
            }
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(8), dp(4), dp(8), 0)
                addView(vShare)
                addView(vDel)
                addView(vMove)
                if (target != null) {
                    if (!showSent) addView(vSkip)
                    addView(vSend)
                }
                addView(vClose)
            }
            // zápatí: pás miniatur a pod ním tlačítka
            val bottom = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bottom_shade)
                // rezerva dole, kdyby se systémová lišta na chvíli ukázala
                setPadding(0, dp(24), 0, dp(56))
                addView(strip, LinearLayout.LayoutParams(-1, -2))
                addView(buttons, LinearLayout.LayoutParams(-1, -2))
            }
            root.addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(vwrap, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(title, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            // náhled otevřený z focení: vpravo nahoře přechod do Galerie na stejnou fotku
            val vGallery = TextView(this).apply {
                Ui.barButton(this, R.drawable.ic_photo, "Galerie")
                contentDescription = "Otevřít galerii"
                setPadding(dp(12), dp(8), dp(12), dp(8))
                visibility = if (onGallery != null) View.VISIBLE else View.GONE
                setOnClickListener { toGallery = true; dlg.dismiss() }
            }
            if (onGallery != null) title.setPadding(dp(16), dp(28), dp(96), dp(24))
            root.addView(vGallery, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(18), dp(8), 0)
            })
            /** Dlouhý název se vedle tlačítka Galerie zkrátí uprostřed. */
            fun shortName(prefix: String, name: String): CharSequence {
                if (onGallery == null) return name
                val w = resources.displayMetrics.widthPixels - dp(112) - title.paint.measureText(prefix)
                return android.text.TextUtils.ellipsize(name, title.paint, w.coerceAtLeast(dp(60).toFloat()), android.text.TextUtils.TruncateAt.MIDDLE)
            }
            val vSkipTag = TextView(this).apply {
                text = "NEODESÍLAT"; textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.BLACK)
                setBackgroundColor(ACCENT)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                visibility = View.GONE
            }
            root.addView(vSkipTag, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(16), dp(110), 0, 0)
            })
            root.addView(bottom, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            // podrobnosti (švihnutí nahoru): fotka se zmenší do horní části, údaje pod ní
            val details = DetailsPanel(this).apply { visibility = View.GONE }
            root.addView(details, android.widget.FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM))
            var detailsOpen = false
            var chromeWas = View.VISIBLE

            // ostré obrázky aktuální a sousedních fotek (načtené předem, aby přechod neproblikl)
            val full = android.util.LruCache<String, Bitmap>(3)
            val loading = HashSet<String>()

            fun loadFull(it: SyncStore.Item, done: (Bitmap?) -> Unit) {
                val key = it.uri.toString()
                full.get(key)?.let { b -> done(b); return }
                if (!loading.add(key)) return
                thumbExecutor.execute {
                    val b = runCatching {
                        if (it.isVideo) MediaLoader.loadVideoFrame(this, it.uri, 1600) else MediaLoader.loadImage(this, it.uri, 2048)
                    }.getOrNull()
                    runOnUiThread {
                        loading.remove(key)
                        if (b != null) full.put(key, b)
                        done(b)
                    }
                }
            }

            fun show() {
                if (items.isEmpty()) {
                    dlg.dismiss()
                    return
                }
                sync()
                idx = idx.coerceIn(0, items.size - 1)
                val it = items[idx]
                val key = it.uri.toString()
                curKey = key
                val no = "${idx + 1} / ${items.size}   ${if (it.isVideo) "▶ " else ""}"
                title.text = "$no${shortName(no, it.name)}\n" +
                    listOf(groupOf(it).ifEmpty { "hlavní složka" }, fmtSize(it.size)).joinToString(" · ") +
                    (if (key in sending) " · čeká na odeslání" else "")
                vSkipTag.visibility = if (it.skipped) View.VISIBLE else View.GONE
                // přepínač: bílé „Odeslat“ = půjde na server, žluté „Neodesílat“ = zůstane jen v telefonu
                // žlutá = označeno Neodesílat
                Ui.barButton(vSkip, R.drawable.ic_cloud_off, "Neodesílat", if (it.skipped) ACCENT else Color.WHITE)
                // video: přehrávač (čeká na ▶), jinak zastavit
                if (it.isVideo) {
                    vwrap.visibility = View.VISIBLE
                    video.setVideo(it.uri, autoplay = false)
                } else {
                    video.stop()
                    vwrap.visibility = View.GONE
                }
                // pás miniatur
                if (strip.count != items.size) strip.setCount(items.size) { i -> items.getOrNull(i)?.isVideo == true }
                strip.select(idx)
                val ready = full.get(key)
                if (ready != null) {
                    img.setImageBitmap(ready)                 // předem načtené – hned ostré
                } else {
                    // jinak náhled (když je) a ostrý obrázek, jakmile se načte; bez náhledu zůstane předchozí obraz
                    thumbs.get(key)?.let { t -> img.setImageBitmap(t) }
                    loadFull(it) { b ->
                        if (b != null && items.getOrNull(idx)?.uri?.toString() == key) img.setImageBitmap(b)
                    }
                }
                // připravit sousední fotky
                items.getOrNull(idx + 1)?.let { n -> loadFull(n) {} }
                items.getOrNull(idx - 1)?.let { p -> loadFull(p) {} }
                if (detailsOpen) {
                    vSkipTag.visibility = View.GONE
                    val folder = listOf(treeDir()?.name ?: "", it.dir).filter { p -> p.isNotEmpty() }.joinToString("/")
                    details.bind(it.uri, it.name, folder, it.size, it.modified, it.isVideo, thumbs.get(key) ?: full.get(key))
                }
            }

            /** Výška panelu a volné místo pro fotku nad ním (i po otočení telefonu). */
            fun layoutDetails() {
                val free = root.height - root.paddingTop - root.paddingBottom
                if (free <= 0) return
                val h = if (detailsOpen) (free * 0.58f).toInt() else 0
                for (v in listOf<View>(img, vwrap)) {
                    val lp = v.layoutParams as android.widget.FrameLayout.LayoutParams
                    if (lp.bottomMargin != h) { lp.bottomMargin = h; v.layoutParams = lp }
                }
                if (detailsOpen && details.layoutParams.height != h) {
                    details.layoutParams = details.layoutParams.apply { height = h }
                }
            }

            fun setDetails(open: Boolean) {
                if (open == detailsOpen || items.isEmpty()) return
                detailsOpen = open
                details.animate().cancel()
                if (open) {
                    chromeWas = bottom.visibility
                    bottom.visibility = View.GONE
                    title.visibility = View.GONE
                    vGallery.visibility = View.GONE
                    vwrap.setPadding(0, 0, 0, 0)
                    layoutDetails()
                    details.visibility = View.VISIBLE
                    details.translationY = details.layoutParams.height.toFloat()
                    details.animate().translationY(0f).setDuration(220).start()
                } else {
                    layoutDetails()
                    bottom.visibility = chromeWas
                    title.visibility = chromeWas
                    if (onGallery != null) vGallery.visibility = chromeWas
                    vwrap.setPadding(0, 0, 0, if (chromeWas == View.VISIBLE) bottom.height else 0)
                    details.animate().translationY(details.height.toFloat()).setDuration(180)
                        .withEndAction { details.visibility = View.GONE }.start()
                }
                show()
            }

            /** Uloží úpravy z Podrobností; stav odeslání přejde na přejmenovaný soubor. */
            fun saveDetails(info: MediaInfo, ch: MediaChange) {
                val oldKey = info.uri.toString()
                if (oldKey in sending) {
                    Toast.makeText(this, "Soubor se právě odesílá – uprav ho až potom", Toast.LENGTH_SHORT).show()
                    return
                }
                val sent = SyncStore.isSentAnywhere(this, info.uri)
                video.stop()
                ioExecutor.execute {
                    val r = runCatching { MediaDetails.apply(this, info, ch) }
                    r.getOrNull()?.let { n -> if (n != info.uri) SyncStore.moveState(this, info.uri, n) }
                    runOnUiThread {
                        val uri = r.getOrNull()
                        Toast.makeText(
                            this,
                            if (uri == null) "Nepodařilo se: ${r.exceptionOrNull()?.message}"
                            else "Uloženo" + (if (sent) "\nNa serveru zůstává původní verze." else ""),
                            Toast.LENGTH_LONG
                        ).show()
                        if (uri != null && curKey == oldKey) curKey = uri.toString()
                        full.remove(oldKey)
                        details.invalidateInfo()
                        reload()
                        refreshPending()
                    }
                }
            }

            details.onClose = { setDetails(false) }
            details.onAllow = { requestMediaPerm { details.invalidateInfo(); if (dlg.isShowing) show() } }
            details.onEdit = { info -> DetailsEditor.open(this, info) { ch -> saveDetails(info, ch) } }
            title.setOnClickListener { setDetails(true) }
            root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) root.post { layoutDetails() }
            }

            img.onSwipe = { d ->
                sync()
                val n = idx + d
                if (n in items.indices) { idx = n; curKey = items[n].uri.toString(); show() }
            }
            img.canSwipe = { d -> sync(); (idx + d) in items.indices }
            img.onVertical = { up -> setDetails(up) }
            vwrap.onVertical = img.onVertical
            img.onTap = {
                val doc = items.getOrNull(idx)?.uri?.takeIf { MediaLoader.isPdf(it) }
                if (detailsOpen) setDetails(false)
                else if (doc != null) runCatching {
                    // v náhledu je jen první strana, celý dokument ukáže prohlížeč PDF
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(doc, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.onFailure { Toast.makeText(this, "V telefonu není prohlížeč PDF", Toast.LENGTH_SHORT).show() }
                else {
                val v = if (bottom.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                bottom.visibility = v
                title.visibility = v
                if (onGallery != null) vGallery.visibility = v
                }
            }
            vwrap.onSwipe = img.onSwipe
            vwrap.canSwipe = img.canSwipe
            // ovládání videa nad zápatím (posuvník nepřekrývají tlačítka)
            bottom.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val pad = if (v.visibility == View.VISIBLE) v.height else 0
                if (vwrap.paddingBottom != pad) vwrap.setPadding(0, 0, 0, pad)
            }
            video.onError = { msg ->
                val it = items.getOrNull(idx)
                if (it != null) AlertDialog.Builder(this)
                    .setTitle("Video nejde přehrát")
                    .setMessage(msg)
                    .setPositiveButton("Otevřít v…") { _, _ ->
                        runCatching {
                            startActivity(Intent.createChooser(
                                Intent(Intent.ACTION_VIEW).setDataAndType(it.uri, "video/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Otevřít v…"))
                        }
                    }
                    .setNegativeButton("Zavřít", null)
                    .show()
            }
            strip.onPick = { i ->
                if (i in items.indices) { idx = i; curKey = items[i].uri.toString(); show() }
            }
            strip.bind = { i, iv ->
                val it = items.getOrNull(i)
                if (it != null) {
                    val k = it.uri.toString()
                    val c = thumbs.get(k)
                    if (c != null) iv.setImageBitmap(c)
                    else thumbExecutor.execute {
                        val b = runCatching { MediaLoader.loadThumb(this, it.uri, it.isVideo, thumbPx) }.getOrNull()
                        runOnUiThread { if (b != null) { thumbs.put(k, b); iv.setImageBitmap(b) } }
                    }
                }
            }
            vDel.setOnClickListener {
                val it = items.getOrNull(idx) ?: return@setOnClickListener
                // „Vrátit“ nad zápatím; po vrácení se ukáže zase ta samá fotka
                deleteItems(listOf(it), root to (if (bottom.visibility == View.VISIBLE) bottom.height else dp(56)),
                    onBack = { u -> curKey = u.toString() }) { if (dlg.isShowing) show() }
            }
            vSkip.setOnClickListener {
                val it = items.getOrNull(idx) ?: return@setOnClickListener
                toggleSkip(listOf(it))
                show()
            }
            vMove.setOnClickListener {
                val it = items.getOrNull(idx) ?: return@setOnClickListener
                moveItems(listOf(it)) { show() }
            }
            vSend.setOnClickListener {
                val it = items.getOrNull(idx) ?: return@setOnClickListener
                sync()
                // další fotka (nebo předchozí, když byla poslední) – na ni se přeskočí
                val next = items.getOrNull(idx + 1) ?: items.getOrNull(idx - 1)
                if (sendItems(listOf(it))) {
                    Toast.makeText(this, "Odesílá se: ${it.name}", Toast.LENGTH_SHORT).show()
                    if (next != null) curKey = next.uri.toString()
                    show()
                }
            }
            vClose.setOnClickListener { dlg.dismiss() }

            dlg.setContentView(root)
            // Zpět nejdřív zavře podrobnosti
            dlg.setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_BACK && detailsOpen) {
                    if (ev.action == KeyEvent.ACTION_UP) setDetails(false)
                    true
                } else false
            }
            viewerRefresh = { if (dlg.isShowing) show() }
            dlg.setOnDismissListener {
                viewerRefresh = null
                details.release()
                video.release()
                viewerRotation(false)
                if (toGallery && onGallery != null) {
                    sync()
                    onGallery(idx)
                } else onClose?.invoke()
            }
            dlg.show()
            viewerRotation(true)
            // jako hlavní obrazovka: navigační lišta vidět, stavový řádek skrytý
            dlg.window?.let { w -> keepNavBar(w, root) }
            show()
        }

        adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int): Any = items[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val cellView: View
                val h: Holder
                if (convertView == null) {
                    val frame = SquareFrame(this@MainActivity).apply {
                        setBackgroundColor(0xFF333333.toInt())
                        Ui.clipRound(this, 12)
                    }
                    val img = android.widget.ImageView(this@MainActivity).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    }
                    val badge = TextView(this@MainActivity).apply {
                        textSize = 11f; setTextColor(Color.WHITE)
                        setBackgroundResource(R.drawable.pill)
                        setPadding(dp(6), dp(1), dp(6), dp(1))
                    }
                    val check = TextView(this@MainActivity).apply {
                        textSize = 15f; gravity = Gravity.CENTER
                        setTextColor(Color.WHITE)
                    }
                    val status = TextView(this@MainActivity).apply {
                        textSize = 13f; gravity = Gravity.CENTER
                        setTextColor(ACCENT)
                        setBackgroundColor(0x88000000.toInt())
                    }
                    val bar = android.widget.ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                    }
                    frame.addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
                    frame.addView(status, android.widget.FrameLayout.LayoutParams(-1, -1))
                    frame.addView(badge, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                        setMargins(dp(4), 0, 0, dp(6))
                    })
                    frame.addView(check, android.widget.FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply {
                        setMargins(0, dp(4), dp(4), 0)
                    })
                    frame.addView(bar, android.widget.FrameLayout.LayoutParams(-1, dp(6), Gravity.BOTTOM))
                    val skipTag = TextView(this@MainActivity).apply {
                        text = "NEODESÍLAT"; textSize = 10f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.BLACK)
                        setBackgroundColor(ACCENT)
                        setPadding(dp(4), dp(1), dp(4), dp(1))
                    }
                    frame.addView(skipTag, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                        setMargins(dp(4), dp(4), 0, 0)
                    })
                    h = Holder(img, badge, check, status, bar, skipTag)
                    frame.tag = h
                    cellView = frame
                } else {
                    cellView = convertView
                    h = cellView.tag as Holder
                }

                val item = items[position]
                val key = item.uri.toString()
                h.key = key

                // video: ▶ a délka
                if (item.isVideo) {
                    val d = durations[key]
                    h.badge.text = if (d != null && d > 0) "▶ " + fmtDuration(d * 1_000_000L) else "▶"
                    h.badge.visibility = View.VISIBLE
                } else h.badge.visibility = View.GONE

                // výběr
                val isSel = key in selected
                h.check.visibility = if (selecting) View.VISIBLE else View.GONE
                h.check.text = if (isSel) "✓" else ""
                h.check.setBackgroundResource(if (isSel) R.drawable.check_on else R.drawable.check_off)
                h.img.alpha = when {
                    selecting && !isSel -> 0.6f
                    item.skipped -> 0.55f
                    else -> 1f
                }
                if (showSent) {
                    h.skipTag.text = "ODESLÁNO"
                    h.skipTag.setTextColor(Color.WHITE)
                    h.skipTag.setBackgroundColor(0xFF2E7D32.toInt())
                    h.skipTag.visibility = View.VISIBLE
                } else {
                    h.skipTag.text = "NEODESÍLAT"
                    h.skipTag.setTextColor(Color.BLACK)
                    h.skipTag.setBackgroundColor(ACCENT)
                    h.skipTag.visibility = if (item.skipped) View.VISIBLE else View.GONE
                }

                // odesílání
                val pr = SyncStore.progress.value?.takeIf { it.uri == key }
                when {
                    pr != null -> {
                        h.status.visibility = View.VISIBLE
                        h.status.text = "${pr.pct} %" + (if (pr.speed.isNotEmpty()) "\n${pr.speed}" else "")
                        h.bar.visibility = View.VISIBLE
                        h.bar.progress = pr.pct
                    }
                    key in sending -> {
                        h.status.visibility = View.VISIBLE
                        h.status.text = "čeká…"
                        h.bar.visibility = View.GONE
                    }
                    else -> {
                        h.status.visibility = View.GONE
                        h.bar.visibility = View.GONE
                    }
                }

                // náhled
                val cached = thumbs.get(key)
                h.img.setImageBitmap(cached)
                if (cached == null) {
                    thumbExecutor.execute {
                        val bmp = runCatching { MediaLoader.loadThumb(this@MainActivity, item.uri, item.isVideo, thumbPx) }.getOrNull()
                        val dur = if (item.isVideo && durations[key] == null) MediaLoader.videoDuration(this@MainActivity, item.uri) else null
                        runOnUiThread {
                            if (dur != null) durations[key] = dur
                            if (bmp != null) thumbs.put(key, bmp)
                            if (h.key == key) {
                                if (bmp != null) h.img.setImageBitmap(bmp)
                                if (dur != null && dur > 0) h.badge.text = "▶ " + fmtDuration(dur * 1_000_000L)
                            }
                        }
                    }
                }
                return cellView
            }
        }
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, pos, _ ->
            val it = items.getOrNull(pos) ?: return@setOnItemClickListener
            if (selecting) toggle(it.uri.toString()) else openViewer(pos)
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            val it = items.getOrNull(pos) ?: return@setOnItemLongClickListener true
            selecting = true
            toggle(it.uri.toString())
            true
        }

        btnAll.setOnClickListener {
            if (selected.size == items.size) selected.clear() else items.forEach { selected += it.uri.toString() }
            if (selected.isNotEmpty()) selecting = true
            updateSelBar()
            adapter.notifyDataSetChanged()
        }
        btnDel.setOnClickListener { deleteItems(items.filter { it.uri.toString() in selected }) }
        btnShare.setOnClickListener { shareMedia(items.filter { it.uri.toString() in selected }.map { it.uri to it.isVideo }) }
        btnMove.setOnClickListener { moveItems(items.filter { it.uri.toString() in selected }) }
        btnSkip.setOnClickListener { toggleSkip(items.filter { it.uri.toString() in selected }) }
        btnSendSel.setOnClickListener {
            if (sendItems(items.filter { it.uri.toString() in selected })) {
                selected.clear()
                updateSelBar()
                adapter.notifyDataSetChanged()
            }
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (profiles.size > 1) {
            // výběr cílového serveru
            val pick = Spinner(this).apply {
                this.adapter = ArrayAdapter(
                    this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    profiles.map { "Cíl: " + it.title + " (" + it.proto.name + ")" }
                )
                setSelection(profiles.indexOfFirst { it.id == target?.id }.coerceAtLeast(0))
                setPadding(dp(16), dp(4), dp(16), 0)
                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        val t = profiles[pos]
                        if (t.id == target?.id) return
                        target = t
                        ServerSettings.setActive(this@MainActivity, t.id)
                        sending.clear()
                        selected.clear()
                        dirFilter = null
                        header.text = "Načítám…"; emptyText.text = "Načítám…"
                        reload()
                        refreshPending()
                    }
                    override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
                }
            }
            box.addView(pick)
        }
        box.addView(header)
        box.addView(hint)
        box.addView(progress)
        box.addView(overallBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10)).apply {
            marginStart = dp(24); marginEnd = dp(24); bottomMargin = dp(6)
        })
        box.addView(LinearLayout(this).apply {
            setPadding(dp(16), dp(4), dp(16), dp(4))
            addView(moreRow, LinearLayout.LayoutParams(-1, -2))
        })
        if (target != null) box.addView(tabWrap)
        box.addView(chipScroll)
        box.addView(selBar)
        // mřížka využije většinu výšky okna
        val gridH = (resources.displayMetrics.heightPixels * 0.55f).toInt().coerceAtLeast(dp(300))
        box.addView(android.widget.FrameLayout(this).apply {
            addView(grid, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(emptyText, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, gridH))
        grid.emptyView = emptyText

        val obsChanged = androidx.lifecycle.Observer<Int> { reload() }
        lateinit var obsRunning: androidx.lifecycle.Observer<Boolean>
        val obsStatus = androidx.lifecycle.Observer<String?> { msg ->
            // během přenosu ukazuje stav celkový průběh, hláška jen na konci
            if (SyncStore.progress.value != null && msg != null && !msg.startsWith("✔") && !msg.startsWith("✘")) return@Observer
            if (!msg.isNullOrEmpty() && (SyncStore.running.value == true || msg.startsWith("✔") || msg.startsWith("✘") || msg.startsWith("Odesílání zastaveno"))) {
                progress.text = msg
                progress.visibility = View.VISIBLE
            }
        }
        val obsProgress = androidx.lifecycle.Observer<SyncStore.Progress?> { pr ->
            if (pr == null) {
                overallBar.visibility = View.GONE
            } else {
                overallBar.visibility = View.VISIBLE
                overallBar.progress = pr.overallPct
                progress.text = "Odesílám ${pr.index}/${pr.total} · celkem ${pr.overallPct} %" +
                    (if (pr.speed.isNotEmpty()) " · ${pr.speed}" else "")
                progress.visibility = View.VISIBLE
            }
            adapter.notifyDataSetChanged()
        }

        val dlg = AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Galerie"))
            .setView(box)
            .setPositiveButton(if (target == null) "Nastavit server…" else "Odeslat vše", null)
            .show()
            .pauseCamera {
                SyncStore.changed.removeObserver(obsChanged)
                SyncStore.running.removeObserver(obsRunning)
                SyncStore.status.removeObserver(obsStatus)
                SyncStore.progress.removeObserver(obsProgress)
            }

        val mainBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        Ui.filled(mainBtn)
        mainBtnRef = mainBtn
        mainBtn.setOnClickListener {
            if (target == null) {
                dlg.dismiss()
                showServerSettings()
                return@setOnClickListener
            }
            if (SyncStore.running.value == true) {
                SyncStore.stop(this)
                return@setOnClickListener
            }
            if (selecting && selected.isNotEmpty()) {
                // jen vybrané (Neodesílat se přeskočí, v Odeslaných = odeslat znovu)
                val sel = items.filter { it.uri.toString() in selected && (showSent || !it.skipped) }
                if (sel.isEmpty()) {
                    Toast.makeText(this, "Vybrané fotky jsou označené Neodesílat", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (sendItems(sel)) {
                    selected.clear()
                    updateSelBar()
                    adapter.notifyDataSetChanged()
                }
                return@setOnClickListener
            }
            if (showSent) {
                val t = target!!
                if (items.isEmpty() || !canSend()) return@setOnClickListener
                val list = items.toList()
                var stop = false
                val msg = TextView(this).apply { setPadding(dp(24), dp(12), dp(24), 0); text = "Připojuji…" }
                val pd = AlertDialog.Builder(this)
                    .setTitle("Kontrola serveru")
                    .setView(msg)
                    .setNegativeButton("Zastavit") { _, _ -> stop = true; Transfer.abort() }
                    .setCancelable(false)
                    .show()
                ioExecutor.execute {
                    val res = runCatching {
                        SyncStore.checkServer(this, t, list, { d, n ->
                            runOnUiThread { msg.text = "Zkontrolováno $d / $n (${d * 100 / n.coerceAtLeast(1)} %)" }
                        }) { stop }
                    }
                    runOnUiThread {
                        pd.dismiss()
                        val text = res.fold(
                            { m -> if (m == 0) "Všechny odeslané fotky na serveru jsou. 👍" else "Na serveru chybí $m → vráceno k odeslání" },
                            { e -> if (stop) "Kontrola zastavena" else "Kontrola selhala: ${e.message ?: e.javaClass.simpleName}" }
                        )
                        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                        reload()
                        refreshPending()
                    }
                }
                return@setOnClickListener
            }
            val toSend = items.filter { !it.skipped }
            if (toSend.isEmpty()) {
                Toast.makeText(this, "Nic k odeslání – všechny fotky jsou označené Neodesílat", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sendItems(toSend)
        }
        updateMainBtn()
        fun switchTab(sent: Boolean) {
            if (showSent == sent) return
            showSent = sent
            selected.clear()
            selecting = false
            dirFilter = null
            styleTabs()
            header.text = "Načítám…"; emptyText.text = "Načítám…"
            reload()
        }
        tabTodo.setOnClickListener { switchTab(false) }
        tabSent.setOnClickListener { switchTab(true) }
        moreRow.setOnClickListener {
            val rows = mutableListOf<MenuRow>()
            if (moveInSupported()) rows += MenuRow(R.drawable.ic_move_in, "Přesunout sem", "Z Fotoaparátu, Stažených a dalších složek") { openMoveIn { reload() } }
            target?.let { t -> rows += MenuRow(R.drawable.ic_server, "Procházet server", "") { showServerBrowser(t) { dlg.dismiss() } } }
            if (target != null && prefs.contains(UploadWorker.LAST_RESULT)) rows += MenuRow(R.drawable.ic_report, "Poslední odeslání", "") { showLastUpload() }
            rows += MenuRow(R.drawable.ic_bin, if (trashCount > 0) "Koš ($trashCount)" else "Koš", "Smazané zůstávají ${Trash.KEEP_DAYS} dní") { showTrash { reload() } }
            dropMenu(moreRow, rows)
        }

        obsRunning = androidx.lifecycle.Observer { busy ->
            updateMainBtn()
            if (busy != true && sending.isNotEmpty()) {
                sending.clear()
                adapter.notifyDataSetChanged()
            }
            updateHeader()
        }

        // obnovovat seznam a stav během odesílání
        SyncStore.changed.observe(this, obsChanged)
        SyncStore.running.observe(this, obsRunning)
        SyncStore.status.observe(this, obsStatus)
        SyncStore.progress.observe(this, obsProgress)
        if (direct) {
            // okno Galerie zůstane skryté pod náhledem; zavření náhledu = zpět ke kameře
            dlg.window?.decorView?.alpha = 0f
            dlg.window?.setDimAmount(0f)
            reload {
                fun reveal() {
                    dlg.window?.decorView?.alpha = 1f
                    dlg.window?.setDimAmount(0.6f)
                }
                if (items.isEmpty()) reveal()   // nic neodeslaného → běžná Galerie
                else openViewer(0, onGallery = { pos -> reveal(); grid.setSelection(pos) }) { if (dlg.isShowing) dlg.dismiss() }
            }
        } else reload()
    }

    private fun updateCount() {
        val p = pending.get()
        val shots = if (folderPhotos >= 0) folderPhotos else this.shots
        val videos = if (folderPhotos >= 0) folderVideos else this.videos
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
        // ☁ n = k odeslání (jen když je nastavený server a něco čeká)
        val toSend = SyncStore.pending.value ?: 0
        if (serverReady && toSend > 0) t += " · ☁ $toSend"
        if (p > 0) t += " · ukládám $p"
        countText.text = Ui.inline(countText, t)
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

    // ---------- nastavení: kategorie ----------

    private fun versionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun summaryStorage(): String {
        val sub = subName()
        val folder = treeDir()?.name ?: "složka nevybraná"
        return folder + (if (sub.isNotEmpty()) " / $sub" else "") +
            " · ${prefs.getString(KEY_PREFIX, "foto")!!.ifBlank { "foto" }}_…, ${prefs.getString(KEY_PREFIX_VIDEO, "video")!!.ifBlank { "video" }}_…"
    }

    /** Vazba složka v telefonu → aktivní server. */
    private fun summaryServers(): String {
        val a = ServerSettings.active(this)?.takeIf { it.isValid } ?: return "Nenastaven – fotky zůstávají jen v telefonu"
        val count = ServerSettings.all(this).size
        val folder = treeDir()?.name ?: "?"
        return "${a.title} (${a.proto.name}) · $folder/… → ${a.display.trimEnd('/', '\\')}/…" +
            (if (count > 1) " · celkem $count servery" else "")
    }

    private fun summaryPhoto(): String {
        val res = listOf("max. rozlišení", "~4 MPx", "~2 MPx")[prefs.getInt(KEY_PHOTO_RES, 0).coerceIn(0, 2)]
        return "$res · JPEG ${prefs.getInt(KEY_JPEG, 95)} %" + if (prefs.getBoolean(KEY_FAST, true)) " · rychlé focení" else " · vyšší kvalita"
    }

    private fun summaryVideo(): String {
        val q = listOf("4K", "Full HD", "HD", "SD")[prefs.getInt(KEY_VIDEO_Q, 1).coerceIn(0, 3)]
        return "$q · ${prefs.getInt(KEY_FPS, 30)} fps" +
            (if (prefs.getBoolean(KEY_STAB, true) && caps?.stabilization != false) " · stabilizace" else "") +
            (if (prefs.getBoolean(KEY_AUDIO, true)) " · se zvukem" else " · bez zvuku")
    }

    private fun summaryControls(): String {
        val hold = if (prefs.getInt(KEY_HOLD, HOLD_VIDEO) == HOLD_BURST) "sériové snímky" else "rychlé video"
        return "Podržení spouště: $hold" + if (prefs.getBoolean(KEY_VIBRATE, true)) " · vibrace" else ""
    }

    private fun summaryDisplay(): String {
        val l = mutableListOf<String>()
        if (prefs.getBoolean(KEY_GRID, false)) l += "mřížka"
        if (prefs.getBoolean(KEY_LEVEL, false)) l += "vodováha"
        return if (l.isEmpty()) "Mřížka a vodováha vypnuté" else l.joinToString(" · ").replaceFirstChar { it.uppercase() }
    }

    /** Hlavní nastavení: seznam kategorií se souhrnem, ťuknutím se otevře kategorie. */
    private fun showSettings() {
        if (recording != null) return
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }
        val sums = mutableListOf<Pair<TextView, () -> String>>()
        fun row(icon: Int, title: String, summary: () -> String, open: () -> Unit) {
            val (r, sum) = Ui.card(this, icon, title, null)
            sum.text = summary()
            sums += sum to summary
            r.setOnClickListener { open() }
            list.addView(r)
        }
        fun switchRow(icon: Int, title: String, key: String, onChange: (Boolean) -> Unit) {
            val sw = android.widget.Switch(this).apply { isChecked = prefs.getBoolean(key, false) }
            val (r, sum) = Ui.card(this, icon, title, sw)
            sum.visibility = View.GONE
            sw.setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(key, on).apply()
                onChange(on)
            }
            r.setOnClickListener { sw.toggle() }
            list.addView(r)
        }
        val refresh: () -> Unit = { sums.forEach { (tv, f) -> tv.text = f() } }
        row(R.drawable.ic_folder, "Ukládání", ::summaryStorage) { showStorageSettings(refresh) }
        row(R.drawable.ic_server, "Servery", ::summaryServers) { showServerSettings() }
        row(R.drawable.ic_camera, "Fotky", ::summaryPhoto) { showPhotoSettings(refresh) }
        row(R.drawable.ic_video, "Video", ::summaryVideo) { showVideoSettings(refresh) }
        row(R.drawable.ic_hand, "Ovládání", ::summaryControls) { showControlSettings(refresh) }
        list.addView(Ui.section(this, "Rychlé volby"))
        switchRow(R.drawable.ic_grid, "Mřížka", KEY_GRID) { updateTopBar() }
        switchRow(R.drawable.ic_level, "Vodováha", KEY_LEVEL) { on -> if (on) level.start() else level.stop() }
        list.addView(Ui.section(this, "Další"))
        switchRow(R.drawable.ic_cloud, "Odesílat automaticky při nabíjení na Wi-Fi", KEY_AUTO_UPLOAD) { on ->
            SyncStore.scheduleAuto(this, on)
            if (on) Toast.makeText(this, "Neodeslané fotky se odešlou samy, když bude telefon na nabíječce a na Wi-Fi.", Toast.LENGTH_LONG).show()
        }
        gpsSwitchRow(list)
        // videa ze serveru: ve výchozím stavu jen přes Wi-Fi (šetří data)
        switchRow(R.drawable.ic_video, "Přehrávat videa ze serveru i přes mobilní data", KEY_REMOTE_VIDEO_DATA) { }
        row(R.drawable.ic_transfer, "Přenést nastavení", { "Do souboru a z něj – pro druhý telefon (bez hesel)" }) { showTransferSettings() }
        list.addView(Ui.section(this, "Aplikace"))
        row(R.drawable.ic_info, "O aplikaci", { "Foto do složky ${versionName()} · aktualizace" }) { showAbout() }

        val dlg = AlertDialog.Builder(this)
            .setCustomTitle(xTitle("Nastavení"))
            .setView(ScrollView(this).apply { addView(list) })
            .show()
            .pauseCamera()
        // po návratu z kategorie nebo serverů obnovit souhrny
        dlg.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { focus -> if (focus) refresh() }
    }

    /** Okno jedné kategorie: změny se uloží při zavření. */
    private fun categoryDialog(title: String, onClosed: () -> Unit, build: (LinearLayout) -> (() -> Unit)) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val save = build(box)
        AlertDialog.Builder(this)
            .setCustomTitle(xTitle(title))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Hotovo", null)
            .show()
            .pauseCamera {
                save()
                onClosed()
            }
    }

    private fun sLabel(t: String) = TextView(this).apply { text = t; setPadding(0, dp(14), 0, 0) }
    private fun sNote(t: String) = TextView(this).apply { text = t; textSize = 12f; alpha = 0.7f; setPadding(0, dp(4), 0, 0) }
    private fun sSpinner(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(sel.coerceIn(0, items.size - 1))
    }
    private fun sCheck(t: String, on: Boolean) = CheckBox(this).apply { text = Ui.inline(this, t); isChecked = on }

    private fun showStorageSettings(onClosed: () -> Unit) = categoryDialog("Ukládání", onClosed) { box ->
        val folderInfo = sNote("Složka v telefonu: " + (treeDir()?.name ?: "nevybraná"))
        val folderBtn = Button(this).apply {
            text = "Změnit složku…"
            setOnClickListener { pickFolder.launch(treeUri()) }
        }
        val sub = EditText(this).apply {
            setText(prefs.getString(KEY_SUB, "")); hint = "např. Zakázka 1234 (prázdné = žádná)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val byDate = sCheck("Podsložka podle data (" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ")",
            prefs.getBoolean(KEY_BY_DATE, false))
        val prefix = EditText(this).apply {
            setText(prefs.getString(KEY_PREFIX, "foto")); hint = "foto"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val prefixVideo = EditText(this).apply {
            setText(prefs.getString(KEY_PREFIX_VIDEO, "video")); hint = "video"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        box.addView(folderInfo)
        box.addView(folderBtn)
        box.addView(sLabel("Podsložka"))
        box.addView(sub)
        box.addView(byDate)
        box.addView(sNote("Na server se fotky posílají bez složek podle data (lze změnit u serveru). Podsložku rychle přepneš ťuknutím na název složky nahoře."))
        val subInName = sCheck("Přidat podsložku na začátek názvu souboru (např. Zakázka_1234_foto_…)", prefs.getBoolean(KEY_SUB_IN_NAME, false))
        box.addView(subInName)
        box.addView(sLabel("Začátek názvu fotek"))
        box.addView(prefix)
        box.addView(sLabel("Začátek názvu videí"))
        box.addView(prefixVideo)
        val save: () -> Unit = {
            setSub(sub.text.toString())
            prefs.edit()
                .putBoolean(KEY_SUB_IN_NAME, subInName.isChecked)
                .putBoolean(KEY_BY_DATE, byDate.isChecked)
                .putString(KEY_PREFIX, prefix.text.toString().trim())
                .putString(KEY_PREFIX_VIDEO, prefixVideo.text.toString().trim())
                .apply()
            subDirCache.clear()
            updateFolderLabel()
            refreshPending()
        }
        save
    }

    private fun showPhotoSettings(onClosed: () -> Unit) = categoryDialog("Fotky", onClosed) { box ->
        val photoRes = sSpinner(listOf("Maximální", "Střední (~4 MPx)", "Nízká (~2 MPx)"), prefs.getInt(KEY_PHOTO_RES, 0))
        val jpegValues = listOf(100, 95, 90, 85, 75)
        val jpeg = sSpinner(
            listOf("100 % (nejlepší, největší soubory)", "95 %", "90 %", "85 %", "75 % (nejmenší soubory)"),
            jpegValues.indexOf(prefs.getInt(KEY_JPEG, 95)).let { if (it < 0) 1 else it }
        )
        val fast = sSpinner(listOf("Rychlost (kratší prodleva)", "Kvalita (pomalejší)"), if (prefs.getBoolean(KEY_FAST, true)) 0 else 1)
        val selfie = sCheck("Selfie uložit tak, jak je vidět v náhledu", prefs.getBoolean(KEY_SELFIE, false))
        box.addView(sLabel("Rozlišení"))
        box.addView(photoRes)
        box.addView(sLabel("Kvalita JPEG"))
        box.addView(jpeg)
        box.addView(sLabel("Priorita focení"))
        box.addView(fast)
        if (bokehAvailable) {
            box.addView(sLabel("Portrét"))
            box.addView(sNote("Rozmazání pozadí dělá fotoaparát telefonu. " + when (prefs.getInt(KEY_STRENGTH_INFO, 0)) {
                1 -> "Intenzitu jde nastavit pravítkem v režimu PORTRÉT."
                2 -> "Nastavení intenzity telefon aplikacím nepovoluje, pravítko se proto neukazuje."
                else -> "Jestli jde nastavit intenzita, se zjistí po zapnutí režimu PORTRÉT."
            }))
        } else {
            box.addView(sLabel("Portrét"))
            box.addView(sNote("Pozadí rozmazává aplikace, intenzita se nastavuje pravítkem v režimu PORTRÉT."))
        }
        box.addView(sLabel("Přední kamera"))
        box.addView(selfie)
        val save: () -> Unit = {
            prefs.edit()
                .putInt(KEY_PHOTO_RES, photoRes.selectedItemPosition)
                .putInt(KEY_JPEG, jpegValues[jpeg.selectedItemPosition])
                .putBoolean(KEY_FAST, fast.selectedItemPosition == 0)
                .putBoolean(KEY_SELFIE, selfie.isChecked)
                .apply()
        }
        save
    }

    private fun showVideoSettings(onClosed: () -> Unit) = categoryDialog("Video", onClosed) { box ->
        val videoQ = sSpinner(listOf("4K (UHD 2160p)", "Full HD 1080p", "HD 720p", "SD 480p"), prefs.getInt(KEY_VIDEO_Q, 1))
        // snímková frekvence jen z těch, které kamera umí (zjištěno při posledním spuštění)
        val fpsValues = (caps?.fps?.takeIf { it.isNotEmpty() } ?: listOf(30))
        val fps = sSpinner(fpsValues.map { "$it fps" },
            fpsValues.indexOf(prefs.getInt(KEY_FPS, 30)).let { if (it < 0) fpsValues.indexOf(30).coerceAtLeast(0) else it })
        val stab = sCheck(
            if (caps?.stabilization == false) "Stabilizace (telefon nepodporuje)" else "Stabilizace",
            prefs.getBoolean(KEY_STAB, true)
        ).apply { isEnabled = caps?.stabilization != false }
        val audio = sCheck("Nahrávat zvuk", prefs.getBoolean(KEY_AUDIO, true))
        val zoomSpeed = sSpinner(listOf("Pomalý", "Střední", "Rychlý"), prefs.getInt(KEY_ZOOM_SPEED, 1))
        box.addView(sLabel("Kvalita"))
        box.addView(videoQ)
        box.addView(sNote("Když ji telefon neumí, použije se nejbližší nižší."))
        box.addView(sLabel("Snímková frekvence"))
        box.addView(fps)
        box.addView(stab)
        box.addView(audio)
        box.addView(sLabel("Rychlost přechodu na předvolbu zoomu (video)"))
        box.addView(zoomSpeed)
        val dimMin = listOf(0, 1, 2, 5, 10)
        val dim = sSpinner(listOf("Vypnuto", "Po 1 minutě", "Po 2 minutách", "Po 5 minutách", "Po 10 minutách"),
            dimMin.indexOf(prefs.getInt(KEY_DIM, 0)).coerceAtLeast(0))
        box.addView(sLabel("Ztmavit displej při nahrávání"))
        box.addView(dim)
        box.addView(sNote("Šetří baterii, nahrávání běží dál. První ťuknutí displej jen rozsvítí."))
        val save: () -> Unit = {
            prefs.edit()
                .putInt(KEY_VIDEO_Q, videoQ.selectedItemPosition)
                .putInt(KEY_FPS, fpsValues[fps.selectedItemPosition.coerceIn(0, fpsValues.size - 1)])
                .putBoolean(KEY_STAB, stab.isChecked)
                .putBoolean(KEY_AUDIO, audio.isChecked)
                .putInt(KEY_ZOOM_SPEED, zoomSpeed.selectedItemPosition)
                .putInt(KEY_DIM, dimMin[dim.selectedItemPosition.coerceIn(0, 4)])
                .apply()
            if (mode == Mode.VIDEO && audio.isChecked &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) askAudio.launch(Manifest.permission.RECORD_AUDIO)
        }
        save
    }

    private fun showControlSettings(onClosed: () -> Unit) = categoryDialog("Ovládání", onClosed) { box ->
        val hold = sSpinner(listOf("Rychlé video", "Sériové snímky"), prefs.getInt(KEY_HOLD, HOLD_VIDEO))
        val vib = sCheck("Zavibrovat po uložení", prefs.getBoolean(KEY_VIBRATE, true))
        val soundShot = sCheck("Zvuk závěrky při běžném focení", prefs.getBoolean(KEY_SOUND_SHOT, false))
        val soundTimer = sCheck("Zvuk u časovače (pípání odpočtu a závěrka)", prefs.getBoolean(KEY_SOUND_TIMER, false))
        val volLabel = sLabel("Hlasitost zvuků: ${prefs.getInt(KEY_SOUND_VOL, 80)} %")
        val vol = SeekBar(this).apply {
            max = 100
            progress = prefs.getInt(KEY_SOUND_VOL, 80)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { volLabel.text = "Hlasitost zvuků: $p %" }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    // ukázka hlasitosti
                    prefs.edit().putInt(KEY_SOUND_VOL, sb.progress).apply()
                    loadSounds()
                    if (soundAllowed()) playSound(soundClick)
                }
            })
        }
        val blinkCb = sCheck("Blikat svítilnou při odpočtu (zadní kamera)", prefs.getBoolean(KEY_TIMER_BLINK, false))

        val palmCb = sCheck("Focení dlaní ✋", prefs.getBoolean(KEY_PALM, false))
        val leverSp = sSpinner(listOf("Pravítko (tažením doleva přiblížit)", "Páčka (rychlost podle výchylky)"),
            prefs.getInt(KEY_ZOOM_HOLD, 0).coerceIn(0, 1))
        box.addView(Ui.section(this, "Spoušť"))
        box.addView(sLabel("Podržení spouště (FOTO, PRO)"))
        box.addView(hold)
        box.addView(vib)
        box.addView(soundShot)
        box.addView(volLabel)
        box.addView(vol)
        box.addView(sNote("Hlasitost se násobí hlasitostí Oznámení v telefonu. Ve ztlumeném telefonu se žádný zvuk nepřehraje."))
        val floatCb = sCheck("Posuvná spoušť", prefs.getBoolean(KEY_FLOAT, false))
        val quickCb = sCheck("Rychlá spoušť (fotí už při dotyku)", prefs.getBoolean(KEY_QUICK_TAP, false))
        val volKeys = sSpinner(listOf("Spoušť", "Zoom", "Hlasitost telefonu"), prefs.getInt(KEY_VOLUME_KEYS, 0))
        box.addView(floatCb)
        box.addView(sNote("Druhá spoušť v obraze, tažením ji dáš, kam potřebuješ. Ve VIDEU není."))
        box.addView(quickCb)
        box.addView(sNote("Se zapnutou rychlou spouští nefunguje podržení spodní spouště; na posuvné funguje dál."))
        box.addView(sLabel("Tlačítka hlasitosti"))
        box.addView(volKeys)
        box.addView(Ui.section(this, "Časovač"))
        val shotValues = listOf(1, 3, 5, 7)
        val shotsSp = sSpinner(listOf("1 fotka", "3 fotky", "5 fotek", "7 fotek"), shotValues.indexOf(timerShots()).coerceAtLeast(0))
        val gapValues = listOf(10, 15, 20, 25, 30)
        val gapSp = sSpinner(listOf("1 s", "1,5 s", "2 s", "2,5 s", "3 s"), gapValues.indexOf(prefs.getInt(KEY_TIMER_GAP, 20)).coerceAtLeast(0))
        box.addView(sLabel("Kolik fotek po odpočtu"))
        box.addView(shotsSp)
        box.addView(sLabel("Rozestup fotek"))
        box.addView(gapSp)
        box.addView(soundTimer)
        box.addView(blinkCb)
        box.addView(sNote("Svítilna blikne každou sekundu, před vyfocením 3× rychle. Záblesky jsou co nejkratší (30–60 ms podle okolního světla). Časovač a focení dlaní se zapínají v liště ⠿ dole (tlačítko Časovač)."))
        box.addView(Ui.section(this, "Zoom"))
        box.addView(sLabel("Podržení tlačítka zoomu ve FOTO a PRO (ve VIDEU vždy páčka)"))
        box.addView(leverSp)
        val facesCb = sCheck("Ostřit na obličeje", prefs.getBoolean(KEY_FACES, true))
        val trackCb = sCheck("Sledovat místo po ťuknutí", prefs.getBoolean(KEY_TRACK, true))
        box.addView(Ui.section(this, "Ostření"))
        box.addView(trackCb)
        box.addView(sNote("Ťukni do náhledu: žlutý rámeček se místa drží a ostří na něj, i když pohneš telefonem. " +
            "Ťuknutím do rámečku sledování zrušíš. Na jednolité ploše (holá zeď) se nemá čeho chytit a ostří se jako dosud. Ne v NOCI a s HDR."))
        box.addView(facesCb)
        box.addView(sNote(
            if (faceFocus.supported(prefs.getBoolean(KEY_FRONT, false)))
                "Žlutý rámeček = na ten obličej se ostří a měří světlo. Ťuknutím vybereš jiný. Funguje ve FOTO, VIDEU a PRO, ne v NOCI a s HDR."
            else "Tento telefon rozpoznání obličejů aplikacím nenabízí – ostří se jako dosud."
        ))
        box.addView(Ui.section(this, "Gesto"))
        box.addView(palmCb)
        box.addView(sNote("Ukaž do kamery otevřenou dlaň → vyfotí se za 2 s (nebo za čas časovače). " +
            "Funguje ve FOTO, PRO a softwarovém PORTRÉTU, ne ve VIDEU, v NOCI a s HDR. Mírně víc zatěžuje baterii."))
        val keepMode = sCheck("Režim (FOTO, VIDEO…)", prefs.getBoolean(KEY_KEEP_MODE, true))
        val keepCam = sCheck("Přední / zadní kamera", prefs.getBoolean(KEY_KEEP_CAM, true))
        val keepFlash = sCheck("Blesk a časovač", prefs.getBoolean(KEY_KEEP_FLASH, true))
        val keepFx = sCheck("Filtr a barvy", prefs.getBoolean(KEY_KEEP_FX, true))
        box.addView(Ui.section(this, "Pamatovat po zavření aplikace"))
        for (c in listOf(keepMode, keepCam, keepFlash, keepFx)) box.addView(c)
        val save: () -> Unit = {
            prefs.edit()
                .putBoolean(KEY_FLOAT, floatCb.isChecked)
                .putBoolean(KEY_QUICK_TAP, quickCb.isChecked)
                .putInt(KEY_VOLUME_KEYS, volKeys.selectedItemPosition)
                .putInt(KEY_TIMER_SHOTS, shotValues[shotsSp.selectedItemPosition.coerceIn(0, 3)])
                .putInt(KEY_TIMER_GAP, gapValues[gapSp.selectedItemPosition.coerceIn(0, 4)])
                .putBoolean(KEY_KEEP_MODE, keepMode.isChecked)
                .putBoolean(KEY_KEEP_CAM, keepCam.isChecked)
                .putBoolean(KEY_KEEP_FLASH, keepFlash.isChecked)
                .putBoolean(KEY_KEEP_FX, keepFx.isChecked)
                .putInt(KEY_HOLD, hold.selectedItemPosition)
                .putBoolean(KEY_VIBRATE, vib.isChecked)
                .putBoolean(KEY_SOUND_SHOT, soundShot.isChecked)
                .putBoolean(KEY_SOUND_TIMER, soundTimer.isChecked)
                .putBoolean(KEY_TIMER_BLINK, blinkCb.isChecked)
                .putBoolean(KEY_PALM, palmCb.isChecked)
                .putBoolean(KEY_FACES, facesCb.isChecked)
                .putBoolean(KEY_TRACK, trackCb.isChecked)
                .putInt(KEY_ZOOM_HOLD, leverSp.selectedItemPosition)
                .apply()
        }
        save
    }

    private fun showDisplaySettings(onClosed: () -> Unit) = categoryDialog("Zobrazení", onClosed) { box ->
        val gridCb = sCheck("Mřížka (třetiny)", prefs.getBoolean(KEY_GRID, false))
        val levelCb = sCheck("Vodováha", prefs.getBoolean(KEY_LEVEL, false))
        val docCb = sCheck("Nabídnout sken, když je v záběru dokument", prefs.getBoolean(KEY_DOCS, true))
        val qrCb = sCheck("Číst QR kódy v náhledu", prefs.getBoolean(KEY_QR, true))
        box.addView(gridCb)
        box.addView(levelCb)
        box.addView(docCb)
        box.addView(qrCb)
        box.addView(sNote("Nabídka se ukáže dole v obraze ve všech režimech, ne při nahrávání. Nic se neotevře samo, nejdřív uvidíš celou adresu."))
        val save: () -> Unit = {
            prefs.edit()
                .putBoolean(KEY_GRID, gridCb.isChecked)
                .putBoolean(KEY_LEVEL, levelCb.isChecked)
                .putBoolean(KEY_QR, qrCb.isChecked)
                .putBoolean(KEY_DOCS, docCb.isChecked)
                .apply()
            updateTopBar()
            if (levelCb.isChecked) level.start() else level.stop()
        }
        save
    }

    // ---------- aktualizace z GitHubu ----------

    private data class UpdateInfo(val code: Long, val name: String, val notes: String)

    private fun currentVersionCode(): Long = runCatching {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrDefault(0L)

    private fun httpGet(url: String): java.net.HttpURLConnection {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.useCaches = false
        if (c.responseCode != 200) {
            val code = c.responseCode
            c.disconnect()
            throw java.io.IOException("server odpověděl $code")
        }
        return c
    }

    private fun fetchUpdateInfo(): UpdateInfo {
        val c = httpGet(UPDATE_INFO_URL)
        try {
            val o = org.json.JSONObject(c.inputStream.bufferedReader().readText())
            return UpdateInfo(o.getLong("versionCode"), o.optString("versionName"), o.optString("notes"))
        } finally {
            c.disconnect()
        }
    }

    /** Po instalaci aktualizace smazat stažené APK a občas vyčistit seznam odeslaných. */
    private fun cleanupAfterUpdate() {
        ioExecutor.execute {
            runCatching {
                val f = java.io.File(java.io.File(cacheDir, "update"), "FotoDoSlozky.apk")
                if (f.exists()) {
                    val pi = packageManager.getPackageArchiveInfo(f.path, 0)
                    val code = if (pi == null) -1L
                    else if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                    // stažená verze je už nainstalovaná (nebo starší / poškozený soubor) → smazat
                    if (code <= currentVersionCode()) f.delete()
                }
            }
            // koš: soubory starší než 30 dní odstranit
            runCatching { treeUri()?.let { Trash.expire(this, it) } }
            // seznam odeslaných: nejvýš jednou denně odebrat soubory, které už ve složce nejsou
            val now = System.currentTimeMillis()
            if (now - prefs.getLong(KEY_LAST_PRUNE, 0L) > 24 * 3600 * 1000L) {
                if (SyncStore.prune(this)) prefs.edit().putLong(KEY_LAST_PRUNE, now).apply()
            }
        }
    }

    private fun openAutoBlockerSettings() {
        // Samsung nemá veřejnou zkratku přímo na Automatické blokování – otevře se Zabezpečení a soukromí
        val ok = runCatching { startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) }.isSuccess
        if (!ok) runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
    }

    private fun updateApkFile() = java.io.File(java.io.File(cacheDir, "update"), "FotoDoSlozky.apk")

    /** Verze už staženého instalačního souboru (-1 = není nebo je neúplný / poškozený). */
    private fun downloadedApkVersion(): Long {
        val f = updateApkFile()
        if (!f.exists()) return -1L
        val pi = runCatching { packageManager.getPackageArchiveInfo(f.path, 0) }.getOrNull() ?: return -1L
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }

    /** Předá instalační soubor instalátoru Androidu. */
    private fun launchInstall(f: java.io.File): String? = try {
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    // stav aktualizace – drží se v aktivitě, aby stahování běželo dál i po zavření okna O aplikaci
    private var updInfo: UpdateInfo? = null
    private var updDownloading = false
    private var updPct = 0
    private var updError: String? = null
    /** Překreslí otevřené okno O aplikaci (null = okno je zavřené). */
    private var updListener: (() -> Unit)? = null

    private fun requestInstallPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setMessage("Pro instalaci aktualizace povol aplikaci Foto do složky „Instalovat neznámé aplikace“. Pak se vrať a ťukni znovu na Aktualizovat.")
                .setPositiveButton("Otevřít nastavení") { _, _ ->
                    runCatching {
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    }
                }
                .setNegativeButton("Zrušit", null)
                .show()
            return false
        }
        return true
    }

    /** Verze (název) staženého instalačního souboru, null = není. */
    private fun downloadedApkName(): String? {
        val f = updateApkFile()
        if (!f.exists()) return null
        return runCatching { packageManager.getPackageArchiveInfo(f.path, 0)?.versionName }.getOrNull()
    }

    /** Štítek na hlavní obrazovce: průběh stahování, nebo „Nainstalovat“, když je novější verze stažená. */
    private fun refreshUpdatePill() {
        if (updDownloading) {
            updatePill.text = "⬇ Stahuji aktualizaci $updPct %"
            updatePill.visibility = View.VISIBLE
            return
        }
        ioExecutor.execute {
            val ready = downloadedApkVersion() > currentVersionCode()
            val name = if (ready) downloadedApkName() ?: "" else ""
            runOnUiThread {
                if (updDownloading) return@runOnUiThread
                updatePill.text = "⬆ Nainstalovat aktualizaci $name".trim()
                updatePill.visibility = if (ready) View.VISIBLE else View.GONE
            }
        }
    }

    private fun onUpdatePill() {
        if (updDownloading) {
            showAbout()
            return
        }
        if (!requestInstallPermission()) return
        val f = updateApkFile()
        if (downloadedApkVersion() <= currentVersionCode()) {
            refreshUpdatePill()
            return
        }
        Toast.makeText(this, "Před instalací vypni Automatické blokování", Toast.LENGTH_SHORT).show()
        launchInstall(f)?.let { err -> Toast.makeText(this, "Instalaci nejde spustit: $err", Toast.LENGTH_LONG).show() }
    }

    /** Dočasný soubor stahování (složka aplikace, kam smí zapisovat systémový Správce stahování). */
    private fun updateTmpFile(): java.io.File? =
        getExternalFilesDir("update")?.let { java.io.File(it, "FotoDoSlozky-dl.apk") }

    /**
     * Stáhne APK přes systémového Správce stahování (DownloadManager): běží i po zavření aplikace,
     * po výpadku sítě pokračuje, průběh je v oznámení. Instalace se spustí jen se souhlasem.
     */
    private fun startUpdateDownload(u: UpdateInfo) {
        if (updDownloading) return
        updError = null
        try {
            val tmp = updateTmpFile() ?: throw IllegalStateException("úložiště není dostupné")
            tmp.parentFile?.mkdirs()
            if (tmp.exists()) tmp.delete()
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            val req = android.app.DownloadManager.Request(Uri.parse(UPDATE_APK_URL))
                .setTitle("Foto do složky ${u.name}")
                .setDescription("Aktualizace aplikace")
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationUri(Uri.fromFile(tmp))
            val id = dm.enqueue(req)
            prefs.edit().putLong(KEY_UPD_DL, id).putString(KEY_UPD_DL_NAME, u.name).apply()
        } catch (e: Exception) {
            updError = "Stažení nejde spustit: ${e.message ?: e.javaClass.simpleName}"
            updListener?.invoke()
            return
        }
        updDownloading = true
        updPct = 0
        updListener?.invoke()
        refreshUpdatePill()
        ui.removeCallbacks(updPoll)
        ui.post(updPoll)
    }

    /** Po návratu do aplikace: pokračovat ve sledování stahování (mohlo mezitím doběhnout). */
    private fun resumeUpdateDownload() {
        if (prefs.getLong(KEY_UPD_DL, -1L) < 0) return
        updDownloading = true
        ui.removeCallbacks(updPoll)
        ui.post(updPoll)
    }

    /** Průběh stahování ze Správce stahování (jen když je aplikace otevřená). */
    private val updPoll: Runnable = object : Runnable {
        override fun run() {
            val id = prefs.getLong(KEY_UPD_DL, -1L)
            if (id < 0) { updDownloading = false; return }
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            val c = runCatching { dm.query(android.app.DownloadManager.Query().setFilterById(id)) }.getOrNull()
            if (c == null || !c.moveToFirst()) {
                c?.close()
                prefs.edit().remove(KEY_UPD_DL).apply()
                updDownloading = false
                updError = "Stahování bylo zrušeno."
                updListener?.invoke(); refreshUpdatePill()
                return
            }
            val st = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
            val got = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val reason = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_REASON))
            c.close()
            when (st) {
                android.app.DownloadManager.STATUS_SUCCESSFUL -> finishUpdateDownload(id)
                android.app.DownloadManager.STATUS_FAILED -> {
                    runCatching { dm.remove(id) }
                    prefs.edit().remove(KEY_UPD_DL).apply()
                    updDownloading = false
                    updError = "Stažení selhalo (kód $reason). Zkus to znovu."
                    updListener?.invoke(); refreshUpdatePill()
                }
                else -> {
                    val pct = if (total > 0) (got * 100 / total).toInt().coerceIn(0, 100) else 0
                    if (pct != updPct) { updPct = pct; updListener?.invoke(); refreshUpdatePill() }
                    ui.postDelayed(this, 700)
                }
            }
        }
    }

    /** Stažený soubor přesunout k instalaci (jako dřív) a nabídnout instalaci. */
    private fun finishUpdateDownload(id: Long) {
        val name = prefs.getString(KEY_UPD_DL_NAME, "") ?: ""
        prefs.edit().remove(KEY_UPD_DL).apply()
        ioExecutor.execute {
            val res = runCatching {
                val tmp = updateTmpFile() ?: throw IllegalStateException("soubor nenalezen")
                val f = updateApkFile()
                f.parentFile?.mkdirs()
                val part = java.io.File(f.parentFile, "FotoDoSlozky.apk.part")
                tmp.inputStream().use { inp -> part.outputStream().use { inp.copyTo(it, 64 * 1024) } }
                if (f.exists()) f.delete()
                if (!part.renameTo(f)) throw java.io.IOException("soubor nejde uložit")
                f
            }
            runCatching { (getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager).remove(id) }   // smaže i dočasný soubor
            runOnUiThread {
                updDownloading = false
                res.onSuccess { f ->
                    val open = updListener
                    if (open != null) {
                        // okno je otevřené → rovnou instalace
                        open()
                        launchInstall(f)?.let { err -> updError = "Instalaci nejde spustit: $err"; open() }
                    } else {
                        // okno je zavřené → nepřerušovat focení, jen hláška a štítek ⬆ nahoře
                        Toast.makeText(this, "Aktualizace $name stažená – ťukni na ⬆ nahoře", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { e ->
                    updError = "Stažení selhalo: ${e.message ?: e.javaClass.simpleName}"
                    updListener?.invoke()
                }
                refreshUpdatePill()
            }
        }
    }

    /** O aplikaci: verze a aktualizace z GitHubu (stažení APK a systémová instalace). */
    private fun showAbout() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val status = sNote("")
        val notes = sNote("").apply { visibility = View.GONE }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        val checkBtn = Button(this).apply { text = "Zkontrolovat aktualizace" }
        val updateBtn = Button(this).apply { visibility = View.GONE }
        val blockBtn = Button(this).apply {
            text = "Otevřít Zabezpečení (Automatické blokování)"
            setOnClickListener { openAutoBlockerSettings() }
        }
        box.addView(sLabel("Foto do složky ${versionName()}"))
        box.addView(checkBtn)
        box.addView(status)
        box.addView(notes)
        box.addView(bar)
        box.addView(updateBtn)
        box.addView(sNote("Před instalací aktualizace dočasně vypni Samsung Automatické blokování (Nastavení → Zabezpečení a soukromí → Automatické blokování) a po instalaci ho zase zapni."))
        box.addView(blockBtn)
        // stažené kopie fotek ze serveru (prohlížení Na serveru) – mažou se i samy nad 300 MB
        val cacheNote = sNote("")
        val cacheBtn = Button(this).apply { text = "Odstranit stažené kopie ze serveru" }
        fun showCache() { cacheNote.text = "Paměť prohlížení serveru: ${fmtSize(RemoteCache.size(this))} (nad 300 MB se nejstarší odstraní samy; na serveru se nic nemění)" }
        showCache()
        cacheBtn.setOnClickListener {
            RemoteCache.clear(this)
            showCache()
            Toast.makeText(this, "Stažené kopie odstraněny – fotky na serveru zůstávají", Toast.LENGTH_SHORT).show()
        }
        box.addView(sLabel("Paměť"))
        box.addView(cacheNote)
        box.addView(cacheBtn)

        var checking = false
        /** Zobrazí aktuální stav (i když stahování běží z dřívějška). */
        fun render() {
            val u = updInfo
            checkBtn.isEnabled = !checking && !updDownloading
            when {
                updDownloading -> {
                    bar.visibility = View.VISIBLE
                    bar.progress = updPct
                    status.text = "Stahuji verzi ${u?.name ?: ""}… $updPct %  (můžeš okno zavřít, stahování poběží dál)"
                    updateBtn.visibility = View.VISIBLE
                    updateBtn.isEnabled = false
                    updateBtn.text = "Stahuji…"
                }
                u != null && u.code > currentVersionCode() -> {
                    bar.visibility = View.GONE
                    val ready = downloadedApkVersion() == u.code
                    status.text = updError?.let { "✘ $it" }
                        ?: if (ready) "Verze ${u.name} je stažená – ťukni na Nainstalovat." else "K dispozici je verze ${u.name}."
                    notes.text = u.notes
                    notes.visibility = if (u.notes.isNotEmpty()) View.VISIBLE else View.GONE
                    updateBtn.visibility = View.VISIBLE
                    updateBtn.isEnabled = true
                    updateBtn.text = if (ready) "Nainstalovat ${u.name} (už staženo)" else "Aktualizovat na ${u.name}"
                }
                u != null -> {
                    bar.visibility = View.GONE
                    status.text = updError?.let { "✘ $it" } ?: "Máš nejnovější verzi (${versionName()})."
                    notes.visibility = View.GONE
                    updateBtn.visibility = View.GONE
                }
                else -> {
                    bar.visibility = View.GONE
                    status.text = updError?.let { "✘ $it" } ?: ""
                    updateBtn.visibility = View.GONE
                }
            }
        }

        checkBtn.setOnClickListener {
            checking = true
            updError = null
            status.text = "Zjišťuji…"
            render()
            Thread {
                val res = runCatching { fetchUpdateInfo() }
                runOnUiThread {
                    checking = false
                    res.onSuccess { u -> updInfo = u }
                        .onFailure { e -> updError = "Nepodařilo se zjistit: ${e.message ?: e.javaClass.simpleName}" }
                    render()
                }
            }.start()
        }
        updateBtn.setOnClickListener {
            val u = updInfo ?: return@setOnClickListener
            if (updDownloading || !requestInstallPermission()) return@setOnClickListener
            if (downloadedApkVersion() == u.code) {
                // instalační soubor zůstal z minula (např. instalaci zastavilo Automatické blokování)
                updError = null
                status.text = "Potvrď instalaci v okně Androidu."
                launchInstall(updateApkFile())?.let { err -> updError = "Instalaci nejde spustit: $err"; render() }
                return@setOnClickListener
            }
            startUpdateDownload(u)
        }

        updListener = { render() }
        render()
        AlertDialog.Builder(this)
            .setCustomTitle(xTitle("O aplikaci"))
            .setView(ScrollView(this).apply { addView(box) })
            .show()
            .pauseCamera { updListener = null }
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
            .setCustomTitle(xTitle("Servery (● = aktivní)"))
            .setItems(labels.toTypedArray()) { _, i ->
                val c = list[i]
                AlertDialog.Builder(this)
                    .setTitle(c.title)
                    .setItems(arrayOf("Nastavit jako aktivní", "Upravit…")) { _, which ->
                        if (which == 0) {
                            ServerSettings.setActive(this, c.id)
                            updateFolderLabel()
                            refreshPending()
                            say("Aktivní server: ${c.title}")
                        } else editServer(c)
                    }
                    .show()
                    .pauseCamera()
            }
            .setPositiveButton("Přidat server…") { _, _ -> editServer(null) }
            .show()
            .pauseCamera()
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
            setText(cfg.domain); hint = "např. FIRMA"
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
        val del = CheckBox(this).apply { text = "Po odeslání odstranit z telefonu"; isChecked = cfg.deleteAfter }
        del.setOnCheckedChangeListener { cb, on ->
            if (on && !cfg.deleteAfter) AlertDialog.Builder(this)
                .setTitle("Odstraňovat po odeslání?")
                .setMessage("Fotky a videa se po úspěšném odeslání odstraní z telefonu. Nepůjdou do koše a nejde je vrátit.")
                .setPositiveButton("Zapnout", null)
                .setNegativeButton("Ponechat") { _, _ -> cb.isChecked = false }
                .setOnCancelListener { cb.isChecked = false }
                .show()
        }
        val keepDates = CheckBox(this).apply {
            text = "Na serveru ponechat složky podle data"; isChecked = cfg.keepDateDirs
        }
        val note = TextView(this).apply {
            text = "Fotky a videa se ukládají do složky v telefonu. Na server je odešleš v galerii (miniatura vlevo dole nebo „k odeslání“ nahoře) – nic se neodesílá samo."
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
        box.addView(keepDates)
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
                keepDateDirs = keepDates.isChecked,
                // otisk klíče platí jen pro stejný server
                hostKey = if (pr == Proto.SFTP && (sameTarget || learnedKey != cfg.hostKey)) learnedKey ?: "" else ""
            )
        }

        if (existing != null) {
            box.addView(Button(this).apply {
                text = "Odstranit tento server"
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("Odstranit server „${existing.title}“? Soubory v telefonu zůstanou.")
                        .setPositiveButton("Odstranit") { _, _ ->
                            ServerSettings.delete(this@MainActivity, existing.id)
                            SyncStore.forget(this@MainActivity, existing.id)
                            updateFolderLabel()
                            refreshPending()
                            Toast.makeText(this@MainActivity, "Server odstraněn", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Ponechat", null)
                        .show()
                }
            })
        }

        val dlg = AlertDialog.Builder(this)
            .setCustomTitle(xTitle(if (existing == null) "Nový server" else "Upravit server"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Uložit", null)
            .setNeutralButton("Vyzkoušet", null)
            .show()
            .pauseCamera()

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
        const val KEY_NOTIF_ASKED = "notifAsked"
        private const val MORE = "more"
        private const val ROW_MAX = 3
        const val KEY_MODE = "mode"
        const val KEY_TIMER = "timer"
        const val KEY_PALM = "palmGesture"
        const val KEY_TRACK = "tapTrack"
        const val KEY_FACES = "faceFocus"
        const val KEY_QUICK_OPEN = "quickBarOpen"
        const val KEY_MEDIA_ASKED = "mediaPermAsked"
        const val KEY_REMOTE_VIDEO_DATA = "remoteVideoMobileData"
        const val KEY_ZOOM_HOLD = "zoomHold"
        const val KEY_HINT_COUNT = "galleryHintCount"
        const val KEY_SOUND_SHOT = "soundShot"
        const val KEY_SOUND_TIMER = "soundTimer"
        const val KEY_TIMER_BLINK = "timerBlink"
        const val KEY_SOUND_VOL = "soundVolume"
        val DATE_DIR = Regex("\\d{4}-\\d{2}-\\d{2}")
        const val KEY_HDR = "hdr"
        const val KEY_LEVEL = "level"
        const val KEY_HOLD = "hold"
        const val KEY_ZOOM_SPEED = "zoomSpeed"
        const val KEY_FPS = "fps"
        const val KEY_STAB = "stab"
        /** Intenzita rozmazání portrétu 0–7. */
        const val KEY_BLUR = "blur"
        const val KEY_STRENGTH_INFO = "strengthInfo"
        const val KEY_EFFECT = "portraitEffect"
        const val KEY_FILTER = "filter"
        const val KEY_FX_TEMP = "fxTemp"
        const val KEY_FX_CON = "fxContrast"
        const val KEY_FX_SAT = "fxSaturation"
        const val KEY_SELFIE = "selfieAsPreview"
        const val KEY_FLOAT = "floatShutter"
        const val KEY_FLOAT_X = "floatShutterX"
        const val KEY_FLOAT_Y = "floatShutterY"
        const val KEY_QUICK_TAP = "quickTap"
        const val KEY_VOLUME_KEYS = "volumeKeys"
        const val KEY_TIMER_SHOTS = "timerShots"
        const val KEY_TIMER_GAP = "timerGap"
        const val KEY_DIM = "dimMinutes"
        const val KEY_QR = "readQr"
        const val KEY_DOCS = "offerScan"
        const val KEY_MODE_ROW = "modeRow"
        const val KEY_MODE_MORE = "modeMore"
        const val KEY_KEEP_MODE = "keepMode"
        const val KEY_KEEP_CAM = "keepCamera"
        const val KEY_KEEP_FLASH = "keepFlash"
        const val KEY_KEEP_FX = "keepFx"
        const val HOLD_VIDEO = 0
        const val HOLD_BURST = 1
        const val FOCUS_STEPS = 40
        const val KEY_RECENT_SUBS = "recentSubs"
        const val KEY_LAST_PRUNE = "lastPrune"
        const val KEY_SUB_IN_NAME = "subInName"
        const val KEY_AUTO_UPLOAD = "autoUpload"
        const val KEY_GPS = "gps"
        const val KEY_UPD_DL = "updDownloadId"
        const val KEY_UPD_DL_NAME = "updDownloadName"
        const val UPDATE_INFO_URL = "https://github.com/best-family-app/Foto_to_folder/releases/download/latest/version.json"
        const val UPDATE_APK_URL = "https://github.com/best-family-app/Foto_to_folder/releases/download/latest/FotoDoSlozky.apk"
    }
}
