package cz.cermak.fotodoslozky

import android.content.Context
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Rozpoznání otevřené dlaně v náhledu kamery (MediaPipe Gesture Recognizer).
 * Běží na vlastním vlákně, snímky zpracovává nejvýš ~6× za sekundu.
 */
class PalmGesture(private val context: Context) {
    val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var recognizer: GestureRecognizer? = null
    private var failed = false
    private var lastRun = 0L
    private var hits = 0

    /** Model je v aplikaci (stahuje se při sestavení). */
    fun available(): Boolean = !failed &&
        runCatching { context.assets.open(MODEL).close(); true }.getOrDefault(false)

    private fun get(): GestureRecognizer? {
        if (recognizer != null || failed) return recognizer
        recognizer = runCatching {
            val base = BaseOptions.builder()
                .setModelAssetPath(MODEL)
                .setDelegate(Delegate.CPU)
                .build()
            val opts = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .build()
            GestureRecognizer.createFromOptions(context, opts)
        }.onFailure { failed = true }.getOrNull()
        return recognizer
    }

    /** Zavolá [onPalm], když je dlaň vidět ve 2 snímcích po sobě. Vždy uzavře [img]. */
    fun analyze(img: ImageProxy, onPalm: () -> Unit) {
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastRun < 160) return
            lastRun = now
            val rec = get() ?: return
            val bmp = img.toBitmap()
            val mp = BitmapImageBuilder(bmp).build()
            val opts = ImageProcessingOptions.builder()
                .setRotationDegrees(img.imageInfo.rotationDegrees)
                .build()
            val result = rec.recognize(mp, opts)
            val palm = result.gestures().any { hand ->
                hand.firstOrNull()?.let { it.categoryName() == "Open_Palm" && it.score() >= 0.6f } == true
            }
            hits = if (palm) hits + 1 else 0
            if (hits >= 2) {
                hits = 0
                onPalm()
            }
        } catch (_: Throwable) {
            // chyba rozpoznání nesmí shodit kameru
        } finally {
            img.close()
        }
    }

    fun close() {
        executor.execute {
            runCatching { recognizer?.close() }
            recognizer = null
        }
        executor.shutdown()
    }

    companion object {
        const val MODEL = "gesture_recognizer.task"
    }
}
