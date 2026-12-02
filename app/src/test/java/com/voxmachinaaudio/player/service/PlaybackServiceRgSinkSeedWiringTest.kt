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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for the `PlaybackService.onCreate` RgSink
 * boot-seed ORDERING — Rite of the Steadfast Sink, INV-4 (Law XXVI
 * producer-attestation).
 *
 * **Why a source-text test.** The full behavioral boundary
 * (`onCreate` seed → `dispatchHvcSetCurLocked`'s `rgSinkFlow.value` read →
 * `SET_CUR`) requires a live USB-DAC attach that a JVM/Robolectric unit test
 * cannot drive. The store round-trip is proven behaviorally in
 * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStoreTest],
 * and the gain-inertness of every reachable state in that same suite's residual
 * test; what remains — and is the ACTUAL crux the gate-close Scrutator called
 * out — is the ORDERING invariant: the seed must land after the engine exists
 * and before anything that can dispatch a `SET_CUR` reads the pre-seed value.
 * That ordering is a source-position fact, pinned here so a later edit that
 * moves the seed (e.g. below `refreshDevice()`) fails loudly.
 *
 * Verified by both Logis and Scrutator at gate close as holding in the built
 * code; this test is the regression guard the campaign's own §7 Law-XIV
 * obligation demanded and the first build omitted.
 */
class PlaybackServiceRgSinkSeedWiringTest {

    private val sourceFile = File("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")

    private val normalizedSource: String by lazy {
        assertTrue(
            "PlaybackService.kt not found at expected relative path (test working directory is module root)",
            sourceFile.exists(),
        )
        sourceFile.readText().replace(Regex("\\s+"), " ")
    }

    /**
     * Non-comment code lines only — the ordering assertion must compare
     * STATEMENT positions, not comment mentions. Both this rite's seed comment
     * and a pre-existing comment reference `engine.refreshDevice()` textually
     * ABOVE the actual call site, so a whitespace-collapsed `indexOf` would
     * match the comment and invert the ordering. Filtering lines whose trimmed
     * form begins with a comment marker leaves only real statements.
     */
    private val codeLines: List<String> by lazy {
        assertTrue("PlaybackService.kt not found", sourceFile.exists())
        sourceFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }
    }

    private fun firstCodeLineIndexContaining(needle: String): Int =
        codeLines.indexOfFirst { it.contains(needle) }

    @Test
    fun `onCreate seeds rgSink via the one-shot reader`() {
        assertTrue(
            "PlaybackService.onCreate must read the persisted sink via readRgSinkOnce",
            normalizedSource.contains("readRgSinkOnce(applicationContext)"),
        )
        assertTrue(
            "PlaybackService.onCreate must apply the persisted sink via engine.setRgSink",
            normalizedSource.contains("engine.setRgSink(persistedRgSink)"),
        )
    }

    @Test
    fun `the rgSink seed lands AFTER the normalizationSource seed and BEFORE the first refreshDevice call`() {
        // Compare STATEMENT line positions (comment mentions filtered out).
        val rgSeedLine = firstCodeLineIndexContaining("engine.setRgSink(persistedRgSink)")
        val normSeedLine = firstCodeLineIndexContaining("readNormalizationSourceOnce(applicationContext)")
        val refreshLine = firstCodeLineIndexContaining("engine.refreshDevice()")

        assertTrue("rgSink seed statement not found", rgSeedLine >= 0)
        assertTrue("normalizationSource seed statement not found", normSeedLine >= 0)
        assertTrue("engine.refreshDevice() call statement not found", refreshLine >= 0)

        // After the sibling normalizationSource seed → therefore after engine
        // construction (the sibling seed already follows it), so the (sink,
        // source) pair is applied in the same synchronous window.
        assertTrue(
            "the rgSink seed must be sited AFTER the normalizationSource seed (same synchronous boot window) — " +
                "rgSeedLine=$rgSeedLine normSeedLine=$normSeedLine",
            rgSeedLine > normSeedLine,
        )
        // Before the first real engine.refreshDevice() call — the only onCreate
        // path that can trigger a first USB attach / first HVC SET_CUR — so the
        // direct rgSinkFlow.value read at dispatch time observes the seeded value.
        assertTrue(
            "the rgSink seed MUST land before the first engine.refreshDevice() call — else the first SET_CUR " +
                "could read the pre-seed DIGITAL default (INV-4 / Law XXVI producer-attestation) — " +
                "rgSeedLine=$rgSeedLine refreshLine=$refreshLine",
            rgSeedLine < refreshLine,
        )
    }
}
