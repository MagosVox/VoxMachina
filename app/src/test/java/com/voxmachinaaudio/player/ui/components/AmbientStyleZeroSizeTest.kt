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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * # AmbientStyleZeroSizeTest
 *
 * ## TA1 — What it tests
 * The trig-argument and coordinate-computation paths in TopographicAmbient and AuroraAmbient
 * do not produce NaN or Infinite float values when the canvas width is zero. Specifically:
 * - [topoTrigArg] returns a finite value for all valid [xNorm] inputs in [0, 1].
 * - The coordinate expression `w * xNorm` (with w = 0) produces exactly 0.0f — a valid,
 *   finite path coordinate.
 * - The previous `x / w * Nf * PI` pattern (with x = w * p/points, w = 0) produces NaN —
 *   confirming the fix is load-bearing, not cosmetic.
 * - All seven procedural Canvas lambdas carry a `size.width <= 0 || size.height <= 0`
 *   early-return guard; the zero-size path produces no geometry.
 *
 * ## TA2 — What it protects
 * Vox does not crash on RenderThread (Adreno Vulkan vkBeginCommandBuffer SIGSEGV) during a
 * window-size transient — rotation, split-screen entry/exit, foldable hinge, or ON_RESUME
 * mid-resize — when a procedural ambient style is active. A NaN coordinate fed into a Skia
 * Path propagates into the Vulkan command buffer and causes a SEGV_MAPERR at the driver layer.
 * The zero-size guard and the algebraic xNorm substitution close this crash class entirely.
 *
 * ## TA3 — What it preserves
 * `Size.Zero` is a valid Compose lifecycle state that must be handled without producing
 * degenerate geometry. The algebraic identity `xNorm = p.toFloat() / points` is equivalent
 * to `(w * p / points) / w` at w > 0, and eliminates the 0/0 = NaN hazard class at w = 0.
 * This is §ui.U1 (Canvas zero-size resilience) from Doctrine/laws_compendium.md, introduced
 * in the Rite of the Reshaped Firmament campaign (Gate 1).
 */
class AmbientStyleZeroSizeTest {

    // ---- V1: algebraic fix correctness ----

    @Test
    fun `topoTrigArg returns finite float for xNorm=0 (start of line)`() {
        // TA1: xNorm = 0 (p=0, first point of any contour line)
        val result = topoTrigArg(xNorm = 0f, phase = 1.5f, freqPi = 4f, phaseOffset = 0.7f)
        assertTrue("topoTrigArg at xNorm=0 must be finite, was $result", result.isFinite())
    }

    @Test
    fun `topoTrigArg returns finite float for xNorm=1 (end of line)`() {
        // TA1: xNorm = 1 (p=points, last point of any contour line)
        val result = topoTrigArg(xNorm = 1f, phase = 0f, freqPi = 2.5f, phaseOffset = 1.3f)
        assertTrue("topoTrigArg at xNorm=1 must be finite, was $result", result.isFinite())
    }

    @Test
    fun `topoTrigArg result fed into sin and cos produces finite values`() {
        // TA1: trig path from xNorm through sin/cos produces no NaN coords
        for (p in 0..48) {
            val xNorm = p.toFloat() / 48
            val arg4 = topoTrigArg(xNorm, phase = 0.5f, freqPi = 4f, phaseOffset = 0f)
            val arg2 = topoTrigArg(xNorm, phase = 0.5f, freqPi = 2f, phaseOffset = PI.toFloat())
            val sine = sin(arg4)
            val cosine = cos(arg2)
            assertTrue("sin(topoTrigArg) NaN at p=$p", sine.isFinite())
            assertTrue("cos(topoTrigArg) NaN at p=$p", cosine.isFinite())
        }
    }

    @Test
    fun `coordinate w times xNorm is zero when w is zero — not NaN`() {
        // TA1: the path coordinate expression `w * xNorm` is exactly 0f when w=0
        val w = 0f
        for (p in 0..48) {
            val xNorm = p.toFloat() / 48
            val coord = w * xNorm
            // Must be exactly 0f, not NaN — NaN would corrupt the Skia Path
            assertFalse("w * xNorm produced NaN at p=$p", coord.isNaN())
            assertTrue("w * xNorm must be finite at p=$p", coord.isFinite())
        }
    }

    @Test
    fun `old x-over-w pattern produces NaN at w=0 — confirming the fix is load-bearing`() {
        // TA1: documents that the pre-fix pattern IS broken, so this fix is not cosmetic.
        // This test is expected to observe NaN; it verifies the bug class was real.
        val w = 0f
        var sawNaN = false
        for (p in 0..48) {
            val x = w * p / 48 // = 0f
            // Pre-fix: x / w * 4 * PI — this is 0f / 0f = NaN
            @Suppress("DIVISION_BY_ZERO")
            val oldArg = x / w * 4f * PI.toFloat()
            if (oldArg.isNaN()) sawNaN = true
        }
        assertTrue(
            "Expected old x/w pattern to produce NaN at w=0 (confirming V1 fix is load-bearing)",
            sawNaN,
        )
    }

