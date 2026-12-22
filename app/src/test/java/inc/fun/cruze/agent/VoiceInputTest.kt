package inc.`fun`.cruze.agent

import org.junit.Assert.*
import org.junit.Test

class VoiceInputTest {
    private fun frame(amplitude: Int) = ShortArray(480) { if (it % 2 == 0) amplitude.toShort() else (-amplitude).toShort() }

    @Test fun endpointerWaitsForSpeechThenStopsOnPause() {
        val e = VoiceInput.Endpointer()
        repeat(20) { assertEquals(VoiceInput.Endpointer.State.WAITING, e.feed(frame(80))) }
        var state = VoiceInput.Endpointer.State.WAITING
        repeat(30) { state = e.feed(frame(5000)) }
        assertTrue(e.started)
        assertEquals(VoiceInput.Endpointer.State.SPEAKING, state)
        var frames = 0
        while (e.feed(frame(80)) != VoiceInput.Endpointer.State.DONE) frames++
        assertTrue("pause ends the turn in about a second", frames in 20..40)
    }

    @Test fun endpointerGivesUpWhenNobodySpeaks() {
        val e = VoiceInput.Endpointer()
        var state = VoiceInput.Endpointer.State.WAITING
        var frames = 0
        while (state == VoiceInput.Endpointer.State.WAITING && frames < 1000) { state = e.feed(frame(60)); frames++ }
        assertEquals(VoiceInput.Endpointer.State.NO_SPEECH, state)
        assertFalse(e.started)
    }

    @Test fun transcribersFollowProviderOrderAndSkipTextOnlyServices() {
        val list = VoiceInput.transcribers(listOf(
            ProviderConfig("a", "nvidia", "NVIDIA", "https://n/v1", listOf("k0"), listOf("m")),
            ProviderConfig("b", "groq", "Groq", "https://api.groq.com/openai/v1/", listOf("k1", "k2"), listOf("q")),
            ProviderConfig("c", "gemini", "Gemini", "https://g/openai", listOf("k3"), listOf("gemini-x", "y")),
            ProviderConfig("d", "openai", "OpenAI", "https://o/v1", listOf("k4"), listOf("g"), enabled = false)))
        assertEquals(listOf("k1", "k2", "k3"), list.map { it.key })
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", list[0].url)
        assertEquals("whisper-large-v3-turbo", list[0].model)
        assertEquals(VoiceInput.Transcriber.Kind.GEMINI_AUDIO, list[2].kind)
        assertEquals("https://g/openai/chat/completions", list[2].url)
        assertEquals("gemini-x", list[2].model)
    }

    @Test fun wavHeaderIsValid() {
        val wav = VoiceInput.wav(ByteArray(3200), 16000)
        assertEquals(3244, wav.size)
        assertEquals("RIFF", String(wav, 0, 4)); assertEquals("WAVE", String(wav, 8, 4)); assertEquals("data", String(wav, 36, 4))
    }

    @Test fun whisperNoiseIsIgnored() {
        assertTrue(VoiceInput.isNoise("Thank you."))
        assertFalse(VoiceInput.isNoise("Open YouTube"))
    }
}
