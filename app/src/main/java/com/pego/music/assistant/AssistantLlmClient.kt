package com.pego.music.assistant

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LlmToolCall(
    val id: String = "call_1",
    val name: String,
    val arguments: JSONObject
)

data class LlmPlanResult(
    val toolCalls: List<LlmToolCall> = emptyList(),
    val rawAssistantMessage: JSONObject? = null,
    val replyText: String? = null,
    val latencyMs: Long = 0L,
    val error: String? = null
)

data class McpAgentOutcome(
    val replyText: String,
    val executedTools: List<String> = emptyList(),
    val highlights: List<AssistantHighlightItem> = emptyList(),
    val openFullPlayer: Boolean = false,
    val openLyrics: Boolean = false,
    val latencyMs: Long = 0L,
    val error: String? = null
)

data class LlmConnectionTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val resolvedModel: String? = null,
    val resolvedEndpoint: String? = null
)

/**
 * Layer 3 LLM Connector supporting:
 * - Ollama / LM Studio on PC over Tailscale or LAN (OpenAI-compatible `/v1/chat/completions`)
 * - Cloud OpenAI-compatible APIs (Groq, Gemini OpenAI endpoint, OpenRouter, etc.)
 * - Clean JSON fallback parsing when small models (0.5B-3B) emit tool JSON in text instead of `tool_calls`.
 */
class AssistantLlmClient(baseHttpClient: OkHttpClient) {

