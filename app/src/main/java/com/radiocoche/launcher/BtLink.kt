package com.radiocoche.launcher

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.radiocoche.launcher.ui.CarLights

/**
 * Música por Bluetooth. La reproduce la app de fábrica `com.tw.bt` (aunque esté cerrada);
 * aquí se muestran sus datos, se le mandan órdenes y se decide cuándo el móvil pasa a ser lo que se oye.
 * Uno solo para todo el proceso (el servicio de radares lo arranca al encender y la pantalla lo muestra).
 *
 * «El móvil reproduce» y «el móvil se oye en el coche» son cosas distintas:
 *  - Que reproduce lo dice [BtLogic] (tiempo de la canción + aviso 0x9F00).
 *  - Qué se oye lo dice la unidad con el mensaje 0x301 ([CarLights.source]: 1 radio, 8 Bluetooth).
 *
 * Avisos de com.tw.bt: [SEND_ID3] (tras pedirlo con [GET_ID3], cada segundo hasta que su proceso se reinicia),
 * [SEND_PAIR] (nombre del móvil), [CONNECTED] y [DISCONNECTED].
 * Órdenes: servicio del sistema com.tw.service.xt (23 play/pausa, 24 anterior, 25 siguiente) y, si no responde o
 * no hace efecto, el aviso [BTMSG].
 */
object BtLink {

    var title by mutableStateOf("")
        private set
    var artist by mutableStateOf("")
        private set
    var phone by mutableStateOf("")
        private set
    var durationMs by mutableStateOf(0L)
        private set
    var positionMs by mutableStateOf(0L)
        private set

    /** El móvil está reproduciendo. */
    var playing by mutableStateOf(false)
        private set

    /** La música del móvil pasa a ser lo que se oye: el panel debe mostrarla. Lo pone la pantalla. */
    var onTakesOver: (() -> Unit)? = null

    private lateinit var app: Context
    private var started = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var logic: BtLogic
    private var lastAsk = 0L

    /** Android Auto / CarPlay conectado (avisos de Tlink5): la música del móvil va por ahí, no por el Bluetooth. */
    var projection = false
        private set

    /** La pantalla de Android Auto / CarPlay está delante (no basta con que el móvil esté conectado). */
    var projectionOnScreen = false
        private set
    private var audibleTicks = 0
    private var pausedAt = -60_000L

