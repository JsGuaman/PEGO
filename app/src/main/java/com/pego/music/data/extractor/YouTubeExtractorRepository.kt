package com.pego.music.data.extractor

import com.pego.music.core.network.OkHttpDownloader
import com.pego.music.data.metadata.TitleCleaner
import com.pego.music.domain.model.PlaylistPreview
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.ConcurrentHashMap

class YouTubeExtractorRepository(
    private val sourceConfigManager: AudioSourceConfigManager? = null
) {

    private data class CachedStreams(
        val downloadUrl: String,
        val fastStreamUrl: String,
        val candidateStreamUrls: List<String>,
        val relatedTracks: List<TrackItem>,
        val cachedAtMs: Long
    )

    private val streamCache = ConcurrentHashMap<String, CachedStreams>()
    private val resolvedFallbackCache = ConcurrentHashMap<String, Pair<ResolvedAudioStream, Long>>()

    suspend fun searchMusic(
        query: String,
        originalsOnly: Boolean = true
    ): List<TrackItem> = withContext(Dispatchers.IO) {
        val ytService = ServiceList.YouTube
        val musicExtractor = ytService.getSearchExtractor(query, listOf("music_songs"), "")
        musicExtractor.fetchPage()

        val rawItems = musicExtractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()

        val sourceItems = if (rawItems.isNotEmpty()) {
            rawItems
        } else {
            val generalExtractor = ytService.getSearchExtractor(query)
            generalExtractor.fetchPage()
            generalExtractor.initialPage.items.filterIsInstance<StreamInfoItem>()
        }

        val mapped = sourceItems.map { item ->
            val rawUploader = item.uploaderName.orEmpty()
            val isOfficialTopic = rawUploader.contains("- Topic", ignoreCase = true) ||
                rawUploader.contains("VEVO", ignoreCase = true)
            mapStreamInfoItem(item) to isOfficialTopic
        }

        val filtered = if (originalsOnly) {
            val onlyOriginals = mapped.filter { (track, _) ->
                TitleCleaner.isLikelyOriginalTrack(
                    rawTitle = track.title,
                    rawArtist = track.artist,
                    userQuery = query
                )
            }
            onlyOriginals.ifEmpty { mapped }
        } else {
            mapped
        }

        rankByQueryRelevance(query, filtered)
    }

    suspend fun getTrackInfo(videoUrl: String): TrackItem = withContext(Dispatchers.IO) {
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
        val rawTitle = info.name.orEmpty()
        val rawArtist = info.uploaderName.orEmpty()
        val (artist, cleanTitle) = TitleCleaner.extractArtistAndTrack(rawTitle, rawArtist)
        val bestThumb = pickBestThumbnail(info.thumbnails.maxByOrNull { it.width * it.height }?.url.orEmpty())
        val canonicalUrl = info.url ?: videoUrl

        cacheFromStreamInfo(canonicalUrl, info)

        TrackItem(
            id = extractVideoId(canonicalUrl),
            title = rawTitle,
            cleanTitle = cleanTitle,
            artist = artist,
            durationSeconds = info.duration,
            thumbnailUrl = bestThumb,
            sourceUrl = canonicalUrl
        )
    }

    /**
     * Resolves the highest-bitrate M4A audio URL (used by DownloadWorker).
     */
    suspend fun resolveBestM4aAudioUrl(videoUrl: String): String =
        resolveBestDownloadAudioWithHeaders(videoUrl).url

    /**
     * Resolves the highest-bitrate audio URL + exact User-Agent for downloading,
     * with automatic 4-layer anti-403 fallback.
     */
    suspend fun resolveBestDownloadAudioWithHeaders(
        videoUrl: String,
        artist: String = "",
        title: String = ""
    ): ResolvedAudioStream = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(videoUrl)
        val cached = streamCache[videoUrl]
        if (cached != null && System.currentTimeMillis() - cached.cachedAtMs < STREAM_CACHE_TTL_MS) {
            if (isStreamUrlReachable(cached.downloadUrl, OkHttpDownloader.USER_AGENT)) {
                return@withContext ResolvedAudioStream(
                    url = cached.downloadUrl,
                    userAgent = OkHttpDownloader.USER_AGENT,
                    sourceLabel = "NewPipe"
                )
            }
        }

        // Layer 1: Fresh NewPipeExtractor M4A
        val newPipeEntry = runCatching {
            val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
            cacheFromStreamInfo(videoUrl, info)
        }.getOrNull()

        if (newPipeEntry != null && isStreamUrlReachable(newPipeEntry.downloadUrl, OkHttpDownloader.USER_AGENT)) {
            return@withContext ResolvedAudioStream(
                url = newPipeEntry.downloadUrl,
                userAgent = OkHttpDownloader.USER_AGENT,
                sourceLabel = "NewPipe"
            )
        }

        // Layer 2: Direct InnerTube multi-client (prefer M4A for clean MP4 tagging)
        if (videoId.length == 11) {
            resolveViaInnerTubeClients(videoId, preferM4a = true)?.let { return@withContext it }
            // Layer 3: Daily-verified Piped / Invidious instances
            resolveViaExternalInstances(videoId, preferM4a = true)?.let { return@withContext it }
        }

        // Layer 4: Independent SoundCloud fallback
        if (title.isNotBlank() || artist.isNotBlank()) {
            resolveViaSoundCloud(artist, title)?.let { return@withContext it }
        }

        // Last resort: return NewPipe's URL even if probe was inconclusive
        newPipeEntry?.let {
            return@withContext ResolvedAudioStream(
                url = it.downloadUrl,
                userAgent = OkHttpDownloader.USER_AGENT,
                sourceLabel = "NewPipe"
            )
        }

        throw IllegalStateException("No se encontró ninguna fuente de audio disponible para $videoUrl")
    }

    /**
     * Resolves a lightweight, fast-buffering audio URL (96-160 kbps M4A/Opus preferred)
     * for instant streaming playback of non-downloaded songs.
     */
    suspend fun resolveFastStreamingAudioUrl(videoUrl: String): String =
        resolveStreamingAudioUrl(videoUrl = videoUrl, attempt = 0)

    suspend fun resolveStreamingAudioUrl(videoUrl: String, attempt: Int = 0): String =
        resolveStreamingAudioWithHeaders(videoUrl = videoUrl, attempt = attempt).url

    /**
     * 4-Layer self-healing stream resolver with exact per-source User-Agent headers:
     * - attempt == 0: Layer 1 fast path (cached or fresh NewPipe); falls through to Layers 2-4 if Layer 1 throws
     * - attempt == 1: Layer 1 alternate codec + Layer 2 InnerTube multi-client (ANDROID/IOS/ANDROID_VR/TV)
     * - attempt == 2: Purges cache, tries fresh Layer 2 InnerTube + Layer 3 daily-verified Piped & Invidious
     * - attempt >= 3: Layer 3 external instances + Layer 4 independent SoundCloud fallback
     */
    suspend fun resolveStreamingAudioWithHeaders(
        videoUrl: String,
        artist: String = "",
        title: String = "",
        attempt: Int = 0
    ): ResolvedAudioStream = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val videoId = extractVideoId(videoUrl)

        if (attempt == 0) {
            val cachedFallback = resolvedFallbackCache[videoUrl]
                ?.takeIf { now - it.second < STREAM_CACHE_TTL_MS }
            if (cachedFallback != null) {
                return@withContext cachedFallback.first
            }

            val cached = streamCache[videoUrl]?.takeIf { now - it.cachedAtMs < STREAM_CACHE_TTL_MS }
            if (cached != null) {
                return@withContext ResolvedAudioStream(
                    url = cached.fastStreamUrl,
                    userAgent = OkHttpDownloader.USER_AGENT,
                    sourceLabel = "NewPipe"
                )
            }

            // Fast Layer 1 extraction; if NewPipe itself fails, seamlessly escalate through Layers 2 -> 3 -> 4
            val fresh = runCatching {
                val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
                cacheFromStreamInfo(videoUrl, info)
            }.getOrNull()

            if (fresh != null) {
                return@withContext ResolvedAudioStream(
                    url = fresh.fastStreamUrl,
                    userAgent = OkHttpDownloader.USER_AGENT,
                    sourceLabel = "NewPipe"
                )
            }

            if (videoId.length == 11) {
                resolveViaInnerTubeClients(videoId, preferM4a = false)?.let {
                    resolvedFallbackCache[videoUrl] = it to now
                    return@withContext it
                }
                resolveViaExternalInstances(videoId, preferM4a = false)?.let {
                    resolvedFallbackCache[videoUrl] = it to now
                    return@withContext it
                }
            }
            if (title.isNotBlank() || artist.isNotBlank()) {
                resolveViaSoundCloud(artist, title)?.let {
                    resolvedFallbackCache[videoUrl] = it to now
                    return@withContext it
                }
            }
            throw IllegalStateException("No se pudo resolver audio para $videoUrl")
        }

        // Self-healing retry path (attempt >= 1): clear stale fallback cache first
        resolvedFallbackCache.remove(videoUrl)

        if (attempt == 1) {
            // Try Layer 2 InnerTube multi-client FIRST on 403/Source error (fastest & most reliable recovery)
            if (videoId.length == 11) {
                resolveViaInnerTubeClients(videoId, preferM4a = false)?.let {
                    resolvedFallbackCache[videoUrl] = it to now
                    return@withContext it
                }
            }

            // Try alternate cached NewPipe audio codecs (e.g., Opus vs M4A)
            val cached = streamCache[videoUrl]?.takeIf { now - it.cachedAtMs < STREAM_CACHE_TTL_MS }
            if (cached != null && cached.candidateStreamUrls.size > 1) {
                for (candidate in cached.candidateStreamUrls.drop(1)) {
                    if (isStreamUrlReachable(candidate, OkHttpDownloader.USER_AGENT)) {
                        return@withContext ResolvedAudioStream(
                            url = candidate,
                            userAgent = OkHttpDownloader.USER_AGENT,
                            sourceLabel = "NewPipe-Alt"
                        )
                    }
                }
            }
        }

        if (attempt == 2) {
            // Layer 3: Daily-verified Piped & Invidious instances
            if (videoId.length == 11) {
                resolveViaExternalInstances(videoId, preferM4a = false)?.let {
                    resolvedFallbackCache[videoUrl] = it to now
                    return@withContext it
                }
            }

            // Fresh NewPipe extraction with Range probe
            streamCache.remove(videoUrl)
            val fresh = runCatching {
                val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
                cacheFromStreamInfo(videoUrl, info)
            }.getOrNull()
            if (fresh != null) {
                for (candidate in fresh.candidateStreamUrls) {
                    if (isStreamUrlReachable(candidate, OkHttpDownloader.USER_AGENT)) {
                        return@withContext ResolvedAudioStream(
                            url = candidate,
                            userAgent = OkHttpDownloader.USER_AGENT,
                            sourceLabel = "NewPipe-Fresh"
                        )
                    }
                }
            }
        }

        // Attempt >= 3 (or fallback if attempt 1/2 couldn't find reachable stream):
        // Try Layer 4 independent SoundCloud first, then any remaining InnerTube / External instance
        if (title.isNotBlank() || artist.isNotBlank()) {
            resolveViaSoundCloud(artist, title)?.let {
                resolvedFallbackCache[videoUrl] = it to now
                return@withContext it
            }
        }
        if (videoId.length == 11) {
            resolveViaInnerTubeClients(videoId, preferM4a = false)?.let {
                resolvedFallbackCache[videoUrl] = it to now
                return@withContext it
            }
            resolveViaExternalInstances(videoId, preferM4a = false)?.let {
                resolvedFallbackCache[videoUrl] = it to now
                return@withContext it
            }
        }

        // Absolute last resort: fresh NewPipe fast URL
        streamCache.remove(videoUrl)
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
        val fresh = cacheFromStreamInfo(videoUrl, info)
        ResolvedAudioStream(
            url = fresh.fastStreamUrl,
            userAgent = OkHttpDownloader.USER_AGENT,
            sourceLabel = "NewPipe"
        )
    }

    fun invalidateStreamCache(videoUrl: String) {
        if (videoUrl.isNotBlank()) {
            streamCache.remove(videoUrl)
            resolvedFallbackCache.remove(videoUrl)
        }
    }

    /**
     * Layer 2: Direct InnerTube `/youtubei/v1/player` using daily-updated client configs
     * (ANDROID, IOS, ANDROID_VR, TVHTML5_SIMPLY_EMBEDDED_PLAYER) with exact matching User-Agent.
     */
    private fun resolveViaInnerTubeClients(
        videoId: String,
        preferM4a: Boolean
    ): ResolvedAudioStream? {
        val clients = sourceConfigManager?.orderedInnerTubeClients()
            ?: AudioSourceConfigManager.builtInFallbackConfig().innertubeClients
        val http = OkHttpDownloader.getInstance().client
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        for (cfg in clients.take(4)) {
            val healthKey = "it:${cfg.name}"
            if (sourceConfigManager?.isInCooldown(healthKey) == true) continue

            val clientJson = JSONObject().apply {
                put("clientName", cfg.clientName)
                put("clientVersion", cfg.clientVersion)
                put("hl", "en")
                put("gl", "US")
                cfg.deviceMake?.let { put("deviceMake", it) }
                cfg.deviceModel?.let { put("deviceModel", it) }
                cfg.osName?.let { put("osName", it) }
                cfg.osVersion?.let { put("osVersion", it) }
                cfg.androidSdkVersion?.let { put("androidSdkVersion", it) }
            }
            val contextJson = JSONObject().apply {
                put("client", clientJson)
                cfg.thirdPartyEmbedUrl?.let {
                    put("thirdParty", JSONObject().put("embedUrl", it))
                }
            }
            val payload = JSONObject().apply {
                put("context", contextJson)
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }.toString()

            val req = Request.Builder()
                .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
                .header("User-Agent", cfg.userAgent)
                .header("Content-Type", "application/json")
                .header("X-YouTube-Client-Name", cfg.clientId)
                .header("X-YouTube-Client-Version", cfg.clientVersion)
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            val resolvedUrl = runCatching {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use null
                    val root = JSONObject(body)
                    val streamingData = root.optJSONObject("streamingData") ?: return@use null
                    val candidates = extractAudioCandidatesFromFormats(streamingData, preferM4a)
                    candidates.firstOrNull { candidateUrl ->
                        isStreamUrlReachable(candidateUrl, cfg.userAgent)
                    }
                }
            }.getOrNull()

            if (!resolvedUrl.isNullOrBlank()) {
                sourceConfigManager?.recordSuccess(healthKey)
                return ResolvedAudioStream(
                    url = resolvedUrl,
                    userAgent = cfg.userAgent,
                    sourceLabel = "InnerTube-${cfg.name}"
                )
            } else {
                sourceConfigManager?.recordFailure(healthKey)
            }
        }
        return null
    }

    /**
     * Layer 3: Daily-verified Piped & Invidious instances ordered by runtime health + latency.
     */
    private fun resolveViaExternalInstances(
        videoId: String,
        preferM4a: Boolean
    ): ResolvedAudioStream? {
        val invidiousList = sourceConfigManager?.orderedInvidiousInstances()
            ?: AudioSourceConfigManager.builtInFallbackConfig().invidiousInstances
        val pipedList = sourceConfigManager?.orderedPipedInstances()
            ?: AudioSourceConfigManager.builtInFallbackConfig().pipedInstances

        // Interleave verified instances first (Invidious + Piped), cap at 4 total network probes for speed
        val orderedTasks = mutableListOf<Pair<String, ExternalInstanceConfig>>()
        invidiousList.filter { it.verified }.forEach { orderedTasks.add("inv" to it) }
        pipedList.filter { it.verified }.forEach { orderedTasks.add("piped" to it) }
        invidiousList.filter { !it.verified }.take(2).forEach { orderedTasks.add("inv" to it) }
        pipedList.filter { !it.verified }.take(2).forEach { orderedTasks.add("piped" to it) }

        val http = OkHttpDownloader.getInstance().client
        for ((kind, inst) in orderedTasks.take(4)) {
            val healthKey = "$kind:${inst.url}"
            if (sourceConfigManager?.isInCooldown(healthKey) == true) continue

            val url = if (kind == "inv") {
                resolveFromInvidiousInstance(http, inst.url, videoId, preferM4a)
            } else {
                resolveFromPipedInstance(http, inst.url, videoId, preferM4a)
            }

            if (!url.isNullOrBlank()) {
                sourceConfigManager?.recordSuccess(healthKey)
                return ResolvedAudioStream(
                    url = url,
                    userAgent = OkHttpDownloader.USER_AGENT,
                    sourceLabel = if (kind == "inv") "Invidious" else "Piped"
                )
            } else {
                sourceConfigManager?.recordFailure(healthKey)
            }
        }
        return null
    }

    private fun resolveFromInvidiousInstance(
        http: okhttp3.OkHttpClient,
        baseUrl: String,
        videoId: String,
        preferM4a: Boolean
    ): String? {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/videos/$videoId?fields=adaptiveFormats")
            .header("User-Agent", OkHttpDownloader.USER_AGENT)
            .get()
            .build()

        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val root = JSONObject(body)
                val formats = root.optJSONArray("adaptiveFormats") ?: return@use null
                val audioItems = mutableListOf<Triple<String, Boolean, Int>>()
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val type = f.optString("type", "")
                    if (!type.startsWith("audio/", ignoreCase = true)) continue
                    val rawUrl = f.optString("url", "").trim()
                    if (!rawUrl.startsWith("http")) continue
                    val isM4a = type.contains("mp4", ignoreCase = true) || type.contains("m4a", ignoreCase = true)
                    val bitrate = f.optString("bitrate", "0").toIntOrNull() ?: 0
                    audioItems.add(Triple(rawUrl, isM4a, bitrate))
                }
                val sorted = if (preferM4a) {
                    audioItems.sortedWith(compareByDescending<Triple<String, Boolean, Int>> { it.second }.thenByDescending { it.third })
                } else {
                    audioItems.sortedByDescending { it.third }
                }
                sorted.firstOrNull { isStreamUrlReachable(it.first, OkHttpDownloader.USER_AGENT) }?.first
            }
        }.getOrNull()
    }

    private fun resolveFromPipedInstance(
        http: okhttp3.OkHttpClient,
        baseUrl: String,
        videoId: String,
        preferM4a: Boolean
    ): String? {
        val req = Request.Builder()
            .url("$baseUrl/streams/$videoId")
            .header("User-Agent", OkHttpDownloader.USER_AGENT)
            .get()
            .build()

        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val root = JSONObject(body)
                val streams = root.optJSONArray("audioStreams") ?: return@use null
                val audioItems = mutableListOf<Triple<String, Boolean, Int>>()
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val rawUrl = s.optString("url", "").trim()
                    if (!rawUrl.startsWith("http")) continue
                    val mime = s.optString("mimeType", "")
                    val isM4a = mime.contains("mp4", ignoreCase = true) || mime.contains("m4a", ignoreCase = true)
                    val bitrate = s.optInt("bitrate", 0)
                    audioItems.add(Triple(rawUrl, isM4a, bitrate))
                }
                val sorted = if (preferM4a) {
                    audioItems.sortedWith(compareByDescending<Triple<String, Boolean, Int>> { it.second }.thenByDescending { it.third })
                } else {
                    audioItems.sortedByDescending { it.third }
                }
                sorted.firstOrNull { isStreamUrlReachable(it.first, OkHttpDownloader.USER_AGENT) }?.first
            }
        }.getOrNull()
    }

    /**
     * Layer 4: Completely independent audio platform (SoundCloud via NewPipeExtractor).
     */
    private fun resolveViaSoundCloud(artist: String, title: String): ResolvedAudioStream? {
        if (sourceConfigManager?.getConfig()?.soundcloudFallbackEnabled == false) return null
        val query = "$artist $title".trim()
        if (query.isBlank()) return null

        return runCatching {
            val scService = ServiceList.SoundCloud
            val search = scService.getSearchExtractor(query)
            search.fetchPage()
            val items = search.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .filter { it.duration in 45..720 }
                .take(4)

            val normQuery = TitleCleaner.normalizeForMatching(query)
            val bestItem = items.maxByOrNull { item ->
                TitleCleaner.tokenOverlapScore(normQuery, "${item.uploaderName} ${item.name}")
            } ?: return@runCatching null

            val overlap = TitleCleaner.tokenOverlapScore(normQuery, "${bestItem.uploaderName} ${bestItem.name}")
            if (overlap < 0.35) return@runCatching null

            val info = StreamInfo.getInfo(scService, bestItem.url)
            val audioUrl = info.audioStreams
                .filter { it.isUrl && it.content.startsWith("http") }
                .sortedByDescending { it.averageBitrate }
                .firstOrNull { isStreamUrlReachable(it.content, OkHttpDownloader.USER_AGENT) }
                ?.content ?: return@runCatching null

            ResolvedAudioStream(
                url = audioUrl,
                userAgent = OkHttpDownloader.USER_AGENT,
                sourceLabel = "SoundCloud"
            )
        }.getOrNull()
    }

    private fun extractAudioCandidatesFromFormats(
        streamingData: JSONObject,
        preferM4a: Boolean
    ): List<String> {
        val adaptive = streamingData.optJSONArray("adaptiveFormats")
        val items = mutableListOf<Triple<String, Boolean, Int>>()
        if (adaptive != null) {
            for (i in 0 until adaptive.length()) {
                val f = adaptive.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType", "")
                if (!mime.startsWith("audio/", ignoreCase = true)) continue
                val directUrl = f.optString("url", "").trim()
                if (!directUrl.startsWith("http")) continue
                val isM4a = mime.contains("mp4", ignoreCase = true) || mime.contains("m4a", ignoreCase = true)
                val bitrate = f.optInt("bitrate", 0)
                items.add(Triple(directUrl, isM4a, bitrate))
            }
        }
        val sorted = if (preferM4a) {
            items.sortedWith(compareByDescending<Triple<String, Boolean, Int>> { it.second }.thenByDescending { it.third })
        } else {
            // For streaming prefer 90-170 kbps M4A/Opus first, then highest bitrate
            items.sortedWith(
                compareByDescending<Triple<String, Boolean, Int>> { it.third in 90_000..175_000 }
                    .thenByDescending { it.second }
                    .thenByDescending { it.third }
            )
        }
        return sorted.map { it.first }.distinct()
    }

    private fun isStreamUrlReachable(
        url: String,
        userAgent: String = OkHttpDownloader.USER_AGENT
    ): Boolean {
        if (!url.startsWith("http")) return false
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Range", "bytes=0-1")
                .get()
                .build()
            OkHttpDownloader.getInstance().client.newCall(req).execute().use { resp ->
                resp.code == 200 || resp.code == 206
            }
        }.getOrDefault(false)
    }

    suspend fun getRelatedTracks(videoUrl: String): List<TrackItem> = withContext(Dispatchers.IO) {
        val cached = streamCache[videoUrl]
        if (cached != null && System.currentTimeMillis() - cached.cachedAtMs < STREAM_CACHE_TTL_MS) {
            return@withContext cached.relatedTracks
        }
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
        cacheFromStreamInfo(videoUrl, info).relatedTracks
    }

    suspend fun prefetchStreamUrl(videoUrl: String) {
        if (videoUrl.isBlank()) return
        val cached = streamCache[videoUrl]
        if (cached != null && System.currentTimeMillis() - cached.cachedAtMs < STREAM_CACHE_TTL_MS) {
            return
        }
        runCatching { resolveFastStreamingAudioUrl(videoUrl) }
    }

    suspend fun extractPlaylist(playlistUrl: String, maxTracks: Int = 200): PlaylistPreview =
        withContext(Dispatchers.IO) {
            val ytService = ServiceList.YouTube
            val info = PlaylistInfo.getInfo(ytService, playlistUrl)

            val collected = mutableListOf<StreamInfoItem>()
            collected.addAll(info.relatedItems.filterIsInstance<StreamInfoItem>())

            var nextPage = info.nextPage
            while (nextPage != null && collected.size < maxTracks) {
                val page = PlaylistInfo.getMoreItems(ytService, playlistUrl, nextPage)
                collected.addAll(page.items.filterIsInstance<StreamInfoItem>())
                nextPage = page.nextPage
            }

            val tracks = collected.take(maxTracks).map { mapStreamInfoItem(it) }
            val thumb = pickBestThumbnail(
                info.thumbnails.maxByOrNull { it.width * it.height }?.url
                    ?: tracks.firstOrNull()?.thumbnailUrl.orEmpty()
            )

            PlaylistPreview(
                id = info.id.orEmpty().ifBlank { playlistUrl.hashCode().toString() },
                title = info.name.orEmpty().ifBlank { "Playlist de YouTube" },
                author = TitleCleaner.cleanArtist(info.uploaderName.orEmpty()),
                thumbnailUrl = thumb,
                sourceUrl = playlistUrl,
                tracks = tracks
            )
        }

    private fun cacheFromStreamInfo(videoUrl: String, info: StreamInfo): CachedStreams {
        val candidates = buildOrderedStreamingUrls(info)
        val downloadUrl = selectBestM4aUrl(info.audioStreams)
            ?: candidates.firstOrNull()
            ?: throw IllegalStateException("No se encontraron streams de audio para $videoUrl")
        val fastUrl = candidates.firstOrNull() ?: downloadUrl
        val related = info.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .filter { it.duration in 45..600 }
            .map { mapStreamInfoItem(it) }

        val entry = CachedStreams(
            downloadUrl = downloadUrl,
            fastStreamUrl = fastUrl,
            candidateStreamUrls = candidates.ifEmpty { listOf(fastUrl) },
            relatedTracks = related,
            cachedAtMs = System.currentTimeMillis()
        )
        streamCache[videoUrl] = entry
        info.url?.let { streamCache[it] = entry }
        return entry
    }

    private fun buildOrderedStreamingUrls(info: StreamInfo): List<String> {
        val directAudio = info.audioStreams
            .filter { it.isUrl && it.content.startsWith("http") }

        val ordered = mutableListOf<String>()
        // 1. Balanced M4A (90-165 kbps)
        directAudio
            .filter { it.format == MediaFormat.M4A && it.averageBitrate in 90..165 }
            .sortedByDescending { it.averageBitrate }
            .forEach { ordered.add(it.content) }
        // 2. Balanced WebM / Opus (90-165 kbps) — great fallback if M4A itag returns 403
        directAudio
            .filter { it.format != MediaFormat.M4A && it.averageBitrate in 90..165 }
            .sortedByDescending { it.averageBitrate }
            .forEach { ordered.add(it.content) }
        // 3. Remaining direct M4A streams
        directAudio
            .filter { it.format == MediaFormat.M4A }
            .sortedByDescending { it.averageBitrate }
            .forEach { ordered.add(it.content) }
        // 4. Remaining direct audio streams
        directAudio
            .sortedByDescending { it.averageBitrate }
            .forEach { ordered.add(it.content) }
        // 5. Progressive muxed video+audio fallback as last resort
        info.videoStreams
            .filter { it.isUrl && it.content.startsWith("http") }
            .sortedBy { it.height }
            .forEach { ordered.add(it.content) }

        return ordered.distinct()
    }

    private fun selectBestM4aUrl(audioStreams: List<AudioStream>): String? {
        val directStreams = audioStreams.filter { it.isUrl && it.content.startsWith("http") }
        val pool = directStreams.ifEmpty { audioStreams.filter { it.content.startsWith("http") } }
        return pool
            .filter { it.format == MediaFormat.M4A }
            .maxByOrNull { it.averageBitrate }
            ?.content
            ?: pool.maxByOrNull { it.averageBitrate }?.content
    }

    private fun rankByQueryRelevance(
        query: String,
        items: List<Pair<TrackItem, Boolean>>
    ): List<TrackItem> {
        val normalizedQuery = TitleCleaner.normalizeForMatching(query)
        if (normalizedQuery.isBlank()) return items.map { it.first }

        return items
            .mapIndexed { originalIndex, (track, isOfficialTopic) ->
                val combined = "${track.cleanTitle} ${track.artist} ${track.title}"
                val overlap = TitleCleaner.tokenOverlapScore(normalizedQuery, combined)
                val exactPhraseBonus =
                    if (TitleCleaner.normalizeForMatching(combined).contains(normalizedQuery)) 0.35 else 0.0
                val officialBonus = if (isOfficialTopic) 0.15 else 0.0
                val score = overlap + exactPhraseBonus + officialBonus
                Triple(track, score, originalIndex)
            }
            .sortedWith(
                compareByDescending<Triple<TrackItem, Double, Int>> { (it.second * 10).toInt() }
                    .thenBy { it.third }
            )
            .map { it.first }
    }

    private fun mapStreamInfoItem(item: StreamInfoItem): TrackItem {
        val rawTitle = item.name.orEmpty()
        val rawArtist = item.uploaderName.orEmpty()
        val (artist, cleanTitle) = TitleCleaner.extractArtistAndTrack(rawTitle, rawArtist)
        val rawThumb = item.thumbnails.maxByOrNull { it.width * it.height }?.url.orEmpty()
        val thumb = pickBestThumbnail(rawThumb)
        val url = item.url.orEmpty()

        return TrackItem(
            id = extractVideoId(url),
            title = rawTitle,
            cleanTitle = cleanTitle,
            artist = artist,
            durationSeconds = item.duration,
            thumbnailUrl = thumb,
            sourceUrl = url
        )
    }

    private fun pickBestThumbnail(url: String): String {
        if (url.contains("lh3.googleusercontent.com") || url.contains("yt3.ggpht.com")) {
            return url.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")
        }
        return url
    }

    private fun extractVideoId(url: String): String {
        val vRegex = Regex("""[?&]v=([a-zA-Z0-9_-]{6,})""")
        vRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        val shortRegex = Regex("""youtu\.be/([a-zA-Z0-9_-]{6,})""")
        shortRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        return url.hashCode().toString()
    }

    companion object {
        private const val STREAM_CACHE_TTL_MS = 15 * 60 * 1000L
    }
}
