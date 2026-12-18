package com.thething.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import kotlin.math.floor

@Composable
fun PixelSpriteCanvas(
    frame: List<String>,
    overlay: List<String>,
    palette: CharacterPalette,
    flipHorizontal: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val gridCols = 24
        val gridRows = 24
        val cellSize = floor(minOf(size.width / gridCols, size.height / gridRows)).coerceAtLeast(1f)
        val offsetX = (size.width - cellSize * gridCols) / 2f
        val offsetY = (size.height - cellSize * gridRows) / 2f

        fun colorFor(ch: Char): Color? = when (ch) {
            'O' -> palette.outline
            'B' -> palette.body
            'S' -> palette.shade
            'H' -> palette.highlight
            'E' -> palette.eye
            'W' -> Color.White
            'P' -> palette.blush
            'A' -> palette.accent
            'R' -> Color(0xFFFF4D6D)
            'Y' -> Color(0xFFFFD166)
            'G' -> Color(0xFF4ADE80)
            else -> null
        }

        fun drawLayer(rows: List<String>) {
            rows.forEachIndexed { r, row ->
                if (r >= gridRows) return@forEachIndexed
                row.forEachIndexed { c, ch ->
                    if (c >= gridCols) return@forEachIndexed
                    val color = colorFor(ch) ?: return@forEachIndexed
                    val drawCol = if (flipHorizontal) (gridCols - 1 - c) else c
                    drawRect(
                        color = color,
                        topLeft = Offset(offsetX + drawCol * cellSize, offsetY + r * cellSize),
                        size = Size(cellSize + 0.5f, cellSize + 0.5f),
                    )
                }
            }
        }

        drawLayer(frame)
        if (overlay.isNotEmpty()) {
            drawLayer(overlay)
        }
    }
}
