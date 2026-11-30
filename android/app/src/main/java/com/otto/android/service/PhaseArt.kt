package com.otto.android.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.otto.android.core.Phase
import com.otto.android.ui.theme.OttoColors

/**
 * Phase-keyed album art for Android Auto + the session notification: a 512×512
 * twin of the UI orb — dark background, soft radial glow, dim core and a
 * phase-colored ring, using the same palette as the web orb
 * (idle dim gray · listening green · thinking purple · speaking blue ·
 * awaiting confirmation amber).
 *
 * Bitmaps are cached per phase: onState fires on every state tick and must
 * not redraw each time. Main-thread only (both callers run on Main).
 */
private val cache = HashMap<Phase, Bitmap>()

internal fun phaseBitmap(context: Context, phase: Phase): Bitmap =
    cache.getOrPut(phase) { drawPhase(phase) }

private fun drawPhase(phase: Phase): Bitmap {
    val size = 512
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)

    val r = size * 0.5f
    val cx = r
    val cy = r
    val coreR = r * 0.30f
    val glowR = coreR * 2.8f

    val phaseColor = when (phase) {
        Phase.IDLE -> OttoColors.DIM
        Phase.LISTENING -> OttoColors.OK
        Phase.THINKING -> Color(0xFF9B8CEB)
        Phase.SPEAKING -> Color(0xFF8CA7EB)
        Phase.AWAITING_CONFIRMATION -> Color(0xFFE2C482)
    }

    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OttoColors.BG.toArgb() }
    canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bg)

    // soft outer glow: radial gradient fading to transparent (the orb's halo)
    val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx, cy, glowR,
            phaseColor.copy(alpha = 0.42f).toArgb(),
            Color.Transparent.toArgb(),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(cx, cy, glowR, glow)

    // dim gray core + subtle inner highlight, like the orb's core circles
    val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OttoColors.DIM.copy(alpha = 0.75f).toArgb()
    }
    canvas.drawCircle(cx, cy, coreR, core)
    val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.White.copy(alpha = 0.05f).toArgb()
    }
    canvas.drawCircle(cx, cy, coreR * 0.75f, highlight)

    // the phase-colored ring around the core
    val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = phaseColor.copy(alpha = 0.9f).toArgb()
        style = Paint.Style.STROKE
        strokeWidth = r * 0.025f
    }
    canvas.drawCircle(cx, cy, coreR * 1.5f, ring)

    return bmp
}
