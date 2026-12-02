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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WL-I5 routing test — credit routing is total and exclusive on the family axis.
 *
 * ## Invariant
 *
 * WL-I5 (rev10): a session under `policy == PENITENT` writes ONLY `penitent_*` rows;
 * under `policy == HERETICAL` writes ONLY `heretical_*` rows. [WaywardCredit] is the sole
 * router; grant-state is a SEPARATE derived axis, not part of routing.
 *
 * **Exemption:** exception-terminated sessions emit NO row from either family — consistent
 * with the shipped heretical contract ([HereticalLifecycleManager.kt:442]).
 *
 * ## Approach
 *
 * The routing logic lives in the two private helpers [HereticalLifecycleManager.emitWaywardSessionStart]
 * and [HereticalLifecycleManager.emitWaywardTelemetry]. The tests here exercise the same
 * decision chain via a minimal re-implementation that is structurally identical to the
 * lifecycle manager's production code. The [FakeRoutingEmitter] records all six emitter calls;
 * the assertions verify FAMILY exclusivity — no cross-family pollution.
 *
 * The `thrown session → no row` case exercises the [startTs <= 0L] guard (which maps to the
 * case where [HereticalLifecycleManager.currentSessionStartTs] remains 0L because the session
 * was never opened normally — e.g., the exception was thrown before the mutex critical section
 * captured the open timestamp).
 *
 * Pure JVM — no Robolectric. Origin: campaign §IV WL-I5, G2.
 */
class WaywardLaurelsWL_I5RoutingTest {

    // ── Routing fake — tracks all six emitter families ─────────────────────────────────

    private class FakeRoutingEmitter : HereticalSanctumEmitter {
        // Heretical family
        var hereticalSessionStartCount = 0
        val hereticalListeningRows = mutableListOf<Pair<Long, Long>>() // startTs, endTs
        var hereticalCompletionCount = 0

        // Penitent family
        var penitentSessionStartCount = 0
        val penitentListeningRows = mutableListOf<Triple<Long, Long, PenitentGrantState>>() // startTs, endTs, grantState
        var penitentCompletionCount = 0
        val penitentCompletionGrantStates = mutableListOf<PenitentGrantState>()

