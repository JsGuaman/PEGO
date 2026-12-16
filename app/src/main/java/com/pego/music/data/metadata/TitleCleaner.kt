package com.pego.music.data.metadata

import com.pego.music.core.nativebridge.PegoRustCore
import org.json.JSONObject

/**
 * Thin Kotlin facade backed by Rust `pego_core::title_cleaner`.
 */
object TitleCleaner {

    fun cleanArtist(rawArtist: String): String =
        PegoRustCore.nativeCleanArtist(rawArtist)

    fun extractPrimaryArtist(rawArtist: String): String =
        PegoRustCore.nativeExtractPrimaryArtist(rawArtist)

    fun cleanTitle(rawTitle: String): String =
        PegoRustCore.nativeCleanTitle(rawTitle)

    fun extractArtistAndTrack(rawTitle: String, rawUploader: String): Pair<String, String> {
        val json = JSONObject(PegoRustCore.nativeExtractArtistAndTrackJson(rawTitle, rawUploader))
        return json.optString("artist", "") to json.optString("track", "")
    }

    fun normalizeForMatching(text: String): String =
        PegoRustCore.nativeNormalizeForMatching(text)

    fun tokenOverlapScore(expected: String, candidate: String): Double =
        PegoRustCore.nativeTokenOverlapScore(expected, candidate)

    fun isGoodMetadataMatch(
        expectedTitle: String,
        expectedArtist: String,
        candidateTitle: String,
        candidateArtist: String
    ): Boolean = PegoRustCore.nativeIsGoodMetadataMatch(
        expectedTitle = expectedTitle,
        expectedArtist = expectedArtist,
        candidateTitle = candidateTitle,
        candidateArtist = candidateArtist
    )

    fun isLikelyOriginalTrack(
        rawTitle: String,
        rawArtist: String,
        userQuery: String
    ): Boolean = PegoRustCore.nativeIsLikelyOriginalTrack(rawTitle, rawArtist, userQuery)

    fun isExplicitArtistMatch(
        targetArtist: String,
        candidateArtist: String,
        candidateTitle: String
    ): Boolean = PegoRustCore.nativeIsExplicitArtistMatch(targetArtist, candidateArtist, candidateTitle)
}
