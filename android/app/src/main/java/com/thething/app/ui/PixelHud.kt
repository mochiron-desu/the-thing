package com.thething.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thething.app.engine.PixelFont

@Composable
fun PixelText(text: String, color: Color, modifier: Modifier = Modifier, pixel: Dp = 2.dp) {
    Canvas(modifier = modifier.width(pixel * (text.length * 4).coerceAtLeast(1)).height(pixel * 5)) {
        val unit = pixel.toPx()
        text.forEachIndexed { index, ch ->
            val glyph = PixelFont.glyph(ch)
            for (row in glyph.indices) for (col in 0 until 3) {
                if (glyph[row].getOrNull(col) == '#') {
                    drawRect(
                        color = color,
                        topLeft = Offset(((index * 4 + col) * unit).toInt().toFloat(), (row * unit).toInt().toFloat()),
                        size = Size(unit.toInt().coerceAtLeast(1).toFloat(), unit.toInt().coerceAtLeast(1).toFloat()),
                    )
                }
            }
        }
    }
}

/** Hard-edged 2dp stepped panel, with no Compose clipping or blur. */
@Composable
fun PixelPanel(
    modifier: Modifier = Modifier,
    fill: Color,
    edge: Color,
    pixel: Dp = 2.dp,
    visualHeight: Dp? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier) {
        Canvas(Modifier.matchParentSize()) {
            val u = pixel.toPx().toInt().coerceAtLeast(1).toFloat()
            val panelHeight = visualHeight?.toPx()?.coerceAtMost(size.height) ?: size.height
            val panelTop = (size.height - panelHeight) / 2f
            fun stepped(color: Color, inset: Float) {
                val x = inset; val y = inset
                val width = (size.width - inset * 2).coerceAtLeast(0f)
                val height = (panelHeight - inset * 2).coerceAtLeast(0f)
                if (width <= 0f || height <= 0f) return
                drawRect(color, Offset(x + u, panelTop + y), Size((width - 2 * u).coerceAtLeast(0f), height))
                drawRect(color, Offset(x, panelTop + y + u), Size(width, (height - 2 * u).coerceAtLeast(0f)))
            }
            stepped(edge, 0f)
            stepped(fill, u)
        }
        content()
    }
}
