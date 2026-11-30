package com.otto.android.net

import com.otto.android.core.Bootstrap
import com.otto.android.core.Capabilities
import com.otto.android.core.Connections
import com.otto.android.core.GoogleConnection
import com.otto.android.core.ModelOption
import com.otto.android.core.PersonalityOption
import com.otto.android.core.SlackConnection
import com.otto.android.core.User
import com.otto.android.core.VoiceOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * REST surface of the Otto server (everything except /ws).
 * Auth is the `otto_session` cookie; we keep the token ourselves and attach it
 * to every request, including the WebSocket handshake.
 */
class OttoApi(private val client: OkHttpClient) {

    val json = Json { ignoreUnknownKeys = true }

    /** Normalize "host:port" / "http://host:port/" to a base URL without a trailing slash. */
    fun baseUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        return url
    }

    class ApiError(val status: Int, message: String) : Exception(message)

    private fun request(url: String, token: String?, method: String = "GET", body: String? = null): Request {
        val b = Request.Builder().url(url)
        token?.let { b.header("Cookie", "otto_session=$it") }
        b.header("User-Agent", "otto-android")
        when (method) {
            "POST" -> b.post((body ?: "{}").toRequestBody("application/json".toMediaType()))
            "PUT" -> b.put((body ?: "{}").toRequestBody("application/json".toMediaType()))
            "DELETE" -> b.delete((body ?: "{}").toRequestBody("application/json".toMediaType()))
        }
        return b.build()
    }

    private suspend fun call(url: String, token: String?, method: String = "GET", body: String? = null): JsonObject =
        withContext(Dispatchers.IO) {
            client.newCall(request(url, token, method, body)).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful) {
                    val detail = runCatching {
                        Json.parseToJsonElement(text).jsonObject["detail"]?.jsonPrimitive?.content
                    }.getOrNull() ?: resp.message
                    throw ApiError(resp.code, detail)
                }
                Json.parseToJsonElement(text.ifEmpty { "{}" }).jsonObject
            }
        }

    suspend fun health(base: String): JsonObject? = try {
        call("${baseUrl(base)}/api/health", null)
    } catch (e: Exception) {
        null
    }

    /** Returns the session token on success (from Set-Cookie). */
    suspend fun login(base: String, email: String, password: String): Pair<String, User> =
        withContext(Dispatchers.IO) {
            val resp = client.newCall(
                request(
                    "${baseUrl(base)}/api/auth/login", null, "POST",
                    """{"email":${JsonPrimitive(email)},"password":${JsonPrimitive(password)}}""".trimIndent()
                )
            ).execute()
            resp.use {
                val text = it.body.string()
                if (!it.isSuccessful) throw ApiError(it.code, apiDetail(text, it.message))
                val token = it.headers.values("Set-Cookie").firstNotNullOfOrNull { c ->
                    Regex("otto_session=([^;]+)").find(c)?.groupValues?.get(1)
                } ?: throw ApiError(0, "No session cookie in response")
                val o = Json.parseToJsonElement(text).jsonObject
                token to parseUser(o["user"]?.jsonObject)
            }
        }

    suspend fun signup(base: String, email: String, password: String, name: String): Pair<String, User> =
        withContext(Dispatchers.IO) {
            val resp = client.newCall(
                request(
                    "${baseUrl(base)}/api/auth/signup", null, "POST",
                    """{"email":${JsonPrimitive(email)},"password":${JsonPrimitive(password)},"name":${JsonPrimitive(name)}}""".trimIndent()
                )
            ).execute()
            resp.use {
                val text = it.body.string()
                if (!it.isSuccessful) throw ApiError(it.code, apiDetail(text, it.message))
                val token = it.headers.values("Set-Cookie").firstNotNullOfOrNull { c ->
                    Regex("otto_session=([^;]+)").find(c)?.groupValues?.get(1)
                } ?: throw ApiError(0, "No session cookie in response")
                val o = Json.parseToJsonElement(text).jsonObject
                token to parseUser(o["user"]?.jsonObject)
            }
        }

    suspend fun logout(base: String, token: String) {
        try {
            call("${baseUrl(base)}/api/auth/logout", token, "POST")
        } catch (e: Exception) {
            // best effort
        }
    }

    /** Returns null on 401 — used to validate a stored token at startup. */
    suspend fun me(base: String, token: String): User? = try {
        val o = call("${baseUrl(base)}/api/auth/me", token)
        parseUser(o["user"]?.jsonObject ?: o)
    } catch (e: ApiError) {
        if (e.status == 401) null else throw e
    }

    suspend fun bootstrap(base: String, token: String): Bootstrap {
        val o = call("${baseUrl(base)}/api/bootstrap", token)
        return parseBootstrap(o)
    }

    suspend fun saveConfig(base: String, token: String, configJson: String) {
        try {
            call("${baseUrl(base)}/api/config", token, "POST", configJson)
        } catch (e: Exception) {
            // best effort — the config also rides on the socket
        }
    }

    // -------------------------------------------------------------- connections

    /** Mirrors web refreshConnections: the server returns the full connections dict. */
    suspend fun connections(base: String, token: String?): JsonObject =
        call("${baseUrl(base)}/api/connections", token)

    /** DELETE /api/connections/google — drops the stored Google tokens for this user. */
    suspend fun disconnectGoogle(base: String, token: String?): JsonObject =
        call("${baseUrl(base)}/api/connections/google", token, "DELETE")

    /** POST /api/connections/slack {"token": …} — the server verifies it via auth.test. */
    suspend fun connectSlack(base: String, token: String?, slackToken: String): JsonObject =
        call("${baseUrl(base)}/api/connections/slack", token, "POST", """{"token":${JsonPrimitive(slackToken)}}""")

    /** POST /api/connections/google/code {"code": …} — the server swaps the
     *  one-time server auth code (from the AccountManager flow) for stored
     *  tokens. Mirrors connectSlack's request handling; true only on a 200. */
    suspend fun connectGoogleCode(baseUrl: String, token: String, code: String): Boolean {
        val base = this.baseUrl(baseUrl)
        call(
            "$base/api/connections/google/code", token, "POST",
            """{"code":${JsonPrimitive(code)}}"""
        )
        return true
    }

    /** DELETE /api/connections/slack — drops the stored bot token for this user. */
    suspend fun disconnectSlack(base: String, token: String?): JsonObject =
        call("${baseUrl(base)}/api/connections/slack", token, "DELETE")

    fun voiceSampleUrl(base: String, voice: String): String =
        "${baseUrl(base)}/api/voice-sample?voice=${java.net.URLEncoder.encode(voice, "UTF-8")}"

    private fun apiDetail(text: String, fallback: String): String =
        runCatching {
            Json.parseToJsonElement(text).jsonObject["detail"]?.jsonPrimitive?.content
        }.getOrNull() ?: fallback

    private fun JsonPrimitive(v: String): String =
        kotlinx.serialization.json.JsonPrimitive(v).toString()

    private fun parseUser(o: JsonObject?): User {
        if (o == null) return User()
        return User(
            email = s(o, "email"),
            name = s(o, "name"),
            initials = s(o, "initials").ifEmpty {
                s(o, "email").split("@").firstOrNull()?.take(2)?.uppercase() ?: "O"
            },
        )
    }

    fun parseBootstrap(o: JsonObject): Bootstrap {
        val models = (o["models"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
            val m = el.jsonObject
            ModelOption(s(m, "id"), s(m, "label").ifEmpty { s(m, "id") }, m["default"]?.jsonPrimitive?.content == "true")
        } ?: emptyList()
        val stt = (o["sttModels"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
            val m = el.jsonObject
            ModelOption(s(m, "id"), s(m, "label").ifEmpty { s(m, "id") }, m["default"]?.jsonPrimitive?.content == "true")
        } ?: emptyList()
        val personalities = (o["personalities"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
            val p = el.jsonObject
            PersonalityOption(s(p, "id"), s(p, "name").ifEmpty { s(p, "id") }, s(p, "description"))
        } ?: emptyList()
        val voices = (o["voices"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
            when (el) {
                is JsonObject -> VoiceOption(s(el, "id"), s(el, "label").ifEmpty { s(el, "id") })
                else -> el.jsonPrimitive.content.let { VoiceOption(it, it) }
            }
        } ?: emptyList()
        val caps = o["capabilities"]?.jsonObject
        val bg = caps?.get("background_model")?.jsonObject
        val actions = o["actions"]?.jsonObject
        return Bootstrap(
            user = parseUser(o["user"]?.jsonObject),
            models = models,
            sttModels = stt,
            personalities = personalities,
            voices = voices,
            capabilities = Capabilities(
                parallelAgents = caps?.get("parallel_agents")?.jsonPrimitive?.content != "false",
                backgroundModelAvailable = bg?.get("available")?.jsonPrimitive?.content == "true",
                backgroundModelId = bg?.get("id")?.jsonPrimitive?.content ?: "",
            ),
            actionsOpen = actions?.get("open")?.jsonPrimitive?.content?.toDoubleOrNull()?.toInt() ?: 0,
            connections = parseConnections(o["connections"]?.jsonObject),
            config = o["config"] as? JsonObject,
        )
    }

    /** Tolerant of a missing/null payload or sub-object (older servers). */
    private fun parseConnections(o: JsonObject?): Connections {
        if (o == null) return Connections()
        val google = o["google"]?.jsonObject
        val slack = o["slack"]?.jsonObject
        return Connections(
            google = GoogleConnection(
                connected = b(google, "connected"),
                configured = b(google, "configured"),
                clientId = s(google, "clientId"),
                androidClientId = s(google, "androidClientId"),
                scopes = (google?.get("scopes") as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                    ?: emptyList(),
            ),
            slack = SlackConnection(
                connected = b(slack, "connected"),
                configured = b(slack, "configured"),
                team = s(slack, "team").ifEmpty { null },
                detail = s(slack, "detail"),
            ),
        )
    }

    private fun b(o: JsonObject?, k: String): Boolean =
        o?.get(k)?.let { runCatching { it.jsonPrimitive.content == "true" }.getOrNull() } ?: false

    private fun s(o: JsonObject?, k: String): String =
        o?.get(k)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } ?: ""
}
