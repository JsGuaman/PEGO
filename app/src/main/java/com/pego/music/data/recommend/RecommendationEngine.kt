package com.pego.music.data.recommend

import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.data.extractor.YouTubeExtractorRepository
import com.pego.music.data.metadata.TitleCleaner
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Multi-signal taste-matching recommendation engine backed by Rust `pego_core::recommendations`
 * (combining YouTube related tracks with Rust iTunes/Deezer/ListenBrainz genre profiling & ranking).
 */
class RecommendationEngine(
    @Suppress("UNUSED_PARAMETER") private val httpClient: OkHttpClient,
    private val extractorRepo: YouTubeExtractorRepository
) {

    suspend fun recommendForLibrary(
        downloadedTracks: List<TrackItem>,
        limit: Int = 16
    ): List<TrackItem> = withContext(Dispatchers.IO) {
        val ytRelatedLists = if (downloadedTracks.isEmpty()) {
            emptyList()
        } else {
            val seedTracks = downloadedTracks.filter { it.sourceUrl.isNotBlank() }.take(3)
            coroutineScope {
                seedTracks.map { seed ->
                    async {
                        runCatching { extractorRepo.getRelatedTracks(seed.sourceUrl) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll()
            }
        }

        val downloadedJson = encodeTrackList(downloadedTracks).toString()
        val ytRelatedJson = JSONArray().apply {
            ytRelatedLists.forEach { put(encodeTrackList(it)) }
        }.toString()

        runCatching {
            val resultJson = PegoRustCore.nativeRecommendForLibraryJson(
                downloadedJson = downloadedJson,
                ytRelatedJson = ytRelatedJson,
                limit = limit
            )
            decodeTrackList(resultJson)
        }.getOrDefault(emptyList())
    }

    suspend fun recommendStrictForArtist(
        rawArtist: String,
        downloadedTracks: List<TrackItem>,
        limit: Int = 20
    ): List<TrackItem> = withContext(Dispatchers.IO) {
        val targetArtist = TitleCleaner.extractPrimaryArtist(rawArtist)
        if (targetArtist.isBlank()) return@withContext emptyList()

        val ytTracks = runCatching {
            extractorRepo.searchMusic(targetArtist, originalsOnly = true)
        }.getOrDefault(emptyList())

        runCatching {
            val resultJson = PegoRustCore.nativeRecommendStrictForArtistJson(
                rawArtist = rawArtist,
                downloadedJson = encodeTrackList(downloadedTracks).toString(),
                ytTracksJson = encodeTrackList(ytTracks).toString(),
                limit = limit
            )
            decodeTrackList(resultJson)
        }.getOrDefault(emptyList())
    }

    private fun encodeTrackList(tracks: List<TrackItem>): JSONArray {
        return JSONArray().apply {
            tracks.forEach { t ->
                put(
                    JSONObject().apply {
                        put("id", t.id)
                        put("title", t.title)
                        put("cleanTitle", t.cleanTitle)
                        put("artist", t.artist)
                        put("album", t.album)
                        put("year", t.year)
                        put("durationSeconds", t.durationSeconds)
                        put("thumbnailUrl", t.thumbnailUrl)
                        put("hdCoverUrl", t.hdCoverUrl)
                        put("sourceUrl", t.sourceUrl)
                    }
                )
            }
        }
    }

    private fun decodeTrackList(jsonStr: String): List<TrackItem> {
        val arr = JSONArray(jsonStr)
        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id", "")
            val title = obj.optString("title", "")
            if (id.isBlank() || title.isBlank()) return@mapNotNull null
            TrackItem(
                id = id,
                title = title,
                cleanTitle = obj.optString("cleanTitle", title),
                artist = obj.optString("artist", ""),
                album = obj.optString("album", ""),
                year = obj.optString("year", ""),
                durationSeconds = obj.optLong("durationSeconds", 0L),
                thumbnailUrl = obj.optString("thumbnailUrl", ""),
                hdCoverUrl = obj.optString("hdCoverUrl", ""),
                sourceUrl = obj.optString("sourceUrl", "")
            )
        }
    }
}
