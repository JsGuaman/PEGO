package com.pego.music

import android.Manifest
import android.app.SearchManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.pego.music.assistant.JarvisAssistantActivity
import com.pego.music.assistant.WakeWordService
import com.pego.music.core.update.AppUpdateInfo
import com.pego.music.data.extractor.YouTubeUrlParser
import kotlinx.coroutines.launch
import com.pego.music.domain.model.TrackItem
import com.pego.music.ui.PegoViewModel
import com.pego.music.ui.components.AddToPlaylistDialog
import com.pego.music.ui.components.ArtistSheet
import com.pego.music.ui.components.ConnectDeviceSheet
import com.pego.music.ui.components.CreatePlaylistDialog
import com.pego.music.ui.components.EditCoverDialog
import com.pego.music.ui.components.FullPlayerSheet
import com.pego.music.ui.components.MiniPlayer
import com.pego.music.ui.components.QueueSheet
import com.pego.music.ui.components.TrimAudioDialog
import com.pego.music.ui.screens.HomeScreen
import com.pego.music.ui.screens.LibraryScreen
import com.pego.music.ui.screens.SearchScreen
import com.pego.music.ui.theme.PegoBlack
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary
import com.pego.music.ui.theme.PegoTheme

class MainActivity : ComponentActivity() {

    private val viewModel: PegoViewModel by viewModels {
        PegoViewModel.factory((application as PegoApp).container)
    }

    private val requestRuntimePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.syncLocalLibrary()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        askRuntimePermissionsIfNeeded()

        val assistantCfg = (application as PegoApp).container.assistantEngine.getConfig()
        if (assistantCfg.wakeWordEnabled &&
            com.pego.music.assistant.VoiceProfileStore.hasProfile(this) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            WakeWordService.start(this)
        }

        val initialSharedUrl = extractUrlFromIntent(intent)
        val initialVoiceHandled = dispatchVoiceIntentIfPresent(intent)
        val openFullFromJarvis = intent?.getBooleanExtra(JarvisAssistantActivity.EXTRA_OPEN_FULL_PLAYER, false) == true

