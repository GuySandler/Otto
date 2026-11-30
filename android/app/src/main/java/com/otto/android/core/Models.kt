package com.otto.android.core

import kotlinx.serialization.json.JsonObject

/** Server session state (mirrors `state` messages + `ready.state`). */
enum class Phase { IDLE, LISTENING, THINKING, SPEAKING, AWAITING_CONFIRMATION }

/** Socket connection state shown in the top bar pill. */
enum class ConnState { OFFLINE, CONNECTING, CONNECTED }

/** Transcript entries — the log in the middle of the screen. */
sealed interface Entry {
    val id: Long
}

data class UserEntry(
    override val id: Long,
    val text: String,
    val source: String, // "voice" | "typed"
) : Entry

data class AssistantEntry(
    override val id: Long,
    val key: String, // assistant message id from the server
    val text: String,
    val streaming: Boolean,
    val thinking: Boolean,
    val textOnly: Boolean, // spoken == false
) : Entry

data class ToolEntry(
    override val id: Long,
    val callId: String,
    val name: String,
    val ok: Boolean,
    val summary: String,
    val category: String?,
) : Entry

data class ConfirmEntry(
    override val id: Long,
    val confirmId: String,
    val tool: String,
    val name: String,
    val summary: String,
    val preview: String?,
    val danger: Boolean,
    val resolved: Boolean,
    val approved: Boolean?,
) : Entry

data class JobEntry(
    override val id: Long,
    val jobId: String,
    val title: String,
    val kind: String,
    val status: String, // queued/running/done/failed/cancelled
    val ms: Long,
    val result: String?,
    val error: String?,
) : Entry

data class NoticeEntry(
    override val id: Long,
    val level: String, // info/warn/error
    val message: String,
) : Entry

data class Metrics(
    val sttMs: Long = 0,
    val sttModel: String = "",
    val llmTtftMs: Long = 0,
    val firstAudioMs: Long = 0,
    val speechStartMs: Long = 0,
    val turnMs: Long = 0,
)

data class User(
    val email: String = "",
    val name: String = "",
    val initials: String = "",
)

data class ModelOption(val id: String, val label: String, val default: Boolean)
data class VoiceOption(val id: String, val label: String)
data class PersonalityOption(val id: String, val name: String, val description: String)

data class Capabilities(
    val parallelAgents: Boolean = true,
    val backgroundModelAvailable: Boolean = false,
    val backgroundModelId: String = "",
)

/** Google OAuth status (server /api/connections + bootstrap.connections). */
data class GoogleConnection(
    val connected: Boolean = false,
    val configured: Boolean = false,
    val clientId: String = "",
    val androidClientId: String = "",
    val scopes: List<String> = emptyList(),
)

/** Slack bot-token status. Tokens are write-only: only team/detail come back. */
data class SlackConnection(
    val connected: Boolean = false,
    val configured: Boolean = false,
    val team: String? = null,
    val detail: String = "",
)

/** Account connections shown in Settings > Connections. */
data class Connections(
    val google: GoogleConnection = GoogleConnection(),
    val slack: SlackConnection = SlackConnection(),
)

/** Parsed `/api/bootstrap` — feeds the settings sheet. */
data class Bootstrap(
    val user: User = User(),
    val models: List<ModelOption> = emptyList(),
    val sttModels: List<ModelOption> = emptyList(),
    val personalities: List<PersonalityOption> = emptyList(),
    val voices: List<VoiceOption> = emptyList(),
    val capabilities: Capabilities = Capabilities(),
    val connections: Connections = Connections(),
    val actionsOpen: Int = 0,
    val config: JsonObject? = null,
)

/** A saved chat session (persisted on socket close; Settings > History, Auto browse). */
data class SavedSession(
    val id: String,
    val startedAt: Long,
    val endedAt: Long,
    val firstUserText: String,
    val entryCount: Int,
)

/** Everything the UI renders; one immutable snapshot per change. */
data class UiState(
    val conn: ConnState = ConnState.OFFLINE,
    val phase: Phase = Phase.IDLE,
    val phaseDetail: String = "",
    val micLevel: Float = 0f,
    val speakerLevel: Float = 0f,
    val caption: String = "",
    val entries: List<Entry> = emptyList(),
    val sessionId: String = "",
    val metrics: Metrics? = null,
    val bootstrap: Bootstrap? = null,
    val micRunning: Boolean = false,
    val muted: Boolean = false, // mic muted via the composer toggle
    val micPermissionNeeded: Boolean = false,
    val holding: Boolean = false, // push-to-talk active
    val serverError: String = "", // fatal-ish banner (auth expired, unreachable server…)
    val bargeIns: Int = 0,
)
