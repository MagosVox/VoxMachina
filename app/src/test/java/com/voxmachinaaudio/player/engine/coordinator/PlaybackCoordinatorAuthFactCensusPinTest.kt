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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.TERMINAL_AUTH_HALT_RECAP
import com.voxmachinaaudio.player.engine.workflow.isAuthRejectionFact
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.reflect.KClass

/**
 * Census pin by SIGNATURE/content, not line number (this project's own census
 * discipline — see [com.voxmachinaaudio.player.engine.queue.DsdLaneAuthRejectedCopyWiringSourceGrepTest])
 * for [PlaybackCoordinator.humanizeRawError]'s auth-fact prefix rule.
 *
 * Rite of the Walked Seam, Gate 3, cure-wave-5 (P1, Logis + Reductor convergent
 * finding): the cure-wave-4 pin claimed a "by-construction / every variant goes
 * RED" guarantee it did NOT actually deliver — it drove a HAND-MAINTAINED
 * `List<Pair<String, ProbeFailureReason>>` through the routing chain, and
 * [ProbeFailureReason.isAuthRejectionFact]'s own `else -> false` meant a brand
 * new auth-fact sealed subtype could be added to [ProbeFailureReason] and this
 * pin would say nothing about it — silently green.
 *
 * This version enumerates [ProbeFailureReason::class.sealedSubclasses]
 * REFLECTIVELY rather than hand-listing the eight known variants. The single
 * [representativeInstanceFor] `when` still needs one construction arm per
 * class (constructor arguments — realm, httpCode, cause — cannot be
 * synthesized generically), but its `else` branch throws loudly rather than
 * silently skipping, and [the completeness test][`every ProbeFailureReason
 * sealed subclass has a representative instance wired`] asserts the wired set
 * equals the REFLECTIVELY DISCOVERED full set every run. A new sealed subtype
 * added to [ProbeFailureReason] with no arm here therefore fails that
 * completeness test immediately — it cannot silently reach the auth-fact
 * check below un-vetted, closing the exact gap the cure-wave-4 pin's KDoc
 * over-promised on.
 *
 * Also folds in what was the standalone `PlaybackCoordinatorAuthTeachingCopyTest`
 * (Reductor: the two classes duplicated coverage of the same seam — one
 * driving [ProbeFailureReason] instances through [PlaybackCoordinator], the
 * other doing the identical thing for a strict subset with exact-string
 * assertions). That class is DELETED; its two exact-summary cases live here
 * as rows in [expectedSummaryCases].
 *
 * **TRIPWIRE — cure-wave-7 (P2, Magos Errant): this pin guards per-TYPE, NOT
 * per-CONDITION.** The reflective completeness test drives ONE representative
 * instance per [ProbeFailureReason] sealed subclass ([representativeInstanceFor]),
 * so it proves each auth-fact TYPE routes to `NETWORK_PROBE_FAILED` at its one
 * representative. It does NOT enumerate CONDITIONS within a type — conditions
 * are not reflectable, and forcing un-enumerable machinery here would be false
 * coverage. Consequently, a future edit that widens
 * [ProbeFailureReason.isAuthRejectionFact] to make a NEW CONDITION on an
 * EXISTING class an auth fact — e.g. a `NetworkOpenFailed(httpCode == 407)`
 * Proxy-Authentication case alongside the current `httpCode == 401` — would be
 * exercised only at that class's existing representative (401) and could escape
 * both this pin and [PlaybackCoordinator.humanizeRawError]'s auth prefix arms.
 * Any such widening MUST, in the same change: (1) add the matching prefix arm to
 * [PlaybackCoordinator.humanizeRawError], AND (2) add a per-condition case here
 * (a dedicated instance at the new condition, asserted to route to
 * `NETWORK_PROBE_FAILED`), mirroring the existing httpCode-403 case
 * [`NetworkAuthRejected with httpCode 403 is an auth fact and routes to
 * NETWORK_PROBE_FAILED`].
 */
class PlaybackCoordinatorAuthFactCensusPinTest {

