package com.pego.music.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class VoiceIoState(
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val partialText: String = "",
    val rmsNormalized: Float = 0f,
    val errorText: String? = null
)

/**
 * Native zero-bloat Android Voice I/O for PEGO Jarvis:
 * - SpeechRecognizer (excellent Spanish accuracy + supports device offline speech packs)
 * - TextToSpeech (natural Spanish Jarvis voice feedback)
 */
class JarvisVoiceIO(
    private val context: Context,
    private val onFinalTranscript: (String) -> Unit
) {
    private val _state = MutableStateFlow(VoiceIoState())
    val state: StateFlow<VoiceIoState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val esLocale = Locale("es", "ES")
                val res = tts?.setLanguage(esLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
                tts?.setSpeechRate(1.28f)
                ttsReady = true
            }
        }
    }

    fun isRecognitionAvailable(): Boolean {
        return SpeechRecognizer.isRecognitionAvailable(context)
    }

    fun startListening() {
        stopSpeaking()
        if (!isRecognitionAvailable()) {
            _state.value = _state.value.copy(
                isListening = false,
                errorText = "Reconocimiento de voz no disponible. Puedes escribir tu orden abajo."
            )
            return
        }

        destroyRecognizer()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _state.value = _state.value.copy(
                    isListening = true,
                    partialText = "",
                    rmsNormalized = 0.1f,
                    errorText = null
                )
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                // Typical SpeechRecognizer RMS ranges roughly -2dB .. 10dB
                val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                _state.value = _state.value.copy(rmsNormalized = norm)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                _state.value = _state.value.copy(isListening = false, rmsNormalized = 0f)
            }

            override fun onError(error: Int) {
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "No entendí lo que dijiste. Toca el micrófono para intentar de nuevo."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No detecté voz. Toca el micrófono para hablar."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta permiso de micrófono."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Sin red para dictado en la nube. Descarga el paquete de voz español offline en Android o escribe tu orden."
                    SpeechRecognizer.ERROR_AUDIO -> "Error de micrófono."
                    else -> "No se pudo escuchar (código $error)."
                }
                _state.value = _state.value.copy(
                    isListening = false,
                    rmsNormalized = 0f,
                    errorText = msg
                )
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = matches?.firstOrNull()?.trim().orEmpty()
                _state.value = _state.value.copy(
                    isListening = false,
                    partialText = best,
                    rmsNormalized = 0f,
                    errorText = null
                )
                if (best.isNotBlank()) {
                    onFinalTranscript(best)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    _state.value = _state.value.copy(partialText = partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }
        recognizer.startListening(intent)
    }

    fun stopListening() {
        runCatching { speechRecognizer?.stopListening() }
        _state.value = _state.value.copy(isListening = false, rmsNormalized = 0f)
    }

    fun speak(text: String) {
        if (!ttsReady || text.isBlank()) return
        val clean = sanitizeSpeechText(text)
        if (clean.isBlank()) return
        _state.value = _state.value.copy(isSpeaking = true)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "pego_jarvis_reply")
    }

    fun stopSpeaking() {
        runCatching { tts?.stop() }
        _state.value = _state.value.copy(isSpeaking = false)
    }

    private fun destroyRecognizer() {
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    fun release() {
        destroyRecognizer()
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
    }
}

/**
 * Strips Markdown formatting (*, **, _, #, `, bullet markers) so Android TTS
 * NEVER says "asterisco" out loud and responses look crisp in the overlay.
 */
fun sanitizeSpeechText(raw: String): String {
    return raw
        .replace(Regex("```[a-zA-Z]*\\n?"), "")
        .replace("```", "")
        .replace("**", "")
        .replace("__", "")
        .replace("*", "")
        .replace("`", "")
        .replace(Regex("(?m)^\\s*#{1,6}\\s+"), "")
        .replace(Regex("(?m)^\\s*[-•]\\s+"), "")
        .replace(Regex("\\s{2,}"), " ")
        .trim()
}
