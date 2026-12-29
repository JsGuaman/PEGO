package com.pego.music.data.extractor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class InnerTubeClientConfig(
    val name: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: String,
    val userAgent: String,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val osName: String? = null,
    val osVersion: String? = null,
    val androidSdkVersion: Int? = null,
    val thirdPartyEmbedUrl: String? = null,
    val verified: Boolean = true,
    val latencyMs: Int = 500,
    val enabled: Boolean = true
)

data class ExternalInstanceConfig(
    val url: String,
    val region: String = "GL",
    val verified: Boolean = false,
    val latencyMs: Int = 1000
)

data class AudioSourcesConfig(
    val schemaVersion: Int = 1,
    val updatedAt: String = "",
    val soundcloudFallbackEnabled: Boolean = true,
    val innertubeClients: List<InnerTubeClientConfig> = emptyList(),
    val pipedInstances: List<ExternalInstanceConfig> = emptyList(),
    val invidiousInstances: List<ExternalInstanceConfig> = emptyList()
)

data class ResolvedAudioStream(
    val url: String,
    val userAgent: String,
    val sourceLabel: String
)

data class AudioSourcesStatus(
    val updatedAt: String,
    val lastSyncMs: Long,
    val innertubeCount: Int,
    val verifiedInnertubeCount: Int,
    val pipedCount: Int,
    val verifiedPipedCount: Int,
    val invidiousCount: Int,
    val verifiedInvidiousCount: Int,
    val soundcloudEnabled: Boolean
)

/**
 * Manages daily remote sync of `config/audio_sources.json` from GitHub Raw,
 * local SharedPreferences + bundled assets fallback, and runtime per-source health tracking.
 */
