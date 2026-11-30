package com.otto.android.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Microphone capture: AudioRecord at 16 kHz mono PCM16, read in exactly
 * 512-sample (32 ms) chunks — the same cadence as the browser's AudioWorklet,
 * so the ported VAD timing constants hold.
 *
 * VOICE_COMMUNICATION + echo canceler + noise suppressor when the device has an
 * AcousticEchoCanceler (barge-in needs it); VOICE_RECOGNITION otherwise — like the
 * browser's `autoGainControl: false`, because AGC ramps the gain up in silence and
 * makes a quiet room look like speech.
 */
class MicEngineImpl(
    private val vad: Vad,
    private val scope: CoroutineScope,
) : MicEngine {

    companion object {
        private const val TAG = "MicEngine"
        const val SAMPLE_RATE = 16000 // TARGET_RATE in web/app.js
        const val CHUNK_SAMPLES = 512 // CAPTURE_CHUNK in web/app.js — 32 ms @ 16 kHz
    }

    private val micLock = Any()

    @Volatile
    private var runningField = false
    override val running: Boolean
        get() = runningField

    private var record: AudioRecord? = null
    private var readerJob: Job? = null

    /** Must be called after RECORD_AUDIO is granted. Idempotent; never blocks the caller. */
    override fun start() {
        synchronized(micLock) {
            if (runningField) return
            val minBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            // Room for the hardware's requirement plus two 32 ms chunks.
            val bufferBytes = maxOf(if (minBytes > 0) minBytes else 0, CHUNK_SAMPLES * 2 * 2)
            val echoCancelAvailable = try {
                AcousticEchoCanceler.isAvailable()
            } catch (e: RuntimeException) {
                false
            }
            val source = if (echoCancelAvailable) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            Log.d(
                TAG,
                "start: source=$source minBytes=$minBytes bufferBytes=$bufferBytes " +
                    "echoCancelAvailable=$echoCancelAvailable"
            )
            val rec = try {
                AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: RuntimeException) {
                Log.d(TAG, "start: AudioRecord constructor threw: ${e.message}")
                null // mic busy or permission missing: nothing to start
            } ?: run {
                Log.d(TAG, "start: AudioRecord constructor returned null")
                runningField = false
                return
            }
            Log.d(TAG, "start: AudioRecord constructed, state=${rec.state}")
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                // Constructor succeeded but the device did not hand us a mic (busy).
                Log.d(TAG, "start: AudioRecord not initialized (state=${rec.state}) — releasing")
                try {
                    rec.release()
                } catch (e: RuntimeException) {
                }
                return
            }
            if (echoCancelAvailable) {
                // Each effect is its own gamble on device support: guard create and enable.
                try {
                    val canceler = AcousticEchoCanceler.create(rec.audioSessionId)
                    if (canceler != null) {
                        try {
                            canceler.enabled = true
                        } catch (e: RuntimeException) {
                        }
                    }
                } catch (e: RuntimeException) {
                }
                try {
                    val suppressor = NoiseSuppressor.create(rec.audioSessionId)
                    if (suppressor != null) {
                        try {
                            suppressor.enabled = true
                        } catch (e: RuntimeException) {
                        }
                    }
                } catch (e: RuntimeException) {
                }
            }
            record = rec
            runningField = true
            Log.d(TAG, "start: mic running, launching readLoop")
            // Fresh capture session: fresh VAD (browser `Capture.start()` calls resetVad()).
            vad.reset()
            readerJob = scope.launch(Dispatchers.IO) {
                readLoop(rec)
            }
        }
    }

    private fun readLoop(rec: AudioRecord) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        var chunks = 0L
        try {
            try {
                rec.startRecording()
            } catch (e: RuntimeException) {
                Log.d(TAG, "readLoop: startRecording threw: ${e.message}")
                stop()
                return
            }
            Log.d(TAG, "readLoop: startRecording ok, state=${rec.state}")
            while (runningField && coroutineIsActive()) {
                val count = try {
                    rec.read(buffer, 0, buffer.size)
                } catch (e: RuntimeException) {
                    Log.d(TAG, "readLoop: read threw after $chunks chunks: ${e.message}")
                    -1 // mic went away mid-read
                }
                if (count <= 0) {
                    Log.d(TAG, "readLoop: read returned $count after $chunks chunks — stopping")
                    stop() // mic busy or invalid: mark not running and give the device up
                    return
                }
                chunks++
                if (chunks % 100L == 0L) Log.d(TAG, "readLoop: $chunks chunks read")
                // The VAD hands chunks to the wire — never reuse the buffer under it.
                vad.processChunk(if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count))
            }
            Log.d(TAG, "readLoop: loop ended after $chunks chunks (running=$runningField)")
        } catch (e: RuntimeException) {
            Log.d(TAG, "readLoop: unexpected exception after $chunks chunks: ${e.message}")
            stop()
        }
    }

    private fun coroutineIsActive(): Boolean = readerJob?.isActive ?: true

    override fun stop() {
        synchronized(micLock) {
            runningField = false
            readerJob?.cancel()
            readerJob = null
            record?.let { rec ->
                try {
                    rec.stop()
                } catch (e: RuntimeException) {
                }
                try {
                    rec.release()
                } catch (e: RuntimeException) {
                }
            }
            record = null
        }
    }

    /** Push-to-talk passthrough to the VAD; true when the utterance opened.
     *  Self-sufficient: the orb hold starts capture if it isn't running yet
     *  (start() is idempotent, guarded by micLock). */
    override fun holdStart(): Boolean {
        if (!runningField) {
            Log.d(TAG, "holdStart: mic not running — starting it")
            start()
        }
        vad.holdStart()
        return vad.open
    }

    override fun holdEnd(): Boolean = vad.holdEnd()
}
