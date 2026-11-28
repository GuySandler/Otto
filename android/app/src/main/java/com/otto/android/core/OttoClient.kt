package com.otto.android.core

import com.otto.android.audio.AudioStack
import com.otto.android.audio.OttoAudioState
import com.otto.android.audio.VadEvents
import com.otto.android.net.OttoApi
import com.otto.android.net.OttoSocket
import com.otto.android.net.SocketEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The session brain: owns the socket, the audio stack and the whole UI state.
 * Mirrors the browser client (web/app.js): VAD turn-taking, barge-in (flush
 * playback *then* tell the server), config re-apply after every `ready`,
 * confirmation cards, jobs, metrics.
 *
 * Thread model: VAD events arrive on the mic reader thread; everything mutates
 * the single MutableStateFlow atomically, so any thread is fine.
 */
class OttoClient(
    private val settings: SettingsStore,
    private val api: OttoApi,
    private val socket: OttoSocket,
    private val scope: CoroutineScope,
    stackFactory: (VadEvents, OttoAudioState) -> AudioStack,
) : VadEvents, OttoAudioState {

    private val stack: AudioStack = stackFactory(this, this)
    private var nextEntryId = 1L
    private val assistantEntryIds = HashMap<String, Long>() // server id -> entry id
    private var utteranceOpen = false
    private var started = false

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** The persisted settings (server URL, auth, model/voice/personality, listening knobs). */
    val appSettings: StateFlow<AppSettings> get() = settings.flow

    init {
        stack.speaker.onDrained = { seqHigh ->
            socket.send(Proto.playbackIdle(seqHigh))
        }
        scope.launch {
            socket.events.collect { onSocketEvent(it) }
        }
        scope.launch {
            settings.flow.collect { s ->
                stack.vad.config = com.otto.android.audio.VadConfig(
                    s.sensitivity, s.silenceMs, s.interruptMs
                )
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    /** Connect (idempotent); safe to call on every activity/service start. */
    fun start() {
        val s = settings.current
        if (!s.authed) {
            _state.update { it.copy(serverError = "") }
            return
        }
        started = true
        _state.update { it.copy(conn = ConnState.CONNECTING, serverError = "") }
        socket.resetBackoff()
        socket.connect(api.baseUrl(s.serverUrl), s.token)
    }

    fun stop() {
        started = false
        socket.disconnect()
        stack.mic.stop()
        _state.update { it.copy(conn = ConnState.OFFLINE, micRunning = false, phase = Phase.IDLE) }
    }

    /** The foreground service calls this once mic permission is granted. */
    fun startMic() {
        try {
            stack.mic.start()
            _state.update { it.copy(micRunning = stack.mic.running, micPermissionNeeded = false) }
        } catch (e: Exception) {
            _state.update { it.copy(micPermissionNeeded = true) }
        }
    }

    fun stopMic() {
        stack.mic.stop()
        _state.update { it.copy(micRunning = false) }
    }

    // ---------------------------------------------------------------- user actions

    fun sendText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        socket.send(Proto.text(t))
    }

    fun confirm(id: String, approved: Boolean) {
        socket.send(Proto.confirm(id, approved))
    }

    /** Stop speaking / abort the current turn, keep listening. */
    fun cancelTurn() {
        if (stack.speaker.isPlaying()) stack.speaker.flush()
        socket.send(Proto.cancel())
    }

    /** Push-to-talk (mic button hold / Android Auto Play). */
    fun holdStart(): Boolean = stack.mic.holdStart()

    fun holdEnd(): Boolean = stack.mic.holdEnd()

    fun endSession() {
        socket.disconnect()
        stack.mic.stop()
        _state.update {
            it.copy(
                conn = ConnState.OFFLINE,
                micRunning = false,
                phase = Phase.IDLE,
                caption = "",
            )
        }
    }

    fun signOut(onDone: () -> Unit = {}) {
        val s = settings.current
        scope.launch {
            s.token?.let { api.logout(api.baseUrl(s.serverUrl), it) }
            settings.clearAuth()
            endSession()
            _state.update { it.copy(entries = emptyList(), sessionId = "", metrics = null) }
            onDone()
        }
    }

    /** A tap on the Auto play button: interrupt if speaking, then wait for speech. */
    fun listenNow() {
        if (ottoSpeaking()) bargeIn("tap")
    }

    fun refreshBootstrap() {
        val s = settings.current
        if (!s.authed) return
        scope.launch {
            try {
                val b = api.bootstrap(api.baseUrl(s.serverUrl), s.token ?: return@launch)
                _state.update { it.copy(bootstrap = b) }
            } catch (e: Exception) {
                // bootstrap is a nice-to-have; the socket still works
            }
        }
    }

    /** Session-config change from the settings sheet: persist, patch socket, POST /api/config. */
    fun updateSessionConfig(patch: (AppSettings) -> AppSettings) {
        settings.update(patch)
        val s = settings.current
        socket.send(Proto.config(configPatch(s)))
        scope.launch {
            s.token?.let {
                api.saveConfig(api.baseUrl(s.serverUrl), it, sessionConfigJson(s).toString())
            }
        }
    }

    /** Listening-only settings (sensitivity/silence/interrupt) — no server round-trip. */
    fun updateListeningSettings(patch: (AppSettings) -> AppSettings) {
        settings.update(patch)
    }

    // ---------------------------------------------------------------- VadEvents

    override fun onLevel(level: Float) {
        _state.update { it.copy(micLevel = level) }
    }

    override fun onSpeechStart(preroll: List<ShortArray>) {
        if (!socket.connected) return
        socket.send(Proto.utteranceStart())
        utteranceOpen = true
        for (chunk in preroll) socket.sendAudio(chunk)
    }

    override fun onChunk(chunk: ShortArray) {
        if (utteranceOpen && socket.connected) socket.sendAudio(chunk)
    }

    override fun onSpeechEnd(durationMs: Long) {
        utteranceOpen = false
        _state.update { it.copy(caption = "") }
        if (durationMs < MIN_UTTERANCE_MS) return // too short to be speech
        socket.send(Proto.utteranceEnd(durationMs))
    }

    override fun onBargeIn() {
        bargeIn("speech")
    }

    // ---------------------------------------------------------------- OttoAudioState

    /** NOT while a confirmation is pending — the floor is the user's. */
    override fun ottoSpeaking(): Boolean =
        stack.speaker.isPlaying() ||
            _state.value.phase == Phase.SPEAKING ||
            _state.value.phase == Phase.THINKING

    override fun ottoPlayedForMs(): Long = stack.speaker.playedForMs()

    // ---------------------------------------------------------------- internals

    /** Barge-in: silence playback synchronously first, then tell the server. */
    fun bargeIn(reason: String): Boolean {
        if (!ottoSpeaking()) return false
        stack.speaker.flush()
        val sent = socket.send(Proto.bargeIn())
        _state.update { it.copy(bargeIns = it.bargeIns + 1) }
        return sent
    }

    private fun onSocketEvent(event: SocketEvent) {
        when (event) {
            is SocketEvent.Opened -> {
                socket.send(Proto.hello())
                _state.update { it.copy(serverError = "") }
            }
            is SocketEvent.Control -> onServerMessage(event.message)
            is SocketEvent.Audio -> {
                val frame = Proto.parseAudioFrame(event.bytes) ?: return
                stack.speaker.handleFrame(frame.seq, frame.sampleRate, frame.index, frame.pcm)
            }
            is SocketEvent.Closed -> onClosed(event)
        }
    }

    private fun onClosed(event: SocketEvent.Closed) {
        utteranceOpen = false
        when {
            event.code == 4401 -> {
                settings.clearAuth()
                stack.mic.stop()
                _state.update {
                    it.copy(
                        conn = ConnState.OFFLINE,
                        micRunning = false,
                        serverError = "Session expired — sign in again",
                    )
                }
            }
            else -> {
                _state.update { it.copy(conn = ConnState.OFFLINE) }
            }
        }
    }

    private fun onServerMessage(msg: JsonObject) {
        when (msg.str("type")) {
            "ready" -> onReady(msg)
            "state" -> {
                val phase = phaseOf(msg.str("state"))
                _state.update { it.copy(phase = phase, phaseDetail = msg.str("detail")) }
            }
            "stt.partial" -> _state.update { it.copy(caption = msg.str("text")) }
            "stt.final" -> _state.update { it.copy(caption = "") }
            "user.text" -> addEntry(
                UserEntry(entryId(), msg.str("text"), msg.str("source").ifEmpty { "voice" })
            )
            "assistant.delta" -> streamAssistant(msg.str("id"), msg.str("text"))
            "assistant.message" -> finishAssistant(msg.str("id"), msg.str("text"), msg.bool("spoken"))
            "assistant.thinking" -> showThinking(msg.str("id"))
            "audio.start" -> stack.speaker.handleStart(msg.int("seq"), msg.int("sampleRate", 24000))
            "audio.end" -> stack.speaker.handleEnd(msg.int("seq"))
            "cancel.audio" -> stack.speaker.cancelFrom(msg.int("fromSeq", 1))
            "tool.call" -> onToolCall(msg)
            "tool.result" -> onToolResult(msg)
            "confirm.request" -> onConfirmRequest(msg)
            "confirm.resolved" -> onConfirmResolved(msg)
            "job.update" -> onJobUpdate(msg)
            "action.created" -> onActionCreated(msg)
            "notice" -> addEntry(NoticeEntry(entryId(), msg.str("level").ifEmpty { "info" }, msg.str("message")))
            "error" -> addEntry(NoticeEntry(entryId(), "error", msg.str("message").ifEmpty { "The turn failed." }))
            "metrics" -> onMetrics(msg)
            "config" -> { /* session config echo; bootstrap holds the durable copy */ }
            "pong" -> {}
        }
    }

    private fun onReady(msg: JsonObject) {
        val session = msg.str("session")
        val config = msg["config"] as? JsonObject
        var silenceFromServer = -1
        if (config != null) applyServerConfig(config)
        msg["vad"]?.jsonObject?.get("silenceMs")?.let {
            silenceFromServer = runCatching { it.jsonPrimitive.content.toInt() }.getOrNull() ?: -1
        }
        if (silenceFromServer > 0 && !settings.current.localSilenceOverride) {
            settings.update { it.copy(silenceMs = silenceFromServer.coerceIn(200, 2000)) }
        }
        // re-apply whatever the UI holds so a reconnect keeps the user's config
        socket.send(Proto.config(configPatch(settings.current)))
        _state.update {
            it.copy(
                conn = ConnState.CONNECTED,
                sessionId = session,
                phase = phaseOf(msg.str("state")),
                serverError = "",
            )
        }
        refreshBootstrap()
        if (!stack.mic.running && started) startMic()
    }

    /** Adopt server defaults only where the user hasn't chosen (web applyServerConfig). */
    private fun applyServerConfig(config: JsonObject) {
        settings.update { s ->
            var next = s
            if (next.model.isEmpty() && config.str("model").isNotEmpty()) next = next.copy(model = config.str("model"))
            if (next.reasoningEffort.isEmpty() && config.str("reasoning_effort").isNotEmpty()) next = next.copy(reasoningEffort = config.str("reasoning_effort"))
            if (next.voice.isEmpty() && config.str("voice").isNotEmpty()) next = next.copy(voice = config.str("voice"))
            if (next.personality.isEmpty() && config.str("personality").isNotEmpty()) next = next.copy(personality = config.str("personality"))
            if (next.instruct.isEmpty() && config.str("instruct").isNotEmpty()) next = next.copy(instruct = config.str("instruct"))
            if (next.sttModel.isEmpty() && config.str("stt_model").isNotEmpty()) next = next.copy(sttModel = config.str("stt_model"))
            if (config.containsKey("parallel_agents")) next = next.copy(parallelAgents = config.bool("parallel_agents"))
            if (config.containsKey("background_model")) next = next.copy(backgroundModel = config.bool("background_model"))
            next
        }
    }

    private fun configPatch(s: AppSettings): JsonObject = buildJsonObject {
        if (s.model.isNotEmpty()) put("model", s.model)
        put("reasoning_effort", s.reasoningEffort)
        if (s.voice.isNotEmpty()) put("voice", s.voice)
        if (s.personality.isNotEmpty()) put("personality", s.personality)
        put("instruct", s.instruct)
        put("interrupt_ms", s.interruptMs)
        put("parallel_agents", s.parallelAgents)
        val caps = _state.value.bootstrap?.capabilities
        put("background_model", (caps == null || caps.backgroundModelAvailable) && s.backgroundModel)
        if (s.sttModel.isNotEmpty()) put("stt_model", s.sttModel)
    }

    /** The persisted default session config (POST /api/config) — same shape as the patch. */
    fun sessionConfigJson(s: AppSettings): JsonObject = buildJsonObject {
        if (s.model.isNotEmpty()) put("model", s.model)
        put("reasoning_effort", s.reasoningEffort)
        if (s.voice.isNotEmpty()) put("voice", s.voice)
        if (s.personality.isNotEmpty()) put("personality", s.personality)
        put("instruct", s.instruct)
        put("parallel_agents", s.parallelAgents)
        put("background_model", s.backgroundModel)
        if (s.sttModel.isNotEmpty()) put("stt_model", s.sttModel)
    }

    // ---------------------------------------------------------------- entries

    private fun entryId(): Long = nextEntryId++

    private fun addEntry(entry: Entry) {
        _state.update {
            if (it.entries.size > MAX_ENTRIES) it.copy(entries = it.entries.drop(it.entries.size - MAX_ENTRIES + 1) + entry)
            else it.copy(entries = it.entries + entry)
        }
    }

    private fun updateEntry(id: Long, transform: (Entry) -> Entry) {
        _state.update { st ->
            st.copy(entries = st.entries.map { if (it.id == id) transform(it) else it })
        }
    }

    private fun assistantId(key: String): Long {
        val existing = assistantEntryIds[key]
        if (existing != null) return existing
        val id = entryId()
        assistantEntryIds[key] = id
        return id
    }

    private fun streamAssistant(key: String, delta: String) {
        val k = key.ifEmpty { "assistant" }
        val id = assistantId(k)
        val existing = _state.value.entries.firstOrNull { it.id == id }
        if (existing == null) {
            addEntry(AssistantEntry(id, k, delta, streaming = true, thinking = false, textOnly = false))
        } else {
            val a = existing as? AssistantEntry ?: return
            updateEntry(id) { a.copy(text = a.text + delta, streaming = true) }
        }
    }

    private fun finishAssistant(key: String, text: String, spoken: Boolean) {
        val k = key.ifEmpty { "assistant" }
        val id = assistantId(k)
        val existing = _state.value.entries.firstOrNull { it.id == id } as? AssistantEntry
        val finalText = if (text.isNotEmpty()) text else existing?.text ?: ""
        if (existing == null) {
            addEntry(AssistantEntry(id, k, finalText, streaming = false, thinking = false, textOnly = !spoken))
        } else {
            updateEntry(id) { existing.copy(text = finalText, streaming = false, thinking = false, textOnly = !spoken) }
        }
    }

    private fun showThinking(key: String) {
        val k = key.ifEmpty { "assistant" }
        val id = assistantId(k)
        val existing = _state.value.entries.firstOrNull { it.id == id } as? AssistantEntry
        if (existing == null) {
            addEntry(AssistantEntry(id, k, "", streaming = false, thinking = true, textOnly = false))
        } else if (!existing.thinking) {
            updateEntry(id) { existing.copy(thinking = true) }
        }
    }

    private fun onToolCall(msg: JsonObject) {
        val callId = msg.str("id")
        val name = msg.str("name")
        addEntry(ToolEntry(entryId(), callId, name, ok = false, summary = "", category = msg.str("category")))
    }

    private fun onToolResult(msg: JsonObject) {
        val callId = msg.str("id")
        val target = _state.value.entries.firstOrNull { it is ToolEntry && it.callId == callId } as? ToolEntry
        val summary = msg.str("summary")
        val ok = msg.bool("ok")
        if (target == null) {
            addEntry(ToolEntry(entryId(), callId, msg.str("name"), ok, summary, null))
        } else {
            updateEntry(target.id) { target.copy(ok = ok, summary = summary) }
        }
    }

    private fun onConfirmRequest(msg: JsonObject) {
        addEntry(
            ConfirmEntry(
                id = entryId(),
                confirmId = msg.str("id"),
                tool = msg.str("tool"),
                name = msg.str("name"),
                summary = msg.str("summary"),
                preview = msg.str("preview").ifEmpty { null },
                danger = msg.bool("danger"),
                resolved = false,
                approved = null,
            )
        )
        _state.update { it.copy(phase = Phase.AWAITING_CONFIRMATION) }
    }

    private fun onConfirmResolved(msg: JsonObject) {
        val id = msg.str("id")
        val approved = msg.bool("approved")
        val target = _state.value.entries.lastOrNull { it is ConfirmEntry && it.confirmId == id && !it.resolved } as? ConfirmEntry
        target?.let { updateEntry(it.id) { c -> (c as ConfirmEntry).copy(resolved = true, approved = approved) } }
    }

    private fun onJobUpdate(msg: JsonObject) {
        val jobId = msg.str("id")
        val incoming = JobEntry(
            id = 0,
            jobId = jobId,
            title = msg.str("title"),
            kind = msg.str("kind"),
            status = msg.str("status"),
            ms = msg.long("ms"),
            result = msg.str("result").ifEmpty { null },
            error = msg.str("error").ifEmpty { null },
        )
        val existing = _state.value.entries.firstOrNull { it is JobEntry && it.jobId == jobId } as? JobEntry
        if (existing == null) {
            addEntry(incoming.copy(id = entryId()))
        } else {
            updateEntry(existing.id) { existing.copy(status = incoming.status, result = incoming.result, error = incoming.error, ms = incoming.ms) }
        }
    }

    private fun onActionCreated(msg: JsonObject) {
        _state.update { st ->
            val b = st.bootstrap
            if (b != null) st.copy(bootstrap = b.copy(actionsOpen = msg.int("open", b.actionsOpen)))
            else st
        }
    }

    private fun onMetrics(msg: JsonObject) {
        val l = msg["latency"] as? JsonObject ?: return
        _state.update {
            it.copy(
                metrics = Metrics(
                    sttMs = l.long("stt_ms"),
                    sttModel = l.str("stt_model"),
                    llmTtftMs = l.long("llm_ttft_ms"),
                    firstAudioMs = l.long("first_audio_ms"),
                    speechStartMs = l.long("speech_start_ms"),
                    turnMs = l.long("turn_ms"),
                )
            )
        }
    }

    private fun phaseOf(s: String): Phase = when (s) {
        "listening" -> Phase.LISTENING
        "thinking" -> Phase.THINKING
        "speaking" -> Phase.SPEAKING
        "awaiting_confirmation" -> Phase.AWAITING_CONFIRMATION
        else -> Phase.IDLE
    }

    companion object {
        const val MIN_UTTERANCE_MS = 250L
        private const val MAX_ENTRIES = 400
    }
}
