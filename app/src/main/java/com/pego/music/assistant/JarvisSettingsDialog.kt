package com.pego.music.assistant

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.pego.music.ui.theme.PegoCard
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary
import kotlinx.coroutines.launch

@Composable
fun JarvisSettingsDialog(
    initialConfig: AssistantConfig,
    onDismiss: () -> Unit,
    onSave: (AssistantConfig) -> Unit,
    onTestConnection: suspend (AssistantConfig) -> LlmConnectionTestResult
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var brainMode by remember { mutableStateOf(initialConfig.brainMode) }
    var provider by remember { mutableStateOf(initialConfig.provider) }
    var endpointUrl by remember { mutableStateOf(initialConfig.endpointUrl) }
    var modelName by remember { mutableStateOf(initialConfig.modelName) }
    var apiKey by remember { mutableStateOf(initialConfig.apiKey) }
    var localModelPath by remember { mutableStateOf(initialConfig.localModelPath) }
    var ttsEnabled by remember { mutableStateOf(initialConfig.ttsEnabled) }
    var autoListen by remember { mutableStateOf(initialConfig.autoListenOnOpen) }
    var wakeWord by remember { mutableStateOf(initialConfig.wakeWord) }
    var wakeWordEnabled by remember { mutableStateOf(initialConfig.wakeWordEnabled) }

    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<LlmConnectionTestResult?>(null) }

    fun currentDraft() = AssistantConfig(
        brainMode = brainMode,
        provider = provider,
        endpointUrl = endpointUrl.trim(),
        modelName = modelName.trim(),
        apiKey = apiKey.trim(),
        localModelPath = localModelPath.trim(),
        ttsEnabled = ttsEnabled,
        autoListenOnOpen = autoListen,
        wakeWord = wakeWord.trim().ifBlank { AssistantConfig.DEFAULT_WAKE_WORD },
        wakeWordEnabled = wakeWordEnabled
    )

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = PegoGreen,
        unfocusedBorderColor = Color(0xFF333333),
        focusedContainerColor = PegoCard,
        unfocusedContainerColor = PegoCard
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PegoSurface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = PegoGreen)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Configurar Oye PEGO", fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 1. Replace Google Assistant shortcut
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(PegoGreen.copy(alpha = 0.14f))
                        .clickable { openDefaultAssistantSettings(context) }
                        .padding(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Reemplazar a Google Assistant",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = PegoGreen
                        )
                        Icon(
                            Icons.Rounded.OpenInNew,
                            contentDescription = null,
                            tint = PegoGreen,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Toca aquí para elegir Oye PEGO como tu asistente digital de Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = PegoTextSecondary
                    )
                }

                // 2. Brain Mode
                Text(
                    text = "Motor de decisión",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                )
                AssistantBrainMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (brainMode == mode) PegoCard else Color.Transparent)
                            .clickable { brainMode = mode }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = brainMode == mode,
                            onClick = { brainMode = mode },
                            colors = RadioButtonDefaults.colors(selectedColor = PegoGreen)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Column {
                            Text(mode.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(mode.description, style = MaterialTheme.typography.bodySmall, color = PegoTextSecondary)
                        }
                    }
                }

                // 3. LLM Backend Provider
                if (brainMode != AssistantBrainMode.RUST_ONLY) {
                    Text(
                        text = "Conector LLM (Capa 3)",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            Triple(AssistantLlmProvider.OPENAI_COMPATIBLE, "Google Gemini", true),
                            Triple(AssistantLlmProvider.OLLAMA_TAILSCALE, "PC Tailscale", false),
                            Triple(AssistantLlmProvider.ON_DEVICE_LOCAL, "On-Device", false)
                        ).forEach { (p, shortLabel, isGeminiPreset) ->
                            FilterChip(
                                selected = provider == p,
                                onClick = {
                                    provider = p
                                    testResult = null
                                    if (isGeminiPreset) {
                                        endpointUrl = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
                                        if (modelName.isBlank() || modelName.contains(":")) {
                                            modelName = "gemini-2.5-flash"
                                        }
                                    } else if (p == AssistantLlmProvider.OLLAMA_TAILSCALE &&
                                        (endpointUrl.isBlank() || endpointUrl.contains("googleapis"))
                                    ) {
                                        endpointUrl = AssistantConfig.DEFAULT_TAILSCALE_OLLAMA_URL
                                        modelName = AssistantConfig.DEFAULT_OLLAMA_MODEL
                                    }
                                },
                                label = { Text(shortLabel, style = MaterialTheme.typography.labelSmall) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PegoGreen.copy(alpha = 0.22f),
                                    selectedLabelColor = PegoGreen
                                )
                            )
                        }
                    }

                    if (provider == AssistantLlmProvider.ON_DEVICE_LOCAL) {
                        Text(
                            text = "Ruta preparada para modelo local (.litertlm FunctionGemma / Gemma 3 o GGUF):",
                            style = MaterialTheme.typography.bodySmall,
                            color = PegoTextSecondary
                        )
                        OutlinedTextField(
                            value = localModelPath,
                            onValueChange = { localModelPath = it },
                            label = { Text("Ruta del modelo en el teléfono") },
                            placeholder = { Text("/sdcard/Download/functiongemma-270m.litertlm") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        OutlinedTextField(
                            value = endpointUrl,
                            onValueChange = { endpointUrl = it },
                            label = { Text("URL Base OpenAI / Ollama") },
                            placeholder = { Text("http://100.119.202.53:11434/v1") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = modelName,
                            onValueChange = { modelName = it },
                            label = { Text("Modelo") },
                            placeholder = { Text("qwen2.5:3b / llama3.2:3b") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (provider == AssistantLlmProvider.OPENAI_COMPATIBLE) {
                            OutlinedTextField(
                                value = apiKey,
                                onValueChange = { apiKey = it },
                                label = { Text("API Key (Bearer)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = fieldColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            testing = true
                            testResult = null
                            scope.launch {
                                val res = onTestConnection(currentDraft())
                                res.resolvedModel?.let { modelName = it }
                                res.resolvedEndpoint?.let { endpointUrl = it }
                                testResult = res
                                testing = false
                            }
                        },
                        enabled = !testing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (testing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = PegoGreen
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Probando conexión...")
                        } else {
                            Text("Probar conexión LLM", color = PegoGreen)
                        }
                    }

                    testResult?.let { res ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (res.ok) PegoGreen.copy(alpha = 0.14f)
                                    else Color(0xFFCF6679).copy(alpha = 0.16f)
                                )
                                .padding(10.dp)
                        ) {
                            Icon(
                                imageVector = if (res.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = if (res.ok) PegoGreen else Color(0xFFCF6679),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = res.message,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                // 4. Hands-free wake word & Voice toggles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Activación manos libres", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            text = "Di \"${wakeWord.ifBlank { "Oye PEGO" }}\" sin tocar el teléfono",
                            style = MaterialTheme.typography.bodySmall,
                            color = PegoTextSecondary
                        )
                    }
                    Switch(
                        checked = wakeWordEnabled,
                        onCheckedChange = { wakeWordEnabled = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = PegoGreen)
                    )
                }
                OutlinedTextField(
                    value = wakeWord,
                    onValueChange = { wakeWord = it },
                    label = { Text("Palabra de activación") },
                    placeholder = { Text("Oye PEGO") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Respuestas habladas (TTS)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = ttsEnabled,
                        onCheckedChange = { ttsEnabled = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = PegoGreen)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Escuchar al abrir Oye PEGO", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = autoListen,
                        onCheckedChange = { autoListen = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = PegoGreen)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(currentDraft())
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = PegoGreen, contentColor = Color.Black)
            ) {
                Text("Guardar", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar", color = PegoTextSecondary)
            }
        }
    )
}

fun openDefaultAssistantSettings(context: Context) {
    val intents = listOf(
        Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
    )
    for (intent in intents) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) return
    }
}
