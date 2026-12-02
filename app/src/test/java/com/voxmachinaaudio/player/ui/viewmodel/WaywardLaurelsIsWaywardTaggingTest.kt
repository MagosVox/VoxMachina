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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WL-isWayward tagging contract — [evaluateLadderHours] correctly propagates the
 * [EarnedLaurel.isWayward] flag (Logis P0 — Rite of the Wayward Laurels G3 fixup).
 *
 * ## Invariant
 *
 * [evaluateLadderHours] accepts an [isWayward] parameter. When `true` the resulting
 * [EarnedLaurel] must carry `isWayward = true`; when `false` (the default, used for
 * all covenant ladders) the flag must remain `false`. This determines whether the
 * Sanctum screen renders the laurel under the wayward rail or the covenant rail.
 *
 * ## Approach
 *
 * [evaluateLadderHours] is declared `internal` (widened from `private` to enable this
 * test — see the KDoc on the function). The test is in the same module package
 * (`ui.viewmodel`) so `internal` visibility is accessible without reflection.
 *
 * The test drives [LaurelCatalog.hereticalListenerHours] (H-L1) above its first
 * threshold (5h = 18 000 000 ms) to guarantee a rank is returned; then checks
 * the [EarnedLaurel.isWayward] flag on the resulting entry.
 *
 * A covenant ladder ([LaurelCatalog.bitPerfectPath]) driven above its threshold
 * with the default `isWayward = false` asserts the inverse — confirming the flag
 * does not bleed between evaluations.
 *
 * Pure JVM — no Robolectric. Origin: campaign §IV WL-isWayward, G3 fixup.
 */
class WaywardLaurelsIsWaywardTaggingTest {

    // ── H-L1: heretical listener hours ladder ──────────────────────────────────────────

    /**
     * Wayward ladder drive with `isWayward = true` → [EarnedLaurel.isWayward] is true.
     *
     * Drives [LaurelCatalog.hereticalListenerHours] above the 5h (Errant-First) threshold.
     */
    @Test
    fun `evaluateLadderHours with isWayward=true tags EarnedLaurel isWayward true`() {
        val earned = mutableListOf<EarnedLaurel>()
        // Errant-First threshold = 5h → 18_000_000 ms; drive above.
        val aboveThresholdMs = 20_000_000L // 5.55h

        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.hereticalListenerHours,
            rawMs = aboveThresholdMs,
            isWayward = true,
        )

