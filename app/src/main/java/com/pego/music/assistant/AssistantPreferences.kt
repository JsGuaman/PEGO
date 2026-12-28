package com.pego.music.assistant

import android.content.Context

enum class AssistantBrainMode(val label: String, val description: String) {
    LLM_MCP(
        label = "LLM MCP (Control Total IA)",
        description = "El LLM controla el 100% de PEGO encadenando múltiples herramientas MCP (órdenes complejísimas + preguntas)"
    ),
    AUTO(
        label = "Híbrido Inteligente (Rust + MCP)",
        description = "Rust para controles rápidos (<5ms) + agente LLM MCP para órdenes complejas y preguntas"
    ),
    QUESTIONS_ONLY(
        label = "Solo preguntas IA + Órdenes Rust",
        description = "Rust ejecuta órdenes deterministas; el LLM únicamente responde preguntas sin tocar tu música"
    ),
    RUST_ONLY(
        label = "Solo Rust 100% Offline",
        description = "Sin IA externa, ultra rápido y 100% sin internet"
    )
}

enum class AssistantLlmProvider(val label: String) {
    OLLAMA_TAILSCALE("Ollama / LM Studio (PC vía Tailscale o Wi-Fi)"),
    OPENAI_COMPATIBLE("API Compatible OpenAI (Groq / Gemini / OpenRouter)"),
    ON_DEVICE_LOCAL("Modelo On-Device (.litertlm / GGUF preparado)")
}

data class AssistantConfig(
    val brainMode: AssistantBrainMode = AssistantBrainMode.AUTO,
    val provider: AssistantLlmProvider = AssistantLlmProvider.OLLAMA_TAILSCALE,
    val endpointUrl: String = DEFAULT_TAILSCALE_OLLAMA_URL,
    val modelName: String = DEFAULT_OLLAMA_MODEL,
    val apiKey: String = "",
    val localModelPath: String = "",
    val ttsEnabled: Boolean = true,
    val autoListenOnOpen: Boolean = true,
    val wakeWord: String = DEFAULT_WAKE_WORD,
    val wakeWordEnabled: Boolean = false
) {
    val isRemoteLlmConfigured: Boolean
        get() = provider != AssistantLlmProvider.ON_DEVICE_LOCAL &&
            endpointUrl.isNotBlank() &&
            modelName.isNotBlank()

    companion object {
        const val DEFAULT_TAILSCALE_OLLAMA_URL = "http://100.119.202.53:11434/v1"
        const val DEFAULT_OLLAMA_MODEL = "qwen2.5:3b"
        const val DEFAULT_WAKE_WORD = "Oye PEGO"
    }
}

class AssistantPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("pego_jarvis_assistant_prefs", Context.MODE_PRIVATE)

    fun load(): AssistantConfig {
        val mode = runCatching {
            AssistantBrainMode.valueOf(
                prefs.getString(KEY_BRAIN_MODE, AssistantBrainMode.AUTO.name)
                    ?: AssistantBrainMode.AUTO.name
            )
        }.getOrDefault(AssistantBrainMode.AUTO)

        val provider = runCatching {
            AssistantLlmProvider.valueOf(
                prefs.getString(KEY_PROVIDER, AssistantLlmProvider.OLLAMA_TAILSCALE.name)
                    ?: AssistantLlmProvider.OLLAMA_TAILSCALE.name
            )
        }.getOrDefault(AssistantLlmProvider.OLLAMA_TAILSCALE)

        return AssistantConfig(
            brainMode = mode,
            provider = provider,
            endpointUrl = prefs.getString(KEY_ENDPOINT_URL, AssistantConfig.DEFAULT_TAILSCALE_OLLAMA_URL)
                ?: AssistantConfig.DEFAULT_TAILSCALE_OLLAMA_URL,
            modelName = prefs.getString(KEY_MODEL_NAME, AssistantConfig.DEFAULT_OLLAMA_MODEL)
                ?: AssistantConfig.DEFAULT_OLLAMA_MODEL,
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            localModelPath = prefs.getString(KEY_LOCAL_MODEL_PATH, "") ?: "",
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, true),
            autoListenOnOpen = prefs.getBoolean(KEY_AUTO_LISTEN, true),
            wakeWord = prefs.getString(KEY_WAKE_WORD, AssistantConfig.DEFAULT_WAKE_WORD)
                ?.takeIf { it.isNotBlank() } ?: AssistantConfig.DEFAULT_WAKE_WORD,
            wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        )
    }

    fun save(config: AssistantConfig) {
        prefs.edit()
            .putString(KEY_BRAIN_MODE, config.brainMode.name)
            .putString(KEY_PROVIDER, config.provider.name)
            .putString(KEY_ENDPOINT_URL, config.endpointUrl.trim())
            .putString(KEY_MODEL_NAME, config.modelName.trim())
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_LOCAL_MODEL_PATH, config.localModelPath.trim())
            .putBoolean(KEY_TTS_ENABLED, config.ttsEnabled)
            .putBoolean(KEY_AUTO_LISTEN, config.autoListenOnOpen)
            .putString(KEY_WAKE_WORD, config.wakeWord.trim().ifBlank { AssistantConfig.DEFAULT_WAKE_WORD })
            .putBoolean(KEY_WAKE_WORD_ENABLED, config.wakeWordEnabled)
            .apply()
    }

    companion object {
        private const val KEY_BRAIN_MODE = "brain_mode"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_ENDPOINT_URL = "endpoint_url"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_LOCAL_MODEL_PATH = "local_model_path"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_AUTO_LISTEN = "auto_listen"
        private const val KEY_WAKE_WORD = "wake_word"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
    }
}
