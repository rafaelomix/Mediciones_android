package com.navartek.mediciones

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Conexión WiFi con el Leica DISTO S910 (modo Hotspot del DISTO).
 * Protocolo TCP en el puerto 22222, con comandos de texto terminados en \r
 * (según el script público de W. Vollprecht y T. Homberger, 2017):
 *   gb\r, get8\r  -> dispara la medida
 *   mp\r          -> "HZ_sup V_sup HZ_inf V_inf distancia" (radianes y metros, cada valor con 3 letras delante)
 *   mi\r          -> giroscopio (roll, pitch, yaw)
 */
class DistoWifi(private val ctx: Context, private val emitir: (Map<String, Any?>) -> Unit) {

    companion object { const val PUERTO = 22222 }

    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val hilo = Executors.newSingleThreadExecutor()
    private val prefs = ctx.getSharedPreferences("mediciones", Context.MODE_PRIVATE)

    private var red: Network? = null
    private var callbackRed: ConnectivityManager.NetworkCallback? = null
    var ip: String? = null; private set
    var conectado = false; private set
    private val escuchando = AtomicBoolean(false)
    private var redMovil: Network? = null
    private var cbMovil: ConnectivityManager.NetworkCallback? = null
    private var ultimoMp: DoubleArray? = null

    private fun log(m: String) = emitir(mapOf("t" to "log", "m" to "[wifi] $m"))
    private fun estado(e: String) = emitir(mapOf("t" to "estado", "e" to e, "via" to "wifi", "nombre" to "DISTO S910 (WiFi)"))

    // ---------------- Conectar ----------------
    /** El móvil ya está conectado al WiFi del DISTO (desde Ajustes de Android). */
    fun conectarRedActual() {
        estado("busy")
        @Suppress("DEPRECATION")
        val wifis = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        // el del DISTO no tiene internet: se prefiere ese
        val wifi = wifis.firstOrNull { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == false } ?: wifis.firstOrNull()
        if (wifi == null) {
            emitir(mapOf("t" to "error", "m" to "El móvil no está conectado a ningún WiFi. Conéctalo al WiFi del DISTO en Ajustes, o usa 'Elegir red del DISTO'."))
            estado("off"); return
        }
        red = wifi
        hilo.execute { buscarDisto() }
    }

    /** La app pide a Android conectarse a la red del DISTO (Android 10 o superior). Sin clave o con clave. */
    fun conectarEligiendoRed(prefijo: String, clave: String?) {
        if (Build.VERSION.SDK_INT < 29) { conectarRedActual(); return }
        estado("busy")
        soltarRed()
        val pet = try {
            // Android no deja buscar "cualquier red": filtramos por el principio del nombre (p. ej. "DISTO")
            val esp = WifiNetworkSpecifier.Builder().setSsidPattern(PatternMatcher(prefijo.ifBlank { "DISTO" }, PatternMatcher.PATTERN_PREFIX))
            if (!clave.isNullOrEmpty()) esp.setWpa2Passphrase(clave)
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(esp.build())
                .build()
        } catch (e: Exception) {
            emitir(mapOf("t" to "error", "m" to "No se pudo preparar la conexión WiFi: ${e.message}")); estado("off"); return
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { red = network; log("red del DISTO disponible"); hilo.execute { buscarDisto() } }
            override fun onUnavailable() { emitir(mapOf("t" to "error", "m" to "No se conectó a la red del DISTO")); estado("off") }
            override fun onLost(network: Network) { if (network == red) { conectado = false; escuchando.set(false); log("red perdida"); estado("off") } }
        }
        callbackRed = cb
        cm.requestNetwork(pet, cb)
    }

