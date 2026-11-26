package com.geckoflux

import org.junit.Assert.assertEquals
import org.junit.Test

class GeckoRuntimeManagerTest {

    @Test
    fun testBuildAudioConfigYaml() {
        val expected = "prefs:\n  media.cubeb.sandbox: false\n  media.cubeb_latency_playback_ms: 200\n"
        assertEquals(expected, GeckoRuntimeManager.buildAudioConfigYaml())
        assertEquals(
            "prefs:\n  media.cubeb.sandbox: true\n  media.cubeb_latency_playback_ms: 150\n",
            GeckoRuntimeManager.buildAudioConfigYaml(latencyMs = 150, sandboxEnabled = true)
        )
    }
}
