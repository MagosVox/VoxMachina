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

package com.voxmachinaaudio.player.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Rite of the Raised Word — G1-FIXUP (campaign doc
 * `campaign_rite_of_the_raised_word.md` §5 G1-FIXUP, §6). Pure-logic pins for
 * [VoxTextContrastColors]/[textContrastColorsFor] against INV-1, INV-4,
 * INV-5, INV-5b, INV-6.
 *
 * [androidx.compose.ui.graphics.Color] is a plain packed-float value type
 * (no Android framework dependency) — directly comparable on the JVM without
 * Robolectric, per the established convention in
 * [com.voxmachinaaudio.player.ui.components.AuramiteBorderArtworkByteIdentityTest]
 * and [com.voxmachinaaudio.player.ui.components.ExpandedSwatchesTest].
 */
class TextContrastColorsTest {

    // ─── INV-1 — Standard byte-identical, source-Color pin ─────────────────

    @Test
    fun `Standard secondary is DimWhite at alpha 0point60`() {
        assertEquals(DimWhite.copy(alpha = 0.60f), VoxTextContrastColors.Standard.secondary)
    }

    @Test
    fun `Standard tertiary is DimWhite at alpha 0point50`() {
        assertEquals(DimWhite.copy(alpha = 0.50f), VoxTextContrastColors.Standard.tertiary)
    }

    @Test
    fun `Standard quaternary is DimWhite at alpha 0point40`() {
        assertEquals(DimWhite.copy(alpha = 0.40f), VoxTextContrastColors.Standard.quaternary)
    }

    @Test
    fun `textContrastColorsFor level 0 equals Standard exactly`() {
        assertEquals(VoxTextContrastColors.Standard, textContrastColorsFor(0))
    }

    // ─── INV-6 — coerceIn clamp, fail-quiet ─────────────────────────────────

    @Test
    fun `a negative level clamps to level 0, Standard`() {
        assertEquals(textContrastColorsFor(0), textContrastColorsFor(-1))
    }

    @Test
    fun `an out-of-range high level clamps to level 4, Maximum`() {
        assertEquals(textContrastColorsFor(4), textContrastColorsFor(99))
    }

    // ─── INV-5 — within-tier: every stop strictly increasing α ──────────────

    @Test
    fun `secondary alpha strictly increases across all five stops`() {
        assertStrictlyIncreasing("secondary") { level -> textContrastColorsFor(level).secondary.alpha }
    }

    @Test
    fun `tertiary alpha strictly increases across all five stops`() {
        assertStrictlyIncreasing("tertiary") { level -> textContrastColorsFor(level).tertiary.alpha }
    }

    @Test
    fun `quaternary alpha strictly increases across all five stops`() {
        assertStrictlyIncreasing("quaternary") { level -> textContrastColorsFor(level).quaternary.alpha }
    }

    private fun assertStrictlyIncreasing(tierName: String, alphaAt: (Int) -> Float) {
        for (level in 0..3) {
            val here = alphaAt(level)
            val next = alphaAt(level + 1)
            assertTrue(
                "$tierName alpha must strictly increase from level $level ($here) to " +
                    "level ${level + 1} ($next)",
                next > here,
            )
        }
    }

    // ─── INV-5b — between-tier separation at every stop ─────────────────────

    @Test
    fun `secondary exceeds tertiary exceeds quaternary at every stop 0 through 4`() {
        for (level in 0..4) {
            val colors = textContrastColorsFor(level)
            assertTrue(
                "level $level: secondary.alpha (${colors.secondary.alpha}) must exceed " +
                    "tertiary.alpha (${colors.tertiary.alpha})",
                colors.secondary.alpha > colors.tertiary.alpha,
            )
            assertTrue(
                "level $level: tertiary.alpha (${colors.tertiary.alpha}) must exceed " +
                    "quaternary.alpha (${colors.quaternary.alpha})",
                colors.tertiary.alpha > colors.quaternary.alpha,
            )
        }
    }

    // ─── INV-4 — composite AA on the binding host, CharcoalGray ─────────────

    /**
     * WCAG contrast helper, reproducing campaign §11's method verbatim:
     * straight alpha blend of [DimWhite] over a host, in gamma-encoded sRGB
     * (`out = α·fg + (1−α)·bg` on raw 0–255 — what Compose/Skia renders),
     * then linearize per-channel and take the WCAG relative-luminance ratio.
     * Both [DimWhite] and the hosts named in the campaign are neutral greys
     * (R == G == B), so per-channel blending collapses to a single scalar.
     */
    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun contrastRatioOnHost(alpha: Float, hostChannel: Int): Double {
        val fgChannel = 0xC0 // DimWhite (0xFFC0C0C0) — neutral grey
        val composited = alpha * fgChannel + (1 - alpha) * hostChannel
        val textLum = srgbToLinear(composited / 255.0)
        val hostLum = srgbToLinear(hostChannel / 255.0)
        val lighter = maxOf(textLum, hostLum)
        val darker = minOf(textLum, hostLum)
        return (lighter + 0.05) / (darker + 0.05)
    }

    /** CharcoalGray, 0x242424 — the campaign's binding (worst-case, lightest) host. */
    private val charcoalGrayChannel = 0x24

    // These read the SHIPPED ladder (`textContrastColorsFor(level).<tier>.alpha`),
    // NOT a hardcoded α — so a regression that lowers an anchor stop below AA
    // fails here even when it still passes monotonic/tier-separation (Logis P0,
    // 2026-09-25: e.g. TERTIARY_LADDER[2]=0.651f → ~4.49:1, would slip a literal test).

    @Test
    fun `secondary shipped anchor, level 1, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(1).secondary.alpha
        val ratio = contrastRatioOnHost(alpha = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("secondary@level1 (shipped α=$shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("secondary@level1 shipped value must reproduce campaign §11's cited 5.45", 5.45, ratio, 0.05)
    }

    @Test
    fun `tertiary shipped anchor, level 2, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(2).tertiary.alpha
        val ratio = contrastRatioOnHost(alpha = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("tertiary@level2 (shipped α=$shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("tertiary@level2 shipped value must reproduce campaign §11's cited 5.45", 5.45, ratio, 0.05)
    }

    @Test
    fun `quaternary shipped anchor, level 3, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(3).quaternary.alpha
        val ratio = contrastRatioOnHost(alpha = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("quaternary@level3 (shipped α=$shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("quaternary@level3 shipped value must reproduce campaign §11's cited 5.25", 5.25, ratio, 0.05)
    }

    @Test
    fun `Standard, level 0, is exempt and permitted to fail AA on CharcoalGray, D3`() {
        // D3: Standard is byte-identical to current appearance and is
        // explicitly permitted below AA (artisan identity) — this is a
        // documenting negative control, not a regression pin.
        val ratio = contrastRatioOnHost(alpha = 0.60f, hostChannel = charcoalGrayChannel)
        assertTrue(
            "documenting control: secondary@Standard is BELOW AA on CharcoalGray by design (D3); " +
                "got $ratio, which should be < 4.5",
            ratio < 4.5,
        )
    }
}
