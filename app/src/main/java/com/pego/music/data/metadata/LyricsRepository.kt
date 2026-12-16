package com.pego.music.data.metadata

import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.domain.model.LyricsResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * Fetches crowdsourced plain & time-synced lyrics from LRCLIB via Rust `pego_core::lyrics`.
 */
class LyricsRepository(
    @Suppress("UNUSED_PARAMETER") private val httpClient: OkHttpClient
) {
    suspend fun fetchLyrics(artist: String, title: String, durationSeconds: Long): LyricsResult? =
        withContext(Dispatchers.IO) {
            runCatching {
                val jsonStr = PegoRustCore.nativeFetchLyricsJson(artist, title, durationSeconds)
                    ?: return@runCatching null
                val obj = JSONObject(jsonStr)
                LyricsResult(
                    plainLyrics = obj.optString("plainLyrics", "").ifBlank { null },
                    syncedLyrics = obj.optString("syncedLyrics", "").ifBlank { null }
                )
            }.getOrNull()
        }
}
