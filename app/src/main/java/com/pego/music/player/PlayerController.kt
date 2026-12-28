package com.pego.music.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.pego.music.data.extractor.YouTubeExtractorRepository
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

data class PlaybackUiState(
    val currentTrack: TrackItem? = null,
    val queue: List<TrackItem> = emptyList(),
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val errorMessage: String? = null
)

class PlayerController(
    private val context: Context,
    private val extractorRepo: YouTubeExtractorRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    var onTrackTransition: ((TrackItem) -> Unit)? = null

    private var mediaController: MediaController? = null
    private val controllerDeferred = CompletableDeferred<MediaController>()
    private var originalQueue: List<TrackItem> = emptyList()
    private var currentQueue: List<TrackItem> = emptyList()
    private var trackById: Map<String, TrackItem> = emptyMap()
    private var shuffleEnabled: Boolean = false
    private var playJob: Job? = null
    private var prefetchJob: Job? = null
    private val trackRetryAttempts = mutableMapOf<String, Int>()

    init {
        connectController()
        startProgressTicker()
    }

    private suspend fun awaitController(): MediaController? {
        return mediaController ?: runCatching { controllerDeferred.await() }.getOrNull()
    }

    private fun connectController() {
        scope.launch {
            runCatching {
                val token = SessionToken(
                    context,
                    ComponentName(context, PegoPlaybackService::class.java)
                )
                val controller = MediaController.Builder(context, token).buildAsync().await()
                mediaController = controller
                controllerDeferred.complete(controller)

                // Sync if service was already playing in background; keep ExoPlayer timeline linear
                // because PlayerController manages Spotify-style full-playlist shuffle directly.
                controller.shuffleModeEnabled = false
                _uiState.update {
                    it.copy(
                        isPlaying = controller.isPlaying,
                        shuffleEnabled = shuffleEnabled,
                        repeatMode = mapExoRepeatMode(controller.repeatMode),
                        durationMs = controller.duration.coerceAtLeast(it.durationMs)
                    )
                }

                controller.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _uiState.update { it.copy(isPlaying = isPlaying) }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            _uiState.value.currentTrack?.id?.let { trackRetryAttempts.remove(it) }
                        }
                        _uiState.update {
                            it.copy(
                                isBuffering = playbackState == Player.STATE_BUFFERING,
                                durationMs = controller.duration.coerceAtLeast(0L)
                            )
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val id = mediaItem?.mediaId ?: return
                        val matchedTrack = trackById[id] ?: return
                        _uiState.update {
                            it.copy(
                                currentTrack = matchedTrack,
                                queue = currentQueue,
                                positionMs = 0L,
                                durationMs = controller.duration.takeIf { d -> d > 0L }
                                    ?: (matchedTrack.durationSeconds * 1000L),
                                errorMessage = null
                            )
                        }
                        onTrackTransition?.invoke(matchedTrack)
                        prefetchUpcomingTracks(controller.currentMediaItemIndex)
                    }

                    override fun onRepeatModeChanged(repeatMode: Int) {
                        _uiState.update { it.copy(repeatMode = mapExoRepeatMode(repeatMode)) }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val failedTrack = _uiState.value.currentTrack
                        val currentIndex = controller.currentMediaItemIndex
                        if (
                            failedTrack != null &&
                            currentIndex in 0 until controller.mediaItemCount
                        ) {
                            val nextAttempt = (trackRetryAttempts[failedTrack.id] ?: 0) + 1
                            if (nextAttempt <= 3) {
                                trackRetryAttempts[failedTrack.id] = nextAttempt
                                if (failedTrack.sourceUrl.isNotBlank()) {
                                    extractorRepo.invalidateStreamCache(failedTrack.sourceUrl)
                                }
                                val retryItem = buildRetryMediaItem(failedTrack, nextAttempt)
                                _uiState.update {
                                    it.copy(
                                        isBuffering = true,
                                        errorMessage = null
                                    )
                                }
                                controller.replaceMediaItem(currentIndex, retryItem)
                                controller.seekTo(currentIndex, 0L)
                                controller.prepare()
                                controller.play()
                                return
                            }
                        }

                        _uiState.update {
                            it.copy(
                                isBuffering = false,
                                isPlaying = false,
                                errorMessage = "No se pudo reproducir esta canción. Intenta de nuevo."
                            )
                        }
                    }
                })
            }
        }
    }

    private fun startProgressTicker() {
        scope.launch {
            while (true) {
                val controller = mediaController
                if (controller != null && controller.isPlaying) {
                    val pos = controller.currentPosition.coerceAtLeast(0L)
                    val dur = controller.duration.coerceAtLeast(_uiState.value.durationMs)
                    _uiState.update {
                        if (it.positionMs == pos && it.durationMs == dur) it
                        else it.copy(positionMs = pos, durationMs = dur)
                    }
                }
                delay(500L)
            }
        }
    }

    fun playTrack(track: TrackItem, queue: List<TrackItem> = listOf(track)) {
        trackRetryAttempts.remove(track.id)
        val effectiveOriginal = if (queue.any { it.id == track.id }) queue else listOf(track) + queue
        val controller = mediaController

        // Fast path in Sequential mode: switching songs inside the already-loaded queue
        if (
            !shuffleEnabled &&
            controller != null &&
            controller.mediaItemCount == effectiveOriginal.size &&
            currentQueue.size == effectiveOriginal.size &&
            currentQueue.indices.all { idx -> currentQueue[idx].id == effectiveOriginal[idx].id }
        ) {
            playJob?.cancel()
            prefetchJob?.cancel()

            val startIndex = effectiveOriginal.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
            val previousAtTarget = currentQueue[startIndex]
            originalQueue = effectiveOriginal
            currentQueue = effectiveOriginal
            trackById = effectiveOriginal.associateBy { it.id }

            if (
                previousAtTarget.localUri != track.localUri ||
                previousAtTarget.localFilePath != track.localFilePath
            ) {
                controller.replaceMediaItem(startIndex, buildMediaItemForTrack(track))
            }

            controller.shuffleModeEnabled = false
            controller.seekTo(startIndex, 0L)
            controller.play()
            _uiState.update {
                it.copy(
                    currentTrack = track,
                    queue = currentQueue,
                    isBuffering = !track.isDownloaded,
                    positionMs = 0L,
                    durationMs = track.durationSeconds * 1000L,
                    errorMessage = null
                )
            }
            prefetchUpcomingTracks(startIndex)
            return
        }

        // Spotify-style shuffle: put selected track first (index 0) and shuffle ALL remaining N-1 tracks after it
        // so the entire playlist plays through without stopping early.
        originalQueue = effectiveOriginal
        val activeQueue = if (shuffleEnabled && effectiveOriginal.size > 1) {
            listOf(track) + effectiveOriginal.filter { it.id != track.id }.shuffled()
        } else {
            effectiveOriginal
        }
        val startIndex = if (shuffleEnabled && effectiveOriginal.size > 1) {
            0
        } else {
            activeQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        }

        currentQueue = activeQueue
        trackById = activeQueue.associateBy { it.id }

        playJob?.cancel()
        prefetchJob?.cancel()

        playJob = scope.launch {
            _uiState.update {
                it.copy(
                    currentTrack = track,
                    queue = activeQueue,
                    isBuffering = !track.isDownloaded,
                    positionMs = 0L,
                    durationMs = track.durationSeconds * 1000L,
                    errorMessage = null
                )
            }

            try {
                val activeController = awaitController() ?: return@launch

                // Send the full playlist atomically to MediaSession so the device notification,
                // lock screen, and Bluetooth always receive the complete queue & Next/Previous actions.
                val mediaItems = if (activeQueue.size > 1) {
                    withContext(Dispatchers.Default) {
                        activeQueue.map { buildMediaItemForTrack(it) }
                    }
                } else {
                    listOf(buildMediaItemForTrack(track))
                }

                activeController.shuffleModeEnabled = false
                activeController.setMediaItems(mediaItems, startIndex, 0L)
                activeController.prepare()
                activeController.play()

                prefetchUpcomingTracks(startIndex)
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isBuffering = false,
                        errorMessage = e.message ?: "No se pudo reproducir la canción"
                    )
                }
            }
        }
    }

    /**
     * Jumps directly to [track] inside the active queue WITHOUT rebuilding or reshuffling.
     */
    fun playFromActiveQueue(track: TrackItem) {
        val controller = mediaController
        if (controller != null && controller.mediaItemCount > 0) {
            for (idx in 0 until controller.mediaItemCount) {
                if (controller.getMediaItemAt(idx).mediaId == track.id) {
                    trackRetryAttempts.remove(track.id)
                    controller.seekTo(idx, 0L)
                    controller.play()
                    _uiState.update {
                        it.copy(
                            currentTrack = track,
                            queue = currentQueue,
                            positionMs = 0L,
                            durationMs = track.durationSeconds * 1000L,
                            errorMessage = null
                        )
                    }
                    prefetchUpcomingTracks(idx)
                    return
                }
            }
        }
        playTrack(track, originalQueue.ifEmpty { listOf(track) })
    }

    fun setShuffleEnabled(enabled: Boolean) {
        if (shuffleEnabled != enabled) {
            toggleShuffle()
        }
    }

    /**
     * Appends generated radio/recommended tracks right behind the currently playing track
     * WITHOUT interrupting playback (used by Voice Assistant "play X first and generate playlist").
     */
    fun appendTracksToActiveQueue(extraTracks: List<TrackItem>) {
        if (extraTracks.isEmpty()) return
        val existingIds = currentQueue.map { it.id }.toHashSet()
        val toAdd = extraTracks.filter { it.id !in existingIds }
        if (toAdd.isEmpty()) return

        originalQueue = originalQueue + toAdd
        val orderedToAdd = if (shuffleEnabled) toAdd.shuffled() else toAdd
        currentQueue = currentQueue + orderedToAdd
        trackById = currentQueue.associateBy { it.id }

        _uiState.update { it.copy(queue = currentQueue) }

        val controller = mediaController ?: return
        scope.launch {
            val mediaItems = withContext(Dispatchers.Default) {
                orderedToAdd.map { buildMediaItemForTrack(it) }
            }
            controller.addMediaItems(mediaItems)
            prefetchUpcomingTracks(controller.currentMediaItemIndex)
        }
    }

    fun toggleShuffle() {
        val nextShuffle = !shuffleEnabled
        shuffleEnabled = nextShuffle
        _uiState.update { it.copy(shuffleEnabled = nextShuffle) }

        val controller = mediaController ?: return
        val current = _uiState.value.currentTrack ?: return
        if (originalQueue.size <= 1 || controller.mediaItemCount == 0) return

        scope.launch {
            controller.shuffleModeEnabled = false
            val currentIdx = (0 until controller.mediaItemCount)
                .firstOrNull { controller.getMediaItemAt(it).mediaId == current.id }
                ?: controller.currentMediaItemIndex
            if (currentIdx !in 0 until controller.mediaItemCount) return@launch

            if (nextShuffle) {
                // Keep currently playing track seamlessly at index 0, shuffle ALL N-1 other tracks after it
                val upcoming = originalQueue.filter { it.id != current.id }.shuffled()
                val newQueue = listOf(current) + upcoming
                val upcomingItems = withContext(Dispatchers.Default) {
                    upcoming.map { buildMediaItemForTrack(it) }
                }

                currentQueue = newQueue
                trackById = newQueue.associateBy { it.id }

                if (currentIdx > 0) {
                    controller.removeMediaItems(0, currentIdx)
                }
                if (controller.mediaItemCount > 1) {
                    controller.removeMediaItems(1, controller.mediaItemCount)
                }
                if (upcomingItems.isNotEmpty()) {
                    controller.addMediaItems(1, upcomingItems)
                }
                _uiState.update { it.copy(shuffleEnabled = true, queue = newQueue) }
                prefetchUpcomingTracks(0)
            } else {
                // Restore full sequential order seamlessly around the currently playing track
                val origIdx = originalQueue.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
                val before = originalQueue.subList(0, origIdx)
                val after = if (origIdx + 1 < originalQueue.size) {
                    originalQueue.subList(origIdx + 1, originalQueue.size)
                } else {
                    emptyList()
                }
                val (beforeItems, afterItems) = withContext(Dispatchers.Default) {
                    before.map { buildMediaItemForTrack(it) } to after.map { buildMediaItemForTrack(it) }
                }

                currentQueue = originalQueue
                trackById = originalQueue.associateBy { it.id }

                if (currentIdx > 0) {
                    controller.removeMediaItems(0, currentIdx)
                }
                if (controller.mediaItemCount > 1) {
                    controller.removeMediaItems(1, controller.mediaItemCount)
                }
                if (beforeItems.isNotEmpty()) {
                    controller.addMediaItems(0, beforeItems)
                }
                if (afterItems.isNotEmpty()) {
                    controller.addMediaItems(afterItems)
                }
                _uiState.update { it.copy(shuffleEnabled = false, queue = originalQueue) }
                prefetchUpcomingTracks(origIdx)
            }
        }
    }

    fun cycleRepeatMode() {
        val controller = mediaController ?: return
        val nextExo = when (controller.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        controller.repeatMode = nextExo
        _uiState.update { it.copy(repeatMode = mapExoRepeatMode(nextExo)) }
    }

    fun setRepeatMode(mode: RepeatMode) {
        val exoMode = when (mode) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        }
        mediaController?.repeatMode = exoMode
        _uiState.update { it.copy(repeatMode = mode) }
    }

    fun playNext() {
        val controller = mediaController ?: return
        controller.seekToNext()
    }

    fun playPrevious() {
        val controller = mediaController ?: return
        controller.seekToPrevious()
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) controller.pause() else controller.play()
    }

    fun pause() {
        mediaController?.pause()
    }

    fun resume() {
        mediaController?.play()
    }

    /**
     * Updates UI queue & current track while casting remotely (DLNA) without playing local audio.
     */
    fun selectTrackForRemoteCast(track: TrackItem, queue: List<TrackItem> = listOf(track)) {
        val effectiveOriginal = if (queue.any { it.id == track.id }) queue else listOf(track) + queue
        originalQueue = effectiveOriginal
        val activeQueue = if (shuffleEnabled && effectiveOriginal.size > 1) {
            listOf(track) + effectiveOriginal.filter { it.id != track.id }.shuffled()
        } else {
            effectiveOriginal
        }
        currentQueue = activeQueue
        trackById = activeQueue.associateBy { it.id }
        mediaController?.pause()
        _uiState.update {
            it.copy(
                currentTrack = track,
                queue = activeQueue,
                isPlaying = false,
                isBuffering = false,
                positionMs = 0L,
                durationMs = track.durationSeconds * 1000L,
                errorMessage = null
            )
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
        _uiState.update { it.copy(positionMs = positionMs) }
    }

    fun refreshTrackMetadata(updatedTrack: TrackItem, replayAudio: Boolean = false) {
        originalQueue = originalQueue.map { if (it.id == updatedTrack.id) updatedTrack else it }
        currentQueue = currentQueue.map { if (it.id == updatedTrack.id) updatedTrack else it }
        trackById = currentQueue.associateBy { it.id }

        val controller = mediaController
        val idx = currentQueue.indexOfFirst { it.id == updatedTrack.id }
        if (controller != null && idx >= 0 && idx < controller.mediaItemCount) {
            scope.launch {
                val updatedItem = withContext(Dispatchers.IO) { buildMediaItemForTrack(updatedTrack) }
                if (replayAudio && _uiState.value.currentTrack?.id == updatedTrack.id) {
                    controller.replaceMediaItem(idx, updatedItem)
                    controller.seekTo(idx, 0L)
                    controller.play()
                } else {
                    controller.replaceMediaItem(idx, updatedItem)
                }
            }
        }

        if (_uiState.value.currentTrack?.id == updatedTrack.id) {
            _uiState.update {
                it.copy(
                    currentTrack = updatedTrack,
                    queue = currentQueue,
                    durationMs = if (replayAudio) updatedTrack.durationSeconds * 1000L else it.durationMs
                )
            }
        }
    }

    fun replaceResolvedTrack(oldId: String, resolvedTrack: TrackItem) {
        originalQueue = originalQueue.map { if (it.id == oldId) resolvedTrack else it }
        currentQueue = currentQueue.map { if (it.id == oldId) resolvedTrack else it }
        trackById = currentQueue.associateBy { it.id }
        if (_uiState.value.currentTrack?.id == oldId) {
            _uiState.update { it.copy(currentTrack = resolvedTrack, queue = currentQueue) }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    private fun prefetchUpcomingTracks(currentIndex: Int) {
        if (currentQueue.isEmpty()) return
        val upcoming = listOf(currentIndex + 1, currentIndex + 2)
            .filter { it in currentQueue.indices }
            .map { currentQueue[it] }
            .filter { it.localUri.isNullOrBlank() && it.localFilePath.isNullOrBlank() }

        if (upcoming.isEmpty()) return

        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            coroutineScope {
                upcoming.map { nextTrack ->
                    async {
                        if (nextTrack.sourceUrl.isNotBlank()) {
                            extractorRepo.prefetchStreamUrl(nextTrack.sourceUrl)
                        } else {
                            runCatching {
                                val found = extractorRepo.searchMusic(
                                    "${nextTrack.artist} ${nextTrack.cleanTitle}",
                                    originalsOnly = true
                                ).firstOrNull()
                                if (found != null) {
                                    extractorRepo.prefetchStreamUrl(found.sourceUrl)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun buildRetryMediaItem(track: TrackItem, retryAttempt: Int): MediaItem {
        val retryUri = Uri.Builder()
            .scheme(PegoPlaybackService.SCHEME_PEGO)
            .authority("resolve")
            .appendQueryParameter("sourceUrl", track.sourceUrl)
            .appendQueryParameter("artist", track.artist)
            .appendQueryParameter("title", track.cleanTitle.ifBlank { track.title })
            .appendQueryParameter("retry", retryAttempt.toString())
            .build()

        val metadata = MediaMetadata.Builder()
            .setTitle(track.cleanTitle.ifBlank { track.title })
            .setArtist(track.artist)
            .setAlbumTitle(track.album.ifBlank { null })
            .setArtworkUri(track.bestCoverUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()

        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(retryUri)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(retryUri)
                    .build()
            )
            .setMediaMetadata(metadata)
            .build()
    }

    private fun buildMediaItemForTrack(track: TrackItem): MediaItem {
        val uri = resolveMediaUri(track)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.cleanTitle.ifBlank { track.title })
            .setArtist(track.artist)
            .setAlbumTitle(track.album.ifBlank { null })
            .setArtworkUri(track.bestCoverUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()

        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(uri)
            .setRequestMetadata(
                MediaItem.RequestMetadata.Builder()
                    .setMediaUri(uri)
                    .build()
            )
            .setMediaMetadata(metadata)
            .build()
    }

    private fun resolveMediaUri(track: TrackItem): Uri {
        track.localUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
            val parsed = Uri.parse(uriStr)
            when (parsed.scheme) {
                // Trust persisted MediaStore content URIs without slow synchronous Binder openAssetFileDescriptor checks
                "content" -> return parsed
                "file" -> if (parsed.path?.let { java.io.File(it).let { f -> f.exists() && f.length() > 0L } } == true) {
                    return parsed
                }
            }
        }
        track.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
            val file = java.io.File(path)
            if (file.exists() && file.length() > 0L) return Uri.fromFile(file)
        }
        return Uri.Builder()
            .scheme(PegoPlaybackService.SCHEME_PEGO)
            .authority("resolve")
            .appendQueryParameter("sourceUrl", track.sourceUrl)
            .appendQueryParameter("artist", track.artist)
            .appendQueryParameter("title", track.cleanTitle.ifBlank { track.title })
            .build()
    }

    private fun mapExoRepeatMode(exoMode: Int): RepeatMode {
        return when (exoMode) {
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            else -> RepeatMode.OFF
        }
    }
}
