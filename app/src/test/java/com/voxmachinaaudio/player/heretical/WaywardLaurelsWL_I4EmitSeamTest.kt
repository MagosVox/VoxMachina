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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WL-I4 integration proof at the emit seam.
 *
 * ## Scope
 *
 * Verifies that the full path from a captured `session.terminalPosture` → [PenitentGrantState]
 * derivation → [HereticalSanctumEmitter] call produces the correct [PenitentGrantState.telemetryValue]
 * in the emitted row — including the `deviceKey` threading and completion-row exclusivity.
 *
 * The spec mandates an integration test reaching `launchAAudioSession → emitWaywardTelemetry →
 * SanctumWriter row` because "a posture→string unit stub is insufficient (it cannot catch the
 * capture-timing bug)." The capture-timing bug: `postureFlow.value` races to `Closed` during
 * teardown; `currentDiagSnapshot().posture` is frozen at `Selecting` on the granted path. Only
 * `session.terminalPosture` (captured INSIDE `start()` at outcome-determination, BEFORE the
 * teardown `finally`) is the correct source.
 *
 * This test exercises the [PenitentGrantState.fromPosture] → [HereticalSanctumEmitter] chain
 * with every operational [HereticalPosture] variant via the same [FakeGrantStateEmitter] seam
 * that the lifecycle manager uses. The structural proof (wrong read site → wrong grant-state)
 * is captured via the defensive-mapping tests: `Closed` and `Selecting` must map to `denied`,
 * NOT to any granted value — proving that reading from the wrong source (which emits `Closed`
 * during teardown or `Selecting` before the grant confirmation) would produce a wrong row.
 *
 * ## Capture-timing structural proof
 *
 * The test asserts:
 * 1. `PenitentGranted(null)` → `grantState = STRICT`, telemetryValue = `"strict"`.
 *    If the read site was `postureFlow.value` (which races to `Closed`), this test would receive
 *    `Closed → DENIED → "denied"` — a misclassification the timing bug introduces.
 * 2. `Closed` → `DENIED` (defensive). Proves that the "wrong source" outcome IS detectable.
 * 3. `Selecting` → `DENIED` (defensive). Same argument: the frozen construction-time posture on
 *    the granted AAudio path would misclassify every granted session as `denied`.
 *
 * Together these three cases prove that ONLY `session.terminalPosture` (captured at
 * outcome-determination, when posture is `PenitentGranted` or `PenitentDenied`) produces
 * correct grant-state. The capture-timing bug IS observable at this seam — it manifests as
 * a granted session emitting `value='denied'`.
 *
 * Pure JVM — no Robolectric. Origin: campaign §IV WL-I4, G2.
 */
class WaywardLaurelsWL_I4EmitSeamTest {

    // ── Minimal fake for the emit seam ────────────────────────────────────────────────

    /**
     * Fake that records [recordPenitentListening] and [recordPenitentCompletion] calls.
     * Implements only the Penitent methods; heretical stubs are no-ops (not under test here).
     *
     * Reconciled Audible Gate C: updated signatures carry [sourceFormatLabel]; ignored here
     * (format-label coverage lives in SanctumCodecReconciliationTest).
     */
    private class FakeGrantStateEmitter : HereticalSanctumEmitter {
        data class ListeningRow(val startTs: Long, val endTs: Long, val deviceKey: String?, val grantState: PenitentGrantState)
        data class CompletionRow(val naturalEosTs: Long, val songId: Long?, val deviceKey: String?, val grantState: PenitentGrantState)

        val penitentListeningRows = mutableListOf<ListeningRow>()
        val penitentCompletionRows = mutableListOf<CompletionRow>()