    private val client: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Multi-step autonomous MCP Agent Loop (up to 4 tool rounds).
     * Lets the LLM inspect PEGO's real library/playlists/public rankings via MCP read tools,
     * receive real JSON outputs, and chain multiple write/control MCP tools to fulfill
     * arbitrarily complex user requests!
     */
    suspend fun runMcpAgentLoop(
        config: AssistantConfig,
        userUtterance: String,
        initialSnapshotJson: String,
        mcpServer: PegoMcpServer,
        activityContextForCast: android.content.Context?,
        recentHistory: List<Pair<String, String>> = emptyList(),
        maxRounds: Int = 4
    ): McpAgentOutcome = withContext(Dispatchers.IO) {
        if (!config.isRemoteLlmConfigured) {
            return@withContext McpAgentOutcome(
                replyText = "",
                error = "LLM no configurado"
            )
        }

        val startMs = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(config.endpointUrl)
        val cleanModel = config.modelName.trim()
        val cleanApiKey = config.apiKey.trim()
        val mcpToolsSchema = mcpServer.listToolsOpenAiSchema()

        val systemPrompt = """
            Eres Oye PEGO, un asistente musical experto en modo AGENTE MCP con CONTROL TOTAL sobre la app PEGO en Android.
            Respondes SIEMPRE en español natural, inteligente, directo y completo (sin cortar frases).
            FORMATO OBLIGATORIO: NUNCA uses asteriscos (*, **), Markdown, hashtags (#), comillas invertidas (`) ni viñetas; escribe solo texto plano limpio listo para leerse en voz alta.
            ANTES de responder o actuar, LEE con atención el `ESTADO INICIAL DE PEGO` que contiene:
            - `nowPlaying`: la canción exacta que está sonando ahora (título, artista, álbum, progreso, letra si existe).
            - `playlists`: TODAS las playlists del usuario con sus nombres reales y sus canciones.
            - `localLibraryByArtist`: TODAS las canciones descargadas en el teléfono agrupadas por artista con sus IDs reales (`id:título`).
            - `upcomingQueue`: las canciones que siguen en la cola actual.
            - `rustPhoneticMatches`: coincidencias fonéticas que corrigen errores del dictado por voz (ej. "jim" -> "Gym", "fey" -> "Feid").

            Tienes un servidor MCP embebido con 17 herramientas reales (`mcp_*`) y puedes encadenar hasta 4 rondas:
            - Si el usuario pide algo complejo (ej. "busca las 5 mejores de Daft Punk, mira cuáles tengo descargadas, crea una playlist con esas, descarga las que faltan y ponla en aleatorio"), usa primero las herramientas de lectura (`mcp_get_artist_top_rated`, `mcp_get_playlist_tracks`, `mcp_compare_local_library`, `mcp_search_youtube_music`) y en la siguiente ronda ejecuta las acciones (`mcp_manage_playlist`, `mcp_download_tracks`, `mcp_play_custom_queue`, `mcp_play_playlist`).
            - Si el usuario pide reproducir, mezclar, cambiar de canción, crear/editar playlists, descargar o transmitir, SIEMPRE llama a las herramientas MCP correspondientes.
            - Si el usuario hace una pregunta sobre su música, una canción, un artista o cultura general, respóndela con precisión usando los datos REALES del contexto (nunca inventes canciones que no están en `localLibraryByArtist`).
            - Si el dictado por voz transcribió mal un nombre, busca la coincidencia real más cercana en `playlists`, `localLibraryByArtist` o `rustPhoneticMatches`.
        """.trimIndent()

        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            })
            recentHistory.takeLast(8).forEach { (uMsg, aMsg) ->
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", uMsg)
                })
                put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", aMsg)
                })
            }
            put(JSONObject().apply {
                put("role", "user")
                put("content", "SOLICITUD DEL USUARIO: \"$userUtterance\"\n\nESTADO INICIAL DE PEGO:\n$initialSnapshotJson")
            })
        }

        val executedTools = mutableListOf<String>()
        val allHighlights = mutableListOf<AssistantHighlightItem>()
        var openFullPlayer = false
        var openLyrics = false

        for (round in 1..maxRounds) {
            val payload = JSONObject().apply {
                put("model", cleanModel)
                put("temperature", 0.25)
                put("max_tokens", 4096)
                put("messages", messages)
                put("tools", mcpToolsSchema)
                put("tool_choice", "auto")
            }

            val stepResult = executeChatCall(endpoint, cleanApiKey, payload, startMs)
            if (stepResult.error != null) {
                Log.w("OyePegoMcp", "Round $round error: ${stepResult.error}")
                return@withContext McpAgentOutcome(
                    replyText = if (executedTools.isNotEmpty()) {
                        "Ejecuté ${executedTools.size} acciones en PEGO (${executedTools.joinToString(" → ")})."
                    } else "",
                    executedTools = executedTools,
                    highlights = allHighlights,
                    openFullPlayer = openFullPlayer,
                    openLyrics = openLyrics,
                    latencyMs = System.currentTimeMillis() - startMs,
                    error = if (executedTools.isEmpty()) stepResult.error else null
                )
            }

            if (stepResult.toolCalls.isEmpty()) {
                val finalText = sanitizeSpeechText(
                    stepResult.replyText?.takeIf { it.isNotBlank() }
                        ?: if (executedTools.isNotEmpty()) "Listo, orden ejecutada en PEGO." else "Listo."
                )
                Log.w("OyePegoMcp", "Completed in $round round(s), tools=$executedTools")
                return@withContext McpAgentOutcome(
                    replyText = finalText,
                    executedTools = executedTools,
                    highlights = allHighlights,
                    openFullPlayer = openFullPlayer,
                    openLyrics = openLyrics,
                    latencyMs = System.currentTimeMillis() - startMs
                )
            }

            // Build a clean, strictly canonical OpenAI assistant tool_calls message
            // (avoids echoing provider-specific extra fields that Gemini/OpenAI reject on Round 2!)
            val assistantMsg = JSONObject().apply {
                put("role", "assistant")
                stepResult.replyText?.takeIf { it.isNotBlank() }?.let { put("content", it) }
                put("tool_calls", JSONArray().apply {
                    stepResult.toolCalls.forEach { tc ->
                        put(JSONObject().apply {
                            put("id", tc.id)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", tc.name)
                                put("arguments", tc.arguments.toString())
                            })
                        })
                    }
                })
            }
            messages.put(assistantMsg)

            // Execute every requested MCP tool in this round and feed real JSON results back to the LLM!
            for (tc in stepResult.toolCalls) {
                Log.w("OyePegoMcp", "Round $round calling ${tc.name}(${tc.arguments})")
                val exec = mcpServer.callTool(tc.name, tc.arguments, activityContextForCast)
                executedTools.add(tc.name.removePrefix("mcp_"))
                allHighlights.addAll(exec.highlights)
                if (exec.openFullPlayer) openFullPlayer = true
                if (exec.openLyrics) openLyrics = true

                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tc.id)
                    put("content", exec.resultJson)
                })
            }
        }

        // After maxRounds of tool calls, ask LLM for one concise final summary (no tools)
        val summaryPayload = JSONObject().apply {
            put("model", cleanModel)
            put("temperature", 0.3)
            put("max_tokens", 1024)
            put("messages", messages)
        }
        val summaryRes = executeChatCall(endpoint, cleanApiKey, summaryPayload, startMs)
        val finalReply = sanitizeSpeechText(
            summaryRes.replyText?.takeIf { it.isNotBlank() }
                ?: "Listo, completé las acciones en PEGO (${executedTools.joinToString(" → ")})."
        )

        McpAgentOutcome(
            replyText = finalReply,
            executedTools = executedTools,
            highlights = allHighlights,
            openFullPlayer = openFullPlayer,
            openLyrics = openLyrics,
            latencyMs = System.currentTimeMillis() - startMs
        )
    }

    /**
     * Pure Question-Answering mode (NO tool calls, NO playback orders).
     * Uses the user's real PEGO library, playlists, current track, and public stats as context
     * to answer questions clearly and completely in Spanish.
     */
    suspend fun answerQuestionOnly(
        config: AssistantConfig,
        question: String,
        ragContextJson: String,
        recentHistory: List<Pair<String, String>> = emptyList()
    ): LlmPlanResult = withContext(Dispatchers.IO) {
        if (!config.isRemoteLlmConfigured) {
            return@withContext LlmPlanResult(
                error = "LLM no configurado"
            )
        }

        val startMs = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(config.endpointUrl)
        val cleanModel = config.modelName.trim()
        val cleanApiKey = config.apiKey.trim()

        val systemPrompt = """
            Eres Oye PEGO, un asistente experto en música y conocimiento general integrado en la app PEGO.
            Tu rol es ÚNICAMENTE RESPONDER PREGUNTAS con claridad, precisión y en español natural (2 a 4 frases completas sin cortar ideas, o más si el usuario pide una lista).
            FORMATO OBLIGATORIO: NUNCA uses asteriscos (*, **), Markdown, hashtags (#), comillas invertidas (`) ni viñetas; escribe solo texto plano natural listo para leerse en voz alta.
            NO ejecutas ni simules órdenes de reproducción (las órdenes de reproducción las ejecuta PEGO directamente).
            Tienes contexto de la biblioteca real del usuario (playlists, canciones descargadas, canción actual y cola) para responder preguntas sobre su música o gustos con total precisión.
            Nunca inventes que el usuario tiene una canción descargada si no aparece en `localLibrary`.
        """.trimIndent()

        val userPrompt = """
            PREGUNTA DEL USUARIO: "$question"

            CONTEXTO ACTUAL DE PEGO:
            $ragContextJson
        """.trimIndent()

        val messagesArr = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            })
            recentHistory.takeLast(8).forEach { (uMsg, aMsg) ->
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", uMsg)
                })
                put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", aMsg)
                })
            }
            put(JSONObject().apply {
                put("role", "user")
                put("content", userPrompt)
            })
        }

        val payload = JSONObject().apply {
            put("model", cleanModel)
            put("temperature", 0.35)
            put("max_tokens", 4096)
            put("messages", messagesArr)
        }

        val res = executeChatCall(endpoint, cleanApiKey, payload, startMs)
        res.copy(replyText = res.replyText?.let { sanitizeSpeechText(it) })
    }

    suspend fun planTools(
        config: AssistantConfig,
        userUtterance: String,
        ragContextJson: String,
        recentHistory: List<Pair<String, String>> = emptyList()
    ): LlmPlanResult = withContext(Dispatchers.IO) {
        if (!config.isRemoteLlmConfigured) {
            return@withContext LlmPlanResult(
                error = "LLM remoto no configurado"
            )
        }

        val startMs = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(config.endpointUrl)
        val cleanModel = config.modelName.trim()
        val cleanApiKey = config.apiKey.trim()

        val systemPrompt = """
            Eres Oye PEGO, el asistente musical inteligente (estilo J.A.R.V.I.S.) con control TOTAL sobre la app de música PEGO en Android.
            Respondes SIEMPRE en español natural, completo y bien redactado (2 a 4 frases completas, sin cortar ideas; si el usuario pide una lista o explicación más detallada, respóndela completa).
            Tienes acceso a la biblioteca REAL del usuario (todas sus playlists con sus canciones, sus canciones descargadas en local con IDs, lo que está sonando ahora, la cola próxima y coincidencias fonéticas de Rust).
            REGLAS CRÍTICAS:
            1. Si el usuario pide reproducir, mezclar, crear/editar playlists, comparar canciones contra su biblioteca local, descargar, ver letras o transmitir, DEBES invocar una o más herramientas (tools).
            2. Tolera errores del dictado por voz usando las coincidencias fonéticas y la lista real de playlists/canciones del contexto (ej. "jim" -> "Gym", "fey" -> "Feid").
            3. Si el usuario pide una selección personalizada, por estado de ánimo, con exclusiones (ej. "sin reggaetón"), o un orden específico ("primero X y luego canciones parecidas de mis descargas"), usa `play_custom_queue` pasando los títulos o IDs reales de su biblioteca local (o nombres de canciones nuevas si pide algo que no tiene).
            4. Si el usuario hace una pregunta conversacional o sobre sus playlists/canciones (qué tiene descargado, comparaciones, historia de una canción o recomendaciones basadas en su biblioteca), responde de forma útil, precisa y completa basándote en los datos reales del contexto.
            5. Nunca inventes que una canción está descargada si no aparece en `localLibrary` del contexto.
        """.trimIndent()

        val userPrompt = """
            PETICIÓN DEL USUARIO: "$userUtterance"

            BIBLIOTECA Y ESTADO REAL DE PEGO:
            $ragContextJson
        """.trimIndent()

        val messagesArr = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            })
            recentHistory.takeLast(8).forEach { (uMsg, aMsg) ->
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", uMsg)
                })
                put(JSONObject().apply {
                    put("role", "assistant")
                    put("content", aMsg)
                })
            }
            put(JSONObject().apply {
                put("role", "user")
                put("content", userPrompt)
            })
        }

        val payload = JSONObject().apply {
            put("model", cleanModel)
            put("temperature", 0.3)
            put("max_tokens", 4096)
            put("messages", messagesArr)
            put("tools", buildPegoToolsSchema())
            put("tool_choice", "auto")
        }

        val first = executeChatCall(endpoint, cleanApiKey, payload, startMs)
        // Automatic compatibility retry in pure-JSON mode if provider rejects OpenAI `tools` schema (HTTP 400)
        if (first.error != null && first.error.startsWith("HTTP 400")) {
            val jsonFallbackMessages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put(
                        "content",
                        "$systemPrompt\nRESPONDE ÚNICAMENTE un JSON válido sin texto extra: " +
                            "{\"tool\":\"play_playlist|play_song|play_artist|play_library|play_custom_queue|control_playback|create_playlist|manage_playlist|compare_local_library|download_tracks|cast_control|ui_query\",\"arguments\":{...},\"reply\":\"respuesta breve en español\"}"
                    )
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", userPrompt)
                })
            }
            val fallbackPayload = JSONObject().apply {
                put("model", cleanModel)
                put("temperature", 0.25)
                put("max_tokens", 4096)
                put("messages", jsonFallbackMessages)
            }
            return@withContext executeChatCall(endpoint, cleanApiKey, fallbackPayload, startMs)
        }
        first
    }

    private fun executeChatCall(
        endpoint: String,
        apiKey: String,
        payload: JSONObject,
        startMs: Long
    ): LlmPlanResult {
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")

        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - startMs
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@runCatching LlmPlanResult(
                        latencyMs = elapsed,
                        error = "HTTP ${resp.code}: ${rawBody.take(220)}"
                    )
                }
                parseCompletionResponse(rawBody, elapsed)
            }
        }.getOrElse { err ->
            LlmPlanResult(
                latencyMs = System.currentTimeMillis() - startMs,
                error = err.message ?: "No se pudo conectar con el servidor LLM"
            )
        }
    }

    suspend fun testConnection(config: AssistantConfig): LlmConnectionTestResult =
        withContext(Dispatchers.IO) {
            if (config.provider == AssistantLlmProvider.ON_DEVICE_LOCAL) {
                val hasFile = config.localModelPath.isNotBlank() &&
                    java.io.File(config.localModelPath).exists()
                return@withContext if (hasFile) {
                    LlmConnectionTestResult(
                        ok = true,
                        latencyMs = 1L,
                        message = "Archivo de modelo local encontrado (motor Rust activo mientras se integra LiteRT-LM)"
                    )
                } else {
                    LlmConnectionTestResult(
                        ok = false,
                        latencyMs = 0L,
                        message = "Ruta local vacía o inexistente. Usa Ollama/Tailscale o API para LLM inmediato."
                    )
                }
            }

            val cleanEndpointInput = config.endpointUrl.trim()
            val cleanModelInput = config.modelName.trim()
            val cleanApiKey = config.apiKey.trim()

            if (cleanEndpointInput.isBlank() || cleanModelInput.isBlank()) {
                return@withContext LlmConnectionTestResult(
                    ok = false,
                    latencyMs = 0L,
                    message = "Completa la URL del servidor y el nombre del modelo."
                )
            }

            val start = System.currentTimeMillis()
            val endpoint = resolveChatCompletionsUrl(cleanEndpointInput)

            val firstAttempt = executeTestCall(endpoint, cleanModelInput, cleanApiKey, start)
            if (firstAttempt.ok) {
                return@withContext firstAttempt.copy(
                    resolvedModel = cleanModelInput,
                    resolvedEndpoint = endpoint
                )
            }

            // If Google AI Studio returned 404 (model alias not available on this account/region),
            // auto-discover the best active Gemini Flash/Flash-Lite model for this API key!
            if (endpoint.contains("generativelanguage.googleapis.com", ignoreCase = true) &&
                cleanApiKey.isNotBlank() &&
                firstAttempt.message.contains("404")
            ) {
                val discovered = discoverBestGeminiModel(cleanApiKey)
                if (discovered != null && discovered != cleanModelInput) {
                    val retryStart = System.currentTimeMillis()
                    val retry = executeTestCall(endpoint, discovered, cleanApiKey, retryStart)
                    if (retry.ok) {
                        return@withContext retry.copy(
                            message = "Auto-detectado modelo activo: $discovered (${retry.latencyMs} ms)",
                            resolvedModel = discovered,
                            resolvedEndpoint = endpoint
                        )
                    }
                }
            }

            firstAttempt
        }

    private fun executeTestCall(
        endpoint: String,
        model: String,
        apiKey: String,
        startMs: Long
    ): LlmConnectionTestResult {
        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 64)
            put("temperature", 0.0)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", "Responde solo: OK")
                })
            })
        }

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(body.toString().toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - startMs
                if (resp.isSuccessful) {
                    LlmConnectionTestResult(
                        ok = true,
                        latencyMs = elapsed,
                        message = "Conectado a $model en ${elapsed} ms"
                    )
                } else {
                    val errBody = resp.body?.string().orEmpty().take(180)
                    LlmConnectionTestResult(
                        ok = false,
                        latencyMs = elapsed,
                        message = "Error HTTP ${resp.code}: $errBody"
                    )
                }
            }
        }.getOrElse { e ->
            LlmConnectionTestResult(
                ok = false,
                latencyMs = System.currentTimeMillis() - startMs,
                message = "Sin conexión: ${e.message ?: "tiempo agotado"}"
            )
        }
    }

    private fun discoverBestGeminiModel(apiKey: String): String? {
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                val models = root.optJSONArray("models") ?: return@use null
                val candidates = mutableListOf<String>()
                for (i in 0 until models.length()) {
                    val m = models.optJSONObject(i) ?: continue
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                    if (!methods.contains("generateContent")) continue
                    val shortId = m.optString("name", "").removePrefix("models/").trim()
                    if (shortId.startsWith("gemini-") &&
                        !shortId.contains("embedding") &&
                        !shortId.contains("tts") &&
                        !shortId.contains("image") &&
                        !shortId.contains("audio") &&
                        !shortId.contains("vision")
                    ) {
                        candidates.add(shortId)
                    }
                }
                // Prefer high-quota fast flash-lite / flash models
                val preferredOrder = listOf(
                    "gemini-2.5-flash-lite",
                    "gemini-2.5-flash",
                    "gemini-2.0-flash-lite",
                    "gemini-2.0-flash"
                )
                preferredOrder.firstOrNull { it in candidates }
                    ?: candidates.firstOrNull { it.contains("flash-lite") }
                    ?: candidates.firstOrNull { it.contains("flash") }
                    ?: candidates.firstOrNull()
            }
        }.getOrNull()
    }

    private fun resolveChatCompletionsUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            return when {
                trimmed.endsWith("/chat/completions") -> trimmed
                trimmed.endsWith("/openai") -> "$trimmed/chat/completions"
                else -> "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
            }
        }
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.endsWith("/openai") -> "$trimmed/chat/completions"
            trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    private fun parseCompletionResponse(rawBody: String, elapsedMs: Long): LlmPlanResult {
        val root = JSONObject(rawBody)
        val choices = root.optJSONArray("choices")
        val message = choices?.optJSONObject(0)?.optJSONObject("message")
            ?: root.optJSONObject("message")
            ?: return LlmPlanResult(latencyMs = elapsedMs, error = "Respuesta LLM vacía")

        val parsedCalls = mutableListOf<LlmToolCall>()
        val toolCallsArr = message.optJSONArray("tool_calls")
        if (toolCallsArr != null) {
            for (i in 0 until toolCallsArr.length()) {
                val tc = toolCallsArr.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name", "").trim()
                if (name.isBlank()) continue
                val callId = tc.optString("id", "").ifBlank { "call_${i + 1}" }
                val argsRaw = fn.opt("arguments")
                val argsObj = when (argsRaw) {
                    is JSONObject -> argsRaw
                    is String -> runCatching { JSONObject(argsRaw) }.getOrDefault(JSONObject())
                    else -> JSONObject()
                }
                parsedCalls.add(LlmToolCall(id = callId, name = name, arguments = argsObj))
            }
        }

        val content = message.optString("content", "").trim()

        // Fallback: small models sometimes output JSON directly in `content`
        if (parsedCalls.isEmpty() && content.contains("{")) {
            extractFallbackToolJson(content)?.let { (fallbackCalls, fallbackReply) ->
                return LlmPlanResult(
                    toolCalls = fallbackCalls,
                    rawAssistantMessage = message,
                    replyText = fallbackReply,
                    latencyMs = elapsedMs
                )
            }
        }

        return LlmPlanResult(
            toolCalls = parsedCalls,
            rawAssistantMessage = message,
            replyText = content.ifBlank { null },
            latencyMs = elapsedMs
        )
    }

    private fun extractFallbackToolJson(content: String): Pair<List<LlmToolCall>, String?>? {
        val cleaned = content
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        if (firstBrace < 0 || lastBrace <= firstBrace) return null

        return runCatching {
            val obj = JSONObject(cleaned.substring(firstBrace, lastBrace + 1))
            val calls = mutableListOf<LlmToolCall>()
            val singleTool = obj.optString("tool", "").ifBlank { obj.optString("name", "") }
            if (singleTool.isNotBlank()) {
                val args = obj.optJSONObject("arguments") ?: JSONObject()
                calls.add(LlmToolCall(id = "fallback_1", name = singleTool, arguments = args))
            }
            val arr = obj.optJSONArray("tools") ?: obj.optJSONArray("tool_calls")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val name = item.optString("tool", "").ifBlank { item.optString("name", "") }
                    if (name.isNotBlank()) {
                        calls.add(
                            LlmToolCall(
                                id = "fallback_${i + 1}",
                                name = name,
                                arguments = item.optJSONObject("arguments") ?: JSONObject()
                            )
                        )
                    }
                }
            }
            if (calls.isEmpty()) null else calls to obj.optString("reply", "").ifBlank { null }
        }.getOrNull()
    }

    private fun buildPegoToolsSchema(): JSONArray = JSONArray().apply {
        put(toolDef(
            name = "play_playlist",
            desc = "Reproduce una playlist local del usuario en modo aleatorio o secuencial.",
            props = mapOf(
                "playlist_query" to prop("string", "Nombre o ID de la playlist local"),
                "shuffle" to prop("boolean", "true para aleatorio, false para secuencial")
            ),
            required = listOf("playlist_query")
        ))
        put(toolDef(
            name = "play_song",
            desc = "Reproduce una canción específica (prioriza biblioteca local) y opcionalmente genera una radio similar.",
            props = mapOf(
                "query" to prop("string", "Título de la canción"),
                "artist_hint" to prop("string", "Artista opcional"),
                "generate_radio" to prop("boolean", "true para generar una lista similar después"),
                "shuffle" to prop("boolean", "Activar aleatorio en la cola generada")
            ),
            required = listOf("query")
        ))
        put(toolDef(
            name = "play_artist",
            desc = "Reproduce canciones de un artista específico (locales + recomendaciones).",
            props = mapOf(
                "artist" to prop("string", "Nombre del artista"),
                "shuffle" to prop("boolean", "Activar aleatorio")
            ),
            required = listOf("artist")
        ))
        put(toolDef(
            name = "play_library",
            desc = "Reproduce toda la biblioteca descargada del usuario.",
            props = mapOf("shuffle" to prop("boolean", "true para aleatorio"))
        ))
        put(toolDef(
            name = "play_custom_queue",
            desc = "Arma y reproduce al instante una cola personalizada eligiendo canciones exactas (por ID local o 'Artista - Título'). Ideal para peticiones por estado de ánimo, exclusiones o secuencias específicas sin crear una playlist permanente.",
            props = mapOf(
                "tracks" to propArray("string", "Lista ordenada de IDs locales o 'Artista - Título' a reproducir"),
                "shuffle" to prop("boolean", "true para aleatorizar después de la primera canción"),
                "label" to prop("string", "Descripción corta de la mezcla armada (ej. 'Mix relajado sin reggaetón')")
            ),
            required = listOf("tracks")
        ))
        put(toolDef(
            name = "control_playback",
            desc = "Controla reproducción: play, pause, next, previous, seek_to, seek_relative, set_shuffle, set_repeat.",
            props = mapOf(
                "action" to prop("string", "play|pause|next|previous|seek_to|seek_relative|set_shuffle|set_repeat"),
                "seconds" to prop("integer", "Segundos para seek_to o delta para seek_relative"),
                "enabled" to prop("boolean", "Valor para set_shuffle"),
                "repeat_mode" to prop("string", "off|all|one para set_repeat")
            ),
            required = listOf("action")
        ))
        put(toolDef(
            name = "create_playlist",
            desc = "Crea una nueva playlist comparando qué canciones ya están descargadas en local y buscando las faltantes.",
            props = mapOf(
                "name" to prop("string", "Nombre de la nueva playlist"),
                "song_queries" to propArray("string", "Lista de canciones o 'Artista - Título' a incluir"),
                "play_after" to prop("boolean", "Reproducir automáticamente al crearla"),
                "shuffle" to prop("boolean", "Reproducir en aleatorio si play_after es true")
            ),
            required = listOf("name")
        ))
        put(toolDef(
            name = "manage_playlist",
            desc = "Agrega la canción actual a una playlist, renombra o elimina una playlist existente.",
            props = mapOf(
                "action" to prop("string", "add_current|rename|delete"),
                "playlist_query" to prop("string", "Nombre de la playlist objetivo"),
                "new_name" to prop("string", "Nuevo nombre si action=rename")
            ),
            required = listOf("action", "playlist_query")
        ))
        put(toolDef(
            name = "compare_local_library",
            desc = "Compara canciones solicitadas o un artista contra la biblioteca descargada local.",
            props = mapOf(
                "queries" to propArray("string", "Canciones a verificar si existen en local"),
                "artist_filter" to prop("string", "Artista para listar qué canciones suyas están descargadas")
            )
        ))
        put(toolDef(
            name = "download_tracks",
            desc = "Descarga la canción actual o una lista de canciones solicitadas.",
            props = mapOf(
                "download_current" to prop("boolean", "true para descargar la canción en reproducción"),
                "queries" to propArray("string", "Canciones a buscar y descargar")
            )
        ))
        put(toolDef(
            name = "cast_control",
            desc = "Transmite la música a un dispositivo DLNA/TV/Bluetooth/Alexa o vuelve al teléfono.",
            props = mapOf(
                "action" to prop("string", "connect|disconnect|open_bluetooth"),
                "device_query" to prop("string", "Nombre del dispositivo destino")
            ),
            required = listOf("action")
        ))
        put(toolDef(
            name = "ui_query",
            desc = "Consulta qué está sonando/qué sigue en la cola o abre la letra sincronizada.",
            props = mapOf(
                "action" to prop("string", "now_playing|show_lyrics")
            ),
            required = listOf("action")
        ))
    }

    private fun toolDef(
        name: String,
        desc: String,
        props: Map<String, JSONObject>,
        required: List<String> = emptyList()
    ): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    props.forEach { (k, v) -> put(k, v) }
                })
                if (required.isNotEmpty()) {
                    put("required", JSONArray(required))
                }
            })
        })
    }

    private fun prop(type: String, desc: String): JSONObject = JSONObject().apply {
        put("type", type)
        put("description", desc)
    }

    private fun propArray(itemType: String, desc: String): JSONObject = JSONObject().apply {
        put("type", "array")
        put("description", desc)
        put("items", JSONObject().apply { put("type", itemType) })
    }
}
