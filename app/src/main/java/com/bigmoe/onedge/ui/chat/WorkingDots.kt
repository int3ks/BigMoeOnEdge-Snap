package com.bigmoe.onedge.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The live-status "working" cue: a few dots moving in 3D (orbit, tumbling tetrahedron, cube, helix, atom, …), drawn
 * with depth (near dots bigger and brighter). Which figure is random and changes every 15–25 s.
 *
 * Cost (see SlowBlink.kt for why this matters while the engine computes): about 20 frames a second instead of every
 * display frame; the time is read only in the draw phase (no recomposition), and [withFrameNanos] suspends while the
 * app is in the background, so nothing is drawn then.
 */
@Composable
internal fun WorkingDots(modifier: Modifier = Modifier) {
    var figure by remember { mutableIntStateOf(Random.nextInt(FIGURES.size)) }
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) {
            delay(FRAME_MS)
            withFrameNanos { time.floatValue = (it - start) / 1e9f }
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(Random.nextLong(15_000, 25_000))
            val next = Random.nextInt(FIGURES.size - 1)
            figure = if (next >= figure) next + 1 else next
        }
    }
    val a = MaterialTheme.colorScheme.primary
    val b = MaterialTheme.colorScheme.tertiary
    Canvas(modifier.size(18.dp)) {
        val pts = FIGURES[figure](time.floatValue)
        val r = size.minDimension / 2f
        val dot = r * if (pts.size > 6) 0.17f else 0.22f
        val reach = r - dot
        pts.withIndex().sortedBy { it.value.z }.forEach { (i, p) ->
            val near = ((p.z + 1f) / 2f).coerceIn(0f, 1f)
            drawCircle(
                color = lerp(a, b, if (pts.size > 1) i / (pts.size - 1f) else 0f),
                radius = dot * (0.55f + 0.45f * near),
                center = Offset(center.x + p.x * reach, center.y + p.y * reach),
                alpha = 0.35f + 0.65f * near
            )
        }
    }
}

private const val FRAME_MS = 45L

private class P(val x: Float, val y: Float, val z: Float)

/** Rotates around Y by [ay], then around X by [ax]. */
private fun rot(x: Float, y: Float, z: Float, ay: Float, ax: Float): P {
    val x1 = x * cos(ay) + z * sin(ay)
    val z1 = -x * sin(ay) + z * cos(ay)
    val y2 = y * cos(ax) - z1 * sin(ax)
    val z2 = y * sin(ax) + z1 * cos(ax)
    return P(x1, y2, z2)
}

private val S3 = 1f / sqrt(3f)
private val TETRA = listOf(floatArrayOf(1f, 1f, 1f), floatArrayOf(1f, -1f, -1f), floatArrayOf(-1f, 1f, -1f), floatArrayOf(-1f, -1f, 1f))
private val CUBE = (0 until 8).map { floatArrayOf(if (it and 1 == 0) -1f else 1f, if (it and 2 == 0) -1f else 1f, if (it and 4 == 0) -1f else 1f) }

private val FIGURES: List<(Float) -> List<P>> = listOf(
    // Four dots on a tilted ring.
    { t -> List(4) { i -> val a = t * 2.4f + i * (PI / 2).toFloat(); rot(cos(a), 0f, sin(a), 0f, 0.45f) } },
    // Tumbling tetrahedron.
    { t -> TETRA.map { v -> rot(v[0] * S3, v[1] * S3, v[2] * S3, t * 1.9f, t * 1.2f) } },
    // Rotating cube corners.
    { t -> CUBE.map { v -> rot(v[0] * S3, v[1] * S3, v[2] * S3, t * 1.4f, 0.5f + 0.3f * sin(t * 0.7f)) } },
    // Double helix turning about the vertical axis.
    { t -> List(8) { i ->
        val k = i / 2; val a = t * 2.6f + k * 1.1f + if (i % 2 == 0) 0f else PI.toFloat()
        rot(0.8f * cos(a), -0.75f + k * 0.5f, 0.8f * sin(a), 0f, 0.15f)
    } },
    // Atom: three electrons on orbits 60° apart around a nucleus.
    { t -> listOf(P(0f, 0f, 0f)) + List(3) { i ->
        val a = t * 3f + i * 2.1f
        val e = rot(cos(a), 0f, sin(a) * 0.35f, 0f, 0f)
        val turn = i * (PI / 3).toFloat()
        P(e.x * cos(turn) - e.y * sin(turn), e.x * sin(turn) + e.y * cos(turn), e.z * 2.8f)
    } },
    // Three dots hopping in a wave, seen slightly from above.
    { t -> List(3) { i -> rot(-0.7f + i * 0.7f, -0.55f * sin(t * 5f - i * 0.9f).coerceAtLeast(0f) + 0.2f, 0f, t * 0.8f, 0.3f) } },
    // Spiral: five dots winding in and out.
    { t -> List(5) { i ->
        val a = t * 2.2f + i * 1.26f; val rr = 0.35f + 0.65f * ((sin(t * 1.3f + i * 0.6f) + 1f) / 2f)
        rot(rr * cos(a), rr * sin(a), 0.6f * sin(a * 0.5f), 0f, 0f)
    } }
)
