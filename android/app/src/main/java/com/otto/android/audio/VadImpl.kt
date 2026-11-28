package com.otto.android.audio

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Port of the browser Capture VAD (web/app.js `class Capture`, lines ~896-1250).
 * Every constant and branch mirrors the JS; comments there explain the reasoning.
 *
 * Fed 16 kHz mono PCM16 in 512-sample (32 ms) chunks, the same cadence as the
 * browser's AudioWorklet, so the timing constants hold unchanged.
 */
class VadImpl(
    override var config: VadConfig,
    private val events: VadEvents,
    private val audio: OttoAudioState,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : Vad {

    companion object {
        const val TARGET_RATE = 16000 // browser -> server PCM sample rate
        const val CAPTURE_CHUNK = 512 // 32 ms @ 16 kHz
        const val ONSET_MS = 140.0 // unbroken voiced audio before an utterance opens
        const val MIN_UTTERANCE_MS = 250L // blips shorter than this are dropped by the caller
        const val PREROLL_MS = 320.0 // audio kept before onset so the first word is intact
        const val ENDPOINT_SILENCE_RATIO = 0.55 // "silence" is below this share of the open threshold
        const val ENDPOINT_REARM_MS = 40.0 // speech this long after a dip restarts the end-of-speech clock
        const val BARGE_IN_MULTIPLIER = 1.6 // barge-in needs this much more level than a normal turn
        const val BARGE_IN_GAP_MULTIPLIER = 1.35 // …and synthesis gaps a bit less — but still above plain noise
        const val BARGE_IN_GUARD_MS = 300L // ignore the first 300 ms of playback: Otto's own tail reaches the mic
        const val ENDPOINT_FLOOR_RATIO = 1.25 // ...and never "silent" until we are this close to the room's floor
        const val MAX_UTTERANCE_MS = 120_000L // a turn always ends, even if the levels never settle
        const val SILENCE_GROWTH_MS_PER_S = 70.0 // every second spoken grows the pause budget by this…
        const val SILENCE_BUDGET_MAX_MS = 2600.0 // …but never past here — a real stop must still end the turn
        const val NOISE_FLOOR_FREEZE_MS = 300L // the room is not re-learned for this long after a turn closes
        const val PLAYBACK_TAIL_FREEZE_MS = 350L // nor for this long after Otto's playback stops
        const val NOISE_FLOOR_MIN = 0.0006
        const val NOISE_FLOOR_MAX = 0.02 // above this the pickup threshold would drown out speech
        const val SENSITIVITY_MULT_MAX = 4.5 // least sensitive end of the slider ("noisy room")
        const val SENSITIVITY_MULT_MIN = 1.9 // most sensitive end ("quiet room")
        const val SENSITIVITY_ABS_CEIL = 0.012 // absolute level floor, least sensitive end
        const val SENSITIVITY_ABS_FLOOR = 0.005 // absolute level floor, most sensitive end
    }

    /** One held-back chunk in the preroll ring (JS: `{ chunk, ms }`). */
    private class PrerollItem(val chunk: ShortArray, val ms: Double)

    // Field names mirror the JS Capture so the two stay diffable.
    private var noiseFloor = 0.0035
    private var wasOttoSpeaking = false
    private var calibrating = 300.0 // learn the room from the first ~300 ms of capture
    private val preroll = ArrayList<PrerollItem>()
    private var prerollMs = 0.0
    private var level = 0.0
    private var openAt = 0L // performance.now() of the moment the turn opened

    override var open = false
        private set
    private var openThreshold = 0.0 // level threshold of the frame that opened the turn (endpointing reference)
    private var speechAcc = 0.0
    private var voiceRun = 0.0 // ms of continuous re-voicing inside an open turn
    private var speechMs = 0.0 // total voiced ms in this turn — drives the adaptive pause budget
    private var silenceAcc = 0.0
    private var bargeAcc = 0.0 // ms of continuous speech loud enough to interrupt Otto
    private var floorFreezeUntil = 0L
    private var forceHold = false

    /** Pickup threshold: max(floor * sensitivity multiplier, absolute floor) — JS `threshold()`. */
    fun threshold(): Double {
        val sensitivity = config.sensitivity.coerceIn(0, 100) / 100.0
        val multiplier = SENSITIVITY_MULT_MAX - sensitivity * (SENSITIVITY_MULT_MAX - SENSITIVITY_MULT_MIN)
        val absoluteMin = SENSITIVITY_ABS_CEIL - sensitivity * (SENSITIVITY_ABS_CEIL - SENSITIVITY_ABS_FLOOR)
        return max(noiseFloor * multiplier, absoluteMin)
    }

    /** One VAD tick. Every chunk — captured or simulated — comes through here. */
    override fun processChunk(chunk: ShortArray) {
        if (chunk.isEmpty()) return
        val durationMs = chunk.size / TARGET_RATE.toDouble() * 1000.0
        var sum = 0.0
        for (s in chunk) {
            val value = s / 32768.0
            sum += value * value
        }
        val rms = sqrt(sum / chunk.size)
        val target = clamp((rms / 0.05).pow(0.7), 0.0, 1.0)
        level = level * 0.7 + target * 0.3
        events.onLevel(level.toFloat())

        pushPreroll(chunk, durationMs)
        val openThreshold = threshold()
        val voiced = rms >= openThreshold
        // The room is never re-learned while Otto is talking: his own voice reaching
        // the mic would teach the VAD that speech is noise, inflating every threshold
        // until barge-in becomes impossible and turns close mid-word.
        val ottoSpeaking = audio.ottoSpeaking()
        if (wasOttoSpeaking && !ottoSpeaking) {
            // playback just stopped — the speaker tail is still in the room
            floorFreezeUntil = max(floorFreezeUntil, nowMs() + PLAYBACK_TAIL_FREEZE_MS)
        }
        wasOttoSpeaking = ottoSpeaking
        val floorFrozen = open || ottoSpeaking || nowMs() < floorFreezeUntil

        when {
            calibrating > 0.0 -> {
                calibrating -= durationMs
                // Learn the room from the first ~300 ms, but never let a noisy start
                // push the floor high enough to hide speech.
                noiseFloor = clamp(max(noiseFloor * 0.7, rms * 0.9), NOISE_FLOOR_MIN, 0.02)
            }
            !voiced && !floorFrozen ->
                // quiet room: the floor eases toward the ambient level
                noiseFloor = clamp(noiseFloor * 0.985 + rms * 0.015, NOISE_FLOOR_MIN, NOISE_FLOOR_MAX)
            !open && voiced && !floorFrozen ->
                // bursty room: loud-but-ambient frames lift the floor very slowly, so the
                // pickup threshold converges on the room's real noise; real speech lifts it
                // negligibly for the ~140 ms before the turn opens.
                noiseFloor = clamp(noiseFloor * 0.9985 + rms * 0.0015, NOISE_FLOOR_MIN, NOISE_FLOOR_MAX)
            open && rms < openThreshold ->
                // while tracking speech: learn only from frames below the pickup level,
                // very slowly — this is what lets a turn end in a room with a steady hiss
                noiseFloor = clamp(noiseFloor * 0.995 + rms * 0.005, NOISE_FLOOR_MIN, NOISE_FLOOR_MAX)
        }

        if (!open) {
            if (ottoSpeaking) {
                // Interrupting Otto uses its own rule: sustained speech above the pickup
                // level, and nothing at all during the guard after playback starts.
                speechAcc = 0.0
                // While audio is actually playing the bar is stricter (1.6x) so a cough or
                // a keystroke doesn't cut Otto off — but during the gaps between synthesis
                // batches the user is talking into silence; a normal voice must interrupt.
                val playing = audio.ottoPlayedForMs() != Long.MAX_VALUE
                val bar = if (playing) BARGE_IN_MULTIPLIER else BARGE_IN_GAP_MULTIPLIER
                bargeAcc = if (rms >= openThreshold * bar) bargeAcc + durationMs else 0.0
                if (bargeAcc >= config.interruptMs && audio.ottoPlayedForMs() >= BARGE_IN_GUARD_MS) {
                    events.onBargeIn()
                    beginSpeech()
                }
                return
            }

            bargeAcc = 0.0
            // The whole onset window must be voiced: one loud frame never opens the mic.
            speechAcc = if (voiced) speechAcc + durationMs else 0.0

            if (forceHold || speechAcc >= ONSET_MS) beginSpeech()
            return
        }

        events.onChunk(chunk)
        // Hysteresis: "silence" is below ENDPOINT_SILENCE_RATIO of the threshold that opened
        // the turn — but never below the live noise floor, or a hissy room would hold the
        // turn open forever (the AGC/floor trap).
        val silenceThreshold = max(
            openThreshold * ENDPOINT_SILENCE_RATIO,
            noiseFloor * ENDPOINT_FLOOR_RATIO,
        )
        if (voiced) {
            voiceRun += durationMs
            speechMs += durationMs
            if (voiceRun >= ENDPOINT_REARM_MS) silenceAcc = 0.0 // speech again: restart the clock
        } else if (rms >= silenceThreshold) {
            voiceRun = 0.0
            silenceAcc = 0.0 // a dip, not silence: keep the turn open
        } else {
            voiceRun = 0.0
            silenceAcc += durationMs
        }
        val openFor = nowMs() - (if (openAt != 0L) openAt else 0L)
        if (openFor >= MAX_UTTERANCE_MS) {
            endSpeech()
            return
        }
        if (!forceHold && silenceAcc >= silenceBudget()) endSpeech()
    }

    /**
     * End-of-turn pause budget: grows with how much has been said, so a long monologue
     * survives natural thinking pauses while a quick command stays snappy.
     */
    fun silenceBudget(): Double {
        val base = config.silenceMs.toDouble()
        val growth = (speechMs / 1000.0) * SILENCE_GROWTH_MS_PER_S
        return clamp(base + growth, base, SILENCE_BUDGET_MAX_MS)
    }

    private fun pushPreroll(chunk: ShortArray, ms: Double) {
        preroll.add(PrerollItem(chunk, ms))
        prerollMs += ms
        while (preroll.size > 1 && prerollMs - preroll[0].ms >= PREROLL_MS) {
            prerollMs -= preroll[0].ms
            preroll.removeAt(0)
        }
    }

    private fun beginSpeech() {
        if (open) return
        open = true
        openAt = nowMs()
        openThreshold = threshold()
        speechAcc = 0.0
        silenceAcc = 0.0
        speechMs = 0.0
        voiceRun = 0.0
        bargeAcc = 0.0
        val chunks = preroll.map { it.chunk }
        preroll.clear()
        prerollMs = 0.0
        events.onSpeechStart(chunks)
    }

    private fun endSpeech() {
        if (!open) return
        open = false
        val durationMs = nowMs() - openAt
        speechAcc = 0.0
        silenceAcc = 0.0
        speechMs = 0.0
        voiceRun = 0.0
        bargeAcc = 0.0
        openThreshold = 0.0
        floorFreezeUntil = nowMs() + NOISE_FLOOR_FREEZE_MS
        preroll.clear()
        prerollMs = 0.0
        events.onSpeechEnd(durationMs)
    }

    /** Push-to-talk: flush playback first (so the wire sees barge-in before utterance.start), then open. */
    override fun holdStart() {
        forceHold = true
        events.onBargeIn()
        beginSpeech()
    }

    override fun holdEnd(): Boolean {
        val wasHolding = forceHold
        forceHold = false
        if (open) endSpeech()
        return wasHolding
    }

    /**
     * Clear turn state, keep the noise floor — JS `resetVad()` plus the bits the browser
     * resets in `start()` (preroll, force hold, ~300 ms calibration), since MicEngineImpl
     * calls this when capture begins.
     */
    override fun reset() {
        open = false
        openThreshold = 0.0
        speechAcc = 0.0
        voiceRun = 0.0
        speechMs = 0.0
        silenceAcc = 0.0
        bargeAcc = 0.0
        forceHold = false
        preroll.clear()
        prerollMs = 0.0
        calibrating = 300.0
    }

    /** JS clamp: Math.min(hi, Math.max(lo, v)) — never throws when lo > hi. */
    private fun clamp(v: Double, lo: Double, hi: Double): Double = if (v < lo) lo else if (v > hi) hi else v
}
