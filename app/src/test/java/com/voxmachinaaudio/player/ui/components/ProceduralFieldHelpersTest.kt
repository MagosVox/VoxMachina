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

    // ---- topographic bottom extension ----

    @Test
    fun `topoExtensionRows is forty percent of the box rows rounded up and zero for none`() {
        assertEquals(0, topoExtensionRows(0))
        assertEquals(1, topoExtensionRows(1))
        // Matches the Noise Wash extension of 20 rows under its 50.
        assertEquals(20, topoExtensionRows(50))
        assertEquals(39, topoExtensionRows(96))
        assertEquals(56, topoExtensionRows(140))
        assertEquals(0, topoExtensionRows(-1))
        assertEquals(0, topoExtensionRows(-50))
    }

    @Test
    fun `for every clamped box row count the extended grid fits the field buffer and reaches 1_4 to 2 box heights`() {
        // 140 is TOPO_MAX_ROWS and 196 is 140 + topoExtensionRows(140), the field buffer's row
        // capacity (AmbientStyleProcedural.kt); the 2.0 ceiling is AMBIENT_BOTTOM_REACH, the
        // ambientTopFence clip. TopographicAmbient clamps rows to 2..140.
        val maxRows = 140
        val bufferRows = 196
        assertEquals(bufferRows, maxRows + topoExtensionRows(maxRows))
        for (rows in 2..maxRows) {
            val ext = topoExtensionRows(rows)
            assertTrue("rows=$rows total ${rows + ext} exceeds the $bufferRows-row buffer", rows + ext <= bufferRows)
            val reach = (rows + ext - 1).toFloat() / (rows - 1)
            assertTrue("rows=$rows reach $reach is under 1.4 box heights", reach >= 1.4f)
            assertTrue("rows=$rows reach $reach is over 2.0 box heights", reach <= 2.0f)
        }
    }

    @Test
    fun `extending the grid never moves the box contours and adds only segments at or below the box edge`() {
        val cols = 30
        val rows = 40
        val ext = topoExtensionRows(rows)
        assertTrue("extension must be positive", ext > 0)
        val field = FloatArray(cols * (rows + ext)) { i ->
            val x = i % cols
            val y = i / cols
            0.5f + 0.5f * kotlin.math.sin(x * 0.45f + y * 0.2f) * kotlin.math.cos(y * 0.37f - x * 0.1f)
        }
        for (level in listOf(0.2f, 0.35f, 0.5f, 0.65f, 0.8f)) {
            val box = contour(field, cols, rows, level)
            val extended = contour(field, cols, rows + ext, level)
            assertTrue("expected box segments at level $level", box.isNotEmpty())
            val extendedSet = extended.toHashSet()
            for (s in box) {
                assertTrue("box segment $s missing from the extended run at level $level", s in extendedSet)
            }
            val boxSet = box.toHashSet()
            val extra = extended.filter { it !in boxSet }
            assertTrue("expected extension segments at level $level", extra.isNotEmpty())
            for (s in extra) {
                assertTrue("extra segment $s lies above the box's last row at level $level", s.y0 >= rows - 1 && s.y1 >= rows - 1)
            }
            assertEquals(extended.size, box.size + extra.size)
        }
    }

    // ---- landscape-aware helpers ----

    private val ref = PROCEDURAL_PORTRAIT_REFERENCE_ASPECT

    /** Portrait canvases as (width, height): the 1440-wide portrait panel and a 360 dp phone, in dp and px. */
    private val portraitCanvases = listOf(
        1440f to 2400f,
        360f to 640f,
        1080f to 1920f,
        // Just under the landscape threshold (width = height * 1.3) stays portrait-shaped.
        2400f * 1.29f to 2400f,
        1000f to 1000f,
    )

    /** Landscape tablet canvases in px. */
    private val tabletCanvases = listOf(1920f to 1000f, 1920f to 1200f)

    @Test
    fun `aurora swell scale in portrait is the canvas height`() {
        for ((w, h) in portraitCanvases) {
            assertEquals("scale at ${w}x$h", h, auroraSwellScale(w, h), 0f)
        }
    }

    @Test
    fun `aurora vertex reaches below the box only while the controls are collapsed`() {
        val h = 1000f
        // Collapsed: a curtain may swing below the box, stopping at the fence.
        assertEquals(1100f, auroraVertexY(1100f, h, AMBIENT_BOTTOM_REACH), 0f)
        assertEquals(500f, auroraVertexY(500f, h, AMBIENT_BOTTOM_REACH), 0f)
        assertEquals(0f, auroraVertexY(-30f, h, AMBIENT_BOTTOM_REACH), 0f)
        assertEquals(h * AMBIENT_BOTTOM_REACH, auroraVertexY(2500f, h, AMBIENT_BOTTOM_REACH), 0f)
        // Shown: pinned at the box.
        assertEquals(1000f, auroraVertexY(1100f, h, 1f), 0f)
        assertEquals(500f, auroraVertexY(500f, h, 1f), 0f)
        assertEquals(0f, auroraVertexY(-30f, h, 1f), 0f)
    }

    @Test
    fun `wash column count in portrait is 36`() {
        for ((w, h) in portraitCanvases) {
            assertEquals("columns at ${w}x$h", 36, washColumnCount(w, h))
        }
    }

    @Test
    fun `ember upper x in portrait is the central band formula`() {
        var u = 0f
        while (u < 1f) {
            assertEquals("x at $u", 0.34f + 0.32f * u, emberUpperX(u, false), 0f)
            u += 0.005f
        }
    }

    @Test
    fun `aurora slope on a landscape canvas equals the portrait reference slope`() {
        val referenceSlope = 1f / ref
        // A portrait canvas whose aspect equals the reference has height / width = 1 / ref.
        val refW = 1000f * ref
        assertEquals(referenceSlope, auroraSwellScale(refW, 1000f) / refW, referenceSlope * 1e-4f)
        for ((w, h) in tabletCanvases) {
            val slope = auroraSwellScale(w, h) / w
            assertEquals("slope at ${w}x$h", referenceSlope, slope, referenceSlope * 1e-4f)
        }
    }

    @Test
    fun `wash cells on a landscape canvas keep the portrait cell aspect within half a column`() {
        for ((w, h) in tabletCanvases) {
            val cols = washColumnCount(w, h)
            assertTrue("columns $cols at ${w}x$h", cols > 36)
            val cell = (w / cols) / (h / 50f)
            val ideal = 36f * (w / h) / ref
            // Rounding moves the column count by at most half a column.
            val low = (w / (ideal + 0.5f)) / (h / 50f)
            val high = (w / (ideal - 0.5f)) / (h / 50f)
            assertTrue("cell aspect $cell outside [$low, $high] at ${w}x$h", cell >= low - 1e-4f && cell <= high + 1e-4f)
        }
    }

    @Test
    fun `ember upper x on a landscape canvas stays in the flanking bands and reaches both`() {
        var sawLeft = false
        var sawRight = false
        val n = 4000
        for (i in 0 until n) {
            val u = i / n.toFloat()
            val x = emberUpperX(u, true)
            val left = x >= 0.05f - 1e-6f && x <= 0.30f + 1e-6f
            val right = x >= 0.70f - 1e-6f && x <= 0.95f + 1e-6f
            assertTrue("x=$x at u=$u is outside the flanking bands", left || right)
            if (left) sawLeft = true
            if (right) sawRight = true
        }
        assertTrue("left band never reached", sawLeft)
        assertTrue("right band never reached", sawRight)
    }

    // ---- washField ----

    // The field expression and its noise as they were before the wide variant existed, kept verbatim as the reference.
    private fun refHash2d(x: Int, y: Int): Float {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return (h and 0x7fffffff).toFloat() / 0x7fffffff.toFloat()
    }

    private fun refValueNoise(x: Float, y: Float): Float {
        val ix = x.toInt(); val iy = y.toInt()
        val fx = x - ix; val fy = y - iy
        val sx = fx * fx * (3 - 2 * fx)
        val sy = fy * fy * (3 - 2 * fy)
        val n00 = refHash2d(ix, iy)
        val n10 = refHash2d(ix + 1, iy)
        val n01 = refHash2d(ix, iy + 1)
        val n11 = refHash2d(ix + 1, iy + 1)
        val a = n00 + sx * (n10 - n00)
        val b = n01 + sx * (n11 - n01)
        return a + sy * (b - a)
    }

    private fun refWashField(fx: Float, fy: Float, t: Float): Float {
        val a = refValueNoise(fx * 0.6f + t, fy * 0.6f + t * 0.7f)
        val b = refValueNoise(fx * 1.3f + 17.3f + t * 1.4f, fy * 1.3f + 5.1f + t)
        return smoothstep(0.30f, 0.75f, (a + 0.35f * b) / 1.35f)
    }

    @Test
    fun `washField narrow is bit-identical to the portrait expression`() {
        for (t in listOf(0f, 0.37f, 2.5f, 41.9f, 300f)) {
            var fy = 0f
            while (fy <= 14f) {
                var fx = 0f
                while (fx <= 10f) {
                    val expected = refWashField(fx, fy, t)
                    val actual = washField(fx, fy, t, false)
                    assertEquals(
                        "bits at fx=$fx fy=$fy t=$t",
                        java.lang.Float.floatToRawIntBits(expected),
                        java.lang.Float.floatToRawIntBits(actual),
                    )
                    fx += 0.173f
                }
                fy += 0.211f
            }
        }
    }

    @Test
    fun `washField wide stays in range and finite`() {
        for (t in listOf(0f, 1.3f, 50f, 300f)) {
            var fy = 0f
            while (fy <= 14f) {
                var fx = 0f
                while (fx <= 40f) {
                    val v = washField(fx, fy, t, true)
                    assertTrue("value $v at fx=$fx fy=$fy t=$t", v.isFinite() && v >= 0f && v <= 1f)
                    fx += 0.37f
                }
                fy += 0.29f
            }
        }
    }

    @Test
    fun `washField wide differs from narrow`() {
        var differing = 0
        var fy = 0f
        while (fy <= 14f) {
            var fx = 0f
            while (fx <= 40f) {
                if (washField(fx, fy, 1.3f, true) != washField(fx, fy, 1.3f, false)) differing++
                fx += 0.37f
            }
            fy += 0.29f
        }
        assertTrue("wide never differed from narrow", differing > 100)
    }

    @Test
    fun `noise wash draw calls washField and takes wide from the bitmap width not the column count`() {
        val code = body(proceduralSource(), "NoiseWashAmbient")
        assertTrue("draw must call washField(", code.contains("washField("))
        val wideLines = code.lines().filter { it.contains("wide") }
        assertTrue("no line sets wide", wideLines.isNotEmpty())
        // The width may be held in a local first (`val n = bitmap.width`).
        val widthNames = Regex("""val (\w+) = bitmap\.width""").findAll(code).map { it.groupValues[1] }.toList()
        assertTrue(
            "wide must come from bitmap.width: $wideLines",
            wideLines.any { line -> line.contains("bitmap.width") || widthNames.any { Regex("""\b${it}\b""").containsMatchIn(line) } },
        )
        assertTrue("wide must not read cols: $wideLines", wideLines.none { Regex("""\bcols\b""").containsMatchIn(it) })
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
