package com.pego.music.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.ui.theme.PegoCard
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

private const val TARGET_SAMPLES = 3
private const val ENROLL_SAMPLE_RATE = 16_000

/**
 * Google Voice Match-style enrollment & live real-time calibration dialog:
 * 1) Records 3 personal samples of YOUR voice saying "Oye PEGO" (or any custom phrase)
 * 2) Extracts CMVN MFCC+Delta acoustic templates in pure Rust (`pego-core`)
 * 3) Provides a LIVE similarity meter so you can verify your voice triggers reliably
 *    while rejecting room noise before activating the background daemon.
 */
@Composable
fun VoiceEnrollmentDialog(
    wakeWord: String,
    onDismiss: () -> Unit,
    onProfileSavedAndActivate: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val existingProfileJson = remember { VoiceProfileStore.loadProfileJson(context) }
    val existingSummary = remember { VoiceProfileStore.loadSummary(context) }

    val enrolledTemplates = remember { mutableStateListOf<JSONObject>() }
    val sampleDurationsMs = remember { mutableStateListOf<Int>() }

    var builtProfileJson by remember { mutableStateOf(existingProfileJson) }
    var consistencyScore by remember { mutableFloatStateOf(existingSummary?.selfConsistency ?: 0f) }
    var baseThreshold by remember { mutableFloatStateOf(existingSummary?.recommendedThreshold ?: 0.74f) }
    var sensitivityOffset by remember { mutableFloatStateOf(VoiceProfileStore.loadSensitivity(context)) }

    var isRecordingSample by remember { mutableStateOf(false) }
    var recordProgress by remember { mutableFloatStateOf(0f) }
    var liveMicLevel by remember { mutableFloatStateOf(0f) }
    var feedbackText by remember {
        mutableStateOf(
            if (existingProfileJson != null) {
                "Tu voz ya está entrenada (${existingSummary?.sampleCount ?: 3} muestras). Puedes probarla en vivo o re-entrenar."
            } else {
                "Graba 3 muestras diciendo \"$wakeWord\" con tu voz normal."
            }
        )
    }

    // Live tester state
    var isTestingLive by remember { mutableStateOf(false) }
    var liveSimilarity by remember { mutableFloatStateOf(0f) }
    var liveMatched by remember { mutableStateOf(false) }
    var liveTestHits by remember { mutableIntStateOf(0) }
    var testJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            testJob?.cancel()
        }
    }

    fun startRecordingOneSample() {
        if (isRecordingSample) return
        testJob?.cancel()
        isTestingLive = false
        isRecordingSample = true
        recordProgress = 0f
        feedbackText = "Escuchando... di \"$wakeWord\" ahora"

        scope.launch {
            val pcm = recordSamplePcm(
                durationMs = 2100,
                onProgress = { prog, level ->
                    recordProgress = prog
                    liveMicLevel = level
                }
            )
            isRecordingSample = false
            liveMicLevel = 0f

            if (pcm == null) {
                feedbackText = "No se pudo abrir el micrófono. Verifica el permiso."
                return@launch
            }

            val resultJson = withContext(Dispatchers.Default) {
                PegoRustCore.nativeExtractVoiceSampleJson(pcm)
            }
            val obj = runCatching { JSONObject(resultJson) }.getOrNull()
            val accepted = obj?.optBoolean("accepted", false) == true
            val tpl = obj?.optJSONObject("template")

            if (!accepted || tpl == null) {
                feedbackText = obj?.optString("reason", "Intenta de nuevo hablando claro.")
                    ?: "No se pudo procesar la muestra."
                return@launch
            }

            enrolledTemplates.add(tpl)
            sampleDurationsMs.add(obj.optInt("durationMs", 0))

            if (enrolledTemplates.size < TARGET_SAMPLES) {
                val left = TARGET_SAMPLES - enrolledTemplates.size
                feedbackText = "¡Muestra ${enrolledTemplates.size}/$TARGET_SAMPLES lista (${obj.optInt("durationMs")} ms)! Faltan $left."
            } else {
                val arr = JSONArray()
                enrolledTemplates.forEach { arr.put(it) }
                val profileJson = withContext(Dispatchers.Default) {
                    PegoRustCore.nativeBuildVoiceProfileJson(wakeWord, arr.toString())
                }
                if (profileJson != null) {
                    val pObj = JSONObject(profileJson)
                    builtProfileJson = profileJson
                    consistencyScore = pObj.optDouble("selfConsistency", 0.80).toFloat()
                    baseThreshold = pObj.optDouble("recommendedThreshold", 0.74).toFloat()
                    VoiceProfileStore.saveProfileJson(context, profileJson)
                    VoiceProfileStore.saveSensitivity(context, sensitivityOffset)
                    feedbackText = "¡Perfil de voz creado! Consistencia: ${(consistencyScore * 100).toInt()}%. Pruébalo en vivo abajo."
                } else {
                    feedbackText = "No se pudo construir el perfil. Intenta grabar de nuevo."
                }
            }
        }
    }

    fun toggleLiveTest() {
        if (isTestingLive) {
            testJob?.cancel()
            isTestingLive = false
            liveSimilarity = 0f
            liveMatched = false
            return
        }
        val profile = builtProfileJson ?: return
        isTestingLive = true
        liveMatched = false
        liveSimilarity = 0f

        testJob = scope.launch(Dispatchers.IO) {
            runLiveVoiceMatchTest(
                profileJson = profile,
                getSensitivity = { sensitivityOffset },
                onUpdate = { sim, hit ->
                    liveSimilarity = sim
                    liveMatched = hit
                    if (hit) {
                        liveTestHits++
                        runCatching {
                            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                            tg.startTone(ToneGenerator.TONE_PROP_ACK, 120)
                            launch {
                                delay(240L)
                                runCatching { tg.release() }
                            }
                        }
                    }
                }
            )
            withContext(Dispatchers.Main) {
                isTestingLive = false
            }
        }
    }

    val effectiveThreshold = (baseThreshold - sensitivityOffset).coerceIn(0.58f, 0.90f)

    AlertDialog(
        onDismissRequest = {
            testJob?.cancel()
            onDismiss()
        },
        containerColor = PegoSurface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = PegoGreen)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Entrenar mi voz (Voice Match)", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = feedbackText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (liveMatched) PegoGreen else Color.White
                )

                // 3 Sample progress slots
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val filledCount = if (enrolledTemplates.isNotEmpty()) {
                        enrolledTemplates.size
                    } else if (builtProfileJson != null) {
                        TARGET_SAMPLES
                    } else {
                        0
                    }
                    repeat(TARGET_SAMPLES) { idx ->
                        val done = idx < filledCount
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (done) PegoGreen.copy(alpha = 0.16f) else PegoCard)
                                .border(
                                    1.dp,
                                    if (done) PegoGreen.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.08f),
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = if (done) Icons.Rounded.CheckCircle else Icons.Rounded.Mic,
                                contentDescription = null,
                                tint = if (done) PegoGreen else PegoTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Muestra ${idx + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (done) PegoGreen else PegoTextSecondary
                            )
                        }
                    }
                }

                // Record sample button or Re-train button
                if (builtProfileJson == null || enrolledTemplates.isNotEmpty() && enrolledTemplates.size < TARGET_SAMPLES) {
                    Button(
                        onClick = { startRecordingOneSample() },
                        enabled = !isRecordingSample,
                        colors = ButtonDefaults.buttonColors(containerColor = PegoGreen, contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isRecordingSample) {
                                "Grabando... di \"$wakeWord\""
                            } else {
                                "Grabar muestra ${enrolledTemplates.size + 1}/$TARGET_SAMPLES"
                            },
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (isRecordingSample) {
                        LinearProgressIndicator(
                            progress = { recordProgress },
                            color = PegoGreen,
                            trackColor = PegoCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(CircleShape)
                        )
                        LinearProgressIndicator(
                            progress = { liveMicLevel },
                            color = Color(0xFF00E5FF),
                            trackColor = PegoCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(CircleShape)
                        )
                    }
                } else {
                    // Profile ready: Sensitivity selector + LIVE Tester + Re-train option
                    Text(
                        text = "Sensibilidad en ambientes con ruido (umbral ${(effectiveThreshold * 100).toInt()}%)",
                        style = MaterialTheme.typography.labelMedium,
                        color = PegoTextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            -0.05f to "Estricto",
                            0.0f to "Normal",
                            0.05f to "Sensible"
                        ).forEach { (off, label) ->
                            FilterChip(
                                selected = kotlin.math.abs(sensitivityOffset - off) < 0.01f,
                                onClick = {
                                    sensitivityOffset = off
                                    VoiceProfileStore.saveSensitivity(context, off)
                                },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PegoGreen.copy(alpha = 0.22f),
                                    selectedLabelColor = PegoGreen
                                )
                            )
                        }
                    }

                    // Live Voice Match Tester card
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (liveMatched) PegoGreen.copy(alpha = 0.18f) else PegoCard)
                            .border(
                                1.dp,
                                if (liveMatched) PegoGreen else Color.White.copy(alpha = 0.1f),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (liveMatched) "¡VOZ RECONOCIDA! ✓" else "Similitud en vivo",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = if (liveMatched) PegoGreen else Color.White
                            )
                            Text(
                                text = "${(liveSimilarity * 100).toInt()}% (meta ${(effectiveThreshold * 100).toInt()}%)",
                                style = MaterialTheme.typography.labelSmall,
                                color = PegoTextSecondary
                            )
                        }
                        LinearProgressIndicator(
                            progress = { liveSimilarity.coerceIn(0f, 1f) },
                            color = if (liveMatched) PegoGreen else Color(0xFF64B5F6),
                            trackColor = Color.White.copy(alpha = 0.1f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(CircleShape)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { toggleLiveTest() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isTestingLive) Icons.Rounded.Stop else Icons.Rounded.Mic,
                                    contentDescription = null,
                                    tint = PegoGreen,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isTestingLive) "Detener prueba" else "Probar mi voz",
                                    color = PegoGreen,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    testJob?.cancel()
                                    isTestingLive = false
                                    enrolledTemplates.clear()
                                    sampleDurationsMs.clear()
                                    builtProfileJson = null
                                    liveTestHits = 0
                                    feedbackText = "Graba 3 muestras nuevas diciendo \"$wakeWord\"."
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Re-entrenar",
                                    tint = PegoTextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        if (liveTestHits > 0) {
                            Text(
                                text = "Detecciones exitosas en prueba: $liveTestHits",
                                style = MaterialTheme.typography.labelSmall,
                                color = PegoGreen
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    testJob?.cancel()
                    VoiceProfileStore.saveSensitivity(context, sensitivityOffset)
                    onProfileSavedAndActivate()
                },
                enabled = builtProfileJson != null && !isRecordingSample,
                colors = ButtonDefaults.buttonColors(containerColor = PegoGreen, contentColor = Color.Black)
            ) {
                Text("Activar Oye PEGO", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = {
                testJob?.cancel()
                onDismiss()
            }) {
                Text("Cerrar", color = PegoTextSecondary)
            }
        }
    )
}

