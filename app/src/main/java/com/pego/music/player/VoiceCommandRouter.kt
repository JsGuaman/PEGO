package com.pego.music.player

import android.os.Bundle
import android.provider.MediaStore
import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.data.extractor.YouTubeExtractorRepository
import com.pego.music.data.local.PegoDao
import com.pego.music.data.metadata.TitleCleaner
import com.pego.music.data.recommend.RecommendationEngine
import com.pego.music.domain.model.DownloadStatus
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

sealed class ParsedVoiceCommand {
    data class PlayPlaylist(val query: String, val shuffle: Boolean?) : ParsedVoiceCommand()
    data class PlaySongAndRadio(
        val query: String,
        val artistHint: String?,
        val shuffle: Boolean?
    ) : ParsedVoiceCommand()
    data class PlayArtist(val artist: String, val shuffle: Boolean?) : ParsedVoiceCommand()
    data class PlaySong(
        val query: String,
        val artistHint: String?,
        val shuffle: Boolean?
    ) : ParsedVoiceCommand()
    data class PlayLibrary(val shuffle: Boolean?) : ParsedVoiceCommand()
    data object Next : ParsedVoiceCommand()
    data object Previous : ParsedVoiceCommand()
    data object Pause : ParsedVoiceCommand()
    data object Resume : ParsedVoiceCommand()
    data class SetShuffle(val enabled: Boolean) : ParsedVoiceCommand()
}

data class VoicePlaybackPlan(
    val startTrack: TrackItem,
    val queue: List<TrackItem>,
    val shuffle: Boolean?,
    val statusMessage: String,
    val radioSeedTrack: TrackItem? = null
)

/**
 * Resolves voice assistant requests (Google Assistant, Gemini, Android Auto, MEDIA_PLAY_FROM_SEARCH)
 * using Rust `pego_core::voice_command` NLU + local Room library/playlists + YouTube/radio generation.
 */
