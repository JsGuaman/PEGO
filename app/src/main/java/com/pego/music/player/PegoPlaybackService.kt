package com.pego.music.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.pego.music.MainActivity
import com.pego.music.PegoApp
import com.pego.music.core.network.OkHttpDownloader
import com.pego.music.domain.model.DownloadStatus
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors

/**
 * Background Media3 [MediaLibraryService] supporting:
 * - Full playback queue on notification, lock screen, floating top window, and Bluetooth AVRCP
 * - Google Assistant / Gemini / Android Auto voice search (`onAddMediaItems` searchQuery,
 *   `onSearch`, `onGetSearchResult`) and browsable playlists/downloads (`onGetLibraryRoot`, `onGetChildren`)
 * - Multi-attempt self-healing YouTube stream resolution + custom [PegoBitmapLoader]
 */
class PegoPlaybackService : MediaLibraryService(), MediaLibraryService.MediaLibrarySession.Callback {

    private var mediaLibrarySession: MediaLibrarySession? = null
    private val asyncExecutor = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2))

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build())

        val extractorRepo = (application as PegoApp).container.extractorRepo

        val httpFactory = OkHttpDataSource.Factory(OkHttpDownloader.getInstance().client)
            .setDefaultRequestProperties(mapOf("User-Agent" to OkHttpDownloader.USER_AGENT))

        val cachedHttpFactory = CacheDataSource.Factory()
            .setCache(PegoMediaCache.getInstance(this))
            .setUpstreamDataSourceFactory(httpFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val baseDataSourceFactory = DefaultDataSource.Factory(this, cachedHttpFactory)

        val resolvingFactory = ResolvingDataSource.Factory(baseDataSourceFactory) { dataSpec: DataSpec ->
            val uri = dataSpec.uri
            if (uri.scheme == SCHEME_PEGO) {
                val sourceUrl = uri.getQueryParameter("sourceUrl").orEmpty()
                val artist = uri.getQueryParameter("artist").orEmpty()
                val title = uri.getQueryParameter("title").orEmpty()
                val retry = uri.getQueryParameter("retry")?.toIntOrNull() ?: 0

                val resolvedStream = runBlocking(Dispatchers.IO) {
                    val primaryUrl = if (sourceUrl.isNotBlank() && retry < 3) {
                        sourceUrl
                    } else {
                        val searchResults = extractorRepo.searchMusic("$artist $title", originalsOnly = true)
                        val pickIndex = if (retry >= 3 && searchResults.size > 1) 1 else 0
                        searchResults.getOrNull(pickIndex)?.sourceUrl
                            ?: searchResults.firstOrNull()?.sourceUrl
                            ?: sourceUrl.takeIf { it.isNotBlank() }
                            ?: throw IllegalStateException("No se encontró audio para $title")
                    }

                    val primaryAttempt = runCatching {
                        extractorRepo.resolveStreamingAudioWithHeaders(
                            videoUrl = primaryUrl,
                            artist = artist,
                            title = title,
                            attempt = retry
                        )
                    }.getOrNull()

                    if (primaryAttempt != null && primaryAttempt.url.isNotBlank()) {
                        primaryAttempt
                    } else {
                        val altResults = extractorRepo.searchMusic("$artist $title", originalsOnly = false)
                        val altUrl = altResults.firstOrNull { it.sourceUrl != primaryUrl }?.sourceUrl
                            ?: altResults.firstOrNull()?.sourceUrl
                            ?: throw IllegalStateException("No se encontró audio alternativo para $title")
                        extractorRepo.resolveStreamingAudioWithHeaders(
                            videoUrl = altUrl,
                            artist = artist,
                            title = title,
                            attempt = 2
                        )
                    }
                }
                var updatedSpec = dataSpec
                    .withUri(Uri.parse(resolvedStream.url))
                    .withAdditionalHeaders(mapOf("User-Agent" to resolvedStream.userAgent))
                if (retry > 0) {
                    updatedSpec = updatedSpec.buildUpon()
                        .setKey("retry_${retry}_${resolvedStream.url.hashCode()}")
                        .build()
                }
                updatedSpec
            } else {
                dataSpec
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 35_000,
                /* bufferForPlaybackMs = */ 350,
                /* bufferForPlaybackAfterRebufferMs = */ 1_200
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(resolvingFactory))
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        val sessionPlayer = object : ForwardingPlayer(exoPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                val base = super.getAvailableCommands()
                return if (mediaItemCount > 1) {
                    base.buildUpon()
                        .add(COMMAND_SEEK_TO_NEXT)
                        .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        .add(COMMAND_SEEK_TO_PREVIOUS)
                        .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        .add(COMMAND_GET_TIMELINE)
                        .build()
                } else {
                    base
                }
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return if (
                    mediaItemCount > 1 &&
                    command in setOf(
                        COMMAND_SEEK_TO_NEXT,
                        COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        COMMAND_SEEK_TO_PREVIOUS,
                        COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        COMMAND_GET_TIMELINE
                    )
                ) {
                    true
                } else {
                    super.isCommandAvailable(command)
                }
            }

            override fun seekToNext() {
                if (hasNextMediaItem()) {
                    super.seekToNext()
                } else if (mediaItemCount > 1) {
                    val firstIdx = currentTimeline.getFirstWindowIndex(shuffleModeEnabled)
                    seekTo(if (firstIdx != C.INDEX_UNSET) firstIdx else 0, 0L)
                } else {
                    super.seekToNext()
                }
            }

            override fun seekToNextMediaItem() {
                seekToNext()
            }

            override fun seekToPrevious() {
                if (currentPosition > maxSeekToPreviousPosition) {
                    seekTo(0L)
                } else if (hasPreviousMediaItem()) {
                    super.seekToPrevious()
                } else if (mediaItemCount > 1) {
                    val lastIdx = currentTimeline.getLastWindowIndex(shuffleModeEnabled)
                    seekTo(if (lastIdx != C.INDEX_UNSET) lastIdx else mediaItemCount - 1, 0L)
                } else {
                    super.seekToPrevious()
                }
            }

            override fun seekToPreviousMediaItem() {
                if (hasPreviousMediaItem()) {
                    super.seekToPreviousMediaItem()
                } else if (mediaItemCount > 1) {
                    val lastIdx = currentTimeline.getLastWindowIndex(shuffleModeEnabled)
                    seekTo(if (lastIdx != C.INDEX_UNSET) lastIdx else mediaItemCount - 1, 0L)
                } else {
                    super.seekToPreviousMediaItem()
                }
            }
        }

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, sessionPlayer, this)
            .setSessionActivity(sessionActivityIntent)
            .setBitmapLoader(PegoBitmapLoader(this))
            .build()
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val root = MediaItem.Builder()
            .setMediaId(MEDIA_ID_ROOT)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("PEGO")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()
        return Futures.immediateFuture(LibraryResult.ofItem(root, params))
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return asyncExecutor.submit<LibraryResult<ImmutableList<MediaItem>>> {
            val dao = (application as PegoApp).container.database.pegoDao()
            val items: List<MediaItem> = runBlocking(Dispatchers.IO) {
                when {
                    parentId == MEDIA_ID_ROOT -> listOf(
                        browsableFolder(MEDIA_ID_PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                        browsableFolder(MEDIA_ID_DOWNLOADS, "Descargas", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    )
                    parentId == MEDIA_ID_PLAYLISTS -> dao.getPlaylistsWithTracksOnce().map { pl ->
                        browsableFolder(
                            id = "${MEDIA_ID_PLAYLIST_PREFIX}${pl.playlist.id}",
                            title = pl.playlist.name,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        )
                    }
                    parentId == MEDIA_ID_DOWNLOADS -> dao.getAllTracksOnce()
                        .filter { it.downloadStatus == DownloadStatus.COMPLETED.name }
                        .map { trackToMediaItem(it.toDomain()) }
                    parentId.startsWith(MEDIA_ID_PLAYLIST_PREFIX) -> {
                        val plId = parentId.removePrefix(MEDIA_ID_PLAYLIST_PREFIX).toLongOrNull()
                        val match = dao.getPlaylistsWithTracksOnce().firstOrNull { it.playlist.id == plId }
                        match?.tracks?.map { trackToMediaItem(it.toDomain()) }.orEmpty()
                    }
                    else -> emptyList()
                }
            }
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        return asyncExecutor.submit<LibraryResult<Void>> {
            val router = (application as PegoApp).container.voiceCommandRouter
            val count = runBlocking(Dispatchers.IO) {
                router.resolveTracksForBackgroundAssistant(query, params?.extras).size
            }
            session.notifySearchResultChanged(browser, query, count, params)
            LibraryResult.ofVoid(params)
        }
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return asyncExecutor.submit<LibraryResult<ImmutableList<MediaItem>>> {
            val router = (application as PegoApp).container.voiceCommandRouter
            val items = runBlocking(Dispatchers.IO) {
                router.resolveTracksForBackgroundAssistant(query, params?.extras)
                    .map { trackToMediaItem(it) }
            }
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>
    ): ListenableFuture<List<MediaItem>> {
        val firstSearchQuery = mediaItems.firstOrNull()?.requestMetadata?.searchQuery
        val firstExtras = mediaItems.firstOrNull()?.requestMetadata?.extras

        // Google Assistant / Android Auto voice playback route (`onPlayFromSearch`)
        if (firstSearchQuery != null) {
            return asyncExecutor.submit<List<MediaItem>> {
                val router = (application as PegoApp).container.voiceCommandRouter
                val resolved = runBlocking(Dispatchers.IO) {
                    router.resolveTracksForBackgroundAssistant(firstSearchQuery, firstExtras)
                        .map { trackToMediaItem(it) }
                }
                resolved.ifEmpty { mediaItems }
            }
        }

        // Standard MediaController queue route: restore stripped LocalConfiguration URI
        val resolved = mediaItems.map { item ->
            val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
            if (uri != null && item.localConfiguration?.uri != uri) {
                item.buildUpon().setUri(uri).build()
            } else {
                item
            }
        }
        return Futures.immediateFuture(resolved)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaLibrarySession?.player
        if (
            player == null ||
            !player.playWhenReady ||
            player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        asyncExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun browsableFolder(id: String, title: String, mediaType: Int): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(mediaType)
                    .build()
            )
            .build()
    }

    private fun trackToMediaItem(track: TrackItem): MediaItem {
        val uri = resolveTrackUri(track)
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

    private fun resolveTrackUri(track: TrackItem): Uri {
        track.localUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
            val parsed = Uri.parse(uriStr)
            when (parsed.scheme) {
                "content" -> return parsed
                "file" -> if (parsed.path?.let { File(it).let { f -> f.exists() && f.length() > 0L } } == true) {
                    return parsed
                }
            }
        }
        track.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
            val f = File(path)
            if (f.exists() && f.length() > 0L) return Uri.fromFile(f)
        }
        return Uri.Builder()
            .scheme(SCHEME_PEGO)
            .authority("resolve")
            .appendQueryParameter("sourceUrl", track.sourceUrl)
            .appendQueryParameter("artist", track.artist)
            .appendQueryParameter("title", track.cleanTitle.ifBlank { track.title })
            .build()
    }

    companion object {
        const val SCHEME_PEGO = "pego"
        private const val MEDIA_ID_ROOT = "pego_root"
        private const val MEDIA_ID_PLAYLISTS = "pego_playlists"
        private const val MEDIA_ID_DOWNLOADS = "pego_downloads"
        private const val MEDIA_ID_PLAYLIST_PREFIX = "pego_pl_"
    }
}
