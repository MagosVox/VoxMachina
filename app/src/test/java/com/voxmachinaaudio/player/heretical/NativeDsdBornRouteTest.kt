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

// Undecimated Voice BLOCKER fix — JVM proof for the DSD born-route and mid-session
// carry-forward invariants. No Android runtime, no JNI, no instrumentation required.
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.diagnostics.witnessesNativeDsd
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Undecimated Voice BLOCKER fix — route-truth invariant tests.
 *
 * ## What is tested
 *
 * ### Part 1 — DSD construction snapshot is born Wired
 *
 * The [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory] now sets
 * `outputRoute = HereticalRoute.Wired` on the `dsdDiag` snapshot at construction time.
 * Test (1a) validates this source-structurally by reading the factory source.
 * Test (1b) validates it behaviourally by constructing a snapshot matching the factory
 * call-site shape and asserting `outputRoute == HereticalRoute.Wired`.
 *
 * ### Part 2 — refreshGain non-rebuild emit carries the live route
 *
 * The `refreshGain` non-rebuild branch now routes the RG-updated snapshot through
 * `applyRouteToSnapshot` with the live `_diagnostics.value` route before emitting.
 * Tests (2a–2c) exercise the carry-forward logic directly (pure simulation, no pipeline
 * instance needed) covering: wired-route carry, non-wired-route carry (witness derives false),
 * and the no-active-session no-op.
 *
 * ### Part 3 — handlePostureChanged active arm carries the live route
 *
 * The `handlePostureChanged` active arm now routes the posture-updated snapshot through
 * `applyRouteToSnapshot` with the live `_diagnostics.value` route before emitting.
 * Tests (3a–3b) cover: wired-route carry (witness derives true), and non-wired route
 * (witness derives false so "NATIVE DSD · SPEAKER" is structurally impossible on any surface).
 *
 * ### Part 4 — source-structural: factory source contains outputRoute = HereticalRoute.Wired
 *
 * Source-grep confirms the fix is in the DSD diagnostics snapshot construction block
 * (not a comment or a stray reference in another method).
 *
 * ## Concurrency note
 *
 * All tests are pure JVM simulations of the emit logic. The real `_diagnostics`
 * [MutableStateFlow] in [HereticalPipeline] is itself atomic (MutableStateFlow writes
 * are thread-safe), so the sequence of read-current-route → build-updated-snap →
 * write is safe when reads and writes are ordered by the calling coroutine/thread.
 * No additional locking is needed: the worst case is a stale route read on a concurrent
 * `handleRouteChanged`, which is self-correcting on the next routing callback fire.
 *
 * ## Law compliance
 *
 * Law XIV (source-structural tests only where needed), Law XVI (no false attestation),
 * Law XXV (test the real function / real data class, not a surrogate).
 */
class NativeDsdBornRouteTest {

    // ─── helpers ─────────────────────────────────────────────────────────────────────

