package com.pego.music.core.nativebridge

/**
 * JNI bridge to the Rust `pego-core` native library (`libpego_core.so` on Android,
 * `pego_core.dll` during host JVM unit tests).
 */
object PegoRustCore {

    init {
        System.loadLibrary("pego_core")
    }

    // --- TitleCleaner ---
    @JvmStatic external fun nativeCleanArtist(rawArtist: String): String
    @JvmStatic external fun nativeExtractPrimaryArtist(rawArtist: String): String
    @JvmStatic external fun nativeCleanTitle(rawTitle: String): String
    @JvmStatic external fun nativeExtractArtistAndTrackJson(rawTitle: String, rawUploader: String): String
    @JvmStatic external fun nativeNormalizeForMatching(text: String): String
    @JvmStatic external fun nativeTokenOverlapScore(expected: String, candidate: String): Double
    @JvmStatic external fun nativeIsGoodMetadataMatch(
        expectedTitle: String,
        expectedArtist: String,
        candidateTitle: String,
        candidateArtist: String
    ): Boolean
    @JvmStatic external fun nativeIsLikelyOriginalTrack(
        rawTitle: String,
        rawArtist: String,
        userQuery: String
    ): Boolean
    @JvmStatic external fun nativeIsExplicitArtistMatch(
        targetArtist: String,
        candidateArtist: String,
        candidateTitle: String
    ): Boolean

    // --- YouTubeUrlParser ---
    @JvmStatic external fun nativeExtractFirstUrl(text: String): String?
    @JvmStatic external fun nativeParseYouTubeInputJson(rawInput: String): String

    // --- ImageQualityEvaluator ---
    @JvmStatic external fun nativeComputePsnr(referencePixels: IntArray, testPixels: IntArray): Double
    @JvmStatic external fun nativeEvaluateCoverFileJson(filePath: String, minPsnrDb: Double): String?

    // --- MetadataEnricher ---
    @JvmStatic external fun nativeEnrichMetadataJson(rawTitle: String, rawArtist: String): String
    @JvmStatic external fun nativeSearchCoverCandidatesJson(query: String): String

    // --- LyricsRepository ---
    @JvmStatic external fun nativeFetchLyricsJson(
        artist: String,
        title: String,
        durationSeconds: Long
    ): String?

    // --- RecommendationEngine ---
    @JvmStatic external fun nativeRecommendForLibraryJson(
        downloadedJson: String,
        ytRelatedJson: String,
        limit: Int
    ): String
    @JvmStatic external fun nativeRecommendStrictForArtistJson(
        rawArtist: String,
        downloadedJson: String,
        ytTracksJson: String,
        limit: Int
    ): String

    // --- AudioTagger (Rust lofty) ---
    @JvmStatic external fun nativeWriteAudioTags(
        audioPath: String,
        coverPath: String,
        title: String,
        artist: String,
        album: String,
        year: String,
        lyricsText: String
    ): Boolean
    @JvmStatic external fun nativeReadAudioTagsJson(
        audioPath: String,
        extractCoverOut: String
    ): String?
    @JvmStatic external fun nativeHasEmbeddedCover(audioPath: String): Boolean

    // --- DLNA / UPnP MediaRenderer & Local HTTP Server ---
    @JvmStatic external fun nativeDiscoverDlnaDevicesJson(timeoutMs: Long): String
    @JvmStatic external fun nativeHostLocalMediaJson(
        audioPath: String,
        coverPath: String,
        mimeType: String
    ): String?
    @JvmStatic external fun nativeDlnaCastTrack(
        avTransportUrl: String,
        mediaUrl: String,
        coverUrl: String,
        title: String,
        artist: String,
        album: String,
        durationSeconds: Long,
        mimeType: String
    ): Boolean
    @JvmStatic external fun nativeDlnaPlay(avTransportUrl: String): Boolean
    @JvmStatic external fun nativeDlnaPause(avTransportUrl: String): Boolean
    @JvmStatic external fun nativeDlnaStop(avTransportUrl: String): Boolean
    @JvmStatic external fun nativeDlnaSeek(avTransportUrl: String, positionSeconds: Long): Boolean
    @JvmStatic external fun nativeDlnaGetPositionInfoJson(avTransportUrl: String): String?

    // --- Voice Assistant NLU & Fuzzy Local Library Matcher ---
    @JvmStatic external fun nativeParseVoiceCommandJson(
        rawQuery: String,
        mediaFocus: String,
        extraArtist: String,
        extraTitle: String,
        extraPlaylist: String
    ): String

    @JvmStatic external fun nativeMatchLocalLibraryJson(
        query: String,
        playlistsJson: String,
        tracksJson: String,
        topK: Int
    ): String

    @JvmStatic external fun nativeCompareRequestedSongsJson(
        requestedQueriesJson: String,
        tracksJson: String
    ): String

    @JvmStatic external fun nativeDetectWakeWordJson(
        transcript: String,
        customWakeWord: String
    ): String

    // --- Personal Voice Match Enrollment & Banded DTW Wake-Word Engine ---
    @JvmStatic external fun nativeExtractVoiceSampleJson(pcm16: ShortArray): String
    @JvmStatic external fun nativeBuildVoiceProfileJson(
        wakeWord: String,
        templatesJson: String
    ): String?
    @JvmStatic external fun nativeMatchLiveVoiceJson(
        pcm16: ShortArray,
        profileJson: String,
        sensitivityOffset: Float
    ): String

    // --- Public Track Popularity & Valuation Ranking (Deezer + ListenBrainz) ---
    @JvmStatic external fun nativeRankArtistTopTracksJson(
        rawArtist: String,
        downloadedJson: String,
        limit: Int
    ): String

    @JvmStatic external fun nativeRankPlaylistTracksJson(
        tracksJson: String
    ): String
}
