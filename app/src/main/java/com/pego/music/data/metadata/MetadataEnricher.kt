package com.pego.music.data.metadata

import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.domain.model.EnrichedMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

data class CoverCandidate(
    val title: String,
    val artist: String,
    val album: String,
    val imageUrl: String,
    val source: String
)

/**
 * Enriches track metadata and searches HD cover candidates via Rust `pego_core::metadata_enricher`
 * (parallel iTunes + Deezer cascade with MusicBrainz fallback).
 */
class MetadataEnricher(
    @Suppress("UNUSED_PARAMETER") private val httpClient: OkHttpClient
) {

    suspend fun enrich(rawTitle: String, rawArtist: String): EnrichedMetadata =
        withContext(Dispatchers.IO) {
            runCatching {
                val jsonStr = PegoRustCore.nativeEnrichMetadataJson(rawTitle, rawArtist)
                val obj = JSONObject(jsonStr)
                EnrichedMetadata(
                    title = obj.optString("title", rawTitle),
                    artist = obj.optString("artist", rawArtist),
                    album = obj.optString("album", ""),
                    year = obj.optString("year", ""),
                    coverUrl = obj.optString("coverUrl", "")
                )
            }.getOrElse {
                EnrichedMetadata(
                    title = rawTitle,
                    artist = rawArtist,
                    album = "",
                    year = "",
                    coverUrl = ""
                )
            }
        }

    suspend fun searchCoverCandidates(query: String): List<CoverCandidate> =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext emptyList()
            runCatching {
                val arr = JSONArray(PegoRustCore.nativeSearchCoverCandidatesJson(query))
                (0 until arr.length()).mapNotNull { i ->
                    val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                    val imageUrl = obj.optString("imageUrl", "")
                    if (imageUrl.isBlank()) null
                    else CoverCandidate(
                        title = obj.optString("title", ""),
                        artist = obj.optString("artist", ""),
                        album = obj.optString("album", ""),
                        imageUrl = imageUrl,
                        source = obj.optString("source", "")
                    )
                }
            }.getOrDefault(emptyList())
        }
}
