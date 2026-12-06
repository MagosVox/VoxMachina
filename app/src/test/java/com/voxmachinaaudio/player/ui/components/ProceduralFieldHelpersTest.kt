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

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-helper checks for the procedural ambient styles:
 * - [washPixel]: the Noise Wash colour mapping (clear floor, dominant to accent, capped alpha).
 * - [contourSegments]: marching-squares contour extraction over a row-major grid.
 * - A source pin that the dark-cover lift is applied by the styles that need it.
 */
class ProceduralFieldHelpersTest {

    private val palette = AmbientPalette(
        dominant = Color(0.9f, 0.1f, 0.2f),
        muted = Color(0.2f, 0.8f, 0.3f),
        accent = Color(0.1f, 0.3f, 0.95f),
    )

    // ---- washPixel ----

    /** The wash pixel for raw noise, through the same contrast mapping the style applies. */
    private fun wash(noise: Float, gain: Float = 1f): Int =
        washPixel(smoothstep(0.30f, 0.75f, noise), palette, gain)

    private fun alphaOf(argb: Int): Float = ((argb ushr 24) and 0xFF) / 255f
    private fun redOf(argb: Int): Float = ((argb ushr 16) and 0xFF) / 255f
    private fun greenOf(argb: Int): Float = ((argb ushr 8) and 0xFF) / 255f
    private fun blueOf(argb: Int): Float = (argb and 0xFF) / 255f

    @Test
    fun `washPixel at or below 0_30 is fully clear`() {
        for (s in listOf(0f, 0.1f, 0.2f, 0.3f)) {
            assertEquals("alpha at $s", 0f, alphaOf(wash(s)), 0f)
        }
    }

    @Test
    fun `washPixel at or above 0_75 has 0_42 alpha and the accent colour`() {
        for (s in listOf(0.75f, 0.9f, 1f)) {
            val px = wash(s)
            assertEquals("alpha at $s", 0.42f, alphaOf(px), 0.01f)
            assertEquals("red at $s", palette.accent.red, redOf(px), 0.01f)
            assertEquals("green at $s", palette.accent.green, greenOf(px), 0.01f)
            assertEquals("blue at $s", palette.accent.blue, blueOf(px), 0.01f)
        }
    }

    @Test
    fun `washPixel lower half is the dominant colour`() {
        for (s in listOf(0.35f, 0.4f, 0.5f)) {
            val px = wash(s)
            assertEquals("red at $s", palette.dominant.red, redOf(px), 0.01f)
            assertEquals("green at $s", palette.dominant.green, greenOf(px), 0.01f)
            assertEquals("blue at $s", palette.dominant.blue, blueOf(px), 0.01f)
        }
    }

    @Test
    fun `washPixel is continuous in noise`() {
        val step = 0.001f
        var prev = wash(0f)
        var s = step
        while (s <= 1f) {
            val cur = wash(s)
            // Channels are 8-bit; allow a few quantisation steps per 0.001 of noise.
            for (shift in listOf(24, 16, 8, 0)) {
                val d = abs(((cur ushr shift) and 0xFF) - ((prev ushr shift) and 0xFF))
                assertTrue("channel jump $d near noise $s (shift $shift)", d <= 6)
            }
            prev = cur
            s += step
        }
    }

    @Test
    fun `washPixel channels are all in range`() {
        for (gain in listOf(0f, 0.5f, 1f)) {
            var s = 0f
            while (s <= 1f) {
                val px = wash(s, gain)
                for (v in listOf(alphaOf(px), redOf(px), greenOf(px), blueOf(px))) {
                    assertTrue("channel $v out of range at $s", v in 0f..1f)
                }
                s += 0.01f
            }
        }
    }

    // ---- contourSegments ----

