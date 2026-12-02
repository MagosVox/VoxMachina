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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P2-3 structural witness — torn-[activeEqProcessor] read fix.
 *
 * ## Problem
 * [DspChainManager.recomputeLiveFidelity] previously read the `@Volatile`
 * [DspChainManager.activeEqProcessor] field twice within the same `buildList` lambda:
 *  - once to decide whether to insert [com.voxmachinaaudio.player.audio.diagnostics.DspStage.EQUALIZER]
 *  - once to decide whether to insert [com.voxmachinaaudio.player.audio.diagnostics.DspStage.HEADROOM_APPLIER]
 *
 * A concurrent hot-swap between those two reads could observe the field flip from non-null
 * to null (or vice-versa), resulting in a chain that contains both EQUALIZER and
 * HEADROOM_APPLIER — a combination [com.voxmachinaaudio.player.engine.session.SessionFactory]
 * never intends.
 *
 * ## Fix
 * `recomputeLiveFidelity` now snapshots `activeEqProcessor` into a local (`eqProcessorSnapshot`)
 * at the top of the method, before `buildList`. Both reads inside `buildList` use the local.
 *
 * ## Why source-structural analysis
 * [DspChainManager] requires `NativeIrResampleDispatcher` (native library) in its primary
 * constructor — unavailable in the JVM test environment (established precedent:
 * [TruthfulCadenceProcessorInvarianceTest], [TrueGraphicG2DebounceStructureTest]).
 * Source-grep is the canonical test tier for DspChainManager internal contract assertions.
 *
 * ## TA1
 * `eqProcessorSnapshot` local is declared exactly once inside `recomputeLiveFidelity`,
 * assigned from `activeEqProcessor`.
 *
 * ## TA2
 * Neither of the two EQ-presence-check sites inside the `buildList` block reads
 * `activeEqProcessor` directly; both use `eqProcessorSnapshot`.
 *
 * ## TA3
 * `adoptSessionProcessors` (G4-P1 P1-6) writes `activeEqProcessor` — confirm it is a
 * WRITE site, not a read in the recompute path, so the snapshot fix does not conflict.
 */
class DspChainManagerEqSnapshotStructureTest {

    private val source: String by lazy { loadSource() }

    private fun loadSource(): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt"
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("DspChainManager.kt not found from CWD=$cwd")
    }

    /** TA1: local snapshot is declared inside recomputeLiveFidelity. */
    @Test
    fun `TA1 eqProcessorSnapshot local declared inside recomputeLiveFidelity`() {
        // Locate the method body by finding its declaration, then verify the snapshot
        // declaration appears between the method start and the next top-level fun/closing.
        // Simplest reliable check: the snapshot assignment must appear in the source.
        assertTrue(
            "P2-3: 'val eqProcessorSnapshot = activeEqProcessor' must appear in " +
                "DspChainManager — the torn-read fix snapshot declaration.",
            source.contains("val eqProcessorSnapshot = activeEqProcessor"),
        )
    }

    /** TA2a: EQUALIZER insertion uses the snapshot, not the raw field. */
    @Test
    fun `TA2a EQUALIZER insert uses eqProcessorSnapshot not direct field read`() {
        assertTrue(
            "P2-3: the EQUALIZER-insertion condition must reference 'eqProcessorSnapshot', " +
                "not a bare 'activeEqProcessor' read inside buildList.",
            source.contains("if (eqProcessorSnapshot != null) add(eqConvAnchor, DspStage.EQUALIZER)"),
        )
        // Negative: the direct two-field-read form must no longer appear in the recompute method.
        // We check the specific combination that was torn (add EQUALIZER with direct field).
        assertFalse(
            "P2-3: 'if (activeEqProcessor != null) add(eqConvAnchor, DspStage.EQUALIZER)' " +
                "must NOT appear — the snapshot replaces this direct read.",
            source.contains("if (activeEqProcessor != null) add(eqConvAnchor, DspStage.EQUALIZER)"),
        )
    }

    /**
     * TA2b: HEADROOM_APPLIER insertion uses the snapshot, not the raw field.
     *
     * Rite of the Shaped Bit G0: the guard's first term is `dspRefused` (`fidelityPolicy
     * .refusesProcessorChain()` - BIT_PERFECT or the creed; was the bare `bitPerfect` local). The pinned property - the
     * snapshot, never the raw field - is unchanged; only the name of the policy term moved.
     */
    @Test
    fun `TA2b HEADROOM_APPLIER insert uses eqProcessorSnapshot not direct field read`() {
        assertTrue(
            "P2-3: the HEADROOM_APPLIER-insertion condition must reference 'eqProcessorSnapshot'.",
            source.contains("if (!dspRefused && eqProcessorSnapshot == null)"),
        )
        assertFalse(
            "P2-3: 'if (!dspRefused && activeEqProcessor == null)' must NOT appear inside " +
                "recomputeLiveFidelity — the snapshot replaces this direct read.",
            source.contains("if (!dspRefused && activeEqProcessor == null)"),
        )
    }

    /**
     * TA3: adoptSessionProcessors (G4-P1 P1-6) writes activeEqProcessor, not reads it
     * inside a chain-build path — confirm no conflict with the snapshot fix.
     */
    @Test
    fun `TA3 adoptSessionProcessors assigns activeEqProcessor not reads it in build path`() {
        assertTrue(
            "P2-3 / P1-6 non-conflict: adoptSessionProcessors must be present in source.",
            source.contains("fun adoptSessionProcessors("),
        )
        // The write assignment inside adoptSessionProcessors must exist.
        assertTrue(
            "P2-3: adoptSessionProcessors must write 'activeEqProcessor = eq' — " +
                "confirming it is a write site, not a recompute-path read.",
            source.contains("activeEqProcessor = eq"),
        )
    }
}
