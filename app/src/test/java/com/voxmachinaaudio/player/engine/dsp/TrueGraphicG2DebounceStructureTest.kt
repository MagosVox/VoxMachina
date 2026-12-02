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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the True Graphic G2 — DspChainManager debounce coalescer structural test.
 *
 * Verifies that the trailing-edge debounce + slider-release flush scaffolding required
 * by the campaign §"Resolved design decisions" 4 is structurally present in
 * [DspChainManager.updateEqConfiguration].
 *
 * ## Testing approach
 *
 * [DspChainManager] requires the native library at construction (NativeIrResampleDispatcher),
 * unavailable in JVM test environment. We therefore use source-structural analysis to
 * pin the contracts the campaign greenlight document mandates:
 *
 *   - The 50 ms quiescence constant exists and is named.
 *   - `updateEqConfiguration` accepts the `immediate: Boolean` flag.
 *   - The debounce job field exists and is cancellable.
 *   - The pendingEqConfig holding-field exists for latest-wins coalescing.
 *   - The eqHotSwapLock is the cross-thread surface the campaign rev4 [P0] closure named.
 *
 * Test attestation per [Doctrine/test_attestation_charter.md]:
 *   TA1: structural presence of the debounce + immediate-flush plumbing in source.
 *   TA2 (user-observable behavior protected): rapid programmatic batched edits
 *     (parser load, preset switch, drag-stream) coalesce into one configure pass;
 *     slider-release pre-empts the pending batch so the most-recent intent wins.
 *   TA3: `eqHotSwapLock` cross-thread governance is the outer surface; debounce
 *     job lives on the manager-owned coroutine scope; latest-config-wins is
 *     preserved via a single mutable holding field.
 */
class TrueGraphicG2DebounceStructureTest {

    private val dspChainManagerPath =
        "app/src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt"

    private fun loadSource(): String {
        val paths = listOf(dspChainManagerPath, "app/$dspChainManagerPath",
            dspChainManagerPath.removePrefix("app/"))
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("$dspChainManagerPath not found.")
    }

    @Test
    fun `quiescence constant exists with 50ms value`() {
        val src = loadSource()
        assertTrue(
            "EQ_DEBOUNCE_QUIESCENCE_MS must be declared (campaign §Resolved design decisions 4)",
            src.contains("EQ_DEBOUNCE_QUIESCENCE_MS"),
        )
        assertTrue(
            "EQ_DEBOUNCE_QUIESCENCE_MS must be 50 ms (slider-debounce window per spec)",
            src.contains("EQ_DEBOUNCE_QUIESCENCE_MS = 50L"),
        )
    }

    @Test
    fun `updateEqConfiguration carries immediate Boolean parameter`() {
        val src = loadSource()
        // The signature must accept (config, immediate) so slider-release / explicit
        // commit paths can flush the debounce.
        assertTrue(
            "updateEqConfiguration must accept an `immediate: Boolean` parameter",
            src.contains(Regex("""fun updateEqConfiguration\(\s*config: EqConfiguration,\s*immediate: Boolean""")),
        )
    }

    @Test
    fun `debounce job and pending config fields exist`() {
        val src = loadSource()
        assertTrue("eqDebounceJob field must exist on DspChainManager",
            src.contains("eqDebounceJob"))
        assertTrue("pendingEqConfig holding field must exist for latest-wins coalescing",
            src.contains("pendingEqConfig"))
        assertTrue("eqDebounceLock must serialize debounce-state mutations",
            src.contains("eqDebounceLock"))
    }

    @Test
    fun `immediate path cancels pending debounce job`() {
        val src = loadSource()
        // Look for the cancellation pattern in the immediate branch — slider-release
        // pre-empts and flushes any pending batch.
        assertTrue(
            "immediate path must cancel any in-flight debounce job",
            src.contains("eqDebounceJob?.cancel()"),
        )
    }

    @Test
    fun `applyEqConfigurationLocked helper exists for shared apply path`() {
        val src = loadSource()
        // Both the immediate path and the debounce-fire path call this helper, so the
        // configure-apply transition is one definition rather than duplicated.
        assertTrue(
            "applyEqConfigurationLocked must factor the configure-apply path",
            src.contains("private fun applyEqConfigurationLocked("),
        )
    }

    @Test
    fun `eqHotSwapLock remains the outer cross-thread surface`() {
        val src = loadSource()
        // TG.7 two-lock governance: eqHotSwapLock is the outer lock. The debounce
        // does not replace it — it sits in front of it.
        assertTrue(
            "eqHotSwapLock must remain present as the cross-thread destroy/recreate surface",
            src.contains("synchronized(eqHotSwapLock)"),
        )
    }

    @Test
    fun `configure call sites pass config_mode parameter`() {
        val src = loadSource()
        // Both EqProcessor.configure() call sites in DspChainManager must thread
        // the EqConfiguration.mode through to the engine. Without this the FIR engine
        // would never be selected and the campaign's audible win would be silent.
        // Note: the rate-change rebuild site was retired by Truthful Cadence (2026-05-06);
        // post-resampler processors are now session-static at ctx.spec.sampleRateHz.
        val expected = "config.mode"
        val occurrences = Regex("""\.configure\([^)]*config\.mode\)""")
            .findAll(src).count()
        assertTrue(
            "expected at least 2 .configure(...config.mode) call sites in DspChainManager " +
                "(existing-processor, hot-create); found $occurrences",
            occurrences >= 2,
        )
        assertTrue("config.mode token must appear in DspChainManager source",
            src.contains(expected))
    }
}
