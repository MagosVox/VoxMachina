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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [HvcStepGranularity] — the Rite of the Measured Step G1
 * projection math. No Android types, no mock framework; the object is a pure function
 * over [HvcVolumeRange].
 *
 * The two Forge World counterexamples are pinned as named regression guards:
 * - `defaultN can exceed nMax on a narrow range` → INV-9 (default reachable).
 * - `panel maxVolume degenerates to 1 while nMax > 1` → INV-10 (panel non-degenerate).
 */
class HvcStepGranularityTest {

    private fun range(usableMinDb: Float, maxDb: Float, resDb: Float) =
        HvcVolumeRange(usableMinDb = usableMinDb, maxDb = maxDb, resDb = resDb)

    // =========================================================================
    // defaultN — preserves the ~1.2 dB feel, per DAC
    // =========================================================================

    @Test
    fun `defaultN targets the multiple of resDb closest to 1_2 dB`() {
        // resDb 1.0 → round(1.2) = 1
        assertEquals(1, HvcStepGranularity.defaultN(range(-60f, 0f, 1.0f)))
        // resDb 0.5 → round(2.4) = 2  (effective 1.0 dB)
        assertEquals(2, HvcStepGranularity.defaultN(range(-60f, 0f, 0.5f)))
        // resDb 0.25 → round(4.8) = 5 (effective 1.25 dB)
        assertEquals(5, HvcStepGranularity.defaultN(range(-60f, 0f, 0.25f)))
        // resDb 0.05 → round(24.0) = 24
        assertEquals(24, HvcStepGranularity.defaultN(range(-127f, 0f, 0.05f)))
    }

    @Test
    fun `defaultN floors at 1 on coarse DACs — dead-band abolished (INV-3)`() {
        // resDb 3.0 → round(0.4) = 0 → max(1, 0) = 1. A coarse DAC that TODAY rounds to a
        // 0 dB/press dead-band gets a live 1-native-step rocker.
        assertEquals(1, HvcStepGranularity.defaultN(range(-30f, 0f, 3.0f)))
        // resDb exactly 2.4 → round(0.5) ties-to-even = 0 → max(1, 0) = 1.
        assertEquals(1, HvcStepGranularity.defaultN(range(-24f, 0f, 2.4f)))
    }

    // =========================================================================
    // INV-9 — defaultN is always a reachable slider position (Forge World [P1])
    // =========================================================================

    @Test
    fun `defaultN never exceeds nMax — the narrow-range counterexample`() {
        // Forge World correctness counterexample: resDb=0.34, span=0.75.
        //   raw round(1.2/0.34) = round(3.53) = 4
        //   nMax = min(floor(0.75/0.34)=2, ceil(6/0.34)=18) = 2   (slider NOT collapsed)
        //   defaultN must clamp to nMax = 2, not sit at 4 (off the [1..2] slider).
        val r = range(-0.75f, 0f, 0.34f)
        assertEquals(2, HvcStepGranularity.nMax(r))
        assertEquals(2, HvcStepGranularity.defaultN(r))
        assertFalse("slider must not be collapsed for this case", HvcStepGranularity.collapsed(r))
    }

    @Test
    fun `defaultN in 1_nMax across a broad resDb and span spread (INV-9)`() {
        val resDbs = listOf(0.05f, 0.1f, 0.25f, 0.34f, 0.5f, 0.7f, 1.0f, 1.5f, 2.4f, 3.0f, 6.0f)
        val spans = listOf(0.5f, 0.75f, 1.0f, 1.6f, 6.0f, 24f, 60f, 127f)
        for (res in resDbs) {
            for (span in spans) {
                if (span < res) continue // degenerate: no usable step, not a real DAC range
                val r = range(-span, 0f, res)
                val n = HvcStepGranularity.defaultN(r)
                val max = HvcStepGranularity.nMax(r)
                assertTrue(
                    "defaultN=$n out of [1,$max] for resDb=$res span=$span",
                    n in 1..max,
                )
            }
        }
    }

