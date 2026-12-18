package com.radiocoche.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.radiocoche.launcher.ui.CarLights

/**
 * Al encender el coche con la radio como última fuente, la unidad abre SU radio (com.tw.radio): no conoce la nuestra.
 * Aquí se detecta y se vuelve a lo que había al apagar: nuestra Radio o el launcher. La radio sigue sonando igual.
 *
 * Solo actúa durante el primer minuto tras encender, si lo último que sonaba era la radio y si el usuario
 * no ha abierto nada él mismo.
 *
 * Cómo se detecta: la radio de fábrica avisa al ponerse delante con el mensaje (0x9E00, 1). La nuestra también,
 * pero además manda su aviso STATE con "opened", y así se distinguen.
 * Si algo tapa la pantalla sin ese mensaje solo se apunta en el registro: podría ser Android Auto, que se abre
 * solo al conectar el móvil, o la cámara de marcha atrás, y no hay que taparlos.
 *
 * Para abrir una pantalla desde segundo plano, Android 10 exige «Mostrar sobre otras apps» (ya lo usa el avisador).
 */
object StartGuard {
    private const val HOME = "HOME"
    private const val RADIO = "RADIO"
    private const val OTHER = "OTHER"
    private const val WINDOW_MS = 60_000L

    private lateinit var app: Context
    private var started = false
    private val main = Handler(Looper.getMainLooper())

    /** El launcher está delante (lo pone la pantalla). */
    private var homeFront = false
    private var radioFront = false
    private var radioOpenedAt = -60_000L

    /** Encendiendo o apagándose: no se apunta qué hay delante, para no perder lo que había al apagar. */
    private var frozen = false
    private var wokeAt = -1L
    private var before = HOME
    private var tries = 0
    private var userOpened = false

    private fun now() = SystemClock.elapsedRealtime()
    private val prefs get() = app.getSharedPreferences("launcher", Context.MODE_PRIVATE)

    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        before = prefs.getString("front", HOME) ?: HOME
        val f = IntentFilter().apply {
            for (a in OFF + ON) addAction(a)
            addAction(RadioLink.STATE)
        }
        ContextCompat.registerReceiver(app, receiver, f, ContextCompat.RECEIVER_EXPORTED)
        CarLights.onRadioScreen = { onRadioScreen() }
        // Proceso recién creado con la unidad recién encendida (no tras actualizar la app).
        if (now() < 180_000) wake("arranque")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val a = i.action ?: return
            when (a) {
                RadioLink.STATE -> {
                    radioFront = i.getBooleanExtra("front", false)
                    if (i.getBooleanExtra("opened", false)) radioOpenedAt = now()
                    note()
                }
                in OFF -> sleep()
                in ON -> wake(a.substringAfterLast('.'))
            }
        }
    }

    // ------------------------------------------------------------ qué hay delante

    fun home(front: Boolean) {
        homeFront = front
        if (front) radioFront = false
        note()
    }

    /** El usuario ha abierto una app desde el launcher. */
    fun userOpens() {
        userOpened = true
    }

    private fun current() = if (homeFront) HOME else if (radioFront) RADIO else OTHER

    /** Se apunta a los 5 s, para no guardar pantallas de paso ni las que cambia la unidad al apagarse. */
    private fun note() {
        if (!started) return
        main.removeCallbacks(save)
        if (!frozen) main.postDelayed(save, 5000)
    }

    private val save = Runnable {
        if (!frozen) prefs.edit().putString("front", current()).apply()
    }

    // ------------------------------------------------------------ apagar y encender

    private fun sleep() {
        if (frozen && wokeAt < 0) return
        frozen = true
        wokeAt = -1
        clearTimers()
        before = prefs.getString("front", HOME) ?: HOME
        BtLog.add("la unidad se apaga (delante: $before)")
    }

    private fun wake(why: String) {
        // Llegan varios avisos seguidos (pantalla, contacto…): cuenta el primero.
        if (wokeAt >= 0 && now() - wokeAt < WINDOW_MS) return
        // Encender la pantalla sin que se hubiera apagado antes no es arrancar el coche.
        if (!frozen && why != "arranque") return
        frozen = true
        wokeAt = now()
        tries = 0
        userOpened = false
        clearTimers()
        BtLog.add("la unidad se enciende ($why); antes: $before, última fuente: ${lastSource()}")
        main.postDelayed(check, 5000)
        main.postDelayed(check, 12_000)
        main.postDelayed(end, WINDOW_MS)
    }

    private fun clearTimers() {
        for (r in listOf(save, check, end, confirm)) main.removeCallbacks(r)
    }

    private val end = Runnable {
        frozen = false
        wokeAt = -1
        note()
    }

    private fun lastSource() = prefs.getString("source", "") ?: ""

    /**
     * Android Auto se conecta solo unos segundos después de encender: eso no cuenta.
     * Solo se deja en paz si su pantalla está delante (hasta la 0.28 bastaba con que estuviera conectado,
     * y por eso la radio de fábrica se quedaba a los 5 s).
     */
    private fun active() = wokeAt >= 0 && now() - wokeAt < WINDOW_MS && !userOpened && !BtLink.projectionOnScreen &&
        tries < 5 && lastSource() == RADIO

    private fun why() = when {
        wokeAt < 0 || now() - wokeAt >= WINDOW_MS -> "fuera del primer minuto"
        userOpened -> "ya has abierto otra app"
        BtLink.projectionOnScreen -> "Android Auto está en pantalla"
        tries >= 5 -> "ya se ha intentado 5 veces"
        lastSource() != RADIO -> "la última fuente no era la radio (${lastSource()})"
        else -> ""
    }

    // ------------------------------------------------------------ la radio de fábrica

    private fun onRadioScreen() {
        if (!active()) {
            if (wokeAt >= 0) BtLog.add("se abre una radio; no se toca: ${why()}")
            return
        }
        main.removeCallbacks(confirm)
        main.postDelayed(confirm, 900) // da tiempo a que nuestra Radio diga que es ella
    }

    private val confirm = Runnable {
        if (active() && now() - radioOpenedAt > 2500) restore("se ha abierto la radio de fábrica")
    }

    private val check = Runnable {
        BtLog.add("delante ahora: ${current()}, fuente ${CarLights.source}")
    }

    private fun restore(why: String) {
        tries++
        val toRadio = before == RADIO
        val i = if (toRadio) app.packageManager.getLaunchIntentForPackage(Pkg.RADIO) else null
        val intent = i ?: Intent(app, MainActivity::class.java)
        val ok = runCatching { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        BtLog.add("$why: se vuelve a ${if (i != null) "Radio" else "el launcher"}${if (ok) "" else " (no se pudo)"}")
        // Nuestra Radio pide su sonido al abrirse; desde el launcher, solo si la unidad dice que no se oye.
        if (i == null) main.postDelayed({
            val s = CarLights.source
            if (s != null && s != 1 && lastSource() == RADIO && !CarLights.musicPlaying && !BtLink.playing) CarLights.write(0x9E11, 192, 1)
        }, 1500)
    }

    private val OFF = listOf(
        Intent.ACTION_SCREEN_OFF, Intent.ACTION_SHUTDOWN,
        "com.unisound.intent.action.ACC_OFF", "com.unisound.intent.action.DO_SLEEP",
    )
    private val ON = listOf(
        Intent.ACTION_SCREEN_ON,
        "com.unisound.intent.action.ACC_ON", "com.unisound.intent.action.DO_WAKEUP",
    )
}
