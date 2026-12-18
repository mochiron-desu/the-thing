package com.thething.app.ui

import androidx.compose.ui.graphics.Color

data class CharacterPalette(
    val id: String,
    val label: String,
    val body: Color,
    val shade: Color,
    val highlight: Color,
    val outline: Color,
    val eye: Color,
    val blush: Color,
    val accent: Color,
)

object PixelPalettes {
    val all = listOf(
        CharacterPalette(
            id = "cyber_mint",
            label = "Cyber Mint",
            body = Color(0xFF4BE8B0),
            shade = Color(0xFF229472),
            highlight = Color(0xFFA6FFE0),
            outline = Color(0xFF0C221E),
            eye = Color(0xFF0A1418),
            blush = Color(0xFFFF7AA2),
            accent = Color(0xFF38BDF8),
        ),
        CharacterPalette(
            id = "mochi_cream",
            label = "Mochi Cream",
            body = Color(0xFFFFF3E0),
            shade = Color(0xFFD8B899),
            highlight = Color(0xFFFFFFFF),
            outline = Color(0xFF3A221D),
            eye = Color(0xFF1E1410),
            blush = Color(0xFFFF8A80),
            accent = Color(0xFFFFAB40),
        ),
        CharacterPalette(
            id = "retro_amber",
            label = "Retro Amber",
            body = Color(0xFFFFB74D),
            shade = Color(0xFFD36B15),
            highlight = Color(0xFFFFE082),
            outline = Color(0xFF2A1506),
            eye = Color(0xFF1A0F05),
            blush = Color(0xFFFF5252),
            accent = Color(0xFF80CBC4),
        ),
        CharacterPalette(
            id = "lavender",
            label = "Lavender Ghost",
            body = Color(0xFFC5A3FF),
            shade = Color(0xFF7D52C7),
            highlight = Color(0xFFE9DBFF),
            outline = Color(0xFF1B0F2E),
            eye = Color(0xFF130B24),
            blush = Color(0xFFFF80AB),
            accent = Color(0xFF64FFDA),
        ),
        CharacterPalette(
            id = "midnight",
            label = "Midnight Cat",
            body = Color(0xFF4A5568),
            shade = Color(0xFF283142),
            highlight = Color(0xFF718096),
            outline = Color(0xFF080B12),
            eye = Color(0xFFF6E05E),
            blush = Color(0xFFF687B3),
            accent = Color(0xFF63B3ED),
        ),
    )

    fun byId(id: String): CharacterPalette =
        all.firstOrNull { it.id == id } ?: all.first()
}

/**
 * 24x24 detailed chibi pixel-art sprite matrices.
 * Legend:
 * . = transparent
 * O = outline
 * B = body
 * S = shade (hue-shifted darker)
 * H = highlight
 * E = eye
 * W = white / eye shine / mug
 * P = blush
 * A = accent (headphones, headset, notes, etc.)
 * R = alert red
 * Y = warning yellow
 * G = screen / sprout green
 */
object PixelSprites {
    // --- IDLE: Breathing & Blinking (Calm) ---
    private val idleBase = listOf(
        "........................",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
    )

    private val idleSquish = listOf(
        "........................",
        "........................",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        "....OOBBBBBBBBBBBBOO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        "......OBBO....OBBO......",
        "......OSSO....OSSO......",
        "......OOO......OOO......",
        "........................",
        "........................",
        "........................",
    )

    private val idleBlink = listOf(
        "........................",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBOOOOBBBBOOOOBBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
    )

    // --- 6-FRAME WALK CYCLE (Side/3-quarter view, faces right by default) ---
    // Contact 1 (Low, front leg forward, back leg back)
    private val walk0 = listOf(
        "........................",
        ".......OO......OO.......",
        "......OBBO....OBBO......",
        "......OBHBO..OBHBO......",
        ".....OBBBBOOOOBBBBO.....",
        ".....OBBHHHHHHHBBBO.....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBPPEBBBPPEO....",
        ".....OBBBBBBBBBBBBO.....",
        "......OBBSSSSSSSBO......",
        ".....OBBBBBBBBBBBBO.....",
        "....OBBOBBBBBBBBOBBO....",
        "....OBO.OBBSSBBO.OBO....",
        "....OO..OBBBBBBO..OO....",
        ".......OBBO..OBBO.......",
        "......OBBO....OBBO......",
        "......OSSO....OSSO......",
        "......OOO......OOO......",
        "........................",
        "........................",
        "........................",
    )

