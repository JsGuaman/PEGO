package com.pego.music.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.pego.music.MainActivity
import com.pego.music.PegoApp
import com.pego.music.ui.theme.PegoCard
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary
import com.pego.music.ui.theme.PegoTheme
import kotlinx.coroutines.launch

/**
 * Translucent floating Jarvis overlay activity triggered by:
 * - Android Default Digital Assistant (`ACTION_ASSIST` — long-press home/power over any app!)
 * - Bluetooth/headset voice button (`ACTION_VOICE_COMMAND`)
 * - PEGO Jarvis Quick Settings Tile
 * - In-app Jarvis button in PEGO HomeScreen
 */
class JarvisAssistantActivity : ComponentActivity() {

    private lateinit var voiceIO: JarvisVoiceIO
    private var wasPlayingBeforeListen = false
    private var executedPlaybackCommand = false
    private var pendingAutoListen = false
    private var pendingStartWakeWord = false

    private val requestMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (pendingStartWakeWord) {
                    pendingStartWakeWord = false
                    WakeWordService.start(this)
                } else {
                    beginListeningWithDuck()
                }
            }
        }

    private var onTranscriptCallback: ((String) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as PegoApp).container
        val engine = container.assistantEngine

        voiceIO = JarvisVoiceIO(this) { finalText ->
            onTranscriptCallback?.invoke(finalText)
        }

        val initialConfig = engine.getConfig()
        pendingAutoListen = initialConfig.autoListenOnOpen

        setContent {
            PegoTheme {
                val scope = rememberCoroutineScope()
                val voiceState by voiceIO.state.collectAsState()
                var wakeWordRunning by remember {
                    mutableStateOf(WakeWordService.isActiveAcrossProcesses(this@JarvisAssistantActivity))
                }
                var hasVoiceProfile by remember {
                    mutableStateOf(VoiceProfileStore.hasProfile(this@JarvisAssistantActivity))
                }
                var config by remember { mutableStateOf(engine.getConfig()) }
                var typedCommand by remember { mutableStateOf("") }
                var lastUserText by remember { mutableStateOf("") }
                var isThinking by remember { mutableStateOf(false) }
                var response by remember { mutableStateOf<AssistantResponse?>(null) }
                var showSettings by remember { mutableStateOf(false) }
                var showVoiceEnrollment by remember { mutableStateOf(false) }

                fun executeCommand(text: String) {
                    val trimmed = text.trim()
                    if (trimmed.isBlank() || isThinking) return
                    voiceIO.stopListening()
                    voiceIO.stopSpeaking()
                    lastUserText = trimmed
                    typedCommand = ""
                    isThinking = true
                    executedPlaybackCommand = true

                    scope.launch {
                        val res = engine.handleUtterance(
                            rawUtterance = trimmed,
                            activityContextForCast = this@JarvisAssistantActivity
                        )
                        isThinking = false
                        response = res
                        if (config.ttsEnabled && res.spokenText.isNotBlank()) {
                            voiceIO.speak(res.spokenText)
                        }
                        if (res.openLyrics) {
                            openMainApp(openFullPlayer = true)
                        }
                    }
                }

                onTranscriptCallback = { transcript ->
                    executeCommand(transcript)
                }

                LaunchedEffect(Unit) {
                    if (pendingAutoListen) {
                        pendingAutoListen = false
                        requestMicAndListen()
                    }
                }

                JarvisOverlayScreen(
                    voiceState = voiceState,
                    config = config,
                    wakeWordRunning = wakeWordRunning,
                    hasVoiceProfile = hasVoiceProfile,
                    typedCommand = typedCommand,
                    lastUserText = lastUserText,
                    isThinking = isThinking,
                    response = response,
                    onTypedCommandChange = { typedCommand = it },
                    onSubmitCommand = { executeCommand(it) },
                    onMicToggle = {
                        if (voiceState.isListening) {
                            voiceIO.stopListening()
                        } else {
                            requestMicAndListen()
                        }
                    },
                    onToggleWakeWord = { enable ->
                        if (enable && !VoiceProfileStore.hasProfile(this@JarvisAssistantActivity)) {
                            voiceIO.stopListening()
                            showVoiceEnrollment = true
                        } else {
                            val updated = config.copy(wakeWordEnabled = enable)
                            engine.saveConfig(updated)
                            config = updated
                            wakeWordRunning = enable
                            applyWakeWordServiceState(enable)
                        }
                    },
                    onOpenVoiceEnrollment = {
                        voiceIO.stopListening()
                        showVoiceEnrollment = true
                    },
                    onOpenSettings = {
                        voiceIO.stopListening()
                        showSettings = true
                    },
                    onOpenMainApp = {
                        openMainApp(openFullPlayer = response?.openFullPlayer == true)
                    },
                    onDismiss = { finishCleanly() }
                )

                if (showVoiceEnrollment) {
                    VoiceEnrollmentDialog(
                        wakeWord = config.wakeWord.ifBlank { "Oye PEGO" },
                        onDismiss = {
                            hasVoiceProfile = VoiceProfileStore.hasProfile(this@JarvisAssistantActivity)
                            showVoiceEnrollment = false
                        },
                        onProfileSavedAndActivate = {
                            hasVoiceProfile = VoiceProfileStore.hasProfile(this@JarvisAssistantActivity)
                            val updated = config.copy(wakeWordEnabled = true)
                            engine.saveConfig(updated)
                            config = updated
                            wakeWordRunning = true
                            applyWakeWordServiceState(true)
                            WakeWordService.reloadProfile(this@JarvisAssistantActivity)
                            showVoiceEnrollment = false
                        }
                    )
                }

                if (showSettings) {
                    JarvisSettingsDialog(
                        initialConfig = config,
                        onDismiss = { showSettings = false },
                        onSave = { updated ->
                            engine.saveConfig(updated)
                            config = updated
                            if (updated.wakeWordEnabled && !VoiceProfileStore.hasProfile(this@JarvisAssistantActivity)) {
                                showSettings = false
                                showVoiceEnrollment = true
                            } else {
                                wakeWordRunning = updated.wakeWordEnabled
                                applyWakeWordServiceState(updated.wakeWordEnabled)
                            }
                        },
                        onTestConnection = { draft ->
                            engine.testLlmConnection(draft)
                        }
                    )
                }
            }
        }
    }

    private fun requestMicAndListen() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            beginListeningWithDuck()
        } else {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun beginListeningWithDuck() {
        val player = (application as PegoApp).container.playerController
        if (player.uiState.value.isPlaying) {
            wasPlayingBeforeListen = true
            player.pause()
        }
        voiceIO.startListening()
    }

    private fun openMainApp(openFullPlayer: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_OPEN_FULL_PLAYER, openFullPlayer)
        }
        startActivity(intent)
        finish()
    }

    private fun finishCleanly() {
        if (wasPlayingBeforeListen && !executedPlaybackCommand) {
            (application as PegoApp).container.playerController.resume()
        }
        finish()
    }

    private fun applyWakeWordServiceState(enable: Boolean) {
        if (enable) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                WakeWordService.start(this)
            } else {
                pendingStartWakeWord = true
                requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        } else {
            WakeWordService.stop(this)
        }
    }

    override fun onResume() {
        super.onResume()
        WakeWordService.setOverlayPaused(this, true)
    }

    override fun onPause() {
        WakeWordService.setOverlayPaused(this, false)
        super.onPause()
    }

    override fun onDestroy() {
        WakeWordService.setOverlayPaused(this, false)
        voiceIO.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OPEN_FULL_PLAYER = "pego_open_full_player"
    }
}

