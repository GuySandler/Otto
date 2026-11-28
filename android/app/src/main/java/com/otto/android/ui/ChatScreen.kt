package com.otto.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.otto.android.core.AssistantEntry
import com.otto.android.core.ConfirmEntry
import com.otto.android.core.Entry
import com.otto.android.core.JobEntry
import com.otto.android.core.NoticeEntry
import com.otto.android.core.OttoClient
import com.otto.android.core.Phase
import com.otto.android.core.ToolEntry
import com.otto.android.core.UiState
import com.otto.android.core.UserEntry
import com.otto.android.ui.theme.OttoColors

/**
 * The conversation: top bar, orb hero, transcript, pinned confirmation, composer.
 * State arrives as an immutable snapshot; this screen never collects flows itself.
 */
@Composable
fun ChatScreen(client: OttoClient, state: UiState, onSignOut: () -> Unit) {
    var showSettings by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var micPressed by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // auto-scroll as the transcript grows
    LaunchedEffect(state.entries.size) {
        if (state.entries.isNotEmpty()) listState.animateScrollToItem(state.entries.size - 1)
    }

    val speaking = state.phase == Phase.SPEAKING

    // while a confirmation is pending, pin the latest unresolved card above the composer
    val pinnedConfirm = remember(state.entries, state.phase) {
        if (state.phase == Phase.AWAITING_CONFIRMATION) {
            state.entries.lastOrNull { it is ConfirmEntry && !it.resolved } as? ConfirmEntry
        } else {
            null
        }
    }

    Box(Modifier.fillMaxSize().background(OttoColors.BG)) {
        Column(Modifier.fillMaxSize()) {
            // ---------------------------------------------------------- top bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text("Otto", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = OttoColors.TEXT)
                Spacer(Modifier.width(10.dp))
                ConnPill(state.conn)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = OttoColors.DIM)
                }
                IconButton(onClick = onSignOut) {
                    Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "Sign out", tint = OttoColors.DIM)
                }
            }

            // ------------------------------------------------- slim error banner
            if (state.serverError.isNotEmpty()) {
                Text(
                    state.serverError,
                    color = OttoColors.ERROR,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(OttoColors.ERROR.copy(alpha = 0.12f))
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            // ------------------------------------------------------ orb + phase
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
            ) {
                Orb(
                    phase = state.phase,
                    micLevel = state.micLevel,
                    speakerLevel = state.speakerLevel,
                    conn = state.conn,
                )
                PhaseLine(state.phase, state.phaseDetail)
                if (state.caption.isNotEmpty()) {
                    Text(
                        state.caption,
                        color = OttoColors.DIM,
                        fontSize = 13.sp,
                        fontStyle = FontStyle.Italic,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                    )
                }
            }

            // -------------------------------------------------------- transcript
            Box(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.entries, key = { it.id }) { entry ->
                        EntryView(client, entry)
                    }
                }
                if (state.entries.isEmpty()) {
                    Text(
                        "Hold the mic and talk",
                        color = OttoColors.DIM,
                        fontSize = 14.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }

            // -------------------------------------- pinned confirm (one-tap answer)
            if (pinnedConfirm != null) {
                ConfirmCard(
                    title = pinnedConfirm.name,
                    summary = pinnedConfirm.summary,
                    preview = pinnedConfirm.preview,
                    danger = pinnedConfirm.danger,
                    resolved = pinnedConfirm.resolved,
                    approved = pinnedConfirm.approved,
                    onApprove = { client.confirm(pinnedConfirm.confirmId, true) },
                    onDeny = { client.confirm(pinnedConfirm.confirmId, false) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            // ---------------------------------------------------------- composer
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                // big circular button: push-to-talk while idle, Stop while speaking
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(if (micPressed) OttoColors.SURFACE2 else OttoColors.SURFACE)
                        .border(
                            1.dp,
                            when {
                                speaking -> OttoColors.ACCENT
                                micPressed -> OttoColors.ACCENT
                                else -> OttoColors.LINE
                            },
                            CircleShape,
                        )
                        .pointerInput(speaking) {
                            detectTapGestures(
                                onPress = {
                                    if (speaking) {
                                        client.cancelTurn()
                                    } else {
                                        micPressed = true
                                        client.holdStart()
                                        try {
                                            tryAwaitRelease()
                                        } finally {
                                            micPressed = false
                                            client.holdEnd()
                                        }
                                    }
                                },
                            )
                        },
                ) {
                    if (speaking) {
                        Icon(
                            Icons.Filled.Stop,
                            contentDescription = "Stop",
                            tint = OttoColors.ACCENT,
                            modifier = Modifier.size(30.dp),
                        )
                    } else {
                        Icon(
                            Icons.Filled.Mic,
                            contentDescription = "Hold to talk",
                            tint = if (micPressed) OttoColors.ACCENT else OttoColors.TEXT,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("Type or hold the mic…", color = OttoColors.DIM) },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = OttoColors.SURFACE,
                        unfocusedContainerColor = OttoColors.SURFACE,
                        focusedBorderColor = OttoColors.LINE,
                        unfocusedBorderColor = OttoColors.LINE,
                        cursorColor = OttoColors.ACCENT,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                IconButton(
                    onClick = {
                        client.sendText(draft)
                        draft = ""
                    },
                    enabled = draft.isNotBlank(),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        tint = if (draft.isNotBlank()) OttoColors.ACCENT else OttoColors.DIM,
                    )
                }
            }

            MetricsRow(state.metrics, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        }
    }

    if (showSettings) {
        SettingsSheet(
            client = client,
            state = state,
            settings = client.appSettings.value,
            onSignOut = onSignOut,
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun EntryView(client: OttoClient, entry: Entry) {
    when (entry) {
        is UserEntry -> UserBubble(entry.text, entry.source)
        is AssistantEntry -> AssistantBlock(entry.text, entry.streaming, entry.thinking, entry.textOnly)
        is ToolEntry -> ToolCard(entry.name, entry.ok, entry.summary)
        is ConfirmEntry -> ConfirmCard(
            title = entry.name,
            summary = entry.summary,
            preview = entry.preview,
            danger = entry.danger,
            resolved = entry.resolved,
            approved = entry.approved,
            onApprove = { client.confirm(entry.confirmId, true) },
            onDeny = { client.confirm(entry.confirmId, false) },
        )
        is JobEntry -> JobCard(entry.title, entry.status, entry.result, entry.error)
        is NoticeEntry -> NoticeCard(entry.level, entry.message)
    }
}
