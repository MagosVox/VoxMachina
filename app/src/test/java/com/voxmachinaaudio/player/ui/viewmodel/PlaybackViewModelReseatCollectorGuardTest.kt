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
 * Reseat-collector leak guard.
 *
 * [PlaybackViewModel.bindService] re-runs its service-reseat block on every bind to a NEW
 * service object (it only early-returns via `if (playbackService === service) return`, which a
 * warm-restart / crash-reconnect passes). Any mirror collector launched bare in that block —
 * `viewModelScope.launch { ... }` with no job handle and no cancel-prior guard — orphans a live
 * collector onto the dead service's flow on every reconnect (duplicate-collector / coroutine
 * leak + double-write). The disciplined siblings (`sleepTimerMirrorJob`, `selectedPolicyMirrorJob`,
 * `pipelineDiagMirrorJob`) hold a `Job?` and call `?.cancel()` before relaunch.
 *
 * Three heretical reseat collectors were previously unguarded; this test pins their cancel-guard
 * so the leak cannot silently return under a future edit:
 *  - `hereticalControllerState` → `_hereticalRouteSettled`   (hereticalRouteSettledMirrorJob)
 *  - `selectedRouteSelection()` → `_hereticalRouteSelection`  (hereticalRouteSelectionMirrorJob)
 *  - D11 pipeline-card rows      → `_pipelineCardRowsState`    (hereticalRowsMirrorJob)
 *
 * Source-structural per `Doctrine/test_attestation_charter.md` and the sibling precedent
 * [PlaybackViewModelHasCoherenceGateZeroTest]: `bindService(service: PlaybackService, ...)` binds
 * a concrete Android `Service` with no injection seam, and no `PlaybackViewModel*Test` in this
 * package drives `bindService` against a fake service — so the contract is witnessed at the source.
 */
class PlaybackViewModelReseatCollectorGuardTest {

    private data class Mirror(val job: String, val anchor: String)

    /** The three formerly-unguarded reseat collectors: job handle + a body-anchor that ties the
     *  job assignment to the specific collector it must guard. */
    private val mirrors = listOf(
        Mirror("hereticalRouteSettledMirrorJob", "hereticalControllerState"),
        Mirror("hereticalRouteSelectionMirrorJob", "selectedRouteSelection()"),
        Mirror("hereticalRowsMirrorJob", "pipelineDiagnosticsFlow"),
    )

    /**
     * TA1: each reseat mirror declares a `Job?` handle.
     * TA2: on a warm reconnect the handle exists to cancel the prior collector.
     * TA3: preserves the cancel-prior-job discipline the sibling mirrors already hold.
     */
    @Test
    fun each_reseat_mirror_has_a_job_handle() {
        val src = viewModelSource()
        mirrors.forEach { m ->
            assertTrue(
                "Expected a `private var ${m.job}: Job? = null` field declaration.",
                Regex("""private\s+var\s+${Regex.escape(m.job)}\s*:\s*Job\?\s*=\s*null""")
                    .containsMatchIn(src),
            )
        }
    }

    /**
     * TA1: each reseat mirror cancels the prior job before relaunching.
     * TA2: a crash-reconnect (new service object) cannot accumulate a second live collector.
     * TA3: matches the `sleepTimerMirrorJob?.cancel()` / `= viewModelScope.launch` shape exactly.
     */
    @Test
    fun each_reseat_mirror_cancels_prior_before_relaunch() {
        val src = viewModelSource()
        mirrors.forEach { m ->
            assertTrue(
                "Expected `${m.job}?.cancel()` before its relaunch in bindService.",
                src.contains("${m.job}?.cancel()"),
            )
            assertTrue(
                "Expected `${m.job} = viewModelScope.launch` (job-assigned, not a bare launch).",
                Regex("""${Regex.escape(m.job)}\s*=\s*viewModelScope\.launch""").containsMatchIn(src),
            )
        }
    }

    /**
     * TA1: the cancel guard, the job-assigned launch, and the collector body it protects appear
     *   in that order — pinning the guard to the RIGHT collector, not merely present somewhere.
     * TA2: a future refactor that re-bares one of these collectors (drops the job assignment) or
     *   swaps the guarded body fails this loudly.
     * TA3: closes the specific reconnect leak for all three heretical reseat collectors.
     */
    @Test
    fun each_guard_wraps_its_own_collector_body_in_order() {
        val src = viewModelSource()
        mirrors.forEach { m ->
            val pattern = Regex(
                """${Regex.escape(m.job)}\?\.cancel\(\)\s*""" +
                    """${Regex.escape(m.job)}\s*=\s*viewModelScope\.launch\s*\{[\s\S]{0,600}?${Regex.escape(m.anchor)}""",
            )
            assertTrue(
                "The `${m.job}` cancel-then-launch must directly wrap the collector containing " +
                    "`${m.anchor}` (guard pinned to the correct body).",
                pattern.containsMatchIn(src),
            )
        }
    }

    // =========================================================================
    // The Rite of the Unbidden Level's LN activation wiring (controller +
    // acquisitionEnabled collector) and the §9.2 coverage-witness poll loop
    // were previously pinned here as reseat mirrors with cancel-prior
    // discipline. That was WRONG: they sit BELOW the `if (engine != null)
    // return` one-shot guard in bindService, so they run exactly once per
    // ViewModel lifetime and never re-run on a rebind (a rebind is turned
    // away at the engine guard). Their cancel-prior fields were write-only
    // no-ops guarding an impossible hazard; they were removed, and the
    // assertions that enshrined the false "a rebind re-runs this block"
    // control-flow claim were removed with them. See the LN block's own
    // one-shot comment in bindService, and the assay collector at
    // observeAssayTrackChange() for the sibling one-shot precedent. The
    // three heretical reseat mirrors above ARE genuine reseat collectors
    // (above the guard) and keep their guard tests.
    // =========================================================================

