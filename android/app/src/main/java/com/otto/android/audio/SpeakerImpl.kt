package com.otto.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Streaming PCM speaker — port of the browser Player (web/app.js `class Player`,
 * lines ~586-849). Segments are keyed by seq and bracketed by handleStart/handleEnd;
 * the browser schedules buffers on an AudioContext playhead, Android streams the
 * same ordered frames into one AudioTrack per sample rate, so gapless chaining is
 * just "writes happen in order".
 *
 * Differences forced by the streaming model (both reproduce the web behaviour):
 *  - the web fades the last buffer of a segment out via its gain node
 *    (fadeOutSegmentTail); here the last ~12 ms of every segment is held back and
 *    only written — with the 6 ms fade applied — when handleEnd arrives
 *    (cancelFrom/flush drop it instead);
 *  - the web reads the level off an AnalyserNode; here the writer tracks the RMS
 *    of the samples it writes and the value decays once writes stop.
 *
 * Thread-safety: handleStart/handleFrame/handleEnd/cancelFrom/flush arrive from
 * the OkHttp socket thread, and flush() is called synchronously from the VAD
 * thread during barge-in — it must silence output before it returns. All state
 * lives under [lock]; the writer thread never holds the lock while blocking
 * (track writes and idle sleeps happen outside it), so flush() cannot deadlock.
 */
