package com.navartek.mediciones

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Conexión Bluetooth (BLE) con Leica DISTO.
 * Es un "transporte": manda a la web todo lo que llega por cada canal (distancia, ángulos...)
 * y la web decide qué hacer con ello.
 */
@SuppressLint("MissingPermission")
class DistoBle(private val ctx: Context, private val emitir: (Map<String, Any?>) -> Unit) {

    companion object {
        val SERVICIO: UUID = UUID.fromString("3ab10100-f831-4395-b29d-570977d5bf94")
        val COMANDO: UUID = UUID.fromString("3ab10109-f831-4395-b29d-570977d5bf94")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val main = Handler(Looper.getMainLooper())
    val adaptador: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var comando: BluetoothGattCharacteristic? = null
    private val cola = ArrayDeque<() -> Unit>()
    private var ocupado = false
    private var reintentos = 0
    private var desconexionManual = false

    var conectado = false
        private set
    var dispositivo: BluetoothDevice? = null
        private set

    private fun log(m: String) = emitir(mapOf("t" to "log", "m" to m))
    private fun estado(e: String) = emitir(mapOf("t" to "estado", "e" to e, "nombre" to (dispositivo?.name ?: "DISTO")))

    // ---------------- Búsqueda ----------------
    private var scanCb: ScanCallback? = null

    fun buscar(encontrado: (BluetoothDevice, String, Int) -> Unit, terminado: () -> Unit) {
        val escaner = adaptador?.bluetoothLeScanner ?: run { terminado(); return }
        pararBusqueda()
        val vistos = HashSet<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val nombre = r.scanRecord?.deviceName ?: r.device.name ?: ""
                val servicios = r.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                val esDisto = nombre.uppercase().contains("DISTO") || servicios.contains(SERVICIO)
                if (esDisto && vistos.add(r.device.address)) {
                    main.post { encontrado(r.device, nombre.ifEmpty { "DISTO" }, r.rssi) }
                }
            }
            override fun onScanFailed(errorCode: Int) {
                log("búsqueda fallida: $errorCode"); main.post { terminado() }
            }
        }
        scanCb = cb
        val ajustes = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        escaner.startScan(null, ajustes, cb)
        main.postDelayed({ if (scanCb === cb) { pararBusqueda(); terminado() } }, 12000)
    }

    fun pararBusqueda() {
        val cb = scanCb ?: return
        scanCb = null
        try { adaptador?.bluetoothLeScanner?.stopScan(cb) } catch (_: Exception) { }
    }

    // ---------------- Conexión ----------------
    fun conectar(d: BluetoothDevice) {
        pararBusqueda()
        desconexionManual = false
        reintentos = 0
        dispositivo = d
        abrirGatt()
    }

    private fun abrirGatt() {
        val d = dispositivo ?: return
        estado("busy")
        log("conectando con ${d.name ?: d.address}")
        gatt?.close()
        gatt = d.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun desconectar() {
        desconexionManual = true
        pararBusqueda()
        gatt?.disconnect()
        if (gatt == null) { conectado = false; estado("off") }
    }

    /** Pide una medida al DISTO (si el modelo lo admite). */
    fun medir(): Boolean {
        val g = gatt ?: return false
        val c = comando ?: return false
        val datos = "g".toByteArray()
        log("-> g")
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, datos, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.value = datos
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
    }

    // ---------------- Cola de operaciones GATT (de una en una) ----------------
    // Solo una operación a la vez: Android rechaza una escritura si hay otra en curso.
    private var turno = 0
    private fun encolar(op: () -> Unit) {
        main.post {
            cola.addLast(op)
            if (!ocupado) { ocupado = true; ejecutar() }
        }
    }
    private fun siguiente() { main.post { ejecutar() } }
    private fun ejecutar() {
        val op = cola.removeFirstOrNull()
        if (op == null) { ocupado = false; return }
        val mio = ++turno
        op()
        // por si el DISTO no contesta: seguir a los 2,5 s
        main.postDelayed({ if (turno == mio && ocupado) { log("sin respuesta, sigo"); ejecutar() } }, 2500)
    }

    private fun activarAvisos(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        val corto = c.uuid.toString().substring(4, 8)
        log("activando avisos $corto")
        if (!g.setCharacteristicNotification(c, true)) { log("no se pudo avisar $corto"); siguiente(); return }
        val d = c.getDescriptor(CCCD) ?: run { siguiente(); return }
        val valor = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, valor) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            d.value = valor
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        if (!ok) { log("fallo al activar $corto"); siguiente() }
    }

    private fun procesar(uuid: UUID, valor: ByteArray) {
        val corto = uuid.toString().substring(4, 8)
        val hex = valor.joinToString(" ") { "%02x".format(it) }
        val f: Double? = if (valor.size >= 4)
            ByteBuffer.wrap(valor, 0, 4).order(ByteOrder.LITTLE_ENDIAN).float.toDouble().takeIf { it.isFinite() } else null
        emitir(mapOf("t" to "valor", "car" to corto, "f" to f, "hex" to hex))
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("conectado, buscando servicios")
                main.postDelayed({ g.discoverServices() }, 300)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                conectado = false
                comando = null
                cola.clear(); ocupado = false
                g.close()
                if (gatt === g) gatt = null
                log("desconectado (estado $status)")
                estado("off")
                if (!desconexionManual && reintentos < 5 && dispositivo != null) {
                    reintentos++
                    main.postDelayed({ if (!desconexionManual) abrirGatt() }, 1500L * reintentos)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val s = g.getService(SERVICIO)
            if (s == null) {
                emitir(mapOf("t" to "error", "m" to "Este aparato no tiene el servicio de Leica DISTO"))
                desconectar(); return
            }
            val ordenados = s.characteristics.sortedBy { if (it.uuid.toString().startsWith("3ab10101")) 0 else 1 }
            for (c in ordenados) {
                val p = c.properties
                val corto = c.uuid.toString().substring(4, 8)
                val n = p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                val i = p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                val w = p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                log("car. $corto ${if (n) "N" else ""}${if (i) "I" else ""}${if (w) "W" else ""}")
                if (c.uuid == COMANDO) comando = c
                if (n || i) encolar { activarAvisos(g, c) }
            }
            encolar {
                conectado = true
                reintentos = 0
                estado("on")
                log("listo: mide con el DISTO")
                siguiente()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            val corto = d.characteristic.uuid.toString().substring(4, 8)
            log(if (status == BluetoothGatt.GATT_SUCCESS) "avisos activos $corto" else "avisos $corto ERROR $status")
            siguiente()
        }

        // Android 13 o superior
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            procesar(c.uuid, value)
        }

        // Android 12 o inferior
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) procesar(c.uuid, c.value ?: return)
        }
    }
}
