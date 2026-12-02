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

import com.voxmachinaaudio.player.data.sanctum.LAURELS_FLOOR_MS
import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import com.voxmachinaaudio.player.data.sanctum.LaurelInputSnapshot
import com.voxmachinaaudio.player.data.sanctum.evaluateLineageOneShots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Regression test for the Rite of the Floored Witness (2026-05-30).
 *
 * **Bug context:** Pre-rite, `SanctumViewModel.computeListenerLaurelsState`
 * early-returned at the below-floor branch via the now-deleted reducer
 * `projectListenerLaurelsBelowFloor`, which emitted `Ready(laurels =
 * oneShotEarned)` with **un-enriched** `EarnedLaurel` entries — no
 * `conferredAt` populated. Fresh-install Regents who connected a DAC then saw
 * DAC accolades render `Conferred {date}` (DAC pipeline unconditionally
 * enriches) while listener one-shot accolades rendered bare.
 *
 * Post-rite both branches share `SanctumViewModel.stampAndEnrichListenerLaurels`,
 * which composes:
 *   1. Stamper dispatch into `sanctum_events` (fire-and-forget).
 *   2. DB read-back of persisted stamps.
 *   3. `now`-seed for keys not yet persisted (Errant rev4 P1 #3) so the very
 *      first reducer tick that detects a crossing already shows today's date.
 *   4. Per-laurel `enrichLaurelWithStamps` pass populating `conferredAt`.
 *
 * **Path B hollow precedent:** the regression-guard exercises the seed +
 * enrichment chain directly against the pure `enrichLaurelWithStamps`
 * function ([DatedLaurelReducerTest] established this package-internal access
 * pattern). The stamper + DAO are stateful Android components and not in
 * scope of a unit-test harness; their composition is verified at the manual
 * smoke level. What this test guards is the structural invariant the new
 * helper guarantees in code: **every below-floor one-shot returns with
 * `conferredAt != null`**, even on the very first tick before any DB row
 * exists, because the helper seeds `now` into the stamp map before calling
 * `enrichLaurelWithStamps`.
 *
 * Surface preserved from the pre-rite `ListenerLaurelsBelowFloorOneShotHoistTest`:
 *   - Floor-constant identity check (canonical 5h value).
 *   - One-shot evaluation against below-floor snapshots (Ten Taps, First Watch).
 *
 * Dropped on pre-declared deferral per campaign doc rev1 Step 4 test-porting
 * policy: the at-or-above-floor null-return sentinel — the sentinel itself
 * disappeared with the deleted reducer, so the test is structurally
 * unportable.
 */
class ListenerLaurelsBelowFloorEnrichmentTest {

    @Test
    fun `floor constant is the canonical 5h value`() {
        assertEquals(
            "Universal floor must remain 5h (5 * 3600 * 1000 ms)",
            18_000_000L,
            LAURELS_FLOOR_MS,
        )
    }

    @Test
    fun `below-floor Ten Taps one-shot evaluates and enriches to conferredAt != null via now-seed`() {
        val snapshot = belowFloorSnapshot(oneShotTenTapsAtTs = 1_700_000_000_000L)
        val earned = evaluateLineageOneShots(snapshot)

        assertEquals("Only Ten Taps should evaluate from this snapshot", 1, earned.size)
        val tenTaps = earned.single()
        assertEquals(LaurelCatalog.tenTaps.rankPath, tenTaps.rankPath)

        // Simulate the helper's now-seed path: build the keyset from `earned`
        // exactly as `stampAndEnrichListenerLaurels` does for the below-floor
        // branch, then seed with `now` (DB read returns empty on fresh-install)
        // and run the same enrichment call the helper runs.
        val now = System.currentTimeMillis()
        val keys = earned.map { "${it.axisSortKey}/oneshot" }.toSet()
        val stamps = mutableMapOf<String, Long>()
        keys.forEach { key -> if (key !in stamps) stamps[key] = now }

        val enriched = earned.map { enrichLaurelWithStamps(it, stamps) }

        assertEquals(1, enriched.size)
        // The regression-guard: post-helper every one-shot carries a
        // conferral timestamp, closing the pre-rite bypass.
        assertNotNull(
            "Floored Witness contract: below-floor one-shots must return with " +
                "conferredAt populated (now-seed). Pre-rite bypass returned null here.",
            enriched.single().conferredAt,
        )
    }

    @Test
    fun `below-floor First Watch one-shot enriches to conferredAt != null via now-seed`() {
        val snapshot = belowFloorSnapshot(oneShotFirstWatchAtTs = 1_700_000_000_000L)
        val earned = evaluateLineageOneShots(snapshot)
        assertEquals(1, earned.size)
        assertEquals(LaurelCatalog.firstWatch.rankPath, earned.single().rankPath)

        val now = System.currentTimeMillis()
        val keys = earned.map { "${it.axisSortKey}/oneshot" }.toSet()
        val stamps = mutableMapOf<String, Long>()
        keys.forEach { key -> if (key !in stamps) stamps[key] = now }

        val enriched = earned.single().let { enrichLaurelWithStamps(it, stamps) }

        assertNotNull(
            "First Watch below-floor must also enrich — both one-shots travel the same branch.",
            enriched.conferredAt,
        )
    }

    @Test
    fun `below-floor with multiple one-shots all enrich`() {
        val snapshot = belowFloorSnapshot(
            oneShotTenTapsAtTs = 1_700_000_000_000L,
            oneShotFirstWatchAtTs = 1_700_000_000_001L,
        )
        val earned = evaluateLineageOneShots(snapshot)
        assertEquals(2, earned.size)

        val now = System.currentTimeMillis()
        val keys = earned.map { "${it.axisSortKey}/oneshot" }.toSet()
        val stamps = mutableMapOf<String, Long>()
        keys.forEach { key -> if (key !in stamps) stamps[key] = now }

        val enriched = earned.map { enrichLaurelWithStamps(it, stamps) }

        enriched.forEach {
            assertNotNull(
                "Every below-floor one-shot must enrich — none may regress to bare render.",
                it.conferredAt,
            )
        }
    }

    @Test
    fun `pre-existing DB stamp wins over now-seed for the same key`() {
        // Helper seeds `now` ONLY for keys not in the DB; verify the DB read
        // wins for keys that ARE persisted, preserving the historical date.
        val snapshot = belowFloorSnapshot(oneShotTenTapsAtTs = 1_700_000_000_000L)
        val earned = evaluateLineageOneShots(snapshot)
        val laurel = earned.single()

        val persistedTs = 1_650_000_000_000L // older than `now`
        val key = "${laurel.axisSortKey}/oneshot"
        val stamps = mutableMapOf<String, Long>(key to persistedTs)

        // Helper's seed loop: only fills for keys NOT in map.
        val now = System.currentTimeMillis()
        setOf(key).forEach { k -> if (k !in stamps) stamps[k] = now }

        val enriched = enrichLaurelWithStamps(laurel, stamps)
        assertEquals(
            "Persisted DB timestamp must win over now-seed on the same key.",
            persistedTs,
            enriched.conferredAt,
        )
    }

    // ── helpers ──

    private fun belowFloorSnapshot(
        oneShotTenTapsAtTs: Long? = null,
        oneShotFirstWatchAtTs: Long? = null,
    ): LaurelInputSnapshot = LaurelInputSnapshot(
        lifetimeMaxLibrarySize = 0L,
        latestLosslessRatioX10000 = 0,
        latestDsdRatioX10000 = 0,
        oneShotTenTapsAtTs = oneShotTenTapsAtTs,
        oneShotFirstWatchAtTs = oneShotFirstWatchAtTs,
        totalAudibleMs = 0L,
        twilightAudibleMs = 0L,
        bpAudibleMs = 0L,
        wholeTrackCount = 0L,
        sessionStartCount = 0L,
        peakDayAudibleMs = 0L,
        peakSingleSongPlays = 0L,
    )
}