    private fun authCause(httpCode: Int) = NetworkInputStream.StreamAuthRejectedException(
        "Authentication rejected at open after one refresh and retry (HTTP $httpCode)",
        httpCode = httpCode,
    )

    /**
     * One representative instance per [ProbeFailureReason] sealed subclass.
     * Exhaustive by hand (constructor arguments cannot be synthesized
     * generically from a [KClass] alone) but backstopped by the completeness
     * test below, which walks [ProbeFailureReason::class.sealedSubclasses]
     * and fails if this `when` has no arm for a discovered class — so an
     * omission here is caught by the reflective enumeration, not by trusting
     * this list to stay hand-updated.
     */
    private fun representativeInstanceFor(kClass: KClass<out ProbeFailureReason>): ProbeFailureReason =
        when (kClass) {
            ProbeFailureReason.LocalCodecError::class ->
                ProbeFailureReason.LocalCodecError("decoder open failed")
            ProbeFailureReason.NetworkOpenFailed::class ->
                ProbeFailureReason.NetworkOpenFailed(httpCode = 401, message = "Unauthorized")
            ProbeFailureReason.NetworkAuthRequired::class ->
                ProbeFailureReason.NetworkAuthRequired(realm = "MyServer")
            ProbeFailureReason.NetworkError::class ->
                ProbeFailureReason.NetworkError(java.io.IOException("connection reset"))
            ProbeFailureReason.NetworkAuthRejected::class ->
                ProbeFailureReason.NetworkAuthRejected(cause = authCause(401), httpCode = 401)
            ProbeFailureReason.TranscodingRejected::class ->
                ProbeFailureReason.TranscodingRejected(advertised = "audio/flac", observed = "audio/mpeg")
            ProbeFailureReason.NetworkCodecError::class ->
                ProbeFailureReason.NetworkCodecError("unrecognized stream")
            ProbeFailureReason.UnsupportedContainerVariant::class ->
                ProbeFailureReason.UnsupportedContainerVariant(
                    "Compressed DSD (DST) over a network stream is not supported.",
                )
            else -> throw IllegalStateException(
                "no representative instance wired for $kClass -- a new ProbeFailureReason " +
                    "sealed subtype was added without a construction arm here; add one so " +
                    "this pin can drive it through the real classification/routing chain " +
                    "(Rite of the Walked Seam, Gate 3, cure-wave-5 completeness guarantee)",
            )
        }

    private fun errorFor(reason: ProbeFailureReason): EngineError = errorForRaw(reason.userVisibleCopy())

