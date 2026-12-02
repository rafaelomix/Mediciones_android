package com.navartek.mediciones

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Escucha continua: al oír "medir" (o "mide", "mida") llama a alOir().
 * El reconocedor de Android se para tras cada frase, así que se vuelve a arrancar solo.
 */
class Voz(private val ctx: Context, private val alOir: () -> Unit, private val emitir: (Map<String, Any?>) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    private var activa = false
    private var ultimoDisparo = 0L
    private val palabra = Regex("\\b(medir|mide|mida|medi)\\b")

    fun disponible(): Boolean = SpeechRecognizer.isRecognitionAvailable(ctx)
    val estaActiva get() = activa

    fun activar(si: Boolean) {
        main.post {
            activa = si
            if (si) { if (!disponible()) { activa = false; emitir(mapOf("t" to "voz", "e" to "error", "m" to "Este móvil no tiene reconocimiento de voz")); return@post }; empezar() }
            else parar()
            emitir(mapOf("t" to "voz", "e" to if (activa) "on" else "off"))
        }
    }

    fun pausar() { main.post { sr?.cancel() } }
    fun reanudar() { main.post { if (activa) empezar() } }

    private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
    }

    private fun empezar() {
        if (!activa) return
        try {
            if (sr == null) sr = SpeechRecognizer.createSpeechRecognizer(ctx).also { it.setRecognitionListener(oyente) }
            sr?.startListening(intent())
        } catch (e: Exception) { otraVez(800) }
    }

    private fun parar() {
        try { sr?.cancel(); sr?.destroy() } catch (_: Exception) { }
        sr = null
    }

    private fun otraVez(ms: Long) { main.postDelayed({ if (activa) empezar() }, ms) }

    private fun revisar(b: Bundle?): Boolean {
        val textos = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return false
        val t = textos.joinToString(" ").lowercase()
        if (!palabra.containsMatchIn(t)) return false
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoDisparo < 2500) return true   // la misma orden llega en parcial y en final
        ultimoDisparo = ahora
        emitir(mapOf("t" to "voz", "e" to "oido", "m" to t))
        alOir()
        return true
    }

    private val oyente = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { emitir(mapOf("t" to "voz", "e" to "escuchando")) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) { revisar(partialResults) }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onResults(results: Bundle?) { revisar(results); otraVez(150) }
        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    activa = false
                    emitir(mapOf("t" to "voz", "e" to "error", "m" to "Falta el permiso del micrófono"))
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> { parar(); otraVez(1000) }
                else -> otraVez(300)   // silencio, no entendido, etc.: seguir escuchando
            }
        }
    }
}