    /**
     * TA1: source regex proves the §9.2 coverage-poll body's
     *   `countAll()`/`count()`/`countParked()` reads sit directly inside
     *   `while (true)` with no `if (_acquisitionEnabled.value)` gate wrapping
     *   them; a second assertion pins the acquisition STATUS line to stay
     *   gated (`null` while disabled, `lnController.currentStatus()` while enabled).
     * TA2: Library Management's coverage bar shows true library coverage on every
     *   poll tick even while "Measure Library Loudness" is toggled off — only the
     *   status line (the read-only thermal/acquisition-state witness) hides while
     *   acquisition is disabled, matching campaign §9.2's KDoc.
     * TA3: preserves campaign INV-7 (§9.2) doctrinal semantics — the coverage snapshot
     *   is a library-truth witness, not an acquisition-state witness, and must never
     *   go stale/absent merely because the toggle is off. Regent field-caught
     *   2026-07-07 (gating it produced a stale/absent bar and a false "measuring" line
     *   that persisted forever while paused).
     */
    @Test
    fun `coverage poll body runs the three COUNT queries every tick, independent of acquisitionEnabled`() {
        val src = viewModelSource()
        // Tempered-dot: fail if an `if (` appears anywhere between `while (true) {` and the
        // first `countAll()`. The prior `{0,400}?` window silently absorbed a re-wrap of the
        // counts in `if (_acquisitionEnabled.value) { ... }`, so the "ungated counts"
        // guarantee this test's name claims was not actually enforced (Scrutator [P2],
        // Rite of the Hollow Ward audit). This tempered form re-introduces the exact
        // Regent-caught 2026-07-07 stale-bar bug and confirms the pattern now REFUSES to match.
        val pattern = Regex(
            """while\s*\(true\)\s*\{(?:(?!\bif\s*\()[\s\S]){0,400}?countAll\(\)""",
        )
        assertTrue(
            "Expected the poll loop's `countAll()`/`count()`/`countParked()` reads to run " +
                "unconditionally inside `while (true)`, with NO `if (` gate between the loop " +
                "head and `countAll()` (a re-gated poll would revive the 2026-07-07 stale-bar bug).",
            pattern.containsMatchIn(src),
        )
        // Regex (not an exact literal) so the pin survives the INV-MS-1 refinement:
        // the status witness is gated on `_acquisitionEnabled.value` AND may carry the
        // additional `&& snapshot.hasMeasurableWorkRemaining` clause (status also falls
        // silent at true-100% / zero-measurable libraries). Enforces the gate intent —
        // `_acquisitionEnabled.value` in the condition, `lnController.currentStatus()`
        // when it holds, `else null` — without re-pinning a brittle exact string.
        // Basshead's Benediction G5: the status line is now `chooseSharedLoudnessStatus(...)`, whose branches (disabled or nothing
        // remaining -> null; only stale -> the BACKFILL verdict; else the queue status) are pinned behaviourally in
        // BenedictionProducerSeamsTest. Here: the producer still hands it `_acquisitionEnabled.value` as the gate and
        // `lnController.currentStatus()` as the queue status.
        val statusGate = Regex(
            """_loudnessAcquisitionStatus\.value\s*=\s*chooseSharedLoudnessStatus\(\s*snapshot\s*=\s*snapshot,\s*acquisitionEnabled\s*=\s*_acquisitionEnabled\.value,""" +
                """\s*queueStatus\s*=\s*lnController\.currentStatus\(\)""",
        )
        assertTrue(
            "Expected the acquisition STATUS witness to stay gated on `_acquisitionEnabled.value` " +
                "(null while disabled, `lnController.currentStatus()` as the queue status), via the pure chooser." +
                "",
            statusGate.containsMatchIn(src),
        )
    }

    /**
     * Rite of the Hollow Ward INV-HW-5. The entire "the LN controller / §9.2 poll are
     * one-shot, so no cancel-prior is needed" ruling rests on ONE load-bearing premise:
     * the `if (engine != null) return` guard in [PlaybackViewModel.bindService] is
     * un-bypassable within a ViewModel lifetime because `engine` is written in exactly
     * two places — `engine = eng` (the non-null init, AFTER the guard) and `engine = null`
     * (teardown, in `onCleared`). A future edit that adds a THIRD `engine = ...` write
     * (e.g. nulling it on `onServiceDisconnected`) would make the guard bypassable and the
     * LN block re-runnable on rebind — reviving the exact dead-defense this rite removed.
     * Pin the writer set at the source so that regression fails loudly here.
     */
    @Test
    fun `engine field has exactly one non-null writer and one null writer`() {
        val src = viewModelSource()
        val writes = Regex("""(?m)^\s*engine\s*=(?!=)\s*(.+)$""")
            .findAll(src)
            .map { it.groupValues[1].trim() }
            .toList()
        assertEquals(
            "Expected exactly two `engine = ...` writes: `engine = eng` (non-null init after " +
                "the one-shot guard) and `engine = null` (onCleared teardown). A new writer makes " +
                "the engine guard bypassable and the LN block re-runnable — reviving the dead " +
                "defense the Rite of the Hollow Ward removed. Found: $writes",
            listOf("eng", "null"),
            writes,
        )
    }

    private fun viewModelSource(): String =
        readSource("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel not found")
    }
}