        assertEquals(
            "One EarnedLaurel must be appended when rawMs is above the first threshold",
            1,
            earned.size,
        )
        assertTrue(
            "EarnedLaurel.isWayward must be true when evaluateLadderHours is driven with isWayward=true",
            earned[0].isWayward,
        )
    }

    /**
     * Wayward ladder drive with default `isWayward = false` → [EarnedLaurel.isWayward] is false.
     *
     * Confirms the flag default is false and does not bleed from a prior wayward call.
     */
    @Test
    fun `evaluateLadderHours with default isWayward=false tags EarnedLaurel isWayward false`() {
        val earned = mutableListOf<EarnedLaurel>()
        // Drive hereticalListenerHours above Errant-First (5h) with isWayward defaulting to false.
        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.hereticalListenerHours,
            rawMs = 20_000_000L,
            // isWayward defaults to false
        )

        assertEquals("One EarnedLaurel must be appended", 1, earned.size)
        assertFalse(
            "EarnedLaurel.isWayward must be false when evaluateLadderHours is driven without isWayward=true",
            earned[0].isWayward,
        )
    }

    // ── Covenant ladder: isWayward must remain false ───────────────────────────────────

    /**
     * Covenant ladder [LaurelCatalog.bitPerfectPath] driven above threshold with default
     * `isWayward = false` → [EarnedLaurel.isWayward] is false.
     *
     * Confirms that covenant evaluations never spuriously tag as wayward.
     */
    @Test
    fun `covenant ladder evaluateLadderHours produces EarnedLaurel with isWayward false`() {
        val earned = mutableListOf<EarnedLaurel>()
        // bitPerfectPath first threshold = 5h → same ms floor as heretical.
        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.bitPerfectPath,
            rawMs = 20_000_000L,
        )

        assertEquals("One EarnedLaurel must be appended", 1, earned.size)
        assertFalse(
            "EarnedLaurel.isWayward must be false for covenant ladder evaluations",
            earned[0].isWayward,
        )
    }

    /**
     * Below-threshold input produces no EarnedLaurel — early return guard.
     *
     * When [rawMs] is below the first rank threshold, the helper returns without appending.
     * This confirms `isWayward` tag concerns only apply to above-threshold outcomes.
     */
    @Test
    fun `evaluateLadderHours below first threshold appends no EarnedLaurel`() {
        val earned = mutableListOf<EarnedLaurel>()
        // Errant-First threshold = 5h → 18_000_000 ms; drive below.
        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.hereticalListenerHours,
            rawMs = 1_000L, // well below any threshold
            isWayward = true,
        )

        assertEquals(
            "No EarnedLaurel must be appended when rawMs is below the first rank threshold",
            0,
            earned.size,
        )
    }

    // ── Forsworn color fix — classSortKey 11 → LaurelColor.Heretical ──────────────────

    /**
     * Forsworn-class (classSortKey == 11) laurel resolves to [LaurelColor.Heretical] (rust-red).
     *
     * Seam: [evaluateLadderHours] → `rank.classSortKey.toLaurelColor()` → [EarnedLaurel.color].
     * Drives [LaurelCatalog.hereticalListenerHours] at 431h — above Forsworn-First (430h, index 6)
     * and below Anchorite-First (1000h, index 9) — so the returned rank carries
     * [LaurelCatalog.CLASS_FORSWORN] (== 11).
     *
     * This is the proof test mandated by the Forsworn color fix (classSortKey 11 was
     * previously resolving to [LaurelColor.HereticalAubergine] instead of
     * [LaurelColor.Heretical]).
     */
    @Test
    fun `Forsworn-class rank resolves to LaurelColor Heretical rust-red`() {
        val earned = mutableListOf<EarnedLaurel>()
        // Forsworn-First threshold = 430h = 430 * 3_600_000 ms = 1_548_000_000 ms.
        // Drive at 431h to land in Forsworn tier, below Anchorite-First at 1000h.
        val forswornMs = 431L * 3_600_000L

        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.hereticalListenerHours,
            rawMs = forswornMs,
            isWayward = true,
        )

        assertEquals("One EarnedLaurel must be appended at the Forsworn threshold", 1, earned.size)
        assertEquals(
            "Forsworn-class (classSortKey == 11) must resolve to LaurelColor.Heretical (rust-red)",
            LaurelColor.Heretical,
            earned[0].color,
        )
    }

    /**
     * Guard: Anchorite-class (classSortKey == 10) resolves to [LaurelColor.HereticalAubergine].
     *
     * Drives [LaurelCatalog.hereticalListenerHours] at 1001h — above Anchorite-First (1000h,
     * index 9). Confirms Anchorite did NOT regress to rust-red when the Forsworn fix landed.
     */
    @Test
    fun `Anchorite-class rank resolves to LaurelColor HereticalAubergine`() {
        val earned = mutableListOf<EarnedLaurel>()
        // Anchorite-First threshold = 1000h = 1_000 * 3_600_000 ms = 3_600_000_000 ms.
        // Drive at 1001h to land in Anchorite tier.
        val anchoritems = 1_001L * 3_600_000L

        evaluateLadderHours(
            earned = earned,
            axis = LaurelCatalog.hereticalListenerHours,
            rawMs = anchoritems,
            isWayward = true,
        )

        assertEquals("One EarnedLaurel must be appended at the Anchorite threshold", 1, earned.size)
        assertEquals(
            "Anchorite-class (classSortKey == 10) must resolve to LaurelColor.HereticalAubergine",
            LaurelColor.HereticalAubergine,
            earned[0].color,
        )
    }
}
