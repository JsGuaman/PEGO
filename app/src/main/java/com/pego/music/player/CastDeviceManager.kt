package com.pego.music.player

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import com.pego.music.core.nativebridge.PegoRustCore
import com.pego.music.data.extractor.YouTubeExtractorRepository
import com.pego.music.domain.model.TrackItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI

data class DlnaDevice(
    val id: String,
    val name: String,
    val manufacturer: String,
    val model: String,
    val location: String,
    val avTransportUrl: String,
    val renderingControlUrl: String
)

data class SystemAudioOutput(
    val id: Int,
    val name: String,
    val typeLabel: String,
    val isBluetooth: Boolean
)

data class CastUiState(
    val isScanning: Boolean = false,
    val isConnecting: Boolean = false,
    val dlnaDevices: List<DlnaDevice> = emptyList(),
    val activeDlnaDevice: DlnaDevice? = null,
    val isDlnaPlaying: Boolean = false,
    val dlnaPositionMs: Long = 0L,
    val dlnaDurationMs: Long = 0L,
    val systemOutputs: List<SystemAudioOutput> = emptyList(),
    val activeDeviceLabel: String = "Este teléfono",
    val isRemoteOrExternal: Boolean = false,
    val statusMessage: String? = null
)

/**
 * Unified device casting & audio output manager:
 * 1) Android Audio Output / Bluetooth (Amazon Echo / Alexa, speakers, headsets)
 * 2) Pure-Rust DLNA / UPnP MediaRenderer discovery + embedded HTTP Range server + SOAP AVTransport
 */