    private fun soltarRed() {
        callbackRed?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) { } }
        callbackRed = null
    }

    /**
     * El WiFi del DISTO no tiene internet. Para que la web siga funcionando, todo el tráfico de la app
     * (la web) va por los datos móviles; las conexiones al DISTO usan explícitamente la red WiFi.
     */
    /** ¿La red actual es un WiFi sin internet (como el del DISTO)? */
    fun wifiSinInternet(): Boolean {
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Red para salir a internet mientras se está en el WiFi del DISTO (datos móviles), o null. */
    fun redInternet(): Network? {
        redMovil?.let { return it }
        // buscar cualquier red con internet comprobado que no sea el WiFi del DISTO
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val c = cm.getNetworkCapabilities(n)
            n != red && c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }

    fun usarDatosMoviles() {
        if (cbMovil != null) return
        val pet = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                redMovil = network
                cm.bindProcessToNetwork(network)
                log("internet de la web por datos móviles")
            }
            override fun onLost(network: Network) {
                if (network == redMovil) { cm.bindProcessToNetwork(null); redMovil = null; log("datos móviles perdidos") }
            }
        }
        cbMovil = cb
        try { cm.requestNetwork(pet, cb) } catch (e: Exception) { cbMovil = null; log("no se pudieron usar los datos móviles: ${e.message}") }
    }

    private fun soltarDatosMoviles() {
        cm.bindProcessToNetwork(null)
        cbMovil?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) { } }
        cbMovil = null; redMovil = null
    }

    fun desconectar() {
        escuchando.set(false)
        conectado = false
        hilo.execute { cerrarSocket() }
        soltarDatosMoviles()
        soltarRed()
        red = null
        estado("off")
    }

    /** Busca la IP del DISTO: la puerta de enlace de la red, la última usada, la del script y, si no, toda la subred. */
    private fun buscarDisto() {
        val n = red ?: return
        val lp = cm.getLinkProperties(n)
        val candidatos = LinkedHashSet<String>()
        prefs.getString("ip_disto", null)?.let { candidatos.add(it) }
        lp?.routes?.forEach { r -> r.gateway?.let { g -> if (g is Inet4Address && !g.isAnyLocalAddress) candidatos.add(g.hostAddress!!) } }
        if (Build.VERSION.SDK_INT >= 30) lp?.dhcpServerAddress?.let { candidatos.add(it.hostAddress!!) }
        candidatos.add("192.168.87.81"); candidatos.add("192.168.87.1")
        log("probando ${candidatos.joinToString()}")
        for (c in candidatos) if (probar(n, c, 1500)) { encontrado(c); return }

        // barrido de la subred
        val mia = lp?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress
        if (mia != null) {
            val base = mia.substringBeforeLast(".")
            log("buscando en $base.1-254…")
            val pool = Executors.newFixedThreadPool(32)
            var hallada: String? = null
            val tareas = (1..254).map { i ->
                pool.submit(Runnable {
                    val c = "$base.$i"
                    if (hallada == null && c != mia && probar(n, c, 400)) synchronized(this) { if (hallada == null) hallada = c }
                })
            }
            tareas.forEach { try { it.get() } catch (_: Exception) { } }
            pool.shutdown()
            hallada?.let { encontrado(it); return }
        }
        emitir(mapOf("t" to "error", "m" to "No encuentro el DISTO en el puerto $PUERTO. ¿Está en modo WLAN Hotspot y el móvil conectado a su red?"))
        estado("off")
    }

    private fun probar(n: Network, host: String, ms: Int): Boolean = try {
        n.socketFactory.createSocket().use { s -> s.connect(InetSocketAddress(host, PUERTO), ms); true }
    } catch (_: Exception) { false }

    private fun encontrado(host: String) {
        ip = host; conectado = true
        prefs.edit().putString("ip_disto", host).apply()
        log("DISTO encontrado en $host:$PUERTO")
        // si el WiFi del DISTO no da internet, la web pasa a usar los datos móviles
        val cap = red?.let { cm.getNetworkCapabilities(it) }
        if (cap == null || !cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) usarDatosMoviles()
        estado("on")
    }

    // ---------------- Órdenes (una sola conexión TCP abierta) ----------------
    // El DISTO contesta "orden: clave:valor clave:valor ..." terminado en \r.
    // Códigos (como Leica GSI): 21 = ángulo horizontal (rad), 22 = ángulo vertical desde el cénit (rad),
    // 31 = distancia inclinada (m). Error: "orden: @Exxx".
    private var sock: Socket? = null

    private fun abrir(): Socket {
        sock?.let { if (it.isConnected && !it.isClosed) return it }
        val n = red ?: throw IllegalStateException("sin red")
        val host = ip ?: throw IllegalStateException("sin DISTO")
        val s = n.socketFactory.createSocket()
        s.connect(InetSocketAddress(host, PUERTO), 3000)
        s.tcpNoDelay = true
        sock = s
        return s
    }

    private fun cerrarSocket() { try { sock?.close() } catch (_: Exception) { }; sock = null }

    /** Manda una orden y espera su línea de respuesta (la que empieza por "orden:"). */
    private fun orden(cmd: String, esperaMs: Long): String? {
        for (intento in 0..1) {
            try {
                val s = abrir()
                val inp = s.getInputStream()
                // descartar restos de respuestas anteriores
                while (inp.available() > 0) {
                    val b = ByteArray(inp.available()); val n = inp.read(b)
                    if (n > 0) log("resto: " + String(b, 0, n, Charsets.ISO_8859_1).trim().replace("\r", " | "))
                }
                s.getOutputStream().apply { write((cmd + "\r").toByteArray(Charsets.ISO_8859_1)); flush() }
                val fin = System.currentTimeMillis() + esperaMs
                val sb = StringBuilder(); val buf = ByteArray(2048)
                while (System.currentTimeMillis() < fin) {
                    s.soTimeout = maxOf(50L, fin - System.currentTimeMillis()).toInt()
                    val n = try { inp.read(buf) } catch (_: SocketTimeoutException) { break }
                    if (n < 0) throw java.io.IOException("conexión cerrada por el DISTO")
                    sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                    // líneas completas
                    val completas = sb.split('\r', '\n').dropLast(1).map { it.trim() }.filter { it.isNotEmpty() }
                    val mia = completas.firstOrNull { it.startsWith("$cmd:") }
                    if (mia != null) { log("$cmd -> $mia"); return mia }
                }
                log("$cmd -> (sin respuesta) ${sb.toString().trim()}")
                return null
            } catch (e: java.io.IOException) {
                cerrarSocket()
                if (intento == 1) throw e
                log("reconectando…")
            }
        }
        return null
    }

    /** "mp: 21:3.02 22:1.60 31:5.03" -> {21=3.02, 22=1.60, 31=5.03} */
    private fun claves(r: String): Map<String, Double> =
        Regex("(\\d+):([-+0-9.eE]+)").findAll(r).associate { it.groupValues[1] to (it.groupValues[2].toDoubleOrNull() ?: Double.NaN) }

    private fun textoError(codigo: String): String = when (codigo) {
        "203" -> "orden no válida"
        "204" -> "error de cálculo"
        "240" -> "error de transmisión"
        "252" -> "temperatura demasiado alta"
        "253" -> "temperatura demasiado baja"
        "255" -> "señal de retorno débil (superficie lejana u oscura)"
        "256" -> "señal de retorno demasiado fuerte (superficie muy reflectante)"
        "257" -> "demasiada luz de fondo"
        "258" -> "fuera del rango de medida"
        "260" -> "haz láser interrumpido"
        else -> "error E$codigo"
    }

    /** Pide un punto P2P al DISTO (dispara el láser) y lo manda a la web. */
    fun medir() {
        if (!conectado) return
        hilo.execute {
            try {
                emitir(mapOf("t" to "log", "m" to "[wifi] midiendo…"))
                val r = orden("mp", 20000)
                if (r == null) { emitir(mapOf("t" to "error", "m" to "El DISTO no ha devuelto la medida")); return@execute }
                Regex("@E(\\d+)").find(r)?.let { emitir(mapOf("t" to "error", "m" to "DISTO: " + textoError(it.groupValues[1]))); return@execute }
                val k = claves(r)
                val hz = k["21"]; val vz = k["22"]; val dist = k["31"]
                if (hz == null || vz == null || dist == null || !(dist > 0)) { emitir(mapOf("t" to "error", "m" to "Respuesta del DISTO no reconocida: $r")); return@execute }
                emitir(mapOf(
                    "t" to "p2p",
                    "mm" to Math.round(dist * 10000.0) / 10.0,
                    "hz" to Math.toDegrees(hz),
                    "v" to 90.0 - Math.toDegrees(vz),   // inclinación sobre la horizontal
                    "raw" to r
                ))
            } catch (e: Exception) {
                emitir(mapOf("t" to "error", "m" to "Error al medir por WiFi: ${e.message}"))
            }
        }
    }

    /** (Se quitó la escucha: "mp" dispara el láser, así que no se puede preguntar cada segundo.) */
    fun escuchar(si: Boolean) { if (si) log("la escucha no está disponible en este DISTO: usa Medir o el botón de volumen") }

    /** Consola de pruebas: manda una orden cualquiera y muestra la respuesta en el registro. */
    fun comando(cmd: String) {
        hilo.execute {
            try { orden(cmd, if (cmd.startsWith("m")) 20000 else 4000) } catch (e: Exception) { log("error: ${e.message}") }
        }
    }
}
