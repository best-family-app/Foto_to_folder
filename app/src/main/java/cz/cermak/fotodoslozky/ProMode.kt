package cz.cermak.fotodoslozky

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import java.util.Locale

/** Možnosti fotoaparátu pro režim PRO a video, zjištěné po spuštění kamery. */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class CameraCaps(camera: Camera) {
    private val info = Camera2CameraInfo.from(camera.cameraInfo)

    val manualSensor: Boolean = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    val isoRange: Range<Int>? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val expRange: Range<Long>? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    /** Nejbližší ostření v dioptriích (0 = pevné ostření). */
    val minFocus: Float = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val awbModes: Set<Int> = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet()
    /** Pevné snímkové frekvence (24 / 30 / 60), které kamera umí. */
    val fps: List<Int> = (info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
        .filter { it.lower == it.upper && it.upper in listOf(24, 30, 60) }
        .map { it.upper }.distinct().sorted()
    val stabilization: Boolean = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        ?.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

    val isoValues: List<Int> = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400)
        .filter { isoRange?.contains(it) == true }

    /** Časy závěrky v ns: 1/8000 s … 30 s v rozsahu kamery. */
    val expValues: List<Long> = (listOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2).map { 1_000_000_000L / it } +
        listOf(1, 2, 4, 8, 15, 30).map { it * 1_000_000_000L })
        .filter { expRange?.contains(it) == true }

    val awbValues: List<Pair<Int, String>> = listOf(
        CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Žárovka",
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Zářivka",
        CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Slunce",
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Zataženo",
        CaptureRequest.CONTROL_AWB_MODE_SHADE to "Stín"
    ).filter { it.first in awbModes }
}

/** Ruční nastavení režimu PRO (null = automaticky). */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class ProState {
    var iso: Int? = null
    var exposureNs: Long? = null
    var focus: Float? = null      // dioptrie, 0 = nekonečno
    var awb: Int? = null

    val manualExposure get() = iso != null || exposureNs != null
    val manualFocus get() = focus != null

    fun reset() {
        iso = null; exposureNs = null; focus = null; awb = null
    }

    fun apply(camera: Camera, caps: CameraCaps) {
        val b = CaptureRequestOptions.Builder()
        if (manualExposure && caps.manualSensor) {
            // při ručním ISO nebo času musí být zadané obojí – druhé dostane rozumnou výchozí hodnotu
            val isoV = iso ?: (caps.isoRange?.clamp(200) ?: 200)
            val expV = exposureNs ?: (caps.expRange?.clamp(1_000_000_000L / 60) ?: (1_000_000_000L / 60))
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, isoV)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, expV)
        }
        focus?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        awb?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, it) }
        Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(b.build())
    }

    companion object {
        fun fmtIso(v: Int?) = if (v == null) "Auto" else "$v"

        fun fmtExp(ns: Long?): String = when {
            ns == null -> "Auto"
            ns >= 1_000_000_000L -> "${ns / 1_000_000_000L} s"
            else -> "1/${(1_000_000_000.0 / ns).toInt()}"
        }

        fun fmtFocus(d: Float?): String = when {
            d == null -> "Auto"
            d <= 0.01f -> "∞"
            1f / d < 1f -> "${(100f / d).toInt()} cm"
            else -> String.format(Locale("cs", "CZ"), "%.1f m", 1f / d)
        }
    }
}