@SuppressLint("MissingPermission")
private suspend fun recordSamplePcm(
    durationMs: Int,
    onProgress: (Float, Float) -> Unit
): ShortArray? = withContext(Dispatchers.IO) {
    val totalSamples = (ENROLL_SAMPLE_RATE * durationMs) / 1000
    val minBuf = AudioRecord.getMinBufferSize(
        ENROLL_SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(ENROLL_SAMPLE_RATE)

    val recorder = runCatching {
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            ENROLL_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
    }.getOrNull() ?: return@withContext null

    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
        runCatching { recorder.release() }
        return@withContext null
    }

    val out = ShortArray(totalSamples)
    val chunk = ShortArray(640) // 40ms
    var written = 0

    try {
        recorder.startRecording()
        while (written < totalSamples) {
            val toRead = minOf(chunk.size, totalSamples - written)
            val n = recorder.read(chunk, 0, toRead)
            if (n <= 0) break
            System.arraycopy(chunk, 0, out, written, n)
            written += n

            var sumSq = 0.0
            for (i in 0 until n) {
                val v = chunk[i].toDouble() / 32768.0
                sumSq += v * v
            }
            val rms = sqrt(sumSq / n).toFloat()
            val normLevel = (rms * 5.0f).coerceIn(0f, 1f)
            val progress = written.toFloat() / totalSamples.toFloat()
            withContext(Dispatchers.Main) {
                onProgress(progress, normLevel)
            }
        }
    } catch (_: Exception) {
        return@withContext null
    } finally {
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }
    out.copyOf(written)
}

