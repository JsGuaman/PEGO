package com.pego.music.data.extractor

import com.pego.music.core.nativebridge.PegoRustCore
import org.json.JSONObject

sealed class ParsedYouTubeInput {
    data class PlaylistUrl(val url: String, val listId: String) : ParsedYouTubeInput()
    data class VideoUrl(val url: String) : ParsedYouTubeInput()
    data class SearchQuery(val query: String) : ParsedYouTubeInput()
}

/**
 * Thin Kotlin facade backed by Rust `pego_core::youtube_url`.
 */
object YouTubeUrlParser {

    fun extractFirstUrl(text: String): String? =
        PegoRustCore.nativeExtractFirstUrl(text)

    fun parse(rawInput: String): ParsedYouTubeInput {
        val jsonStr = PegoRustCore.nativeParseYouTubeInputJson(rawInput)
        val obj = JSONObject(jsonStr)
        return when (obj.optString("type")) {
            "playlistUrl" -> ParsedYouTubeInput.PlaylistUrl(
                url = obj.optString("url", ""),
                listId = obj.optString("listId", "")
            )
            "videoUrl" -> ParsedYouTubeInput.VideoUrl(
                url = obj.optString("url", "")
            )
            else -> ParsedYouTubeInput.SearchQuery(
                query = obj.optString("query", rawInput.trim())
            )
        }
    }
}
