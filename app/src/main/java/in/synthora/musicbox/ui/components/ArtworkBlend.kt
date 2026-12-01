package `in`.synthora.musicbox.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*

// Used by both the Compose mask and the tablet's single-pass bitmap shader.
internal val artworkFadeStops = listOf(0f to 1f, .64f to 1f, .76f to .65f, .92f to .08f, 1f to 0f)

private val artworkFadeBrush = Brush.verticalGradient(*artworkFadeStops.map { (offset, alpha) ->
    offset to Color.White.copy(alpha = alpha)
}.toTypedArray())

/** Fade to the actual animated parent, avoiding an opaque strip at the artwork edge. */
internal fun Modifier.artworkBottomFade(): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithContent {
    drawContent()
    drawRect(artworkFadeBrush, blendMode = BlendMode.DstIn)
}