    // =========================================================================
    // nMax — bounded by both the span and the coarse cap
    // =========================================================================

    @Test
    fun `nMax bounded by coarse cap on wide fine DACs`() {
        // span 127, resDb 0.5 → byRange floor(254)=254, byCap ceil(6/0.5)=12 → nMax 12
        assertEquals(12, HvcStepGranularity.nMax(range(-127f, 0f, 0.5f)))
    }

    @Test
    fun `nMax bounded by span on narrow DACs`() {
        // span 1.6, resDb 0.5 → byRange floor(3.2)=3, byCap 12 → nMax 3
        assertEquals(3, HvcStepGranularity.nMax(range(-1.6f, 0f, 0.5f)))
    }

    @Test
    fun `collapsed when only one realizable step`() {
        // span 0.7, resDb 0.5 → byRange floor(1.4)=1 → nMax 1 → collapsed
        val r = range(-0.7f, 0f, 0.5f)
        assertEquals(1, HvcStepGranularity.nMax(r))
        assertTrue(HvcStepGranularity.collapsed(r))
    }

    // =========================================================================
    // INV-10 — panel maxVolume never degenerates to a single notch (Forge World [P2])
    // =========================================================================

    @Test
    fun `panel maxVolume floors at 2 even when raw round is 1`() {
        // Forge World correctness counterexample: span=1.5, resDb=0.5, N=3.
        //   raw round(1.5 / (3*0.5)) = round(1.0) = 1  →  a one-notch dead panel.
        //   nMax = min(floor(3)=3, ceil(12)=12) = 3 → NOT collapsed, so the slider is shown
        //   and the user CAN pick N=3; the panel floor must save it.
        val r = range(-1.5f, 0f, 0.5f)
        assertEquals(3, HvcStepGranularity.nMax(r))
        assertFalse(HvcStepGranularity.collapsed(r))
        assertEquals(2, HvcStepGranularity.panelMaxVolume(r, 3))
    }

    @Test
    fun `panel maxVolume tracks step count at the default granularity`() {
        // span 60, resDb 0.5, N=2 → round(60 / 1.0) = 60 notches.
        assertEquals(60, HvcStepGranularity.panelMaxVolume(range(-60f, 0f, 0.5f), 2))
    }

    // =========================================================================
    // Projection alignment (Forge World C) — panel index co-anchored with resDb grid
    // =========================================================================

