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
}
