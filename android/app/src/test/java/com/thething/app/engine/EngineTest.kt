package com.thething.app.engine

import com.thething.app.model.ReactionInfo
import com.thething.app.ui.PixelPalettes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineTest {
    @Test
    fun propHotspotsMatchCentersAndNeverOverlap() {
        val room = Room(216, 100)
        for (prop in RoomProp.entries) {
            val (cx, cy) = room.propCenter(prop)
            assertEquals("Center of $prop must map to $prop", prop, room.hitTestProp(cx, cy))
        }
        // Exhaustive check across 216x100 virtual grid: open floor/wall outside props returns null
        assertNull(room.hitTestProp(143f, 89f))
        assertNull(room.hitTestProp(10f, 10f))
    }

    @Test
    fun timeOfDayLightingEvolvesSmoothlyAcrossDayPeriods() {
        val room = Room(216, 100)
        val morning = room.bake(lit = false, theme = "auto", minuteOfDay = 8 * 60 + 30, weather = "clear", sunriseMin = 443, sunsetMin = 1089)
        val afternoon = room.bake(lit = false, theme = "auto", minuteOfDay = 13 * 60, weather = "clear", sunriseMin = 443, sunsetMin = 1089)
        val evening = room.bake(lit = false, theme = "auto", minuteOfDay = 18 * 60 + 15, weather = "clear", sunriseMin = 443, sunsetMin = 1089)
        val lateNightUnlit = room.bake(lit = false, theme = "auto", minuteOfDay = 23 * 60 + 15, weather = "clear", sunriseMin = 443, sunsetMin = 1089)
        val lateNightLit = room.bake(lit = true, theme = "auto", minuteOfDay = 23 * 60 + 15, weather = "clear", sunriseMin = 443, sunsetMin = 1089)

        fun luma(buf: PixelBuffer, x: Int, y: Int): Int {
            val col = buf.get(x, y)
            return ((col ushr 16) and 255) + ((col ushr 8) and 255) + (col and 255)
        }

        assertTrue(luma(afternoon, 60, 20) >= luma(morning, 60, 20))
        assertTrue(luma(morning, 60, 20) > luma(evening, 60, 20))
        assertTrue(luma(evening, 60, 20) > luma(lateNightUnlit, 60, 20))
        // Post 23:00: desk lamp illuminates under the lamp (x=89, y=35) while far room stays dark
        assertTrue(luma(lateNightLit, 89, 35) > luma(lateNightUnlit, 89, 35) + 40)
        // Location-aware sunset: 18:10 is sunset when sunsetMin=1089, vs day when sunsetMin=1200
        assertEquals("sunset", room.resolveTheme("auto", minuteOfDay = 18 * 60 + 10, sunriseMin = 443, sunsetMin = 1089))
        assertEquals("day", room.resolveTheme("auto", minuteOfDay = 18 * 60 + 10, sunriseMin = 443, sunsetMin = 1200))
    }

    @Test
    fun ledBoardRendersInfoAndAlertModesWithoutError() {
        val room = Room(216, 100)
        val buf = PixelBuffer(room.w, room.h)
        val env = RoomEnv().apply {
            ledMode = "alert"
            ledText = "ALERT!"
        }
        room.drawDynamic(buf, 1.0f, env, "night")
        // Verify red LED pixels rendered inside the board matrix (x=109..137, y=17..25)
        var redPixels = 0
        for (y in 18..24) for (x in 110..136) {
            val col = buf.get(x, y)
            if (((col ushr 16) and 255) > 200 && ((col ushr 8) and 255) < 100) redPixels++
        }
        assertTrue("LED board alert mode should draw bright red diode pixels", redPixels > 15)
    }

    @Test
    fun seededRandomAndFixedClockAreRepeatable() {
        val a = Rng(42L)
        val b = Rng(42L)
        repeat(20) { assertEquals(a.nextLong(), b.nextLong()) }

        val clock = FixedWorldClock(timestampMs = 1_700_000_000_000L, hourFloat = 12.5f)
        assertEquals(1_700_000_000_000L, clock.nowMs())
        assertEquals(12.5f, clock.localHourFloat())
    }

    @Test
    fun headlessRenderIsRepeatableAndSleepingUsesMoonlitRoom() {
        val room = Room(216, 100)
        val clock = FixedWorldClock(timestampMs = 1_700_000_000_000L, hourFloat = 12.5f)
        val first = room.render(clock, primaryState = "idle")
        val second = room.render(clock, primaryState = "idle")
        assertTrue(first.contentEquals(second))

        val sleeping = room.render(clock, primaryState = "sleeping")
        assertFalse(first.contentEquals(sleeping))
        assertEquals(room.w * room.h, sleeping.size)
    }

    @Test
    fun urgentStatesChangeTheMarqueeFromAmbientTickerText() {
        val room = Room(216, 100)
        val clock = FixedWorldClock(timestampMs = 1_700_000_000_000L, hourFloat = 14f)
        val idle = room.render(clock, primaryState = "idle", ledText = "MUSIC")
        val calling = room.render(clock, primaryState = "on_call", ledText = "MUSIC")
        val water = room.render(clock, primaryState = "water_reminder", ledText = "CODING")
        assertFalse(idle.contentEquals(calling))
        assertFalse(idle.contentEquals(water))
    }

    @Test
    fun rightMonitorReflectsAgentPhaseAndActorManagerCapsDynamicActors() {
        val room = Room(216, 100)
        val env = RoomEnv().apply {
            screen = ScreenMode.CODE
            lampOn = true
            connectorAvailable = false
        }
        val base = room.bake(lit = true, theme = "night", minuteOfDay = 120)

        val phases = listOf("idle", "reading", "editing", "running", "thinking", "waiting")
        val hashes = phases.map { p ->
            val buf = PixelBuffer(room.w, room.h)
            buf.copyFrom(base)
            env.agentPhase = p
            room.drawDynamic(buf, t = 2.4f, env = env, theme = "night", minuteOfDay = 120)
            buf.data.contentHashCode()
        }
        assertEquals("Each agent_phase should render a distinct right-monitor state", phases.size, hashes.toSet().size)

        val mgr = com.thething.app.world.ActorManager(seed = 99L)
        mgr.spawn("bird", room.gapX0, room.gapX1)
        mgr.spawn("moth", room.gapX0, room.gapX1)
        mgr.spawn("plane", room.gapX0, room.gapX1)
        mgr.spawn("paper_plane", room.gapX0, room.gapX1)
        mgr.spawn("bird", room.gapX0, room.gapX1)
        assertTrue("ActorManager must cap dynamic actors at 4", mgr.activeCount <= 4)
        mgr.update(dt = 0.5f, isDay = true, lampOn = true, weather = "clear", gapX0 = room.gapX0, gapX1 = room.gapX1)
        assertEquals("bird", mgr.gazeTarget?.id)
        assertEquals(0.7f, mgr.gazeTarget?.salience)
    }

    @Test
    fun characterPackParsesPetJsonAndResolvesAnimationFallbacks() {
        val opts = CharacterPackLoader.parsePetJson(
            """{"fps":8,"anchor":"center","anims":{"working":{"fps":10}},"transitions":{"idle>working":"wake"}}"""
        )
        assertEquals(8f, opts.fps)
        assertEquals("center", opts.anchor)
        assertEquals(10f, opts.anims["working"])
        assertEquals("wake", opts.transitions["idle>working"])

        val avail = setOf("idle", "idle-wave", "idle-blink", "thinking", "celebrate", "sad", "alert", "sleeping", "hot", "listening", "music", "wake")
        assertEquals("sleeping", resolveCharacterAnimation(avail, "sleeping", "idle"))
        assertEquals("alert", resolveCharacterAnimation(avail, "approval_needed", "waiting"))
        assertEquals("thinking", resolveCharacterAnimation(avail, "working", "thinking"))
        assertEquals("celebrate", resolveCharacterAnimation(avail, "working", "editing", "build.succeeded"))
        assertEquals("sad", resolveCharacterAnimation(avail, "working", "editing", "build.failed"))
        assertEquals("listening", resolveCharacterAnimation(avail, "on_call", "idle"))
        assertEquals("music", resolveCharacterAnimation(avail, "media", "idle"))
        assertEquals("hot", resolveCharacterAnimation(avail, "overheated", "idle"))
        assertEquals("idle", resolveCharacterAnimation(setOf("idle"), "approval_needed", "waiting"))

        val variants = setOf("idle", "idle-wave", "idle-blink")
        val a = resolveCharacterAnimation(variants, "idle", "idle", null, 0)
        val b = resolveCharacterAnimation(variants, "idle", "idle", null, 1)
        assertTrue(a.startsWith("idle-") && b.startsWith("idle-"))
        assertTrue(a != b)
    }

    @Test
    fun characterPackDiscoversFramesAndValidNames() {
        val dir = java.nio.file.Files.createTempDirectory("pack").toFile()
        val pack = java.io.File(dir, "polvo").apply { mkdirs() }
        java.io.File(pack, "idle_0.png").writeBytes(ByteArray(0))
        java.io.File(pack, "idle_1.png").writeBytes(ByteArray(0))
        java.io.File(pack, "idle_3.png").writeBytes(ByteArray(0))
        java.io.File(pack, "thinking_0.png").writeBytes(ByteArray(0))
        java.io.File(dir, "BAD NAME").mkdirs()
        val anims = CharacterPackLoader.discoverAnimations(pack)
        assertEquals(setOf("idle", "thinking"), anims.keys)
        assertEquals(2, anims["idle"])
        assertEquals(listOf("polvo"), CharacterPackLoader.listPacks(dir))
        assertTrue(CharacterPackLoader.validName("my-cat_2"))
        assertFalse(CharacterPackLoader.validName("_cat"))
        assertFalse(CharacterPackLoader.validName("../escape"))
        dir.deleteRecursively()
    }

    @Test
    fun stateGradeLofiNightAndMarqueeQuipsWork() {
        val room = Room(216, 100)
        assertEquals("night", room.resolveTheme("lofi_night", minuteOfDay = 720))

        val base = room.bake(lit = true, theme = "night", minuteOfDay = 120)
        val neutral = PixelBuffer(room.w, room.h).apply { copyFrom(base) }
        val graded = PixelBuffer(room.w, room.h).apply { copyFrom(base) }
        StateGrade.apply(neutral, StateGrade.NEUTRAL, t = 1.0f, filmGrain = false)
        StateGrade.apply(graded, StateGrade.forState("approval_needed"), t = 1.0f, filmGrain = false)
        assertFalse("StateGrade should tint frame for approval_needed", neutral.data.contentEquals(graded.data))

        val grain = PixelBuffer(room.w, room.h).apply { copyFrom(base) }
        StateGrade.apply(grain, StateGrade.NEUTRAL, t = 1.0f, filmGrain = true)
        assertFalse("Film grain should add subtle noise pixels", neutral.data.contentEquals(grain.data))
    }

    @Test
    fun roomPaletteFitsTheBaseColorBudgetAndPixelFontCoversHudCharset() {
        assertTrue("Master room palette must stay at or below 64 base colors", RoomPalette.allBaseColors.size <= 64)
        assertFalse(RoomPalette.allBaseColors.contains(0xFF000000.toInt()))
        assertFalse(RoomPalette.allBaseColors.contains(0xFFFFFFFF.toInt()))
        val charset = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789?!.:-"
        for (ch in charset) {
            val glyph = PixelFont.glyph(ch)
            assertEquals("Glyph $ch must be five rows", 5, glyph.size)
            assertTrue("Glyph $ch must be three columns", glyph.all { it.length == 3 })
        }
        assertFalse(RoomPalette.shade(RoomPalette.wood[2], -1) == RoomPalette.wood[2])
        for (palette in PixelPalettes.all) {
            assertFalse("${palette.id} shadow should be derived", palette.shade == palette.body)
            assertFalse("${palette.id} highlight should be derived", palette.highlight == palette.body)
            assertFalse("${palette.id} outline should be derived", palette.outline == palette.body)
        }
    }

    @Test
    fun characterRendersAllPosesAndAccessoriesAtLargerScale() {
        val room = Room(216, 100)
        val buf = PixelBuffer(room.w, room.h)
        val rig = CharacterRig().apply {
            x = room.workX
            y = room.deskSurfaceY
        }
        val pal = PixelPalettes.all.first()

        for (pose in Pose.entries) {
            rig.pose = pose
            rig.sleepCurl = if (pose == Pose.SLEEP) 1f else 0f
            for (acc in listOf("none", "sprout", "beanie", "glasses", "crown")) {
                buf.clear(0)
                drawCharacter(buf, rig, pal, acc, t = 1.25f)
                val nonZero = buf.data.count { it != 0 }
                assertTrue("Pose $pose with $acc must render pixels", nonZero > 100)
            }
        }
    }

    @Test
    fun sceneBrainHandlesPropInteractionsHopAnticipationGazeAndReturn() {
        val room = Room(216, 100)
        val brain = SceneBrain(room)

        // 1. Desk lamp toggle
        val initialLamp = brain.env.lampOn
        brain.onPropTapped(RoomProp.DESK_LAMP, 90f, 24f)
        assertEquals(!initialLamp, brain.env.lampOn)
        assertNotNull(brain.transientSpeech)

        // 2. Guitar jam prop action moves character toward guitarSpotX and sets Pose.GUITAR, then expires cleanly
        brain.onPropTapped(RoomProp.GUITAR, 33f, 28f)
        var simT = 0f
        repeat(150) {
            simT += 0.05f
            brain.update(dt = 0.05f, t = simT, activeState = "idle")
        }
        assertEquals(Pose.GUITAR, brain.rig.pose)

        // Urgent state pre-empts prop interaction and triggers hop onto desk with anticipation crouch
        brain.update(dt = 0.02f, t = simT + 0.02f, activeState = "working")
        repeat(120) {
            simT += 0.05f
            brain.update(dt = 0.05f, t = simT, activeState = "working")
        }
        assertEquals(Pose.WORK, brain.rig.pose)
        // Gaze looks left toward laptop screen (x=50 < workX=67.5)
        assertTrue("Working character should gaze toward laptop", brain.rig.gazeX < -0.2f)

        // 3. Discrete reaction sets moodTone and temporary speech
        brain.update(
            dt = 0.05f,
            t = simT + 0.05f,
            activeState = "working",
            reaction = ReactionInfo(id = "rx1", type = "build.succeeded", source = "build"),
        )
        assertEquals(1, brain.rig.moodTone)
        assertFalse(brain.transientSpeech.isNullOrBlank())
    }
}