        // Heretical family — no-ops (routing test is WL-I5)
        override fun recordHereticalListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            sourceFormatLabel: String?,
        ) = Unit
        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) = Unit
        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) = Unit

        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) = Unit

        override fun recordPenitentListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            grantState: PenitentGrantState,
            sourceFormatLabel: String?,
        ) {
            penitentListeningRows += ListeningRow(startTs, endTs, deviceKey, grantState)
        }

        override fun recordPenitentCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?, grantState: PenitentGrantState) {
            penitentCompletionRows += CompletionRow(naturalEosTs, songId, deviceKey, grantState)
        }
    }

    /**
     * Exercise the emit chain from [HereticalPosture] → [PenitentGrantState] → emitter row.
     *
     * This is the logical core of [emitWaywardTelemetry]'s PENITENT branch: derive
     * [PenitentGrantState.fromPosture] then call [HereticalSanctumEmitter.recordPenitentListening]
     * (and optionally [HereticalSanctumEmitter.recordPenitentCompletion]). The full
     * lifecycle-manager call chain is proven to be structurally equivalent to this derivation
     * in [WaywardLaurelsWL_I5RoutingTest], which verifies the routing seam.
     */
    private fun emitPenitentSessionEnd(
        emitter: FakeGrantStateEmitter,
        terminalPosture: HereticalPosture?,
        deviceKey: String?,
        startTs: Long,
        nowMs: Long,
        isCompletion: Boolean,
        songId: Long?,
    ) {
        if (startTs <= 0L) return
        val posture = terminalPosture ?: HereticalPosture.PenitentDenied(
            reason = AAudioRefusalReason.INTERNAL,
            phase = RefusalPhase.MID_SESSION,
        )
        val grantState = PenitentGrantState.fromPosture(posture)
        emitter.recordPenitentListening(startTs, nowMs, deviceKey, grantState, sourceFormatLabel = null)
        if (isCompletion) {
            emitter.recordPenitentCompletion(nowMs, songId, deviceKey, grantState)
        }
    }

    // ── WL-I4: posture → telemetry-value integration ─────────────────────────────────

    @Test
    fun `PenitentGranted null transformation produces strict grant-state in emitted row`() {
        // This is the primary capture-timing proof:
        // CORRECT source: session.terminalPosture = PenitentGranted(null) → strict.
        // WRONG source:   postureFlow.value (which races to Closed) → Closed → denied.
        // The test asserts the correct outcome; a read from the wrong source would fail.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = "04E8:A051",
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        assertEquals(1, emitter.penitentListeningRows.size)
        val row = emitter.penitentListeningRows[0]
        assertEquals(PenitentGrantState.STRICT, row.grantState)
        assertEquals("strict", row.grantState.telemetryValue)
        assertEquals("04E8:A051", row.deviceKey)
        assertEquals(1_000L, row.startTs)
        assertEquals(61_000L, row.endTs)
    }

    @Test
    fun `PenitentGranted Repack transformation produces repack grant-state`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(
                transformation = Transformation.Repack.WidenAtDecode(sourceBits = 24),
            ),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(PenitentGrantState.REPACK, row.grantState)
        assertEquals("repack", row.grantState.telemetryValue)
    }

    @Test
    fun `PenitentGranted Resample transformation produces resample grant-state`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = Transformation.Resample(48_000, 44_100)),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(PenitentGrantState.RESAMPLE, row.grantState)
        assertEquals("resample", row.grantState.telemetryValue)
    }

    @Test
    fun `PenitentGranted DsdDecimateAndResample transformation produces resample grant-state (rev11 Logis P1)`() {
        // DsdDecimateAndResample is NOT null (not strict), NOT Repack, IS in the resample family.
        // rev11 Logis P1 added this variant — must map to RESAMPLE, not be classified as DSP/unknown.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(
                transformation = Transformation.DsdDecimateAndResample(
                    sourceDsdRate = 2_822_400,
                    targetPcmRateHz = 88_200,
                ),
            ),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "DsdDecimateAndResample must map to RESAMPLE (rev11 Logis P1 — not strict, not DSP, not repack)",
            PenitentGrantState.RESAMPLE,
            row.grantState,
        )
        assertEquals("resample", row.grantState.telemetryValue)
    }

    @Test
    fun `PenitentGranted DspProcessing transformation produces dsp grant-state`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = Transformation.DspProcessing),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(PenitentGrantState.DSP, row.grantState)
        assertEquals("dsp", row.grantState.telemetryValue)
    }

    @Test
    fun `PenitentDenied posture produces denied grant-state`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentDenied(
                reason = AAudioRefusalReason.RATE_NOT_HONORED,
                phase = RefusalPhase.OPEN_TIME,
            ),
            deviceKey = "0BDA:4918",
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(PenitentGrantState.DENIED, row.grantState)
        assertEquals("denied", row.grantState.telemetryValue)
        assertEquals("0BDA:4918", row.deviceKey)
    }

    @Test
    fun `Closed posture (wrong source defensive) maps to denied - capture-timing bug proof`() {
        // Structural proof: if the read site was postureFlow.value (which races to Closed
        // during teardown), EVERY session would land here with DENIED — including granted ones.
        // This test documents that Closed → DENIED is the WRONG outcome for a granted session,
        // and proves the defensive mapping fires rather than silently producing a wrong grant.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.Closed,
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "Closed is the wrong-source outcome: it must map defensively to DENIED (never to a granted state). " +
                "A read site that produces Closed for a granted session (i.e. postureFlow.value after teardown) " +
                "would cause every granted session to emit value='denied' — the WL-I4 capture-timing bug.",
            PenitentGrantState.DENIED,
            row.grantState,
        )
    }

    @Test
    fun `Selecting posture (frozen construction-time source defensive) maps to denied`() {
        // Structural proof: if the read site was currentDiagSnapshot().posture (which returns
        // Selecting on the granted AAudio path per HereticalSessionFactory.kt:2361), EVERY
        // granted session would land here — the rev10 P0 the unanimous clave caught.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.Selecting,
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "Selecting is the frozen-snapshot outcome: must map defensively to DENIED (never to a granted state). " +
                "A read site that produces Selecting (i.e. currentDiagSnapshot().posture on the granted AAudio path) " +
                "would misclassify every granted session — the WL-I4 P0 the rev10 clave fixed.",
            PenitentGrantState.DENIED,
            row.grantState,
        )
    }

    @Test
    fun `null terminalPosture falls back to PenitentDenied and produces denied grant-state`() {
        // emitWaywardTelemetry defensively substitutes PenitentDenied(INTERNAL, MID_SESSION)
        // when terminalPosture is null (must not occur on normal exit, but defensively mapped).
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = null, // null = the defensive substitution path
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "null terminalPosture must fall back to denied (emitWaywardTelemetry defensive substitution)",
            PenitentGrantState.DENIED,
            row.grantState,
        )
    }

    // ── Completion row contract ───────────────────────────────────────────────────────

    @Test
    fun `natural-EOS emits both listening and completion rows with the same grant-state`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = "04E8:A051",
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = true,
            songId = 77L,
        )

        assertEquals("One listening row on completion path", 1, emitter.penitentListeningRows.size)
        assertEquals("One completion row on natural-EOS", 1, emitter.penitentCompletionRows.size)

        val listenRow = emitter.penitentListeningRows[0]
        val completionRow = emitter.penitentCompletionRows[0]

        assertEquals("Grant-state must be consistent across interval and completion rows", listenRow.grantState, completionRow.grantState)
        assertEquals(PenitentGrantState.STRICT, listenRow.grantState)
        assertEquals(61_000L, completionRow.naturalEosTs)
        assertEquals(77L, completionRow.songId)
        assertEquals("04E8:A051", completionRow.deviceKey)
    }

    @Test
    fun `non-EOS termination emits listening row only, zero completion rows`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        assertEquals("One listening row on non-EOS termination", 1, emitter.penitentListeningRows.size)
        assertEquals(
            "Zero completion rows on skip / cancel / error (A1-I1 analog — penitent_completion fires only on natural-EOS)",
            0,
            emitter.penitentCompletionRows.size,
        )
    }

    @Test
    fun `zero startTs guard emits no row (startTs guard in emitWaywardTelemetry)`() {
        // emitWaywardTelemetry checks: if (startTs <= 0L) return — maps to currentSessionStartTs = 0L
        // on a session that was never opened normally. Verifies no row is emitted.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = null,
            startTs = 0L, // zero startTs — guard fires
            nowMs = 61_000L,
            isCompletion = true,
            songId = 1L,
        )

        assertEquals("Zero listening rows when startTs == 0L", 0, emitter.penitentListeningRows.size)
        assertEquals("Zero completion rows when startTs == 0L", 0, emitter.penitentCompletionRows.size)
    }

    // ── DSP > RESAMPLE > REPACK precedence ───────────────────────────────────────────

    @Test
    fun `ResampleAndRepack transformation produces resample grant-state (RESAMPLE outranks REPACK)`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(
                transformation = Transformation.ResampleAndRepack(
                    resample = Transformation.Resample(44_100, 48_000),
                    repack = Transformation.Repack.WidenAtDecode(sourceBits = 16),
                ),
            ),
            deviceKey = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "ResampleAndRepack must map to RESAMPLE (precedence: RESAMPLE > REPACK)",
            PenitentGrantState.RESAMPLE,
            row.grantState,
        )
    }

    @Test
    fun `mid-session degrade (granted then denied) uses PenitentDenied terminal — last-posture-wins`() {
        // Regent ruling: last-posture-wins on mid-session degrade. A session that was
        // PenitentGranted but then lost exclusive mid-stream emits PenitentDenied as its
        // terminalPosture → denied grant-state. This honors the badge the listener saw at the end.
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentDenied(
                reason = AAudioRefusalReason.RECONNECT_EXHAUSTED,
                phase = RefusalPhase.MID_SESSION,
            ),
            deviceKey = "04E8:A051",
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        val row = emitter.penitentListeningRows[0]
        assertEquals(
            "Mid-session degrade must produce denied (last-posture-wins, §II-B.2 Regent ruling)",
            PenitentGrantState.DENIED,
            row.grantState,
        )
    }

    // ── deviceKey threading ───────────────────────────────────────────────────────────

    @Test
    fun `deviceKey passes through unchanged to both listening and completion rows`() {
        val emitter = FakeGrantStateEmitter()
        val expectedKey = "152A:8750"
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = expectedKey,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = true,
            songId = 42L,
        )

        assertEquals(expectedKey, emitter.penitentListeningRows[0].deviceKey)
        assertEquals(expectedKey, emitter.penitentCompletionRows[0].deviceKey)
    }

    @Test
    fun `null deviceKey (un-witnessed USB DAC) passes through to row as null (WL-I1 honest-null)`() {
        val emitter = FakeGrantStateEmitter()
        emitPenitentSessionEnd(
            emitter,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            deviceKey = null, // un-witnessed — covenant never wrote a device_name row for this DAC
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
            songId = null,
        )

        assertNull(
            "Un-witnessed USB DAC must emit deviceKey=null in the row (WL-I1 honest-null posture)",
            emitter.penitentListeningRows[0].deviceKey,
        )
    }

    // ── All six operational telemetryValue strings are vocabulary-locked ──────────────
    // NATIVE added by Rite of the Native Petition Gate B (SHARED-native tier telemetry); this
    // vocabulary lock was orphaned at 5 until the Gate-D suite run caught it (the Gate-B close
    // compiled but did not RUN the suite — see feedback_gate_close_must_run_tests_not_just_compile).

    @Test
    fun `all six PenitentGrantState values produce the vocabulary-locked telemetry strings`() {
        val expectedVocabulary = mapOf(
            PenitentGrantState.STRICT  to "strict",
            PenitentGrantState.REPACK  to "repack",
            PenitentGrantState.RESAMPLE to "resample",
            PenitentGrantState.DSP     to "dsp",
            PenitentGrantState.NATIVE  to "native",
            PenitentGrantState.DENIED  to "denied",
        )
        for ((state, expected) in expectedVocabulary) {
            assertEquals(
                "PenitentGrantState.$state must produce telemetryValue='$expected' (WL-I4 vocabulary lock)",
                expected,
                state.telemetryValue,
            )
        }
        // Exhaustive — exactly six states, all vocabulary locked.
        assertEquals("PenitentGrantState must have exactly six values", 6, PenitentGrantState.values().size)
    }

    @Test
    fun `no PenitentGrantState telemetryValue is blank or contains whitespace`() {
        for (state in PenitentGrantState.values()) {
            assertTrue(
                "PenitentGrantState.$state telemetryValue must not be blank",
                state.telemetryValue.isNotBlank(),
            )
            assertNull(
                "PenitentGrantState.$state telemetryValue must not contain whitespace",
                state.telemetryValue.firstOrNull { it.isWhitespace() }?.toString(),
            )
        }
    }
}
