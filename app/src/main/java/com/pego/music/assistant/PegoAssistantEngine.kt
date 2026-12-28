package com.pego.music.assistant

import android.content.Context
import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.data.download.DownloadOrchestrator
import com.pego.music.data.extractor.YouTubeExtractorRepository
import com.pego.music.data.local.PegoDao
import com.pego.music.data.local.PlaylistEntity
import com.pego.music.data.local.PlaylistTrackCrossRef
import com.pego.music.data.local.PlaylistWithTracks
import com.pego.music.data.local.TrackEntity
import com.pego.music.data.metadata.TitleCleaner
import com.pego.music.data.recommend.RecommendationEngine
import com.pego.music.domain.model.DownloadStatus
import com.pego.music.domain.model.TrackItem
import com.pego.music.player.CastDeviceManager
import com.pego.music.player.PlayerController
import com.pego.music.player.RepeatMode
import com.pego.music.player.VoiceCommandRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AssistantHighlightItem(
    val title: String,
    val subtitle: String,
    val badge: String,
    val isLocal: Boolean
)

data class AssistantResponse(
    val spokenText: String,
    val detailLines: List<String> = emptyList(),
    val highlights: List<AssistantHighlightItem> = emptyList(),
    val engineBadge: String = "Rust Local",
    val latencyMs: Long = 0L,
    val success: Boolean = true,
    val openFullPlayer: Boolean = false,
    val openLyrics: Boolean = false
)

/**
 * Central Hybrid Assistant Engine ("PEGO Jarvis") with total control over PEGO:
 * - Layer 2: Pure-Rust fuzzy + Spanish phonetic matcher over local Room playlists, tracks & artists (<5ms)
 * - Layer 3: Compact RAG + Tool-Calling LLM (Ollama over Tailscale/LAN, OpenAI-compatible APIs,
 *            and ready hook for on-device LiteRT-LM/GGUF)
 * - Executes directly against AppContainer services so it works even when MainActivity is closed
 *   (e.g., triggered from ACTION_ASSIST over any Android app or Quick Settings Tile).
 */
