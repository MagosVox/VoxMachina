/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.random.Random

private fun geometry(w: Float = 1000f, h: Float = 400f, density: Float = 2f) = FilamentGeometry().also { it.layout(w, h, density) }

/**
 * Rite of the Luminous Immersion, G4b (V1, V4, V5, V6, V7, V11) -- the Filament and Cog's pure part, RUN on the JVM: its
 * geometry, the free thread it lends the shared light, the embers its thrower makes, and the structural rules of its
 * source. The bitmaps and the draw calls are `FilamentCogMetalTest`'s (Robolectric); the swap through the real ticker is
 * `LuminousStageLookTest`'s.
 *
 * TA2: the thread runs edge to edge through the cog's bore with the true min and max of every point, the embers fly off
 * the teeth where the cog meets the stage's long axis and live half again as long as the Emblem's, and the shared stack
 * is built once. TA3: L7, L10, L11, V1, V4 to V7. NOT covered: any pixel, the layer order under a real compositor (a
 * device matter).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FilamentCogTest {

    @After
    fun releaseRings() = TrailRingTestSupport.releaseAll()

    private fun String.code() = replace("\r\n", "\n").lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    // ---- geometry ----

    /**
     * TA1 (V6, V4): `layout` reports a change only when the width, the height or the density moves (the stage prerenders
     *   the cog once per size); the cog's unit is the stage's long side (tip 0.49, root 0.86 of it, bore 0.9 of that) for a
     *   landscape and a portrait stage alike; the thread is centred on the axis, the exposure is metered over the WHOLE
     *   stage, and the past recedes up into the bore (x at the middle, 0.29 of the height).
     */
    @Test
    fun theGeometryIsTheStagesOwn_andRelaysOutOnlyOnAChange() {
        val g = FilamentGeometry()
        assertTrue(g.layout(1000f, 400f, 2f))
        assertFalse(g.layout(1000f, 400f, 2f))
        // R44 cure (was: a height change relaid out): the cog's metal depends on the LONG side and the density alone, so a
        // height-only change that leaves the long side as it is reports NO change, though the geometry still follows it.
        assertFalse("a height-only change that keeps the long side is not a change", g.layout(1000f, 401f, 2f))
        assertEquals("the geometry still follows the height", 401f, g.height, 0f)
        assertEquals(1000f, g.long, 0f)
        assertTrue("the long side changing is a change", g.layout(1000f, 1200f, 2f))
        assertTrue("so is the density", g.layout(1000f, 1200f, 3f))
        g.layout(1000f, 400f, 2f)
        assertEquals(1000f, g.long, 0f)
        assertEquals(490f, g.rTip, 1e-3f)
        assertEquals(490f * 0.86f, g.rRoot, 1e-3f)
        assertEquals(490f * 0.86f * 0.9f, g.rBore, 1e-3f)
        assertEquals(500f, g.cx, 0f); assertEquals(200f, g.cy, 0f)
        assertEquals("metered over the whole stage", 400_000f, g.boreArea, 0f)
        assertEquals(500f, g.vanishX, 0f); assertEquals(116f, g.vanishY, 1e-3f)
        for (u in floatArrayOf(0f, 0.3f, 1f)) assertEquals(200f, g.centreY(u), 0f)
        val portrait = geometry(300f, 900f, 1f)
        assertEquals("the long side is the unit on a portrait stage", 900f, portrait.long, 0f)
        assertEquals(441f, portrait.rTip, 1e-3f)
        assertEquals(300f * 900f, portrait.boreArea, 0f)
    }

    /**
     * TA1 (V6): the thread runs EDGE TO EDGE: its first point is past the left edge (-1% of the width) and its last past
     *   the right (101%), evenly, so the stage's own edges crop it; the height of full scale is 0.3 of the stage's height,
     *   reached 7% in from each side and easing (smoothstep) to the axis at the edges, so the thread emerges from the dark:
     *   0 at the ends, 0.5 of the way at 3.5%, full from 7% to 93%.
     */
    @Test
    fun theThreadRunsEdgeToEdgeAndEmergesFromTheAxis() {
        val g = geometry(1000f, 400f)
        assertEquals(-10f, g.x(0f), 1e-3f)
        assertEquals(1010f, g.x(1f), 1e-3f)
        assertTrue(g.x(0f) < 0f && g.x(1f) > g.width)
        assertEquals(500f, g.x(0.5f), 1e-3f)
        val full = 0.3f * 400f
        assertEquals(0f, g.half(0f), 1e-4f)
        assertEquals(0f, g.half(1f), 1e-4f)
        assertEquals(full * 0.5f, g.half(0.035f), 1e-3f)
        assertEquals(full, g.half(0.07f), 1e-3f)
        assertEquals(full, g.half(0.5f), 1e-3f)
        assertEquals(full, g.half(0.93f), 1e-3f)
        assertTrue(g.half(0.02f) < g.half(0.04f))
    }

    // ---- the free thread through the shared light (V6, L10) ----

    private class Bench(val g: FilamentGeometry = geometry()) {
        val history = LuminousPointHistory()
        val light = LuminousLight().also { it.selectVariant(LuminousVariant.FILAMENT_COG) }
        val ring = TrailRingTestSupport.ring()
        fun fill(n: Int, min: Float, max: Float, sideSq: Float = 0f) = repeat(n) { history.append((history.size + 1) * 6L, min, max, sideSq, 6, 0, 0, true) }
        fun update(frames: Int = 1, dt: Float = 1f / 60f) = repeat(frames) {
            light.update(dt, true, true, true, history, history.size, 48_000L, g, g.boreArea, ring)
        }
    }

    /**
     * TA1 (V6, L10): the free thread keeps 168 points of 1/8 ms (21 ms across, linear): a HIGH tone, where each point
     *   holds both a +0.7 and a -0.7, draws a BAND from -0.7 to +0.7 of the full-scale height (at the middle of the
     *   stage: 200 -/+ 0.7 * 120 = 116 and 284) with its centre line at 0 (y = 200), not a flat line at +0.7; where min
     *   equals max (a low tone at 0.5) the band collapses to the line (hi == lo == y == 140); at the ends, where the
     *   height has eased to nothing, both rest on the axis. The points run edge to edge in x, increasing.
     */
    @Test
    fun aHighToneDrawsTheTrueBandAcrossTheFreeThread_andALowToneCollapsesIt() {
        assertEquals(168, LuminousStrands().points)
        assertEquals(0.021f, 168 / LuminousStrands.POINTS_PER_SECOND, 1e-6f)
        val b = Bench()
        b.fill(200, -0.7f, 0.7f)
        b.update()
        val s = b.light.strands
        assertEquals(116f, s.hi[84], 1e-2f)
        assertEquals(284f, s.lo[84], 1e-2f)
        assertEquals(200f, s.y[84], 1e-2f)
        assertEquals(200f, s.hi[0], 1e-3f); assertEquals(200f, s.lo[0], 1e-3f)
        assertEquals(200f, s.hi[167], 1e-3f); assertEquals(200f, s.lo[167], 1e-3f)
        assertTrue(s.bandArea > 1000f)
        assertTrue("edge to edge", s.x[0] < 0f && s.x[167] > b.g.width)
        for (k in 1 until 168) assertTrue("x increases at $k", s.x[k] > s.x[k - 1])

        val line = Bench()
        line.fill(200, 0.5f, 0.5f)
        line.update()
        val l = line.light.strands
        for (k in intArrayOf(40, 84, 130)) {
            assertEquals(140f, l.hi[k], 1e-2f); assertEquals(140f, l.lo[k], 1e-2f); assertEquals(140f, l.y[k], 1e-2f)
        }
        assertEquals(0f, l.bandArea, 1e-3f)

        val uneven = Bench()
        repeat(200) { i -> uneven.history.append((i + 1) * 6L, -0.2f, if (i % 2 == 0) 0.9f else 0.3f, 0f, 6, 0, 0, true) }
        uneven.update()
        assertEquals("the max is the TRUE max of the point: 200 - 0.9 * 120", 92f, uneven.light.strands.hi[84], 1e-2f)
    }

    /**
     * TA1 (V6; R51 re-pin): a wide side deviation (0.5) would draw a ribbon half thickness of 0.5 * 120 * 2.2 + the floor
     *   (0.4 * density) = 132.8 at the middle; since R51 the free ribbon is capped at 0.15 of the stage height (400, so 60),
     *   which is the half-height the Emblem's ribbon is capped at here (60); the Emblem's shape still caps at half; a mono
     *   signal keeps the floor.
     */
    @Test
    fun theFreeRibbonIsCappedAtFifteenPercentOfTheHeight_theEmblemsStillHasItsOwn() {
        val free = geometry(1000f, 400f, 2f)
        assertEquals(0.15f * 400f, free.ribbonCap(120f), 1e-3f)
        val h = LuminousPointHistory()
        repeat(168) { i -> h.append((i + 1) * 6L, -1f, 1f, 6f * 0.25f, 6, 0, 0, true) }
        val s = LuminousStrands()
        s.loadPresent(h, 167, free)
        assertEquals("capped at 0.15 H, below the uncapped 132.8", 0.15f * 400f, s.t[84], 1e-2f)
        assertTrue(s.t[84] < 0.5f * 120f * 2.2f + 0.4f * 2f)

        val emblem = EmblemGeometry().also { it.layout(1000f, 400f, 2f, 10f) }
        assertEquals(0.5f * 40f, emblem.ribbonCap(40f), 0f)
        val e = LuminousStrands()
        e.loadPresent(h, 167, emblem)
        val mid = 84
        assertEquals("the Emblem's ribbon never exceeds half the full-scale height", 0.5f * emblem.half(mid / 167f), e.t[mid], 1e-3f)

        val mono = LuminousPointHistory()
        repeat(168) { i -> mono.append((i + 1) * 6L, -0.5f, 0.5f, 0f, 6, 0, 0, true) }
        s.loadPresent(mono, 167, free)
        assertEquals("a mono signal keeps its visible line", 0.4f * 2f, s.t[84], 1e-3f)
    }

    /**
     * TA1 (V6, L7): the exposure is metered over the whole stage with the variant's own ceiling: a quiet thread leaves it
     *   at 1; the ceiling 0.12 stops the same loud passage down FURTHER than the Emblem's 0.2 would (same history, same
     *   area), and the exposure's own law gives `0.12 / mean` (a mean of 0.24 settles at 0.5, the Emblem's ceiling at
     *   0.833).
     */
    @Test
    fun theExposureIsMeteredOverTheWholeStageAgainstItsOwnCeiling() {
        assertEquals(0.12f, LuminousVariant.FILAMENT_COG.exposureCeiling, 0f)
        val e = LuminousExposure().also { it.ceiling = 0.12f }
        repeat(2000) { e.step(0.01f, 0.24f) }
        assertEquals(0.5f, e.value, 0.002f)
        val emblem = LuminousExposure()
        repeat(2000) { emblem.step(0.01f, 0.24f) }
        assertEquals(0.2f / 0.24f, emblem.value, 0.002f)

        val quiet = Bench()
        quiet.fill(400, -0.01f, 0.01f)
        quiet.update(120)
        assertEquals(1f, quiet.light.exposure.value, 0f)

        val cog = Bench()
        cog.fill(3000, -1f, 1f, sideSq = 6f * 0.25f)
        cog.update(240)
        val sameAreaEmblemCeiling = Bench().also { it.light.selectVariant(LuminousVariant.EMBLEM); it.fill(3000, -1f, 1f, sideSq = 6f * 0.25f); it.update(240) }
        assertTrue("stopped down: ${cog.light.exposure.value}", cog.light.exposure.value < 1f)
        assertTrue(
            "0.12 stops down further than 0.2 on the same light: ${cog.light.exposure.value} vs ${sameAreaEmblemCeiling.light.exposure.value}",
            cog.light.exposure.value < sameAreaEmblemCeiling.light.exposure.value,
        )
    }

    // ---- the embers (V5, L7) ----

    private fun thrower(seed: Int = 42) = CogSparkThrower(Random(seed))

    /**
     * TA1 (V5, L7): an ember lives 0.9 + 1.05 * rnd seconds (the Emblem's 0.3 to 0.8, half again as long and more): over
     *   the cap's worth of embers every `maxLife` lies in [0.9, 1.95], the shortest near 0.9 and the longest near 1.95;
     *   each is born at full life with a size of 0.006 to 0.022 of the long side.
     */
    @Test
    fun anEmberLivesPointNineToOnePointNineFiveSeconds() {
        val g = geometry(1000f, 400f)
        val field = SparkField()
        thrower().burst(CogSparkThrower.MAX_SPARKS, 1f, g, field)
        assertEquals(CogSparkThrower.MAX_SPARKS, field.size)
        var lo = Float.MAX_VALUE
        var hi = 0f
        for (i in 0 until field.size) {
            val s = field[i]
            lo = minOf(lo, s.maxLife); hi = maxOf(hi, s.maxLife)
            assertTrue("life ${s.maxLife}", s.maxLife in 0.9f..1.95f)
            assertEquals(1f, s.life, 0f)
            assertTrue("size ${s.size}", s.size in 6f..22f)
        }
        assertTrue("the shortest is near 0.9: $lo", lo < 0.95f)
        assertTrue("the longest is near 1.95: $hi", hi > 1.9f)
        assertTrue("longer than the Emblem's 0.8", lo > 0.8f)
    }

    /**
     * TA1 (V5): the embers spawn on the TEETH where the cog meets the stage's long axis: on a landscape stage on the tip
     *   circle (0.97 of the tip radius from the centre), within 0.3 radian of the horizontal axis at either end, both
     *   ends used; on a portrait stage within 0.3 radian of the vertical axis. Thrown along the cog's turn: a positive
     *   direction sends them counter-clockwise, a negative clockwise.
     */
    @Test
    fun embersSpawnOnTheTeethAtTheLongAxis() {
        val land = geometry(1000f, 400f)
        val f = SparkField()
        thrower().burst(150, 1f, land, f)
        var left = 0
        var right = 0
        for (i in 0 until f.size) {
            val s = f[i]
            val dx = s.x - land.cx
            val dy = s.y - land.cy
            assertEquals("on the teeth", land.rTip * 0.97f, hypot(dx, dy), 0.05f)
            val th = atan2(dy, dx)
            val off = minOf(abs(th), PI.toFloat() - abs(th))
            assertTrue("within 0.3 rad of the long axis: $off", off <= 0.3f + 1e-4f)
            if (dx < 0f) left++ else right++
        }
        assertTrue("both ends: $left / $right", left > 20 && right > 20)

        val tall = geometry(300f, 900f)
        val p = SparkField()
        thrower().burst(150, 1f, tall, p)
        for (i in 0 until p.size) {
            val s = p[i]
            val dx = s.x - tall.cx
            val dy = s.y - tall.cy
            assertEquals(tall.rTip * 0.97f, hypot(dx, dy), 0.05f)
            val th = atan2(dy, dx)
            val off = minOf(abs(abs(th) - PI.toFloat() / 2f), 10f)
            assertTrue("within 0.3 rad of the vertical axis: $off", off <= 0.3f + 1e-4f)
        }

        val fwd = SparkField(); val bwd = SparkField()
        thrower(1).burst(40, 1f, land, fwd)
        thrower(1).burst(40, -1f, land, bwd)
        for (i in 0 until 40) {
            val a = fwd[i]; val b = bwd[i]
            val cross = (a.x - land.cx) * a.vy - (a.y - land.cy) * a.vx
            val crossB = (b.x - land.cx) * b.vy - (b.y - land.cy) * b.vx
            assertTrue("counter-clockwise for +: $cross", cross > 0f)
            assertTrue("clockwise for -: $crossB", crossB < 0f)
        }
    }

    /**
     * TA1 (V5, V8): the cap is 160: a burst past it stops at 160; a surge's rate (v = 10, 135 embers a second, more than
     *   they die) never takes the field past it and does reach it; and the field empties once the surge is over (each
     *   dies within 1.95 s).
     */
    @Test
    fun theCapIsOneHundredAndSixty() {
        val g = geometry(1000f, 400f)
        assertEquals(160, CogSparkThrower.MAX_SPARKS)
        val t = thrower()
        val burst = SparkField()
        t.burst(500, 1f, g, burst)
        assertEquals(160, burst.size)

        val field = SparkField()
        val flow = thrower(9)
        var peak = 0
        repeat(600) {
            flow.step(1f / 60f, 10f, g, field)
            flow.physics(1f / 60f, g, field)
            assertTrue("never past the cap: ${field.size}", field.size <= 160)
            peak = maxOf(peak, field.size)
        }
        assertEquals("a surge fills it", 160, peak)
        repeat(180) { flow.physics(1f / 60f, g, field) }   // the surge is over: each ember dies within 1.95 s
        assertEquals("and it empties after", 0, field.size)
    }

    /**
     * TA1 (V5): reproducible under a seed: two throwers on one seed throw the same field (position, velocity, life, size,
     *   in order); another seed throws another. Gravity is 0.3 of the long side per second squared (a still ember gains
     *   `0.3 * long * dt` of downward speed in a step).
     */
    @Test
    fun theEmbersAreReproducibleUnderASeed_andGravityIsPointThreeLong() {
        val g = geometry(1000f, 400f)
        fun sample(seed: Int): List<Float> {
            val f = SparkField()
            thrower(seed).burst(60, 1f, g, f)
            return (0 until f.size).flatMap { i -> f[i].let { listOf(it.x, it.y, it.vx, it.vy, it.maxLife, it.size) } }
        }
        assertEquals(sample(42), sample(42))
        assertNotEquals(sample(42), sample(43))

        val f = SparkField()
        f.emit(100f, 100f, 0f, 0f, 1f, 2f, 5f)
        thrower().physics(0.1f, g, f)
        assertEquals(0.3f * 1000f * 0.1f, f[0].vy, 1e-3f)
    }

    // ---- structure (V1, V4, V7, V11) ----

    /**
     * TA1 (V1, structural): ONE stack, two renderers. The Filament and Cog's file builds none of what is shared: no
     *   light, history, reader, ticker, frame wait, lit background or grain tile; its bloom is the stage's own
     *   `LuminousBloomLayers` (defined once, used by both renderers), the hush and grain are the one
     *   `drawHushAndGrain` (defined once; since R39 called only by the screen's overlay `LuminousHushAndGrain`, by neither
     *   renderer), the overlay builds ONE grain paint, and the light builds exactly
     *   two turning holders (the Emblem's and the cog's), neither of them the player cog's (no `rememberCogKinematics`
     *   in any stage file).
     */
    @Test
    fun theStackIsSharedOnce() {
        val cog = MainSource.read("ui/components/LuminousFilamentCog.kt").code()
        val thread = MainSource.read("ui/components/LuminousThread.kt").code()
        val stage = MainSource.read("ui/components/LuminousStage.kt").code()
        val light = MainSource.read("ui/components/LuminousLight.kt").code()
        val emblem = MainSource.read("ui/components/LuminousEmblem.kt").code()
        for ((name, src) in listOf("LuminousFilamentCog" to cog, "LuminousThread" to thread)) {
            for (shared in listOf("LuminousLight(", "LuminousPointHistory(", "LuminousRingReader", "StageTicker", "withFrameNanos", "LuminousLitBackground", "LuminousGrain.", "SurgeMarkers(", "LuminousGestures(", "TurningKinematics(", "rememberCogKinematics", "LuminousStageSignals(")) {
                assertFalse("$name builds none of the shared stack: $shared", src.contains(shared))
            }
        }
        assertEquals(1, Regex("""fun LuminousBloomLayers\(""").findAll(stage).count())
        assertEquals("both renderers use the stage's bloom", 2, Regex("""LuminousBloomLayers\(""").findAll(stage + cog).count() - 1)
        assertEquals(1, Regex("""fun drawHushAndGrain\(""").findAll(stage).count())
        assertEquals("the definition alone takes `nc`: no renderer calls it (R39)", 1, Regex("""drawHushAndGrain\(nc""").findAll(stage + cog).count())
        assertEquals("the overlay's one call", 1, Regex("""drawHushAndGrain\(c\.nativeCanvas""").findAll(stage).count())
        assertFalse("the cog's layers do not draw it", cog.contains("drawHushAndGrain"))
        assertEquals("one grain paint", 1, Regex("""LuminousGrain\.paint\(""").findAll(stage).count())
        assertEquals("the light's two holders", 2, Regex("""TurningKinematics\(""").findAll(light).count())
        assertFalse(light.contains("rememberCogKinematics") || stage.contains("rememberCogKinematics") || emblem.contains("rememberCogKinematics"))
        assertEquals("one lit background on the screen, none from a renderer", 0, Regex("""LuminousLitBackground\(""").findAll(stage + cog + emblem).count())
        // A renderer supplies only its geometry, its sparks and its own drawing.
        val renderer = stage.substringAfter("internal interface StageRenderer {").substringBefore("\n}")
        // R55 replaced `finishMask` with `maskField` (the worker's baked mask). R45/R46 added two observations of the metal's lifecycle, `hasMetal` (the arrival fade's target) and `epoch` (the
        // retry's guard); they draw nothing and the renderer still supplies only its geometry, sparks and drawing.
        assertEquals(listOf("look", "hasMetal", "epoch", "layout", "prerender", "release", "discard", "drawTrails", "maskField"), Regex("""(?:val|fun) (\w+)""").findAll(renderer).map { it.groupValues[1] }.toList())
    }

    /**
     * TA1 (V4, structural): the cog's tint is a colour write on one preallocated paint, per frame: `drawCog` assigns
     *   `rimPaint.color` from the light's mix and builds no ColorFilter, bitmap, shader or paint; the metal's one fixed
     *   blur and its storage are constants of the render, the cog has no animated blur or per-frame render effect, and
     *   the rim is ALPHA_8 (`extractAlpha`) so its paint colour is the tint.
     */
    @Test
    fun theTintIsAPaintWriteAndTheBlurIsFixed() {
        val cog = MainSource.read("ui/components/LuminousFilamentCog.kt").code()
        val drawCog = cog.substringAfter("    fun drawCog(canvas: Canvas, g: FilamentGeometry, metal: CogMetal, light: LuminousLight, arrival: Float = 1f) {").substringBefore("    fun drawSparks(")
        assertTrue(drawCog.length > 200)
        assertEquals(1, Regex("""rimPaint\.color = light\.colours\.mix\(light\.ballistics\.warmth, """).findAll(drawCog).count())
        for (banned in listOf("ColorFilter", "Shader", "Paint(", "extractAlpha", "createBitmap", "Bitmap.create", "StackBlur", "RenderEffect")) {
            assertFalse("the per-frame cog draw builds no $banned", drawCog.contains(banned))
        }
        assertTrue(cog.contains("val rim = edgeBitmap.extractAlpha()"))
        assertTrue(cog.contains("const val K = 4"))
        for (banned in listOf("RenderEffect", "renderEffect", "Modifier.blur", "animateFloatAsState", "Animatable", "infiniteRepeatable", "rememberInfiniteTransition", "updateTransition")) {
            assertFalse("no $banned in the Filament and Cog", cog.contains(banned))
        }
        assertEquals("the stack kernel is called in one helper, for the one-off render (R68 D-R3)", 1, Regex("""StackBlurKernel\.blur\(""").findAll(cog).count())
        assertTrue(cog.substringBefore("internal class FilamentCogPainter").contains("StackBlurKernel.blur("))
        assertFalse("none in the painters or the renderer", cog.substringAfter("internal class FilamentCogPainter").contains("StackBlur"))
    }

    /**
     * TA1 (V4, V7, structural): the stage prerenders the DISPLAYED renderer in an effect keyed on the layout stamp alone (not
     *   on the light, the hush or the progress), the stamp is bumped only when `layout` reports a change; the cog's layers
     *   sit in the stage's own Box, which crops them (`clipToBounds` only for the cog), so the great cog never paints over
     *   the chevron band or the seekbar; and (R55) the Cog's S group is gone: no offscreen group and no `DST_OUT` in its layers (the sides are faded in the worker's sprites).
     */
    @Test
    fun theCogIsPrerenderedOncePerSizeAndCroppedToTheStage() {
        val stage = MainSource.read("ui/components/LuminousStage.kt").code()
        // G5 (R27): the displayed renderer's prerender is keyed on `startCount` too, and re-reads the renderer displayed when it runs.
        // R44: the effect and the sizing live in the holder (same file): the displayed renderer is the one `current` when it runs.
        assertEquals(1, Regex("""LaunchedEffect\(holder\.layoutStamp, holder\.startCount\) \{\s+if \(!holder\.started\) return@LaunchedEffect\s+val r = holder\.current""").findAll(stage).count())
        assertTrue(stage.replace(Regex("""\s+"""), " ").contains("if (current.layout(w, h, density, marginPx, floorPx)) layoutStamp++"))
        assertEquals("two stamp bumps, both on a reported change: the root size and (R70) the floor", 2, Regex("""layoutStamp\+\+""").findAll(stage).count())
        assertEquals("the root size bumps on the reported change", 1, Regex("""if \(current\.layout\(w, h, density, marginPx, floorPx\)\) layoutStamp\+\+""").findAll(stage).count())
        assertEquals("C4: the floor's bump is on the reported change too (the layout's result is held, then tested)", 1, Regex("""val metalChanged = current\.layout\(size\[0\], size\[1\], density, marginPx, floorPx\)\s+if \(metalChanged\) layoutStamp\+\+""").findAll(stage).count())
        assertTrue("cropped only while the cog is DISPLAYED", stage.contains(".then(if (displayed == LuminousVariant.FILAMENT_COG) Modifier.clipToBounds() else Modifier)"))
        assertEquals("both renderers are held by the holder, for the screen's life (R13, R44)", 1, Regex("""val cog = FilamentCogRenderer\(\)""").findAll(stage).count())
        assertTrue(stage.contains("val current: StageRenderer get() = rendererOf(displayed)"))
        assertTrue(stage.contains("fun rendererOf(v: LuminousVariant): StageRenderer = if (v == LuminousVariant.FILAMENT_COG) cog else emblem"))
        assertTrue(stage.contains("val renderer: StageRenderer = metal.current"))
        assertTrue("the layers follow what is displayed, not the pick (R45: the cog's own arrival fade)", stage.contains("if (displayed == LuminousVariant.FILAMENT_COG) {\n            FilamentCogLayers(cog, light, arrival = { cogArrival.value })"))
        val cogSrc = MainSource.read("ui/components/LuminousFilamentCog.kt").code()
        assertEquals("R55: no DST_OUT fade in the Cog's layers", 0, Regex("""blendMode = BlendMode\.DST_OUT""").findAll(cogSrc).count())
        assertEquals("R55: no offscreen group", 0, Regex("""CompositingStrategy\.Offscreen""").findAll(cogSrc).count())
        // The cog draws only inside the stage's own canvases (fillMaxSize in the Box the stage owns).
        val layers = cogSrc.substringAfter("internal fun FilamentCogLayers(")
        assertFalse("no offset or absolute placement outside the stage", layers.contains("Modifier.offset") || layers.contains("absoluteOffset") || layers.contains("Popup") || layers.contains("zIndex"))
    }

    /**
     * TA1 (V4, V5, V6, V11, structural): the cog's renderer draws no full-scale ring (the Emblem's ring is the Emblem's:
     *   `drawFullScale` is called from the Emblem's draw only), names no track, draws no text and waits on no clock of its
     *   own: it draws on the stage's frame tick (`light.tick.intValue`).
     */
    @Test
    fun theCogDrawsNoRingNamesNoTrackAndWaitsOnNothing() {
        val cog = MainSource.read("ui/components/LuminousFilamentCog.kt").code()
        assertFalse(cog.contains("drawFullScale") || cog.contains("fullScale") || cog.contains("FullScale"))
        val emblem = MainSource.read("ui/components/LuminousEmblem.kt").code()
        assertEquals("the Emblem's own ring, drawn by its own renderer", 1, Regex("""painter\.drawFullScale\(""").findAll(emblem).count())
        for (banned in listOf("drawText", "TextPaint", "Text(", "BasicText", ".title", "StaticLayout", "delay(", "withInfiniteAnimationFrameNanos", "currentTimeMillis", "nanoTime", "LaunchedEffect")) {
            assertFalse("no $banned in the Filament and Cog", cog.contains(banned))
        }
        assertEquals("every canvas redraws on the stage's tick (the far cogs, the thread, the cog, the wrap, the embers)", 5, Regex("""light\.tick\.intValue""").findAll(cog).count())
    }
}