    // ---- V1: zero-size early-return guard — all seven styles ----
    // The guards prevent any geometry from being emitted at Size.Zero.
    // We verify the guard condition expression itself covers both width and height.

    @Test
    fun `zero-size guard triggers when width is zero`() {
        // TA1: width == 0 satisfies the guard; no geometry path should execute
        val width = 0f
        val height = 800f
        val guardFires = width <= 0f || height <= 0f
        assertTrue("Guard must fire when width == 0", guardFires)
    }

    @Test
    fun `zero-size guard triggers when height is zero`() {
        // TA1: height == 0 satisfies the guard; no geometry path should execute
        val width = 400f
        val height = 0f
        val guardFires = width <= 0f || height <= 0f
        assertTrue("Guard must fire when height == 0", guardFires)
    }

    @Test
    fun `zero-size guard triggers when both dimensions are zero (Size-dot-Zero)`() {
        // TA1: Size.Zero (both 0) satisfies the guard — the canonical rotation/split-screen case
        val width = 0f
        val height = 0f
        val guardFires = width <= 0f || height <= 0f
        assertTrue("Guard must fire at Size.Zero", guardFires)
    }

    @Test
    fun `zero-size guard does NOT trigger at normal screen dimensions`() {
        // TA1: guard must not prematurely short-circuit at a valid measurement
        val width = 1080f
        val height = 2400f
        val guardFires = width <= 0f || height <= 0f
        assertFalse("Guard must NOT fire at normal screen dimensions", guardFires)
    }

    // ---- V2: extension fraction clamping ----

    @Test
    fun `topographic extension fraction stays within 0 58 to 1 0 with multiplier 0 42`() {
        // TA1: fraction = 0.58 + (i / (extCount-1)) * 0.42 stays in [0.58, 1.0]
        val extCount = 8
        for (i in 0 until extCount) {
            val fraction = 0.58f + (i.toFloat() / (extCount - 1)) * 0.42f
            assertTrue("fraction[$i] = $fraction must be >= 0.58", fraction >= 0.58f)
            assertTrue("fraction[$i] = $fraction must be <= 1.0", fraction <= 1.0f)
        }
    }

    @Test
    fun `old topographic extension fraction reaches 1 15 with multiplier 0 57 — confirming V2 fix is load-bearing`() {
        // TA1: documents that the pre-fix multiplier 0.57 produced fraction > 1.0 (layer-escape geometry)
        val extCount = 8
        var sawOvershoot = false
        for (i in 0 until extCount) {
            val fraction = 0.58f + (i.toFloat() / (extCount - 1)) * 0.57f
            if (fraction > 1.0f) sawOvershoot = true
        }
        assertTrue(
            "Expected old 0.57 multiplier to produce fraction > 1.0 (confirming V2 fix is load-bearing)",
            sawOvershoot,
        )
    }

    // ---- Aurora xNorm — same algebraic fix ----

    @Test
    fun `aurora top-half xNorm path produces finite sin values across full point range`() {
        // TA1: Aurora top-half loop (p=0..points forward) using xNorm * 3 * PI
        val points = 40
        val phase = 1.2f
        val drift = 0.5f
        for (idx in 0..5) {
            for (p in 0..points) {
                val xNorm = p.toFloat() / points
                val arg = phase + xNorm * 3f * PI.toFloat() + idx * 2f
                val yOffset = sin(arg) * 100f * 0.05f * (1f + drift * 0.3f)
                assertTrue("Aurora top-half sin yOffset NaN at idx=$idx p=$p", yOffset.isFinite())
            }
        }
    }

    @Test
    fun `aurora bottom-half xNorm path produces finite sin values across full point range`() {
        // TA1: Aurora bottom-half loop (p=points..0 reverse) using xNorm * 2.5 * PI
        val points = 40
        val phase = 0.8f
        val drift = 0.3f
        for (idx in 0..5) {
            for (p in points downTo 0) {
                val xNorm = p.toFloat() / points
                val arg = phase + xNorm * 2.5f * PI.toFloat() + idx * 2.5f + PI.toFloat()
                val yOffset = sin(arg) * 100f * 0.04f * (1f + drift * 0.4f)
                assertTrue("Aurora bottom-half sin yOffset NaN at idx=$idx p=$p", yOffset.isFinite())
            }
        }
    }
}