        setContent {
            PegoTheme {
                var selectedTab by remember {
                    mutableIntStateOf(if (initialSharedUrl != null) 1 else 0)
                }
                var showFullPlayer by remember { mutableStateOf(initialVoiceHandled || openFullFromJarvis) }
                var showConnectDevices by remember { mutableStateOf(false) }
                var showQueueSheet by remember { mutableStateOf(false) }
                var trackForPlaylist by remember { mutableStateOf<TrackItem?>(null) }
                var trackForTrim by remember { mutableStateOf<TrackItem?>(null) }
                var trackForCover by remember { mutableStateOf<TrackItem?>(null) }
                var showCreatePlaylist by remember { mutableStateOf(false) }
                var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
                var isDownloadingUpdate by remember { mutableStateOf(false) }
                var updateDownloadProgress by remember { mutableIntStateOf(0) }
                var showAppSettingsDialog by remember { mutableStateOf(false) }
                var isCheckingUpdate by remember { mutableStateOf(false) }
                var updateCheckMessage by remember { mutableStateOf<String?>(null) }
                var isSyncingSources by remember { mutableStateOf(false) }
                var sourcesStatus by remember {
                    mutableStateOf((application as PegoApp).container.audioSourceConfigManager.getStatus())
                }
                val uiScope = rememberCoroutineScope()

                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(Unit) {
                    val container = (application as PegoApp).container
                    launch {
                        container.audioSourceConfigManager.syncIfNeeded(force = false)
                        sourcesStatus = container.audioSourceConfigManager.getStatus()
                    }
                    availableUpdate = container.updateManager.checkForUpdate(force = false)
                }

                val searchState by viewModel.mergedSearchState.collectAsState()
                val playbackState by viewModel.playbackState.collectAsState()
                val castState by viewModel.castState.collectAsState()
                val currentSyncedTrack by viewModel.currentSyncedTrack.collectAsState()
                val downloadedTracks by viewModel.downloadedTracks.collectAsState()
                val activeDownloads by viewModel.activeDownloads.collectAsState()
                val localPlaylists by viewModel.localPlaylists.collectAsState()
                val savedTracksMap by viewModel.allSavedTracksMap.collectAsState()
                val recommendations by viewModel.recommendations.collectAsState()
                val isLoadingRecs by viewModel.isLoadingRecommendations.collectAsState()
                val artistState by viewModel.artistState.collectAsState()
                val lyrics by viewModel.lyricsState.collectAsState()
                val isLoadingLyrics by viewModel.isLoadingLyrics.collectAsState()
                val coverEditorState by viewModel.coverEditorState.collectAsState()
                val uiMessage by viewModel.uiMessage.collectAsState()

                LaunchedEffect(initialSharedUrl) {
                    if (initialSharedUrl != null) {
                        viewModel.submitSearchOrLink(initialSharedUrl)
                    }
                }

                LaunchedEffect(playbackState.errorMessage) {
                    playbackState.errorMessage?.let { msg ->
                        snackbarHostState.showSnackbar(msg)
                        (application as PegoApp).container.playerController.clearError()
                    }
                }

                LaunchedEffect(uiMessage) {
                    uiMessage?.let { msg ->
                        snackbarHostState.showSnackbar(msg)
                        viewModel.clearUiMessage()
                    }
                }

                Scaffold(
                    containerColor = PegoBlack,
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        Column {
                            MiniPlayer(
                                playbackState = playbackState,
                                onTogglePlayPause = viewModel::togglePlayPause,
                                onNext = viewModel::playNext,
                                onPrevious = viewModel::playPrevious,
                                onExpand = { showFullPlayer = true }
                            )
                            NavigationBar(containerColor = PegoSurface) {
                                val navColors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = PegoGreen,
                                    selectedTextColor = PegoGreen,
                                    unselectedIconColor = PegoTextSecondary,
                                    unselectedTextColor = PegoTextSecondary,
                                    indicatorColor = Color.Transparent
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 0 && artistState == null,
                                    onClick = {
                                        viewModel.closeArtistPage()
                                        selectedTab = 0
                                    },
                                    icon = { Icon(Icons.Rounded.Home, contentDescription = "Inicio") },
                                    label = { Text("Inicio") },
                                    colors = navColors
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 1 && artistState == null,
                                    onClick = {
                                        viewModel.closeArtistPage()
                                        selectedTab = 1
                                    },
                                    icon = { Icon(Icons.Rounded.Search, contentDescription = "Buscar") },
                                    label = { Text("Buscar") },
                                    colors = navColors
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 2 && artistState == null,
                                    onClick = {
                                        viewModel.closeArtistPage()
                                        selectedTab = 2
                                    },
                                    icon = { Icon(Icons.Rounded.LibraryMusic, contentDescription = "Biblioteca") },
                                    label = { Text("Biblioteca") },
                                    colors = navColors
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        when (selectedTab) {
                            0 -> HomeScreen(
                                playlists = localPlaylists,
                                recommendations = recommendations,
                                isLoadingRecommendations = isLoadingRecs,
                                currentTrackId = playbackState.currentTrack?.id,
                                onSearchSubmit = { query ->
                                    selectedTab = 1
                                    viewModel.submitSearchOrLink(query)
                                },
                                onRefreshRecommendations = viewModel::refreshRecommendations,
                                onPlayTrack = viewModel::playTrack,
                                onDownloadTrack = viewModel::downloadSingleTrack,
                                onAddToPlaylist = { trackForPlaylist = it },
                                onArtistClick = viewModel::openArtistPage,
                                onOpenJarvis = {
                                    startActivity(Intent(this@MainActivity, JarvisAssistantActivity::class.java))
                                },
                                onOpenAppSettings = {
                                    sourcesStatus = (application as PegoApp).container.audioSourceConfigManager.getStatus()
                                    updateCheckMessage = null
                                    showAppSettingsDialog = true
                                }
                            )

                            1 -> SearchScreen(
                                state = searchState,
                                currentTrackId = playbackState.currentTrack?.id,
                                onQueryChange = viewModel::updateQuery,
                                onOriginalsFilterChange = viewModel::setOriginalsOnly,
                                onSubmitSearch = viewModel::submitSearchOrLink,
                                onPlayTrack = viewModel::playTrack,
                                onDownloadSingle = viewModel::downloadSingleTrack,
                                onArtistClick = viewModel::openArtistPage,
                                onAddToPlaylist = { trackForPlaylist = it },
                                onEditCover = {
                                    viewModel.resetCoverEditor()
                                    trackForCover = it
                                },
                                onTrimTrack = { trackForTrim = it },
                                onDeleteTrack = { viewModel.deleteDownloadedTrack(it.id) },
                                onTogglePlaylistSelection = viewModel::togglePlaylistSelection,
                                onSelectAllPlaylist = viewModel::selectAllPlaylistTracks,
                                onDownloadSelectedPlaylist = viewModel::downloadSelectedPlaylist,
                                onClearPlaylist = viewModel::clearPlaylistPreview
                            )

                            2 -> LibraryScreen(
                                downloadedTracks = downloadedTracks,
                                activeDownloads = activeDownloads,
                                playlists = localPlaylists,
                                currentTrackId = playbackState.currentTrack?.id,
                                shuffleEnabled = playbackState.shuffleEnabled,
                                onPlayTrack = viewModel::playTrack,
                                onToggleShuffle = viewModel::toggleShuffle,
                                onRetryDownload = viewModel::downloadSingleTrack,
                                onCancelQueueTrack = { viewModel.cancelOrRemoveQueuedDownload(it.id) },
                                onArtistClick = viewModel::openArtistPage,
                                onAddToPlaylist = { trackForPlaylist = it },
                                onEditCover = {
                                    viewModel.resetCoverEditor()
                                    trackForCover = it
                                },
                                onTrimTrack = { trackForTrim = it },
                                onDeleteTrack = { viewModel.deleteDownloadedTrack(it.id) },
                                onRemoveTrackFromPlaylist = viewModel::removeTrackFromPlaylist,
                                onRenamePlaylist = viewModel::renamePlaylist,
                                onDeletePlaylist = viewModel::deletePlaylist,
                                onCreateNewPlaylist = { showCreatePlaylist = true },
                                onSyncLocalLibrary = { viewModel.syncLocalLibrary(showToast = true) }
                            )
                        }

                        artistState?.let { currentArtist ->
                            ArtistSheet(
                                state = currentArtist,
                                currentTrackId = playbackState.currentTrack?.id,
                                shuffleEnabled = playbackState.shuffleEnabled,
                                onDismiss = viewModel::closeArtistPage,
                                onPlayTrack = viewModel::playTrack,
                                onToggleShuffle = viewModel::toggleShuffle,
                                onDownloadTrack = viewModel::downloadSingleTrack,
                                onAddToPlaylist = { trackForPlaylist = it },
                                onEditCover = {
                                    viewModel.resetCoverEditor()
                                    trackForCover = it
                                },
                                onTrimTrack = { trackForTrim = it },
                                onDeleteTrack = { viewModel.deleteDownloadedTrack(it.id) }
                            )
                        }
                    }
                }

                if (showFullPlayer && playbackState.currentTrack != null) {
                    val synced = currentSyncedTrack ?: playbackState.currentTrack
                    FullPlayerSheet(
                        playbackState = playbackState,
                        syncedTrack = synced,
                        lyrics = lyrics,
                        isLoadingLyrics = isLoadingLyrics,
                        isCastingOrExternal = castState.isRemoteOrExternal,
                        activeDeviceLabel = castState.activeDeviceLabel,
                        onDismiss = { showFullPlayer = false },
                        onTogglePlayPause = viewModel::togglePlayPause,
                        onNext = viewModel::playNext,
                        onPrevious = viewModel::playPrevious,
                        onSeekTo = viewModel::seekTo,
                        onToggleShuffle = viewModel::toggleShuffle,
                        onCycleRepeatMode = viewModel::cycleRepeatMode,
                        onOpenDevices = { showConnectDevices = true },
                        onOpenQueue = { showQueueSheet = true },
                        onDownloadClick = viewModel::downloadSingleTrack,
                        onAddToPlaylist = { trackForPlaylist = it },
                        onEditCover = {
                            viewModel.resetCoverEditor()
                            trackForCover = it
                        },
                        onTrimTrack = { trackForTrim = it },
                        onArtistClick = { artist ->
                            showFullPlayer = false
                            viewModel.openArtistPage(artist)
                        }
                    )
                }

                trackForPlaylist?.let { target ->
                    AddToPlaylistDialog(
                        track = target,
                        playlists = localPlaylists,
                        onDismiss = { trackForPlaylist = null },
                        onSelectPlaylist = { plId -> viewModel.addTrackToPlaylist(plId, target) },
                        onCreatePlaylistWithTrack = { name -> viewModel.createPlaylist(name, target) }
                    )
                }

                if (showCreatePlaylist) {
                    CreatePlaylistDialog(
                        onDismiss = { showCreatePlaylist = false },
                        onCreate = { name -> viewModel.createPlaylist(name, null) }
                    )
                }

                if (showConnectDevices) {
                    ConnectDeviceSheet(
                        state = castState,
                        onDismiss = { showConnectDevices = false },
                        onRefreshScan = viewModel::scanCastDevices,
                        onSelectPhone = viewModel::disconnectDlnaToPhone,
                        onOpenBluetoothAlexaSwitcher = {
                            viewModel.openAudioOutputSwitcher(this@MainActivity)
                        },
                        onSelectDlnaDevice = viewModel::connectToDlnaDevice
                    )
                }

                if (showQueueSheet) {
                    QueueSheet(
                        currentTrack = currentSyncedTrack ?: playbackState.currentTrack,
                        queue = playbackState.queue,
                        onDismiss = { showQueueSheet = false },
                        onSelectTrack = { selected ->
                            viewModel.playFromActiveQueue(selected)
                        }
                    )
                }

                trackForTrim?.let { target ->
                    val syncedTarget = savedTracksMap[target.id] ?: target
                    TrimAudioDialog(
                        track = syncedTarget,
                        onDismiss = { trackForTrim = null },
                        onConfirmTrim = { startMs, endMs, onDone ->
                            viewModel.trimDownloadedTrack(syncedTarget, startMs, endMs, onDone)
                        }
                    )
                }

                trackForCover?.let { target ->
                    val syncedTarget = savedTracksMap[target.id] ?: target
                    EditCoverDialog(
                        track = syncedTarget,
                        state = coverEditorState,
                        onDismiss = { trackForCover = null },
                        onSearchInternet = { q -> viewModel.searchCoversFromInternet(q) },
                        onApplyUrl = { url -> viewModel.applyCoverFromUrl(syncedTarget, url) },
                        onApplyGalleryUri = { uri -> viewModel.applyCoverFromGalleryUri(syncedTarget, uri) }
                    )
                }

                if (showAppSettingsDialog) {
                    val container = (application as PegoApp).container
                    AlertDialog(
                        onDismissRequest = { showAppSettingsDialog = false },
                        containerColor = PegoSurface,
                        title = {
                            Text(
                                text = "PEGO v${BuildConfig.VERSION_NAME}",
                                fontWeight = FontWeight.Bold
                            )
                        },
                        text = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Actualizaciones de la app",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Comprueba nuevas versiones firmadas en GitHub Releases sin perder tus playlists ni descargas.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = PegoTextSecondary
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    enabled = !isCheckingUpdate,
                                    onClick = {
                                        isCheckingUpdate = true
                                        updateCheckMessage = null
                                        uiScope.launch {
                                            val found = container.updateManager.checkForUpdate(force = true)
                                            isCheckingUpdate = false
                                            if (found != null) {
                                                showAppSettingsDialog = false
                                                availableUpdate = found
                                            } else {
                                                updateCheckMessage = "Ya tienes la última versión (v${BuildConfig.VERSION_NAME})."
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = PegoGreen,
                                        contentColor = Color.Black
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (isCheckingUpdate) "Buscando..." else "Buscar actualizaciones",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                updateCheckMessage?.let { msg ->
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = PegoGreen
                                    )
                                }

                                Spacer(modifier = Modifier.height(14.dp))
                                HorizontalDivider(color = Color(0xFF2E2E2E))
                                Spacer(modifier = Modifier.height(14.dp))

                                Text(
                                    text = "Fuentes de audio (Anti-Source Error)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Lista diaria: ${sourcesStatus.updatedAt}\n" +
                                        "InnerTube: ${sourcesStatus.verifiedInnertubeCount}/${sourcesStatus.innertubeCount} verificados\n" +
                                        "Piped: ${sourcesStatus.pipedCount} · Invidious: ${sourcesStatus.invidiousCount}\n" +
                                        "Respaldo SoundCloud: ${if (sourcesStatus.soundcloudEnabled) "Activo" else "Inactivo"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = PegoTextSecondary
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    enabled = !isSyncingSources,
                                    onClick = {
                                        isSyncingSources = true
                                        uiScope.launch {
                                            val ok = container.audioSourceConfigManager.syncIfNeeded(force = true)
                                            sourcesStatus = container.audioSourceConfigManager.getStatus()
                                            isSyncingSources = false
                                            updateCheckMessage = if (ok) {
                                                "Fuentes de audio sincronizadas (${sourcesStatus.updatedAt})."
                                            } else {
                                                "Usando lista local de fuentes (${sourcesStatus.updatedAt})."
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (isSyncingSources) "Sincronizando..." else "Actualizar fuentes ahora",
                                        color = PegoGreen
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showAppSettingsDialog = false }) {
                                Text("Cerrar", color = PegoTextSecondary)
                            }
                        }
                    )
                }

                availableUpdate?.let { updateInfo ->
                    val updater = (application as PegoApp).container.updateManager
                    AlertDialog(
                        onDismissRequest = {
                            if (!isDownloadingUpdate) {
                                updater.dismissTag(updateInfo.latestVersion)
                                availableUpdate = null
                            }
                        },
                        containerColor = PegoSurface,
                        title = {
                            Text(
                                text = "Nueva versión de PEGO (${updateInfo.latestVersion})",
                                fontWeight = FontWeight.Bold
                            )
                        },
                        text = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (updateInfo.releaseNotes.isNotBlank()) {
                                    Text(
                                        text = updateInfo.releaseNotes.take(450),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = PegoTextSecondary
                                    )
                                } else {
                                    Text(
                                        text = "Hay una actualización disponible en GitHub Releases. Tus playlists y descargas se conservan.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = PegoTextSecondary
                                    )
                                }
                                if (isDownloadingUpdate) {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    LinearProgressIndicator(
                                        progress = { updateDownloadProgress / 100f },
                                        color = PegoGreen,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Descargando APK... $updateDownloadProgress%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = PegoGreen
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = !isDownloadingUpdate,
                                onClick = {
                                    val apkUrl = updateInfo.apkDownloadUrl
                                    if (apkUrl.isNullOrBlank()) {
                                        runCatching {
                                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateInfo.htmlUrl)))
                                        }
                                        availableUpdate = null
                                    } else {
                                        isDownloadingUpdate = true
                                        updateDownloadProgress = 0
                                        uiScope.launch {
                                            val file = updater.downloadUpdateApk(apkUrl) { pct ->
                                                updateDownloadProgress = pct
                                            }
                                            isDownloadingUpdate = false
                                            if (file != null) {
                                                val launched = updater.launchApkInstaller(this@MainActivity, file)
                                                if (!launched) {
                                                    snackbarHostState.showSnackbar("Permite instalar apps desde PEGO y vuelve a intentar.")
                                                } else {
                                                    availableUpdate = null
                                                }
                                            } else {
                                                runCatching {
                                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateInfo.htmlUrl)))
                                                }
                                                availableUpdate = null
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = PegoGreen, contentColor = Color.Black)
                            ) {
                                Text("Actualizar", fontWeight = FontWeight.Bold)
                            }
                        },
                        dismissButton = {
                            if (!isDownloadingUpdate) {
                                TextButton(onClick = {
                                    updater.dismissTag(updateInfo.latestVersion)
                                    availableUpdate = null
                                }) {
                                    Text("Luego", color = PegoTextSecondary)
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAudioOutputs()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (dispatchVoiceIntentIfPresent(intent)) return
        extractUrlFromIntent(intent)?.let { url ->
            viewModel.submitSearchOrLink(url)
        }
    }

    private fun dispatchVoiceIntentIfPresent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return false

        val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
        val focus = intent.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS)
        val artist = intent.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST)
        val title = intent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE)
        @Suppress("DEPRECATION")
        val playlist = intent.getStringExtra(MediaStore.EXTRA_MEDIA_PLAYLIST)

        viewModel.handleVoicePlayCommand(
            rawQuery = query,
            mediaFocus = focus,
            extraArtist = artist,
            extraTitle = title,
            extraPlaylist = playlist
        )
        return true
    }

    private fun extractUrlFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?.let { YouTubeUrlParser.extractFirstUrl(it) }
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
    }

    private fun askRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        if (needed.isNotEmpty()) {
            requestRuntimePermissions.launch(needed.toTypedArray())
        }
    }
}
