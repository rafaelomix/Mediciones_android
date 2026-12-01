package com.navartek.mediciones

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import java.io.InputStream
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
        val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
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

    // ---------------- Comandos ----------------
    private fun leerRespuesta(inp: InputStream, s: Socket, esperaMs: Int): String {
        s.soTimeout = esperaMs
        val sb = StringBuilder()
        val buf = ByteArray(4096)
        try {
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                // tras recibir algo, esperar un poco más por si llega el resto
                if (sb.contains('\r') || sb.contains('\n')) { s.soTimeout = 250 }
            }
        } catch (_: SocketTimeoutException) { }
        return sb.toString()
    }

    /** Abre una conexión, manda los comandos en orden y devuelve las respuestas. */
    private fun sesion(comandos: List<Pair<String, Int>>): List<String> {
        val n = red ?: throw IllegalStateException("sin red")
        val host = ip ?: throw IllegalStateException("sin DISTO")
        n.socketFactory.createSocket().use { s ->
            s.connect(InetSocketAddress(host, PUERTO), 3000)
            val out = s.getOutputStream(); val inp = s.getInputStream()
            return comandos.map { (cmd, espera) ->
                out.write((cmd + "\r").toByteArray(Charsets.ISO_8859_1)); out.flush()
                val r = leerRespuesta(inp, s, espera)
                log("$cmd -> ${r.trim().replace("\r", " | ").replace("\n", " ")}")
                r
            }
        }
    }

    /** Números de la respuesta de "mp": como en el script, valores 1..5 separados por espacios, con 3 letras delante. */
    private fun valoresMp(r: String): DoubleArray? {
        val partes = r.trim().split(Regex("\\s+"))
        fun num(p: String) = (if (p.length > 3) p.substring(3) else p).replace(',', '.').toDoubleOrNull()
        if (partes.size >= 6) {
            val v = partes.subList(1, 6).map { num(it) }
            if (v.all { it != null }) return v.map { it!! }.toDoubleArray()
        }
        val todos = partes.mapNotNull { num(it) }
        return if (todos.size >= 5) todos.take(5).toDoubleArray() else null
    }

    /** Convierte la respuesta de "mp" en un punto y lo manda a la web. */
    private fun emitirPunto(r: String): Boolean {
        val v = valoresMp(r) ?: run { log("respuesta mp no reconocida"); return false }
        val hz = (v[0] + v[2]) / 2.0
        val vz = (v[1] + v[3]) / 2.0          // ángulo vertical desde el cénit
        val dist = v[4]                         // metros
        if (!(dist > 0)) { log("sin distancia en mp"); return false }
        ultimoMp = v
        emitir(mapOf(
            "t" to "p2p",
            "mm" to Math.round(dist * 10000.0) / 10.0,
            "hz" to Math.toDegrees(hz),
            "v" to 90.0 - Math.toDegrees(vz),   // inclinación sobre la horizontal
            "raw" to r.trim()
        ))
        return true
    }

    /** Dispara una medida desde el móvil y recoge el punto. */
    fun medir() {
        if (!conectado) return
        hilo.execute {
            try {
                val r = sesion(listOf("gb" to 1500, "get8" to 6000, "gb" to 1500, "get8" to 6000, "mi" to 1500, "mp" to 2000))
                emitirPunto(r.last())
            } catch (e: Exception) {
                emitir(mapOf("t" to "error", "m" to "Error al medir por WiFi: ${e.message}"))
            }
        }
    }

    /** Pregunta "mp" cada segundo; si cambia, es que se ha medido con el botón del DISTO. */
    fun escuchar(si: Boolean) {
        if (!si) { escuchando.set(false); log("escucha parada"); return }
        if (!conectado || !escuchando.compareAndSet(false, true)) return
        log("escuchando el botón del DISTO")
        Thread {
            var errores = 0
            while (escuchando.get() && conectado) {
                try {
                    val r = sesion(listOf("mp" to 1500)).first()
                    val v = valoresMp(r)
                    val previo = ultimoMp
                    if (v != null && previo != null && (0 until 5).any { Math.abs(v[it] - previo[it]) > 1e-6 }) emitirPunto(r)
                    else if (v != null && previo == null) ultimoMp = v   // primera lectura: solo referencia
                    errores = 0
                } catch (e: Exception) {
                    if (++errores >= 5) { emitir(mapOf("t" to "error", "m" to "Escucha detenida: ${e.message}")); escuchando.set(false) }
                }
                Thread.sleep(1000)
            }
        }.start()
    }

    /** Consola de pruebas: manda un comando cualquiera y muestra la respuesta en el registro. */
    fun comando(cmd: String) {
        hilo.execute {
            try { sesion(listOf(cmd to 4000)) } catch (e: Exception) { log("error: ${e.message}") }
        }
    }
}
