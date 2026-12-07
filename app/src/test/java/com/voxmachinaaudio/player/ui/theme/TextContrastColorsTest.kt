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

import androidx.compose.ui.graphics.Color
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

    // ─── INV-5 — within-tier: composited brightness strictly increasing ─────
    //
    // The ladder switches base colour at stop 3 (DimWhite -> SoftWhite), so raw
    // alpha is no longer monotonic (it dips at stop 3). What the eye sees, the
    // colour composited over the binding host CharcoalGray, is.

    /** Composited grey level (0..255) of [fg] straight-blended over a neutral-grey host. */
    private fun composited(fg: Color, hostChannel: Int): Double =
        fg.alpha * (fg.red * 255.0) + (1 - fg.alpha) * hostChannel

    private val tiers: List<Pair<String, (VoxTextContrastColors) -> Color>> = listOf(
        "secondary" to { c -> c.secondary },
        "tertiary" to { c -> c.tertiary },
        "quaternary" to { c -> c.quaternary },
    )

    private fun compositedAt(level: Int, pick: (VoxTextContrastColors) -> Color): Double =
        composited(pick(textContrastColorsFor(level)), charcoalGrayChannel)

    /**
     * TA1 (what tested): the shipped `secondary` Color composited over
     *   CharcoalGray (36) strictly increases from each stop to the next, 0..4
     *   (hand-figures 129.6 / 149.88 / 171.72 / 192.75 / 213.65), across the
     *   DimWhite → SoftWhite base switch at stop 3 where raw alpha dips.
     *
     * TA2 (user-observable): every step up the slider makes secondary text
     *   visibly brighter; no stop reads dimmer than the one below it.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (composited brightness monotonic across the five-stop ladder).
     */
    @Test
    fun `secondary composited luminance on CharcoalGray strictly increases across all five stops`() {
        assertCompositedStrictlyIncreasing("secondary", tiers[0].second)
    }

    /**
     * TA1 (what tested): the shipped `tertiary` Color composited over
     *   CharcoalGray strictly increases stop to stop, 0..4 (hand-figures
     *   114.0 / 135.84 / 156.12 / 178.12 / 199.02).
     *
     * TA2 (user-observable): every step up the slider makes tertiary text
     *   visibly brighter; no stop reads dimmer than the one below it.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (composited brightness monotonic across the five-stop ladder).
     */
    @Test
    fun `tertiary composited luminance on CharcoalGray strictly increases across all five stops`() {
        assertCompositedStrictlyIncreasing("tertiary", tiers[1].second)
    }

    /**
     * TA1 (what tested): the shipped `quaternary` Color composited over
     *   CharcoalGray strictly increases stop to stop, 0..4 (hand-figures
     *   98.4 / 118.68 / 140.52 / 161.40 / 182.30).
     *
     * TA2 (user-observable): every step up the slider makes the faintest
     *   text visibly brighter; no stop reads dimmer than the one below it.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (composited brightness monotonic across the five-stop ladder).
     */
    @Test
    fun `quaternary composited luminance on CharcoalGray strictly increases across all five stops`() {
        assertCompositedStrictlyIncreasing("quaternary", tiers[2].second)
    }

    private fun assertCompositedStrictlyIncreasing(tierName: String, pick: (VoxTextContrastColors) -> Color) {
        for (level in 0..3) {
            val here = compositedAt(level, pick)
            val next = compositedAt(level + 1, pick)
            assertTrue(
                "$tierName composited grey must strictly increase from level $level ($here) to " +
                    "level ${level + 1} ($next)",
                next > here,
            )
        }
    }

    // ─── Even steps, bounded Maximum, below primary text ────────────────────
    // Hand-figures over CharcoalGray (36), composited = a*fg + (1-a)*36:
    //   secondary  0:129.6  1:149.88  2:171.72  3:192.75  4:213.65  (steps 20.3/21.8/21.0/20.9)
    //   tertiary   0:114.0  1:135.84  2:156.12  3:178.12  4:199.02  (steps 21.8/20.3/22.0/20.9)
    //   quaternary 0: 98.4  1:118.68  2:140.52  3:161.40  4:182.30  (steps 20.3/21.8/20.9/20.9)

    /**
     * TA1 (what tested): for each of secondary/tertiary/quaternary, the
     *   composited step between adjacent stops over CharcoalGray is 21 ± 2
     *   grey levels (hand steps 20.3–22.0, table above).
     *
     * TA2 (user-observable): each slider notch is a similar, perceptible
     *   lift — no notch that does nearly nothing next to one that jumps.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (even ~21-level steps per stop).
     */
    @Test
    fun `every tier steps evenly, about 21 grey levels per stop, on CharcoalGray`() {
        for ((name, pick) in tiers) {
            for (level in 0..3) {
                val step = compositedAt(level + 1, pick) - compositedAt(level, pick)
                assertEquals("$name step $level->${level + 1} must be about 21 grey levels", 21.0, step, 2.0)
            }
        }
    }

    /**
     * TA1 (what tested): at stop 4 each of secondary/tertiary/quaternary
     *   composites over CharcoalGray strictly below opaque SoftWhite (245)
     *   (hand-figures 213.65 / 199.02 / 182.30).
     *
     * TA2 (user-observable): even at Maximum, the dim tiers stay visibly
     *   below primary text, so the screen's hierarchy survives the lift.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (every tier composites below primary text).
     */
    @Test
    fun `stop 4 every tier composites strictly below SoftWhite primary text on CharcoalGray`() {
        val primary = SoftWhite.red * 255.0 // 245
        for ((name, pick) in tiers) {
            val max = compositedAt(4, pick)
            assertTrue("$name@4 ($max) must composite strictly below primary text SoftWhite ($primary)", max < primary)
        }
    }

    /**
     * TA1 (what tested): for each of secondary/tertiary/quaternary, the
     *   composited lift from stop 0 to stop 4 over CharcoalGray is 84 ± 2
     *   grey levels — 1.35 × the old ladder's 62.4 (0.40 × (192 − 36)).
     *
     * TA2 (user-observable): the slider's Maximum is about 35% brighter
     *   above Standard than the old Maximum was — the requested "+35%".
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (Maximum raised to 1.35× the prior lift).
     */
    @Test
    fun `Maximum lift above Standard is 1point35 times the old 62point4, within 2 grey levels of 84`() {
        // Old ladder secondary 0.60 -> 1.00 over DimWhite: 0.40 * (192 - 36) = 62.4. 1.35 * 62.4 = 84.2.
        for ((name, pick) in tiers) {
            val lift = compositedAt(4, pick) - compositedAt(0, pick)
            assertEquals("$name Maximum lift above Standard must be about 84 grey levels", 84.0, lift, 2.0)
        }
    }

    // ─── INV-5b — between-tier separation at every stop (composited) ────────

    @Test
    fun `secondary exceeds tertiary exceeds quaternary composited on CharcoalGray at every stop 0 through 4`() {
        for (level in 0..4) {
            val sec = compositedAt(level, tiers[0].second)
            val ter = compositedAt(level, tiers[1].second)
            val qua = compositedAt(level, tiers[2].second)
            assertTrue("level $level: secondary ($sec) must exceed tertiary ($ter)", sec > ter)
            assertTrue("level $level: tertiary ($ter) must exceed quaternary ($qua)", ter > qua)
        }
    }

    // ─── INV-4 — composite AA on the binding host, CharcoalGray ─────────────

    /**
     * WCAG contrast helper, reproducing campaign §11's method verbatim:
     * straight alpha blend of the shipped foreground over a host, in gamma-encoded sRGB
     * (`out = α·fg + (1−α)·bg` on raw 0–255 — what Compose/Skia renders),
     * then linearize per-channel and take the WCAG relative-luminance ratio.
     * The shipped foregrounds (DimWhite, SoftWhite) and the hosts are neutral greys
     * (R == G == B), so per-channel blending collapses to a single scalar.
     */
    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun contrastRatioOnHost(fg: Color, hostChannel: Int): Double {
        val textLum = srgbToLinear(composited(fg, hostChannel) / 255.0)
        val hostLum = srgbToLinear(hostChannel / 255.0)
        val lighter = maxOf(textLum, hostLum)
        val darker = minOf(textLum, hostLum)
        return (lighter + 0.05) / (darker + 0.05)
    }

    /** CharcoalGray, 0x242424 — the campaign's binding (worst-case, lightest) host. */
    private val charcoalGrayChannel = 0x24

    // Hand-figures (host L = lin(36/255) = 0.0176; ratio = (L_text + 0.05) / (0.0176 + 0.05)):
    //   secondary@1 = DimWhite 0.73: 0.73*192 + 0.27*36 = 149.88 -> lin(0.5877) = 0.3045 -> 0.3545/0.0676 = 5.24
    //   tertiary@2  = DimWhite 0.77: 0.77*192 + 0.23*36 = 156.12 -> lin(0.6122) = 0.3330 -> 0.3830/0.0676 = 5.66
    //   quaternary@3 = SoftWhite 0.60: 0.60*245 + 0.40*36 = 161.40 -> lin(0.6329) = 0.3584 -> 0.4084/0.0676 = 6.04
    //   (the ratios were cross-checked by script: 5.240, 5.662, 6.037; tolerance 0.05.)
    //
    // These read the SHIPPED Color (`textContrastColorsFor(level).<tier>`),
    // NOT a hardcoded α — so a regression that lowers an anchor stop below AA
    // fails here even when it still passes monotonic/tier-separation (an earlier audit:
    // e.g. TERTIARY_LADDER[2]=0.651f → ~4.49:1, would slip a literal test).

    @Test
    fun `secondary shipped anchor, level 1, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(1).secondary
        val ratio = contrastRatioOnHost(fg = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("secondary@level1 (shipped $shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("secondary@level1 shipped value must reproduce the hand-figure 5.24", 5.24, ratio, 0.05)
    }

    @Test
    fun `tertiary shipped anchor, level 2, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(2).tertiary
        val ratio = contrastRatioOnHost(fg = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("tertiary@level2 (shipped $shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("tertiary@level2 shipped value must reproduce the hand-figure 5.66", 5.66, ratio, 0.05)
    }

    @Test
    fun `quaternary shipped anchor, level 3, clears AA 4point5 to 1 on CharcoalGray`() {
        val shipped = textContrastColorsFor(3).quaternary
        val ratio = contrastRatioOnHost(fg = shipped, hostChannel = charcoalGrayChannel)
        assertTrue("quaternary@level3 (shipped $shipped) must clear 4.5:1 on CharcoalGray; got $ratio", ratio >= 4.5)
        assertEquals("quaternary@level3 shipped value must reproduce the hand-figure 6.04", 6.04, ratio, 0.05)
    }

    // ─── lead — the paired title/label tier (Ruling 3 "Lift the paired titles") ─
    //
    // Hand-figures over CharcoalGray (36), composited = a*fg + (1-a)*36, from the
    // authored LEAD_LADDER [1.00, 1.00, 1.00, 0.84, 0.93] on STOP_BASE
    // [DimWhite 192, DimWhite, DimWhite, SoftWhite 245, SoftWhite]:
    //   lead       0:192.00  1:192.00  2:192.00  3:211.56  4:230.37
    //   secondary  0:129.60  1:149.88  2:171.72  3:192.75  4:213.65   (from above)
    //   margin     0: 62.40  1: 42.12  2: 20.28  3: 18.81  4: 16.72   (lead - secondary)

    private val leadHandFigures = doubleArrayOf(192.00, 192.00, 192.00, 211.56, 230.37)

    /**
     * TA1 (what tested): `VoxTextContrastColors.Standard.lead` is exactly the
     *   opaque `DimWhite` Color (packed-value equality, alpha 1.0).
     *
     * TA2 (user-observable): at Standard (the default level), every title/label
     *   rewired to `lead` must render byte-identical to the opaque `DimWhite` it
     *   replaced — a user who never touches Text Contrast sees no change.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (Text Contrast carrier: Standard byte-identical to the literals replaced).
     */
    @Test
    fun `Standard lead is opaque DimWhite exactly`() {
        assertEquals(DimWhite, VoxTextContrastColors.Standard.lead)
        assertEquals("Standard.lead must be fully opaque", 1.0f, VoxTextContrastColors.Standard.lead.alpha)
    }

    /**
     * TA1 (what tested): the shipped `lead` Color at each stop 0..4,
     *   composited over CharcoalGray (36), matches the hand-figures
     *   192 / 192 / 192 / 211.56 / 230.37 (±2 grey levels).
     *
     * TA2 (user-observable): titles hold their familiar brightness through
     *   stop 2 and visibly lift at the top two stops (~212, ~230) — the
     *   "raise the maximum" ask applied to the paired titles.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (lead ladder 1.00/1.00/1.00/0.84/0.93 on STOP_BASE).
     */
    @Test
    fun `lead composited on CharcoalGray matches the hand-figures at every stop`() {
        for (level in 0..4) {
            assertEquals(
                "lead@$level composited grey must be about ${leadHandFigures[level]}",
                leadHandFigures[level], compositedAt(level) { it.lead }, 2.0,
            )
        }
    }

    /**
     * TA1 (what tested): at every stop 0..4 the shipped `lead` composite over
     *   CharcoalGray strictly exceeds the shipped `secondary` composite
     *   (hand margins 62.4 / 42.1 / 20.3 / 18.8 / 16.7).
     *
     * TA2 (user-observable): a title is never overtaken by — or drawn dimmer
     *   than — the secondary text beneath it at any slider position; the
     *   title/body hierarchy holds as the user raises contrast.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (lead stays at or above its paired secondary at every stop).
     */
    @Test
    fun `lead composite exceeds secondary composite at every stop 0 through 4`() {
        for (level in 0..4) {
            val lead = compositedAt(level) { it.lead }
            val sec = compositedAt(level) { it.secondary }
            assertTrue("level $level: lead ($lead) must exceed secondary ($sec)", lead > sec)
        }
    }

    /**
     * TA1 (what tested): the shipped `lead` composite at stop 4 is strictly
     *   below opaque SoftWhite (245) — hand-figure 230.37.
     *
     * TA2 (user-observable): even at Maximum a lifted title stays visibly
     *   distinct from primary (SoftWhite) text, so the screen's top tier keeps
     *   its emphasis.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (every tier, lead included, composites below primary text).
     */
    @Test
    fun `lead at stop 4 composites strictly below opaque SoftWhite primary text`() {
        val leadMax = compositedAt(4) { it.lead }
        assertTrue("lead@4 ($leadMax) must composite strictly below SoftWhite (245)", leadMax < 245.0)
    }

    /**
     * TA1 (what tested): the shipped `lead` composite over CharcoalGray never
     *   decreases from one stop to the next (0..4) — flat through stop 2, then
     *   rising, despite raw alpha dipping 1.00 → 0.84 at the base switch.
     *
     * TA2 (user-observable): moving the slider up never makes a title dimmer;
     *   a decrease would read as the control working backwards.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (composited brightness monotonic across the ladder).
     */
    @Test
    fun `lead composite is non-decreasing across all five stops`() {
        for (level in 0..3) {
            val here = compositedAt(level) { it.lead }
            val next = compositedAt(level + 1) { it.lead }
            assertTrue("lead composite must not decrease from level $level ($here) to ${level + 1} ($next)", next >= here)
        }
    }

    @Test
    fun `Standard, level 0, is exempt and permitted to fail AA on CharcoalGray, D3`() {
        // D3: Standard is byte-identical to current appearance and is
        // explicitly permitted below AA (artisan identity) — this is a
        // documenting negative control, not a regression pin.
        val ratio = contrastRatioOnHost(fg = DimWhite.copy(alpha = 0.60f), hostChannel = charcoalGrayChannel)
        assertTrue(
            "documenting control: secondary@Standard is BELOW AA on CharcoalGray by design (D3); " +
                "got $ratio, which should be < 4.5",
            ratio < 4.5,
        )
    }
}
