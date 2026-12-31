package cz.cermak.fotodoslozky

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Přehrávání videa přímo v náhledu (Media3 / ExoPlayer – standardní přehrávač Googlu):
 * ▶ / ⏸, posuvník času a čas; vpravo dole ztlumení zvuku (volba se pamatuje).
 */
@SuppressLint("ViewConstructor")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoPane(ctx: Context, private val prefs: android.content.SharedPreferences) : FrameLayout(ctx) {
    private var player: ExoPlayer? = null
    private val view = PlayerView(ctx).apply {
        useController = true
        controllerShowTimeoutMs = 3000
        setShowNextButton(false)
        setShowPreviousButton(false)
        // průhledné: než se video načte, je vidět první snímek pod ním (bez probliknutí)
        setBackgroundColor(Color.TRANSPARENT)
        setShutterBackgroundColor(Color.TRANSPARENT)
    }
    /** Chyba přehrávání (např. nepodporovaný formát) – nabídne se „Otevřít v…“. */
    var onError: ((String) -> Unit)? = null
    private val mute = ImageView(ctx).apply {
        val p = (10 * resources.displayMetrics.density).toInt()
        setPadding(p, p, p, p)
        background = Ui.round(ctx, 0x88000000.toInt(), 24)
        contentDescription = "Zvuk"
    }
    private var muted: Boolean
        get() = prefs.getBoolean(KEY_MUTE, false)
        set(v) { prefs.edit().putBoolean(KEY_MUTE, v).apply() }

    /** Aktuální video (null = nic). */
    var current: Uri? = null
        private set

    init {
        addView(view, LayoutParams(-1, -1))
        val s = (48 * resources.displayMetrics.density).toInt()
        val m = (16 * resources.displayMetrics.density).toInt()
        addView(mute, LayoutParams(s, s, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, m, (96 * resources.displayMetrics.density).toInt()) })
        mute.setOnClickListener {
            muted = !muted
            applyMute()
        }
        applyMute()
    }

    private fun applyMute() {
        mute.setImageDrawable(Ui.icon(context, if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_on, Color.WHITE, 24))
        player?.volume = if (muted) 0f else 1f
    }

    /** Připraví video; [autoplay] = rovnou přehrát (jinak čeká na ▶). */
    fun setVideo(uri: Uri, autoplay: Boolean) {
        if (current == uri && player != null) { if (autoplay) player?.play(); return }
        val p = player ?: ExoPlayer.Builder(context).build().also {
            player = it
            view.player = it
            it.addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    onError?.invoke(error.message ?: error.errorCodeName)
                }
            })
        }
        current = uri
        p.setMediaItem(MediaItem.fromUri(uri))
        p.prepare()
        p.playWhenReady = autoplay
        applyMute()
        view.showController()
    }

    /** Zastaví přehrávání (při švihnutí na jinou položku). */
    fun stop() {
        player?.pause()
        player?.stop()
        player?.clearMediaItems()
        current = null
    }

    fun release() {
        view.player = null
        player?.release()
        player = null
        current = null
    }

    companion object {
        const val KEY_MUTE = "videoMute"
    }
}

/**
 * Obal přes přehrávač: vodorovné švihnutí = další / předchozí položka (přehrávač by ho jinak spotřeboval).
 * Spodní pruh s posuvníkem času se nezachytává, aby šlo přetáčet.
 */
class SwipeFrame(ctx: Context) : FrameLayout(ctx) {
    var onSwipe: ((Int) -> Unit)? = null
    var canSwipe: ((Int) -> Boolean)? = null
    /** Švihnutí nahoru (true) / dolů (false) – podrobnosti. */
    var onVertical: ((Boolean) -> Unit)? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop * 2
    private var downX = 0f
    private var downY = 0f
    private var tracking = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y
                // spodní část (ovládání a posuvník) nechat přehrávači
                tracking = ev.y < height - 140 * resources.displayMetrics.density
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (tracking && abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) return true
                if (tracking && onVertical != null && abs(dy) > slop && abs(dy) > abs(dx) * 1.5f) return true
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) {
            val dx = ev.x - downX
            val dy = ev.y - downY
            if (onVertical != null && abs(dy) > abs(dx) * 1.5f) {
                if (abs(dy) > height / 8f) onVertical?.invoke(dy < 0)
                return true
            }
            val dir = if (dx < 0) 1 else -1
            if (abs(dx) > width / 6f && canSwipe?.invoke(dir) != false) onSwipe?.invoke(dir)
        }
        return true
    }
}

/**
 * Pás miniatur v zápatí náhledu: aktuální položka zvýrazněná, ťuknutí = skok na položku.
 * Miniatury se načítají jen pro viditelnou část (přes [bind]).
 */
class FilmStrip(ctx: Context) : HorizontalScrollView(ctx) {
    private val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    private val d = resources.displayMetrics.density
    private val size = (52 * d).toInt()
    private val gap = (4 * d).toInt()
    private var selected = -1
    var onPick: ((Int) -> Unit)? = null
    /** Doplní obrázek do miniatury (může být asynchronně); null = nic. */
    var bind: ((Int, ImageView) -> Unit)? = null
    private val bound = HashSet<Int>()

    init {
        isHorizontalScrollBarEnabled = false
        setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
        clipToPadding = false
        addView(row)
        setOnScrollChangeListener { _, _, _, _, _ -> bindVisible() }
    }

    fun setCount(n: Int, isVideo: (Int) -> Boolean = { false }) {
        row.removeAllViews(); bound.clear(); selected = -1
        for (i in 0 until n) {
            val cell = FrameLayout(context).apply {
                setBackgroundColor(0xFF333333.toInt())
                Ui.clipRound(this, 6)
                alpha = 0.75f
                setOnClickListener { onPick?.invoke(i) }
            }
            cell.addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, LayoutParams(-1, -1))
            if (isVideo(i)) cell.addView(android.widget.TextView(context).apply {
                text = "▶"; textSize = 12f; setTextColor(Color.WHITE)
                setShadowLayer(4f, 0f, 0f, Color.BLACK)
            }, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(gap, 0, 0, gap / 2) })
            row.addView(cell, LinearLayout.LayoutParams(size, size).apply { marginEnd = gap })
        }
        post { bindVisible() }
    }

    private fun cell(i: Int) = row.getChildAt(i) as FrameLayout
    private fun image(i: Int) = cell(i).getChildAt(0) as ImageView

    val count get() = row.childCount

    fun select(i: Int) {
        if (i !in 0 until row.childCount) return
        if (selected in 0 until row.childCount) cell(selected).apply { foreground = null; alpha = 0.75f }
        selected = i
        cell(i).apply {
            foreground = Ui.round(context, 0, 6, MainActivity.ACCENT).apply { setStroke((3 * d).toInt(), MainActivity.ACCENT) }
            alpha = 1f
        }
        // aktuální doprostřed
        post {
            val x = i * (size + gap) - (width - size) / 2 + paddingLeft
            smoothScrollTo(x.coerceAtLeast(0), 0)
            bindVisible()
        }
    }

    fun setImage(i: Int, b: Bitmap?) {
        if (i in 0 until row.childCount && b != null) image(i).setImageBitmap(b)
    }

    private fun bindVisible() {
        val n = row.childCount
        if (n == 0 || width == 0) return
        val first = ((scrollX - paddingLeft) / (size + gap) - 3).coerceAtLeast(0)
        val last = ((scrollX + width) / (size + gap) + 3).coerceAtMost(n - 1)
        for (i in first..last) {
            if (bound.add(i)) bind?.invoke(i, image(i))
        }
    }
}