    // Passing 1 (High, torso up 1px, legs passing)
    private val walk1 = listOf(
        ".......OO......OO.......",
        "......OBBO....OBBO......",
        "......OBHBO..OBHBO......",
        ".....OBBBBOOOOBBBBO.....",
        ".....OBBHHHHHHHBBBO.....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBPPEBBBPPEO....",
        ".....OBBBBBBBBBBBBO.....",
        "......OBBSSSSSSSBO......",
        ".....OBBBBBBBBBBBBO.....",
        ".....OBBOBBBBBBOBBO.....",
        ".....OBO.OBSSBBOOBO.....",
        ".....OO..OBBBBBO.OO.....",
        "........OBBOOBBO........",
        "........OSSO.OSSO.......",
        "........OOO...OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // Contact 2 (Low, opposite stride)
    private val walk2 = listOf(
        "........................",
        ".......OO......OO.......",
        "......OBBO....OBBO......",
        "......OBHBO..OBHBO......",
        ".....OBBBBOOOOBBBBO.....",
        ".....OBBHHHHHHHBBBO.....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBBEWOBBEWBO....",
        "....OBBBBBPPEBBBPPEO....",
        ".....OBBBBBBBBBBBBO.....",
        "......OBBSSSSSSSBO......",
        ".....OBBBBBBBBBBBBO.....",
        ".....OBOBBBBBBBOBO......",
        "......O.OBBSSBB.O.......",
        "........OBBBBBBO........",
        ".......OBBO..OBBO.......",
        "........OBBOOBBO........",
        "........OSSOOSSO........",
        "........OOO..OOO........",
        "........................",
        "........................",
        "........................",
    )

    // --- IDLE COFFEE / CHAI ---
    private val coffee0 = listOf(
        "..................W.....",
        "......OO........OO.W....",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBWWW...",
        "...OBBOBBBBBBBBBBOWYW...",
        "...OBO.OBBBSSBBBO.WWW...",
        "...OO..OBBBBBBBBO.......",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    private val coffee1 = listOf(
        "...................W....",
        "......OO........OOW.....",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBOOOOBBBBOOOOBBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBWWW...",
        "...OBBOBBBBBBBBBBOWYW...",
        "...OBO.OBBBSSBBBO.WWW...",
        "...OO..OBBBBBBBBO.......",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- IDLE STRETCH ---
    private val stretch0 = listOf(
        "...OO..............OO...",
        "...OBO....OO..OO..OBO...",
        "...OBBO..OBBOOBBOOBBO...",
        "....OBBOOBBHHHHHHBBO....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBEWOBBBOBBEWBO....",
        "....OBPEBBBBBBBBPEBO....",
        ".....OBBBSSSSSSSSBO.....",
        ".....OBBBBBBBBBBBBO.....",
        "......OBBBSSSSBBBO......",
        "......OBBBBBBBBBBO......",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- WORKING (Typing fast!) ---
    private val working0 = listOf(
        "........................",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBO..OOOOOO..OBBO...",
        "...OOO..OAGGGGOO..OOO...",
        "........OAGGGGOO........",
        "........OOOOOOOO........",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    private val working1 = listOf(
        "...........G........G...",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "....OBBO.OOOOOO.OBBO....",
        "....OOO.OAGGGGOO.OOO....",
        "........OAGGGGOO........",
        "........OOOOOOOO........",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- APPROVAL NEEDED (Alert !) ---
    private val approval0 = listOf(
        "...................YYY..",
        "......OO........OO.YYY..",
        ".....OBBO......OBBOYYY..",
        ".....OBHBO....OBHBO.O...",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    private val approval1 = listOf(
        "...................RRR..",
        "...................RRR..",
        "......OO........OO.RRR..",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.RR..",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- MEDIA (Headphones + Vibing) ---
    private val media0 = listOf(
        ".......AAAAAAAAA........",
        ".....AAOO.....OOAA......",
        "....AAOBO.....OBOAA.....",
        "....AAOBBOOOOOBBOAA.....",
        "....AAOBHHHHHHHBOAA.....",
        "...AAOBBBBBBBBBBBOAA....",
        "...AAOBBEWOBBEWOBOAA....",
        "....AOBPEBBBBBBPEBOA....",
        "....AOBBBBBBBBBBBOAA....",
        ".....OOBBSSSSSSBOO......",
        "......OBBBBBBBBBO.......",
        ".....OBBOBBBBOBBBO......",
        ".....OBO.OBSSBOOBO......",
        ".....OO..OBBBBO.OO......",
        "........OBBOOBBO........",
        "........OSSO.OSSO.......",
        "........OOO...OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    private val media1 = listOf(
        ".....................A..",
        ".......AAAAAAAAA....AA..",
        ".....AAOO.....OOAA..A...",
        "....AAOBO.....OBOAA.....",
        "....AAOBBOOOOOBBOAA.....",
        "....AAOBHHHHHHHBOAA.....",
        "...AAOBBBBBBBBBBBOAA....",
        "...AAOBBOOBBBOOBBOAA....",
        "....AOBPEBBBBBBPEBOA....",
        "....AOBBBBBBBBBBBOAA....",
        ".....OOBBSSSSSSBOO......",
        "......OBBBBBBBBBO.......",
        ".....OBBOBBBBOBBBO......",
        ".....OBO.OBSSBOOBO......",
        ".....OO..OBBBBO.OO......",
        "........OBBOOBBO........",
        "........OSSO.OSSO.......",
        "........OOO...OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- ON CALL (Headset + Red ON AIR) ---
    private val call0 = listOf(
        ".RR.....................",
        ".RR....AAAAAAAAA........",
        ".....AAOO.....OOAA......",
        "....AAOBO.....OBOAA.....",
        "....AAOBBOOOOOBBOAA.....",
        "....AAOBHHHHHHHBOAA.....",
        "...AAOBBBBBBBBBBBOAA....",
        "...AAOBBEWOBBEWOBOAA....",
        "....AOBPEBBBBBBPEBOA....",
        "....AOBBBAAAAAABBOAA....",
        ".....OOBBSSSSSSBOO......",
        "......OBBBBBBBBBO.......",
        ".....OBBOBBBBOBBBO......",
        ".....OBO.OBSSBOOBO......",
        ".....OO..OBBBBO.OO......",
        "........OBBOOBBO........",
        "........OSSO.OSSO.......",
        "........OOO...OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- TEAMS NOTIF ---
    private val notif0 = listOf(
        ".................AAAAAA.",
        "......OO........OAAWWAAO",
        ".....OBBO......OOAAAAAAO",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBEWOBBBOBBEWOBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- SLEEPING (Curled up on cushion) ---
    private val sleep0 = listOf(
        "........................",
        "........................",
        "..................AA....",
        "...................A....",
        "..................AA....",
        "........................",
        "......OO......OO........",
        ".....OBBO....OBBO.......",
        "....OBBBBOOOOBBBBO......",
        "....OBBHHHHHHHBBBO......",
        "...OBBBBBBBBBBBBBBO.....",
        "...OBBOOOOBBBOOOOBO.....",
        "...OBPPEBBBBBBPPEBO.....",
        "....OBBBSSSSSSSBBBO.....",
        "....OOOOOOOOOOOOOOO.....",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    private val sleep1 = listOf(
        "...................AA...",
        "....................A...",
        "...................AA...",
        "........................",
        "........................",
        "......OO......OO........",
        ".....OBBO....OBBO.......",
        "....OBBBBOOOOBBBBO......",
        "....OBBHHHHHHHBBBO......",
        "...OBBBBBBBBBBBBBBO.....",
        "...OBBOOOOBBBOOOOBO.....",
        "...OBPPEBBBBBBPPEBO.....",
        "....OBBBSSSSSSSBBBO.....",
        "....OOOOOOOOOOOOOOO.....",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- OVERHEATED ---
    private val hot0 = listOf(
        "........................",
        "......OO........OO...A..",
        ".....OBBO......OBBO..A..",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBRROBBBOBBRROBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- TAP REACTION ---
    val tapHappy = listOf(
        "...R................R...",
        "..RRR..............RRR..",
        "......OO........OO......",
        ".....OBBO......OBBO.....",
        ".....OBHBO....OBHBO.....",
        "....OBBBBOOOOOOBBBBO....",
        "....OBBHHHHHHHHBBBBO....",
        "...OBBBBBBBBBBBBBBBBO...",
        "...OBBBRROBBBOBBRROBO...",
        "...OBPPEBBBBBBBBPPEBO...",
        "...OBBBBBBBBBBBBBBBBO...",
        "....OBBBSSSSSSSSBBBO....",
        ".....OOBBBBBBBBBBOO.....",
        "....OBBBBBBBBBBBBBBO....",
        "...OBBOBBBBBBBBBBOBBO...",
        "...OBO.OBBBSSBBBO.OBO...",
        "...OO..OBBBBBBBBO..OO...",
        ".......OBBO..OBBO.......",
        ".......OSSO..OSSO.......",
        ".......OOO....OOO.......",
        "........................",
        "........................",
        "........................",
        "........................",
    )

    // --- 24x24 ACCESSORIES ---
    val accessories: Map<String, List<String>> = mapOf(
        "none" to emptyList(),
        "beanie" to listOf(
            "..........AAAA..........",
            ".........AAAAAA.........",
            ".......RRRRRRRRRR.......",
            "......RRRRRRRRRRRR......",
            "......SSSSSSSSSSSS......",
        ),
        "glasses" to listOf(
            "........................",
            "........................",
            "........................",
            "........................",
            "........................",
            "........................",
            "........................",
            "...OOOOOO......OOOOOO...",
            "...OAAAAO..OO..OAAAAO...",
            "...OOOOOO......OOOOOO...",
        ),
        "sprout" to listOf(
            ".........GG..GG.........",
            "..........GGGG..........",
            "...........GG...........",
            "...........GG...........",
        ),
        "crown" to listOf(
            "......Y...YY...Y........",
            "......YYYYYYYYYY........",
            "......YRYRYYRYRY........",
            "......YYYYYYYYYY........",
        ),
    )

    val walkFrames = listOf(walk0, walk1, walk2, walk1)

    fun framesFor(state: String, idleVariant: Int = 0): List<List<String>> = when (state) {
        "working" -> listOf(working0, working1)
        "approval_needed" -> listOf(approval0, approval1)
        "media" -> listOf(media0, media1)
        "on_call" -> listOf(call0, media0)
        "teams_notif" -> listOf(notif0, idleBase)
        "sleeping" -> listOf(sleep0, sleep1)
        "overheated" -> listOf(hot0, idleBlink)
        else -> when (idleVariant % 5) {
            1 -> listOf(coffee0, coffee1)          // Chai at desk
            2 -> listOf(stretch0, idleBase)        // Big stretch
            3 -> listOf(idleBase, idleBlink, idleSquish) // Watching fairy lights by window
            4 -> listOf(media0, media1)            // Jamming under guitar
            else -> listOf(idleBase, idleBase, idleSquish, idleBlink) // Calm breathing
        }
    }

    fun idleMoodText(idleVariant: Int): String = when (idleVariant % 5) {
        1 -> "Sipping warm chai at the desk..."
        2 -> "*big stretch*"
        3 -> "Watching the balcony lights..."
        4 -> "Jamming under the guitar"
        else -> "Chilling in your room"
    }

    fun frameIntervalMs(state: String, isWalking: Boolean = false): Long = when {
        isWalking -> 140L
        state == "working" -> 260L
        state == "approval_needed" -> 320L
        state == "media" -> 420L
        state == "on_call" -> 520L
        state == "teams_notif" -> 350L
        state == "sleeping" -> 950L
        state == "overheated" -> 280L
        else -> 620L
    }
}
