package com.otto.android.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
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
            val rec = try {
                AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: RuntimeException) {
                null // mic busy or permission missing: nothing to start
            } ?: run {
                runningField = false
                return
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                // Constructor succeeded but the device did not hand us a mic (busy).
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
            // Fresh capture session: fresh VAD (browser `Capture.start()` calls resetVad()).
            vad.reset()
            readerJob = scope.launch(Dispatchers.IO) {
                readLoop(rec)
            }
        }
    }

    private fun readLoop(rec: AudioRecord) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        try {
            try {
                rec.startRecording()
            } catch (e: RuntimeException) {
                stop()
                return
            }
            while (runningField && coroutineIsActive()) {
                val count = try {
                    rec.read(buffer, 0, buffer.size)
                } catch (e: RuntimeException) {
                    -1 // mic went away mid-read
                }
                if (count <= 0) {
                    stop() // mic busy or invalid: mark not running and give the device up
                    return
                }
                // The VAD hands chunks to the wire — never reuse the buffer under it.
                vad.processChunk(if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count))
            }
        } catch (e: RuntimeException) {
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

    /** Push-to-talk passthrough to the VAD; true when the utterance opened. */
    override fun holdStart(): Boolean {
        vad.holdStart()
        return vad.open
    }

    override fun holdEnd(): Boolean = vad.holdEnd()
}
