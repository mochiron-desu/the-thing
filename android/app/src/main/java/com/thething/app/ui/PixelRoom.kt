package com.thething.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import java.util.Calendar
import kotlin.math.floor

@Composable
fun PixelRoomBackdrop(
    roomTheme: String,
    activeState: String,
    idleVariant: Int,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    var animTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(550L)
            animTick = (animTick + 1) % 240
        }
    }

    val resolvedTheme = if (roomTheme == "auto") {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when {
            hour in 6..16 -> "day"
            hour in 17..20 -> "sunset"
            else -> "night"
        }
    } else {
        roomTheme
    }

    // Hue-shifted wall & floor palettes
    val wallColor = when (resolvedTheme) {
        "day" -> Color(0xFF1F1D18)
        "sunset" -> Color(0xFF21181F)
        "cyber" -> Color(0xFF0E1322)
        else -> Color(0xFF141316)
    }
    val leftWallColor = when (resolvedTheme) {
        "day" -> Color(0xFF171512)
        "sunset" -> Color(0xFF181117)
        "cyber" -> Color(0xFF090D18)
        else -> Color(0xFF0E0D10)
    }
    val floorColor = when (resolvedTheme) {
        "day" -> Color(0xFF161518)
        "sunset" -> Color(0xFF16121A)
        "cyber" -> Color(0xFF090C15)
        else -> Color(0xFF0C0C10)
    }

    Canvas(modifier = modifier) {
        val cols = if (size.width > size.height) 112f else 64f
        val px = floor(size.width / cols).coerceAtLeast(2f)
        val rows = floor(size.height / px)

        fun pRect(gx: Float, gy: Float, gw: Float, gh: Float, color: Color) {
            drawRect(
                color = color,
                topLeft = Offset(gx * px, gy * px),
                size = Size(gw * px + 0.5f, gh * px + 0.5f),
            )
        }

        val floorY = floor(rows * 0.78f)
        val deskY = floor(rows * 0.56f)
        val cornerX = floor(cols * 0.08f)

        // 1. Back & Left Walls + Baseboard
        pRect(0f, 0f, cornerX, floorY, leftWallColor)
        pRect(cornerX, 0f, cols - cornerX, floorY, wallColor)
        pRect(cornerX, 0f, 0.6f, floorY, Color(0xFF070609))
        // Baseboard along wall/floor seam
        pRect(0f, floorY - 1.5f, cols, 1.5f, Color(0xFF27242E))

        // 2. Proper Room Floor + Subtle Tile Grid + Dithered Cozy Rug
        pRect(0f, floorY, cols, rows - floorY, floorColor)
        var tx = 0f
        while (tx < cols) {
            pRect(tx, floorY, 0.5f, rows - floorY, Color(0xFF15151C))
            tx += 12f
        }
        pRect(0f, floorY + 5f, cols, 0.5f, Color(0xFF15151C))

        // Soft cozy rug on the floor in front of desk & cushion
        val rugX = floor(cols * 0.14f)
        val rugW = floor(cols * 0.54f)
        val rugY = floorY + 2f
        val rugH = (rows - floorY - 3f).coerceAtLeast(4f)
        pRect(rugX, rugY, rugW, rugH, Color(0xFF1D2233))
        pRect(rugX + 1f, rugY + 1f, rugW - 2f, rugH - 2f, Color(0xFF252B40))
        // Subtle dithered rug texture
        var rx = rugX + 2f
        while (rx < rugX + rugW - 2f) {
            if (rx.toInt() % 3 == 0) {
                pRect(rx, rugY + 2f, 1f, 1f, Color(0xFF313954))
            }
            rx += 2f
        }

        // 3. Full-Length Deep Navy Curtains & Balcony Door (Right Side, hanging to floorY!)
        val curtainStartX = floor(cols * 0.64f)
        val curtainW = cols - curtainStartX
        val rodY = 4f
        pRect(curtainStartX - 2f, rodY, curtainW + 2f, 1f, Color(0xFFD6CFC2))

        val gapX = floor(cols * 0.80f)
        val gapW = 10f
        // Balcony glass behind curtains
        pRect(gapX, rodY + 1f, gapW, floorY - rodY - 1f, Color(0xFF050812))

        // Twinkling warm fairy lights outside
        val lights = listOf(
            gapX + 2f to rodY + 5f,
            gapX + 7f to rodY + 9f,
            gapX + 3f to rodY + 14f,
            gapX + 8f to rodY + 19f,
            gapX + 4f to rodY + 24f,
            gapX + 6f to rodY + 29f,
        )
        lights.forEachIndexed { idx, (lx, ly) ->
            if (ly < floorY - 4f) {
                val bright = (animTick + idx * 3) % 7 < 5
                pRect(lx, ly, 1f, 1f, if (bright) Color(0xFFFFD166) else Color(0xFF6B4F22))
                if (bright) {
                    pRect(lx - 0.5f, ly - 0.5f, 2f, 2f, Color(0xFFFFD166).copy(alpha = 0.2f))
                }
            }
        }
        // Potted balcony plant outside
        pRect(gapX + 2f, floorY - 5f, 5f, 4f, Color(0xFF5C3A21))
        pRect(gapX + 1.5f, floorY - 9f, 6f, 4f, Color(0xFF1F4D32))
        pRect(gapX + 3f, floorY - 11f, 3f, 2f, Color(0xFF2D6A4F))

        val sway = if (animTick % 18 == 0) 0.4f else 0f
        fun drawCurtainPanel(x: Float, w: Float) {
            var cx = x
            var fold = 0
            while (cx < x + w) {
                val c = when (fold % 3) {
                    0 -> Color(0xFF0B1C42)
                    1 -> Color(0xFF14316E)
                    else -> Color(0xFF071129)
                }
                pRect(cx + sway * (fold % 2), rodY + 1f, 2f, floorY - rodY - 1f, c)
                if (fold % 2 == 0) {
                    pRect(cx, rodY - 0.5f, 1f, 1.5f, Color(0xFF1E293B))
                }
                cx += 2f
                fold++
            }
        }
        drawCurtainPanel(curtainStartX, gapX - curtainStartX)
        drawCurtainPanel(gapX + gapW, cols - (gapX + gapW))
        // Curtain floor occlusion shadow
        pRect(curtainStartX, floorY, curtainW, 1f, Color(0xFF04050A))

        // 4. Mounted Red Acoustic Guitar (Left Wall above Desk)
        val gx = floor(cols * 0.14f)
        val gy = floor(deskY * 0.10f)
        pRect(gx + 3f, gy, 2f, 2f, Color(0xFF2D1810))
        pRect(gx + 2.3f, gy + 0.5f, 0.7f, 0.7f, Color(0xFFCBD5E1))
        pRect(gx + 5f, gy + 0.5f, 0.7f, 0.7f, Color(0xFFCBD5E1))
        pRect(gx + 3.5f, gy + 2f, 1f, 7f, Color(0xFF6E472B))
        pRect(gx + 1.5f, gy + 9f, 5f, 3f, Color(0xFF991B1B))
        pRect(gx + 2f, gy + 12f, 4f, 1.5f, Color(0xFF7F1D1D))
        pRect(gx + 1f, gy + 13.5f, 6f, 4f, Color(0xFFB91C1C))
        pRect(gx + 1.5f, gy + 17.5f, 5f, 1f, Color(0xFF7F1D1D))
        pRect(gx + 3f, gy + 11f, 2f, 2f, Color(0xFF1C0F0A))
        pRect(gx + 2.5f, gy + 15.5f, 3f, 1f, Color(0xFFD6CFC2))

        // 5. Wooden Desk (Left-Center, with proper legs touching floorY!)
        val deskX = floor(cols * 0.08f)
        val deskW = floor(cols * 0.48f)
        // Desk occlusion shadow on floor
        pRect(deskX + 1f, floorY - 0.5f, deskW - 2f, 1.5f, Color(0xFF050508))
        // Left leg & Right drawer cabinet
        pRect(deskX + 1f, deskY + 2f, 2.5f, floorY - deskY - 2f, Color(0xFF321E11))
        val cabX = deskX + deskW * 0.62f
        val cabW = deskW * 0.36f
        pRect(cabX, deskY + 2f, cabW, floorY - deskY - 2f, Color(0xFF4A2E1B))
        pRect(cabX + 1f, deskY + 3.5f, cabW - 2f, 4f, Color(0xFF3A2314))
        pRect(cabX + cabW / 2f - 1.5f, deskY + 5f, 3f, 0.8f, Color(0xFF94A3B8)) // drawer handle
        // Desk top surface with wood grain highlight
        pRect(deskX, deskY, deskW, 2.2f, Color(0xFF9C6B3E))
        pRect(deskX, deskY, deskW, 0.7f, Color(0xFFB88350))
        pRect(deskX + 4f, deskY + 1.1f, 10f, 0.5f, Color(0xFF7D532D))

        // Desk Lamp + Dithered Warm Light Cone
        val lampBaseX = deskX + deskW * 0.70f
        val lampTopY = deskY - 14f
        if (activeState != "sleeping") {
            val glowAlpha = if (animTick % 24 == 0) 0.08f else 0.11f
            pRect(lampBaseX - 12f, lampTopY + 1f, 15f, deskY - lampTopY - 1f, Color(0xFFFFE4A0).copy(alpha = glowAlpha))
        }
        pRect(lampBaseX, lampTopY, 1f, deskY - lampTopY, Color(0xFF1E242E))
        pRect(lampBaseX - 10f, lampTopY, 11f, 1f, Color(0xFF28303D))
        if (activeState != "sleeping") {
            pRect(lampBaseX - 9f, lampTopY + 1f, 8f, 0.7f, Color(0xFFFFF3C4))
        }

        // World-map Desk Mat + Mechanical Keyboard
        pRect(deskX + 5f, deskY - 0.3f, deskW * 0.55f, 1.2f, Color(0xFF181D27))
        val kbX = deskX + 12f
        pRect(kbX, deskY - 1.5f, 11f, 1.4f, Color(0xFFE2E8F0))
        pRect(kbX + 0.6f, deskY - 1.2f, 2f, 0.6f, Color(0xFF6EE7B7))
        pRect(kbX + 3.2f, deskY - 1.2f, 6f, 0.6f, Color(0xFF94A3B8))

        // Pixel 7a Phone Stand on far left of desk (glows on Teams notification!)
        val phoneX = deskX + 2f
        pRect(phoneX, deskY - 3.2f, 3.5f, 2.5f, Color(0xFF0F172A))
        val phoneGlow = if (activeState == "teams_notif") Color(0xFF818CF8) else Color(0xFF1E293B)
        pRect(phoneX + 0.5f, deskY - 2.8f, 2.5f, 1.7f, phoneGlow)

        // Raised Laptop on Stand
        val lapX = deskX + 11.5f
        val lapY = deskY - 11.5f
        pRect(lapX + 3f, deskY - 4f, 6f, 4f, Color(0xFF334155))
        pRect(lapX, lapY, 12f, 8f, Color(0xFF1E293B))
        val screenBg = when (activeState) {
            "sleeping" -> Color(0xFF090D16)
            "approval_needed" -> Color(0xFF451A03)
            "on_call" -> Color(0xFF3B0D12)
            else -> Color(0xFF0B1F3A)
        }
        pRect(lapX + 0.8f, lapY + 0.8f, 10.4f, 6.4f, screenBg)
        if (activeState != "sleeping") {
            val lineColor = when (activeState) {
                "working" -> Color(0xFF4ADE80)
                "approval_needed" -> Color(0xFFFBBF24)
                else -> Color(0xFF60A5FA)
            }
            val scroll = animTick % 3
            pRect(lapX + 1.5f, lapY + 1.5f + scroll * 0.5f, 5f, 0.7f, lineColor)
            pRect(lapX + 1.5f, lapY + 3.0f + scroll * 0.5f, 7f, 0.7f, Color(0xFF93C5FD))
            pRect(lapX + 1.5f, lapY + 4.5f, 4f, 0.7f, lineColor.copy(alpha = 0.7f))
        }
        pRect(lapX - 1f, lapY + 8f, 14f, 1.3f, Color(0xFF475569))

        // Silver Water Bottle + Warm Chai Mug on Desk
        val bottleX = lapX + 14f
        pRect(bottleX, deskY - 7f, 2.4f, 7f, Color(0xFF94A3B8))
        pRect(bottleX + 0.5f, deskY - 8f, 1.4f, 1f, Color(0xFF64748B))
        pRect(bottleX + 0.5f, deskY - 6f, 0.6f, 5f, Color(0xFFE2E8F0))

        // Chai Mug (steams when idleVariant == 1)
        val mugX = bottleX + 3.5f
        pRect(mugX, deskY - 2.2f, 2.2f, 2.2f, Color(0xFFE2E8F0))
        if (activeState == "idle" && idleVariant == 1) {
            val steamShift = (animTick % 2) * 0.6f
            pRect(mugX + 0.6f, deskY - 3.6f - steamShift, 0.6f, 0.8f, Color(0xFFFFFFFF).copy(alpha = 0.6f))
            pRect(mugX + 1.2f, deskY - 4.8f - steamShift, 0.6f, 0.8f, Color(0xFFFFFFFF).copy(alpha = 0.4f))
        }

        // Closed Black Legion Laptop on right side of desk
        val legX = cabX + 1.5f
        pRect(legX, deskY - 1.5f, 11f, 1.5f, Color(0xFF1E222A))
        pRect(legX + 1f, deskY - 1.8f, 9f, 0.4f, Color(0xFF334155))

        // 6. Cozy Floor Cushion / Beanbag (for sleeping!)
        val cushX = floor(cols * 0.59f)
        val cushY = floorY + 1f
        pRect(cushX, cushY, 9f, 3f, Color(0xFF312E81))
        pRect(cushX + 1f, cushY - 0.8f, 7f, 1.5f, Color(0xFF4338CA))

        // 7. Ambient Dust Motes in Lamp Light
        if (activeState != "sleeping") {
            val m1y = lampTopY + 3f + ((animTick % 14) * 0.7f)
            val m2y = lampTopY + 7f + (((animTick + 6) % 12) * 0.6f)
            pRect(lampBaseX - 6f, m1y, 0.7f, 0.7f, Color(0xFFFFF3C4).copy(alpha = 0.55f))
            pRect(lampBaseX - 2f, m2y, 0.7f, 0.7f, accentColor.copy(alpha = 0.45f))
        }
    }
}
