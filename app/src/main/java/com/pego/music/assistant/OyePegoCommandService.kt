package com.pego.music.assistant

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.pego.music.PegoApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/**
 * Lightweight command bridge running in PEGO's main process (`com.pego.music`).
 * Receives verified voice commands dispatched from the isolated `:oye_pego` Voice Match process,
 * executes them via `PegoAssistantEngine` (Gemini + Rust), waits until TTS COMPLETELY finishes
 * speaking via `UtteranceProgressListener` (never cutting off mid-sentence!), and stops itself.
 */
class OyePegoCommandService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    @Volatile
    private var wasPlayingBeforeDuck = false
    @Volatile
    private var activeSpeechDone: CompletableDeferred<Unit>? = null

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("es", "ES"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
                tts?.setSpeechRate(1.28f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        activeSpeechDone?.complete(Unit)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        activeSpeechDone?.complete(Unit)
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        activeSpeechDone?.complete(Unit)
                    }
                })
                ttsReady = true
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = (application as PegoApp).container
        when (intent?.action) {
            ACTION_DUCK_PLAYBACK -> {
                scope.launch(Dispatchers.Main) {
                    val playing = container.playerController.uiState.value.isPlaying
                    wasPlayingBeforeDuck = playing
                    if (playing) {
                        container.playerController.pause()
                    }
                }
            }

            ACTION_RESTORE_PLAYBACK -> {
                scope.launch(Dispatchers.Main) {
                    if (wasPlayingBeforeDuck) {
                        wasPlayingBeforeDuck = false
                        container.playerController.resume()
                    }
                    stopSelf(startId)
                }
            }

            ACTION_EXECUTE_COMMAND -> {
                val cmd = intent.getStringExtra(EXTRA_COMMAND_TEXT).orEmpty().trim()
                wasPlayingBeforeDuck = false
                if (cmd.isBlank()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                scope.launch {
                    try {
                        val engine = container.assistantEngine
                        val cfg = engine.getConfig()
                        val res = engine.handleUtterance(cmd)
                        Log.w(TAG, "Executed '$cmd' via ${res.engineBadge} (${res.latencyMs}ms)")
                        if (cfg.ttsEnabled && res.spokenText.isNotBlank()) {
                            waitForTtsAndSpeakCompletely(res.spokenText)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed executing command '$cmd'", e)
                    } finally {
                        stopSelf(startId)
                    }
                }
            }

            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun waitForTtsAndSpeakCompletely(text: String) {
        var waited = 0
        while (!ttsReady && waited < 2000) {
            delay(100L)
            waited += 100
        }
        if (!ttsReady) return

        val cleanText = sanitizeSpeechText(text)
        if (cleanText.isBlank()) return

        val done = CompletableDeferred<Unit>()
        activeSpeechDone = done
        val utteranceId = "oye_pego_${UUID.randomUUID()}"

        withContext(Dispatchers.Main) {
            tts?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
        // Wait for real UtteranceProgressListener completion (up to 45s safety cap, never truncating at 5s!)
        withTimeoutOrNull(45_000L) { done.await() }
        delay(200L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { tts?.stop(); tts?.shutdown() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OyePegoCmdBridge"
        const val ACTION_DUCK_PLAYBACK = "com.pego.music.action.OYE_PEGO_DUCK"
        const val ACTION_RESTORE_PLAYBACK = "com.pego.music.action.OYE_PEGO_RESTORE"
        const val ACTION_EXECUTE_COMMAND = "com.pego.music.action.OYE_PEGO_EXEC"
        const val EXTRA_COMMAND_TEXT = "extra_command_text"
    }
}
