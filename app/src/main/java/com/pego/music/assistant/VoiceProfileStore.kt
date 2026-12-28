package com.pego.music.assistant

import android.content.Context
import org.json.JSONObject
import java.io.File

data class VoiceProfileSummary(
    val wakeWord: String,
    val sampleCount: Int,
    val selfConsistency: Float,
    val recommendedThreshold: Float
)

/**
 * Process-safe file-backed store for the user's enrolled Voice Match profile
 * (readable cleanly from both `com.pego.music` main process and `com.pego.music:oye_pego`).
 */
object VoiceProfileStore {
    private const val PROFILE_FILE = "oye_pego_voice_profile.json"
    private const val SENSITIVITY_FILE = "oye_pego_sensitivity.txt"

    fun hasProfile(context: Context): Boolean {
        val f = File(context.filesDir, PROFILE_FILE)
        return f.exists() && f.length() > 50L
    }

    fun loadProfileJson(context: Context): String? {
        val f = File(context.filesDir, PROFILE_FILE)
        if (!f.exists() || f.length() < 50L) return null
        return runCatching { f.readText() }.getOrNull()
    }

    fun loadSummary(context: Context): VoiceProfileSummary? {
        val json = loadProfileJson(context) ?: return null
        return runCatching {
            val obj = JSONObject(json)
            val templates = obj.optJSONArray("templates")
            VoiceProfileSummary(
                wakeWord = obj.optString("wakeWord", "Oye PEGO"),
                sampleCount = templates?.length() ?: 0,
                selfConsistency = obj.optDouble("selfConsistency", 0.8).toFloat(),
                recommendedThreshold = obj.optDouble("recommendedThreshold", 0.74).toFloat()
            )
        }.getOrNull()
    }

    fun saveProfileJson(context: Context, profileJson: String) {
        val f = File(context.filesDir, PROFILE_FILE)
        runCatching { f.writeText(profileJson) }
    }

    fun clearProfile(context: Context) {
        runCatching { File(context.filesDir, PROFILE_FILE).delete() }
    }

    /**
     * Sensitivity offset in [-0.06f, +0.06f]:
     * -0.05f = Estricto (ambientes muy ruidosos)
     *  0.00f = Normal (recomendado)
     * +0.05f = Sensible (voz más suave / lejos)
     */
    fun loadSensitivity(context: Context): Float {
        val f = File(context.filesDir, SENSITIVITY_FILE)
        if (!f.exists()) return 0.0f
        return runCatching { f.readText().trim().toFloat().coerceIn(-0.08f, 0.08f) }
            .getOrDefault(0.0f)
    }

    fun saveSensitivity(context: Context, offset: Float) {
        val f = File(context.filesDir, SENSITIVITY_FILE)
        runCatching { f.writeText(offset.coerceIn(-0.08f, 0.08f).toString()) }
    }
}
