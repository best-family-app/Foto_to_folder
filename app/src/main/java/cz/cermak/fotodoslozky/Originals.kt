package cz.cermak.fotodoslozky

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.InputStream

/**
 * Čtení fotek a videí i s polohou. Android 10+ polohu před aplikací skrývá (vynuluje ji i při čtení
 * přes vybranou složku), dokud nemá povolení ACCESS_MEDIA_LOCATION a nepožádá o originál.
 */
object Originals {
    /** Povolení, o která se žádá najednou (systém ukáže okno „Fotky a videa“). */
    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)
        Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        else -> emptyArray()
    }

    fun allowed(ctx: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
        ctx.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun mediaUri(ctx: Context, doc: Uri): Uri? =
        if (Build.VERSION.SDK_INT < 29 || !allowed(ctx)) null
        else runCatching { MediaStore.getMediaUri(ctx, doc) }.getOrNull()

    /** Zaručený originál (poloha neskrytá); null = systém ho nevydal. */
    fun openOriginal(ctx: Context, doc: Uri): InputStream? {
        if (Build.VERSION.SDK_INT < 29) return ctx.contentResolver.openInputStream(doc)
        val m = mediaUri(ctx, doc) ?: return null
        return runCatching { ctx.contentResolver.openInputStream(MediaStore.setRequireOriginal(m)) }.getOrNull()
    }

    /** Originál, když to jde, jinak běžné čtení (poloha může být skrytá). */
    fun open(ctx: Context, doc: Uri): InputStream? =
        openOriginal(ctx, doc)
            ?: mediaUri(ctx, doc)?.let { m -> runCatching { ctx.contentResolver.openInputStream(m) }.getOrNull() }
            ?: ctx.contentResolver.openInputStream(doc)

    /** Adresy k vyzkoušení pro video (přehrávač metadat si soubor otevírá sám), poslední je původní. */
    fun candidates(ctx: Context, doc: Uri): List<Uri> {
        if (Build.VERSION.SDK_INT < 29) return listOf(doc)
        val m = mediaUri(ctx, doc) ?: return listOf(doc)
        return listOf(MediaStore.setRequireOriginal(m), m, doc)
    }
}