class VoiceCommandRouter(
    private val dao: PegoDao,
    private val extractorRepo: YouTubeExtractorRepository,
    private val recommendationEngine: RecommendationEngine
) {

    fun parse(
        rawQuery: String,
        mediaFocus: String? = null,
        extraArtist: String? = null,
        extraTitle: String? = null,
        extraPlaylist: String? = null
    ): ParsedVoiceCommand {
        val json = PegoRustCore.nativeParseVoiceCommandJson(
            rawQuery = rawQuery,
            mediaFocus = mediaFocus.orEmpty(),
            extraArtist = extraArtist.orEmpty(),
            extraTitle = extraTitle.orEmpty(),
            extraPlaylist = extraPlaylist.orEmpty()
        )
        val obj = JSONObject(json)
        val shuffle = if (obj.has("shuffle") && !obj.isNull("shuffle")) {
            obj.optBoolean("shuffle")
        } else {
            null
        }
        val artistHint = obj.optString("artist_hint", "")
            .ifBlank { obj.optString("artistHint", "") }
            .ifBlank { null }

        return when (obj.optString("action")) {
            "playPlaylist" -> ParsedVoiceCommand.PlayPlaylist(
                query = obj.optString("query", ""),
                shuffle = shuffle
            )
            "playSongAndRadio" -> ParsedVoiceCommand.PlaySongAndRadio(
                query = obj.optString("query", ""),
                artistHint = artistHint,
                shuffle = shuffle
            )
            "playArtist" -> ParsedVoiceCommand.PlayArtist(
                artist = obj.optString("artist", ""),
                shuffle = shuffle
            )
            "playSong" -> ParsedVoiceCommand.PlaySong(
                query = obj.optString("query", ""),
                artistHint = artistHint,
                shuffle = shuffle
            )
            "playLibrary" -> ParsedVoiceCommand.PlayLibrary(shuffle = shuffle)
            "next" -> ParsedVoiceCommand.Next
            "previous" -> ParsedVoiceCommand.Previous
            "pause" -> ParsedVoiceCommand.Pause
            "resume" -> ParsedVoiceCommand.Resume
            "setShuffle" -> ParsedVoiceCommand.SetShuffle(enabled = obj.optBoolean("enabled", true))
            else -> ParsedVoiceCommand.PlayLibrary(shuffle = shuffle)
        }
    }

    suspend fun resolvePlan(command: ParsedVoiceCommand): VoicePlaybackPlan? =
        withContext(Dispatchers.IO) {
            when (command) {
                is ParsedVoiceCommand.PlayPlaylist -> resolvePlaylistPlan(command.query, command.shuffle)
                is ParsedVoiceCommand.PlaySongAndRadio -> resolveSongAndRadioPlan(
                    query = command.query,
                    artistHint = command.artistHint,
                    shuffle = command.shuffle
                )
                is ParsedVoiceCommand.PlayArtist -> resolveArtistPlan(command.artist, command.shuffle)
                is ParsedVoiceCommand.PlaySong -> resolveSongPlan(
                    query = command.query,
                    artistHint = command.artistHint,
                    shuffle = command.shuffle
                )
                is ParsedVoiceCommand.PlayLibrary -> resolveLibraryPlan(command.shuffle)
                else -> null
            }
        }

    /**
     * Generates a radio playlist (~18-20 related/recommended tracks) seeded from [seedTrack]
     * using YouTube Music related items + Rust recommendation engine.
     */
    suspend fun generateRadioTracks(seedTrack: TrackItem, limit: Int = 20): List<TrackItem> =
        withContext(Dispatchers.IO) {
            val seedSource = seedTrack.sourceUrl.ifBlank {
                runCatching {
                    extractorRepo.searchMusic(
                        "${seedTrack.artist} ${seedTrack.cleanTitle.ifBlank { seedTrack.title }}".trim(),
                        originalsOnly = true
                    ).firstOrNull()?.sourceUrl
                }.getOrNull().orEmpty()
            }
            val seedWithSource = if (seedSource.isNotBlank() && seedTrack.sourceUrl.isBlank()) {
                seedTrack.copy(sourceUrl = seedSource)
            } else {
                seedTrack
            }

            val (ytRelated, recTracks) = coroutineScope {
                val ytDeferred = async {
                    if (seedSource.isNotBlank()) {
                        runCatching { extractorRepo.getRelatedTracks(seedSource) }
                            .getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
                val recDeferred = async {
                    runCatching {
                        recommendationEngine.recommendForLibrary(
                            downloadedTracks = listOf(seedWithSource),
                            limit = limit
                        )
                    }.getOrDefault(emptyList())
                }
                ytDeferred.await() to recDeferred.await()
            }

            val downloadedByKey = loadDownloadedTracks()
                .associateBy { normalizeTrackKey(it) }
            val seedKey = normalizeTrackKey(seedTrack)
            val seen = hashSetOf(seedKey)
            val radio = mutableListOf<TrackItem>()

            for (candidate in ytRelated + recTracks) {
                if (candidate.id == seedTrack.id) continue
                val key = normalizeTrackKey(candidate)
                if (!seen.add(key)) continue
                // Prefer local downloaded copy if the user already owns this song
                radio.add(downloadedByKey[key] ?: candidate)
                if (radio.size >= limit) break
            }
            radio
        }

    /**
     * Full resolution used by [PegoPlaybackService] when Google Assistant invokes playback
     * in the background via Media3 `onAddMediaItems` (`requestMetadata.searchQuery`).
     */
    suspend fun resolveTracksForBackgroundAssistant(
        query: String,
        extras: Bundle?
    ): List<TrackItem> = withContext(Dispatchers.IO) {
        val focus = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)
        val artist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)
        val title = extras?.getString(MediaStore.EXTRA_MEDIA_TITLE)
        @Suppress("DEPRECATION")
        val playlist = extras?.getString(MediaStore.EXTRA_MEDIA_PLAYLIST)

        val cmd = parse(
            rawQuery = query,
            mediaFocus = focus,
            extraArtist = artist,
            extraTitle = title,
            extraPlaylist = playlist
        )
        val plan = resolvePlan(cmd) ?: return@withContext emptyList()
        val baseQueue = if (plan.radioSeedTrack != null) {
            val radio = generateRadioTracks(plan.radioSeedTrack, limit = 20)
            listOf(plan.startTrack) + radio
        } else {
            plan.queue
        }

        if (plan.shuffle == true && baseQueue.size > 1) {
            listOf(plan.startTrack) + baseQueue.filter { it.id != plan.startTrack.id }.shuffled()
        } else {
            baseQueue
        }
    }

    private suspend fun resolvePlaylistPlan(query: String, shuffle: Boolean?): VoicePlaybackPlan? {
        val playlists = dao.getPlaylistsWithTracksOnce()
        val normQuery = TitleCleaner.normalizeForMatching(query)
        val downloadedByKey = loadDownloadedTracks().associateBy { normalizeTrackKey(it) }

        val bestMatch = playlists
            .mapNotNull { pl ->
                val normName = TitleCleaner.normalizeForMatching(pl.playlist.name)
                val score = when {
                    normName == normQuery -> 2.0
                    normName.contains(normQuery) || normQuery.contains(normName) -> 1.5
                    else -> TitleCleaner.tokenOverlapScore(normQuery, normName)
                }
                if (score >= 0.4) pl to score else null
            }
            .maxByOrNull { it.second }
            ?.first

        if (bestMatch != null && bestMatch.tracks.isNotEmpty()) {
            val tracks = bestMatch.tracks.map { entity ->
                val domain = entity.toDomain()
                if (domain.isDownloaded) domain else downloadedByKey[normalizeTrackKey(domain)] ?: domain
            }
            val start = if (shuffle == true) tracks.random() else tracks.first()
            val modeLabel = if (shuffle == true) " (aleatorio)" else ""
            return VoicePlaybackPlan(
                startTrack = start,
                queue = tracks,
                shuffle = shuffle,
                statusMessage = "Reproduciendo playlist \"${bestMatch.playlist.name}\"$modeLabel"
            )
        }
        return null
    }

    private suspend fun resolveSongAndRadioPlan(
        query: String,
        artistHint: String?,
        shuffle: Boolean?
    ): VoicePlaybackPlan? {
        val seedTrack = findBestTrack(query, artistHint) ?: return null
        return VoicePlaybackPlan(
            startTrack = seedTrack,
            queue = listOf(seedTrack),
            shuffle = shuffle,
            statusMessage = "Reproduciendo ${seedTrack.cleanTitle} y generando lista...",
            radioSeedTrack = seedTrack
        )
    }

    private suspend fun resolveArtistPlan(artist: String, shuffle: Boolean?): VoicePlaybackPlan? {
        val downloaded = loadDownloadedTracks()
        val localOfArtist = downloaded.filter {
            TitleCleaner.isExplicitArtistMatch(artist, it.artist, it.title)
        }
        val onlineOfArtist = runCatching {
            recommendationEngine.recommendStrictForArtist(artist, downloaded, limit = 18)
        }.getOrDefault(emptyList())

        val combined = (localOfArtist + onlineOfArtist).distinctBy { normalizeTrackKey(it) }
        if (combined.isEmpty()) return null

        val start = if (shuffle == true) combined.random() else combined.first()
        return VoicePlaybackPlan(
            startTrack = start,
            queue = combined,
            shuffle = shuffle,
            statusMessage = "Reproduciendo a ${TitleCleaner.extractPrimaryArtist(start.artist)}"
        )
    }

    private suspend fun resolveSongPlan(
        query: String,
        artistHint: String?,
        shuffle: Boolean?
    ): VoicePlaybackPlan? {
        // Check if query strongly matches an existing local playlist name
        if (artistHint.isNullOrBlank()) {
            val playlists = dao.getPlaylistsWithTracksOnce()
            val normQ = TitleCleaner.normalizeForMatching(query)
            val exactPlaylist = playlists.firstOrNull {
                TitleCleaner.normalizeForMatching(it.playlist.name) == normQ
            }
            if (exactPlaylist != null && exactPlaylist.tracks.isNotEmpty()) {
                return resolvePlaylistPlan(exactPlaylist.playlist.name, shuffle)
            }
        }

        val track = findBestTrack(query, artistHint) ?: return null
        return VoicePlaybackPlan(
            startTrack = track,
            queue = listOf(track),
            shuffle = shuffle,
            statusMessage = "Reproduciendo ${track.cleanTitle}",
            radioSeedTrack = track
        )
    }

    private suspend fun resolveLibraryPlan(shuffle: Boolean?): VoicePlaybackPlan? {
        val downloaded = loadDownloadedTracks()
        val tracks = downloaded.ifEmpty {
            runCatching { recommendationEngine.recommendForLibrary(emptyList(), limit = 20) }
                .getOrDefault(emptyList())
        }
        if (tracks.isEmpty()) return null
        val effectiveShuffle = shuffle ?: true
        val start = if (effectiveShuffle) tracks.random() else tracks.first()
        return VoicePlaybackPlan(
            startTrack = start,
            queue = tracks,
            shuffle = effectiveShuffle,
            statusMessage = if (effectiveShuffle) "Reproduciendo tu música en aleatorio" else "Reproduciendo tu biblioteca"
        )
    }

    private suspend fun findBestTrack(query: String, artistHint: String?): TrackItem? {
        val fullQuery = listOfNotNull(query.takeIf { it.isNotBlank() }, artistHint?.takeIf { it.isNotBlank() })
            .joinToString(" ")
        if (fullQuery.isBlank()) return null

        // 1. Check local downloaded tracks first for instant offline playback
        val downloaded = loadDownloadedTracks()
        val localBest = downloaded
            .map { track ->
                val titleScore = TitleCleaner.tokenOverlapScore(query, track.cleanTitle.ifBlank { track.title })
                val artistBonus = if (!artistHint.isNullOrBlank() &&
                    TitleCleaner.isExplicitArtistMatch(artistHint, track.artist, track.title)
                ) 0.5 else 0.0
                val combinedScore = TitleCleaner.tokenOverlapScore(
                    fullQuery,
                    "${track.artist} ${track.cleanTitle.ifBlank { track.title }}"
                )
                track to (maxOf(titleScore + artistBonus, combinedScore))
            }
            .filter { it.second >= 0.65 }
            .maxByOrNull { it.second }
            ?.first

        if (localBest != null) return localBest

        // 2. Fallback to YouTube Music search
        return runCatching {
            extractorRepo.searchMusic(fullQuery, originalsOnly = true).firstOrNull()
        }.getOrNull()
    }

    private suspend fun loadDownloadedTracks(): List<TrackItem> {
        return dao.getAllTracksOnce()
            .filter { it.downloadStatus == DownloadStatus.COMPLETED.name }
            .map { it.toDomain() }
    }

    private fun normalizeTrackKey(track: TrackItem): String {
        return TitleCleaner.normalizeForMatching(
            "${TitleCleaner.cleanArtist(track.artist)} ${TitleCleaner.cleanTitle(track.cleanTitle.ifBlank { track.title })}"
        )
    }
}
