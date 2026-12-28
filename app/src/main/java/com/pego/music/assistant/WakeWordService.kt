package com.pego.music.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pego.music.R
import com.pego.music.core.nativebridge.PegoRustCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File

/**
 * Independent Personal Voice Match Daemon running in its OWN isolated Android process (`:oye_pego`),
 * completely separated from PEGO's music player (`com.pego.music`).
 *
 * Uses pure-Rust CMVN MFCC+Delta + Sakoe-Chiba Banded DTW (`pego-core::voice_match`)
 * calibrated specifically to the user's 3 enrolled voice samples of "Oye PEGO":
 * - Works in Spanish / any custom phrase trained with YOUR voice!
 * - Zero SpeechRecognizer calls and zero audio focus interruption during ambient noise/music.
 * - ONLY when YOUR enrolled voice matches the wake word does it chime, capture ONE command,
 *   and dispatch it via Intent to `OyePegoCommandService` in PEGO's main process.
 */
class WakeWordService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null

    @Volatile
    private var overlayPaused: Boolean = false

    @Volatile
    private var cachedProfileJson: String? = null

    @Volatile
    private var cachedSensitivity: Float = 0.0f

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PAUSE_WAKE -> {
                    overlayPaused = true
                    Log.w(TAG, "Paused Voice Match while overlay is open")
                }
                ACTION_RESUME_WAKE -> {
                    cachedProfileJson = VoiceProfileStore.loadProfileJson(this@WakeWordService)
                    cachedSensitivity = VoiceProfileStore.loadSensitivity(this@WakeWordService)
                    overlayPaused = false
                    Log.w(TAG, "Resumed Voice Match after overlay closed")
                }
                ACTION_RELOAD_PROFILE -> {
                    cachedProfileJson = VoiceProfileStore.loadProfileJson(this@WakeWordService)
                    cachedSensitivity = VoiceProfileStore.loadSensitivity(this@WakeWordService)
                    Log.w(TAG, "Reloaded Voice Match profile (sens=$cachedSensitivity)")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(ACTION_PAUSE_WAKE)
            addAction(ACTION_RESUME_WAKE)
            addAction(ACTION_RELOAD_PROFILE)
        }
        ContextCompat.registerReceiver(
            this,
            controlReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCleanly()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            stopCleanly()
            return START_NOT_STICKY
        }

        cachedProfileJson = VoiceProfileStore.loadProfileJson(this)
        cachedSensitivity = VoiceProfileStore.loadSensitivity(this)
        if (cachedProfileJson.isNullOrBlank()) {
            Log.w(TAG, "No enrolled voice profile found; stopping WakeWordService")
            stopCleanly()
            return START_NOT_STICKY
        }

        val summary = VoiceProfileStore.loadSummary(this)
        val phrase = summary?.wakeWord ?: "Oye PEGO"
        val notification = buildNotification("Voice Match activo · Di \"$phrase\"")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        setRunningFlag(this, true)
        if (monitorJob?.isActive != true) {
            monitorJob = serviceScope.launch {
                runVoiceMatchLoop(phrase)
            }
        }
        return START_STICKY
    }

    private suspend fun runVoiceMatchLoop(phrase: String) {
        Log.w(TAG, "Pure-Rust Voice Match daemon started in isolated :oye_pego process")

        while (serviceScope.isActive) {
            if (overlayPaused) {
                delay(350L)
                continue
            }

            val profile = cachedProfileJson
            if (profile.isNullOrBlank()) {
                delay(1000L)
                continue
            }

            // 1. Pure offline Rust MFCC+DTW matching against YOUR 3 enrolled voice samples
            val hitScore = waitForPersonalVoiceMatch(profile)
            if (!serviceScope.isActive || overlayPaused || hitScore == null) {
                delay(250L)
                continue
            }

            Log.w(TAG, "PERSONAL VOICE MATCH TRIGGERED! sim=${(hitScore * 100).toInt()}%")
            updateNotification("¡Voz reconocida! Di tu orden...")

            // Pause/duck PEGO main player FIRST, then play start beep on STREAM_MUSIC
            // (so it is always audible even when phone is on Vibrate/Silent or Bluetooth!)
            sendCommandToMainProcess(OyePegoCommandService.ACTION_DUCK_PLAYBACK, null)
            delay(120L)
            playStartBeep()
            delay(160L)

            // 2. Capture ONE voice command cleanly (max 8s)
            val spokenCommand = captureOneCommand()
            if (!spokenCommand.isNullOrBlank()) {
                // End-of-instruction confirmation beep right when sending the command!
                playEndConfirmBeep()
                Log.w(TAG, "Dispatching command to PEGO main process: '$spokenCommand'")
                updateNotification("Ejecutando: ${spokenCommand.take(45)}")
                sendCommandToMainProcess(OyePegoCommandService.ACTION_EXECUTE_COMMAND, spokenCommand)
                delay(1400L)
            } else {
                playCancelBeep()
                sendCommandToMainProcess(OyePegoCommandService.ACTION_RESTORE_PLAYBACK, null)
            }

            updateNotification("Voice Match activo · Di \"$phrase\"")
            delay(600L)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun waitForPersonalVoiceMatch(profileJson: String): Float? =
        withContext(Dispatchers.IO) {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(SAMPLE_RATE)

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull() ?: return@withContext null

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                return@withContext null
            }

            val windowSamples = 25_600 // 1.6s sliding circular window
            val ring = ShortArray(windowSamples)
            var ringPos = 0
            var filled = 0
            val chunk = ShortArray(1600) // 100ms
            var ticks = 0
            var activeEnergyHoldTicks = 0
            var matchedSimilarity: Float? = null

            try {
                recorder.startRecording()
                while (serviceScope.isActive && !overlayPaused) {
                    val n = recorder.read(chunk, 0, chunk.size)
                    if (n <= 0) {
                        delay(40L)
                        continue
                    }

                    // Battery saver pre-gate: check chunk peak energy in <10us before ever invoking JNI/MFCC/DTW
                    var peakAbs = 0
                    for (i in 0 until n) {
                        val s = chunk[i]
                        ring[ringPos] = s
                        ringPos = (ringPos + 1) % windowSamples
                        val a = if (s < 0) -s else s.toInt()
                        if (a > peakAbs) peakAbs = a
                    }
                    filled = (filled + n).coerceAtMost(windowSamples)
                    ticks++

                    if (peakAbs >= 600) {
                        // Keep evaluating for 1.0s after speech energy is seen
                        activeEnergyHoldTicks = 10
                    } else if (activeEnergyHoldTicks > 0) {
                        activeEnergyHoldTicks--
                    }

                    // Evaluate every 300ms ONLY when recent speech energy was present (slashes idle battery/CPU!)
                    if (filled >= 16_000 && activeEnergyHoldTicks > 0 && ticks % 3 == 0) {
                        val ordered = ShortArray(filled)
                        if (filled < windowSamples) {
                            System.arraycopy(ring, 0, ordered, 0, filled)
                        } else {
                            val tailLen = windowSamples - ringPos
                            System.arraycopy(ring, ringPos, ordered, 0, tailLen)
                            System.arraycopy(ring, 0, ordered, tailLen, ringPos)
                        }

                        val activeProfile = cachedProfileJson ?: profileJson
                        val scoreJson = PegoRustCore.nativeMatchLiveVoiceJson(
                            pcm16 = ordered,
                            profileJson = activeProfile,
                            sensitivityOffset = cachedSensitivity
                        )
                        val obj = runCatching { JSONObject(scoreJson) }.getOrNull()
                        if (obj?.optBoolean("matched", false) == true) {
                            matchedSimilarity = obj.optDouble("bestSimilarity", 0.0).toFloat()
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Voice Match loop interrupted: ${e.message}")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
            matchedSimilarity
        }

    private suspend fun captureOneCommand(): String? {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        val deferred = CompletableDeferred<String?>()

        withContext(Dispatchers.Main) {
            destroyRecognizerOnMain()
            val rec = SpeechRecognizer.createSpeechRecognizer(this@WakeWordService)
            speechRecognizer = rec

            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    if (!deferred.isCompleted) deferred.complete(null)
                }

                override fun onResults(results: Bundle?) {
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim()
                    if (!deferred.isCompleted) deferred.complete(best)
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
            }
            rec.startListening(intent)
        }

        val text = withTimeoutOrNull(8_000L) { deferred.await() }
        withContext(Dispatchers.Main) {
            destroyRecognizerOnMain()
        }
        return text
    }

    private fun playStartBeep() {
        playTone(ToneGenerator.TONE_PROP_BEEP, 130, 85)
    }

    private fun playEndConfirmBeep() {
        playTone(ToneGenerator.TONE_PROP_ACK, 160, 85)
    }

    private fun playCancelBeep() {
        playTone(ToneGenerator.TONE_PROP_NACK, 120, 65)
    }

    private fun playTone(toneType: Int, durationMs: Int, volume: Int) {
        runCatching {
            // STREAM_MUSIC (same stream as STREAM_ASSISTANT) works in Vibrate mode & Bluetooth/Alexa!
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, volume)
            tg.startTone(toneType, durationMs)
            serviceScope.launch {
                delay(durationMs + 160L)
                runCatching { tg.release() }
            }
        }
    }

    private fun sendCommandToMainProcess(action: String, commandText: String?) {
        val intent = Intent(this, OyePegoCommandService::class.java).apply {
            this.action = action
            if (commandText != null) {
                putExtra(OyePegoCommandService.EXTRA_COMMAND_TEXT, commandText)
            }
        }
        runCatching { startService(intent) }
            .onFailure {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { startForegroundService(intent) }
                }
            }
    }

    private fun destroyRecognizerOnMain() {
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun stopCleanly() {
        setRunningFlag(this, false)
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Oye PEGO (Voice Match independiente)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Detector personal de tu voz en proceso independiente del reproductor"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = Intent(this, JarvisAssistantActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this,
            5101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WakeWordService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            5102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_jarvis_mic)
            .setContentTitle("Oye PEGO activo")
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Detener", stopPi)
            .build()
    }

    private fun updateNotification(subtitle: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIFICATION_ID, buildNotification(subtitle))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        setRunningFlag(this, false)
        runCatching { unregisterReceiver(controlReceiver) }
        monitorJob?.cancel()
        runCatching { speechRecognizer?.destroy() }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OyePegoVoiceMatch"
        private const val SAMPLE_RATE = 16_000
        private const val CHANNEL_ID = "pego_oye_pego_voice_match_channel"
        private const val NOTIFICATION_ID = 4409
        private const val FLAG_FILE_NAME = "oye_pego_wake_running.flag"

        const val ACTION_STOP = "com.pego.music.action.STOP_OYE_PEGO_WAKE"
        const val ACTION_PAUSE_WAKE = "com.pego.music.action.PAUSE_OYE_PEGO_WAKE"
        const val ACTION_RESUME_WAKE = "com.pego.music.action.RESUME_OYE_PEGO_WAKE"
        const val ACTION_RELOAD_PROFILE = "com.pego.music.action.RELOAD_OYE_PEGO_PROFILE"
        const val ACTION_STATUS_CHANGED = "com.pego.music.action.OYE_PEGO_STATUS_CHANGED"

        private fun setRunningFlag(context: Context, running: Boolean) {
            val f = File(context.filesDir, FLAG_FILE_NAME)
            if (running) {
                runCatching { f.writeText(System.currentTimeMillis().toString()) }
            } else {
                runCatching { f.delete() }
            }
        }

        /**
         * True live process verification: checks both the flag file AND whether the isolated
         * `com.pego.music:oye_pego` process is actually running in Android's ActivityManager,
         * so the UI NEVER falsely shows ON when the service is stopped.
         */
        fun isActiveAcrossProcesses(context: Context): Boolean {
            val flagExists = File(context.filesDir, FLAG_FILE_NAME).exists()
            if (!flagExists) return false
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return flagExists
            val processAlive = am.runningAppProcesses?.any {
                it.processName == "${context.packageName}:oye_pego"
            } == true
            if (!processAlive) {
                setRunningFlag(context, false)
            }
            return processAlive
        }

        fun setOverlayPaused(context: Context, paused: Boolean) {
            val action = if (paused) ACTION_PAUSE_WAKE else ACTION_RESUME_WAKE
            context.sendBroadcast(Intent(action).setPackage(context.packageName))
        }

        fun reloadProfile(context: Context) {
            context.sendBroadcast(Intent(ACTION_RELOAD_PROFILE).setPackage(context.packageName))
        }

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            setRunningFlag(context, false)
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
            runCatching { context.stopService(Intent(context, WakeWordService::class.java)) }
        }
    }
}
