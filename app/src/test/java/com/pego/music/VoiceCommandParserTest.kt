package com.pego.music

import com.pego.music.core.nativebridge.PegoRustCore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandParserTest {

    @Test
    fun `parses spanish playlist command with shuffle`() {
        val json = PegoRustCore.nativeParseVoiceCommandJson(
            rawQuery = "pon la lista de reproducción gym y reproduce en modo aleatorio",
            mediaFocus = "",
            extraArtist = "",
            extraTitle = "",
            extraPlaylist = ""
        )
        val obj = JSONObject(json)
        assertEquals("playPlaylist", obj.getString("action"))
        assertEquals("gym", obj.getString("query"))
        assertTrue(obj.getBoolean("shuffle"))
    }

    @Test
    fun `parses song first and generate playlist command`() {
        val json = PegoRustCore.nativeParseVoiceCommandJson(
            rawQuery = "reproduce Blinding Lights primero y genera a partir de esta una lista de reproducción",
            mediaFocus = "",
            extraArtist = "",
            extraTitle = "",
            extraPlaylist = ""
        )
        val obj = JSONObject(json)
        assertEquals("playSongAndRadio", obj.getString("action"))
        assertEquals("blinding lights", obj.getString("query"))
    }

    @Test
    fun `parses artist voice command with shuffle`() {
        val json = PegoRustCore.nativeParseVoiceCommandJson(
            rawQuery = "pon música de Bad Bunny en aleatorio",
            mediaFocus = "",
            extraArtist = "",
            extraTitle = "",
            extraPlaylist = ""
        )
        val obj = JSONObject(json)
        assertEquals("playArtist", obj.getString("action"))
        assertEquals("bad bunny", obj.getString("artist"))
        assertTrue(obj.getBoolean("shuffle"))
    }

    @Test
    fun `matches local playlist phonetically with spanish voice typos`() {
        val playlistsJson = """
            [
              {"id": 1, "name": "Gym Pesado", "trackCount": 22},
              {"id": 2, "name": "Chill Noche", "trackCount": 14}
            ]
        """.trimIndent()
        val tracksJson = """
            [
              {"id": "t1", "title": "Blinding Lights", "cleanTitle": "Blinding Lights", "artist": "The Weeknd", "album": "After Hours", "downloaded": true}
            ]
        """.trimIndent()

        val matchJson = PegoRustCore.nativeMatchLocalLibraryJson("jim pesado", playlistsJson, tracksJson, 5)
        val obj = JSONObject(matchJson)
        val topPl = obj.getJSONArray("topPlaylists").getJSONObject(0)
        assertEquals(1L, topPl.getLong("id"))
        assertTrue(topPl.getDouble("score") >= 0.90)
    }

    @Test
    fun `compares requested songs against local downloaded library`() {
        val requestedJson = """["Blinding Lights", "Starboy", "Bohemian Rhapsody"]"""
        val tracksJson = """
            [
              {"id": "t1", "title": "Blinding Lights", "cleanTitle": "Blinding Lights", "artist": "The Weeknd", "album": "", "downloaded": true},
              {"id": "t2", "title": "Starboy", "cleanTitle": "Starboy", "artist": "The Weeknd", "album": "", "downloaded": true}
            ]
        """.trimIndent()

        val reportJson = PegoRustCore.nativeCompareRequestedSongsJson(requestedJson, tracksJson)
        val obj = JSONObject(reportJson)
        assertEquals(3, obj.getInt("totalRequested"))
        assertEquals(2, obj.getInt("foundDownloadedCount"))
        assertEquals(1, obj.getInt("missingCount"))
    }

    @Test
    fun `detects Oye PEGO wake word phonetically and extracts trailing command`() {
        val json = PegoRustCore.nativeDetectWakeWordJson(
            transcript = "Oye peggo pon la playlist gym en aleatorio",
            customWakeWord = "Oye PEGO"
        )
        val obj = JSONObject(json)
        assertTrue(obj.getBoolean("triggered"))
        assertTrue(obj.getDouble("score") >= 0.90)
        assertEquals("pon la playlist gym en aleatorio", obj.getString("commandAfterWake"))
    }

    @Test
    fun `voice match enrolls 3 samples and distinguishes same vs different phrase via JNI`() {
        fun synth(freqs: List<Pair<Double, Int>>, amp: Double): ShortArray {
            val total = 3200 + freqs.sumOf { it.second }
            val out = ShortArray(total)
            var idx = 1600
            for ((f, dur) in freqs) {
                for (i in 0 until dur) {
                    val t = i / 16000.0
                    val env = Math.pow(kotlin.math.sin(Math.PI * i / dur), 0.4)
                    val sig = 0.55 * kotlin.math.sin(2.0 * Math.PI * f * t) +
                        0.30 * kotlin.math.sin(2.0 * Math.PI * f * 2.7 * t) +
                        0.15 * kotlin.math.sin(2.0 * Math.PI * f * 5.1 * t)
                    out[idx++] = (sig * env * amp * 26000.0).toInt().coerceIn(-32767, 32767).toShort()
                }
            }
            return out
        }

        val s1 = synth(listOf(260.0 to 2400, 420.0 to 2200, 310.0 to 2400, 210.0 to 2600), 0.85)
        val s2 = synth(listOf(265.0 to 2500, 415.0 to 2300, 305.0 to 2300, 215.0 to 2500), 0.72)
        val s3 = synth(listOf(255.0 to 2300, 425.0 to 2100, 315.0 to 2500, 205.0 to 2700), 0.90)

        val templates = org.json.JSONArray()
        for (s in listOf(s1, s2, s3)) {
            val res = JSONObject(PegoRustCore.nativeExtractVoiceSampleJson(s))
            assertTrue(res.getBoolean("accepted"))
            templates.put(res.getJSONObject("template"))
        }

        val profileJson = PegoRustCore.nativeBuildVoiceProfileJson("Oye PEGO", templates.toString())!!
        val sameLive = synth(listOf(262.0 to 2200, 418.0 to 2100, 308.0 to 2250, 212.0 to 2400), 0.55)
        val hit = JSONObject(PegoRustCore.nativeMatchLiveVoiceJson(sameLive, profileJson, 0.0f))
        assertTrue(hit.getBoolean("matched"))

        val diffLive = synth(listOf(780.0 to 2600, 190.0 to 2200, 920.0 to 2500, 650.0 to 2200), 0.80)
        val miss = JSONObject(PegoRustCore.nativeMatchLiveVoiceJson(diffLive, profileJson, 0.0f))
        assertTrue(!miss.getBoolean("matched"))
    }

    @Test
    fun `parses top-rated artist, top-rated playlist, and question-only LLM routing`() {
        val topArtist = JSONObject(
            PegoRustCore.nativeParseVoiceCommandJson("pon las mejores canciones de Daft Punk", "", "", "", "")
        )
        assertEquals("playTopArtist", topArtist.getString("action"))
        assertEquals("daft punk", topArtist.getString("artist"))

        val topPlaylist = JSONObject(
            PegoRustCore.nativeParseVoiceCommandJson("pon las mejores canciones de la playlist gym", "", "", "", "")
        )
        assertEquals("playTopPlaylist", topPlaylist.getString("action"))
        assertEquals("gym", topPlaylist.getString("query"))

        val question = JSONObject(
            PegoRustCore.nativeParseVoiceCommandJson("¿Cuál es el mejor álbum de Daft Punk?", "", "", "", "")
        )
        assertEquals("askQuestion", question.getString("action"))
    }
}