    @Test
    fun `panelCurrentVolume projects on-grid dB to the N-sub-grid index`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 2 // step = 1.0 dB; max = 60 notches
        // usableMinDb → index 0
        assertEquals(0, HvcStepGranularity.panelCurrentVolume(-60f, r, n))
        // maxDb → index 60
        assertEquals(60, HvcStepGranularity.panelCurrentVolume(0f, r, n))
        // -6 dB is on the resDb grid; index = round(54/1.0) = 54
        assertEquals(54, HvcStepGranularity.panelCurrentVolume(-6f, r, n))
    }

    @Test
    fun `stepIndexToDb is the exact inverse at on-grid indices`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 2
        for (idx in listOf(0, 1, 30, 59, 60)) {
            val db = HvcStepGranularity.stepIndexToDb(idx, r, n)
            assertEquals(idx, HvcStepGranularity.panelCurrentVolume(db, r, n))
        }
    }

    @Test
    fun `stepIndexToDb lands on a native resDb node — clampAndSnap is a no-op`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 3 // step 1.5 dB
        val db = HvcStepGranularity.stepIndexToDb(10, r, n) // -60 + 10*1.5 = -45
        assertEquals(-45f, db, 1e-4f)
        // Feeding it through the native snap must return it unchanged.
        assertEquals(db, HvcRangeClamp.clampAndSnap(db, r), 1e-4f)
    }

    // =========================================================================
    // stepDb — the rocker delta
    // =========================================================================

    @Test
    fun `stepDb is N times the native quantum`() {
        val r = range(-60f, 0f, 0.5f)
        assertEquals(0.5f, HvcStepGranularity.stepDb(r, 1), 1e-6f)
        assertEquals(1.5f, HvcStepGranularity.stepDb(r, 3), 1e-6f)
    }

    @Test
    fun `rocker delta re-snapped through clampAndSnap does not double-quantize (Forge World D)`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 3
        // Start on-grid, step up by N*resDb, confirm the snap returns exactly the stepped value.
        var db = -30f // on the 0.5 grid
        repeat(5) {
            val stepped = db + HvcStepGranularity.stepDb(r, n)
            val snapped = HvcRangeClamp.clampAndSnap(stepped, r)
            assertEquals(stepped, snapped, 1e-4f)
            db = snapped
        }
    }

    // =========================================================================
    // resolveN — persisted preference over default, null-range behavior
    // =========================================================================

    @Test
    fun `resolveN uses defaultN when nothing persisted`() {
        val r = range(-60f, 0f, 0.5f)
        assertEquals(HvcStepGranularity.defaultN(r), HvcStepGranularity.resolveN(null, r))
    }

    @Test
    fun `resolveN honors a persisted value clamped to 1_nMax`() {
        val r = range(-1.6f, 0f, 0.5f) // nMax = 3
        assertEquals(3, HvcStepGranularity.resolveN(3, r))
        // A stale persisted value above the current nMax is clamped down.
        assertEquals(3, HvcStepGranularity.resolveN(9, r))
        // Below 1 clamps up.
        assertEquals(1, HvcStepGranularity.resolveN(0, r))
    }

    @Test
    fun `resolveN on null range holds the persisted value or 1`() {
        assertEquals(4, HvcStepGranularity.resolveN(4, null))
        assertEquals(1, HvcStepGranularity.resolveN(null, null))
        assertEquals(1, HvcStepGranularity.resolveN(0, null))
    }

    @Test
    fun `resolveN is idempotent on identical inputs (distinctUntilChanged contract)`() {
        val r = range(-60f, 0f, 0.5f)
        val a = HvcStepGranularity.resolveN(2, r)
        val b = HvcStepGranularity.resolveN(2, r)
        assertEquals(a, b)
    }

    // =========================================================================
    // G4 "The Floored Quantum" — nMin, the fine floor (INV-18)
    // =========================================================================

    @Test
    fun `nMin is 1 for coarse DACs at or above the fine floor`() {
        // resDb 0.5 (the fielded coarse unit) — floor does not bite.
        assertEquals(1, HvcStepGranularity.nMin(range(-60f, 0f, 0.5f)))
    }

    @Test
    fun `nMin is 1 at the exact floor boundary`() {
        // resDb == fineFloorDb exactly → ceil(0.1/0.1) = 1.
        assertEquals(1, HvcStepGranularity.nMin(range(-60f, 0f, 0.1f)))
    }

    @Test
    fun `nMin selects the first native multiple past the floor on a fine DAC`() {
        // resDb 0.0625 → ceil(0.1/0.0625) = ceil(1.6) = 2 → effective step 0.125 dB.
        // No round-number fiction: 2, not a fabricated "0.1"-targeting value.
        assertEquals(2, HvcStepGranularity.nMin(range(-60f, 0f, 0.0625f)))
    }

    @Test
    fun `nMin on an ultra-fine DAC (1_256 dB native step)`() {
        // resDb = 1/256 ≈ 0.00390625 → ceil(0.1 / (1/256)) = ceil(25.6) = 26.
        val resDb = 1f / 256f
        assertEquals(26, HvcStepGranularity.nMin(range(-60f, 0f, resDb)))
    }

    @Test
    fun `resolveN floors a persisted N=1 on an ultra-fine range up to nMin`() {
        val resDb = 1f / 256f
        val r = range(-60f, 0f, resDb)
        val floor = HvcStepGranularity.nMin(r)
        assertEquals(26, floor)
        // A pre-G4 persisted N=1 (sub-floor) resolves UP to the floor, not left at 1.
        assertEquals(floor, HvcStepGranularity.resolveN(1, r))
    }

    @Test
    fun `resolveN unchanged for coarse DACs — persisted N respected when above nMin (regression pin)`() {
        val r = range(-1.6f, 0f, 0.5f) // nMax = 3, nMin = 1 (unaffected by the floor)
        assertEquals(1, HvcStepGranularity.nMin(r))
        assertEquals(3, HvcStepGranularity.resolveN(3, r))
        assertEquals(1, HvcStepGranularity.resolveN(1, r))
        // Stale-above-nMax and below-1 clamping (pre-existing G1 behavior) both hold.
        assertEquals(3, HvcStepGranularity.resolveN(9, r))
        assertEquals(1, HvcStepGranularity.resolveN(0, r))
    }

    @Test
    fun `defaultN stays within nMin_nMax across the resDb spread including fine floors (INV-9+INV-18)`() {
        val resDbs = listOf(
            0.00390625f, 0.0625f, 0.05f, 0.1f, 0.25f, 0.34f, 0.5f, 0.7f, 1.0f, 1.5f, 2.4f, 3.0f, 6.0f,
        )
        val spans = listOf(0.5f, 0.75f, 1.0f, 1.6f, 6.0f, 24f, 60f, 127f)
        for (res in resDbs) {
            for (span in spans) {
                if (span < res) continue // degenerate: no usable step, not a real DAC range
                val r = range(-span, 0f, res)
                val n = HvcStepGranularity.defaultN(r)
                val lo = HvcStepGranularity.nMin(r)
                val hi = HvcStepGranularity.nMax(r)
                val effectiveLo = minOf(lo, hi)
                assertTrue(
                    "defaultN=$n out of [$effectiveLo,$hi] for resDb=$res span=$span",
                    n in effectiveLo..hi,
                )
            }
        }
    }

    @Test
    fun `collapsed generalizes to nMax less than or equal to nMin`() {
        // A narrow-span ultra-fine DAC: nMax pinned by span, nMin pinned by the floor,
        // and nMax ends up at or below nMin even though nMax could exceed 1 in isolation.
        val resDb = 1f / 256f // ~0.0039 dB; nMin = 26
        val r = range(-0.05f, 0f, resDb) // span 0.05 → byRange floor(0.05/0.0039)=12
        val nMax = HvcStepGranularity.nMax(r)
        val nMin = HvcStepGranularity.nMin(r)
        assertTrue("expected nMax ($nMax) <= nMin ($nMin) for this counterexample", nMax <= nMin)
        assertTrue(HvcStepGranularity.collapsed(r))
    }

    @Test
    fun `collapsed false when nMax exceeds nMin`() {
        val r = range(-60f, 0f, 0.5f) // nMax = 12 (cap-bounded), nMin = 1
        assertTrue(HvcStepGranularity.nMax(r) > HvcStepGranularity.nMin(r))
        assertFalse(HvcStepGranularity.collapsed(r))
    }

    @Test
    fun `nMin greater than nMax pathological range does not throw`() {
        // Pathologically narrow range on an ultra-fine DAC: nMin (floor-driven) exceeds
        // nMax (span-driven). resolveN and defaultN must not throw (coerceIn requires
        // lo <= hi) — both derive the lower bound as min(nMin, nMax).
        val resDb = 1f / 256f // nMin = 26
        val r = range(-0.01f, 0f, resDb) // span 0.01 → byRange floor(0.01/0.0039)=2 → nMax=2
        val nMax = HvcStepGranularity.nMax(r)
        val nMin = HvcStepGranularity.nMin(r)
        assertTrue("expected nMin ($nMin) > nMax ($nMax) for this pathological counterexample", nMin > nMax)
        assertTrue(HvcStepGranularity.collapsed(r))

        // Must not throw, and must collapse to nMax per the campaign's degenerate-ordering rule.
        assertEquals(nMax, HvcStepGranularity.defaultN(r))
        assertEquals(nMax, HvcStepGranularity.resolveN(null, r))
        assertEquals(nMax, HvcStepGranularity.resolveN(1, r))
        assertEquals(nMax, HvcStepGranularity.resolveN(999, r))
    }

    // =========================================================================
    // labelDecimals — INV-21 (G4 Logis [P1] correctness fix: the true threshold is
    // resDb < 0.1, NOT < 0.05; the label's own resolution (0.1 dB at one decimal) is
    // what collides, so the branch constant must match that resolution exactly.
    // =========================================================================

    @Test
    fun `labelDecimals is 1 for coarse and typical DACs at or above 0_1 dB`() {
        assertEquals(1, HvcStepGranularity.labelDecimals(0.5f))
        assertEquals(1, HvcStepGranularity.labelDecimals(1.0f))
    }

    @Test
    fun `labelDecimals is 1 at the exact 0_1 boundary`() {
        // resDb == 0.1 exactly is NOT below the threshold — one decimal already resolves it.
        assertEquals(1, HvcStepGranularity.labelDecimals(0.1f))
    }

    @Test
    fun `labelDecimals is 2 below 0_1 dB — the true collision boundary`() {
        assertEquals(2, HvcStepGranularity.labelDecimals(0.09f))
        assertEquals(2, HvcStepGranularity.labelDecimals(0.0625f))
        assertEquals(2, HvcStepGranularity.labelDecimals(0.06f))
        assertEquals(2, HvcStepGranularity.labelDecimals(0.04f))
    }

    /** Renders exactly the SettingsScreen label format for a given decimal count. */
    private fun formatLabel(effectiveDb: Float, decimals: Int): String =
        if (decimals == 2) "%.2f".format(effectiveDb) else "%.1f".format(effectiveDb)

    @Test
    fun `labelDecimals produces pairwise-distinct labels for adjacent N across a resDb sweep (INV-21)`() {
        // The actual property INV-21 demands: adjacent selectable choices must render
        // DIFFERENT label strings at the chosen decimal count — not just "the branch fired".
        val resDbs = listOf(0.04f, 0.06f, 0.0625f, 0.09f, 0.1f, 0.5f)
        for (resDb in resDbs) {
            val decimals = HvcStepGranularity.labelDecimals(resDb)
            // Exercise a run of adjacent N's (1..20, comfortably spanning nMax for these
            // resDb values under the default coarse cap) and assert every consecutive pair
            // renders distinct label text.
            val labels = (1..20).map { n -> formatLabel(n * resDb, decimals) }
            for (i in 0 until labels.size - 1) {
                assertTrue(
                    "resDb=$resDb decimals=$decimals: N=${i + 1} (\"${labels[i]}\") and " +
                        "N=${i + 2} (\"${labels[i + 1]}\") must render distinct labels",
                    labels[i] != labels[i + 1],
                )
            }
        }
    }

    @Test
    fun `one-decimal formatting at resDb below 0_1 would have collided — regression proof for the P1 fix`() {
        // Concrete counterexample from the Logis finding: resDb=0.06, N=3 vs N=4 collide at
        // one decimal ("0.2" both) but are distinct at two ("0.18" vs "0.24"). Confirms the
        // fix is necessary, not merely sufficient.
        val resDb = 0.06f
        val oneDecimalN3 = formatLabel(3 * resDb, 1)
        val oneDecimalN4 = formatLabel(4 * resDb, 1)
        assertEquals("0.2", oneDecimalN3)
        assertEquals("0.2", oneDecimalN4)
        assertEquals(oneDecimalN3, oneDecimalN4) // the collision the P1 fix corrects

        val decimals = HvcStepGranularity.labelDecimals(resDb)
        assertEquals(2, decimals)
        val fixedN3 = formatLabel(3 * resDb, decimals)
        val fixedN4 = formatLabel(4 * resDb, decimals)
        assertTrue("expected distinct labels once labelDecimals is applied", fixedN3 != fixedN4)
    }
}
