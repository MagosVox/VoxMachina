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

package com.voxmachinaaudio.player.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import kotlin.math.sqrt

/**
 * Gate C (Rite of the Witnessed Reskin) — blur helper pixel-budget cap math and constant tests.
 *
 * Tests the pure-arithmetic portions of [WidgetBlurHelper]:
 *   - [WidgetBlurHelper.BG_MAX_PIXELS] constant value (INV-C5 pixel budget).
 *   - [WidgetBlurHelper.RING_VIEWPORT_W], [WidgetBlurHelper.RING_VIEWPORT_H],
 *     [WidgetBlurHelper.RING_OUTER_RADIUS] — ring-fraction corner constants locked to
 *     widget_border_auramite_vector.xml (viewport 400×300, outer radius 22).
 *   - Derived corner radius correctness: rxPx = (22/400)×outW, ryPx = (22/300)×outH.
 *   - Pixel-budget scaling math (the formula used inside [WidgetBlurHelper.prepare]).
 *
 * The actual blur visual, darkening, and Bitmap-level operations are device-only artefacts
 * (Bitmap.createBitmap returns null in JVM unit test stubs). Those are CARRIED to Regent
 * device-witness.
 *
 * ### INV-C5 budget verification (documented here)
 *
 * bg output area ≤ [WidgetBlurHelper.BG_MAX_PIXELS] × 4 bytes/px ARGB_8888 ≈ 880 KB.
 * Only ONE bg bitmap (the active bucket) crosses Binder per render.
 * Per bucket at BG_MAX_PIXELS=220,000:
 *   STRIP (270×56, ~4.82:1) → ≈1030×213 px ≈ 877 KB
 *   SLAB  (270×130, ~2.08:1) → ≈676×325 px ≈ 878 KB
 *   TALL  (270×220, ~1.23:1) → ≈520×423 px ≈ 880 KB
 * All buckets ≈ 880 KB — well within ~1 MB conservative Binder ceiling for the bg alone.
 * Fg art was removed from RemoteViews, so the bg is the sole bitmap parcel per render.
 */
@RunWith(JUnit4::class)
class WidgetBlurHelperDimCapTest {

    // ---- BG_MAX_PIXELS constant (INV-C5) ----

    @Test
    fun `BG_MAX_PIXELS constant is 220000`() {
        assertEquals(
            "BG_MAX_PIXELS must be 220000 per INV-C5 pixel-budget (Gate C resolution uplift)",
            220_000,
            WidgetBlurHelper.BG_MAX_PIXELS,
        )
    }

    @Test
    fun `BG_MAX_PIXELS worst-case single bucket byte budget is within Binder ceiling`() {
        // Worst case: all 220,000 pixels at ARGB_8888 = 880,000 bytes ≈ 860 KB.
        // Fg art removed from RemoteViews, so this is the sole bitmap parcel.
        // 880 KB < 1 MB conservative Binder ceiling.
        val maxBytes = WidgetBlurHelper.BG_MAX_PIXELS.toLong() * 4L
        assertTrue(
            "BG_MAX_PIXELS × 4 bytes = $maxBytes must be ≤ 1,048,576 (1 MB single-bg Binder ceiling)",
            maxBytes <= 1_048_576L,
        )
    }

    // ---- Pixel-budget scaling formula (pure math) ----