class CastDeviceManager(
    private val context: Context,
    private val extractorRepo: YouTubeExtractorRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _uiState = MutableStateFlow(CastUiState())
    val uiState: StateFlow<CastUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null
    private var pollJob: Job? = null

    init {
        refreshSystemOutputs()
    }

    fun refreshSystemOutputs() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val outputs = mutableListOf<SystemAudioOutput>()

        for (dev in devices) {
            val (label, isBt) = when (dev.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth Audio" to true
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth" to true
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio" to true
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Audífonos con cable" to false
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET -> "Audio USB" to false
                AudioDeviceInfo.TYPE_HDMI,
                AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI" to false
                else -> continue
            }
            val rawName = dev.productName?.toString()?.trim().orEmpty()
            val displayName = if (rawName.isNotBlank() && !rawName.equals(Build.MODEL, ignoreCase = true)) {
                rawName
            } else {
                label
            }
            if (outputs.none { it.name.equals(displayName, ignoreCase = true) }) {
                outputs.add(
                    SystemAudioOutput(
                        id = dev.id,
                        name = displayName,
                        typeLabel = label,
                        isBluetooth = isBt
                    )
                )
            }
        }

        val btActive = outputs.firstOrNull { it.isBluetooth } ?: outputs.firstOrNull()
        _uiState.update { state ->
            val dlna = state.activeDlnaDevice
            state.copy(
                systemOutputs = outputs,
                activeDeviceLabel = dlna?.name ?: btActive?.name ?: "Este teléfono",
                isRemoteOrExternal = dlna != null || btActive != null
            )
        }
    }

    /**
     * Opens Android's native Media Output Switcher (for switching directly to Alexa/Echo,
     * Bluetooth speakers, or earbuds), falling back cleanly to Bluetooth settings if OEM blocks it.
     */
    fun openSystemAudioOutputSwitcher(activityContext: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val switcherIntent = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").apply {
                setPackage("com.android.systemui")
                putExtra("package_name", context.packageName)
            }
            val launched = runCatching {
                activityContext.startActivity(switcherIntent)
                true
            }.getOrDefault(false)
            if (launched) return
        }

        val btIntent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { activityContext.startActivity(btIntent) }
    }

    fun scanDlnaDevices(timeoutMs: Long = 2600L) {
        refreshSystemOutputs()
        scanJob?.cancel()
        scanJob = scope.launch {
            _uiState.update { it.copy(isScanning = true, statusMessage = null) }
            val discovered = withContext(Dispatchers.IO) {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val multicastLock = runCatching {
                    wifiManager?.createMulticastLock("pego_dlna_scan")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.getOrNull()

                try {
                    val json = PegoRustCore.nativeDiscoverDlnaDevicesJson(timeoutMs)
                    parseDlnaDevices(json)
                } finally {
                    runCatching { multicastLock?.release() }
                }
            }
            _uiState.update { state ->
                state.copy(
                    isScanning = false,
                    dlnaDevices = discovered
                )
            }
        }
    }

    suspend fun castTrackToDevice(device: DlnaDevice, track: TrackItem): Boolean {
        _uiState.update {
            it.copy(
                isConnecting = true,
                statusMessage = "Conectando a ${device.name}..."
            )
        }

        val success = withContext(Dispatchers.IO) {
            val (mediaUrl, coverUrl, mime) = resolveCastMediaUrls(track)
                ?: return@withContext false

            PegoRustCore.nativeDlnaCastTrack(
                avTransportUrl = device.avTransportUrl,
                mediaUrl = mediaUrl,
                coverUrl = coverUrl,
                title = track.cleanTitle.ifBlank { track.title },
                artist = track.artist,
                album = track.album,
                durationSeconds = track.durationSeconds,
                mimeType = mime
            )
        }

        if (success) {
            _uiState.update {
                it.copy(
                    isConnecting = false,
                    activeDlnaDevice = device,
                    isDlnaPlaying = true,
                    dlnaPositionMs = 0L,
                    dlnaDurationMs = track.durationSeconds * 1000L,
                    activeDeviceLabel = device.name,
                    isRemoteOrExternal = true,
                    statusMessage = "Transmitiendo a ${device.name}"
                )
            }
            startPositionPolling(device)
        } else {
            _uiState.update {
                it.copy(
                    isConnecting = false,
                    statusMessage = "No se pudo transmitir a ${device.name}"
                )
            }
        }
        return success
    }

    fun selectDlnaDevice(device: DlnaDevice) {
        _uiState.update {
            it.copy(
                activeDlnaDevice = device,
                activeDeviceLabel = device.name,
                isRemoteOrExternal = true,
                statusMessage = "Conectado a ${device.name}"
            )
        }
    }

    fun toggleDlnaPlayPause() {
        val device = _uiState.value.activeDlnaDevice ?: return
        val shouldPause = _uiState.value.isDlnaPlaying
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (shouldPause) PegoRustCore.nativeDlnaPause(device.avTransportUrl)
                else PegoRustCore.nativeDlnaPlay(device.avTransportUrl)
            }
            if (ok) {
                _uiState.update { it.copy(isDlnaPlaying = !shouldPause) }
            }
        }
    }

    fun seekDlnaTo(positionMs: Long) {
        val device = _uiState.value.activeDlnaDevice ?: return
        _uiState.update { it.copy(dlnaPositionMs = positionMs) }
        scope.launch(Dispatchers.IO) {
            PegoRustCore.nativeDlnaSeek(device.avTransportUrl, (positionMs / 1000L).coerceAtLeast(0L))
        }
    }

    fun disconnectDlna() {
        val device = _uiState.value.activeDlnaDevice
        pollJob?.cancel()
        pollJob = null
        _uiState.update {
            it.copy(
                activeDlnaDevice = null,
                isDlnaPlaying = false,
                dlnaPositionMs = 0L,
                dlnaDurationMs = 0L,
                statusMessage = null
            )
        }
        refreshSystemOutputs()
        if (device != null) {
            scope.launch(Dispatchers.IO) {
                PegoRustCore.nativeDlnaStop(device.avTransportUrl)
            }
        }
    }

    private fun startPositionPolling(device: DlnaDevice) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && _uiState.value.activeDlnaDevice?.id == device.id) {
                delay(1500L)
                if (!_uiState.value.isDlnaPlaying) continue
                val infoJson = withContext(Dispatchers.IO) {
                    PegoRustCore.nativeDlnaGetPositionInfoJson(device.avTransportUrl)
                }
                if (infoJson != null) {
                    runCatching {
                        val obj = JSONObject(infoJson)
                        val posMs = obj.optLong("positionSeconds", 0L) * 1000L
                        val durMs = obj.optLong("durationSeconds", 0L) * 1000L
                        _uiState.update { state ->
                            state.copy(
                                dlnaPositionMs = posMs,
                                dlnaDurationMs = if (durMs > 0L) durMs else state.dlnaDurationMs
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun resolveCastMediaUrls(track: TrackItem): Triple<String, String, String>? {
        val localIp = findLocalWifiIpv4()
        val localAudioFile = resolveLocalAudioFile(track)

        if (localAudioFile != null && localIp != null) {
            val coverPath = resolveLocalCoverPath(track).orEmpty()
            val mime = guessAudioMime(localAudioFile.name)
            val hostedJson = PegoRustCore.nativeHostLocalMediaJson(
                audioPath = localAudioFile.absolutePath,
                coverPath = coverPath,
                mimeType = mime
            ) ?: return null
            val obj = JSONObject(hostedJson)
            val port = obj.optInt("port", 0)
            val audioPath = obj.optString("audioPath", "")
            val coverPathUri = obj.optString("coverPath", "")
            if (port <= 0 || audioPath.isBlank()) return null

            val mediaUrl = "http://$localIp:$port$audioPath"
            val coverUrl = if (coverPathUri.isNotBlank()) {
                "http://$localIp:$port$coverPathUri"
            } else if (track.bestCoverUrl.startsWith("http")) {
                track.bestCoverUrl
            } else {
                ""
            }
            return Triple(mediaUrl, coverUrl, mime)
        }

        // Streaming track fallback: resolve direct HTTP stream URL for the DLNA device
        val targetSource = track.sourceUrl.ifBlank {
            runCatching {
                extractorRepo.searchMusic(
                    "${track.artist} ${track.cleanTitle.ifBlank { track.title }}",
                    originalsOnly = true
                ).firstOrNull()?.sourceUrl
            }.getOrNull().orEmpty()
        }
        if (targetSource.isBlank()) return null

        val directStream = runCatching {
            extractorRepo.resolveFastStreamingAudioUrl(targetSource)
        }.getOrNull() ?: return null

        val remoteCover = track.bestCoverUrl.takeIf { it.startsWith("http") }.orEmpty()
        return Triple(directStream, remoteCover, "audio/mp4")
    }

    private fun resolveLocalAudioFile(track: TrackItem): File? {
        track.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
            val f = File(path)
            if (f.exists() && f.length() > 0L) return f
        }
        val uriStr = track.localUri?.takeIf { it.isNotBlank() } ?: return null
        if (uriStr.startsWith("file://")) {
            val f = runCatching { File(URI(uriStr)) }.getOrNull()
            if (f != null && f.exists() && f.length() > 0L) return f
        }
        if (uriStr.startsWith("content://")) {
            val castCache = File(context.cacheDir, "dlna_cast_current.m4a")
            val ok = runCatching {
                context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                    FileOutputStream(castCache).use { output -> input.copyTo(output) }
                } != null && castCache.exists() && castCache.length() > 0L
            }.getOrDefault(false)
            if (ok) return castCache
        }
        return null
    }

    private fun resolveLocalCoverPath(track: TrackItem): String? {
        val cover = track.bestCoverUrl
        if (cover.startsWith("file://")) {
            val f = runCatching { File(URI(cover)) }.getOrNull()
            if (f != null && f.exists() && f.length() > 0L) return f.absolutePath
        }
        val fallback = File(File(context.filesDir, "covers"), "${track.id}.jpg")
        return if (fallback.exists() && fallback.length() > 0L) fallback.absolutePath else null
    }

    private fun guessAudioMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "ogg", "opus" -> "audio/ogg"
            else -> "audio/mp4"
        }
    }

    private fun findLocalWifiIpv4(): String? {
        val candidates = mutableListOf<Pair<String, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        candidates.add(iface.name.lowercase() to addr.hostAddress.orEmpty())
                    }
                }
            }
        }
        return candidates.firstOrNull { (name, _) -> name.startsWith("wlan") || name.startsWith("wifi") }?.second
            ?: candidates.firstOrNull()?.second
    }

    private fun parseDlnaDevices(jsonStr: String): List<DlnaDevice> {
        return runCatching {
            val arr = JSONArray(jsonStr)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val ctrl = obj.optString("avTransportUrl", "")
                if (ctrl.isBlank()) return@mapNotNull null
                DlnaDevice(
                    id = obj.optString("id", ctrl),
                    name = obj.optString("name", "Dispositivo Wi-Fi"),
                    manufacturer = obj.optString("manufacturer", ""),
                    model = obj.optString("model", ""),
                    location = obj.optString("location", ""),
                    avTransportUrl = ctrl,
                    renderingControlUrl = obj.optString("renderingControlUrl", "")
                )
            }
        }.getOrDefault(emptyList())
    }
}
