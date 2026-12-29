package com.anchovy.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.anchovy.agent.R

/** The anchovy mark, tinted a single colour. Pass no tint for the full-colour fish. */
@Composable
fun AnchovyFish(
    modifier: Modifier = Modifier,
    tint: Color = Color.Unspecified,
    contentDescription: String? = null,
) {
    val colored = tint == Color.Unspecified
    val painter: Painter = painterResource(if (colored) R.drawable.ic_fish_color else R.drawable.ic_fish)
    Image(
        painter = painter,
        contentDescription = contentDescription,
        modifier = modifier,
        colorFilter = if (colored) null else ColorFilter.tint(tint),
    )
}

/** The anchovy sitting in a circular badge, used for avatars and step markers. */
@Composable
fun AnchovyBadge(
    size: Dp,
    container: Color,
    tint: Color,
    modifier: Modifier = Modifier,
    fishScale: Float = 0.62f,
) {
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) { drawCircle(container) }
        AnchovyFish(Modifier.size(size * fishScale), tint = tint)
    }
}

/**
 * The screen frame every screen shares: a wash of sea colour from the very top of the screen, fading into
 * the sand. The wash sits behind the title bar too, so there is no seam under it.
 */
@Composable
fun SeaScaffold(
    modifier: Modifier = Modifier,
    snackbarHost: @Composable () -> Unit = {},
    topBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val wash = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    Box(
        modifier
            .fillMaxSize()
            .drawWithCache {
                val brush = Brush.verticalGradient(listOf(wash, Color.Transparent), endY = 380.dp.toPx())
                onDrawBehind { drawRect(brush) }
            }
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = snackbarHost,
            topBar = topBar,
            content = content,
        )
    }
}

/** A few bubbles drifting upward, for empty states and status chips. */
@Composable
fun Bubbles(
    progress: Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val bubbles = listOf(
            Triple(0.70f, 0.10f, 0.055f),
            Triple(0.84f, 0.45f, 0.035f),
            Triple(0.62f, 0.75f, 0.045f),
        )
        bubbles.forEach { (x, phase, r) ->
            val t = ((progress + phase) % 1f)
            val y = h * (1f - t)
            val sway = Math.sin((t * Math.PI * 2).toDouble()).toFloat() * w * 0.04f
            drawCircle(
                color = color.copy(alpha = (1f - t) * 0.8f),
                radius = w * r,
                center = Offset(w * x + sway, y),
            )
        }
    }
}
