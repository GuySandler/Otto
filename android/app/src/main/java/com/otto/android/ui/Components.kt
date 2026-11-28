package com.otto.android.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.otto.android.core.ConnState
import com.otto.android.core.Metrics
import com.otto.android.core.Phase
import com.otto.android.ui.theme.OttoColors
import java.util.Locale

/** Dot + word pill for the socket connection (Offline / Connecting / Live). */
@Composable
fun ConnPill(conn: ConnState, modifier: Modifier = Modifier) {
    val (word, color) = when (conn) {
        ConnState.OFFLINE -> "Offline" to OttoColors.ERROR
        ConnState.CONNECTING -> "Connecting" to OttoColors.WARN
        ConnState.CONNECTED -> "Live" to OttoColors.OK
    }
    Surface(
        color = OttoColors.SURFACE,
        contentColor = OttoColors.DIM,
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, OttoColors.LINE),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Box(Modifier.size(7.dp).background(color, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(word, fontSize = 11.sp)
        }
    }
}

/** State line under the orb; shows the phase detail when the server sends one. */
@Composable
fun PhaseLine(phase: Phase, detail: String, modifier: Modifier = Modifier) {
    val text = if (detail.isNotEmpty()) detail else when (phase) {
        Phase.IDLE -> "Idle"
        Phase.LISTENING -> "Listening…"
        Phase.THINKING -> "Thinking…"
        Phase.SPEAKING -> "Speaking…"
        Phase.AWAITING_CONFIRMATION -> "Waiting for an answer"
    }
    Text(text, color = OttoColors.DIM, fontSize = 12.sp, modifier = modifier)
}

/** The user's turn: a quiet bubble hugging the right edge, no avatar, no timestamp. */
@Composable
fun UserBubble(text: String, source: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            color = OttoColors.SURFACE2,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, OttoColors.LINE),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(text, color = OttoColors.TEXT, fontSize = 14.sp)
                if (source == "typed") {
                    Text("typed", color = OttoColors.DIM, fontSize = 10.sp)
                }
            }
        }
    }
}

/** Otto's replies: plain text on the background, no bubble. */
@Composable
fun AssistantBlock(
    text: String,
    streaming: Boolean,
    thinking: Boolean,
    textOnly: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        if (text.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text, color = OttoColors.TEXT, fontSize = 15.sp)
                if (streaming) {
                    Spacer(Modifier.width(3.dp))
                    StreamingDot()
                }
            }
        }
        if (thinking) {
            Text("reasoning…", color = OttoColors.DIM, fontSize = 12.sp, fontStyle = FontStyle.Italic)
        }
        if (textOnly) {
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Transparent,
                border = BorderStroke(1.dp, OttoColors.LINE),
            ) {
                Text(
                    "text only",
                    color = OttoColors.DIM,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun StreamingDot() {
    val loop = rememberInfiniteTransition(label = "streaming")
    val alpha by loop.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(450), RepeatMode.Reverse),
        label = "streamingAlpha",
    )
    Box(Modifier.size(7.dp).background(OttoColors.ACCENT.copy(alpha = alpha), CircleShape))
}

/** Tool call: 1px-bordered muted surface with a pending/ok/error status dot. */
@Composable
fun ToolCard(name: String, ok: Boolean, summary: String, modifier: Modifier = Modifier) {
    val pending = !ok && summary.isEmpty()
    val dotColor = when {
        pending -> OttoColors.DIM
        ok -> OttoColors.OK
        else -> OttoColors.ERROR
    }
    Surface(
        color = OttoColors.SURFACE,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, OttoColors.LINE),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(name, color = OttoColors.TEXT, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                if (pending) {
                    Spacer(Modifier.weight(1f))
                    Text("running", color = OttoColors.DIM, fontSize = 11.sp)
                }
            }
            if (summary.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(summary, color = OttoColors.DIM, fontSize = 12.sp)
            }
        }
    }
}

/** Confirmation request: summary + optional monospace preview + Approve/Deny. */
@Composable
fun ConfirmCard(
    title: String,
    summary: String,
    preview: String?,
    danger: Boolean,
    resolved: Boolean,
    approved: Boolean?,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = OttoColors.SURFACE,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (danger && !resolved) OttoColors.ERROR.copy(alpha = 0.55f) else OttoColors.LINE),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    color = OttoColors.TEXT,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (resolved) {
                    val (word, color) = if (approved == true) "approved" to OttoColors.OK else "denied" to OttoColors.DIM
                    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.12f)) {
                        Text(
                            word,
                            color = color,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (summary.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(summary, color = OttoColors.DIM, fontSize = 12.sp)
            }
            if (!preview.isNullOrEmpty()) {
                Spacer(Modifier.height(6.dp))
                Surface(color = OttoColors.SURFACE2, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        preview,
                        color = OttoColors.DIM,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                    )
                }
            }
            if (!resolved) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = onApprove,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = OttoColors.ACCENT.copy(alpha = 0.14f),
                            contentColor = OttoColors.ACCENT,
                        ),
                    ) { Text("Approve") }
                    FilledTonalButton(
                        onClick = onDeny,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (danger) OttoColors.ERROR.copy(alpha = 0.16f) else OttoColors.SURFACE2,
                            contentColor = if (danger) OttoColors.ERROR else OttoColors.DIM,
                        ),
                    ) { Text("Deny") }
                }
            }
        }
    }
}

/** Background job: 1px-bordered card with a status chip. */
@Composable
fun JobCard(title: String, status: String, result: String?, error: String?, modifier: Modifier = Modifier) {
    val (chipColor, label) = when (status) {
        "running" -> OttoColors.ACCENT to "running"
        "queued" -> OttoColors.DIM to "queued"
        "done" -> OttoColors.OK to "done"
        "failed" -> OttoColors.ERROR to "failed"
        "cancelled" -> OttoColors.DIM to "cancelled"
        else -> OttoColors.DIM to status
    }
    Surface(
        color = OttoColors.SURFACE,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, OttoColors.LINE),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    color = OttoColors.TEXT,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Surface(shape = RoundedCornerShape(50), color = chipColor.copy(alpha = 0.12f)) {
                    Text(
                        label,
                        color = chipColor,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            val detail = error ?: result
            if (!detail.isNullOrEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(detail, color = if (error != null) OttoColors.ERROR else OttoColors.DIM, fontSize = 12.sp)
            }
        }
    }
}

/** Quiet one-line notice (info/warn/error), no card chrome. */
@Composable
fun NoticeCard(level: String, message: String, modifier: Modifier = Modifier) {
    val color = when (level) {
        "warn" -> OttoColors.WARN
        "error" -> OttoColors.ERROR
        else -> OttoColors.DIM
    }
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(message, color = color, fontSize = 12.sp)
    }
}

private fun msFmt(ms: Long): String =
    if (ms >= 1000) String.format(Locale.US, "%.1fs", ms / 1000.0) else "${ms}ms"

/** Quiet monospace latency line, hidden while there are no metrics. */
@Composable
fun MetricsRow(metrics: Metrics?, modifier: Modifier = Modifier) {
    if (metrics == null) return
    val parts = buildList {
        add("stt ${msFmt(metrics.sttMs)}")
        add("ttft ${msFmt(metrics.llmTtftMs)}")
        if (metrics.firstAudioMs > 0) add("first audio ${msFmt(metrics.firstAudioMs)}")
        add("turn ${msFmt(metrics.turnMs)}")
    }
    Text(
        parts.joinToString(" · "),
        color = OttoColors.DIM,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        modifier = modifier,
    )
}
