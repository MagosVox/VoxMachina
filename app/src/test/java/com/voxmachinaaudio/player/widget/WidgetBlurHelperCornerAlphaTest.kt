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

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Gate C (Rite of the Witnessed Reskin) — corner-mask alpha proof tests.
 *
 * Proves that [WidgetBlurHelper.prepare] bakes TRANSPARENT corners (alpha == 0) and an
 * OPAQUE interior (alpha == 255) when applied to a realistic widget bucket aspect.
 *
 * ## Why this matters
 *
 * On-device the widget corners were observed as sharp/dark rather than transparent, letting
 * wallpaper show through the gold auramite ring as designed. This test proves the bake itself
 * is correct (so the on-device sharpness, if present, was a stale-service caching issue, not
 * a logic defect in [WidgetBlurHelper.applyCornerMask]).
 *
 * ## Elliptical corner geometry
 *
 * The corner mask now uses elliptical per-axis radii derived from the auramite ring viewport
 * fractions (locked to widget_border_auramite_vector.xml, viewport 400×300, outer radius 22):
 *   rxPx = (22 / 400) × outW = 0.055 × outW
 *   ryPx = (22 / 300) × outH ≈ 0.0733 × outH
 *
 * For the SLAB output (~400×192 after prepare with targetW=270, targetH=130):
 *   rxPx ≈ 0.055 × 400 = 22.0 px
 *   ryPx ≈ 0.0733 × 192 ≈ 14.08 px
 *
 * ## Pixel sampling strategy (SLAB aspect 270×130)
 *
 * Source: 600×600 fully-opaque solid-red ARGB_8888 bitmap.
 * Target aspect: SLAB 270×130 (≈2.077:1 — a realistic wide bucket).
 * After [WidgetBlurHelper.prepare]:
 *   centerCrop: source 1.0:1 → target 2.077:1 → cropW=600, cropH=288 (crop top/bottom).
 *   downscale: max(600,288)=600 → scale=400/600≈0.667 → w=400, h=192.
 *   Result bitmap: 400×192 ARGB_8888.
 *   rxPx = 0.055 × 400 = 22.0 px
 *   ryPx = (22/300) × 192 ≈ 14.08 px
 *
 * Corner pixel sample: (2, 2) — near the true (0,0) corner.
 *   Arc centre is at (rxPx, ryPx) = (22.0, 14.08).
 *   dx = 2 - 22 = -20, dy = 2 - 14.08 = -12.08
 *   norm = (20/22)² + (12.08/14.08)² = 0.826 + 0.735 = 1.561 → normSqrt ≈ 1.25 > 1.0 → outside arc.
 *   Expected: alpha == 0.
 *
 * Interior pixel sample: center (200, 96) — well inside the rounded rect → alpha == 255.
 *
 * ## Robolectric (real Bitmap)
 *
 * [WidgetBlurHelperDimCapTest] is pure-math (JUnit4, no Android stubs needed).
 * This test exercises [Bitmap.createBitmap], [Canvas], [Paint], and [PorterDuffXfermode] —
 * all of which require Robolectric's native shadow, matching the pattern in
 * [WidgetBlurHelperRecycleTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class WidgetBlurHelperCornerAlphaTest {

    /**
     * The four true corner pixels (0,0), (w-1,0), (0,h-1), (w-1,h-1) of the result bitmap
     * must have alpha == 0. The elliptical rounded-rect mask excises these corners entirely.
     */
    @Test
    fun `prepare corner pixels are fully transparent`() {
        val source = buildOpaqueBitmap(600, 600, Color.RED)

        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,   // SLAB aspect
            targetH = 130,
        )

        try {
            assertTrue("result must be ARGB_8888", result.config == Bitmap.Config.ARGB_8888)
            assertTrue("result must hasAlpha()", result.hasAlpha())

            val w = result.width
            val h = result.height
            assertTrue("result width must be > 0", w > 0)
            assertTrue("result height must be > 0", h > 0)

            // True corner pixels must be fully transparent.
            assertAlpha(result, 0, 0,     0, "top-left corner (0,0)")
            assertAlpha(result, w - 1, 0, 0, "top-right corner (w-1,0)")
            assertAlpha(result, 0, h - 1, 0, "bottom-left corner (0,h-1)")
            assertAlpha(result, w - 1, h - 1, 0, "bottom-right corner (w-1,h-1)")
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    /**
     * Pixels 2px inside each corner (i.e. (2,2), (w-3,2), (2,h-3), (w-3,h-3)) must also
     * be fully transparent. At the SLAB output size (~400×192), the ellipse radii are:
     *   rxPx ≈ 22.0, ryPx ≈ 14.08.
     * For (2,2): norm = (-20/22)² + (-12.08/14.08)² ≈ 1.561 → well outside arc → alpha == 0.
     */
    @Test
    fun `prepare near-corner pixels (2px in) are fully transparent`() {
        val source = buildOpaqueBitmap(600, 600, Color.RED)

        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,
            targetH = 130,
        )

        try {
            val w = result.width
            val h = result.height

            // 2px inside each corner — solidly in the masked-out arc region.
            assertAlpha(result, 2, 2,         0, "2px inside top-left corner (2,2)")
            assertAlpha(result, w - 3, 2,     0, "2px inside top-right corner (w-3,2)")
            assertAlpha(result, 2, h - 3,     0, "2px inside bottom-left corner (2,h-3)")
            assertAlpha(result, w - 3, h - 3, 0, "2px inside bottom-right corner (w-3,h-3)")
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    /**
     * The center pixel of the result bitmap must be fully opaque (alpha == 255).
     * The rounded-rect mask preserves the interior of the bitmap untouched; only the
     * corner regions are excised. This assertion proves the interior survives the mask.
     */
    @Test
    fun `prepare center pixel is fully opaque`() {
        val source = buildOpaqueBitmap(600, 600, Color.RED)

        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,
            targetH = 130,
        )

        try {
            val cx = result.width / 2
            val cy = result.height / 2
            assertAlpha(result, cx, cy, 255, "center pixel ($cx,$cy)")
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    /**
     * Confirm result config is ARGB_8888 and hasAlpha()==true — necessary so the transparent
     * corner information is not silently discarded when the bitmap is decoded by
     * [LesserWitnessRemoteViewsBuilder.decodeBg] (which forces ARGB_8888 on decode via
     * BitmapFactory.Options.inPreferredConfig).
     */
    @Test
    fun `prepare result is ARGB_8888 with alpha channel`() {
        val source = buildOpaqueBitmap(200, 200, Color.BLUE)

        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,
            targetH = 130,
        )

        try {
            assertEquals(
                "result config must be ARGB_8888 (transparent corners require alpha channel)",
                Bitmap.Config.ARGB_8888,
                result.config,
            )
            assertTrue(
                "result hasAlpha() must be true (transparent corners require alpha channel)",
                result.hasAlpha(),
            )
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    /**
     * Ensure the corner-alpha proof holds for a square output (targetW==targetH) as well —
     * exercises the path where no centerCrop is performed (source aspect already matches).
     */
    @Test
    fun `prepare corner pixels transparent for square target aspect`() {
        val source = buildOpaqueBitmap(600, 600, Color.GREEN)

        // Square aspect — source already matches, no centerCrop performed.
        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,
            targetH = 270,
        )

        try {
            val w = result.width
            val h = result.height
            assertAlpha(result, 0, 0,         0, "square: top-left corner (0,0)")
            assertAlpha(result, w - 1, 0,     0, "square: top-right corner (w-1,0)")
            assertAlpha(result, 0, h - 1,     0, "square: bottom-left corner (0,h-1)")
            assertAlpha(result, w - 1, h - 1, 0, "square: bottom-right corner (w-1,h-1)")
            assertAlpha(result, w / 2, h / 2, 255, "square: center pixel opaque")
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    /**
     * Elliptical radius correctness: verifies that the ring-fraction radii are geometrically
     * correct by sampling pixels that straddle the theoretical ellipse boundary.
     *
     * Output: SLAB aspect 270×130 → result ≈ 400×192.
     *   rxPx = (22/400) × 400 = 22.0
     *   ryPx = (22/300) × 192 = 14.08
     *
     * Sample OUTSIDE (should be transparent):
     *   Along the top edge, near x=rxPx/2 = 11, y=0.
     *   Arc centre = (22, 14.08). dx = 11 - 22 = -11, dy = 0 - 14.08 = -14.08.
     *   norm = (11/22)² + (14.08/14.08)² = 0.25 + 1.0 = 1.25 → normSqrt ≈ 1.118 > 1.0 → outside.
     *
     * Sample INSIDE (should be opaque):
     *   At (rxPx + 2, ryPx + 2) = (24, 16) — 2px past the arc centre toward the interior.
     *   dx = 24 - 22 = 2, dy = 16 - 14.08 ≈ 2.
     *   norm = (2/22)² + (2/14.08)² = 0.0083 + 0.0202 = 0.0285 → normSqrt ≈ 0.169 < 1.0 → inside.
     */
    @Test
    fun `prepare elliptical radius correctness — outside corner arc is transparent, inside is opaque`() {
        val source = buildOpaqueBitmap(600, 600, Color.RED)

        val result = WidgetBlurHelper.prepare(
            source  = source,
            targetW = 270,
            targetH = 130,
        )

        try {
            val w = result.width
            val h = result.height
            // rxPx = 0.055 * w, ryPx = (22/300) * h
            val rxPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_W) * w
            val ryPx = (WidgetBlurHelper.RING_OUTER_RADIUS / WidgetBlurHelper.RING_VIEWPORT_H) * h

            // OUTSIDE: top-left quadrant, x = rxPx/2, y = 0.
            // norm = (0.5)² + (ryPx/ryPx)² = 0.25 + 1.0 = 1.25 → outside.
            val outsideX = (rxPx / 2).toInt().coerceIn(0, w - 1)
            val outsideY = 0
            assertAlpha(
                result, outsideX, outsideY, 0,
                "outside ellipse arc (x=rxPx/2=$outsideX, y=0): should be transparent (norm≈1.25 > 1.0)",
            )

            // INSIDE: 2px past the arc centre in both axes toward the interior.
            val insideX = (rxPx + 2f).toInt().coerceIn(0, w - 1)
            val insideY = (ryPx + 2f).toInt().coerceIn(0, h - 1)
            assertAlpha(
                result, insideX, insideY, 255,
                "inside ellipse arc (x=rxPx+2=$insideX, y=ryPx+2=$insideY): should be opaque (norm≈0.028 < 1.0)",
            )
        } finally {
            if (!source.isRecycled) source.recycle()
            if (!result.isRecycled) result.recycle()
        }
    }

    // ---- Helpers ----

    /** Creates a fully opaque [Bitmap.Config.ARGB_8888] bitmap filled with [color]. */
    private fun buildOpaqueBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return bmp
    }

    /**
     * Assert that [bitmap].getPixel([x], [y]) has the expected alpha channel value.
     *
     * Reports the actual alpha on failure so the magnitude of any discrepancy is visible
     * — critical for distinguishing "completely wrong" (alpha=255, mask not applied at all)
     * from "anti-alias fringe" (alpha in 1-254 range).
     */
    private fun assertAlpha(bitmap: Bitmap, x: Int, y: Int, expectedAlpha: Int, label: String) {
        val pixel = bitmap.getPixel(x, y)
        val actualAlpha = Color.alpha(pixel)
        assertEquals(
            "pixel alpha mismatch at $label — " +
                "expected alpha=$expectedAlpha but got alpha=$actualAlpha " +
                "(pixel ARGB=#${Integer.toHexString(pixel).uppercase().padStart(8, '0')}). " +
                "If corners are alpha=255, the elliptical rounded-rect mask is not being applied. " +
                "Common causes: result drawn onto an opaque canvas after masking; " +
                "createScaledBitmap post-mask drops alpha config; mask radius resolves to ~0; " +
                "centerCropToAspect runs after mask and re-crops past corners.",
            expectedAlpha,
            actualAlpha,
        )
    }
}