class SpeakerImpl(
    private val nowMs: () -> Long = System::currentTimeMillis,
) : Speaker {

    companion object {
        const val DRAIN_GRACE_MS = 260L // wait this long after drain before playback.idle
        const val AUDIO_FADE_S = 0.006 // 6 ms gain envelope at each segment edge (no click on a join)
        const val AUDIO_TRIM_THRESHOLD = 0.005 // |sample| below this counts as silence
        const val AUDIO_TRIM_MIN_SILENCE_S = 0.03 // only trim a lead-in of at least 30 ms
        const val AUDIO_TRIM_MARGIN_S = 0.01 // keep 10 ms of it before the first audible sample
        const val AUDIO_TRIM_MAX_S = 0.25 // never drop more than 250 ms

        /** Lead-silence trim threshold in Int16 units (JS: PLAYER_LEAD_TRIM_THRESHOLD_INT16). */
        private val TRIM_THRESHOLD_INT16 = AUDIO_TRIM_THRESHOLD * 32768

        /**
         * The tail held back per segment: 2 x AUDIO_FADE_S, so the fade-out fits
         * inside it with room to spare.
         */
        private const val TAIL_HOLD_S = AUDIO_FADE_S * 2

        /** Longest the writer waits for an old-rate track to drain before recreating. */
        private const val RATE_DRAIN_MAX_MS = 500L

        /** How long the writer sleeps when the queue is empty (it must not hold the lock). */
        private const val IDLE_SLEEP_MS = 10L
    }

    /** One ordered frame of PCM on its way to the AudioTrack. */
    private class Item(val seq: Int, val sampleRate: Int, val pcm: ShortArray)

    /** The held-back tail of an unfinished segment. */
    private class Tail(val sampleRate: Int, val pcm: ShortArray)

    private val lock = Any()
    private val queue = ConcurrentLinkedQueue<Item>()

    // Bookkeeping identical to the web Player (names kept for diffing).
    private val openSegments = HashSet<Int>()
    private var seqHigh = 0
    private var minSeq = 1
    private var idleSentFor = 0
    private var generation = 0
    private val pendingTails = HashMap<Int, Tail>()
    private var activeSince = 0L // nowMs() of the moment playback went from idle to busy
    private var idleSince = 0L // start of the current fully-idle stretch (drain grace)

    // AudioTrack + resume baselines. framesWritten counts samples written to the
    // current track; pause+flush records baselines so isPlaying/drain detection
    // survive AudioTrack.getPlaybackHeadPosition resetting on flush().
    private var track: AudioTrack? = null
    private var trackSampleRate = 0
    private var framesWritten = 0
    private var baselineFrames = 0
    private var baselineHead = 0

    // Output level (web: AnalyserNode RMS) — written by the writer, polled by the UI.
    private var outLevel = 0.0
    private var lastWriteMs = 0L

    @Volatile
    private var writerRunning = false
    private var writerThread: Thread? = null

    override var onDrained: ((seqHigh: Int) -> Unit)? = null

    // ------------------------------------------------------------- public API --

    override fun isPlaying(): Boolean = synchronized(lock) { isPlayingLocked() }

    /** How long playback has been busy; Long.MAX_VALUE while nothing is playing (no guard in the way). */
    override fun playedForMs(): Long = synchronized(lock) {
        if (isPlayingLocked()) nowMs() - activeSince else Long.MAX_VALUE
    }

    override fun handleStart(seq: Int, sampleRate: Int) {
        if (seq <= 0) return
        synchronized(lock) {
            seqHigh = max(seqHigh, seq)
            if (seq < minSeq) return // segment was cancelled before it started
            if (!isPlayingLocked()) activeSince = nowMs()
            openSegments.add(seq)
            idleSince = 0L
            ensureWriterLocked()
        }
    }

    override fun handleFrame(seq: Int, sampleRate: Int, index: Int, pcm: ShortArray) {
        if (pcm.isEmpty()) return
        var samples = pcm
        synchronized(lock) {
            seqHigh = max(seqHigh, seq)
            if (seq < minSeq) return
            if (!openSegments.contains(seq)) return // no audio.start for this segment
            if (index == 0) {
                // Only the first buffer of a segment can carry a lead-in left by synthesis.
                val trim = leadTrimSamples(samples, sampleRate)
                samples = if (trim > 0) samples.copyOfRange(trim, samples.size) else samples.copyOf()
                if (samples.isEmpty()) return
                samples = fadeIn(samples, sampleRate)
            }
            // Hold back the last ~12 ms: on handleEnd it gets the 6 ms fade-out and is
            // written; on cancelFrom/flush it is dropped instead.
            val tailLen = (TAIL_HOLD_S * sampleRate).roundToInt()
            val previous = pendingTails.remove(seq)?.pcm
            val combined = if (previous == null) samples else previous + samples
            if (combined.size > tailLen) {
                queue.add(Item(seq, sampleRate, combined.copyOfRange(0, combined.size - tailLen)))
                pendingTails[seq] = Tail(sampleRate, combined.copyOfRange(combined.size - tailLen, combined.size))
            } else {
                pendingTails[seq] = Tail(sampleRate, combined)
            }
            idleSince = 0L
            ensureWriterLocked()
        }
    }

    override fun handleEnd(seq: Int) {
        synchronized(lock) {
            val tail = pendingTails.remove(seq)
            if (tail != null && seq >= minSeq) {
                queue.add(Item(seq, tail.sampleRate, fadeOutTail(tail.pcm, tail.sampleRate)))
            }
            openSegments.remove(seq)
            idleSince = 0L
            ensureWriterLocked()
        }
    }

    /** cancel.audio {fromSeq}: drop every queued/scheduled segment with seq >= fromSeq. */
    override fun cancelFrom(fromSeq: Int) {
        val cutoff = max(1, fromSeq)
        synchronized(lock) {
            minSeq = max(minSeq, cutoff)
            generation += 1
            queue.removeAll { it.seq >= cutoff }
            pendingTails.keys.removeAll { it >= cutoff }
            openSegments.removeAll { it >= cutoff }
            idleSince = 0L
            // Silence anything already in the track; the next valid write resumes play().
            pauseAndFlushLocked()
        }
    }

    /**
     * Local barge-in flush: silence everything immediately, ignore stale segments.
     * pause()+flush() run synchronously here so output is really gone when this
     * returns — the caller (VAD thread) sends utterance.start right after.
     */
    override fun flush() {
        synchronized(lock) {
            generation += 1
            queue.clear()
            pendingTails.clear()
            openSegments.clear()
            minSeq = max(minSeq, seqHigh + 1)
            idleSentFor = seqHigh
            idleSince = 0L
            pauseAndFlushLocked()
        }
    }

    override fun outputLevel(): Float = synchronized(lock) {
        val now = nowMs()
        if (now - lastWriteMs >= 32L) {
            // nothing written since the last poll: fall back toward rest, like the analyser
            outLevel *= 0.75
            lastWriteMs = now
        }
        outLevel.toFloat()
    }

    override fun release() {
        writerRunning = false
        val thread = writerThread
        writerThread = null
        thread?.let {
            it.interrupt()
            try {
                it.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            queue.clear()
            pendingTails.clear()
            openSegments.clear()
            track?.let { t ->
                try {
                    t.pause()
                } catch (e: IllegalStateException) {
                }
                try {
                    t.release()
                } catch (e: RuntimeException) {
                }
            }
            track = null
        }
    }

    // ------------------------------------------------------------- internals --

    private fun isPlayingLocked(): Boolean {
        if (queue.isNotEmpty() || openSegments.isNotEmpty() || pendingTails.isNotEmpty()) return true
        val t = track ?: return false
        val played = try {
            t.playbackHeadPosition - baselineHead
        } catch (e: RuntimeException) {
            0
        }
        return framesSinceResumeLocked() > max(0, played)
    }

    private fun framesSinceResumeLocked(): Int = framesWritten - baselineFrames

    /**
     * Pause and flush the track. Callers hold [lock]; flush() is only valid while
     * paused, and getPlaybackHeadPosition may reset on flush, so re-read the head
     * afterwards — the resume baselines then start both counters at zero deltas.
     */
    private fun pauseAndFlushLocked() {
        val t = track ?: return
        try {
            t.pause()
        } catch (e: IllegalStateException) {
        }
        try {
            t.flush()
        } catch (e: IllegalStateException) {
        }
        baselineHead = try {
            t.playbackHeadPosition
        } catch (e: RuntimeException) {
            baselineHead
        }
        baselineFrames = framesWritten
    }

    /**
     * Defensive lead-silence trim for the first buffer of a segment (web
     * `leadTrimSamples`): synthesis can still pad a merged sentence, and a dead
     * patch pushes the join away from its neighbours. A buffer that is silent all
     * the way through is left untouched (the next one may carry the words).
     */
    private fun leadTrimSamples(pcm: ShortArray, rate: Int): Int {
        val minSilence = (AUDIO_TRIM_MIN_SILENCE_S * rate).roundToInt()
        var first = 0
        while (first < pcm.size && abs(pcm[first].toInt()) < TRIM_THRESHOLD_INT16) first += 1
        if (first < minSilence || first >= pcm.size) return 0
        val margin = (AUDIO_TRIM_MARGIN_S * rate).roundToInt()
        return (first - margin).coerceIn(0, (AUDIO_TRIM_MAX_S * rate).roundToInt())
    }

    /** 6 ms linear fade-in on a segment's first buffer (web: the buffer's gain envelope). */
    private fun fadeIn(pcm: ShortArray, rate: Int): ShortArray {
        val fadeLen = min((AUDIO_FADE_S * rate).roundToInt(), pcm.size / 2)
        if (fadeLen <= 0) return pcm
        for (i in 0 until fadeLen) {
            pcm[i] = (pcm[i] * (i.toDouble() / fadeLen)).roundToInt().toShort()
        }
        return pcm
    }

    /** 6 ms linear fade-out across the held-back tail (web: fadeOutSegmentTail). */
    private fun fadeOutTail(pcm: ShortArray, rate: Int): ShortArray {
        val fadeLen = min((AUDIO_FADE_S * rate).roundToInt(), pcm.size)
        if (fadeLen <= 0) return pcm
        for (i in 0 until fadeLen) {
            val idx = pcm.size - fadeLen + i
            pcm[idx] = (pcm[idx] * ((fadeLen - i).toDouble() / fadeLen)).roundToInt().toShort()
        }
        return pcm
    }

    private fun ensureWriterLocked() {
        val existing = writerThread
        if (existing != null && existing.isAlive) return
        writerRunning = true
        writerThread = Thread({ writerLoop() }, "otto-speaker").apply { start() }
    }

    private fun writerLoop() {
        while (writerRunning) {
            val item = queue.poll()
            if (item == null) {
                drainCheck()
                if (queue.isEmpty()) {
                    // Sleep, don't take(): the writer must never block while holding [lock].
                    try {
                        Thread.sleep(IDLE_SLEEP_MS)
                    } catch (e: InterruptedException) {
                    }
                }
                continue
            }
            writeItem(item)
        }
    }

    private fun writeItem(item: Item) {
        // A later segment with a different sample rate: let the old track drain
        // before swapping — outside the lock, so flush()/cancelFrom() never wait.
        drainOldTrackForRate(item.sampleRate)

        val t: AudioTrack
        val genBefore: Int
        synchronized(lock) {
            if (item.seq < minSeq) return // cancelFrom/flush dropped this segment
            val trackNow = ensureTrackLocked(item.sampleRate) ?: return
            if (trackNow.playState != AudioTrack.PLAYSTATE_PLAYING) {
                // First item of a turn, or the write after a pause+flush: resume playback.
                try {
                    trackNow.play()
                } catch (e: IllegalStateException) {
                }
            }
            t = trackNow
            genBefore = generation
        }

        // The blocking write happens outside the lock.
        val written = writeFully(t, item.pcm)

        synchronized(lock) {
            if (generation != genBefore) {
                // A flush()/cancelFrom() landed while this item was being written:
                // whatever landed in the buffer after the flush must not play either.
                pauseAndFlushLocked()
            } else {
                framesWritten += written
                updateOutputLevelLocked(item.pcm)
            }
        }
    }

    /** Wait (unlocked) for the current track to present everything written to it, unless the rate already matches. */
    private fun drainOldTrackForRate(rate: Int) {
        val t: AudioTrack?
        val genStart: Int
        synchronized(lock) {
            t = track
            genStart = generation
            if (t == null || trackSampleRate == rate) return
        }
        val deadline = nowMs() + RATE_DRAIN_MAX_MS
        while (writerRunning) {
            val drained = synchronized(lock) {
                if (generation != genStart) return // a flush/cancel cut the old turn short: swap now
                val played = try {
                    t!!.playbackHeadPosition - baselineHead
                } catch (e: RuntimeException) {
                    0
                }
                framesSinceResumeLocked() <= max(0, played)
            }
            if (drained || nowMs() >= deadline) return
            try {
                Thread.sleep(IDLE_SLEEP_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    /** Lazily create the streaming track for [rate]; recreate when the rate changed. */
    private fun ensureTrackLocked(rate: Int): AudioTrack? {
        val existing = track
        if (existing != null) {
            if (trackSampleRate == rate) return existing
            try {
                existing.pause()
            } catch (e: IllegalStateException) {
            }
            try {
                existing.flush()
            } catch (e: IllegalStateException) {
            }
            try {
                existing.release()
            } catch (e: RuntimeException) {
            }
            track = null
        }
        val minBytes = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // The hardware's requirement, or ~100 ms of headroom — small enough that the
        // held-back tail and a barge-in flush stay responsive, big enough to ride jitter.
        val bufferBytes = max(if (minBytes > 0) minBytes else 0, rate / 10 * 2)
        val attributes = AudioAttributes.Builder()
            // USAGE_MEDIA + CONTENT_TYPE_SPEECH is what makes this audio route to Android Auto.
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (e: RuntimeException) {
            null // no output route right now: drop the item rather than spin
        } ?: return null
        track = t
        trackSampleRate = rate
        framesWritten = 0
        baselineFrames = 0
        baselineHead = 0
        return t
    }

    private fun writeFully(t: AudioTrack, pcm: ShortArray): Int {
        var offset = 0
        while (offset < pcm.size) {
            if (!writerRunning) break
            val n = try {
                t.write(pcm, offset, pcm.size - offset)
            } catch (e: IllegalStateException) {
                -1
            }
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    /**
     * Drain detection (web `maybeDrained`): when the queue is empty, no segment is
     * open, no tail is pending and the track has presented everything written to
     * it, stay quiet for DRAIN_GRACE_MS, then fire onDrained(seqHigh) once.
     */
    private fun drainCheck() {
        var drainedSeq = -1
        synchronized(lock) {
            if (queue.isNotEmpty()) return
            if (openSegments.isNotEmpty() || pendingTails.isNotEmpty()) {
                idleSince = 0L
                return
            }
            val t = track ?: return
            val played = try {
                t.playbackHeadPosition - baselineHead
            } catch (e: RuntimeException) {
                0
            }
            if (framesSinceResumeLocked() > max(0, played)) {
                idleSince = 0L // the track is still presenting its tail
                return
            }
            val now = nowMs()
            if (idleSince == 0L) {
                idleSince = now
                return
            }
            if (now - idleSince < DRAIN_GRACE_MS) return
            if (seqHigh <= 0 || idleSentFor >= seqHigh) return
            idleSentFor = seqHigh
            drainedSeq = seqHigh
        }
        if (drainedSeq > 0) {
            // Outside the lock: the client may call straight back into the speaker.
            onDrained?.invoke(drainedSeq)
        }
    }

    /** RMS of the samples just written, smoothed like the web analyser read. */
    private fun updateOutputLevelLocked(pcm: ShortArray) {
        var sum = 0.0
        for (s in pcm) {
            val value = s / 32768.0
            sum += value * value
        }
        val rms = sqrt(sum / pcm.size)
        val target = clamp((rms / 0.06).pow(0.75), 0.0, 1.0)
        outLevel = outLevel * 0.75 + target * 0.25
        lastWriteMs = nowMs()
    }

    private fun clamp(v: Double, lo: Double, hi: Double): Double = if (v < lo) lo else if (v > hi) hi else v
}
