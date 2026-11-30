package com.otto.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject

/**
 * Persisted app settings, mirroring the browser's localStorage settings
 * (`otto.settings.v1` in web/app.js) plus the server URL and auth token.
 *
 * The session-config subset (model, voice, personality, …) is re-applied to the
 * server with a `config` message after every `ready`, exactly like the web client.
 */
data class AppSettings(
    val serverUrl: String = "http://10.0.2.2:8800",
    val lunarouteApiKey: String = "", // pushed to the server as "lunaroute_api_key"
    val token: String? = null, // otto_session cookie value
    val email: String = "",
    val name: String = "",
    // session config (sent to the server)
    val model: String = "",
    val reasoningEffort: String = "",
    val voice: String = "",
    val personality: String = "",
    val instruct: String = "",
    val sttModel: String = "",
    val parallelAgents: Boolean = false,
    val backgroundModel: Boolean = false,
    // listening
    val muted: Boolean = false, // mic muted via the composer toggle (web `muted`)
    val sensitivity: Int = 55,
    val silenceMs: Int = 550,
    val interruptMs: Int = 250,
    val localSilenceOverride: Boolean = false,
    val debug: Boolean = false,
) {
    val authed: Boolean get() = token != null
}

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("otto.settings.v1", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<AppSettings> = _flow.asStateFlow()
    val current: AppSettings get() = _flow.value

    fun update(patch: (AppSettings) -> AppSettings) {
        val next = patch(_flow.value)
        persist(next)
        _flow.value = next
    }

    fun clearAuth() = update { it.copy(token = null, email = "", name = "") }

    private fun load(): AppSettings {
        val raw = prefs.getString(KEY, null) ?: return AppSettings()
        return try {
            val o = json.parseToJsonElement(raw).jsonObject
            AppSettings(
                serverUrl = str(o, "serverUrl", "http://10.0.2.2:8800"),
                lunarouteApiKey = str(o, "lunarouteApiKey", ""),
                token = str(o, "token", "").ifEmpty { null },
                email = str(o, "email", ""),
                name = str(o, "name", ""),
                model = str(o, "model", ""),
                reasoningEffort = str(o, "reasoningEffort", ""),
                voice = str(o, "voice", ""),
                personality = str(o, "personality", ""),
                instruct = str(o, "instruct", ""),
                sttModel = str(o, "sttModel", ""),
                parallelAgents = bool(o, "parallelAgents", false),
                backgroundModel = bool(o, "backgroundModel", false),
                muted = bool(o, "muted", false),
                sensitivity = int(o, "sensitivity", 55),
                silenceMs = int(o, "silenceMs", 550),
                interruptMs = int(o, "interruptMs", 250),
                localSilenceOverride = bool(o, "localSilenceOverride", false),
                debug = bool(o, "debug", false),
            )
        } catch (e: Exception) {
            AppSettings()
        }
    }

    private fun persist(s: AppSettings) {
        val o = buildJsonObject {
            put("serverUrl", s.serverUrl)
            put("lunarouteApiKey", s.lunarouteApiKey)
            put("token", s.token ?: "")
            put("email", s.email)
            put("name", s.name)
            put("model", s.model)
            put("reasoningEffort", s.reasoningEffort)
            put("voice", s.voice)
            put("personality", s.personality)
            put("instruct", s.instruct)
            put("sttModel", s.sttModel)
            put("parallelAgents", s.parallelAgents)
            put("backgroundModel", s.backgroundModel)
            put("muted", s.muted)
            put("sensitivity", s.sensitivity)
            put("silenceMs", s.silenceMs)
            put("interruptMs", s.interruptMs)
            put("localSilenceOverride", s.localSilenceOverride)
            put("debug", s.debug)
        }
        prefs.edit().putString(KEY, o.toString()).apply()
    }

    private fun str(o: JsonObject, k: String, d: String): String =
        o[k]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: d

    private fun int(o: JsonObject, k: String, d: Int): Int =
        o[k]?.let { runCatching { it.jsonPrimitive.content.toInt() }.getOrNull() } ?: d

    private fun bool(o: JsonObject, k: String, d: Boolean): Boolean =
        o[k]?.let { runCatching { it.jsonPrimitive.content.toBoolean() }.getOrNull() } ?: d

    companion object {
        private const val KEY = "settings"
    }
}