    private fun now() = SystemClock.elapsedRealtime()

    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        logic = BtLogic(now())
        BtLog.start(app)
        val f = IntentFilter().apply {
            for (a in listOf(SEND_ID3, SEND_PAIR, CONNECTED, DISCONNECTED, ZLINK, CHOSEN)) addAction(a)
        }
        ContextCompat.registerReceiver(app, receiver, f, ContextCompat.RECEIVER_EXPORTED)
        CarLights.onBt = { play, t ->
            BtLog.change("0x9F00", "0x9F00 ${if (play) "sonando" else "en pausa"}")
            if (logic.onMcu(now(), play, t)) query()
        }
        CarLights.onSource = { s -> BtLog.add("fuente de la unidad (0x301): $s") }
        bind()
        query()
        main.post(ticker)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, i: Intent) {
            when (i.action) {
                SEND_ID3 -> logic.onId3(
                    now(), i.getStringExtra("musicTitle"), i.getStringExtra("musicArtist"),
                    i.getIntExtra("musicProgress", 0), i.getIntExtra("musicDuration", 0),
                )
                SEND_PAIR -> phone = i.getStringExtra("pairName")?.trim() ?: ""
                CONNECTED -> {
                    BtLog.add("móvil conectado")
                    logic.onConnected(now())
                    main.postDelayed({ query() }, 1500)
                }
                DISCONNECTED -> {
                    BtLog.add("móvil desconectado")
                    phone = ""
                    logic.onDisconnected()
                }
                CHOSEN -> {
                    BtLog.add("Bluetooth elegido en Música")
                    CarLights.musicPlaying = false // Música se acaba de pausar; su aviso puede llegar después
                    showBt()
                }
                ZLINK -> {
                    val s = i.getStringExtra("status") ?: return
                    BtLog.change("tlink", "Tlink5: $s ${i.getStringExtra("phoneMode") ?: ""}")
                    when (s) {
                        "CONNECTED", "MAIN_AUDIO_START" -> projection = true
                        "DISCONNECT", "EXIT" -> {
                            projection = false
                            projectionOnScreen = false
                        }
                    }
                    when (s) {
                        "ENTER", "MAIN_PAGE_SHOW" -> projectionOnScreen = true
                        "MAIN_PAGE_HIDDEN", "DISCONNECT", "EXIT" -> projectionOnScreen = false
                    }
                }
            }
        }
    }

    /** Pide los datos: a partir de ahí com.tw.bt los repite cada segundo. */
    fun query() {
        if (!started) return
        lastAsk = now()
        send(Intent(GET_ID3))
        send(Intent(GET_PAIR))
    }

    private val ticker = object : Runnable {
        override fun run() {
            runCatching { tick() }
            main.postDelayed(this, 500)
        }
    }

    private var sourceAskedAt = 0L

    private fun askSource() {
        sourceAskedAt = now()
        CarLights.write(0x301, 255)
    }

    private fun tick() {
        val t = now()
        val start = logic.tick(t)
        title = logic.title
        artist = logic.artist
        durationMs = logic.durationMs
        positionMs = logic.position(t)
        if (playing != logic.playing) {
            playing = logic.playing
            BtLog.add("el móvil ${if (playing) "reproduce" else "se para"}")
        }
        // Si com.tw.bt se reinicia deja de avisar: se le vuelve a pedir.
        if (t - lastAsk > 60_000 || (logic.stale(t) && t - lastAsk > 10_000)) query()
        // La unidad avisa al cambiar de fuente, pero no está comprobado que lo haga siempre: con el móvil sonando se le pregunta.
        if (playing && t - sourceAskedAt > 5000) askSource()
        if (start != BtLogic.Start.NONE) onPhoneStarted(start)
        // La unidad dice que se oye el Bluetooth y el móvil reproduce desde hace 3 s, aunque lo haya puesto otra app
        // (la de fábrica, el volante): el panel debe mostrarlo.
        val heard = playing && CarLights.source == SRC_BT && !CarLights.musicPlaying && !projection && t - pausedAt > 8000
        audibleTicks = if (heard) audibleTicks + 1 else 0
        if (audibleTicks >= 6) showBt()
    }

    // ------------------------------------------------------------ quién se oye

    private fun onPhoneStarted(start: BtLogic.Start) {
        val audible = CarLights.source == SRC_BT
        val last = app.getSharedPreferences("launcher", Context.MODE_PRIVATE).getString("source", "")
        val why = when {
            projection -> "va por Android Auto"
            CarLights.musicPlaying -> "está sonando Música"
            // El móvil se pone solo al conectarse: no le quita el sitio a la radio ni a Música.
            start == BtLogic.Start.AUTO && last != "BT" && !audible -> "se ha puesto solo al conectarse"
            else -> null
        }
        BtLog.add("el móvil empieza ($start, fuente ${CarLights.source}): " + (why?.let { "no se cambia, $it" } ?: "pasa a oírse"))
        if (why != null) return
        takeSource() // siempre: si ya era la fuente no pasa nada, y el dato de la unidad puede estar atrasado
        showBt()
    }

    private fun showBt() {
        main.removeCallbacks(forcePause)
        app.getSharedPreferences("launcher", Context.MODE_PRIVATE).edit().putString("source", "BT").apply()
        onTakesOver?.invoke()
    }

    /** Pide a la unidad que se oiga el Bluetooth y comprueba que lo ha hecho; si no, lo repite una vez. */
    private fun takeSource() {
        main.removeCallbacks(forcePause)
        CarLights.write(MSG_REQUEST, 192, SRC_BT)
        main.removeCallbacks(checkSource)
        main.postDelayed(checkSource, 1500)
    }

    private val checkSource = Runnable {
        val s = CarLights.source
        if (s != null && s != SRC_BT && playing && !CarLights.musicPlaying && !projection) {
            BtLog.add("la unidad sigue en la fuente $s: se repite la petición")
            CarLights.write(MSG_REQUEST, 192, SRC_BT)
        }
    }

    /**
     * Se ha elegido otra cosa (abrir la Radio, sonar Música): el móvil se pausa. Si no, seguiría reproduciendo
     * sin oírse y volvería a aparecer en el panel.
     */
    fun pauseForOther() {
        main.removeCallbacks(checkSource)
        if (!started) return
        pausedAt = now()
        audibleTicks = 0
        main.postDelayed({ askSource() }, 1000)
        if (!playing || projection) return
        BtLog.add("se pausa el móvil (suena otra cosa)")
        btmsg(6) // pausa solo si suena
        main.removeCallbacks(forcePause)
        main.postDelayed(forcePause, 3000)
    }

    /** El móvil sigue avanzando 3 s después de pedirle la pausa: se le manda por la otra vía (que alterna, por eso solo una vez). */
    private val forcePause = Runnable {
        val other = CarLights.musicPlaying || CarLights.source != SRC_BT
        if (playing && other && !projection && logic.movedSince(now() - 1500)) xt(XT_PLAY)
    }

    // ------------------------------------------------------------ mandos

    fun playPause() {
        val was = playing
        if (!was) takeSource()
        BtLog.add(if (was) "botón pausa" else "botón reproducir")
        if (!xt(XT_PLAY)) {
            btmsg(1)
            return
        }
        val t = now()
        main.postDelayed({
            // 5 y 6 solo actúan si hace falta: no deshacen lo que ya haya funcionado.
            if (was && playing && (!logic.sendsTime || logic.movedSince(t + 1500))) btmsg(6)
            if (!was && !playing) btmsg(5)
        }, 3000)
    }

    fun next() = skip(XT_NEXT, 3)
    fun previous() = skip(XT_PREV, 4)

    private fun skip(code: Int, msg: Int) {
        val t0 = title
        val p0 = logic.rawPosition
        if (!xt(code)) {
            btmsg(msg)
            return
        }
        main.postDelayed({
            // Ni cambió la canción ni volvió a empezar: se manda por la otra vía.
            if (playing && logic.sendsTime && title == t0 && p0 >= 0 && logic.rawPosition > p0 + 1500) {
                BtLog.add("el botón no hizo efecto por el servicio: se manda por aviso")
                btmsg(msg)
            }
        }, 3000)
    }

    private fun btmsg(msg: Int) = send(Intent(BTMSG).putExtra("msg", msg))

    private fun send(i: Intent) {
        runCatching { app.sendBroadcast(i.setPackage(Pkg.TELEFONO)) }
    }

    // ------------------------------------------------------------ servicio de órdenes de la unidad

    private var binder: IBinder? = null
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            binder = b
            BtLog.add("servicio de órdenes conectado")
        }

        override fun onServiceDisconnected(n: ComponentName?) {
            binder = null // Android lo reconecta solo
        }

        override fun onBindingDied(n: ComponentName?) = drop()
        override fun onNullBinding(n: ComponentName?) = drop()
    }

    private fun drop() {
        binder = null
        if (bound) runCatching { app.unbindService(conn) }
        bound = false
    }

    private fun bind() {
        if (bound) return
        bound = runCatching {
            app.bindService(Intent(XT_ACTION).setPackage(XT_PKG), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) BtLog.add("el servicio de órdenes no está disponible")
    }

    private fun xt(code: Int): Boolean {
        val b = binder
        if (b == null || !b.isBinderAlive) {
            bind()
            return false
        }
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(XT_IFACE)
            val ok = b.transact(code, d, r, 0)
            r.readException()
            ok
        } catch (e: Exception) {
            BtLog.add("orden $code rechazada: ${e.javaClass.simpleName}")
            false
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    private const val SRC_BT = 8
    private const val MSG_REQUEST = 0x9E11
    private const val XT_PKG = "com.tw.service.xt"
    private const val XT_ACTION = "com.tw.service.xt.CommandService.Bind"
    private const val XT_IFACE = "com.tw.service.xt.aidl.ITWCommandAidl"
    private const val XT_PLAY = 23
    private const val XT_PREV = 24
    private const val XT_NEXT = 25
    private const val BTMSG = "com.tw.launcher.btmsg"
    private const val GET_ID3 = "com.unisound.intent.action.GET_ID3_INFO"
    private const val SEND_ID3 = "com.unisound.intent.action.SEND_ID3_INFO"
    private const val GET_PAIR = "com.unisound.intent.action.GET_PAIR_INFO"
    private const val SEND_PAIR = "com.unisound.intent.action.SEND_PAIR_INFO"
    private const val CONNECTED = "com.android.bt.connected"
    private const val DISCONNECTED = "com.android.bt.disconnected"
    private const val ZLINK = "com.zjinnova.zlink"
    /** Lo manda Música al pulsar su botón Bluetooth. */
    private const val CHOSEN = "com.radiocoche.musica.BLUETOOTH"
}
