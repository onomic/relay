package com.carlink.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos

private val RelayCyan = Color(0xFF38BDF8)
private val RelayIce = Color(0xFFBAE6FD)
private val RelayAmber = Color(0xFFFBBF24)
private val RelayAmberDeep = Color(0xFFF59E0B)
private val ObsidianTop = Color(0xFF192536)
private val ObsidianBottom = Color(0xFF070B11)
private val CowlDome = Color(0xFF15202E)

/**
 * Option D3 ("Cockpit Horizon" — Brushed Obsidian Glass) Relay brand emblem.
 * Uses drawWithCache so radial gradients are allocated once per size rather than per frame.
 */
@Composable
fun RelayD3Badge(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    showGlassContainer: Boolean = true,
) {
    val shape = RoundedCornerShape(size * 0.27f)
    val containerMod =
        if (showGlassContainer) {
            modifier
                .size(size)
                .clip(shape)
                .background(
                    Brush.linearGradient(
                        colors = listOf(ObsidianTop, ObsidianBottom),
                    ),
                )
                .border(
                    width = 1.dp,
                    color = RelayCyan.copy(alpha = 0.34f),
                    shape = shape,
                )
        } else {
            modifier.size(size)
        }

    val scale = if (showGlassContainer) 0.94f else 1.0f
    Box(
        modifier =
            containerMod.drawWithCache {
                val s = (this.size.minDimension / 512f) * scale
                val ox = (this.size.width - 512f * s) / 2f
                val oy = (this.size.height - 512f * s) / 2f
                val amberCenter = Offset(ox + 256f * s, oy + 325f * s)
                val cyanCenter = Offset(ox + 256f * s, oy + 172f * s)
                val amberBrush =
                    Brush.radialGradient(
                        colors = listOf(RelayAmber.copy(alpha = 0.28f), Color.Transparent),
                        center = amberCenter,
                        radius = 132f * s,
                    )
                val cyanBrush =
                    Brush.radialGradient(
                        colors = listOf(RelayCyan.copy(alpha = 0.26f), Color.Transparent),
                        center = cyanCenter,
                        radius = 118f * s,
                    )
                onDrawBehind {
                    drawCockpitHorizonEmblem(
                        emblemScale = scale,
                        amberGlow = amberBrush,
                        cyanGlow = cyanBrush,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {}
}

/**
 * Option 2 ("Concentric Breathing Halos") ambient pulse for Relay's minimal
 * Connecting / Ready to Pair screen.
 *
 * Reads the animation phase ONLY in the draw and graphicsLayer phases (zero Compose
 * recompositions per frame, zero per-frame Brush/gradient allocations).
 */
@Composable
fun RelayConnectingPulse(
    modifier: Modifier = Modifier,
    diameter: Dp = 276.dp,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "relay_breathing_halos")
    val phaseState =
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 2600, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "halo_phase",
        )

    Box(modifier = modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val phase = phaseState.value
            val innerWave = haloWave(phase, 0.00f)
            val midWave = haloWave(phase, 0.08f)
            val outerWave = haloWave(phase, 0.16f)

            val center = Offset(size.width / 2f, size.height / 2f)
            val maxR = size.minDimension / 2f

            // Soft zero-allocation ambient cyan & amber blooms
            drawCircle(
                color = RelayCyan.copy(alpha = 0.05f + 0.06f * midWave),
                radius = maxR * (0.78f + 0.14f * outerWave),
                center = center,
            )
            drawCircle(
                color = RelayAmber.copy(alpha = 0.06f + 0.07f * innerWave),
                radius = maxR * (0.42f + 0.10f * innerWave),
                center = Offset(center.x, center.y + maxR * 0.10f),
            )

            // Outer sky-cyan halo ring (lagged 0.16 cycle)
            drawGlowingRing(
                center = center,
                maxR = maxR,
                color = RelayCyan,
                baseRadiusFrac = 0.89f,
                scaleMin = 0.89f,
                scaleMax = 1.06f,
                alphaMin = 0.18f,
                alphaMax = 0.78f,
                strokeDp = 1.6f,
                w = outerWave,
            )

            // Middle sky-cyan halo ring (lagged 0.08 cycle)
            drawGlowingRing(
                center = center,
                maxR = maxR,
                color = RelayCyan,
                baseRadiusFrac = 0.69f,
                scaleMin = 0.88f,
                scaleMax = 1.06f,
                alphaMin = 0.22f,
                alphaMax = 0.86f,
                strokeDp = 1.9f,
                w = midWave,
            )

            // Inner warm Outback-amber halo ring (leads the breath)
            drawGlowingRing(
                center = center,
                maxR = maxR,
                color = RelayAmber,
                baseRadiusFrac = 0.50f,
                scaleMin = 0.90f,
                scaleMax = 1.08f,
                alphaMin = 0.28f,
                alphaMax = 0.92f,
                strokeDp = 1.9f,
                w = innerWave,
            )
        }

        RelayD3Badge(
            modifier =
                Modifier.graphicsLayer {
                    val scale = 0.97f + 0.06f * haloWave(phaseState.value, 0.00f)
                    scaleX = scale
                    scaleY = scale
                },
            size = diameter * 0.55f,
            showGlassContainer = false,
        )
    }
}

private fun haloWave(
    phase: Float,
    offset: Float,
): Float {
    val p = (phase - offset + 1f) % 1f
    return (1f - cos(p * 2f * PI.toFloat())) / 2f
}

private fun DrawScope.drawGlowingRing(
    center: Offset,
    maxR: Float,
    color: Color,
    baseRadiusFrac: Float,
    scaleMin: Float,
    scaleMax: Float,
    alphaMin: Float,
    alphaMax: Float,
    strokeDp: Float,
    w: Float,
) {
    val r = maxR * baseRadiusFrac * (scaleMin + (scaleMax - scaleMin) * w)
    val coreAlpha = alphaMin + (alphaMax - alphaMin) * w
    drawCircle(
        color = color.copy(alpha = 0.16f * w),
        radius = r,
        center = center,
        style = Stroke(width = (strokeDp * 6.0f).dp.toPx()),
    )
    drawCircle(
        color = color.copy(alpha = 0.26f * w),
        radius = r,
        center = center,
        style = Stroke(width = (strokeDp * 2.8f).dp.toPx()),
    )
    drawCircle(
        color = color.copy(alpha = coreAlpha),
        radius = r,
        center = center,
        style = Stroke(width = strokeDp.dp.toPx()),
    )
}

private fun DrawScope.drawCockpitHorizonEmblem(
    emblemScale: Float,
    amberGlow: Brush,
    cyanGlow: Brush,
) {
    val s = (size.minDimension / 512f) * emblemScale
    val ox = (size.width - 512f * s) / 2f
    val oy = (size.height - 512f * s) / 2f

    fun px(v: Float) = ox + v * s
    fun py(v: Float) = oy + v * s
    fun len(v: Float) = v * s

    drawCircle(
        brush = amberGlow,
        radius = len(132f),
        center = Offset(px(256f), py(325f)),
    )
    drawCircle(
        brush = cyanGlow,
        radius = len(118f),
        center = Offset(px(256f), py(172f)),
    )

    drawArc(
        color = CowlDome.copy(alpha = 0.90f),
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(px(184f), py(276f)),
        size = Size(len(144f), len(144f)),
    )

    drawArc(
        color = RelayAmber,
        startAngle = 200f,
        sweepAngle = 140f,
        useCenter = false,
        topLeft = Offset(px(164f), py(258f)),
        size = Size(len(184f), len(184f)),
        style = Stroke(width = len(16.5f), cap = StrokeCap.Round),
    )
    drawArc(
        color = RelayAmberDeep,
        startAngle = 202f,
        sweepAngle = 136f,
        useCenter = false,
        topLeft = Offset(px(188f), py(282f)),
        size = Size(len(136f), len(136f)),
        style = Stroke(width = len(11.5f), cap = StrokeCap.Round),
    )

    drawArc(
        color = RelayCyan,
        startAngle = 218f,
        sweepAngle = 104f,
        useCenter = false,
        topLeft = Offset(px(136f), py(214f)),
        size = Size(len(240f), len(240f)),
        style = Stroke(width = len(20f), cap = StrokeCap.Round),
    )

    val upperStroke = Stroke(width = len(20f), cap = StrokeCap.Round)
    drawArc(
        color = RelayCyan,
        startAngle = 218f,
        sweepAngle = 36f,
        useCenter = false,
        topLeft = Offset(px(102f), py(178f)),
        size = Size(len(308f), len(308f)),
        style = upperStroke,
    )
    drawArc(
        color = RelayCyan,
        startAngle = 286f,
        sweepAngle = 36f,
        useCenter = false,
        topLeft = Offset(px(102f), py(178f)),
        size = Size(len(308f), len(308f)),
        style = upperStroke,
    )

    val diamondCenter = Offset(px(256f), py(166f))
    rotate(degrees = 45f, pivot = diamondCenter) {
        val outer = len(42f)
        drawRoundRect(
            color = RelayCyan,
            topLeft = Offset(diamondCenter.x - outer / 2f, diamondCenter.y - outer / 2f),
            size = Size(outer, outer),
            cornerRadius = CornerRadius(len(5f), len(5f)),
            style = Stroke(width = len(12.5f), join = StrokeJoin.Round),
        )
        val inner = len(19f)
        drawRoundRect(
            color = RelayIce,
            topLeft = Offset(diamondCenter.x - inner / 2f, diamondCenter.y - inner / 2f),
            size = Size(inner, inner),
            cornerRadius = CornerRadius(len(3f), len(3f)),
        )
    }
}
