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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Held Position — G1 gate-close remediation witness (I5 discriminator-source +
 * call-site wiring).
 *
 * Source-structural test: [PlaybackViewModel.bindService] binds a concrete Android
 * [com.voxmachinaaudio.player.service.PlaybackService] (a `Service`, not an interface),
 * so driving `hasCoherenceGateZero`'s real flow end-to-end from a JVM unit test would require
 * either a Robolectric-backed fake service or subclassing the concrete `Service` — neither of
 * which any sibling `PlaybackViewModel*Test` in this package does (`PlaybackViewModelAssay*Test`
 * and `PlaybackViewModelSongsCombineIdentityTest` both test extracted pure logic/pipelines in
 * isolation, never `bindService` against a fake service). Per `Doctrine/test_attestation_charter.md`
 * and the precedent this campaign's own §Tests cites
 * ([com.voxmachinaaudio.player.ui.components.YieldingAnchorRailWiringSourceGrepTest],
 * itself citing [com.voxmachinaaudio.player.data.StilledVigilG1WiringSourceGrepTest]), this
 * witnesses the *contract* at the source level instead: it greps `PlaybackViewModel.kt` and
 * `NowPlayingScreen.kt` to pin
 *
 *  - **I5 (discriminator source).** `_hasCoherenceGateZero` is switched off
 *    `service.activePipeline` (`it !is HereticalPipeline`) — both the synchronous seed inside
 *    `bindService` and the live collector — and NOT off `pipelineDiag`/`selectedPolicy` (the
 *    async-lagging mirror the campaign doc's Juris finding rejects as a source).
 *  - **Call-site wiring.** `NowPlayingScreen.kt`'s `ElegantSlider` call site sources its
 *    `hasCoherenceGateZero` argument from `viewModel.hasCoherenceGateZero` (the
 *    `activePipeline`-derived flow), and the release predicate `shouldReleaseAnchor` gates its
 *    escape term on `hasCoherenceGateZero`.
 *
 * If a future refactor silently re-keys either source to `pipelineDiag`/`selectedPolicy`, or
 * severs the call site from `viewModel.hasCoherenceGateZero`, the flip-during-seek skew the
 * campaign doc's I5 forecloses re-opens and these greps fail loudly.
 */
class PlaybackViewModelHasCoherenceGateZeroTest {

    // ── I5 — VM discriminator source (PlaybackViewModel.kt) ────────────────────────────────

    /**
     * TA1: the synchronous seed inside `bindService` reads
     *   `service.activePipeline.value !is HereticalPipeline` — not `pipelineDiag`/`selectedPolicy`.
     * TA2: on first frame after binding (before the collector's first emission), the seekbar's
     *   escape gate already reflects the correct path — no one-frame window where a fresh bind
     *   defaults to the wrong discriminator.
     * TA3: preserves I5 — the seed and the live collector below must never disagree.
     */
    @Test
    fun seed_sources_from_activePipeline_not_diagOrPolicy() {
        assertTrue(
            "The _hasCoherenceGateZero synchronous seed in bindService must read " +
                "`service.activePipeline.value !is HereticalPipeline`.",
            Regex("""_hasCoherenceGateZero\.value\s*=\s*service\.activePipeline\.value\s*!is\s*[\s\S]{0,80}?HereticalPipeline""")
                .containsMatchIn(viewModelSource()),
        )
    }

    /**
     * TA1: the live collector inside `bindService` maps `service.activePipeline` (not
     *   `pipelineDiag`/`selectedPolicy`) to derive `_hasCoherenceGateZero`'s ongoing value.
     * TA2: after a pipeline flip, the seekbar's escape gate updates from the same flip-atomic
     *   signal the position writer uses — no divergence between what the gate sees and what
     *   the transport actually is.
     * TA3: I5 — discriminator and position writer share one source.
     */
    @Test
    fun live_collector_maps_activePipeline_to_hasCoherenceGateZero() {
        assertTrue(
            "The hasCoherenceGateZero live collector must map service.activePipeline (not " +
                "pipelineDiag/selectedPolicy) and collect into _hasCoherenceGateZero.",
            Regex("""service\.activePipeline\.map\s*\{[\s\S]{0,120}?!is\s*[\s\S]{0,80}?HereticalPipeline[\s\S]{0,120}?}\.collect\s*\{\s*_hasCoherenceGateZero\.value\s*=\s*it\s*}""")
                .containsMatchIn(viewModelSource()),
        )
    }

    /**
     * TA1: neither the seed nor the collector reads `pipelineDiag` or `selectedPolicy` when
     *   deriving `_hasCoherenceGateZero` — a coarse guard against re-keying the discriminator
     *   to the async-lagging mirror the campaign doc's Juris finding rejected.
     * TA2/TA3: same as above — the two source-lines this test pins are the ONLY lines that
     *   assign `_hasCoherenceGateZero.value`, and both must be `activePipeline`-derived.
     */
    @Test
    fun no_hasCoherenceGateZero_assignment_reads_pipelineDiagOrSelectedPolicy() {
        val assignmentLines = viewModelSource().lineSequence()
            .filter { it.contains("_hasCoherenceGateZero.value") || it.contains("_hasCoherenceGateZero.map") }
            .toList()
        assertTrue(
            "Expected the seed assignment plus the map/collect pair that derive " +
                "_hasCoherenceGateZero (found: $assignmentLines).",
            assignmentLines.size >= 2,
        )
        assignmentLines.forEach { line ->
            assertTrue(
                "A _hasCoherenceGateZero-related line must not read pipelineDiag/selectedPolicy " +
                    "as its discriminator source: `$line`",
                !line.contains("pipelineDiag") && !line.contains("selectedPolicy"),
            )
        }
    }

    // ── Call-site wiring (NowPlayingScreen.kt) ──────────────────────────────────────────────

    /**
     * TA1: the `ElegantSlider` call site passes `hasCoherenceGateZero = hasCoherenceGateZero`,
     *   where the local `hasCoherenceGateZero` is collected from `viewModel.hasCoherenceGateZero`
     *   (asserted by the next test) — never a locally-derived or literal value.
     * TA2: a future refactor cannot silently swap the call-site argument for a `pipelineDiag`-
     *   or `selectedPolicy`-derived local without this grep failing.
     * TA3: preserves the campaign's "call site sources hasCoherenceGateZero from
     *   viewModel.hasCoherenceGateZero" contract (§Tests, source-structural guard).
     */
    @Test
    fun callSite_collects_hasCoherenceGateZero_from_viewModel() {
        assertTrue(
            "NowPlayingScreen must collect `viewModel.hasCoherenceGateZero` as state.",
            screenSource().contains(
                "val hasCoherenceGateZero by viewModel.hasCoherenceGateZero.collectAsStateWithLifecycle()",
            ),
        )
        assertTrue(
            "The ElegantSlider call site must pass `hasCoherenceGateZero = hasCoherenceGateZero` " +
                "(the viewModel-collected state), not a re-derived or literal value.",
            Regex("""hasCoherenceGateZero\s*=\s*hasCoherenceGateZero,""").containsMatchIn(screenSource()),
        )
    }

    /**
     * TA1: the release predicate `shouldReleaseAnchor` gates its `progress < 0.005f` escape
     *   term on `hasCoherenceGateZero` (not an unconditional or `pipelineDiag`-keyed term).
     * TA2: on the Heretical/Penitent road (`hasCoherenceGateZero = false`), the seek-restart's
     *   transient teardown zero must NOT release the anchor early — the defect this rite cures.
     * TA3: I1/I2 — USB byte-identical, heretical transient-zero suppressed.
     */
    @Test
    fun releaseClause_gates_escape_term_on_hasCoherenceGateZero() {
        assertTrue(
            "shouldReleaseAnchor's escape term must be gated on `hasCoherenceGateZero && " +
                "progress < 0.005f` — not an unconditional or diag/policy-keyed escape.",
            screenSource().contains("(hasCoherenceGateZero && progress < 0.005f)"),
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────

    private fun viewModelSource(): String =
        readSource("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")

    private fun screenSource(): String =
        readSource("src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt")

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel not found")
    }
}