    /**
     * Drives an ARBITRARY raw coordinator-error string through the same
     * [PlaybackCoordinator] terminal-error seam [errorFor] uses, but WITHOUT
     * routing it through [ProbeFailureReason.userVisibleCopy] first. This is the
     * seam the rejection-ladder terse recap travels: [rejectionLadderHaltMessage]
     * returns a bare String (not a [ProbeFailureReason]'s copy), that String
     * reaches the coordinator via `addError`, and [PlaybackCoordinator.humanizeRawError]
     * must classify it. Tests that assert on the emitter's own output — rather
     * than on a reason's userVisibleCopy — must enter here.
     */
    private fun errorForRaw(raw: String): EngineError {
        val c = PlaybackCoordinator()
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.ERROR, raw))
        return c.snapshot().errors.first()
    }

    /**
     * Rite of the Walked Seam, Gate 3, TERMINAL-RECITAL cure (Logis P0 #2 — the
     * path-level proof artifact). The three preceding tests drive
     * [ProbeFailureReason.userVisibleCopy] strings through the coordinator; NONE
     * of them exercise the OTHER auth string that reaches
     * [PlaybackCoordinator.humanizeRawError] — the rejection-ladder's terse
     * fourth-recital recap, which is [rejectionLadderHaltMessage]'s own return
     * value, not any reason's copy. Before this rite that recap was the full
     * `userVisibleCopy()` (whose leading sentence an existing arm recognised);
     * the terse-recap ruling shortened it to [TERMINAL_AUTH_HALT_RECAP], a
     * literal that matched NO arm of [PlaybackCoordinator.humanizeRawError] and
     * therefore fell to `else -> "Playback error"` ([ErrorCode.PLAYBACK_ERROR]) —
     * silently demoting a genuine consecutive-auth-rejection halt to an
     * unclassified bubble, the exact WS-I4 breach Gate 3 exists to cure.
     *
     * This test drives the ACTUAL emitter output — `rejectionLadderHaltMessage(
     * allAuthRejections = true, rejectionReason = <an auth reason>)` — through the
     * whole real seam (`rejectionLadderHaltMessage → addError → humanizeRawError
     * → EngineError`) and asserts it classifies as [ErrorCode.NETWORK_PROBE_FAILED],
     * never the generic bubble. Emitter and classifier both key off the single
     * shared [TERMINAL_AUTH_HALT_RECAP] constant, so this pin also fails loudly if
     * either side is reworded independently and they drift.
     */
    @Test
    fun `the rejection-ladder terse terminal recap routes through humanizeRawError to NETWORK_PROBE_FAILED, not the generic Playback error`() {
        val raw = rejectionLadderHaltMessage(
            allAuthRejections = true,
            rejectionReason = ProbeFailureReason.NetworkAuthRejected(cause = authCause(401), httpCode = 401),
        )
        assertEquals(
            "sanity: the all-auth terminal recital must be the shared TERMINAL_AUTH_HALT_RECAP " +
                "constant -- if this drifted, emitter and humanizeRawError classifier no longer " +
                "point at one literal and the WS-I4 classification below is not actually proven",
            TERMINAL_AUTH_HALT_RECAP,
            raw,
        )
        val err = errorForRaw(raw)
        assertEquals(
            "the terse terminal auth recap must classify as an auth fact (NETWORK_PROBE_FAILED) " +
                "across the full rejectionLadderHaltMessage -> humanizeRawError seam -- if this " +
                "went RED the terse recap fell through to the generic PLAYBACK_ERROR bubble, the " +
                "WS-I4 regression this gate cures; fix requires the matching prefix arm in " +
                "PlaybackCoordinator.humanizeRawError keyed off collapsedLeadingSentence(TERMINAL_AUTH_HALT_RECAP)",
            ErrorCode.NETWORK_PROBE_FAILED,
            err.code,
        )
        assertFalse(
            "the terse terminal auth recap must never collapse to the generic unclassified error",
            err.summary.contains("Playback error"),
        )
    }

    @Test
    fun `every ProbeFailureReason sealed subclass has a representative instance wired`() {
        val allSubclasses = ProbeFailureReason::class.sealedSubclasses.toSet()
        val wiredSubclasses = allSubclasses.filter {
            runCatching { representativeInstanceFor(it) }.isSuccess
        }.toSet()
        assertEquals(
            "every ProbeFailureReason sealed subclass must have a representative " +
                "construction arm in representativeInstanceFor() -- missing: " +
                (allSubclasses - wiredSubclasses).map { it.simpleName },
            allSubclasses,
            wiredSubclasses,
        )
    }

    @Test
    fun `every isAuthRejectionFact cohort member -- discovered by reflection, not a hand list -- routes to NETWORK_PROBE_FAILED`() {
        val authFactMembers = ProbeFailureReason::class.sealedSubclasses
            .map { representativeInstanceFor(it) }
            .filter { it.isAuthRejectionFact() }

        assertTrue(
            "expected at least one auth-fact member in the reflectively-enumerated cohort " +
                "-- if this is empty, isAuthRejectionFact() or the representative instances " +
                "have drifted out of sync",
            authFactMembers.isNotEmpty(),
        )

        for (reason in authFactMembers) {
            val err = errorFor(reason)
            assertEquals(
                "${reason::class.simpleName}'s userVisibleCopy leading sentence must route to " +
                    "NETWORK_PROBE_FAILED, not fall through to the generic PLAYBACK_ERROR bubble " +
                    "-- if this went RED, a new or reworded auth leading sentence needs an arm " +
                    "in PlaybackCoordinator.humanizeRawError's auth prefix rule",
                ErrorCode.NETWORK_PROBE_FAILED,
                err.code,
            )
        }
    }

    @Test
    fun `a NetworkOpenFailed with httpCode other than 401 is NOT an auth fact and stays off the auth prefix rule`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(httpCode = 500, message = "Internal Server Error")
        assertFalse(reason.isAuthRejectionFact())
    }

    /**
     * Rite of the Walked Seam, Gate 3, cure-wave-6 (P2 optional): the routing
     * test above (`every isAuthRejectionFact cohort member ... routes to
     * NETWORK_PROBE_FAILED`) drives one representative instance per
     * [ProbeFailureReason] sealed subclass — for [ProbeFailureReason.NetworkAuthRejected]
     * that representative is httpCode=401 ([representativeInstanceFor]), so the
     * 403 leg of [ProbeFailureReason.NetworkAuthRejected]'s own `isAuthRejectionFact`
     * arm (unconditional `true` regardless of httpCode, unlike the httpCode==401
     * qualifier on [ProbeFailureReason.NetworkOpenFailed]'s arm) was untested.
     * A credential presented and refused after refresh-and-retry can surface as
     * 403 Forbidden on some servers, not only 401 Unauthorized — this pin drives
     * that leg through the real routing chain.
     */
    @Test
    fun `NetworkAuthRejected with httpCode 403 is an auth fact and routes to NETWORK_PROBE_FAILED`() {
        val reason = ProbeFailureReason.NetworkAuthRejected(cause = authCause(403), httpCode = 403)
        assertTrue(
            "NetworkAuthRejected must be an auth fact regardless of httpCode",
            reason.isAuthRejectionFact(),
        )
        val err = errorFor(reason)
        assertEquals(
            "NetworkAuthRejected(httpCode=403)'s userVisibleCopy leading sentence must route " +
                "to NETWORK_PROBE_FAILED, not fall through to the generic PLAYBACK_ERROR bubble",
            ErrorCode.NETWORK_PROBE_FAILED,
            err.code,
        )
    }

    // -------------------------------------------------------------------
    // Folded from the deleted PlaybackCoordinatorAuthTeachingCopyTest
    // (Reductor, cure-wave-5): exact-string teaching-copy coverage for the
    // two NetworkAuthRequired cohort members, as rows here rather than a
    // duplicate standalone class covering the same seam.
    // -------------------------------------------------------------------

    private data class ExpectedSummaryCase(
        val label: String,
        val reason: ProbeFailureReason,
        val expectedSummary: String,
    )

    private val expectedSummaryCases = listOf(
        ExpectedSummaryCase(
            "NetworkAuthRequired(realm='MyServer')",
            ProbeFailureReason.NetworkAuthRequired(realm = "MyServer"),
            "Authentication was declined by 'MyServer'. [${ErrorCode.NETWORK_PROBE_FAILED}]",
        ),
        ExpectedSummaryCase(
            "NetworkAuthRequired(realm=null)",
            ProbeFailureReason.NetworkAuthRequired(realm = null),
            "The server declined this stream's authentication. [${ErrorCode.NETWORK_PROBE_FAILED}]",
        ),
    )

    @Test
    fun `NetworkAuthRequired realm-bearing and no-realm halts route to NETWORK_PROBE_FAILED with the exact ratified summary, never the generic Playback error`() {
        for (case in expectedSummaryCases) {
            val err = errorFor(case.reason)
            assertEquals(
                "${case.label}: collapsed bubble line must equal the ratified summary",
                case.expectedSummary,
                err.summary,
            )
            assertFalse(
                "${case.label}: the WS-I4 breach this rite cures -- a realm-bearing or no-realm " +
                    "auth fact must never collapse to the generic unclassified error",
                err.summary.contains("Playback error"),
            )
            assertEquals(
                "${case.label}: full teaching copy preserved for tap-to-expand",
                case.reason.userVisibleCopy(),
                err.detail,
            )
        }
    }
}