@SuppressLint("MissingPermission")
private suspend fun runLiveVoiceMatchTest(
    profileJson: String,
    getSensitivity: () -> Float,
    onUpdate: (Float, Boolean) -> Unit
) = withContext(Dispatchers.IO) {
    val minBuf = AudioRecord.getMinBufferSize(
        ENROLL_SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(ENROLL_SAMPLE_RATE)

    val recorder = runCatching {
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            ENROLL_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
    }.getOrNull() ?: return@withContext

    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
        runCatching { recorder.release() }
        return@withContext
    }

    val windowSamples = 25_600 // 1.6s sliding buffer
    val ring = ShortArray(windowSamples)
    var ringPos = 0
    var filled = 0
    val chunk = ShortArray(1600) // 100ms
    var ticks = 0
    var cooldownTicks = 0

    try {
        recorder.startRecording()
        while (isActive) {
            val n = recorder.read(chunk, 0, chunk.size)
            if (n <= 0) continue

            for (i in 0 until n) {
                ring[ringPos] = chunk[i]
                ringPos = (ringPos + 1) % windowSamples
            }
            filled = (filled + n).coerceAtMost(windowSamples)
            ticks++
            if (cooldownTicks > 0) {
                cooldownTicks--
                continue
            }

            // Evaluate every 200ms once we have >= 1.0s audio
            if (filled >= 16_000 && ticks % 2 == 0) {
                val ordered = ShortArray(filled)
                if (filled < windowSamples) {
                    System.arraycopy(ring, 0, ordered, 0, filled)
                } else {
                    val tailLen = windowSamples - ringPos
                    System.arraycopy(ring, ringPos, ordered, 0, tailLen)
                    System.arraycopy(ring, 0, ordered, tailLen, ringPos)
                }

                val scoreJson = PegoRustCore.nativeMatchLiveVoiceJson(
                    pcm16 = ordered,
                    profileJson = profileJson,
                    sensitivityOffset = getSensitivity()
                )
                val obj = runCatching { JSONObject(scoreJson) }.getOrNull()
                val best = obj?.optDouble("bestSimilarity", 0.0)?.toFloat() ?: 0f
                val matched = obj?.optBoolean("matched", false) == true

                withContext(Dispatchers.Main) {
                    onUpdate(best, matched)
                }
                if (matched) {
                    // Clear ring & brief 1.2s cooldown so same utterance doesn't trigger twice
                    ring.fill(0)
                    filled = 0
                    ringPos = 0
                    cooldownTicks = 12
                }
            }
        }
    } finally {
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }
}
