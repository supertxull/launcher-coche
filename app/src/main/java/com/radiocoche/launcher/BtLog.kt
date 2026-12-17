package com.radiocoche.launcher

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Registro de lo que pasa con el Bluetooth, para saber qué ocurrió si algo falla. No se ve en la pantalla:
 * queda en Android/data/com.radiocoche.launcher/files/bluetooth.txt (como mucho, dos archivos de 200 KB).
 * No apunta títulos de canciones, nombres ni números.
 */
object BtLog {
    private const val MAX = 200_000L
    private val io = Executors.newSingleThreadExecutor()
    private val fmt = SimpleDateFormat("dd-MM HH:mm:ss", Locale.US)
    private val last = HashMap<String, String>()
    private var file: File? = null

    fun start(ctx: Context) {
        io.execute {
            runCatching { file = ctx.getExternalFilesDir(null)?.let { File(it, "bluetooth.txt") } }
        }
        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        add("---- Launcher $v en marcha")
    }

    /** Solo apunta si cambia respecto a lo último de [key]. */
    fun change(key: String, text: String) {
        if (last.put(key, text) != text) add(text)
    }

    fun add(text: String) {
        val at = Date()
        io.execute {
            runCatching {
                val f = file ?: return@execute
                if (f.length() > MAX) {
                    val old = File(f.parentFile, "bluetooth-anterior.txt")
                    old.delete()
                    f.renameTo(old)
                }
                f.appendText(fmt.format(at) + "  " + text + "\n")
            }
        }
    }
}