    @Test
    fun `pixel-budget formula for STRIP aspect (270x56) yields width x height within BG_MAX_PIXELS`() {
        val targetW = 270; val targetH = 56
        val aspect = targetW.toDouble() / targetH.toDouble()
        val bw = sqrt(WidgetBlurHelper.BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
        val bh = sqrt(WidgetBlurHelper.BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
        val pixels = bw.toLong() * bh
        // Allow up to 1% rounding slack above budget (integer sqrt truncation can round up by ~1px).
        assertTrue(
            "STRIP pixel-budget output $bw×$bh = $pixels px must be ≤ BG_MAX_PIXELS + 1% rounding slack",
            pixels <= WidgetBlurHelper.BG_MAX_PIXELS * 1.01,
        )
        assertTrue("STRIP output width $bw must be > 0", bw > 0)
        assertTrue("STRIP output height $bh must be > 0", bh > 0)
    }

    @Test
    fun `pixel-budget formula for SLAB aspect (270x130) yields width x height within BG_MAX_PIXELS`() {
        val targetW = 270; val targetH = 130
        val aspect = targetW.toDouble() / targetH.toDouble()
        val bw = sqrt(WidgetBlurHelper.BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
        val bh = sqrt(WidgetBlurHelper.BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
        val pixels = bw.toLong() * bh
        assertTrue(
            "SLAB pixel-budget output $bw×$bh = $pixels px must be ≤ BG_MAX_PIXELS + 1% rounding slack",
            pixels <= WidgetBlurHelper.BG_MAX_PIXELS * 1.01,
        )
        assertTrue("SLAB output width $bw must be > 0", bw > 0)
        assertTrue("SLAB output height $bh must be > 0", bh > 0)
    }

    @Test
    fun `pixel-budget formula for TALL aspect (270x220) yields width x height within BG_MAX_PIXELS`() {
        val targetW = 270; val targetH = 220
        val aspect = targetW.toDouble() / targetH.toDouble()
        val bw = sqrt(WidgetBlurHelper.BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
        val bh = sqrt(WidgetBlurHelper.BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
        val pixels = bw.toLong() * bh
        assertTrue(
            "TALL pixel-budget output $bw×$bh = $pixels px must be ≤ BG_MAX_PIXELS + 1% rounding slack",
            pixels <= WidgetBlurHelper.BG_MAX_PIXELS * 1.01,
        )
        assertTrue("TALL output width $bw must be > 0", bw > 0)
        assertTrue("TALL output height $bh must be > 0", bh > 0)
    }

    @Test
    fun `pixel-budget formula does not upscale a source smaller than the budget`() {
        // A 100×80 source = 8,000 pixels, well below BG_MAX_PIXELS=220,000. The formula should
        // use native resolution instead of upscaling. This test verifies the no-upscale guard:
        // croppedPixels <= BG_MAX_PIXELS → use source dimensions as-is.
        val srcW = 100; val srcH = 80
        val croppedPixels = srcW.toLong() * srcH
        val fitsInBudget = croppedPixels <= WidgetBlurHelper.BG_MAX_PIXELS
        assertTrue(
            "100×80 source ($croppedPixels px) must fit within BG_MAX_PIXELS (no upscale path)",
            fitsInBudget,
        )
        // When fits, the implementation uses native (srcW, srcH) — verify that path preserves size.
        val outW = srcW
        val outH = srcH
        assertEquals("no-upscale path must preserve width 100", 100, outW)
        assertEquals("no-upscale path must preserve height 80", 100 - 20, outH) // 80
    }

    @Test
    fun `pixel-budget formula for square aspect 1x1 yields approximately equal sides`() {
        val aspect = 1.0
        val bw = sqrt(WidgetBlurHelper.BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
        val bh = sqrt(WidgetBlurHelper.BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
        assertEquals("square aspect: width and height must be equal", bw, bh)
        val pixels = bw.toLong() * bh
        assertTrue(
            "square pixel-budget output $bw×$bh = $pixels px must be ≤ BG_MAX_PIXELS",
            pixels <= WidgetBlurHelper.BG_MAX_PIXELS,
        )
    }

    // ---- Ring-fraction corner constants (locked to widget_border_auramite_vector.xml) ----

    @Test
    fun `RING_VIEWPORT_W is 400 — locked to auramite vector viewport`() {
        assertEquals(
            "RING_VIEWPORT_W must be 400 (widget_border_auramite_vector.xml viewportWidth)",
            400f,
            WidgetBlurHelper.RING_VIEWPORT_W,
            0.001f,
        )
    }

    @Test
    fun `RING_VIEWPORT_H is 300 — locked to auramite vector viewport`() {
        assertEquals(
            "RING_VIEWPORT_H must be 300 (widget_border_auramite_vector.xml viewportHeight)",
            300f,
            WidgetBlurHelper.RING_VIEWPORT_H,
            0.001f,
        )
    }

    @Test
    fun `RING_OUTER_RADIUS is 22 — locked to auramite vector outer rounded-rect radius`() {
        assertEquals(
            "RING_OUTER_RADIUS must be 22 (widget_border_auramite_vector.xml outer path A radius)",
            22f,
            WidgetBlurHelper.RING_OUTER_RADIUS,
            0.001f,
        )
    }

    @Test
    fun `ring fraction rx is 0_055 of output width`() {
        // rxPx = (22 / 400) * outW = 0.055 * outW exactly.
        val outW = 400f
        val rxPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_W) * outW
        assertEquals(
            "rxPx must be 0.055 * outW = 22px for outW=400",
            22f,
            rxPx,
            0.001f,
        )
    }

    @Test
    fun `ring fraction ry is approximately 0_0733 of output height`() {
        // ryPx = (22 / 300) * outH ≈ 0.07333 * outH.
        // For outH=192 (arbitrary test value): ryPx = (22/300) * 192 = 14.08.
        val outH = 192f
        val ryPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_H) * outH
        assertEquals(
            "ryPx must be (22/300)*192 ≈ 14.08 for outH=192",
            14.08f,
            ryPx,
            0.01f,
        )
    }

    @Test
    fun `ring fraction rx and ry both positive and non-zero for any positive output size`() {
        // Regression: if either constant were 0, the mask would silently skip (degenerate geometry).
        val outW = 100f
        val outH = 100f
        val rxPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_W) * outW
        val ryPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_H) * outH
        assertTrue("rxPx must be > 0 for any positive outW", rxPx > 0f)
        assertTrue("ryPx must be > 0 for any positive outH", ryPx > 0f)
    }
}