    private data class Seg(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    private fun contour(field: FloatArray, cols: Int, rows: Int, level: Float): List<Seg> {
        val out = ArrayList<Seg>()
        contourSegments(field, cols, rows, level) { a, b, c, d -> out.add(Seg(a, b, c, d)) }
        return out
    }

    @Test
    fun `field entirely below the level emits nothing`() {
        assertTrue(contour(FloatArray(5 * 4) { 0.1f }, 5, 4, 0.5f).isEmpty())
    }

    @Test
    fun `field entirely above the level emits nothing`() {
        assertTrue(contour(FloatArray(5 * 4) { 0.9f }, 5, 4, 0.5f).isEmpty())
    }

    @Test
    fun `single raised centre sample gives a closed loop`() {
        val field = FloatArray(9)
        field[4] = 1f
        val segs = contour(field, 3, 3, 0.5f)
        assertEquals(4, segs.size)
        val counts = HashMap<Pair<Int, Int>, Int>()
        fun key(x: Float, y: Float) = Pair((x * 1000f).roundToInt(), (y * 1000f).roundToInt())
        for (s in segs) {
            counts.merge(key(s.x0, s.y0), 1, Int::plus)
            counts.merge(key(s.x1, s.y1), 1, Int::plus)
        }
        assertEquals(4, counts.size)
        assertTrue("every endpoint must be shared by exactly two segments: $counts", counts.values.all { it == 2 })
        // Linear interpolation: 0 -> 1 crossing 0.5 sits halfway between centre and neighbour.
        assertTrue(counts.keys.containsAll(listOf(Pair(1500, 1000), Pair(500, 1000), Pair(1000, 500), Pair(1000, 1500))))
    }

    @Test
    fun `linear ramp gives a straight line at the interpolated position`() {
        val cols = 5
        val rows = 4
        val field = FloatArray(cols * rows) { (it % cols).toFloat() }
        val segs = contour(field, cols, rows, 1.25f)
        assertEquals(rows - 1, segs.size)
        for (s in segs) {
            assertEquals(1.25f, s.x0, 1e-4f)
            assertEquals(1.25f, s.x1, 1e-4f)
        }
        val ys = segs.flatMap { listOf(it.y0, it.y1) }
        assertEquals(0f, ys.min(), 1e-4f)
        assertEquals((rows - 1).toFloat(), ys.max(), 1e-4f)
    }

    @Test
    fun `every emitted coordinate is finite and inside the grid`() {
        val cols = 24
        val rows = 17
        val field = FloatArray(cols * rows) { i ->
            val x = i % cols
            val y = i / cols
            0.5f + 0.5f * kotlin.math.sin(x * 0.7f) * kotlin.math.cos(y * 0.9f)
        }
        for (level in listOf(0.2f, 0.5f, 0.8f)) {
            val segs = contour(field, cols, rows, level)
            assertTrue("expected some segments at level $level", segs.isNotEmpty())
            for (s in segs) {
                for (v in listOf(s.x0, s.x1)) {
                    assertTrue("x=$v", v.isFinite() && v >= 0f && v <= (cols - 1).toFloat())
                }
                for (v in listOf(s.y0, s.y1)) {
                    assertTrue("y=$v", v.isFinite() && v >= 0f && v <= (rows - 1).toFloat())
                }
            }
        }
    }

    @Test
    fun `saddle cell emits two segments deterministically`() {
        // Diagonal corners high, the other two low: the ambiguous marching-squares case.
        val field = floatArrayOf(
            1f, 0f,
            0f, 1f,
        )
        val first = contour(field, 2, 2, 0.5f)
        val second = contour(field, 2, 2, 0.5f)
        assertEquals(2, first.size)
        assertEquals(first, second)
        // The mirrored saddle also resolves to two segments.
        val mirrored = contour(floatArrayOf(0f, 1f, 1f, 0f), 2, 2, 0.5f)
        assertEquals(2, mirrored.size)
    }

    // ---- source pin: dark-cover lift ----

    private fun proceduralSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleProcedural.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) {
                    return f.readText().lineSequence().joinToString("\n") { line ->
                        val t = line.trimStart()
                        if (t.startsWith("*") || t.startsWith("/*") || t.startsWith("//")) "" else line
                    }
                }
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    /** Text of `internal fun <name>(` up to the next top-level declaration. */
    private fun body(src: String, name: String): String {
        val start = src.indexOf("internal fun $name(")
        assertTrue("$name not found", start >= 0)
        val next = Regex("\\n(?:@Composable|internal fun |private fun |fun )").find(src, start + 10)
        return src.substring(start, next?.range?.first ?: src.length)
    }

    @Test
    fun `aurora topographic and noise wash lift their palette for dark covers`() {
        val src = proceduralSource()
        for (name in listOf("AuroraAmbient", "TopographicAmbient", "NoiseWashAmbient")) {
            assertTrue("$name must use liftedForOrbs()", body(src, name).contains("liftedForOrbs()"))
        }
    }

    @Test
    fun `minimal ambient lifts its colour for dark covers`() {
        assertTrue(body(proceduralSource(), "MinimalAmbient").contains("liftToLightnessFloor"))
    }
}
