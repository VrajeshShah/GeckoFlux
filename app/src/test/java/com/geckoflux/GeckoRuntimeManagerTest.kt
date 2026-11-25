package com.geckoflux

import org.junit.Assert.assertEquals
import org.junit.Test

class GeckoRuntimeManagerTest {

    @Test
    fun testBuildAudioConfigYaml() {
        val expected = "prefs:\n  media.cubeb_latency_playback_ms: 100\n"
        assertEquals(expected, GeckoRuntimeManager.buildAudioConfigYaml())
        assertEquals(
            "prefs:\n  media.cubeb_latency_playback_ms: 150\n",
            GeckoRuntimeManager.buildAudioConfigYaml(150)
        )
    }
}
