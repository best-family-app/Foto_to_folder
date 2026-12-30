package cz.cermak.fotodoslozky

import android.app.Application
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Záznam pádů: při pádu aplikace se uloží popis chyby do souboru uvnitř aplikace
 * (nic se nikam neposílá). Při dalším spuštění ho aplikace nabídne ke sdílení.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
                val text = buildString {
                    append("Foto do složky $ver · ")
                    append(SimpleDateFormat("d. M. yyyy HH:mm:ss", Locale("cs", "CZ")).format(Date()))
                    append("\n${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    append("\nVlákno: ${thread.name}\n\n")
                    append(e.stackTraceToString().take(20_000))
                }
                crashFile(this).writeText(text)
            }
            previous?.uncaughtException(thread, e)
        }
    }

    companion object {
        fun crashFile(ctx: android.content.Context) = File(ctx.filesDir, "posledni_pad.txt")
    }
}
