package com.otto.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * Behavioral port tests for [VadImpl] — the web Capture VAD, with a deterministic
 * clock (the JS dev hook `simulateLevel` paces chunks the same way: one 512-sample
 * 32 ms chunk per tick, the clock advancing with each fed chunk).
 */
class VadImplTest {

    private var clock = 0L
    private lateinit var events: RecordingEvents
    private lateinit var audio: StubAudioState
    private lateinit var vad: VadImpl

    @Before
    fun setUp() {
        clock = 0
        events = RecordingEvents()
        audio = StubAudioState()
        vad = VadImpl(VadConfig(), events, audio) { clock }
    }

    /** Sine of amplitude level*32767, one period per chunk → RMS = level/√2. */
    private fun chunk(level: Double, samples: Int = 512): ShortArray =
        ShortArray(samples) { i -> (level * 32767.0 * sin(2.0 * PI * i / samples)).toInt().toShort() }

    /** One chunk through the VAD; the chunk arrives at the end of its 32 ms slice, like a device buffer. */
    private fun feed(level: Double, samples: Int = 512) {
        vad.processChunk(chunk(level, samples))
        clock += samples * 1000L / VadImpl.TARGET_RATE
    }

    private fun feedSilence(chunks: Int) = repeat(chunks) { feed(0.0) }

    private fun feedVoiced(chunks: Int, level: Double) = repeat(chunks) { feed(level) }

    /** Silence until the turn closes; returns how many 32 ms chunks that took. */
    private fun countSilenceUntilClose(maxChunks: Int = 200): Int {
        var n = 0
        while (events.speechEnds.isEmpty() && n < maxChunks) {
            feed(0.0)
            n++
        }
        return n
    }

    // ---------------------------------------------------------------- tests --

    /** ONSET_MS=140: sustained voiced audio opens the turn and replays the preroll. */
    @Test
    fun sustainedVoicedAudioOpensTheTurnWithPreroll() {
        feedVoiced(5, 0.2) // 5 x 32 = 160 ms of unbroken voiced audio >= 140 ms

        assertTrue(vad.open)
        assertEquals(1, events.speechStarts.size)
        assertEquals(0, events.bargeIns)

        // The preroll holds the recent chunks (up to PREROLL_MS=320) so the first word is intact.
        val preroll = events.speechStarts[0]
        assertEquals(5, preroll.size)
        assertTrue(preroll.all { it.size == 512 })
        assertArrayEquals(chunk(0.2), preroll.last())

        // One orb level per chunk.
        assertEquals(5, events.levels.size)
    }

    /** MIN_UTTERANCE_MS=250: a held blip ends below the drop threshold. */
    @Test
    fun shortHoldBlipEndsBelowMinUtteranceMs() {
        vad.holdStart() // push-to-talk: barge-in first, then the turn opens
        assertEquals(1, events.bargeIns)
        assertEquals(1, events.speechStarts.size)
        assertTrue(vad.open)

        clock += 100 // a very short utterance
        assertTrue(vad.holdEnd())
        assertFalse(vad.open)

        assertEquals(1, events.speechEnds.size)
        val durationMs = events.speechEnds[0]
        assertTrue("blip durationMs=$durationMs must be droppable", durationMs in 1 until 250)
    }

    /** Endpointing: silence below the hysteresis threshold closes the turn after about silenceMs. */
    @Test
    fun silenceBelowHysteresisClosesAfterAboutSilenceMs() {
        feedSilence(10) // let the ~300 ms calibration learn a quiet room
        feedVoiced(5, 0.2) // onset: 140 ms of speech
        assertTrue(vad.open)
        feedVoiced(5, 0.2) // a little speech inside the turn
        assertEquals(5, events.chunks.size)

        val silenceChunks = countSilenceUntilClose()
        // Budget = silenceMs(550) + 0.16 s spoken * 70 ms/s ~= 561 ms -> ~18 chunks of 32 ms.
        assertTrue("closed after $silenceChunks silence chunks", silenceChunks in 15..25)
        assertEquals(1, events.speechEnds.size)
    }

