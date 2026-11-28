package com.otto.android.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Otto wire protocol (docs/PROTOCOL.md).
 *
 * One WebSocket at /ws: text frames are JSON control messages, binary frames are
 * raw PCM audio. Client -> server audio is bare PCM16LE mono 16 kHz. Server ->
 * client audio has a 16-byte header: "AUD1", seq (u32), sampleRate (u32), index (u32).
 */
object Proto {
    const val MIC_RATE = 16000
    const val AUDIO_HEADER_BYTES = 16
    private val MAGIC = byteArrayOf(0x41, 0x55, 0x44, 0x31) // "AUD1"

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text).jsonObject
    } catch (e: Exception) {
        null
    }

    data class AudioFrame(val seq: Int, val sampleRate: Int, val index: Int, val pcm: ShortArray)

    fun parseAudioFrame(bytes: ByteArray): AudioFrame? {
        if (bytes.size <= AUDIO_HEADER_BYTES) return null
        if (bytes[0] != MAGIC[0] || bytes[1] != MAGIC[1] || bytes[2] != MAGIC[2] || bytes[3] != MAGIC[3]) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.int // magic
        val seq = buf.int
        val rate = buf.int
        val index = buf.int
        val frames = (bytes.size - AUDIO_HEADER_BYTES) shr 1
        val pcm = ShortArray(frames)
        for (i in 0 until frames) pcm[i] = buf.short
        return AudioFrame(seq, if (rate == 0) 24000 else rate, index, pcm)
    }

    fun pcmToBytes(pcm: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) buf.putShort(s)
        return buf.array()
    }

    // ---------------------------------------------------- client -> server

    fun hello(): String = msg { put("type", "hello"); put("sampleRate", MIC_RATE) }

    fun utteranceStart(): String = msg { put("type", "utterance.start"); put("ts", now()) }

    fun utteranceEnd(durationMs: Long): String = msg {
        put("type", "utterance.end"); put("ts", now()); put("durationMs", durationMs)
    }

    fun bargeIn(): String = msg { put("type", "barge_in"); put("ts", now()) }

    fun text(text: String): String = msg { put("type", "text"); put("text", text) }

    fun confirm(id: String, approved: Boolean): String = msg {
        put("type", "confirm"); put("id", id); put("approved", approved)
    }

    fun cancel(): String = msg { put("type", "cancel") }

    fun playbackIdle(seq: Int): String = msg { put("type", "playback.idle"); put("seq", seq) }

    fun ping(): String = msg { put("type", "ping") }

    fun config(patch: JsonObject): String =
        msg { put("type", "config"); patch.forEach { (k, v) -> put(k, v) } }

    fun jobCancel(id: String): String = msg { put("type", "job.cancel"); put("id", id) }

    private inline fun msg(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        buildJsonObject(builder).toString()

    private fun now(): Long = System.currentTimeMillis()
}

// Top-level JsonObject field helpers (tolerant like the web client's num()/text()).
// Top-level — not inside object Proto — so every file in the project can use
// `msg.str("type")` with a simple import.
fun JsonObject.str(key: String): String {
    val el = this[key] ?: return ""
    if (el is kotlinx.serialization.json.JsonNull) return ""
    return runCatching { el.jsonPrimitive.content }.getOrNull() ?: ""
}

fun JsonObject.int(key: String, def: Int = 0): Int =
    runCatching { this[key]?.jsonPrimitive?.content?.toDouble()?.toInt() }.getOrNull() ?: def

fun JsonObject.long(key: String, def: Long = 0): Long =
    runCatching { this[key]?.jsonPrimitive?.content?.toDouble()?.toLong() }.getOrNull() ?: def

fun JsonObject.bool(key: String): Boolean =
    runCatching { this[key]?.jsonPrimitive?.content == "true" }.getOrNull() ?: false
