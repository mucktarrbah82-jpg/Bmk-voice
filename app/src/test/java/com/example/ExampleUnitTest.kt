package com.example

import org.junit.Assert.assertEquals
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun audioEngineConstants_matchSpec() {
        assertEquals(44100, VoiceBoomAudioEngine.SAMPLE_RATE)
        assertEquals("bmk_voice.mp3", VoiceBoomAudioEngine.RECORDING_FILE_NAME)
    }
}
