package com.otto.android.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.otto.android.core.ConnState
import com.otto.android.core.Phase
import com.otto.android.ui.theme.OttoColors

/**
 * The orb: a core circle wrapped in a soft radial-gradient glow, pure vector.
 *
 * offline → dim gray static · idle → 2.6s breathing · listening → follows the mic
 * level · thinking → fast subtle pulse · speaking → follows the speaker level with
 * an accent glow · awaiting confirmation → gentle two-beat pulse.
 */
@Composable
fun Orb(
    phase: Phase,
    micLevel: Float,
    speakerLevel: Float,
    conn: ConnState,
    modifier: Modifier = Modifier,
) {
    // smooth the raw audio levels so the orb doesn't flicker
    val mic by animateFloatAsState(
        targetValue = micLevel.coerceIn(0f, 1f),
        animationSpec = tween(90, easing = FastOutSlowInEasing),
        label = "micLevel",
    )
    val speaker by animateFloatAsState(
        targetValue = speakerLevel.coerceIn(0f, 1f),
        animationSpec = tween(120, easing = FastOutSlowInEasing),
        label = "speakerLevel",
    )

    val loop = rememberInfiniteTransition(label = "orb")
    // 0 → 1 → 0 over 2.6s (breathing)
    val breathe by loop.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Reverse),
        label = "breathe",
    )
    // 0 → 1 → 0 over 1.1s (thinking)
    val think by loop.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(550, easing = LinearEasing), RepeatMode.Reverse),
        label = "think",
    )
    // two soft beats per 1.4s cycle (awaiting confirmation)
    val confirmPulse by loop.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1400
                0f at 0
                1f at 240
                0.12f at 640
                1f at 1000
                0f at 1400
            },
        ),
        label = "confirmPulse",
    )

    val dim = OttoColors.DIM
    val accent = OttoColors.ACCENT
    val offline = conn == ConnState.OFFLINE

    val scale: Float
    val core: Color
    val coreAlpha: Float
    val glow: Float
    val ring: Float // reactive outer ring level; < 0 hides the ring

    when {
        offline -> {
            scale = 1f; core = dim; coreAlpha = 0.35f; glow = 0f; ring = -1f
        }
        phase == Phase.LISTENING -> {
            scale = 1.05f + mic * 0.35f
            core = lerp(dim, accent, 0.25f)
            coreAlpha = 0.9f
            glow = mic * 0.6f
            ring = mic
        }
        phase == Phase.THINKING -> {
            scale = 1f + 0.03f * think
            core = dim
            coreAlpha = 0.55f + 0.25f * think
            glow = 0.1f + 0.25f * think
            ring = -1f
        }
        phase == Phase.SPEAKING -> {
            scale = 1.05f + speaker * 0.25f
            core = accent
            coreAlpha = 0.95f
            glow = 0.25f + 0.75f * speaker
            ring = speaker
        }
        phase == Phase.AWAITING_CONFIRMATION -> {
            scale = 1f + 0.06f * confirmPulse
            core = lerp(dim, accent, 0.3f)
            coreAlpha = 0.8f
            glow = 0.1f + 0.3f * confirmPulse
            ring = -1f
        }
        else -> { // idle: slow breathing
            scale = 1f + 0.06f * breathe
            core = dim
            coreAlpha = 0.5f + 0.3f * breathe
            glow = 0.15f * breathe
            ring = -1f
        }
    }

    Canvas(modifier = modifier.size(190.dp)) {
        val r = size.minDimension * 0.5f
        val coreR = r * 0.30f * scale
        val glowR = coreR * (2.8f + 1.4f * glow)

        // soft outer glow: radial gradient fading to transparent
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(core.copy(alpha = 0.30f * (0.4f + glow)), Color.Transparent),
                center = center,
                radius = glowR,
            ),
            radius = glowR,
        )
        // reactive ring (listening/speaking) tracking the audio level
        if (ring > 0f) {
            drawCircle(
                color = core.copy(alpha = 0.12f + 0.5f * ring),
                radius = coreR * (1.5f + 0.8f * ring),
                style = Stroke(width = r * 0.02f),
            )
        }
        drawCircle(color = core.copy(alpha = coreAlpha), radius = coreR)
        drawCircle(color = Color.White.copy(alpha = 0.05f), radius = coreR * 0.75f)
    }
}
