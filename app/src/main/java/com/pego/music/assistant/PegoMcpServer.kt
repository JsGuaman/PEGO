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
import com.pego.music.player.DlnaDevice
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

data class McpToolExecutionResult(
    val toolName: String,
    val ok: Boolean,
    val resultJson: String,
    val highlights: List<AssistantHighlightItem> = emptyList(),
    val openFullPlayer: Boolean = false,
    val openLyrics: Boolean = false
)

/**
 * Embedded Model Context Protocol (MCP) Server inside PEGO.
 *
 * Exposes 16 composable Read + Write MCP tools (`tools/list` schema & `tools/call` executor)
 * giving any tool-capable LLM (Gemini, Ollama, Groq, OpenAI) 100% autonomous control over:
 * - Local library inspection, fuzzy/phonetic search & song comparison
 * - Public valuation ranking (Deezer rank + ListenBrainz global listens)
 * - YouTube Music search & radio generation
 * - Custom queue assembly, queue appending, jump-to-index, shuffle/repeat/seek
 * - Full playlist CRUD (create, add current, add tracks, remove track, rename, delete)
 * - Downloads, lyrics & DLNA/Bluetooth/Alexa casting
 */
class PegoMcpServer(
    private val dao: PegoDao,
    private val playerController: PlayerController,
    private val castDeviceManager: CastDeviceManager,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val extractorRepo: YouTubeExtractorRepository,
    private val recommendationEngine: RecommendationEngine,
    private val voiceCommandRouter: VoiceCommandRouter
) {
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * MCP `tools/list` exported in OpenAI-compatible function calling schema.
     */
    fun listToolsOpenAiSchema(): JSONArray = JSONArray().apply {
        // --- READ / INSPECT MCP TOOLS ---
        // NOTE: Every tool MUST declare at least one property inside `properties` because
        // Google Gemini's OpenAI-compatible API strictly rejects empty `properties: {}` with HTTP 400!
        put(tool(
            name = "mcp_get_library_overview",
            desc = "Devuelve resumen de la biblioteca local: total descargadas, lista de playlists (id, nombre, cantidad) y artistas principales descargados.",
            props = mapOf(
                "include_top_artists" to prop("boolean", "true para incluir lista de artistas con más canciones descargadas")
            )
        ))
        put(tool(
            name = "mcp_search_local_library",
            desc = "Busca en la biblioteca local del teléfono usando motor fonético/fuzzy Rust (tolera errores de dictado). Devuelve IDs reales de canciones y playlists.",
            props = mapOf(
                "query" to prop("string", "Texto de búsqueda (título, artista o playlist)"),
                "artist_filter" to prop("string", "Filtrar exactamente por un artista local"),
                "downloaded_only" to prop("boolean", "true para solo canciones descargadas offline"),
                "limit" to prop("integer", "Máximo de resultados (1..30)")
            )
        ))
        put(tool(
            name = "mcp_get_playlist_tracks",
            desc = "Lista todas las canciones reales dentro de una playlist local (con id, título, artista y si están descargadas).",
            props = mapOf(
                "playlist_query" to prop("string", "Nombre aproximado de la playlist")
            ),
            required = listOf("playlist_query")
        ))
        put(tool(
            name = "mcp_get_artist_top_rated",
            desc = "Obtiene las canciones MÁS VALORADAS por el público de un artista usando el algoritmo Deezer rank + ListenBrainz (escuchas globales), indicando puntaje 0-100 y si ya están descargadas en local.",
            props = mapOf(
                "artist" to prop("string", "Nombre del artista"),
                "limit" to prop("integer", "Cantidad de canciones (default 15, máx 30)")
            ),
            required = listOf("artist")
        ))
        put(tool(
            name = "mcp_rank_playlist_public_score",
            desc = "Evalúa y ordena todas las canciones de una playlist local según valoración pública (Deezer rank + ListenBrainz).",
            props = mapOf(
                "playlist_query" to prop("string", "Nombre de la playlist local")
            ),
            required = listOf("playlist_query")
        ))
        put(tool(
            name = "mcp_compare_local_library",
            desc = "Compara una lista de canciones pedidas contra las descargas locales para saber exactamente cuáles ya tienes y cuáles faltan.",
            props = mapOf(
                "song_queries" to propArray("string", "Lista de canciones o 'Artista - Título' a comparar")
            ),
            required = listOf("song_queries")
        ))
        put(tool(
            name = "mcp_search_youtube_music",
            desc = "Busca canciones nuevas en YouTube Music (para canciones que no están en local) y devuelve resultados con ID, título y artista.",
            props = mapOf(
                "query" to prop("string", "Búsqueda en YouTube Music"),
                "limit" to prop("integer", "Cantidad máxima (1..10)")
            ),
            required = listOf("query")
        ))
        put(tool(
            name = "mcp_get_playback_state",
            desc = "Devuelve estado completo del reproductor: canción actual, posición/duración, cola activa (con índices), modo aleatorio/repetición y dispositivo Cast/Bluetooth.",
            props = mapOf(
                "include_queue" to prop("boolean", "true para incluir la lista de canciones en la cola activa")
            )
        ))
        put(tool(
            name = "mcp_get_current_lyrics",
            desc = "Devuelve la letra guardada de la canción actual (útil para responder de qué trata la canción o buscar una frase).",
            props = mapOf(
                "max_chars" to prop("integer", "Máximo de caracteres de letra a devolver (default 1500)")
            )
        ))

        // --- WRITE / CONTROL MCP TOOLS ---
        put(tool(
            name = "mcp_play_playlist",
            desc = "Reproduce una playlist local en modo aleatorio o secuencial, con opción de ordenarla primero por las más valoradas por el público.",
            props = mapOf(
                "playlist_query" to prop("string", "Nombre de la playlist"),
                "shuffle" to prop("boolean", "true para aleatorio, false para secuencial"),
                "sort_by_public_score" to prop("boolean", "true para ordenar por las mejores según valoración pública")
            ),
            required = listOf("playlist_query")
        ))
        put(tool(
            name = "mcp_play_song",
            desc = "Reproduce una canción (prioriza copia descargada local) y opcionalmente genera una radio similar de 20 canciones.",
            props = mapOf(
                "query" to prop("string", "Título o ID de la canción"),
                "artist_hint" to prop("string", "Artista opcional"),
                "generate_radio" to prop("boolean", "true para añadir 20 canciones similares a la cola"),
                "shuffle" to prop("boolean", "Activar aleatorio en la cola")
            ),
            required = listOf("query")
        ))
        put(tool(
            name = "mcp_play_custom_queue",
            desc = "Arma y reproduce inmediatamente CUALQUIER cola personalizada ordenada (mezclando IDs locales y/o nombres 'Artista - Título'). Ideal para órdenes complejas, moods, exclusiones o combinar varios artistas.",
            props = mapOf(
                "tracks" to propArray("string", "Lista ordenada de IDs locales o 'Artista - Título' (hasta 35)"),
                "shuffle" to prop("boolean", "true para mezclar después de la primera canción"),
                "label" to prop("string", "Nombre descriptivo corto de la mezcla")
            ),
            required = listOf("tracks")
        ))
        put(tool(
            name = "mcp_append_to_queue",
            desc = "Agrega canciones al final de la cola de reproducción actual SIN interrumpir la canción que está sonando.",
            props = mapOf(
                "tracks" to propArray("string", "IDs locales o 'Artista - Título' a encolar")
            ),
            required = listOf("tracks")
        ))
        put(tool(
            name = "mcp_control_playback",
            desc = "Controla reproducción: play, pause, next, previous, jump_to_index, seek_to, seek_relative, set_shuffle, set_repeat.",
            props = mapOf(
                "action" to prop("string", "play|pause|next|previous|jump_to_index|seek_to|seek_relative|set_shuffle|set_repeat"),
                "seconds" to prop("integer", "Segundos para seek_to o delta para seek_relative"),
                "queue_index" to prop("integer", "Índice 0-based en la cola para jump_to_index"),
                "enabled" to prop("boolean", "Valor para set_shuffle"),
                "repeat_mode" to prop("string", "off|all|one para set_repeat")
            ),
            required = listOf("action")
        ))
        put(tool(
            name = "mcp_manage_playlist",
            desc = "Control completo de playlists: create (con lista opcional de canciones), add_current, add_tracks, remove_track, rename, delete.",
            props = mapOf(
                "action" to prop("string", "create|add_current|add_tracks|remove_track|rename|delete"),
                "playlist_query" to prop("string", "Playlist existente (para add_current, add_tracks, remove_track, rename, delete)"),
                "name" to prop("string", "Nombre nuevo (para create o rename)"),
                "tracks" to propArray("string", "IDs locales o 'Artista - Título' (para create, add_tracks o remove_track)"),
                "play_after" to prop("boolean", "Reproducir automáticamente tras crear"),
                "shuffle" to prop("boolean", "Reproducir en aleatorio si play_after=true")
            ),
            required = listOf("action")
        ))
        put(tool(
            name = "mcp_download_tracks",
            desc = "Inicia descarga offline (MP4/M4A con portada y letra) de la canción actual y/o una lista de canciones. Omite automáticamente las ya descargadas.",
            props = mapOf(
                "download_current" to prop("boolean", "true para descargar la canción actual"),
                "queries" to propArray("string", "Canciones 'Artista - Título' o IDs a descargar")
            )
        ))
        put(tool(
            name = "mcp_cast_and_ui",
            desc = "Transmite audio a TV/DLNA, abre selector Bluetooth/Alexa, vuelve al teléfono, o abre la letra sincronizada.",
            props = mapOf(
                "action" to prop("string", "list_devices|connect_dlna|open_bluetooth|disconnect_cast|open_lyrics"),
                "device_query" to prop("string", "Nombre del dispositivo destino para connect_dlna")
            ),
            required = listOf("action")
        ))
    }

    /**
     * MCP `tools/call` dispatcher. Executes any tool against live PEGO services and returns
     * structured JSON that feeds right back into the LLM's next reasoning step!
     */
    suspend fun callTool(
        name: String,
        args: JSONObject,
        activityContextForCast: Context? = null
    ): McpToolExecutionResult = withContext(Dispatchers.IO) {
        try {
            when (name) {
                "mcp_get_library_overview" -> toolLibraryOverview()
                "mcp_search_local_library" -> toolSearchLocalLibrary(args)
                "mcp_get_playlist_tracks" -> toolGetPlaylistTracks(args)
                "mcp_get_artist_top_rated" -> toolGetArtistTopRated(args)
                "mcp_rank_playlist_public_score" -> toolRankPlaylistPublicScore(args)
                "mcp_compare_local_library" -> toolCompareLocalLibrary(args)
                "mcp_search_youtube_music" -> toolSearchYouTube(args)
                "mcp_get_playback_state" -> toolGetPlaybackState()
                "mcp_get_current_lyrics" -> toolGetCurrentLyrics(args)

                "mcp_play_playlist" -> toolPlayPlaylist(args)
                "mcp_play_song" -> toolPlaySong(args)
                "mcp_play_custom_queue" -> toolPlayCustomQueue(args)
                "mcp_append_to_queue" -> toolAppendToQueue(args)
                "mcp_control_playback" -> toolControlPlayback(args)
                "mcp_manage_playlist" -> toolManagePlaylist(args)
                "mcp_download_tracks" -> toolDownloadTracks(args)
                "mcp_cast_and_ui" -> toolCastAndUi(args, activityContextForCast)

                else -> McpToolExecutionResult(
                    toolName = name,
                    ok = false,
                    resultJson = JSONObject().put("error", "Herramienta MCP desconocida: $name").toString()
                )
            }
        } catch (e: Exception) {
            McpToolExecutionResult(
                toolName = name,
                ok = false,
                resultJson = JSONObject().put("error", e.message ?: "Error ejecutando $name").toString()
            )
        }
    }

    // ==================== READ MCP TOOLS ====================

    private suspend fun toolLibraryOverview(): McpToolExecutionResult {
        val playlists = dao.getPlaylistsWithTracksOnce()
        val allTracks = dao.getAllTracksOnce()
        val downloaded = allTracks.filter { it.downloadStatus == DownloadStatus.COMPLETED.name }

        val artistCounts = downloaded
            .groupingBy { TitleCleaner.extractPrimaryArtist(it.artist) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(20)

        val json = JSONObject().apply {
            put("totalDownloadedTracks", downloaded.size)
            put("totalPlaylists", playlists.size)
            put("playlists", JSONArray().apply {
                playlists.forEach { pl ->
                    put(JSONObject().apply {
                        put("id", pl.playlist.id)
                        put("name", pl.playlist.name)
                        put("trackCount", pl.tracks.size)
                    })
                }
            })
            put("topLocalArtists", JSONArray().apply {
                artistCounts.forEach { (artist, count) ->
                    put(JSONObject().apply {
                        put("artist", artist)
                        put("downloadedCount", count)
                    })
                }
            })
        }
        return McpToolExecutionResult("mcp_get_library_overview", true, json.toString())
    }

    private suspend fun toolSearchLocalLibrary(args: JSONObject): McpToolExecutionResult {
        val query = args.optString("query", "").trim()
        val artistFilter = args.optString("artist_filter", "").trim()
        val downloadedOnly = args.optBoolean("downloaded_only", false)
        val limit = args.optInt("limit", 15).coerceIn(1, 30)

        val playlists = dao.getPlaylistsWithTracksOnce()
        val allTracks = dao.getAllTracksOnce()
            .filter { !downloadedOnly || it.downloadStatus == DownloadStatus.COMPLETED.name }

        if (artistFilter.isNotBlank()) {
            val filtered = allTracks.filter {
                TitleCleaner.isExplicitArtistMatch(artistFilter, it.artist, it.title) ||
                    PegoRustCore.nativeTokenOverlapScore(artistFilter, it.artist) >= 0.65
            }.take(limit)
            val json = JSONObject().apply {
                put("artistFilter", artistFilter)
                put("count", filtered.size)
                put("tracks", serializeBriefTracks(filtered.map { it.toDomain() }))
            }
            return McpToolExecutionResult("mcp_search_local_library", true, json.toString())
        }

        if (query.isBlank()) {
            val json = JSONObject().apply {
                put("count", allTracks.size)
                put("tracks", serializeBriefTracks(allTracks.take(limit).map { it.toDomain() }))
            }
            return McpToolExecutionResult("mcp_search_local_library", true, json.toString())
        }

        val matchJson = runRustMatch(query, playlists, allTracks, topK = limit)
        return McpToolExecutionResult("mcp_search_local_library", true, matchJson)
    }

    private suspend fun toolGetPlaylistTracks(args: JSONObject): McpToolExecutionResult {
        val q = args.optString("playlist_query", "").trim()
        val playlists = dao.getPlaylistsWithTracksOnce()
        val matched = findBestPlaylistFuzzy(q, playlists)
            ?: return McpToolExecutionResult(
                "mcp_get_playlist_tracks",
                false,
                JSONObject().put("error", "Playlist '$q' no encontrada")
                    .put("available", JSONArray(playlists.map { it.playlist.name }))
                    .toString()
            )

        val json = JSONObject().apply {
            put("id", matched.playlist.id)
            put("name", matched.playlist.name)
            put("trackCount", matched.tracks.size)
            put("tracks", serializeBriefTracks(matched.tracks.map { it.toDomain() }))
        }
        return McpToolExecutionResult("mcp_get_playlist_tracks", true, json.toString())
    }

    private suspend fun toolGetArtistTopRated(args: JSONObject): McpToolExecutionResult {
        val artist = args.optString("artist", "").trim()
        val limit = args.optInt("limit", 15).coerceIn(1, 30)
        val downloaded = loadDownloaded()
        val ranked = recommendationEngine.rankArtistTopTracks(artist, downloaded, limit)

        val json = JSONObject().apply {
            put("artist", artist)
            put("source", "Deezer rank + ListenBrainz global listens")
            put("count", ranked.size)
            put("tracks", JSONArray().apply {
                ranked.forEachIndexed { idx, t ->
                    put(JSONObject().apply {
                        put("rankPosition", idx + 1)
                        put("id", t.id)
                        put("title", t.cleanTitle.ifBlank { t.title })
                        put("artist", t.artist)
                        put("publicScore", t.publicScore)
                        put("statsLabel", t.publicStatsLabel)
                        put("downloaded", t.isDownloaded)
                    })
                }
            })
        }
        return McpToolExecutionResult(
            toolName = "mcp_get_artist_top_rated",
            ok = ranked.isNotEmpty(),
            resultJson = json.toString(),
            highlights = ranked.take(5).map {
                AssistantHighlightItem(
                    title = it.cleanTitle.ifBlank { it.title },
                    subtitle = it.artist,
                    badge = it.publicStatsLabel.ifBlank { "Top" },
                    isLocal = it.isDownloaded
                )
            }
        )
    }

    private suspend fun toolRankPlaylistPublicScore(args: JSONObject): McpToolExecutionResult {
        val q = args.optString("playlist_query", "").trim()
        val playlists = dao.getPlaylistsWithTracksOnce()
        val matched = findBestPlaylistFuzzy(q, playlists)
            ?: return McpToolExecutionResult(
                "mcp_rank_playlist_public_score",
                false,
                JSONObject().put("error", "Playlist '$q' no encontrada").toString()
            )
        val ranked = recommendationEngine.rankTracksByPublicScore(matched.tracks.map { it.toDomain() })
        val json = JSONObject().apply {
            put("playlist", matched.playlist.name)
            put("tracks", JSONArray().apply {
                ranked.forEachIndexed { idx, t ->
                    put(JSONObject().apply {
                        put("rankPosition", idx + 1)
                        put("id", t.id)
                        put("title", t.cleanTitle.ifBlank { t.title })
                        put("artist", t.artist)
                        put("publicScore", t.publicScore)
                        put("statsLabel", t.publicStatsLabel)
                        put("downloaded", t.isDownloaded)
                    })
                }
            })
        }
        return McpToolExecutionResult("mcp_rank_playlist_public_score", true, json.toString())
    }

    private suspend fun toolCompareLocalLibrary(args: JSONObject): McpToolExecutionResult {
        val queries = readStringArray(args, "song_queries")
        val allTracks = dao.getAllTracksOnce()
        val reportJson = PegoRustCore.nativeCompareRequestedSongsJson(
            requestedQueriesJson = JSONArray(queries).toString(),
            tracksJson = serializeTracksForRust(allTracks)
        )
        return McpToolExecutionResult("mcp_compare_local_library", true, reportJson)
    }

    private suspend fun toolSearchYouTube(args: JSONObject): McpToolExecutionResult {
        val q = args.optString("query", "").trim()
        val limit = args.optInt("limit", 6).coerceIn(1, 10)
        val results = runCatching {
            extractorRepo.searchMusic(q, originalsOnly = true).take(limit)
        }.getOrDefault(emptyList())
        val json = JSONObject().apply {
            put("query", q)
            put("results", serializeBriefTracks(results))
        }
        return McpToolExecutionResult("mcp_search_youtube_music", results.isNotEmpty(), json.toString())
    }

    private fun toolGetPlaybackState(): McpToolExecutionResult {
        val state = playerController.uiState.value
        val cast = castDeviceManager.uiState.value
        val curIdx = state.queue.indexOfFirst { it.id == state.currentTrack?.id }
        val json = JSONObject().apply {
            put("isPlaying", state.isPlaying)
            put("shuffle", state.shuffleEnabled)
            put("repeatMode", state.repeatMode.name)
            put("positionSec", state.positionMs / 1000L)
            put("durationSec", state.durationMs / 1000L)
            put("currentIndex", curIdx)
            put("currentTrack", state.currentTrack?.let {
                JSONObject().apply {
                    put("id", it.id)
                    put("title", it.cleanTitle.ifBlank { it.title })
                    put("artist", it.artist)
                    put("downloaded", it.isDownloaded)
                }
            } ?: JSONObject.NULL)
            put("queueSize", state.queue.size)
            put("queuePreview", JSONArray().apply {
                state.queue.take(25).forEachIndexed { idx, t ->
                    put(JSONObject().apply {
                        put("index", idx)
                        put("id", t.id)
                        put("title", t.cleanTitle.ifBlank { t.title })
                        put("artist", t.artist)
                    })
                }
            })
            put("activeAudioOutput", cast.activeDeviceLabel)
        }
        return McpToolExecutionResult("mcp_get_playback_state", true, json.toString())
    }

    private suspend fun toolGetCurrentLyrics(args: JSONObject): McpToolExecutionResult {
        val maxChars = args.optInt("max_chars", 1500).coerceIn(200, 4000)
        val cur = playerController.uiState.value.currentTrack
            ?: return McpToolExecutionResult(
                "mcp_get_current_lyrics",
                false,
                JSONObject().put("error", "No hay ninguna canción reproduciéndose").toString()
            )
        val entity = dao.getTrackById(cur.id)
        val rawLyrics = entity?.plainLyrics?.takeIf { it.isNotBlank() }
            ?: entity?.syncedLyrics?.takeIf { it.isNotBlank() }
            ?: cur.plainLyrics?.takeIf { it.isNotBlank() }
            ?: cur.syncedLyrics?.takeIf { it.isNotBlank() }
            ?: ""
        val json = JSONObject().apply {
            put("title", cur.cleanTitle.ifBlank { cur.title })
            put("artist", cur.artist)
            put("hasLyrics", rawLyrics.isNotBlank())
            put("lyrics", rawLyrics.take(maxChars))
        }
        return McpToolExecutionResult("mcp_get_current_lyrics", rawLyrics.isNotBlank(), json.toString())
    }

    // ==================== WRITE / ACTION MCP TOOLS ====================

    private suspend fun toolPlayPlaylist(args: JSONObject): McpToolExecutionResult {
        val q = args.optString("playlist_query", "").trim()
        val shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null
        val sortByPublic = args.optBoolean("sort_by_public_score", false)

        val playlists = dao.getPlaylistsWithTracksOnce()
        val matched = findBestPlaylistFuzzy(q, playlists)
            ?: return McpToolExecutionResult(
                "mcp_play_playlist",
                false,
                JSONObject().put("error", "Playlist '$q' no encontrada").toString()
            )
        if (matched.tracks.isEmpty()) {
            return McpToolExecutionResult(
                "mcp_play_playlist",
                false,
                JSONObject().put("error", "La playlist '${matched.playlist.name}' está vacía").toString()
            )
        }

        val downloadedByKey = loadDownloaded().associateBy { normalizeTrackKey(it) }
        var resolved = matched.tracks.map { entity ->
            val domain = entity.toDomain()
            if (domain.isDownloaded) domain else downloadedByKey[normalizeTrackKey(domain)] ?: domain
        }
        if (sortByPublic) {
            resolved = recommendationEngine.rankTracksByPublicScore(resolved)
        }

        val effectiveShuffle = shuffle ?: playerController.uiState.value.shuffleEnabled
        val start = if (effectiveShuffle) {
            if (sortByPublic) resolved.take(10).random() else resolved.random()
        } else {
            resolved.first()
        }

        withContext(Dispatchers.Main) {
            if (shuffle != null) playerController.setShuffleEnabled(shuffle)
            dispatchPlayTrack(start, resolved)
        }

        val json = JSONObject().apply {
            put("status", "playing")
            put("playlist", matched.playlist.name)
            put("trackCount", resolved.size)
            put("shuffle", effectiveShuffle)
            put("sortedByPublicScore", sortByPublic)
            put("firstTrack", "${start.artist} - ${start.cleanTitle}")
        }
        return McpToolExecutionResult(
            toolName = "mcp_play_playlist",
            ok = true,
            resultJson = json.toString(),
            highlights = listOf(
                AssistantHighlightItem(
                    title = matched.playlist.name,
                    subtitle = "${resolved.size} canciones · ${if (effectiveShuffle) "Aleatorio" else "Secuencial"}",
                    badge = if (sortByPublic) "Top Público" else "Playlist",
                    isLocal = true
                )
            ),
            openFullPlayer = true
        )
    }

    private suspend fun toolPlaySong(args: JSONObject): McpToolExecutionResult {
        val query = args.optString("query", "").trim()
        val artistHint = args.optString("artist_hint", "").ifBlank { null }
        val generateRadio = args.optBoolean("generate_radio", false)
        val shuffle = if (args.has("shuffle") && !args.isNull("shuffle")) args.optBoolean("shuffle") else null

        val fullQuery = listOfNotNull(query.takeIf { it.isNotBlank() }, artistHint).joinToString(" ")
        val track = resolveSingleTrackRef(fullQuery)
            ?: return McpToolExecutionResult(
                "mcp_play_song",
                false,
                JSONObject().put("error", "No se encontró la canción '$fullQuery'").toString()
            )

        withContext(Dispatchers.Main) {
            if (shuffle != null) playerController.setShuffleEnabled(shuffle)
            dispatchPlayTrack(track, listOf(track))
        }

        if (generateRadio) {
            bgScope.launch {
                val radio = voiceCommandRouter.generateRadioTracks(track, limit = 20)
                if (radio.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        playerController.appendTracksToActiveQueue(radio)
                    }
                }
            }
        }

        val json = JSONObject().apply {
            put("status", "playing")
            put("title", track.cleanTitle.ifBlank { track.title })
            put("artist", track.artist)
            put("downloaded", track.isDownloaded)
            put("radioGenerating", generateRadio)
        }
        return McpToolExecutionResult(
            toolName = "mcp_play_song",
            ok = true,
            resultJson = json.toString(),
            highlights = listOf(
                AssistantHighlightItem(
                    title = track.cleanTitle.ifBlank { track.title },
                    subtitle = track.artist,
                    badge = if (generateRadio) "Radio" else if (track.isDownloaded) "Local" else "Online",
                    isLocal = track.isDownloaded
                )
            ),
            openFullPlayer = true
        )
    }

    private suspend fun toolPlayCustomQueue(args: JSONObject): McpToolExecutionResult {
        val refs = readStringArray(args, "tracks")
        val shuffle = args.optBoolean("shuffle", false)
        val label = args.optString("label", "Mix MCP").ifBlank { "Mix MCP" }

        val resolved = resolveTrackRefs(refs.take(35))
        if (resolved.isEmpty()) {
            return McpToolExecutionResult(
                "mcp_play_custom_queue",
                false,
                JSONObject().put("error", "No se pudieron resolver canciones para '$label'").toString()
            )
        }

        val start = resolved.first()
        withContext(Dispatchers.Main) {
            playerController.setShuffleEnabled(shuffle)
            dispatchPlayTrack(start, resolved)
        }

        val json = JSONObject().apply {
            put("status", "playing")
            put("label", label)
            put("trackCount", resolved.size)
            put("localCount", resolved.count { it.isDownloaded })
            put("shuffle", shuffle)
            put("tracks", JSONArray(resolved.take(10).map { "${it.artist} - ${it.cleanTitle}" }))
        }
        return McpToolExecutionResult(
            toolName = "mcp_play_custom_queue",
            ok = true,
            resultJson = json.toString(),
            highlights = resolved.take(6).map {
                AssistantHighlightItem(
                    title = it.cleanTitle.ifBlank { it.title },
                    subtitle = it.artist,
                    badge = if (it.isDownloaded) "Local" else "Online",
                    isLocal = it.isDownloaded
                )
            },
            openFullPlayer = true
        )
    }

    private suspend fun toolAppendToQueue(args: JSONObject): McpToolExecutionResult {
        val refs = readStringArray(args, "tracks")
        val resolved = resolveTrackRefs(refs.take(20))
        if (resolved.isEmpty()) {
            return McpToolExecutionResult(
                "mcp_append_to_queue",
                false,
                JSONObject().put("error", "No se encontraron canciones para agregar a la cola").toString()
            )
        }
        withContext(Dispatchers.Main) {
            if (playerController.uiState.value.currentTrack == null) {
                dispatchPlayTrack(resolved.first(), resolved)
            } else {
                playerController.appendTracksToActiveQueue(resolved)
            }
        }
        val json = JSONObject().apply {
            put("status", "appended")
            put("addedCount", resolved.size)
            put("tracks", JSONArray(resolved.map { "${it.artist} - ${it.cleanTitle}" }))
        }
        return McpToolExecutionResult("mcp_append_to_queue", true, json.toString())
    }

    private suspend fun toolControlPlayback(args: JSONObject): McpToolExecutionResult {
        val action = args.optString("action", "").lowercase()
        val activeDlna = castDeviceManager.uiState.value.activeDlnaDevice

        val status = withContext(Dispatchers.Main) {
            when (action) {
                "play", "resume" -> {
                    if (activeDlna != null) {
                        if (!castDeviceManager.uiState.value.isDlnaPlaying) castDeviceManager.toggleDlnaPlayPause()
                    } else playerController.resume()
                    "resumed"
                }
                "pause" -> {
                    if (activeDlna != null) {
                        if (castDeviceManager.uiState.value.isDlnaPlaying) castDeviceManager.toggleDlnaPlayPause()
                    } else playerController.pause()
                    "paused"
                }
                "next" -> {
                    playerController.playNext()
                    "skipped_next"
                }
                "previous" -> {
                    playerController.playPrevious()
                    "skipped_previous"
                }
                "jump_to_index" -> {
                    val idx = args.optInt("queue_index", 0)
                    val queue = playerController.uiState.value.queue
                    if (idx in queue.indices) {
                        playerController.playFromActiveQueue(queue[idx])
                        "jumped_to_${queue[idx].cleanTitle}"
                    } else "index_out_of_range"
                }
                "seek_to" -> {
                    val ms = (args.optLong("seconds", 0L).coerceAtLeast(0L)) * 1000L
                    if (activeDlna != null) castDeviceManager.seekDlnaTo(ms) else playerController.seekTo(ms)
                    "seeked_to_${ms / 1000}s"
                }
                "seek_relative" -> {
                    val delta = args.optLong("seconds", 15L)
                    val cur = if (activeDlna != null) castDeviceManager.uiState.value.dlnaPositionMs else playerController.uiState.value.positionMs
                    val target = (cur + delta * 1000L).coerceAtLeast(0L)
                    if (activeDlna != null) castDeviceManager.seekDlnaTo(target) else playerController.seekTo(target)
                    "seeked_relative_${delta}s"
                }
                "set_shuffle" -> {
                    val on = args.optBoolean("enabled", true)
                    playerController.setShuffleEnabled(on)
                    "shuffle_$on"
                }
                "set_repeat" -> {
                    val mode = when (args.optString("repeat_mode", "off").lowercase()) {
                        "one" -> RepeatMode.ONE
                        "all" -> RepeatMode.ALL
                        else -> RepeatMode.OFF
                    }
                    playerController.setRepeatMode(mode)
                    "repeat_${mode.name}"
                }
                else -> "unknown_action"
            }
        }
        return McpToolExecutionResult(
            "mcp_control_playback",
            status != "unknown_action" && status != "index_out_of_range",
            JSONObject().put("result", status).toString()
        )
    }

    private suspend fun toolManagePlaylist(args: JSONObject): McpToolExecutionResult {
        val action = args.optString("action", "").lowercase()
        val playlists = dao.getPlaylistsWithTracksOnce()

        return when (action) {
            "create" -> {
                val name = args.optString("name", "").trim().replaceFirstChar { it.uppercase() }
                if (name.isBlank()) {
                    return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Falta nombre").toString())
                }
                val refs = readStringArray(args, "tracks")
                val resolved = resolveTrackRefs(refs.take(40))
                val plId = dao.insertPlaylist(
                    PlaylistEntity(
                        name = name,
                        coverUrl = resolved.firstOrNull { it.bestCoverUrl.isNotBlank() }?.bestCoverUrl.orEmpty(),
                        sourceUrl = null
                    )
                )
                resolved.forEachIndexed { idx, track ->
                    if (dao.getTrackById(track.id) == null) {
                        dao.insertTrackIgnore(TrackEntity.fromDomain(track))
                    }
                    dao.insertPlaylistRefs(listOf(PlaylistTrackCrossRef(plId, track.id, idx)))
                }
                val playAfter = args.optBoolean("play_after", false)
                val shuffle = args.optBoolean("shuffle", false)
                if (playAfter && resolved.isNotEmpty()) {
                    val start = if (shuffle) resolved.random() else resolved.first()
                    withContext(Dispatchers.Main) {
                        playerController.setShuffleEnabled(shuffle)
                        dispatchPlayTrack(start, resolved)
                    }
                }
                McpToolExecutionResult(
                    toolName = "mcp_manage_playlist",
                    ok = true,
                    resultJson = JSONObject().apply {
                        put("status", "created")
                        put("playlistId", plId)
                        put("name", name)
                        put("trackCount", resolved.size)
                        put("localCount", resolved.count { it.isDownloaded })
                    }.toString(),
                    highlights = listOf(
                        AssistantHighlightItem(name, "${resolved.size} canciones creadas", "Nueva Playlist", true)
                    ),
                    openFullPlayer = playAfter && resolved.isNotEmpty()
                )
            }

            "add_current" -> {
                val current = playerController.uiState.value.currentTrack
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "No hay canción actual").toString())
                val target = findBestPlaylistFuzzy(args.optString("playlist_query", ""), playlists)
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Playlist no encontrada").toString())
                if (dao.getTrackById(current.id) == null) {
                    dao.insertTrackIgnore(TrackEntity.fromDomain(current))
                }
                dao.insertPlaylistRefs(listOf(PlaylistTrackCrossRef(target.playlist.id, current.id, target.tracks.size)))
                McpToolExecutionResult(
                    "mcp_manage_playlist",
                    true,
                    JSONObject().put("status", "added_current").put("playlist", target.playlist.name).put("track", current.cleanTitle).toString()
                )
            }

            "add_tracks" -> {
                val target = findBestPlaylistFuzzy(args.optString("playlist_query", ""), playlists)
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Playlist no encontrada").toString())
                val resolved = resolveTrackRefs(readStringArray(args, "tracks").take(30))
                val existingKeys = target.tracks.map { normalizeTrackKey(it.toDomain()) }.toHashSet()
                var added = 0
                resolved.forEach { tr ->
                    if (existingKeys.add(normalizeTrackKey(tr))) {
                        if (dao.getTrackById(tr.id) == null) dao.insertTrackIgnore(TrackEntity.fromDomain(tr))
                        dao.insertPlaylistRefs(listOf(PlaylistTrackCrossRef(target.playlist.id, tr.id, target.tracks.size + added)))
                        added++
                    }
                }
                McpToolExecutionResult(
                    "mcp_manage_playlist",
                    true,
                    JSONObject().put("status", "added_tracks").put("playlist", target.playlist.name).put("addedCount", added).toString()
                )
            }

            "remove_track" -> {
                val target = findBestPlaylistFuzzy(args.optString("playlist_query", ""), playlists)
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Playlist no encontrada").toString())
                val refs = readStringArray(args, "tracks")
                var removed = 0
                for (ref in refs) {
                    val match = target.tracks.firstOrNull {
                        it.id == ref || PegoRustCore.nativeTokenOverlapScore(ref, "${it.artist} ${it.cleanTitle}") >= 0.65
                    }
                    if (match != null) {
                        dao.removeTrackFromPlaylist(target.playlist.id, match.id)
                        removed++
                    }
                }
                McpToolExecutionResult(
                    "mcp_manage_playlist",
                    removed > 0,
                    JSONObject().put("status", "removed").put("removedCount", removed).toString()
                )
            }

            "rename" -> {
                val target = findBestPlaylistFuzzy(args.optString("playlist_query", ""), playlists)
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Playlist no encontrada").toString())
                val newName = args.optString("name", "").trim()
                if (newName.isBlank()) {
                    return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Nuevo nombre vacío").toString())
                }
                dao.renamePlaylist(target.playlist.id, newName)
                McpToolExecutionResult(
                    "mcp_manage_playlist",
                    true,
                    JSONObject().put("status", "renamed").put("oldName", target.playlist.name).put("newName", newName).toString()
                )
            }

            "delete" -> {
                val target = findBestPlaylistFuzzy(args.optString("playlist_query", ""), playlists)
                    ?: return McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Playlist no encontrada").toString())
                dao.clearPlaylistRefs(target.playlist.id)
                dao.deletePlaylist(target.playlist.id)
                McpToolExecutionResult(
                    "mcp_manage_playlist",
                    true,
                    JSONObject().put("status", "deleted").put("name", target.playlist.name).toString()
                )
            }

            else -> McpToolExecutionResult("mcp_manage_playlist", false, JSONObject().put("error", "Acción inválida: $action").toString())
        }
    }

    private suspend fun toolDownloadTracks(args: JSONObject): McpToolExecutionResult {
        val dlCurrent = args.optBoolean("download_current", false)
        val queries = readStringArray(args, "queries")
        val downloadedKeys = loadDownloaded().map { normalizeTrackKey(it) }.toHashSet()
        val enqueued = mutableListOf<TrackItem>()
        val skipped = mutableListOf<String>()

        if (dlCurrent) {
            playerController.uiState.value.currentTrack?.let { cur ->
                if (cur.isDownloaded || normalizeTrackKey(cur) in downloadedKeys) {
                    skipped.add(cur.cleanTitle)
                } else {
                    val ready = ensureSourceUrl(cur)
                    if (ready != null) {
                        downloadOrchestrator.enqueueSingleTrack(ready)
                        enqueued.add(ready)
                    }
                }
            }
        }

        for (q in queries.take(15)) {
            val track = resolveSingleTrackRef(q) ?: continue
            if (track.isDownloaded || normalizeTrackKey(track) in downloadedKeys) {
                skipped.add(track.cleanTitle)
                continue
            }
            val ready = ensureSourceUrl(track) ?: continue
            downloadOrchestrator.enqueueSingleTrack(ready)
            enqueued.add(ready)
        }

        val json = JSONObject().apply {
            put("enqueuedCount", enqueued.size)
            put("enqueued", JSONArray(enqueued.map { "${it.artist} - ${it.cleanTitle}" }))
            put("alreadyDownloadedSkipped", JSONArray(skipped))
        }
        return McpToolExecutionResult(
            toolName = "mcp_download_tracks",
            ok = enqueued.isNotEmpty() || skipped.isNotEmpty(),
            resultJson = json.toString(),
            highlights = enqueued.take(5).map {
                AssistantHighlightItem(it.cleanTitle, it.artist, "Descargando", false)
            }
        )
    }

    private suspend fun toolCastAndUi(args: JSONObject, activityContext: Context?): McpToolExecutionResult {
        val action = args.optString("action", "").lowercase()
        val query = args.optString("device_query", "").trim()

        return when (action) {
            "open_lyrics" -> McpToolExecutionResult(
                toolName = "mcp_cast_and_ui",
                ok = true,
                resultJson = JSONObject().put("status", "opening_lyrics").toString(),
                openFullPlayer = true,
                openLyrics = true
            )

            "disconnect_cast" -> {
                withContext(Dispatchers.Main) { castDeviceManager.disconnectDlna() }
                McpToolExecutionResult("mcp_cast_and_ui", true, JSONObject().put("status", "returned_to_phone").toString())
            }

            "open_bluetooth" -> {
                if (activityContext != null) {
                    withContext(Dispatchers.Main) { castDeviceManager.openSystemAudioOutputSwitcher(activityContext) }
                }
                McpToolExecutionResult("mcp_cast_and_ui", true, JSONObject().put("status", "opened_bluetooth_switcher").toString())
            }

            "list_devices", "connect_dlna" -> {
                val discoveredJson = PegoRustCore.nativeDiscoverDlnaDevicesJson(2000L)
                val arr = runCatching { JSONArray(discoveredJson) }.getOrDefault(JSONArray())
                val devices = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val ctrl = o.optString("avTransportUrl", "")
                    if (ctrl.isBlank()) return@mapNotNull null
                    DlnaDevice(
                        id = o.optString("id", ctrl),
                        name = o.optString("name", "Dispositivo Wi-Fi"),
                        manufacturer = o.optString("manufacturer", ""),
                        model = o.optString("model", ""),
                        location = o.optString("location", ""),
                        avTransportUrl = ctrl,
                        renderingControlUrl = o.optString("renderingControlUrl", "")
                    )
                }
                if (action == "list_devices") {
                    return McpToolExecutionResult(
                        "mcp_cast_and_ui",
                        true,
                        JSONObject().put("dlnaDevices", JSONArray(devices.map { it.name }))
                            .put("activeOutput", castDeviceManager.uiState.value.activeDeviceLabel)
                            .toString()
                    )
                }
                val chosen = devices.maxByOrNull {
                    PegoRustCore.nativeTokenOverlapScore(query, "${it.name} ${it.manufacturer}")
                }
                if (chosen == null) {
                    return McpToolExecutionResult("mcp_cast_and_ui", false, JSONObject().put("error", "No hay dispositivos DLNA en Wi-Fi").toString())
                }
                val cur = playerController.uiState.value.currentTrack
                if (cur != null) {
                    val ok = castDeviceManager.castTrackToDevice(chosen, cur)
                    if (ok) {
                        withContext(Dispatchers.Main) {
                            playerController.selectTrackForRemoteCast(cur, playerController.uiState.value.queue)
                        }
                    }
                    McpToolExecutionResult("mcp_cast_and_ui", ok, JSONObject().put("connectedTo", chosen.name).put("ok", ok).toString())
                } else {
                    castDeviceManager.selectDlnaDevice(chosen)
                    McpToolExecutionResult("mcp_cast_and_ui", true, JSONObject().put("connectedTo", chosen.name).toString())
                }
            }

            else -> McpToolExecutionResult("mcp_cast_and_ui", false, JSONObject().put("error", "Acción inválida: $action").toString())
        }
    }

    // ==================== INTERNAL HELPERS ====================

    private suspend fun loadDownloaded(): List<TrackItem> {
        return dao.getAllTracksOnce()
            .filter { it.downloadStatus == DownloadStatus.COMPLETED.name }
            .map { it.toDomain() }
    }

    private suspend fun resolveTrackRefs(refs: List<String>): List<TrackItem> {
        val out = mutableListOf<TrackItem>()
        for (ref in refs) {
            val found = resolveSingleTrackRef(ref)
            if (found != null && out.none { it.id == found.id }) {
                out.add(found)
            }
        }
        return out
    }

    private suspend fun resolveSingleTrackRef(rawRef: String): TrackItem? {
        val ref = rawRef.trim()
        if (ref.isBlank()) return null
        val idCandidate = ref.substringBefore("|").trim()
        val textCandidate = ref.substringAfter("|", ref).trim()

        val allTracks = dao.getAllTracksOnce()
        val byId = allTracks.associateBy { it.id }
        byId[ref]?.let { return it.toDomain() }
        byId[idCandidate]?.let { return it.toDomain() }

        // Rust fuzzy match in local library first
        val matchJson = runRustMatch(textCandidate, emptyList(), allTracks, topK = 3)
        val top = runCatching { JSONObject(matchJson).optJSONArray("topTracks")?.optJSONObject(0) }.getOrNull()
        if (top != null && top.optDouble("score", 0.0) >= 0.72) {
            byId[top.optString("id", "")]?.let { return it.toDomain() }
        }

        // YouTube Music fallback (and reuse local downloaded copy if keys match)
        val yt = runCatching {
            extractorRepo.searchMusic(textCandidate, originalsOnly = true).firstOrNull()
        }.getOrNull() ?: return null
        val downloadedByKey = allTracks
            .filter { it.downloadStatus == DownloadStatus.COMPLETED.name }
            .associateBy { normalizeTrackKey(it.toDomain()) }
        return downloadedByKey[normalizeTrackKey(yt)]?.toDomain() ?: yt
    }

    private suspend fun ensureSourceUrl(track: TrackItem): TrackItem? {
        if (track.sourceUrl.isNotBlank()) return track
        val found = runCatching {
            extractorRepo.searchMusic("${track.artist} ${track.cleanTitle}", originalsOnly = true).firstOrNull()
        }.getOrNull() ?: return null
        return found.copy(
            cleanTitle = track.cleanTitle.ifBlank { found.cleanTitle },
            artist = track.artist.ifBlank { found.artist },
            hdCoverUrl = track.bestCoverUrl.ifBlank { found.hdCoverUrl }
        )
    }

    private fun dispatchPlayTrack(track: TrackItem, queue: List<TrackItem>) {
        val activeDlna = castDeviceManager.uiState.value.activeDlnaDevice
        if (activeDlna != null) {
            playerController.selectTrackForRemoteCast(track, queue)
            bgScope.launch { castDeviceManager.castTrackToDevice(activeDlna, track) }
        } else {
            playerController.playTrack(track, queue)
        }
    }

    private fun findBestPlaylistFuzzy(query: String, playlists: List<PlaylistWithTracks>): PlaylistWithTracks? {
        if (query.isBlank() || playlists.isEmpty()) return null
        val json = runRustMatch(query, playlists, emptyList(), topK = 3)
        val top = runCatching { JSONObject(json).optJSONArray("topPlaylists")?.optJSONObject(0) }.getOrNull() ?: return null
        if (top.optDouble("score", 0.0) < 0.45) return null
        val id = top.optLong("id", -1L)
        return playlists.firstOrNull { it.playlist.id == id }
    }

    private fun runRustMatch(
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
        return PegoRustCore.nativeMatchLocalLibraryJson(query, plArr.toString(), serializeTracksForRust(tracks), topK)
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

    private fun serializeBriefTracks(tracks: List<TrackItem>): JSONArray = JSONArray().apply {
        tracks.forEach { t ->
            put(JSONObject().apply {
                put("id", t.id)
                put("title", t.cleanTitle.ifBlank { t.title })
                put("artist", t.artist)
                put("downloaded", t.isDownloaded)
            })
        }
    }

    private fun readStringArray(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }

    private fun normalizeTrackKey(track: TrackItem): String {
        return TitleCleaner.normalizeForMatching(
            "${TitleCleaner.cleanArtist(track.artist)} ${TitleCleaner.cleanTitle(track.cleanTitle.ifBlank { track.title })}"
        )
    }

    private fun tool(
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