@Composable
private fun JarvisOverlayScreen(
    voiceState: VoiceIoState,
    config: AssistantConfig,
    wakeWordRunning: Boolean,
    hasVoiceProfile: Boolean,
    typedCommand: String,
    lastUserText: String,
    isThinking: Boolean,
    response: AssistantResponse?,
    onTypedCommandChange: (String) -> Unit,
    onSubmitCommand: (String) -> Unit,
    onMicToggle: () -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onOpenVoiceEnrollment: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMainApp: () -> Unit,
    onDismiss: () -> Unit
) {
    val suggestions = remember {
        listOf(
            "Pon mi música en aleatorio",
            "¿Qué está sonando?",
            "Descarga esta canción",
            "Pon la letra",
            "Transmite a la tele"
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = PegoSurface,
            tonalElevation = 12.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.25f))
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Header bar (left column uses weight(1f) + ellipsis so Settings/Close NEVER get pushed off-screen!)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = PegoGreen,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = config.wakeWord.ifBlank { "Oye PEGO" },
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = when (config.brainMode) {
                                    AssistantBrainMode.LLM_MCP -> "MCP · ${config.modelName}"
                                    AssistantBrainMode.AUTO -> "Híbrido · ${config.modelName}"
                                    AssistantBrainMode.QUESTIONS_ONLY -> "Solo Preguntas IA"
                                    AssistantBrainMode.RUST_ONLY -> "Rust Offline"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = PegoTextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onOpenMainApp, modifier = Modifier.size(40.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = "Abrir PEGO",
                                tint = PegoTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(onClick = onOpenSettings, modifier = Modifier.size(40.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = "Configurar Oye PEGO",
                                tint = PegoGreen,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Cerrar",
                                tint = PegoTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Prominent Hands-Free Personal Voice Match bar (shows REAL live process status!)
                val isHandsFreeOn = wakeWordRunning
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isHandsFreeOn) PegoGreen.copy(alpha = 0.16f)
                            else PegoCard
                        )
                        .border(
                            width = 1.dp,
                            color = if (isHandsFreeOn) PegoGreen.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.08f),
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable { onToggleWakeWord(!isHandsFreeOn) }
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = if (isHandsFreeOn) PegoGreen else PegoTextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = when {
                                    isHandsFreeOn -> "Voice Match ON · \"${config.wakeWord.ifBlank { "Oye PEGO" }}\""
                                    hasVoiceProfile -> "Activar Voice Match (tu voz)"
                                    else -> "Entrenar mi voz (3 muestras)"
                                },
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isHandsFreeOn) PegoGreen else Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = when {
                                    isHandsFreeOn -> "Proceso independiente activo · Toca para apagar"
                                    hasVoiceProfile -> "Tu huella de voz está lista · Toca para encender"
                                    else -> "Graba 3 muestras diciendo \"Oye PEGO\" como Google"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = PegoTextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    if (hasVoiceProfile) {
                        Text(
                            text = "Probar",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = PegoGreen,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PegoGreen.copy(alpha = 0.14f))
                                .clickable { onOpenVoiceEnrollment() }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = if (isHandsFreeOn) "ON" else "OFF",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (isHandsFreeOn) Color.Black else PegoTextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isHandsFreeOn) PegoGreen else Color.White.copy(alpha = 0.1f))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Pulsing Jarvis Orb
                JarvisOrbButton(
                    isListening = voiceState.isListening,
                    isThinking = isThinking,
                    rmsNormalized = voiceState.rmsNormalized,
                    onClick = onMicToggle
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Live transcript / status text
                val liveCaption = when {
                    voiceState.isListening && voiceState.partialText.isNotBlank() -> "\"${voiceState.partialText}\""
                    voiceState.isListening -> "Escuchando..."
                    isThinking -> "Comparando biblioteca local y ejecutando..."
                    voiceState.errorText != null -> voiceState.errorText
                    lastUserText.isNotBlank() -> "\"$lastUserText\""
                    else -> "Toca el micrófono o dime qué reproducir, crear o comparar"
                }
                Text(
                    text = liveCaption,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (voiceState.errorText != null) Color(0xFFFFB74D) else Color.White,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )

                // Execution response card
                response?.let { res ->
                    Spacer(modifier = Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(PegoCard)
                            .border(
                                width = 1.dp,
                                color = if (res.success) PegoGreen.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.1f),
                                shape = RoundedCornerShape(16.dp)
                            )
                            .padding(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = res.engineBadge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = PegoGreen
                            )
                            Text(
                                text = "${res.latencyMs} ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = PegoTextSecondary
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = res.spokenText,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = Color.White
                            )

                            if (res.detailLines.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                res.detailLines.forEach { line ->
                                    Text(
                                        text = line,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = PegoTextSecondary
                                    )
                                }
                            }
                        }

                        if (res.highlights.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height((res.highlights.size.coerceAtMost(4) * 48).dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(res.highlights) { item ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color.White.copy(alpha = 0.05f))
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.title,
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (item.subtitle.isNotBlank()) {
                                                Text(
                                                    text = item.subtitle,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = PegoTextSecondary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = item.badge,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = if (item.isLocal) PegoGreen else Color(0xFF64B5F6),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    if (item.isLocal) PegoGreen.copy(alpha = 0.16f)
                                                    else Color(0xFF64B5F6).copy(alpha = 0.16f)
                                                )
                                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Quick suggestion chips
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 2.dp)
                ) {
                    items(suggestions) { chip ->
                        SuggestionChip(
                            onClick = { onSubmitCommand(chip) },
                            label = { Text(chip, style = MaterialTheme.typography.labelSmall) },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = PegoCard,
                                labelColor = Color.White
                            ),
                            border = null
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Silent text input fallback
                OutlinedTextField(
                    value = typedCommand,
                    onValueChange = onTypedCommandChange,
                    placeholder = { Text("Escribe una orden para ${config.wakeWord.ifBlank { "Oye PEGO" }}...", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(
                            onClick = { onSubmitCommand(typedCommand) },
                            enabled = typedCommand.isNotBlank() && !isThinking
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = "Enviar",
                                tint = if (typedCommand.isNotBlank()) PegoGreen else PegoTextSecondary
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSubmitCommand(typedCommand) }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = PegoCard,
                        unfocusedContainerColor = PegoCard,
                        focusedBorderColor = PegoGreen,
                        unfocusedBorderColor = Color.Transparent
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun JarvisOrbButton(
    isListening: Boolean,
    isThinking: Boolean,
    rmsNormalized: Float,
    onClick: () -> Unit
) {
    val infinite = rememberInfiniteTransition(label = "jarvis_pulse")
    val idlePulse by infinite.animateFloat(
        initialValue = 1f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    val rmsScale by animateFloatAsState(
        targetValue = if (isListening) 1.05f + (rmsNormalized * 0.28f) else 1f,
        animationSpec = tween(120),
        label = "rms_scale"
    )

    val outerScale = if (isListening) rmsScale else if (isThinking) idlePulse else 1f

    Box(
        modifier = Modifier
            .size(92.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        // Glowing outer ring
        Box(
            modifier = Modifier
                .size(86.dp)
                .scale(outerScale)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            PegoGreen.copy(alpha = if (isListening) 0.45f else 0.22f),
                            Color(0xFF00E5FF).copy(alpha = 0.08f),
                            Color.Transparent
                        )
                    )
                )
        )

        // Core orb button
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        colors = if (isListening) {
                            listOf(PegoGreen, Color(0xFF00E5FF))
                        } else {
                            listOf(Color(0xFF1E2923), PegoCard)
                        }
                    )
                )
                .border(
                    width = 1.5.dp,
                    color = if (isListening) Color.White.copy(alpha = 0.7f) else PegoGreen.copy(alpha = 0.7f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            when {
                isThinking -> CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.5.dp,
                    color = PegoGreen
                )
                isListening -> Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = "Detener",
                    tint = Color.Black,
                    modifier = Modifier.size(30.dp)
                )
                else -> Icon(
                    imageVector = Icons.Rounded.Mic,
                    contentDescription = "Hablar con Jarvis",
                    tint = PegoGreen,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}
