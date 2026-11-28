package com.otto.android.audio

/**
 * Contracts between the session brain (otto.android.core.OttoClient) and the
 * audio engines. Implementations port the browser behaviour from web/app.js:
 *  - MicEngine + Vad  ≈ class Capture  (web/app.js:896)
 *  - Speaker          ≈ class Player   (web/app.js:586)
 *
 * All mic audio is PCM16 mono 16 kHz in 512-sample (32 ms) chunks — the same
 * cadence as the browser's AudioWorklet, so the ported timing constants hold.
 */

/** VAD tuning knobs; the UI mutates these live. */
data class VadConfig(
    val sensitivity: Int = 55, // 0..100 slider, browser default 55
    val silenceMs: Int = 550, // end-of-speech base budget (200..2000)
    val interruptMs: Int = 250, // barge-in window (150..600)
)

/** Events emitted by the VAD — mirrors Capture's handlers. */
interface VadEvents {
    /** 0..1 smoothed mic level, every chunk (~32 ms) — drives the orb. */
    fun onLevel(level: Float)

    /** Speech onset: the mic opened a turn. `preroll` holds up to 320 ms of audio before onset. */
    fun onSpeechStart(preroll: List<ShortArray>)

    /** A live chunk of speech audio (only while the turn is open). */
    fun onChunk(chunk: ShortArray)

    /** Turn ended (VAD silence or hold released). durationMs < 250 ms must be dropped by the caller. */
    fun onSpeechEnd(durationMs: Long)

    /** Sustained speech interrupted the assistant — caller flushes playback before this returns. */
    fun onBargeIn()
}

/** Answers the VAD needs about the assistant's audio ownership. */
interface OttoAudioState {
    /** True while playback is queued/playing or a turn is in flight (speaking/thinking). */
    fun ottoSpeaking(): Boolean

    /** ms playback has been busy, or Long.MAX_VALUE when nothing plays. */
    fun ottoPlayedForMs(): Long
}

/**
 * The pure VAD state machine. Fed 16 kHz PCM16 chunks (512 samples each);
 * decides speech onset, endpointing (hysteresis + adaptive silence budget),
 * and barge-in. No Android APIs — fully unit-testable.
 *
 * Constants and semantics must match web/app.js lines 60-100 and the Capture
 * class (onset 140 ms, preroll 320 ms, blip drop 250 ms, endpoint ratio 0.55,
 * barge 1.6x/1.35x + 300 ms guard, noise floor adaptation with freeze windows,
 * silence budget growth 70 ms/s capped at 2600 ms).
 */
interface Vad {
    /** Live-updatable knobs (sensitivity / silenceMs / interruptMs). */
    var config: VadConfig

    /** True while an utterance is open. */
    val open: Boolean

    /** One chunk through the state machine. */
    fun processChunk(chunk: ShortArray)

    /** Push-to-talk: emits onBargeIn (so playback flushes first), then opens the
     *  utterance immediately; VAD silence is ignored until holdEnd. */
    fun holdStart()

    /** Release push-to-talk; closes the utterance if open. Returns true if a hold was active. */
    fun holdEnd(): Boolean

    /** Reset turn state (keep the noise floor). */
    fun reset()
}

/**
 * Microphone capture: AudioRecord at 16 kHz mono PCM16 in 512-sample chunks.
 * Runs its own reader coroutine while started; every chunk goes through the VAD.
 * Use VOICE_COMMUNICATION when an echo canceler exists (barge-in needs it),
 * VOICE_RECOGNITION otherwise (like the browser's autoGainControl:false).
 */
interface MicEngine {
    val running: Boolean

    /** Must be called after RECORD_AUDIO is granted. Idempotent. */
    fun start()

    fun stop()

    /** Push-to-talk passthrough to the VAD. */
    fun holdStart(): Boolean

    fun holdEnd(): Boolean
}

/**
 * Streaming PCM speaker — port of the browser Player:
 *  - segments keyed by seq, bracketed by handleStart/handleEnd
 *  - leading-silence trim on the first chunk of a segment (AUDIO_TRIM_*)
 *  - 6 ms edge fades so joins carry no click
 *  - cancelFrom(fromSeq) drops every queued/scheduled segment >= fromSeq
 *  - flush() silences everything immediately (barge-in) and makes stale
 *    segments ignorable (minSeq bumps past seqHigh)
 *  - when the queue drains and the track finishes, after a 260 ms grace,
 *    onDrained(seqHigh) fires exactly once per turn (client -> playback.idle)
 *  - outputLevel() ~0..1 for the orb while speaking
 */
interface Speaker {
    /** Fired when every queued segment has finished playing; carries the highest played seq. */
    var onDrained: ((seqHigh: Int) -> Unit)?

    fun isPlaying(): Boolean

    /** How long playback has been busy; Long.MAX_VALUE when idle. */
    fun playedForMs(): Long

    fun handleStart(seq: Int, sampleRate: Int)

    fun handleFrame(seq: Int, sampleRate: Int, index: Int, pcm: ShortArray)

    fun handleEnd(seq: Int)

    /** cancel.audio {fromSeq} — drop segments >= fromSeq now. */
    fun cancelFrom(fromSeq: Int)

    /** Local barge-in flush: silence everything and ignore stale segments. */
    fun flush()

    /** ~0..1 output level for the UI. */
    fun outputLevel(): Float

    /** Free the AudioTrack. */
    fun release()
}

/** The three audio engines, wired together at construction time. */
class AudioStack(
    val mic: MicEngine,
    val vad: Vad,
    val speaker: Speaker,
)