class AudioSourceConfigManager(
    private val context: Context?,
    private val httpClient: OkHttpClient
) {
    private data class HealthRecord(
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val lastSuccessMs: Long = 0L
    )

    private val prefs = context?.applicationContext
        ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val healthMap = ConcurrentHashMap<String, HealthRecord>()

    @Volatile
    private var currentConfig: AudioSourcesConfig = loadInitialConfig()

    fun getConfig(): AudioSourcesConfig = currentConfig

    fun getStatus(): AudioSourcesStatus {
        val cfg = currentConfig
        return AudioSourcesStatus(
            updatedAt = cfg.updatedAt.ifBlank { "Integrada" },
            lastSyncMs = prefs?.getLong(KEY_LAST_SYNC_MS, 0L) ?: 0L,
            innertubeCount = cfg.innertubeClients.count { it.enabled },
            verifiedInnertubeCount = cfg.innertubeClients.count { it.enabled && it.verified },
            pipedCount = cfg.pipedInstances.size,
            verifiedPipedCount = cfg.pipedInstances.count { it.verified },
            invidiousCount = cfg.invidiousInstances.size,
            verifiedInvidiousCount = cfg.invidiousInstances.count { it.verified },
            soundcloudEnabled = cfg.soundcloudFallbackEnabled
        )
    }

    /**
     * Fetches the daily health-checked `audio_sources.json` from GitHub Raw.
     * Respects a 12-hour sync interval unless [force] is true.
     */
    suspend fun syncIfNeeded(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && prefs != null) {
            val lastSync = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
            if (now - lastSync < SYNC_INTERVAL_MS) {
                return@withContext false
            }
        }

        val req = Request.Builder()
            .url(REMOTE_CONFIG_URL)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val raw = resp.body?.string().orEmpty().trim()
                if (raw.isBlank()) return@use false
                val parsed = parseConfigJson(raw) ?: return@use false

                currentConfig = parsed
                healthMap.clear()
                prefs?.edit()
                    ?.putString(KEY_CACHED_JSON, raw)
                    ?.putLong(KEY_LAST_SYNC_MS, now)
                    ?.apply()
                true
            }
        }.getOrDefault(false)
    }

    fun recordSuccess(sourceKey: String) {
        healthMap[sourceKey] = HealthRecord(
            consecutiveFailures = 0,
            cooldownUntilMs = 0L,
            lastSuccessMs = System.currentTimeMillis()
        )
    }

    fun recordFailure(sourceKey: String) {
        val now = System.currentTimeMillis()
        val prev = healthMap[sourceKey] ?: HealthRecord()
        val failures = prev.consecutiveFailures + 1
        val cooldown = if (failures >= 2) now + FAILURE_COOLDOWN_MS else 0L
        healthMap[sourceKey] = HealthRecord(
            consecutiveFailures = failures,
            cooldownUntilMs = cooldown,
            lastSuccessMs = prev.lastSuccessMs
        )
    }

    fun isInCooldown(sourceKey: String): Boolean {
        val rec = healthMap[sourceKey] ?: return false
        return rec.cooldownUntilMs > System.currentTimeMillis()
    }

    fun orderedInnerTubeClients(): List<InnerTubeClientConfig> {
        val now = System.currentTimeMillis()
        return currentConfig.innertubeClients
            .filter { it.enabled }
            .sortedWith(
                compareBy<InnerTubeClientConfig> {
                    val rec = healthMap["it:${it.name}"]
                    if (rec != null && rec.cooldownUntilMs > now) 1 else 0
                }
                    .thenByDescending { (healthMap["it:${it.name}"]?.lastSuccessMs ?: 0L) > 0L }
                    .thenBy { if (it.verified) 0 else 1 }
                    .thenBy { healthMap["it:${it.name}"]?.consecutiveFailures ?: 0 }
                    .thenBy { it.latencyMs }
            )
    }

    fun orderedPipedInstances(): List<ExternalInstanceConfig> {
        val now = System.currentTimeMillis()
        return currentConfig.pipedInstances
            .sortedWith(
                compareBy<ExternalInstanceConfig> {
                    val rec = healthMap["piped:${it.url}"]
                    if (rec != null && rec.cooldownUntilMs > now) 1 else 0
                }
                    .thenByDescending { (healthMap["piped:${it.url}"]?.lastSuccessMs ?: 0L) > 0L }
                    .thenBy { if (it.verified) 0 else 1 }
                    .thenBy { healthMap["piped:${it.url}"]?.consecutiveFailures ?: 0 }
                    .thenBy { it.latencyMs }
            )
    }

    fun orderedInvidiousInstances(): List<ExternalInstanceConfig> {
        val now = System.currentTimeMillis()
        return currentConfig.invidiousInstances
            .sortedWith(
                compareBy<ExternalInstanceConfig> {
                    val rec = healthMap["inv:${it.url}"]
                    if (rec != null && rec.cooldownUntilMs > now) 1 else 0
                }
                    .thenByDescending { (healthMap["inv:${it.url}"]?.lastSuccessMs ?: 0L) > 0L }
                    .thenBy { if (it.verified) 0 else 1 }
                    .thenBy { healthMap["inv:${it.url}"]?.consecutiveFailures ?: 0 }
                    .thenBy { it.latencyMs }
            )
    }

    private fun loadInitialConfig(): AudioSourcesConfig {
        val cached = prefs?.getString(KEY_CACHED_JSON, null)
        if (!cached.isNullOrBlank()) {
            parseConfigJson(cached)?.let { return it }
        }
        val bundled = runCatching {
            context?.assets?.open(BUNDLED_ASSET_NAME)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (!bundled.isNullOrBlank()) {
            parseConfigJson(bundled)?.let { return it }
        }
        return builtInFallbackConfig()
    }

    companion object {
        private const val PREFS_NAME = "pego_audio_sources_prefs"
        private const val KEY_CACHED_JSON = "cached_audio_sources_json"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val BUNDLED_ASSET_NAME = "audio_sources.json"
        private const val SYNC_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private const val FAILURE_COOLDOWN_MS = 30L * 60L * 1000L

        const val REMOTE_CONFIG_URL =
            "https://raw.githubusercontent.com/JsGuaman/PEGO/main/config/audio_sources.json"

        fun parseConfigJson(rawJson: String): AudioSourcesConfig? {
            return runCatching {
                val root = JSONObject(rawJson)
                val schemaVersion = root.optInt("schema_version", 1)
                val updatedAt = root.optString("updated_at", "").trim()
                val scEnabled = root.optBoolean("soundcloud_fallback_enabled", true)

                val itList = parseInnerTubeArray(root.optJSONArray("innertube_clients"))
                val pipedList = parseInstanceArray(root.optJSONArray("piped_instances"))
                val invList = parseInstanceArray(root.optJSONArray("invidious_instances"))

                if (itList.isEmpty() && pipedList.isEmpty() && invList.isEmpty()) {
                    return@runCatching null
                }

                AudioSourcesConfig(
                    schemaVersion = schemaVersion,
                    updatedAt = updatedAt,
                    soundcloudFallbackEnabled = scEnabled,
                    innertubeClients = itList.ifEmpty { builtInFallbackConfig().innertubeClients },
                    pipedInstances = pipedList,
                    invidiousInstances = invList
                )
            }.getOrNull()
        }

        private fun parseInnerTubeArray(arr: JSONArray?): List<InnerTubeClientConfig> {
            if (arr == null) return emptyList()
            val out = mutableListOf<InnerTubeClientConfig>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val clientName = o.optString("client_name", "").trim()
                val clientVersion = o.optString("client_version", "").trim()
                val userAgent = o.optString("user_agent", "").trim()
                if (clientName.isBlank() || clientVersion.isBlank() || userAgent.isBlank()) continue
                out.add(
                    InnerTubeClientConfig(
                        name = o.optString("name", clientName).trim().ifBlank { clientName },
                        clientName = clientName,
                        clientVersion = clientVersion,
                        clientId = o.optString("client_id", "3").trim(),
                        userAgent = userAgent,
                        deviceMake = o.optString("device_make", "").takeIf { it.isNotBlank() },
                        deviceModel = o.optString("device_model", "").takeIf { it.isNotBlank() },
                        osName = o.optString("os_name", "").takeIf { it.isNotBlank() },
                        osVersion = o.optString("os_version", "").takeIf { it.isNotBlank() },
                        androidSdkVersion = if (o.has("android_sdk_version")) o.optInt("android_sdk_version") else null,
                        thirdPartyEmbedUrl = o.optString("third_party_embed_url", "").takeIf { it.isNotBlank() },
                        verified = o.optBoolean("verified", false),
                        latencyMs = o.optInt("latency_ms", 1500),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
            return out
        }

        private fun parseInstanceArray(arr: JSONArray?): List<ExternalInstanceConfig> {
            if (arr == null) return emptyList()
            val out = mutableListOf<ExternalInstanceConfig>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "").trim().trimEnd('/')
                if (!url.startsWith("https://")) continue
                out.add(
                    ExternalInstanceConfig(
                        url = url,
                        region = o.optString("region", "GL").trim(),
                        verified = o.optBoolean("verified", false),
                        latencyMs = o.optInt("latency_ms", 2000)
                    )
                )
            }
            return out
        }

        fun builtInFallbackConfig(): AudioSourcesConfig = AudioSourcesConfig(
            schemaVersion = 1,
            updatedAt = "built-in",
            soundcloudFallbackEnabled = true,
            innertubeClients = listOf(
                InnerTubeClientConfig(
                    name = "ANDROID_VR",
                    clientName = "ANDROID_VR",
                    clientVersion = "1.61.48",
                    clientId = "28",
                    userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                    deviceMake = "Oculus",
                    deviceModel = "Quest 3",
                    osName = "Android",
                    osVersion = "12L",
                    androidSdkVersion = 32,
                    verified = true,
                    latencyMs = 400
                ),
                InnerTubeClientConfig(
                    name = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                    clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                    clientVersion = "2.0",
                    clientId = "85",
                    userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
                    thirdPartyEmbedUrl = "https://www.youtube.com/",
                    verified = true,
                    latencyMs = 550
                ),
                InnerTubeClientConfig(
                    name = "IOS",
                    clientName = "IOS",
                    clientVersion = "20.10.4",
                    clientId = "5",
                    userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                    deviceMake = "Apple",
                    deviceModel = "iPhone16,2",
                    osName = "iPhone",
                    osVersion = "18.3.2.22D82",
                    verified = false,
                    latencyMs = 700
                )
            ),
            pipedInstances = listOf(
                ExternalInstanceConfig("https://pipedapi.kavin.rocks", "US"),
                ExternalInstanceConfig("https://pipedapi.adminforge.de", "DE"),
                ExternalInstanceConfig("https://api.piped.private.coffee", "AT")
            ),
            invidiousInstances = listOf(
                ExternalInstanceConfig("https://inv.nadeko.net", "CL"),
                ExternalInstanceConfig("https://yewtu.be", "DE"),
                ExternalInstanceConfig("https://invidious.nerdvpn.de", "UA")
            )
        )
    }
}
