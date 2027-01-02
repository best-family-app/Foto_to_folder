package cz.cermak.fotodoslozky

import android.graphics.Bitmap
import android.os.Handler
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.view.PreviewView

/** Čtení snímků z náhledu kamery (sledování místa, QR kódy, panorama) bez dalšího výstupu kamery. */
object PreviewGrab {
    /** Plocha s obrazem; null = náhled ještě neběží nebo je otočený. */
    fun surface(preview: PreviewView): View? {
        fun find(g: ViewGroup): View? {
            for (i in 0 until g.childCount) {
                val v = g.getChildAt(i)
                if (v is TextureView || v is SurfaceView) return v
                if (v is ViewGroup) find(v)?.let { return it }
            }
            return null
        }
        val v = find(preview) ?: return null
        if (v is TextureView && (!v.isAvailable || !v.getTransform(null).isIdentity)) return null
        if (v is SurfaceView && !v.holder.surface.isValid) return null
        return v
    }

    /** Zkopíruje náhled do [bmp] a na vlákně [bg] zavolá [done]. Volat na hlavním vlákně. */
    fun grab(preview: PreviewView, bmp: Bitmap, bg: Handler, done: (Boolean) -> Unit): Boolean = when (val v = surface(preview)) {
        is TextureView -> runCatching { v.getBitmap(bmp); bg.post { done(true) } }.isSuccess
        is SurfaceView -> runCatching { PixelCopy.request(v, bmp, { res -> done(res == PixelCopy.SUCCESS) }, bg) }.isSuccess
        else -> false
    }
}
