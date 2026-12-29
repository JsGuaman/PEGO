package com.pego.music

import com.pego.music.core.update.AppUpdateManager
import com.pego.music.data.extractor.AudioSourceConfigManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSourceConfigManagerTest {

    @Test
    fun parseConfigJson_readsInnerTubePipedAndInvidiousCorrectly() {
        val sampleJson = """
            {
              "schema_version": 1,
              "updated_at": "2026-12-29T03:42:12Z",
              "soundcloud_fallback_enabled": true,
              "innertube_clients": [
                {
                  "name": "ANDROID",
                  "client_name": "ANDROID",
                  "client_version": "20.10.38",
                  "client_id": "3",
                  "user_agent": "com.google.android.youtube/20.10.38",
                  "verified": true,
                  "latency_ms": 210,
                  "enabled": true
                },
                {
                  "name": "IOS",
                  "client_name": "IOS",
                  "client_version": "20.10.4",
                  "client_id": "5",
                  "user_agent": "com.google.ios.youtube/20.10.4",
                  "verified": false,
                  "latency_ms": 9999,
                  "enabled": true
                }
              ],
              "piped_instances": [
                {"url": "https://pipedapi.kavin.rocks/", "region": "US", "verified": true, "latency_ms": 180}
              ],
              "invidious_instances": [
                {"url": "https://yt.chocolatemoo53.com", "region": "US", "verified": true, "latency_ms": 300}
              ]
            }
        """.trimIndent()

        val parsed = AudioSourceConfigManager.parseConfigJson(sampleJson)
        assertNotNull(parsed)
        assertEquals("2026-12-29T03:42:12Z", parsed!!.updatedAt)
        assertTrue(parsed.soundcloudFallbackEnabled)
        assertEquals(2, parsed.innertubeClients.size)
        assertEquals("ANDROID", parsed.innertubeClients[0].name)
        assertEquals(1, parsed.pipedInstances.size)
        assertEquals("https://pipedapi.kavin.rocks", parsed.pipedInstances[0].url)
        assertEquals(1, parsed.invidiousInstances.size)
        assertEquals("https://yt.chocolatemoo53.com", parsed.invidiousInstances[0].url)
    }

    @Test
    fun parseConfigJson_rejectsMalformedOrEmptyPayload() {
        assertNull(AudioSourceConfigManager.parseConfigJson("{}"))
        assertNull(AudioSourceConfigManager.parseConfigJson("not json"))
    }

    @Test
    fun healthTracker_demotesFailingClientAndPromotesHealthyClient() {
        val manager = AudioSourceConfigManager(context = null, httpClient = OkHttpClient())
        val initial = manager.orderedInnerTubeClients()
        assertTrue(initial.size >= 2)
        val firstName = initial.first().name
        val secondName = initial[1].name

        // Fail the first client twice -> triggers cooldown
        manager.recordFailure("it:$firstName")
        assertFalse(manager.isInCooldown("it:$firstName"))
        manager.recordFailure("it:$firstName")
        assertTrue(manager.isInCooldown("it:$firstName"))

        // Succeed on second client -> promoted to top
        manager.recordSuccess("it:$secondName")

        val reordered = manager.orderedInnerTubeClients()
        assertEquals(secondName, reordered.first().name)
        assertEquals(firstName, reordered.last().name)
    }

    @Test
    fun appUpdateManager_semverComparisonWorksForV110() {
        assertTrue(AppUpdateManager.isNewerVersion("v1.1.0", "1.0.0"))
        assertTrue(AppUpdateManager.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(AppUpdateManager.isNewerVersion("v2.0.0", "1.9.9"))
        assertFalse(AppUpdateManager.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(AppUpdateManager.isNewerVersion("v1.0.0", "1.1.0"))
    }
}