    /** A mid-pause dip (between the silence threshold and the open threshold) resets the silence clock. */
    @Test
    fun midPauseDipKeepsTheTurnOpen() {
        feedSilence(10)
        feedVoiced(5, 0.2) // onset
        feedVoiced(5, 0.2) // spoken: budget ~561 ms

        feedSilence(10) // 320 ms of real silence: accumulating, not yet closing

        // rms ~0.0065 sits between the silence threshold (~0.0045) and the open
        // threshold (~0.0082): a dip, not silence.
        val dipLevel = 0.0092
        feedVoiced(10, dipLevel)

        // Dips reset the end-of-speech clock: with 320 + 320 + 320 ms of quiet/dip
        // since the words, a plain monologue would long have closed (budget ~561 ms).
        feedSilence(10)
        assertTrue(vad.open)
        assertEquals(0, events.speechEnds.size)

        // Plain silence afterwards still closes the turn.
        feedSilence(20)
        assertEquals(1, events.speechEnds.size)
        assertFalse(vad.open)
    }

    /** Barge-in: loud speech accumulates through the 300 ms playback guard and fires after it. */
    @Test
    fun bargeInWaitsOutThePlaybackGuard() {
        audio.speaking = true
        audio.playedForMs = 200L // playback just started: inside BARGE_IN_GUARD_MS=300

        feedSilence(10) // calibrate a quiet room
        feedVoiced(10, 0.3) // 320 ms of loud speech >= interruptMs 250
        assertEquals(0, events.bargeIns)
        assertFalse(vad.open)

        audio.playedForMs = 400L // guard passed: the accumulated speech fires now
        feed(0.3)
        assertEquals(1, events.bargeIns)
        assertTrue(vad.open)
        assertEquals(1, events.speechStarts.size)
    }

    /** While audio is actually playing the bar is 1.6x; in synthesis gaps only 1.35x. */
    @Test
    fun bargeInBarIsStricterWhileAudioIsPlaying() {
        audio.speaking = true
        audio.playedForMs = 400L // playing: bar = 1.6 x threshold

        feedSilence(10)
        // rms ~0.012: above 1.35x (~0.011), below 1.6x (~0.013) of the pickup threshold.
        feedVoiced(15, 0.017)
        assertEquals(0, events.bargeIns)
        assertFalse(vad.open)

        // Synthesis gap: Otto still owns the floor, but nothing is playing.
        audio.playedForMs = Long.MAX_VALUE
        feedVoiced(8, 0.017) // 256 ms >= interruptMs 250
        assertEquals(1, events.bargeIns)
        assertTrue(vad.open)
    }

    /** SILENCE_GROWTH_MS_PER_S=70: the more was said, the longer the pause budget. */
    @Test
    fun silenceBudgetGrowsWithSpokenSeconds() {
        // Short answer: 160 ms spoken -> budget ~= 550 + 11 = 561 ms.
        feedSilence(10)
        feedVoiced(5, 0.2) // onset
        feedVoiced(5, 0.2)
        assertTrue(vad.silenceBudget() in 550.0..620.0)
        val shortClose = countSilenceUntilClose()
        assertTrue(shortClose in 15..25)

        // Long monologue: 4.8 s spoken -> budget ~= 550 + 336 = 886 ms.
        setUp()
        feedSilence(10)
        feedVoiced(5, 0.2) // onset
        feedVoiced(150, 0.2)
        assertTrue(vad.silenceBudget() > 800.0)

        // Silence past the whole short-turn budget must not close a long one.
        feedSilence(shortClose + 3)
        assertTrue(vad.open)
        assertEquals(0, events.speechEnds.size)

        val longClose = shortClose + 3 + countSilenceUntilClose()
        assertTrue("long=$longClose short=$shortClose", longClose > shortClose + 8)
        assertEquals(1, events.speechEnds.size)
    }

    // ---------------------------------------------------------------- stubs --

    private class RecordingEvents : VadEvents {
        val levels = ArrayList<Float>()
        val speechStarts = ArrayList<List<ShortArray>>()
        val chunks = ArrayList<ShortArray>()
        val speechEnds = ArrayList<Long>()
        var bargeIns = 0

        override fun onLevel(level: Float) {
            levels.add(level)
        }

        override fun onSpeechStart(preroll: List<ShortArray>) {
            speechStarts.add(preroll)
        }

        override fun onChunk(chunk: ShortArray) {
            chunks.add(chunk)
        }

        override fun onSpeechEnd(durationMs: Long) {
            speechEnds.add(durationMs)
        }

        override fun onBargeIn() {
            bargeIns++
        }
    }

    private class StubAudioState : OttoAudioState {
        var speaking = false
        var playedForMs = Long.MAX_VALUE

        override fun ottoSpeaking(): Boolean = speaking

        override fun ottoPlayedForMs(): Long = playedForMs
    }
}