class PegoAssistantEngine(
    private val dao: PegoDao,
    private val playerController: PlayerController,
    private val castDeviceManager: CastDeviceManager,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val extractorRepo: YouTubeExtractorRepository,
    private val recommendationEngine: RecommendationEngine,
    private val voiceCommandRouter: VoiceCommandRouter,
    private val preferences: AssistantPreferences,
    private val llmClient: AssistantLlmClient,
    private val mcpServer: PegoMcpServer
) {
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recentConversation = ArrayDeque<Pair<String, String>>()
    @Volatile
    private var lastTurnTimestampMs: Long = 0L

    fun clearSessionMemory() {
        synchronized(recentConversation) {
            recentConversation.clear()
            lastTurnTimestampMs = 0L
        }
    }

    fun getConfig(): AssistantConfig = preferences.load()

    fun saveConfig(config: AssistantConfig) = preferences.save(config)

    suspend fun testLlmConnection(config: AssistantConfig): LlmConnectionTestResult {
        return llmClient.testConnection(config)
    }

    suspend fun handleUtterance(
        rawUtterance: String,
        activityContextForCast: Context? = null
    ): AssistantResponse = withContext(Dispatchers.IO) {
        val text = rawUtterance.trim()
        if (text.isBlank()) {
            return@withContext AssistantResponse(
                spokenText = "No te escuché bien. ¿Qué quieres que ponga en PEGO?",
                success = false
            )
        }

        val startMs = System.currentTimeMillis()
        val config = preferences.load()

        val playlists = dao.getPlaylistsWithTracksOnce()
        val allTracks = dao.getAllTracksOnce()
        val downloadedTracks = allTracks
            .filter { it.downloadStatus == DownloadStatus.COMPLETED.name }
            .map { it.toDomain() }

        val ragMatchJson = runRustLibraryMatch(text, playlists, allTracks, topK = 8)
        val parsedRustJson = PegoRustCore.nativeParseVoiceCommandJson(text, "", "", "", "")
        val parsedRustObj = runCatching { JSONObject(parsedRustJson) }.getOrDefault(JSONObject())
        val rustAction = parsedRustObj.optString("action", "askQuestion")

        // Pure instant transport controls (<5ms) for Hybrid AUTO mode
        val isInstantTransport = rustAction in setOf(
            "next", "previous", "pause", "resume",
            "setShuffle", "setRepeat", "seekTo", "seekRelative",
            "downloadCurrent", "showLyrics", "disconnectCast"
        )
        val isQuestion = rustAction == "askQuestion" || rustAction == "needsLlm"

        val historySnapshot = synchronized(recentConversation) {
            if (System.currentTimeMillis() - lastTurnTimestampMs > 10 * 60 * 1000L) {
                recentConversation.clear()
            }
            recentConversation.toList()
        }

        // 1. MODE: LLM_MCP (Full Autonomous MCP Agent) OR Hybrid AUTO (for everything except 1-word transport!)
        val useMcpAgent = config.isRemoteLlmConfigured && when (config.brainMode) {
            AssistantBrainMode.LLM_MCP -> true
            AssistantBrainMode.AUTO -> !isInstantTransport
            AssistantBrainMode.QUESTIONS_ONLY -> false
            AssistantBrainMode.RUST_ONLY -> false
        }

        var mcpFallbackDetail: String? = null
        if (useMcpAgent) {
            val ragContext = buildCompactRagSnapshotJson(
                ragMatchJson = ragMatchJson,
                playlists = playlists,
                downloadedTracks = downloadedTracks
            )
            val outcome = llmClient.runMcpAgentLoop(
                config = config,
                userUtterance = text,
                initialSnapshotJson = ragContext,
                mcpServer = mcpServer,
                activityContextForCast = activityContextForCast,
                recentHistory = historySnapshot,
                maxRounds = 4
            )
            if (outcome.error == null && outcome.replyText.isNotBlank()) {
                rememberTurn(text, outcome.replyText)
                val traceLines = if (outcome.executedTools.isNotEmpty()) {
                    listOf("MCP: ${outcome.executedTools.joinToString(" → ")}")
                } else emptyList()
                return@withContext AssistantResponse(
                    spokenText = outcome.replyText,
                    detailLines = traceLines,
                    highlights = outcome.highlights.take(8),
                    engineBadge = if (outcome.executedTools.isNotEmpty()) {
                        "MCP ${config.modelName} (${outcome.executedTools.size} tools)"
                    } else {
                        "MCP ${config.modelName}"
                    },
                    latencyMs = System.currentTimeMillis() - startMs,
                    success = true,
                    openFullPlayer = outcome.openFullPlayer,
                    openLyrics = outcome.openLyrics
                )
            } else {
                mcpFallbackDetail = "Respaldo Rust (MCP: ${outcome.error?.take(90) ?: "sin respuesta"})"
            }
        }

        // 2. MODE: QUESTIONS_ONLY -> LLM ONLY answers questions (NO tools, NEVER touches playback/playlists)
        if (config.brainMode == AssistantBrainMode.QUESTIONS_ONLY && isQuestion && config.isRemoteLlmConfigured) {
            val ragContext = buildCompactRagSnapshotJson(
                ragMatchJson = ragMatchJson,
                playlists = playlists,
                downloadedTracks = downloadedTracks
            )
            val answer = llmClient.answerQuestionOnly(
                config = config,
                question = text,
                ragContextJson = ragContext,
                recentHistory = historySnapshot
            )
            if (answer.error == null && !answer.replyText.isNullOrBlank()) {
                rememberTurn(text, answer.replyText)
                return@withContext AssistantResponse(
                    spokenText = answer.replyText,
                    engineBadge = "IA ${config.modelName} (Solo Pregunta)",
                    latencyMs = System.currentTimeMillis() - startMs,
                    success = true
                )
            }
            return@withContext AssistantResponse(
                spokenText = "No pude consultar la IA en este momento.",
                detailLines = listOf("Detalle: ${answer.error ?: "sin respuesta"}"),
                engineBadge = "IA sin respuesta",
                latencyMs = System.currentTimeMillis() - startMs,
                success = false
            )
        }

        // 3. Layer 2: Deterministic Local Rust Engine (instant offline execution or fallback)
        val rustResponse = executeRustCommand(
            rawText = text,
            cmdObj = parsedRustObj,
            ragMatchJson = ragMatchJson,
            playlists = playlists,
            allTracks = allTracks,
            downloadedTracks = downloadedTracks,
            activityContextForCast = activityContextForCast,
            llmConfigured = config.isRemoteLlmConfigured
        )

        rememberTurn(text, rustResponse.spokenText)
        rustResponse.copy(
            detailLines = if (mcpFallbackDetail != null) {
                rustResponse.detailLines + mcpFallbackDetail
            } else {
                rustResponse.detailLines
            },
            engineBadge = if (mcpFallbackDetail != null) "Rust (Respaldo)" else "Rust Local",
            latencyMs = System.currentTimeMillis() - startMs
        )
    }

    private fun rememberTurn(user: String, assistant: String) {
        synchronized(recentConversation) {
            if (recentConversation.size >= 10) {
                recentConversation.removeFirst()
            }
            recentConversation.addLast(user to assistant)
            lastTurnTimestampMs = System.currentTimeMillis()
        }
    }

    private suspend fun executeRustCommand(
        rawText: String,
        cmdObj: JSONObject,
        ragMatchJson: String,
        playlists: List<PlaylistWithTracks>,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>,
        activityContextForCast: Context?,
        llmConfigured: Boolean
    ): AssistantResponse {
        val action = cmdObj.optString("action", "")
        val shuffle: Boolean? = if (cmdObj.has("shuffle") && !cmdObj.isNull("shuffle")) {
            cmdObj.optBoolean("shuffle")
        } else null

        return when (action) {
            "playPlaylist" -> execPlayPlaylist(
                query = cmdObj.optString("query", ""),
                shuffle = shuffle,
                playlists = playlists,
                downloadedTracks = downloadedTracks
            )

            "playSongAndRadio" -> execPlaySong(
                query = cmdObj.optString("query", ""),
                artistHint = cmdObj.optString("artist_hint", "").ifBlank { null },
                shuffle = shuffle,
                generateRadio = true,
                playlists = playlists,
                allTracks = allTracks,
                downloadedTracks = downloadedTracks
            )

            "playArtist" -> execPlayArtist(
                artistQuery = cmdObj.optString("artist", ""),
                shuffle = shuffle,
                downloadedTracks = downloadedTracks
            )

            "playTopArtist" -> execPlayTopArtist(
                artistQuery = cmdObj.optString("artist", ""),
                shuffle = shuffle,
                downloadedTracks = downloadedTracks
            )

            "playTopPlaylist" -> execPlayTopPlaylist(
                query = cmdObj.optString("query", ""),
                shuffle = shuffle,
                playlists = playlists,
                downloadedTracks = downloadedTracks
            )

            "playSong" -> {
                val query = cmdObj.optString("query", "")
                val artistHint = cmdObj.optString("artist_hint", "").ifBlank { null }
                // Smart disambiguation: if no artist hint and Rust fuzzy matcher sees a very strong playlist hit (>= 0.88), play that playlist!
                val ragObj = runCatching { JSONObject(ragMatchJson) }.getOrNull()
                val topPl = ragObj?.optJSONArray("topPlaylists")?.optJSONObject(0)
                val topTrack = ragObj?.optJSONArray("topTracks")?.optJSONObject(0)
                val plScore = topPl?.optDouble("score", 0.0) ?: 0.0
                val trScore = topTrack?.optDouble("score", 0.0) ?: 0.0
                if (artistHint == null && plScore >= 0.86 && plScore > trScore + 0.05) {
                    execPlayPlaylist(topPl!!.optString("name", query), shuffle, playlists, downloadedTracks)
                } else {
                    execPlaySong(
                        query = query,
                        artistHint = artistHint,
                        shuffle = shuffle,
                        generateRadio = false,
                        playlists = playlists,
                        allTracks = allTracks,
                        downloadedTracks = downloadedTracks
                    )
                }
            }

            "playLibrary" -> execPlayLibrary(shuffle ?: true, downloadedTracks)

            "next" -> execPlaybackControl("next", null, null, null)
            "previous" -> execPlaybackControl("previous", null, null, null)
            "pause" -> execPlaybackControl("pause", null, null, null)
            "resume" -> execPlaybackControl("play", null, null, null)
            "setShuffle" -> execPlaybackControl("set_shuffle", null, cmdObj.optBoolean("enabled", true), null)
            "setRepeat" -> execPlaybackControl("set_repeat", null, null, cmdObj.optString("mode", "off"))
            "seekTo" -> execPlaybackControl("seek_to", cmdObj.optLong("seconds", 0L), null, null)
            "seekRelative" -> execPlaybackControl("seek_relative", cmdObj.optLong("delta_seconds", 15L), null, null)

            "createPlaylist" -> {
                val name = cmdObj.optString("name", "").trim()
                val seedsArr = cmdObj.optJSONArray("seed_queries") ?: JSONArray()
                val seeds = (0 until seedsArr.length()).mapNotNull {
                    seedsArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                execCreatePlaylist(
                    name = name,
                    songQueries = seeds,
                    playAfter = seeds.isNotEmpty(),
                    shuffle = shuffle,
                    allTracks = allTracks,
                    downloadedTracks = downloadedTracks
                )
            }

            "addCurrentToPlaylist" -> execAddCurrentToPlaylist(
                playlistQuery = cmdObj.optString("playlist_query", ""),
                playlists = playlists
            )

            "renamePlaylist" -> execRenamePlaylist(
                oldQuery = cmdObj.optString("old_query", ""),
                newName = cmdObj.optString("new_name", ""),
                playlists = playlists
            )

            "deletePlaylist" -> execDeletePlaylist(
                playlistQuery = cmdObj.optString("playlist_query", ""),
                playlists = playlists
            )

            "downloadCurrent" -> execDownloadTracks(
                downloadCurrent = true,
                queries = emptyList(),
                downloadedTracks = downloadedTracks
            )

            "downloadSong" -> execDownloadTracks(
                downloadCurrent = false,
                queries = listOf(cmdObj.optString("query", "")),
                downloadedTracks = downloadedTracks
            )

            "castToDevice" -> execCastControl(
                action = "connect",
                deviceQuery = cmdObj.optString("device_query", ""),
                activityContext = activityContextForCast
            )

            "disconnectCast" -> execCastControl(
                action = "disconnect",
                deviceQuery = "",
                activityContext = activityContextForCast
            )

            "nowPlaying" -> execNowPlaying()
            "showLyrics" -> execShowLyrics()

            "compareLibrary" -> {
                val qArr = cmdObj.optJSONArray("queries") ?: JSONArray()
                val queries = (0 until qArr.length()).mapNotNull {
                    qArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                val artistFilter = cmdObj.optString("artist_filter", "").ifBlank { null }
                execCompareLibrary(queries, artistFilter, allTracks, downloadedTracks)
            }

            "askQuestion", "needsLlm" -> {
                AssistantResponse(
                    spokenText = "Para responder preguntas con IA, configura Google Gemini en Ajustes de Oye PEGO.",
                    engineBadge = "Rust Local",
                    success = false
                )
            }

            else -> execPlaySong(
                query = rawText,
                artistHint = null,
                shuffle = shuffle,
                generateRadio = false,
                playlists = playlists,
                allTracks = allTracks,
                downloadedTracks = downloadedTracks
            )
        }
    }

    private suspend fun executeLlmToolCall(
        call: LlmToolCall,
        playlists: List<PlaylistWithTracks>,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>,
        activityContextForCast: Context?
    ): AssistantResponse {
        val args = call.arguments
        return when (call.name) {
            "play_playlist" -> execPlayPlaylist(
                query = args.optString("playlist_query", ""),
                shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null,
                playlists = playlists,
                downloadedTracks = downloadedTracks
            )

            "play_song" -> execPlaySong(
                query = args.optString("query", ""),
                artistHint = args.optString("artist_hint", "").ifBlank { null },
                shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null,
                generateRadio = args.optBoolean("generate_radio", false),
                playlists = playlists,
                allTracks = allTracks,
                downloadedTracks = downloadedTracks
            )

            "play_artist" -> execPlayArtist(
                artistQuery = args.optString("artist", ""),
                shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null,
                downloadedTracks = downloadedTracks
            )

            "play_library" -> execPlayLibrary(
                shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else true,
                downloadedTracks = downloadedTracks
            )

            "play_custom_queue" -> {
                val arr = args.optJSONArray("tracks") ?: JSONArray()
                val items = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                execPlayCustomQueue(
                    trackRefs = items,
                    shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else false,
                    label = args.optString("label", "Mix de Jarvis").ifBlank { "Mix de Jarvis" },
                    allTracks = allTracks,
                    downloadedTracks = downloadedTracks
                )
            }

            "control_playback" -> execPlaybackControl(
                action = args.optString("action", ""),
                seconds = if (args.has("seconds") && !args.isNull("seconds")) args.optLong("seconds") else null,
                enabled = if (args.has("enabled") && !args.isNull("enabled")) args.optBoolean("enabled") else null,
                repeatMode = args.optString("repeat_mode", "").ifBlank { null }
            )

            "create_playlist" -> {
                val arr = args.optJSONArray("song_queries") ?: JSONArray()
                val songs = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                execCreatePlaylist(
                    name = args.optString("name", "Nueva Playlist"),
                    songQueries = songs,
                    playAfter = args.optBoolean("play_after", true),
                    shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null,
                    allTracks = allTracks,
                    downloadedTracks = downloadedTracks
                )
            }

            "manage_playlist" -> when (args.optString("action")) {
                "add_current" -> execAddCurrentToPlaylist(args.optString("playlist_query", ""), playlists)
                "rename" -> execRenamePlaylist(
                    oldQuery = args.optString("playlist_query", ""),
                    newName = args.optString("new_name", ""),
                    playlists = playlists
                )
                "delete" -> execDeletePlaylist(args.optString("playlist_query", ""), playlists)
                else -> AssistantResponse("Acción de playlist desconocida.", success = false)
            }

            "compare_local_library" -> {
                val arr = args.optJSONArray("queries") ?: JSONArray()
                val queries = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                execCompareLibrary(
                    queries = queries,
                    artistFilter = args.optString("artist_filter", "").ifBlank { null },
                    allTracks = allTracks,
                    downloadedTracks = downloadedTracks
                )
            }

            "download_tracks" -> {
                val arr = args.optJSONArray("queries") ?: JSONArray()
                val queries = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                execDownloadTracks(
                    downloadCurrent = args.optBoolean("download_current", false),
                    queries = queries,
                    downloadedTracks = downloadedTracks
                )
            }

            "cast_control" -> execCastControl(
                action = args.optString("action", "connect"),
                deviceQuery = args.optString("device_query", ""),
                activityContext = activityContextForCast
            )

            "ui_query" -> when (args.optString("action")) {
                "show_lyrics" -> execShowLyrics()
                else -> execNowPlaying()
            }

            else -> AssistantResponse("No reconocí la herramienta ${call.name}.", success = false)
        }
    }

    // ==================== PEGO TOTAL CONTROL EXECUTORS ====================

    private suspend fun execPlayPlaylist(
        query: String,
        shuffle: Boolean?,
        playlists: List<PlaylistWithTracks>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val matched = findBestPlaylistFuzzy(query, playlists)
            ?: return AssistantResponse(
                spokenText = "No encontré una playlist parecida a \"$query\".",
                detailLines = if (playlists.isNotEmpty()) {
                    listOf("Playlists disponibles: ${playlists.joinToString(", ") { it.playlist.name }}")
                } else {
                    listOf("Todavía no tienes playlists locales creadas.")
                },
                success = false
            )

        if (matched.tracks.isEmpty()) {
            return AssistantResponse(
                spokenText = "La playlist ${matched.playlist.name} está vacía.",
                success = false
            )
        }

        val downloadedByKey = downloadedTracks.associateBy { normalizeTrackKey(it) }
        val resolvedTracks = matched.tracks.map { entity ->
            val domain = entity.toDomain()
            if (domain.isDownloaded) domain else downloadedByKey[normalizeTrackKey(domain)] ?: domain
        }

        val effectiveShuffle = shuffle ?: playerController.uiState.value.shuffleEnabled
        val startTrack = if (effectiveShuffle) resolvedTracks.random() else resolvedTracks.first()

        withContext(Dispatchers.Main) {
            if (shuffle != null) {
                playerController.setShuffleEnabled(shuffle)
            }
            dispatchPlayTrack(startTrack, resolvedTracks)
        }

        val modeText = if (effectiveShuffle) "en modo aleatorio" else "en orden secuencial"
        val localCount = resolvedTracks.count { it.isDownloaded }
        return AssistantResponse(
            spokenText = "Reproduciendo tu playlist ${matched.playlist.name} $modeText, ${resolvedTracks.size} canciones.",
            detailLines = listOf("$localCount descargadas en local · Empezando con ${startTrack.cleanTitle}"),
            highlights = listOf(
                AssistantHighlightItem(
                    title = matched.playlist.name,
                    subtitle = "${resolvedTracks.size} canciones · $modeText",
                    badge = "Playlist",
                    isLocal = localCount > 0
                )
            ),
            openFullPlayer = true
        )
    }

    private suspend fun execPlaySong(
        query: String,
        artistHint: String?,
        shuffle: Boolean?,
        generateRadio: Boolean,
        playlists: List<PlaylistWithTracks>,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val fullQuery = listOfNotNull(query.takeIf { it.isNotBlank() }, artistHint?.takeIf { it.isNotBlank() })
            .joinToString(" ")
        if (fullQuery.isBlank()) {
            return execPlayLibrary(shuffle ?: true, downloadedTracks)
        }

        // 1. Rust fuzzy + phonetic match against local downloaded library first
        val localHit = findBestTrackFuzzy(fullQuery, playlists, allTracks)
        val chosenTrack: TrackItem
        val fromLocal: Boolean

        if (localHit != null) {
            chosenTrack = localHit
            fromLocal = localHit.isDownloaded
        } else {
            val ytHit = runCatching {
                extractorRepo.searchMusic(fullQuery, originalsOnly = true).firstOrNull()
            }.getOrNull()
                ?: return AssistantResponse(
                    spokenText = "No encontré la canción $fullQuery.",
                    success = false
                )
            // Re-check if already downloaded under another ID
            val dlMatch = downloadedTracks.firstOrNull { normalizeTrackKey(it) == normalizeTrackKey(ytHit) }
            chosenTrack = dlMatch ?: ytHit
            fromLocal = dlMatch != null
        }

        withContext(Dispatchers.Main) {
            if (shuffle != null) {
                playerController.setShuffleEnabled(shuffle)
            }
            dispatchPlayTrack(chosenTrack, listOf(chosenTrack))
        }

        if (generateRadio) {
            bgScope.launch {
                val radio = voiceCommandRouter.generateRadioTracks(chosenTrack, limit = 20)
                if (radio.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        playerController.appendTracksToActiveQueue(radio)
                    }
                }
            }
        }

        val originBadge = if (fromLocal) "Local" else "Online"
        val spoken = if (generateRadio) {
            "Poniendo ${chosenTrack.cleanTitle} de ${chosenTrack.artist} y generando una lista similar."
        } else {
            "Reproduciendo ${chosenTrack.cleanTitle} de ${chosenTrack.artist}."
        }
        return AssistantResponse(
            spokenText = spoken,
            highlights = listOf(
                AssistantHighlightItem(
                    title = chosenTrack.cleanTitle.ifBlank { chosenTrack.title },
                    subtitle = chosenTrack.artist,
                    badge = if (generateRadio) "$originBadge + Radio" else originBadge,
                    isLocal = fromLocal
                )
            ),
            openFullPlayer = true
        )
    }

    private suspend fun execPlayArtist(
        artistQuery: String,
        shuffle: Boolean?,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val localOfArtist = downloadedTracks.filter {
            TitleCleaner.isExplicitArtistMatch(artistQuery, it.artist, it.title) ||
                PegoRustCore.nativeTokenOverlapScore(artistQuery, it.artist) >= 0.7
        }
        val onlineOfArtist = runCatching {
            recommendationEngine.recommendStrictForArtist(artistQuery, downloadedTracks, limit = 18)
        }.getOrDefault(emptyList())

        val combined = (localOfArtist + onlineOfArtist).distinctBy { normalizeTrackKey(it) }
        if (combined.isEmpty()) {
            return AssistantResponse("No encontré canciones de $artistQuery.", success = false)
        }

        val effectiveShuffle = shuffle ?: true
        val start = if (effectiveShuffle) combined.random() else combined.first()
        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(effectiveShuffle)
            dispatchPlayTrack(start, combined)
        }

        val primaryArtist = TitleCleaner.extractPrimaryArtist(start.artist)
        return AssistantResponse(
            spokenText = "Reproduciendo música de $primaryArtist, ${localOfArtist.size} locales y ${combined.size - localOfArtist.size} recomendadas.",
            highlights = listOf(
                AssistantHighlightItem(
                    title = primaryArtist,
                    subtitle = "${combined.size} canciones (${localOfArtist.size} descargadas)",
                    badge = "Artista",
                    isLocal = localOfArtist.isNotEmpty()
                )
            ),
            openFullPlayer = true
        )
    }

    private suspend fun execPlayTopArtist(
        artistQuery: String,
        shuffle: Boolean?,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val ranked = recommendationEngine.rankArtistTopTracks(
            rawArtist = artistQuery,
            downloadedTracks = downloadedTracks,
            limit = 20
        )
        if (ranked.isEmpty()) {
            return execPlayArtist(artistQuery, shuffle, downloadedTracks)
        }

        val effectiveShuffle = shuffle ?: false
        val start = if (effectiveShuffle) ranked.random() else ranked.first()
        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(effectiveShuffle)
            dispatchPlayTrack(start, ranked)
        }

        val primaryArtist = TitleCleaner.extractPrimaryArtist(start.artist)
        val top3Names = ranked.take(3).joinToString(", ") { it.cleanTitle.ifBlank { it.title } }
        return AssistantResponse(
            spokenText = "Poniendo las mejores canciones de $primaryArtist según valoración pública, empezando por $top3Names.",
            highlights = ranked.take(6).map { tr ->
                AssistantHighlightItem(
                    title = tr.cleanTitle.ifBlank { tr.title },
                    subtitle = tr.artist,
                    badge = tr.publicStatsLabel.ifBlank { "Top" },
                    isLocal = tr.isDownloaded
                )
            },
            openFullPlayer = true
        )
    }

    private suspend fun execPlayTopPlaylist(
        query: String,
        shuffle: Boolean?,
        playlists: List<PlaylistWithTracks>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val matched = findBestPlaylistFuzzy(query, playlists)
            ?: return AssistantResponse(
                spokenText = "No encontré una playlist parecida a \"$query\".",
                success = false
            )
        if (matched.tracks.isEmpty()) {
            return AssistantResponse("La playlist ${matched.playlist.name} está vacía.", success = false)
        }

        val downloadedByKey = downloadedTracks.associateBy { normalizeTrackKey(it) }
        val resolvedTracks = matched.tracks.map { entity ->
            val domain = entity.toDomain()
            if (domain.isDownloaded) domain else downloadedByKey[normalizeTrackKey(domain)] ?: domain
        }

        // Rank EVERY track in this playlist by public popularity (Deezer rank + ListenBrainz)!
        val rankedTracks = recommendationEngine.rankTracksByPublicScore(resolvedTracks)
        val effectiveShuffle = shuffle ?: false
        val start = if (effectiveShuffle) rankedTracks.take(10).random() else rankedTracks.first()

        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(effectiveShuffle)
            dispatchPlayTrack(start, rankedTracks)
        }

        val top3 = rankedTracks.take(3).joinToString(", ") { it.cleanTitle.ifBlank { it.title } }
        return AssistantResponse(
            spokenText = "Ordené tu playlist ${matched.playlist.name} por las más valoradas por el público, empezando con $top3.",
            highlights = rankedTracks.take(6).map { tr ->
                AssistantHighlightItem(
                    title = tr.cleanTitle.ifBlank { tr.title },
                    subtitle = tr.artist,
                    badge = tr.publicStatsLabel.ifBlank { if (tr.isDownloaded) "Local" else "Top" },
                    isLocal = tr.isDownloaded
                )
            },
            openFullPlayer = true
        )
    }

    private suspend fun execPlayLibrary(
        shuffle: Boolean,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val tracks = downloadedTracks.ifEmpty {
            runCatching { recommendationEngine.recommendForLibrary(emptyList(), limit = 20) }
                .getOrDefault(emptyList())
        }
        if (tracks.isEmpty()) {
            return AssistantResponse("Tu biblioteca está vacía.", success = false)
        }
        val start = if (shuffle) tracks.random() else tracks.first()
        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(shuffle)
            dispatchPlayTrack(start, tracks)
        }
        val mode = if (shuffle) "en modo aleatorio" else "en orden"
        return AssistantResponse(
            spokenText = "Reproduciendo tu biblioteca $mode, ${tracks.size} canciones.",
            openFullPlayer = true
        )
    }

    private suspend fun execPlayCustomQueue(
        trackRefs: List<String>,
        shuffle: Boolean,
        label: String,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        if (trackRefs.isEmpty()) {
            return execPlayLibrary(shuffle = true, downloadedTracks = downloadedTracks)
        }

        val byId = allTracks.associateBy { it.id }
        val downloadedByKey = downloadedTracks.associateBy { normalizeTrackKey(it) }
        val resolved = mutableListOf<TrackItem>()
        val highlights = mutableListOf<AssistantHighlightItem>()

        for (ref in trackRefs.take(25)) {
            val idCandidate = ref.substringBefore("|").trim()
            val textCandidate = ref.substringAfter("|", ref).trim()
            val directById = byId[ref]?.toDomain() ?: byId[idCandidate]?.toDomain()
            val chosen = if (directById != null) {
                directById
            } else {
                val localFuzzy = findBestTrackFuzzy(textCandidate, emptyList(), allTracks)
                if (localFuzzy != null) {
                    localFuzzy
                } else {
                    val yt = runCatching {
                        extractorRepo.searchMusic(textCandidate, originalsOnly = true).firstOrNull()
                    }.getOrNull()
                    yt?.let { downloadedByKey[normalizeTrackKey(it)] ?: it }
                }
            }
            if (chosen != null && resolved.none { it.id == chosen.id }) {
                resolved.add(chosen)
                highlights.add(
                    AssistantHighlightItem(
                        title = chosen.cleanTitle.ifBlank { chosen.title },
                        subtitle = chosen.artist,
                        badge = if (chosen.isDownloaded) "Local" else "Online",
                        isLocal = chosen.isDownloaded
                    )
                )
            }
        }

        if (resolved.isEmpty()) {
            return AssistantResponse("No encontré canciones válidas para armar \"$label\".", success = false)
        }

        val start = resolved.first()
        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(shuffle)
            dispatchPlayTrack(start, resolved)
        }

        val localCount = resolved.count { it.isDownloaded }
        return AssistantResponse(
            spokenText = "Poniendo $label con ${resolved.size} canciones ($localCount locales).",
            highlights = highlights.take(8),
            openFullPlayer = true
        )
    }

    private suspend fun execPlaybackControl(
        action: String,
        seconds: Long?,
        enabled: Boolean?,
        repeatMode: String?
    ): AssistantResponse {
        val activeDlna = castDeviceManager.uiState.value.activeDlnaDevice
        return withContext(Dispatchers.Main) {
            when (action) {
                "play", "resume" -> {
                    if (activeDlna != null) {
                        if (!castDeviceManager.uiState.value.isDlnaPlaying) castDeviceManager.toggleDlnaPlayPause()
                    } else {
                        playerController.resume()
                    }
                    AssistantResponse("Reanudando la música.")
                }
                "pause" -> {
                    if (activeDlna != null) {
                        if (castDeviceManager.uiState.value.isDlnaPlaying) castDeviceManager.toggleDlnaPlayPause()
                    } else {
                        playerController.pause()
                    }
                    AssistantResponse("Música en pausa.")
                }
                "next" -> {
                    if (activeDlna != null) {
                        val state = playerController.uiState.value
                        val queue = state.queue
                        if (queue.isNotEmpty()) {
                            val idx = queue.indexOfFirst { it.id == state.currentTrack?.id }.coerceAtLeast(0)
                            val next = queue[(idx + 1) % queue.size]
                            dispatchPlayTrack(next, queue)
                        }
                    } else {
                        playerController.playNext()
                    }
                    AssistantResponse("Siguiente canción.")
                }
                "previous" -> {
                    if (activeDlna != null) {
                        val state = playerController.uiState.value
                        val queue = state.queue
                        if (queue.isNotEmpty()) {
                            val idx = queue.indexOfFirst { it.id == state.currentTrack?.id }.coerceAtLeast(0)
                            val prev = queue[if (idx - 1 >= 0) idx - 1 else queue.lastIndex]
                            dispatchPlayTrack(prev, queue)
                        }
                    } else {
                        playerController.playPrevious()
                    }
                    AssistantResponse("Canción anterior.")
                }
                "set_shuffle" -> {
                    val on = enabled ?: true
                    playerController.setShuffleEnabled(on)
                    AssistantResponse(if (on) "Modo aleatorio activado." else "Modo secuencial activado.")
                }
                "set_repeat" -> {
                    val mode = when (repeatMode?.lowercase()) {
                        "one", "una" -> RepeatMode.ONE
                        "all", "todo" -> RepeatMode.ALL
                        else -> RepeatMode.OFF
                    }
                    playerController.setRepeatMode(mode)
                    val label = when (mode) {
                        RepeatMode.ONE -> "Repetición en una canción activada."
                        RepeatMode.ALL -> "Repetición de toda la lista activada."
                        RepeatMode.OFF -> "Repetición desactivada."
                    }
                    AssistantResponse(label)
                }
                "seek_to" -> {
                    val targetMs = ((seconds ?: 0L).coerceAtLeast(0L)) * 1000L
                    if (activeDlna != null) castDeviceManager.seekDlnaTo(targetMs)
                    else playerController.seekTo(targetMs)
                    AssistantResponse("Saltando a ${formatTimeSec(seconds ?: 0L)}.")
                }
                "seek_relative" -> {
                    val deltaSec = seconds ?: 15L
                    val currentPos = if (activeDlna != null) {
                        castDeviceManager.uiState.value.dlnaPositionMs
                    } else {
                        playerController.uiState.value.positionMs
                    }
                    val nextMs = (currentPos + deltaSec * 1000L).coerceAtLeast(0L)
                    if (activeDlna != null) castDeviceManager.seekDlnaTo(nextMs)
                    else playerController.seekTo(nextMs)
                    val verb = if (deltaSec >= 0) "Adelantando ${deltaSec} segundos." else "Retrocediendo ${-deltaSec} segundos."
                    AssistantResponse(verb)
                }
                else -> AssistantResponse("No entendí la acción de reproducción.", success = false)
            }
        }
    }

    private suspend fun execCreatePlaylist(
        name: String,
        songQueries: List<String>,
        playAfter: Boolean,
        shuffle: Boolean?,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val cleanName = name.trim().replaceFirstChar { it.uppercase() }
        if (cleanName.isBlank()) {
            return AssistantResponse("Dime el nombre que quieres para la playlist.", success = false)
        }

        val resolvedTracks = mutableListOf<TrackItem>()
        val highlights = mutableListOf<AssistantHighlightItem>()
        var localHits = 0
        var onlineHits = 0

        if (songQueries.isNotEmpty()) {
            val compJson = PegoRustCore.nativeCompareRequestedSongsJson(
                requestedQueriesJson = JSONArray(songQueries).toString(),
                tracksJson = serializeTracksForRust(allTracks)
            )
            val compObj = runCatching { JSONObject(compJson) }.getOrNull()
            val items = compObj?.optJSONArray("items")
            val byId = allTracks.associateBy { it.id }

            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val q = item.optString("query", "")
                    val matchedId = item.optString("matchedTrackId", "").ifBlank { null }
                    if (matchedId != null && byId[matchedId] != null) {
                        val tr = byId[matchedId]!!.toDomain()
                        resolvedTracks.add(tr)
                        if (tr.isDownloaded) localHits++ else onlineHits++
                        highlights.add(
                            AssistantHighlightItem(
                                title = tr.cleanTitle.ifBlank { tr.title },
                                subtitle = tr.artist,
                                badge = if (tr.isDownloaded) "Ya en local" else "Guardada",
                                isLocal = tr.isDownloaded
                            )
                        )
                    } else if (q.isNotBlank()) {
                        val yt = runCatching {
                            extractorRepo.searchMusic(q, originalsOnly = true).firstOrNull()
                        }.getOrNull()
                        if (yt != null) {
                            val dlReuse = downloadedTracks.firstOrNull { normalizeTrackKey(it) == normalizeTrackKey(yt) }
                            val finalTrack = dlReuse ?: yt
                            resolvedTracks.add(finalTrack)
                            if (finalTrack.isDownloaded) localHits++ else onlineHits++
                            highlights.add(
                                AssistantHighlightItem(
                                    title = finalTrack.cleanTitle.ifBlank { finalTrack.title },
                                    subtitle = finalTrack.artist,
                                    badge = if (finalTrack.isDownloaded) "Ya en local" else "YouTube",
                                    isLocal = finalTrack.isDownloaded
                                )
                            )
                        }
                    }
                }
            }
        }

        val distinctTracks = resolvedTracks.distinctBy { it.id }
        val playlistId = dao.insertPlaylist(
            PlaylistEntity(
                name = cleanName,
                coverUrl = distinctTracks.firstOrNull { it.bestCoverUrl.isNotBlank() }?.bestCoverUrl.orEmpty(),
                sourceUrl = null
            )
        )
        distinctTracks.forEachIndexed { idx, track ->
            if (dao.getTrackById(track.id) == null) {
                dao.insertTrackIgnore(TrackEntity.fromDomain(track))
            }
            dao.insertPlaylistRefs(
                listOf(PlaylistTrackCrossRef(playlistId = playlistId, trackId = track.id, position = idx))
            )
        }

        if (playAfter && distinctTracks.isNotEmpty()) {
            val effectiveShuffle = shuffle ?: false
            val start = if (effectiveShuffle) distinctTracks.random() else distinctTracks.first()
            withContext(Dispatchers.Main) {
                if (shuffle != null) playerController.setShuffleEnabled(shuffle)
                dispatchPlayTrack(start, distinctTracks)
            }
        }

        val summary = if (distinctTracks.isEmpty()) {
            "Playlist \"$cleanName\" creada."
        } else {
            "Playlist \"$cleanName\" creada con ${distinctTracks.size} canciones ($localHits ya descargadas en local y $onlineHits agregadas de YouTube)."
        }

        return AssistantResponse(
            spokenText = summary,
            highlights = highlights,
            openFullPlayer = playAfter && distinctTracks.isNotEmpty()
        )
    }

    private suspend fun execAddCurrentToPlaylist(
        playlistQuery: String,
        playlists: List<PlaylistWithTracks>
    ): AssistantResponse {
        val current = playerController.uiState.value.currentTrack
            ?: return AssistantResponse("No hay ninguna canción reproduciéndose ahora.", success = false)
        val matched = findBestPlaylistFuzzy(playlistQuery, playlists)
            ?: return AssistantResponse("No encontré la playlist \"$playlistQuery\".", success = false)

        if (dao.getTrackById(current.id) == null) {
            dao.insertTrackIgnore(TrackEntity.fromDomain(current))
        }
        val key = normalizeTrackKey(current)
        val exists = matched.tracks.any { it.id == current.id || normalizeTrackKey(it.toDomain()) == key }
        if (exists) {
            return AssistantResponse("${current.cleanTitle} ya estaba en la playlist ${matched.playlist.name}.")
        }
        dao.insertPlaylistRefs(
            listOf(PlaylistTrackCrossRef(playlistId = matched.playlist.id, trackId = current.id, position = matched.tracks.size))
        )
        if (current.bestCoverUrl.isNotBlank()) {
            dao.updatePlaylistCoverIfEmpty(matched.playlist.id, current.bestCoverUrl)
        }
        return AssistantResponse("Agregué ${current.cleanTitle} a tu playlist ${matched.playlist.name}.")
    }

    private suspend fun execRenamePlaylist(
        oldQuery: String,
        newName: String,
        playlists: List<PlaylistWithTracks>
    ): AssistantResponse {
        val matched = findBestPlaylistFuzzy(oldQuery, playlists)
            ?: return AssistantResponse("No encontré la playlist \"$oldQuery\".", success = false)
        val cleanNew = newName.trim().replaceFirstChar { it.uppercase() }
        if (cleanNew.isBlank()) {
            return AssistantResponse("Dime el nuevo nombre para la playlist.", success = false)
        }
        dao.renamePlaylist(matched.playlist.id, cleanNew)
        return AssistantResponse("Playlist \"${matched.playlist.name}\" renombrada a \"$cleanNew\".")
    }

    private suspend fun execDeletePlaylist(
        playlistQuery: String,
        playlists: List<PlaylistWithTracks>
    ): AssistantResponse {
        val matched = findBestPlaylistFuzzy(playlistQuery, playlists)
            ?: return AssistantResponse("No encontré la playlist \"$playlistQuery\".", success = false)
        dao.clearPlaylistRefs(matched.playlist.id)
        dao.deletePlaylist(matched.playlist.id)
        return AssistantResponse("Eliminé la playlist \"${matched.playlist.name}\".")
    }

    private suspend fun execDownloadTracks(
        downloadCurrent: Boolean,
        queries: List<String>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        val targets = mutableListOf<TrackItem>()
        val skippedLocal = mutableListOf<String>()

        if (downloadCurrent) {
            val current = playerController.uiState.value.currentTrack
                ?: return AssistantResponse("No hay ninguna canción sonando para descargar.", success = false)
            if (current.isDownloaded || downloadedTracks.any { normalizeTrackKey(it) == normalizeTrackKey(current) }) {
                return AssistantResponse("${current.cleanTitle} ya está descargada en tu teléfono.")
            }
            targets.add(current)
        }

        for (q in queries) {
            val existing = downloadedTracks.firstOrNull {
                PegoRustCore.nativeTokenOverlapScore(q, "${it.artist} ${it.cleanTitle}") >= 0.75 ||
                    PegoRustCore.nativeTokenOverlapScore(q, it.cleanTitle) >= 0.80
            }
            if (existing != null) {
                skippedLocal.add(existing.cleanTitle)
                continue
            }
            val yt = runCatching {
                extractorRepo.searchMusic(q, originalsOnly = true).firstOrNull()
            }.getOrNull()
            if (yt != null) {
                targets.add(yt)
            }
        }

        if (targets.isEmpty()) {
            return if (skippedLocal.isNotEmpty()) {
                AssistantResponse("Ya tenías descargadas: ${skippedLocal.joinToString(", ")}.")
            } else {
                AssistantResponse("No encontré canciones nuevas para descargar.", success = false)
            }
        }

        for (track in targets) {
            val ready = if (track.sourceUrl.isBlank()) {
                runCatching {
                    extractorRepo.searchMusic("${track.artist} ${track.cleanTitle}", originalsOnly = true).firstOrNull()
                }.getOrNull() ?: track
            } else track
            if (ready.sourceUrl.isNotBlank()) {
                downloadOrchestrator.enqueueSingleTrack(ready)
            }
        }

        val names = targets.joinToString(", ") { it.cleanTitle.ifBlank { it.title } }
        return AssistantResponse(
            spokenText = "Descargando $names.",
            detailLines = if (skippedLocal.isNotEmpty()) {
                listOf("Ya descargadas (omitidas): ${skippedLocal.joinToString(", ")}")
            } else emptyList(),
            highlights = targets.map {
                AssistantHighlightItem(
                    title = it.cleanTitle.ifBlank { it.title },
                    subtitle = it.artist,
                    badge = "Descargando",
                    isLocal = false
                )
            }
        )
    }

    private suspend fun execCompareLibrary(
        queries: List<String>,
        artistFilter: String?,
        allTracks: List<TrackEntity>,
        downloadedTracks: List<TrackItem>
    ): AssistantResponse {
        if (!artistFilter.isNullOrBlank()) {
            val matches = downloadedTracks.filter {
                TitleCleaner.isExplicitArtistMatch(artistFilter, it.artist, it.title) ||
                    PegoRustCore.nativeTokenOverlapScore(artistFilter, it.artist) >= 0.65
            }
            if (matches.isEmpty()) {
                return AssistantResponse(
                    spokenText = "No tienes canciones descargadas de $artistFilter en tu biblioteca local.",
                    highlights = emptyList()
                )
            }
            val topPreview = matches.take(5).joinToString(", ") { it.cleanTitle.ifBlank { it.title } }
            return AssistantResponse(
                spokenText = "Tienes ${matches.size} canciones descargadas de $artistFilter, incluyendo $topPreview.",
                highlights = matches.take(8).map {
                    AssistantHighlightItem(
                        title = it.cleanTitle.ifBlank { it.title },
                        subtitle = it.artist,
                        badge = "Local",
                        isLocal = true
                    )
                }
            )
        }

        if (queries.isEmpty()) {
            return AssistantResponse(
                spokenText = "Tienes ${downloadedTracks.size} canciones descargadas en total.",
                detailLines = listOf("Puedes preguntarme por canciones específicas o por un artista.")
            )
        }

        val reportJson = PegoRustCore.nativeCompareRequestedSongsJson(
            requestedQueriesJson = JSONArray(queries).toString(),
            tracksJson = serializeTracksForRust(allTracks)
        )
        val obj = runCatching { JSONObject(reportJson) }.getOrDefault(JSONObject())
        val total = obj.optInt("totalRequested", queries.size)
        val foundDl = obj.optInt("foundDownloadedCount", 0)
        val missing = obj.optInt("missingCount", total - foundDl)
        val itemsArr = obj.optJSONArray("items") ?: JSONArray()

        val highlights = mutableListOf<AssistantHighlightItem>()
        val missingNames = mutableListOf<String>()
        for (i in 0 until itemsArr.length()) {
            val item = itemsArr.optJSONObject(i) ?: continue
            val q = item.optString("query", "")
            val isDl = item.optBoolean("downloaded", false)
            if (isDl) {
                highlights.add(
                    AssistantHighlightItem(
                        title = item.optString("matchedTitle", q),
                        subtitle = item.optString("matchedArtist", ""),
                        badge = "Descargada",
                        isLocal = true
                    )
                )
            } else {
                missingNames.add(q)
                highlights.add(
                    AssistantHighlightItem(
                        title = q,
                        subtitle = "No está descargada en local",
                        badge = "Falta",
                        isLocal = false
                    )
                )
            }
        }

        val spoken = when {
            missing == 0 -> "Tienes las $total canciones descargadas en tu teléfono."
            foundDl == 0 -> "No tienes ninguna de esas $total canciones descargadas todavía."
            else -> "Tienes $foundDl de $total descargadas. Te faltan: ${missingNames.joinToString(", ")}."
        }
        return AssistantResponse(
            spokenText = spoken,
            highlights = highlights
        )
    }

    private suspend fun execCastControl(
        action: String,
        deviceQuery: String,
        activityContext: Context?
    ): AssistantResponse {
        if (action == "disconnect") {
            withContext(Dispatchers.Main) {
                castDeviceManager.disconnectDlna()
            }
            return AssistantResponse("Audio devuelto a este teléfono.")
        }

        val lower = deviceQuery.lowercase()
        if (action == "open_bluetooth" || lower.contains("alexa") || lower.contains("echo") || lower.contains("bluetooth") || lower.contains("parlante")) {
            if (activityContext != null) {
                withContext(Dispatchers.Main) {
                    castDeviceManager.openSystemAudioOutputSwitcher(activityContext)
                }
                return AssistantResponse("Abriendo el selector de salida Bluetooth y Alexa.")
            }
        }

        // Scan Wi-Fi DLNA devices via Rust SSDP
        val discoveredJson = PegoRustCore.nativeDiscoverDlnaDevicesJson(2200L)
        val arr = runCatching { JSONArray(discoveredJson) }.getOrDefault(JSONArray())
        val devices = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val ctrl = o.optString("avTransportUrl", "")
            if (ctrl.isBlank()) return@mapNotNull null
            com.pego.music.player.DlnaDevice(
                id = o.optString("id", ctrl),
                name = o.optString("name", "Dispositivo Wi-Fi"),
                manufacturer = o.optString("manufacturer", ""),
                model = o.optString("model", ""),
                location = o.optString("location", ""),
                avTransportUrl = ctrl,
                renderingControlUrl = o.optString("renderingControlUrl", "")
            )
        }

        if (devices.isEmpty()) {
            if (activityContext != null) {
                withContext(Dispatchers.Main) {
                    castDeviceManager.openSystemAudioOutputSwitcher(activityContext)
                }
            }
            return AssistantResponse(
                spokenText = "No encontré televisores DLNA en tu Wi-Fi. Abrí el selector de audio Bluetooth.",
                success = false
            )
        }

        val chosen = if (deviceQuery.isBlank()) {
            devices.first()
        } else {
            devices.maxByOrNull { dev ->
                PegoRustCore.nativeTokenOverlapScore(deviceQuery, "${dev.name} ${dev.manufacturer} ${dev.model}")
            } ?: devices.first()
        }

        val current = playerController.uiState.value.currentTrack
        return if (current != null) {
            val ok = castDeviceManager.castTrackToDevice(chosen, current)
            if (ok) {
                withContext(Dispatchers.Main) {
                    playerController.selectTrackForRemoteCast(current, playerController.uiState.value.queue)
                }
                AssistantResponse("Transmitiendo ${current.cleanTitle} a ${chosen.name}.")
            } else {
                AssistantResponse("No pude conectar con ${chosen.name}.", success = false)
            }
        } else {
            castDeviceManager.selectDlnaDevice(chosen)
            AssistantResponse("Conectado a ${chosen.name}. Dime qué canción quieres poner.")
        }
    }

    private fun execNowPlaying(): AssistantResponse {
        val state = playerController.uiState.value
        val current = state.currentTrack
            ?: return AssistantResponse("No está sonando ninguna canción en este momento.")
        val queue = state.queue
        val idx = queue.indexOfFirst { it.id == current.id }
        val nextUp = if (idx >= 0 && idx + 1 < queue.size) {
            queue.subList(idx + 1, (idx + 3).coerceAtMost(queue.size))
        } else emptyList()

        val nextText = if (nextUp.isNotEmpty()) {
            " Después sigue ${nextUp.first().cleanTitle}."
        } else ""

        return AssistantResponse(
            spokenText = "Está sonando ${current.cleanTitle} de ${current.artist}.$nextText",
            detailLines = nextUp.mapIndexed { i, tr -> "Sigue #${i + 1}: ${tr.cleanTitle} — ${tr.artist}" },
            highlights = listOf(
                AssistantHighlightItem(
                    title = current.cleanTitle.ifBlank { current.title },
                    subtitle = "${current.artist} · ${formatTimeSec(state.positionMs / 1000L)} / ${formatTimeSec(state.durationMs / 1000L)}",
                    badge = if (state.shuffleEnabled) "Aleatorio" else "Secuencial",
                    isLocal = current.isDownloaded
                )
            )
        )
    }

    private fun execShowLyrics(): AssistantResponse {
        val current = playerController.uiState.value.currentTrack
            ?: return AssistantResponse("Pon una canción primero para ver su letra.", success = false)
        return AssistantResponse(
            spokenText = "Abriendo la letra de ${current.cleanTitle}.",
            openFullPlayer = true,
            openLyrics = true
        )
    }

    // ==================== HELPERS (RUST MATCHING & RAG) ====================

    private fun dispatchPlayTrack(track: TrackItem, queue: List<TrackItem>) {
        val activeDlna = castDeviceManager.uiState.value.activeDlnaDevice
        if (activeDlna != null) {
            playerController.selectTrackForRemoteCast(track, queue)
            bgScope.launch {
                castDeviceManager.castTrackToDevice(activeDlna, track)
            }
        } else {
            playerController.playTrack(track, queue)
        }
    }

    private fun findBestPlaylistFuzzy(
        query: String,
        playlists: List<PlaylistWithTracks>
    ): PlaylistWithTracks? {
        if (query.isBlank() || playlists.isEmpty()) return null
        val json = runRustLibraryMatch(query, playlists, emptyList(), topK = 3)
        val top = runCatching {
            JSONObject(json).optJSONArray("topPlaylists")?.optJSONObject(0)
        }.getOrNull() ?: return null

        val score = top.optDouble("score", 0.0)
        if (score < 0.45) return null
        val id = top.optLong("id", -1L)
        return playlists.firstOrNull { it.playlist.id == id }
    }

    private fun findBestTrackFuzzy(
        query: String,
        playlists: List<PlaylistWithTracks>,
        allTracks: List<TrackEntity>
    ): TrackItem? {
        if (query.isBlank() || allTracks.isEmpty()) return null
        val json = runRustLibraryMatch(query, playlists, allTracks, topK = 5)
        val top = runCatching {
            JSONObject(json).optJSONArray("topTracks")?.optJSONObject(0)
        }.getOrNull() ?: return null

        val score = top.optDouble("score", 0.0)
        if (score < 0.70) return null
        val id = top.optString("id", "")
        return allTracks.firstOrNull { it.id == id }?.toDomain()
    }

    private fun runRustLibraryMatch(
        query: String,
        playlists: List<PlaylistWithTracks>,
        tracks: List<TrackEntity>,
        topK: Int
    ): String {
        val plArr = JSONArray().apply {
            playlists.forEach { pl ->
                put(JSONObject().apply {
                    put("id", pl.playlist.id)
                    put("name", pl.playlist.name)
                    put("trackCount", pl.tracks.size)
                })
            }
        }
        return PegoRustCore.nativeMatchLocalLibraryJson(
            query = query,
            playlistsJson = plArr.toString(),
            tracksJson = serializeTracksForRust(tracks),
            topK = topK
        )
    }

    private fun serializeTracksForRust(tracks: List<TrackEntity>): String {
        val arr = JSONArray()
        tracks.forEach { tr ->
            arr.put(JSONObject().apply {
                put("id", tr.id)
                put("title", tr.title)
                put("cleanTitle", tr.cleanTitle)
                put("artist", tr.artist)
                put("album", tr.album)
                put("downloaded", tr.downloadStatus == DownloadStatus.COMPLETED.name)
            })
        }
        return arr.toString()
    }

    private fun buildCompactRagSnapshotJson(
        ragMatchJson: String,
        playlists: List<PlaylistWithTracks>,
        downloadedTracks: List<TrackItem>
    ): String {
        val state = playerController.uiState.value
        val cast = castDeviceManager.uiState.value
        val ragObj = runCatching { JSONObject(ragMatchJson) }.getOrDefault(JSONObject())

        // Group downloaded library by primary artist: ultra-compact representation fitting up to 600 tracks!
        val groupedByArtist = downloadedTracks
            .take(600)
            .groupBy { TitleCleaner.extractPrimaryArtist(it.artist).ifBlank { "Otros" } }
            .entries
            .sortedByDescending { it.value.size }

        return JSONObject().apply {
            put("libraryStats", JSONObject().apply {
                put("totalDownloadedTracks", downloadedTracks.size)
                put("totalPlaylists", playlists.size)
                put("totalUniqueArtists", groupedByArtist.size)
            })
            put("playlists", JSONArray().apply {
                playlists.forEach { pl ->
                    put(JSONObject().apply {
                        put("id", pl.playlist.id)
                        put("name", pl.playlist.name)
                        put("trackCount", pl.tracks.size)
                        put("tracks", JSONArray(pl.tracks.take(80).map { t ->
                            "${t.artist} - ${t.cleanTitle.ifBlank { t.title }}"
                        }))
                    })
                }
            })
            put("rustPhoneticMatches", ragObj)
            put("localLibraryByArtist", JSONObject().apply {
                groupedByArtist.forEach { (artist, tracks) ->
                    put(artist, JSONArray(tracks.map { t ->
                        "${t.id}:${t.cleanTitle.ifBlank { t.title }}"
                    }))
                }
            })
            put("nowPlaying", state.currentTrack?.let { tr ->
                val lyricsExcerpt = (tr.plainLyrics ?: tr.syncedLyrics)?.take(400).orEmpty()
                JSONObject().apply {
                    put("id", tr.id)
                    put("title", tr.cleanTitle.ifBlank { tr.title })
                    put("artist", tr.artist)
                    put("album", tr.album)
                    put("year", tr.year)
                    put("elapsedSec", state.positionMs / 1000L)
                    put("durationSec", state.durationMs / 1000L)
                    put("isPlaying", state.isPlaying)
                    put("shuffle", state.shuffleEnabled)
                    put("repeat", state.repeatMode.name)
                    put("downloaded", tr.isDownloaded)
                    if (lyricsExcerpt.isNotBlank()) {
                        put("lyricsPreview", lyricsExcerpt)
                    }
                }
            } ?: JSONObject.NULL)
            put("upcomingQueue", JSONArray().apply {
                val curIdx = state.queue.indexOfFirst { it.id == state.currentTrack?.id }
                if (curIdx >= 0) {
                    state.queue.drop(curIdx + 1).take(12).forEachIndexed { offset, t ->
                        put("#${curIdx + 1 + offset} ${t.artist} - ${t.cleanTitle.ifBlank { t.title }}")
                    }
                }
            })
            put("activeAudioOutput", cast.activeDeviceLabel)
        }.toString()
    }

    private fun normalizeTrackKey(track: TrackItem): String {
        return TitleCleaner.normalizeForMatching(
            "${TitleCleaner.cleanArtist(track.artist)} ${TitleCleaner.cleanTitle(track.cleanTitle.ifBlank { track.title })}"
        )
    }

    private fun formatTimeSec(totalSeconds: Long): String {
        val mins = (totalSeconds / 60L).coerceAtLeast(0L)
        val secs = (totalSeconds % 60L).coerceAtLeast(0L)
        return "%d:%02d".format(mins, secs)
    }
}