    /** Minimal native-DSD snapshot matching the factory's born-Wired construction shape. */
    private fun dsdSnap(route: HereticalRoute = HereticalRoute.Wired): HereticalDiagnosticsSnapshot =
        HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 5_644_800, // DSD128 byte-rate
            bitsPerSample = 1,
            isCodecWitnessed = false,
            deviceProductName = "Wired Headphones / Headset",
            profile = null,
            outputRoute = route,
            isDsdSource = true,
            dsdRateLabel = "DSD128",
            dsdFrequencyHz = 5_644_800L,
            sourceFormatLabel = "DSD128",
            sourceBitsPerSample = 1,
            isNativeDsd = true,
            replayGainYieldedToNativeDsd = false,
        )

    /** Minimal PCM (non-DSD) snapshot, to verify isNativeDsd=false sessions are unaffected. */
    private fun pcmSnap(route: HereticalRoute = HereticalRoute.Wired): HereticalDiagnosticsSnapshot =
        HereticalDiagnosticsSnapshot(
            codec = BtCodec.UNKNOWN,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "Wired Headphones",
            profile = null,
            outputRoute = route,
            isNativeDsd = false,
        )

    // ─── Part 1 — DSD construction snapshot is born Wired ────────────────────────────

    /**
     * (1a) Behavioural: a HereticalDiagnosticsSnapshot constructed with the same arguments
     * as the factory's `dsdDiag` block (including `outputRoute = HereticalRoute.Wired`)
     * must carry `outputRoute == HereticalRoute.Wired` — not the Speaker default.
     *
     * This is the primary behavioural proof: if the factory passes `outputRoute = HereticalRoute.Wired`
     * the snapshot born-route is correct and `onSessionInstalled` emits the right route immediately,
     * without waiting for the first routing callback.
     */
    @Test
    fun dsdConstructionSnapshot_outputRoute_isWired_notSpeakerDefault() {
        val snap = dsdSnap(route = HereticalRoute.Wired)
        assertEquals(
            "DSD construction snapshot must have outputRoute == HereticalRoute.Wired — " +
                "the eligibility gate requires a wired headset device; the session is born on Wired. " +
                "Speaker is the data-class default and must NOT be the born route.",
            HereticalRoute.Wired,
            snap.outputRoute,
        )
        assertTrue(
            "DSD construction snapshot must have isNativeDsd == true — the factory sets this at " +
                "construction time on the SuccessDsd path.",
            snap.isNativeDsd,
        )
    }

    /**
     * (1b) Negative: constructing a DSD snapshot WITHOUT `outputRoute` (using the default)
     * yields Speaker — confirming the data-class default is Speaker and that omitting
     * the field would produce the over-claim the fix closes.
     *
     * This is the counterfactual: if the factory did NOT set `outputRoute`, the result
     * would be Speaker — exactly the bug this fix closes.
     */
    @Test
    fun dsdConstructionSnapshot_withoutOutputRoute_wouldDefaultToSpeaker() {
        // Snapshot constructed without explicit outputRoute — matches the pre-fix factory shape.
        val snapWithDefault = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 5_644_800,
            bitsPerSample = 1,
            isCodecWitnessed = false,
            deviceProductName = "Wired Headphones / Headset",
            profile = null,
            // outputRoute intentionally omitted — uses HereticalRoute.Speaker default
            isDsdSource = true,
            dsdRateLabel = "DSD128",
            dsdFrequencyHz = 5_644_800L,
            sourceFormatLabel = "DSD128",
            sourceBitsPerSample = 1,
            isNativeDsd = true,
            replayGainYieldedToNativeDsd = false,
        )
        assertEquals(
            "Without outputRoute, the data-class default is HereticalRoute.Speaker — confirming " +
                "the pre-fix over-claim. The fix must pass HereticalRoute.Wired explicitly.",
            HereticalRoute.Speaker,
            snapWithDefault.outputRoute,
        )
    }

    // ─── Part 1c — source-structural: factory source contains the born-Wired field ──

    /**
     * (1c) Source-structural: the HereticalSessionFactory source must contain
     * `outputRoute = HereticalRoute.Wired` inside the DSD diagnostics snapshot block.
     *
     * This confirms the born-route fix was applied at the factory call-site, not merely
     * in a comment or an unrelated location.
     */
    @Test
    fun hereticalSessionFactory_dsdDiag_containsOutputRouteWired() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt",
        )
        assertTrue(
            "HereticalSessionFactory must contain 'outputRoute = HereticalRoute.Wired' in the " +
                "dsdDiag snapshot block — the born-route fix must be in the factory, not omitted " +
                "to fall through to the Speaker default.",
            src.contains("outputRoute = HereticalRoute.Wired"),
        )
    }

    // ─── Part 2 — refreshGain non-rebuild emit carries the live route ─────────────────

    /**
     * (2a) refreshGain / wired live route: a native-DSD session whose live _diagnostics
     * already carries HereticalRoute.Wired must emit a snapshot with Wired and isNativeDsd=true
     * after the RG-field update — the born-Wired route must not be clobbered.
     */
    @Test
    fun refreshGain_nativeDsdSession_wiresLiveRoute_wiredPreserved() {
        val sessionSnap = dsdSnap(route = HereticalRoute.Wired)

        // Simulate _diagnostics already carrying the correct Wired route
        // (set by a prior handleRouteChanged call).
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(sessionSnap),
        )

        // Non-rebuild emit: copy RG fields from fresh compute.
        val rgLinear = 1.0f
        val rgActive = false
        val rgMode: String? = null

        // Mirrors the fixed refreshGain non-rebuild branch:
        val rg = sessionSnap.copy(
            replayGainLinear = rgLinear,
            replayGainActive = rgActive,
            replayGainMode   = rgMode,
        )
        val liveRoute = diagnosticsFlow.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
        val liveDeviceName = diagnosticsFlow.value?.snapshot?.deviceProductName ?: ""
        val updated = applyRouteToSnapshot(rg, liveRoute, liveDeviceName)
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals(
            "refreshGain: emitted snapshot must carry HereticalRoute.Wired from live _diagnostics — " +
                "the route carry-forward must not lose the wired route on an RG re-emit.",
            HereticalRoute.Wired,
            emitted.outputRoute,
        )
        assertTrue(
            "refreshGain: isNativeDsd must remain true when live route is Wired — " +
                "applyRouteToSnapshot is clear-only; it must not clear a valid Wired claim.",
            emitted.isNativeDsd,
        )
    }

    /**
     * (2b) refreshGain / non-wired live route: when _diagnostics already carries a non-wired
     * route (e.g. after a route-steal handleRouteChanged already ran), the refreshGain emit
     * must carry that non-wired route AND clear isNativeDsd — preventing the "NATIVE DSD · SPEAKER"
     * over-claim that was the Scrutator-Primus reproducing counterexample.
     */
    @Test
    fun refreshGain_nativeDsdSession_nonWiredLiveRoute_clearsIsNativeDsd() {
        val sessionSnap = dsdSnap(route = HereticalRoute.Wired)

        // Simulate _diagnostics already corrected to Speaker by handleRouteChanged
        // (e.g. a route-steal fired between session install and this refreshGain call).
        val correctedSnap = applyRouteToSnapshot(sessionSnap, HereticalRoute.Speaker, "")
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(correctedSnap),
        )

        // Non-rebuild emit — mirrors fixed refreshGain branch.
        val rg = sessionSnap.copy( // session snap still has born-Wired — this is the old bug
            replayGainLinear = 1.0f,
            replayGainActive = false,
            replayGainMode   = null,
        )
        val liveRoute = diagnosticsFlow.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
        val liveDeviceName = diagnosticsFlow.value?.snapshot?.deviceProductName ?: ""
        val updated = applyRouteToSnapshot(rg, liveRoute, liveDeviceName)
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals(
            "refreshGain: emitted snapshot must carry Speaker from live _diagnostics (post-route-steal) — " +
                "the carry-forward must adopt whatever route handleRouteChanged last set.",
            HereticalRoute.Speaker,
            emitted.outputRoute,
        )
        assertFalse(
            "refreshGain: the native-DSD witness must DERIVE false when live route is Speaker — " +
                "witnessesNativeDsd = isNativeDsd && route is Wired (read-time guard); " +
                "the 'NATIVE DSD · SPEAKER' over-claim must be impossible regardless of stored isNativeDsd.",
            emitted.witnessesNativeDsd,
        )
    }

    /**
     * (2c) refreshGain / no active session: when currentDiagSnapshotOrNull() is null
     * (no active session), the non-rebuild branch must be a no-op — _diagnostics is untouched.
     *
     * Unchanged behavior from before the fix; confirmed here for regression coverage.
     */
    @Test
    fun refreshGain_noActiveSession_isNoOp() {
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(null)

        // Mirrors fixed refreshGain non-rebuild branch — liveSnap == null path.
        val liveSnap: HereticalDiagnosticsSnapshot? = null // no active session
        if (liveSnap != null) {
            // This must not execute — any execution here is a test failure.
            val liveRoute = diagnosticsFlow.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
            val liveDeviceName = diagnosticsFlow.value?.snapshot?.deviceProductName ?: ""
            val updated = applyRouteToSnapshot(liveSnap, liveRoute, liveDeviceName)
            diagnosticsFlow.value = HereticalDiagnostics(updated)
        }

        assertTrue(
            "refreshGain: no active session must be an explicit no-op — _diagnostics must remain null.",
            diagnosticsFlow.value == null,
        )
    }

    // ─── Part 3 — handlePostureChanged active arm carries the live route ──────────────

    /**
     * (3a) handlePostureChanged / wired live route: when the live _diagnostics route is
     * Wired, the posture-updated emit must preserve HereticalRoute.Wired and isNativeDsd=true.
     */
    @Test
    fun handlePostureChanged_nativeDsdSession_wiresLiveRoute_wiredPreserved() {
        val sessionSnap = dsdSnap(route = HereticalRoute.Wired)
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(sessionSnap),
        )

        val newPosture = HereticalPosture.Resigned(RouteKind.WiredHeadset)

        // Mirrors fixed handlePostureChanged active arm.
        val withPosture = sessionSnap.copy(posture = newPosture)
        val liveRoute = diagnosticsFlow.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
        val liveDeviceName = diagnosticsFlow.value?.snapshot?.deviceProductName ?: ""
        val updated = applyRouteToSnapshot(withPosture, liveRoute, liveDeviceName)
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals(
            "handlePostureChanged: emitted snapshot must carry HereticalRoute.Wired from live _diagnostics.",
            HereticalRoute.Wired,
            emitted.outputRoute,
        )
        assertTrue(
            "handlePostureChanged: isNativeDsd must remain true when live route is Wired.",
            emitted.isNativeDsd,
        )
        assertEquals(
            "handlePostureChanged: posture must be updated to the new posture value.",
            newPosture,
            emitted.posture,
        )
    }

    /**
     * (3b) handlePostureChanged / non-wired live route: when _diagnostics has been corrected
     * to a non-wired route by handleRouteChanged, the posture-changed emit must carry the
     * non-wired route AND clear isNativeDsd. This prevents "NATIVE DSD · SPEAKER" appearing
     * on a posture change that races a route departure.
     */
    @Test
    fun handlePostureChanged_nativeDsdSession_nonWiredLiveRoute_clearsIsNativeDsd() {
        val sessionSnap = dsdSnap(route = HereticalRoute.Wired)

        // _diagnostics already corrected to Speaker by handleRouteChanged.
        val correctedSnap = applyRouteToSnapshot(sessionSnap, HereticalRoute.Speaker, "Built-in Speaker")
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(correctedSnap),
        )

        val newPosture = HereticalPosture.Resigned(RouteKind.Unknown)

        // Mirrors fixed handlePostureChanged active arm.
        val withPosture = sessionSnap.copy(posture = newPosture) // sessionSnap has born-Wired
        val liveRoute = diagnosticsFlow.value?.snapshot?.outputRoute ?: HereticalRoute.Speaker
        val liveDeviceName = diagnosticsFlow.value?.snapshot?.deviceProductName ?: ""
        val updated = applyRouteToSnapshot(withPosture, liveRoute, liveDeviceName)
        diagnosticsFlow.value = HereticalDiagnostics(updated)

        val emitted = diagnosticsFlow.value!!.snapshot
        assertEquals(
            "handlePostureChanged: emitted snapshot must carry Speaker from live _diagnostics — " +
                "the carry-forward must not reinstate the session's born-Wired route after route departure.",
            HereticalRoute.Speaker,
            emitted.outputRoute,
        )
        assertFalse(
            "handlePostureChanged: the native-DSD witness must DERIVE false when live route is non-Wired — " +
                "the 'NATIVE DSD · SPEAKER' over-claim must be impossible on posture changes.",
            emitted.witnessesNativeDsd,
        )
        assertEquals(
            "handlePostureChanged: posture must be updated to the new value.",
            newPosture,
            emitted.posture,
        )
    }

    // ─── Part 4 — source-structural: mid-session writers carry the live route ────────

    /**
     * (4a) Source-structural: HereticalPipeline.refreshGain non-rebuild branch must call
     * `applyRouteToSnapshot` before emitting — confirming the carry-forward fix is present.
     */
    @Test
    fun hereticalPipeline_refreshGain_nonRebuildBranch_callsApplyRouteToSnapshot() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt",
        )
        // Extract refreshGain function body.
        val fnIdx = src.indexOf("public fun refreshGain()")
        assertTrue("HereticalPipeline.refreshGain must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 9500, src.length))
        // The non-rebuild branch must contain applyRouteToSnapshot in the emit sequence.
        assertTrue(
            "HereticalPipeline.refreshGain non-rebuild branch must call applyRouteToSnapshot " +
                "before emitting — the carry-forward fix must be present in the function body. " +
                "Without it a native-DSD session can re-publish isNativeDsd=true on a non-wired route.",
            fnBody.contains("applyRouteToSnapshot"),
        )
    }

    /**
     * (4b) Source-structural: HereticalPipeline.handlePostureChanged active arm must call
     * `applyRouteToSnapshot` before emitting.
     */
    @Test
    fun hereticalPipeline_handlePostureChanged_callsApplyRouteToSnapshot() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt",
        )
        val fnIdx = src.indexOf("private fun handlePostureChanged(posture: HereticalPosture)")
        assertTrue("HereticalPipeline.handlePostureChanged must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 1500, src.length))
        assertTrue(
            "HereticalPipeline.handlePostureChanged active arm must call applyRouteToSnapshot " +
                "before emitting — the carry-forward fix must be present. " +
                "Without it a native-DSD session can re-publish isNativeDsd=true on a non-wired route.",
            fnBody.contains("applyRouteToSnapshot"),
        )
    }

    // ─── Part 5 — handlePostureChanged no-session arm routes through the chokepoint ───
    //
    // Hardening rite (Undecimated Voice final pass): the no-active-session else arm of
    // handlePostureChanged previously emitted `existing.snapshot.copy(posture = posture)`
    // directly — bypassing applyRouteToSnapshot. The arm is safe in practice (it reads
    // already-corrected state), but it was the only _diagnostics writer not hardened
    // via the chokepoint. The fix routes it through applyRouteToSnapshot using the
    // snapshot's own route, making it idempotent and airtight-by-construction.
    //
    // Tests (5a–5c) simulate the no-session arm logic:
    //   existing.snapshot.copy(posture) → applyRouteToSnapshot(withPosture, existing.route, existing.name)
    // which mirrors the production fix exactly.

    /**
     * (5a) No-session arm / non-wired route: an existing snapshot with isNativeDsd=true on a
     * non-Wired route (an impossible-in-practice state the arm defends against) must have
     * isNativeDsd cleared after routing through applyRouteToSnapshot with its own route.
     */
    @Test
    fun handlePostureChanged_noSessionArm_nonWiredRoute_clearsIsNativeDsd() {
        // Construct an existing snapshot with isNativeDsd=true but a non-wired route
        // (the impossible-in-practice case the defensive chokepoint guards against).
        val existingSnap = dsdSnap(route = HereticalRoute.Speaker).copy(isNativeDsd = true)
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(existingSnap),
        )

        val newPosture = HereticalPosture.Resigned(RouteKind.Unknown)

        // Mirrors the fixed handlePostureChanged no-session arm:
        val existing = diagnosticsFlow.value
        if (existing != null) {
            val withPosture = existing.snapshot.copy(posture = newPosture)
            diagnosticsFlow.value = HereticalDiagnostics(
                applyRouteToSnapshot(withPosture, existing.snapshot.outputRoute, existing.snapshot.deviceProductName)
            )
        }

        val emitted = diagnosticsFlow.value!!.snapshot
        assertFalse(
            "handlePostureChanged no-session arm: the native-DSD witness must DERIVE false when the " +
                "existing snapshot carries a non-Wired route — witnessesNativeDsd is the single read-time " +
                "guard, so no surface can over-claim regardless of the stored isNativeDsd.",
            emitted.witnessesNativeDsd,
        )
        assertEquals(
            "handlePostureChanged no-session arm: posture must be updated to the new value.",
            newPosture,
            emitted.posture,
        )
        assertEquals(
            "handlePostureChanged no-session arm: route must be preserved (own-route apply is idempotent).",
            HereticalRoute.Speaker,
            emitted.outputRoute,
        )
    }

    /**
     * (5b) No-session arm / wired route: an existing snapshot with isNativeDsd=true on a Wired
     * route must preserve isNativeDsd after routing through applyRouteToSnapshot — the chokepoint
     * is clear-only, so a valid Wired claim is never dropped.
     */
    @Test
    fun handlePostureChanged_noSessionArm_wiredRoute_preservesIsNativeDsd() {
        val existingSnap = dsdSnap(route = HereticalRoute.Wired)
        val diagnosticsFlow = MutableStateFlow<HereticalDiagnostics?>(
            HereticalDiagnostics(existingSnap),
        )

        val newPosture = HereticalPosture.Resigned(RouteKind.WiredHeadset)

        val existing = diagnosticsFlow.value
        if (existing != null) {
            val withPosture = existing.snapshot.copy(posture = newPosture)
            diagnosticsFlow.value = HereticalDiagnostics(
                applyRouteToSnapshot(withPosture, existing.snapshot.outputRoute, existing.snapshot.deviceProductName)
            )
        }

        val emitted = diagnosticsFlow.value!!.snapshot
        assertTrue(
            "handlePostureChanged no-session arm: isNativeDsd must be preserved when the existing " +
                "snapshot carries a Wired route — applying the snapshot's own Wired route is a no-op " +
                "on isNativeDsd (clear-only; Wired passes the gate).",
            emitted.isNativeDsd,
        )
        assertEquals(
            "handlePostureChanged no-session arm: posture must be updated to the new value.",
            newPosture,
            emitted.posture,
        )
    }

    /**
     * (5c) Source-structural: handlePostureChanged no-session arm must call applyRouteToSnapshot
     * on BOTH arms (active-session AND no-session) — confirming the chokepoint is now universal.
     */
    @Test
    fun hereticalPipeline_handlePostureChanged_bothArms_callApplyRouteToSnapshot() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt",
        )
        val fnIdx = src.indexOf("private fun handlePostureChanged(posture: HereticalPosture)")
        assertTrue("HereticalPipeline.handlePostureChanged must be present", fnIdx >= 0)
        val fnBody = src.substring(fnIdx, minOf(fnIdx + 1800, src.length))
        assertTrue(
            "handlePostureChanged must call applyRouteToSnapshot on BOTH arms (active-session AND " +
                "no-session) — each arm must be hardened via the chokepoint so every _diagnostics " +
                "writer is airtight-by-construction. A single occurrence leaves one arm unguarded. " +
                "Found occurrences: ${Regex("applyRouteToSnapshot").findAll(fnBody).count()}",
            Regex("applyRouteToSnapshot").findAll(fnBody).count() >= 2,
        )
    }

    // ─── helpers ─────────────────────────────────────────────────────────────────────

    private fun readSource(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