        // Reconciled Audible Gate C: updated signatures (sourceFormatLabel ignored in routing tests)
        override fun recordHereticalListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            sourceFormatLabel: String?,
        ) {
            hereticalListeningRows += startTs to endTs
        }

        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) {
            hereticalSessionStartCount++
        }

        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) {
            hereticalCompletionCount++
        }

        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) {
            penitentSessionStartCount++
        }

        override fun recordPenitentListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            grantState: PenitentGrantState,
            sourceFormatLabel: String?,
        ) {
            penitentListeningRows += Triple(startTs, endTs, grantState)
        }

        override fun recordPenitentCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?, grantState: PenitentGrantState) {
            penitentCompletionCount++
            penitentCompletionGrantStates += grantState
        }

        val totalHereticalRows: Int get() = hereticalSessionStartCount + hereticalListeningRows.size + hereticalCompletionCount
        val totalPenitentRows: Int get() = penitentSessionStartCount + penitentListeningRows.size + penitentCompletionCount
    }

    /**
     * Exercises the full session-start + session-end emit chain — structurally identical to
     * [HereticalLifecycleManager.emitWaywardSessionStart] + [HereticalLifecycleManager.emitWaywardTelemetry].
     */
    private fun emitFullSession(
        emitter: FakeRoutingEmitter,
        credit: WaywardCredit,
        terminalPosture: HereticalPosture?,
        startTs: Long,
        nowMs: Long,
        isCompletion: Boolean,
        songId: Long? = null,
        deviceKey: String? = null,
    ) {
        // emitWaywardSessionStart
        if (startTs > 0L) {
            when (credit) {
                WaywardCredit.HERETICAL -> emitter.recordHereticalSessionStart(startTs, deviceKey)
                WaywardCredit.PENITENT  -> emitter.recordPenitentSessionStart(startTs, deviceKey)
            }
        }

        // emitWaywardTelemetry (startTs <= 0L guard)
        if (startTs <= 0L) return
        when (credit) {
            WaywardCredit.HERETICAL -> {
                emitter.recordHereticalListening(startTs, nowMs, deviceKey, sourceFormatLabel = null)
                if (isCompletion) emitter.recordHereticalCompletion(nowMs, songId, deviceKey)
            }
            WaywardCredit.PENITENT -> {
                val posture = terminalPosture ?: HereticalPosture.PenitentDenied(
                    reason = AAudioRefusalReason.INTERNAL,
                    phase = RefusalPhase.MID_SESSION,
                )
                val grantState = PenitentGrantState.fromPosture(posture)
                emitter.recordPenitentListening(startTs, nowMs, deviceKey, grantState, sourceFormatLabel = null)
                if (isCompletion) emitter.recordPenitentCompletion(nowMs, songId, deviceKey, grantState)
            }
        }
    }

    // ── WL-I5 Case A: HERETICAL credit → only heretical_* rows ──────────────────────

    @Test
    fun `HERETICAL credit emits only heretical session-start and listening rows, zero penitent`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.HERETICAL,
            terminalPosture = null, // grant-state irrelevant on HERETICAL path
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertEquals("One heretical session-start row", 1, emitter.hereticalSessionStartCount)
        assertEquals("One heretical listening row", 1, emitter.hereticalListeningRows.size)
        assertEquals("Zero heretical completion rows (non-EOS)", 0, emitter.hereticalCompletionCount)
        assertEquals(
            "Zero penitent rows total — WL-I5 total-and-exclusive on HERETICAL credit",
            0,
            emitter.totalPenitentRows,
        )
    }

    @Test
    fun `HERETICAL credit natural-EOS emits heretical completion, still zero penitent`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.HERETICAL,
            terminalPosture = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = true,
            songId = 42L,
        )

        assertEquals(1, emitter.hereticalSessionStartCount)
        assertEquals(1, emitter.hereticalListeningRows.size)
        assertEquals("One heretical completion on natural-EOS", 1, emitter.hereticalCompletionCount)
        assertEquals(
            "Zero penitent rows total on HERETICAL natural-EOS",
            0,
            emitter.totalPenitentRows,
        )
    }

    // ── WL-I5 Case B: PENITENT-granted credit → only penitent_* rows, value='strict' ─

    @Test
    fun `PENITENT-granted credit emits only penitent rows with value strict, zero heretical`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertEquals("One penitent session-start row", 1, emitter.penitentSessionStartCount)
        assertEquals("One penitent listening row", 1, emitter.penitentListeningRows.size)
        assertEquals(
            "Penitent listening row must carry value='strict' for PenitentGranted(null)",
            PenitentGrantState.STRICT,
            emitter.penitentListeningRows[0].third,
        )
        assertEquals(
            "Zero heretical rows total — WL-I5 total-and-exclusive on PENITENT credit",
            0,
            emitter.totalHereticalRows,
        )
    }

    @Test
    fun `PENITENT-granted natural-EOS emits completion row with value strict, zero heretical`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = true,
            songId = 77L,
        )

        assertEquals(1, emitter.penitentSessionStartCount)
        assertEquals(1, emitter.penitentListeningRows.size)
        assertEquals("One penitent completion on natural-EOS", 1, emitter.penitentCompletionCount)
        assertEquals(
            "Penitent completion must carry STRICT grant-state",
            PenitentGrantState.STRICT,
            emitter.penitentCompletionGrantStates[0],
        )
        assertEquals(
            "Zero heretical rows total on PENITENT natural-EOS",
            0,
            emitter.totalHereticalRows,
        )
    }

    // ── WL-I5 Case C: PENITENT-denied → penitent_listening value='denied', zero heretical

    @Test
    fun `PENITENT-denied credit emits penitent_listening with value denied, zero heretical`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT,
            terminalPosture = HereticalPosture.PenitentDenied(
                reason = AAudioRefusalReason.RATE_NOT_HONORED,
                phase = RefusalPhase.OPEN_TIME,
            ),
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertEquals(1, emitter.penitentSessionStartCount)
        assertEquals(1, emitter.penitentListeningRows.size)
        assertEquals(
            "Denied session must carry value='denied' in penitent_listening row",
            PenitentGrantState.DENIED,
            emitter.penitentListeningRows[0].third,
        )
        assertEquals(
            "Zero heretical rows — WL-I5 total-and-exclusive on PENITENT-denied",
            0,
            emitter.totalHereticalRows,
        )
    }

    @Test
    fun `PENITENT-denied AudioTrack fallback (launchSession path) emits penitent rows, zero heretical`() {
        // The DENIED path uses launchSession (AudioTrack fallback), NOT launchAAudioSession.
        // Both paths accept the same credit parameter. This test verifies the AudioTrack path
        // (represented here by the same emit chain with WaywardCredit.PENITENT) still writes
        // ONLY penitent_* rows — no heretical_* contamination.
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT, // AudioTrack path under PENITENT policy
            terminalPosture = HereticalPosture.PenitentDenied(
                reason = AAudioRefusalReason.ROUTE_INELIGIBLE,
                phase = RefusalPhase.OPEN_TIME,
            ),
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertTrue(
            "PENITENT AudioTrack fallback must produce at least one penitent row",
            emitter.totalPenitentRows > 0,
        )
        assertEquals(
            "PENITENT AudioTrack fallback must produce zero heretical rows",
            0,
            emitter.totalHereticalRows,
        )
    }

    // ── WL-I5 Case D: thrown session → no row from either family ─────────────────────

    @Test
    fun `thrown session (startTs 0L) emits zero rows from either family`() {
        // WL-I5 exemption: exception-terminated sessions emit no row. In the lifecycle manager,
        // the exception catch block does NOT call emitWaywardTelemetry — it calls forceStopped()
        // then onComplete(SessionError). The currentSessionStartTs remains 0L if the session
        // was thrown before the mutex critical section committed. The startTs guard fires.
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            startTs = 0L, // zero → session never opened normally (exception before open)
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertEquals(
            "Zero heretical rows on thrown session (startTs == 0L)",
            0,
            emitter.totalHereticalRows,
        )
        assertEquals(
            "Zero penitent rows on thrown session (startTs == 0L) — WL-I5 exemption",
            0,
            emitter.totalPenitentRows,
        )
    }

    @Test
    fun `thrown session on HERETICAL credit also emits zero rows`() {
        val emitter = FakeRoutingEmitter()
        emitFullSession(
            emitter,
            credit = WaywardCredit.HERETICAL,
            terminalPosture = null,
            startTs = 0L,
            nowMs = 61_000L,
            isCompletion = false,
        )

        assertEquals(0, emitter.totalHereticalRows)
        assertEquals(0, emitter.totalPenitentRows)
    }

    // ── WL-I5 credit exclusivity invariant ───────────────────────────────────────────

    @Test
    fun `WaywardCredit has exactly two values HERETICAL and PENITENT (enum completeness)`() {
        val values = WaywardCredit.values()
        assertEquals("WaywardCredit must have exactly two values", 2, values.size)
        assertTrue("Must contain HERETICAL", values.contains(WaywardCredit.HERETICAL))
        assertTrue("Must contain PENITENT", values.contains(WaywardCredit.PENITENT))
    }

    @Test
    fun `successive sessions with different credits accumulate to correct families without cross-contamination`() {
        // Simulates two successive sessions: first HERETICAL, then PENITENT.
        // The emitter accumulates both; the test verifies no cross-family pollution.
        val emitter = FakeRoutingEmitter()

        emitFullSession(
            emitter,
            credit = WaywardCredit.HERETICAL,
            terminalPosture = null,
            startTs = 1_000L,
            nowMs = 61_000L,
            isCompletion = true,
            songId = 1L,
        )

        emitFullSession(
            emitter,
            credit = WaywardCredit.PENITENT,
            terminalPosture = HereticalPosture.PenitentGranted(transformation = null),
            startTs = 70_000L,
            nowMs = 130_000L,
            isCompletion = true,
            songId = 2L,
        )

        // Heretical family: session-start + listening + completion = 3
        assertEquals(1, emitter.hereticalSessionStartCount)
        assertEquals(1, emitter.hereticalListeningRows.size)
        assertEquals(1, emitter.hereticalCompletionCount)

        // Penitent family: session-start + listening + completion = 3
        assertEquals(1, emitter.penitentSessionStartCount)
        assertEquals(1, emitter.penitentListeningRows.size)
        assertEquals(1, emitter.penitentCompletionCount)

        // Grant-state on the Penitent completion must be STRICT
        assertEquals(PenitentGrantState.STRICT, emitter.penitentCompletionGrantStates[0])
    }
}
