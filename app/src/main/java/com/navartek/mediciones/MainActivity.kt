package com.navartek.mediciones

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var disto: DistoBle
    private lateinit var wifi: DistoWifi
    private lateinit var voz: Voz
    private val prefs by lazy { getSharedPreferences("mediciones", Context.MODE_PRIVATE) }

    private val hiloRed = Executors.newFixedThreadPool(3)
    private var callbackArchivos: ValueCallback<Array<Uri>>? = null
    private var uriFotoCamara: Uri? = null
    private var accionTrasPermisos: (() -> Unit)? = null

    // ---------------- Arranque ----------------
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        disto = DistoBle(this) { evento -> enviarAWeb(evento) }
        wifi = DistoWifi(this) { evento -> enviarAWeb(evento) }
        voz = Voz(this, { runOnUiThread { medirAhora("voz") } }) { evento -> enviarAWeb(evento) }

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            setSupportZoom(false)
            userAgentString = "$userAgentString MedicionesApp/${BuildConfig.VERSION_NAME}"
        }
        web.addJavascriptInterface(PuenteDisto(), "AndroidDisto")
        web.addJavascriptInterface(PuenteApp(), "AndroidApp")
        web.webViewClient = Cliente()
        web.webChromeClient = Chrome()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else if (wifi.wifiSinInternet()) {
            // ya estamos en el WiFi del DISTO: la web irá por datos móviles
            wifi.usarDatosMoviles()
            web.postDelayed({ web.loadUrl(urlWeb()) }, 2500)
        } else web.loadUrl(urlWeb())
    }

    /** Botón de bajar volumen = Medir (solo con el DISTO conectado). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && (wifi.conectado || disto.conectado)) {
            if (event?.repeatCount == 0) medirAhora("botón de volumen")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); web.saveState(outState) }
    override fun onDestroy() { voz.activar(false); disto.desconectar(); wifi.desconectar(); web.destroy(); super.onDestroy() }
    override fun onPause() { super.onPause(); if (voz.estaActiva) voz.pausar() }
    override fun onResume() { super.onResume(); if (voz.estaActiva) voz.reanudar() }

    /** Dispara una medida por WiFi o Bluetooth (botón de volumen, voz). */
    private fun medirAhora(origen: String) {
        if (!(wifi.conectado || disto.conectado)) { enviarAWeb(mapOf("t" to "error", "m" to "Conecta primero el DISTO")); return }
        if (wifi.conectado) wifi.medir() else disto.medir()
        enviarAWeb(mapOf("t" to "log", "m" to "$origen: medir"))
    }

    private fun urlWeb(): String = prefs.getString("url", null) ?: BuildConfig.URL_WEB

    // ---------------- Mensajes a la web ----------------
    private fun enviarAWeb(evento: Map<String, Any?>) {
        val json = JSONObject(evento.mapValues { it.value ?: JSONObject.NULL }).toString()
        runOnUiThread {
            if (evento["t"] == "estado") {
                if (evento["e"] == "on") window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            web.evaluateJavascript("window.__distoNativo && window.__distoNativo($json)", null)
        }
    }

    // ---------------- Permisos Bluetooth ----------------
    private val pedirPermisos = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) accionTrasPermisos?.invoke()
        else {
            Toast.makeText(this, "Sin ese permiso no se puede continuar", Toast.LENGTH_LONG).show()
            enviarAWeb(mapOf("t" to "cancelado"))
        }
        accionTrasPermisos = null
    }
    private val activarBt = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (disto.adaptador?.isEnabled == true) elegirDisto() else enviarAWeb(mapOf("t" to "cancelado"))
    }

    private fun permisosBt(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun permisosWifi(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun conPermisosWifi(accion: () -> Unit) {
        val faltan = permisosWifi().filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (faltan.isEmpty()) accion() else { accionTrasPermisos = accion; pedirPermisos.launch(faltan.toTypedArray()) }
    }

    private fun conPermisos(accion: () -> Unit) {
        val faltan = permisosBt().filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (faltan.isEmpty()) accion() else { accionTrasPermisos = accion; pedirPermisos.launch(faltan.toTypedArray()) }
    }

    // ---------------- Elegir DISTO ----------------
    @SuppressLint("MissingPermission")
    private fun elegirDisto() {
        val ad = disto.adaptador
        if (ad == null) { Toast.makeText(this, "Este aparato no tiene Bluetooth", Toast.LENGTH_LONG).show(); enviarAWeb(mapOf("t" to "cancelado")); return }
        if (!ad.isEnabled) { activarBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); return }

        val encontrados = ArrayList<BluetoothDevice>()
        val nombres = ArrayList<String>()
        val adaptadorLista = ArrayAdapter(this, android.R.layout.simple_list_item_1, nombres)
        val ultimo = prefs.getString("ultimo_disto", null)
        var elegido = false

        val dialogo = AlertDialog.Builder(this)
            .setTitle("Buscando DISTO… (enciende su Bluetooth)")
            .setAdapter(adaptadorLista) { _, i ->
                elegido = true
                val d = encontrados[i]
                prefs.edit().putString("ultimo_disto", d.address).apply()
                disto.conectar(d)
            }
            .setNegativeButton("Cancelar") { _, _ -> }
            .setOnDismissListener {
                disto.pararBusqueda()
                if (!elegido) enviarAWeb(mapOf("t" to "cancelado"))
            }
            .create()
        val progreso = ProgressBar(this).apply { isIndeterminate = true; setPadding(0, 30, 0, 30) }
        dialogo.show()
        dialogo.listView?.addFooterView(progreso, null, false)

        disto.buscar({ d, nombre, rssi ->
            encontrados.add(d)
            nombres.add("$nombre${if (d.address == ultimo) "  (último usado)" else ""}\n${d.address}  ·  señal $rssi")
            adaptadorLista.notifyDataSetChanged()
            dialogo.setTitle("Elige tu DISTO")
        }, {
            progreso.visibility = View.GONE
            if (encontrados.isEmpty() && dialogo.isShowing) dialogo.setTitle("No se encuentra ningún DISTO. Enciéndelo y vuelve a intentarlo.")
        })
    }

    // ---------------- Puentes JavaScript ----------------
    inner class PuenteDisto {
        @JavascriptInterface fun disponible(): Boolean = true
        @JavascriptInterface fun conectar() { runOnUiThread { conPermisos { elegirDisto() } } }
        @JavascriptInterface fun desconectar() { runOnUiThread { disto.desconectar() } }
        @JavascriptInterface fun medir(): Boolean = if (wifi.conectado) { wifi.medir(); true } else disto.medir()
        @JavascriptInterface fun conectado(): Boolean = disto.conectado || wifi.conectado

        // ---- WiFi (S910) ----
        @JavascriptInterface fun wifiDisponible(): Boolean = true
        /** modo "actual": el móvil ya está en el WiFi del DISTO. modo "elegir": Android muestra la lista de redes. */
        @JavascriptInterface fun wifiConectar(modo: String, clave: String, nombre: String) {
            runOnUiThread {
                if (disto.conectado) disto.desconectar()
                if (modo == "elegir") conPermisosWifi { wifi.conectarEligiendoRed(nombre, clave.ifEmpty { null }) } else wifi.conectarRedActual()
            }
        }
        @JavascriptInterface fun wifiDesconectar() { runOnUiThread { wifi.desconectar() } }
        @JavascriptInterface fun wifiEscuchar(si: Boolean) { wifi.escuchar(si) }
        @JavascriptInterface fun wifiComando(cmd: String) { wifi.comando(cmd) }
        @JavascriptInterface fun wifiConectado(): Boolean = wifi.conectado
    }

    inner class PuenteApp {
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface fun guardarArchivo(nombre: String, mime: String, base64: String) {
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                runOnUiThread { guardarEnDescargas(nombre, mime.ifEmpty { "application/octet-stream" }, bytes) }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "No se pudo guardar: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }

        @JavascriptInterface fun imprimir(titulo: String) {
            runOnUiThread {
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                val nombre = titulo.ifEmpty { "Informe" }
                pm.print(nombre, web.createPrintDocumentAdapter(nombre), PrintAttributes.Builder().build())
            }
        }

        @JavascriptInterface fun cambiarServidor() { runOnUiThread { dialogoServidor() } }

        // ---- Voz ----
        @JavascriptInterface fun vozDisponible(): Boolean = voz.disponible()
        @JavascriptInterface fun vozActivar(si: Boolean) {
            runOnUiThread {
                if (!si) { voz.activar(false); return@runOnUiThread }
                val permiso = Manifest.permission.RECORD_AUDIO
                if (ContextCompat.checkSelfPermission(this@MainActivity, permiso) == PackageManager.PERMISSION_GRANTED) voz.activar(true)
                else { accionTrasPermisos = { voz.activar(true) }; pedirPermisos.launch(arrayOf(permiso)) }
            }
        }

        /**
         * Petición al servidor hecha por la app (no por la web), saliendo por los datos móviles.
         * La usa la web mientras el móvil está en el WiFi del DISTO, que no tiene internet.
         */
        @JavascriptInterface fun peticion(id: String, url: String, metodo: String, token: String, cuerpo: String) {
            hiloRed.execute {
                var codigo = 0
                var texto = ""
                try {
                    val red = wifi.redInternet()
                    val u = URL(url)
                    val c = ((red?.openConnection(u)) ?: u.openConnection()) as HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 30000
                    c.requestMethod = metodo
                    c.setRequestProperty("X-Token", token)
                    if (cuerpo.isNotEmpty()) {
                        c.doOutput = true
                        c.setRequestProperty("Content-Type", "application/json")
                        c.outputStream.use { it.write(cuerpo.toByteArray(Charsets.UTF_8)) }
                    }
                    codigo = c.responseCode
                    texto = (if (codigo < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                    c.disconnect()
                } catch (e: Exception) {
                    codigo = 0; texto = e.message ?: "error de red"
                }
                val js = "window.__respNativa && window.__respNativa(${JSONObject.quote(id)}, $codigo, ${JSONObject.quote(texto)})"
                runOnUiThread { web.evaluateJavascript(js, null) }
            }
        }
    }

    // ---------------- Guardar archivos (DXF, ZIP, CSV, JPG) ----------------
    private fun guardarEnDescargas(nombre: String, mime: String, bytes: ByteArray) {
        var uri: Uri? = null
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val valores = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, nombre)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Mediciones")
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, valores)
                uri?.let { u -> contentResolver.openOutputStream(u)?.use { it.write(bytes) } }
            }
        } catch (_: Exception) { uri = null }

        // Copia para compartir (y único guardado en Android 9 o inferior)
        val dir = File(cacheDir, "exportados").apply { mkdirs() }
        val f = File(dir, nombre).apply { writeBytes(bytes) }
        val uriCompartir = FileProvider.getUriForFile(this, "$packageName.archivos", f)

        AlertDialog.Builder(this)
            .setTitle("Archivo listo")
            .setMessage(if (uri != null) "$nombre\n\nGuardado en Descargas/Mediciones." else "$nombre\n\nPulsa Compartir para enviarlo o guardarlo.")
            .setPositiveButton("Compartir") { _, _ ->
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uriCompartir)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(i, "Enviar $nombre"))
            }
            .setNeutralButton("Abrir") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uriCompartir, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "No hay ninguna app para abrir este archivo", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("OK", null)
            .show()
    }

    // ---------------- Fotos: cámara y galería ----------------
    private val elegirArchivos = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val cb = callbackArchivos ?: return@registerForActivityResult
        callbackArchivos = null
        var uris: Array<Uri>? = null
        if (r.resultCode == RESULT_OK) {
            val datos = r.data
            uris = when {
                datos?.clipData != null -> Array(datos.clipData!!.itemCount) { datos.clipData!!.getItemAt(it).uri }
                datos?.data != null -> arrayOf(datos.data!!)
                uriFotoCamara != null -> arrayOf(uriFotoCamara!!)
                else -> null
            }
        }
        cb.onReceiveValue(uris)
    }

    private fun intentCamara(): Intent {
        val dir = File(cacheDir, "fotos").apply { mkdirs() }
        val f = File(dir, "foto_${System.currentTimeMillis()}.jpg")
        val u = FileProvider.getUriForFile(this, "$packageName.archivos", f)
        uriFotoCamara = u
        return Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, u)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            callbackArchivos?.onReceiveValue(null)
            callbackArchivos = cb
            uriFotoCamara = null
            val intent = try {
                if (params.isCaptureEnabled) intentCamara()
                else {
                    val galeria = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                    }
                    Intent.createChooser(galeria, "Elegir fotos")
                }
            } catch (e: Exception) { null }
            if (intent == null) { callbackArchivos = null; cb.onReceiveValue(null); return true }
            try { elegirArchivos.launch(intent) } catch (e: ActivityNotFoundException) {
                callbackArchivos = null; cb.onReceiveValue(null)
                Toast.makeText(this@MainActivity, "No hay cámara o galería disponible", Toast.LENGTH_LONG).show()
            }
            return true
        }
    }

    // ---------------- Navegación y errores ----------------
    inner class Cliente : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val destino = req.url
            val propia = Uri.parse(urlWeb())
            if (destino.host == propia.host) return false
            try { startActivity(Intent(Intent.ACTION_VIEW, destino)) } catch (_: Exception) { }
            return true
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
            if (!req.isForMainFrame) return
            AlertDialog.Builder(this@MainActivity)
                .setTitle("No se puede abrir la web")
                .setMessage("${urlWeb()}\n\n${error.description}\n\nComprueba la conexión a internet.")
                .setPositiveButton("Reintentar") { _, _ -> web.loadUrl(urlWeb()) }
                .setNeutralButton("Cambiar dirección") { _, _ -> dialogoServidor() }
                .setCancelable(false)
                .show()
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            // Al recargar la web, se le recuerda si el DISTO sigue conectado
            if (disto.conectado) view.postDelayed({ enviarAWeb(mapOf("t" to "estado", "e" to "on", "nombre" to (disto.dispositivo?.name ?: "DISTO"))) }, 1500)
            if (wifi.conectado) view.postDelayed({ enviarAWeb(mapOf("t" to "estado", "e" to "on", "via" to "wifi", "nombre" to "DISTO S910 (WiFi)")) }, 1500)
        }
    }

    private fun dialogoServidor() {
        val campo = EditText(this).apply { setText(urlWeb()); setSingleLine() }
        AlertDialog.Builder(this)
            .setTitle("Dirección de la web de mediciones")
            .setView(campo)
            .setPositiveButton("Guardar") { _, _ ->
                var u = campo.text.toString().trim()
                if (!u.startsWith("http")) u = "https://$u"
                if (!u.endsWith("/")) u += "/"
                prefs.edit().putString("url", u).apply()
                web.loadUrl(u)
            }
            .setNeutralButton("Por defecto") { _, _ -> prefs.edit().remove("url").apply(); web.loadUrl(urlWeb()) }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
