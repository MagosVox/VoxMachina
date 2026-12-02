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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Pins [rejectionLadderHaltMessage], the pure predicate extracted from
 * [QueueEventBridge]'s rejection-ladder halt-message construction so it is
 * directly unit-testable without an Android [android.content.Context] (see
 * [DsdFailureDispatchTest]'s own class KDoc on why [QueueEventBridge] itself
 * cannot be constructed in a JVM unit test).
 *
 * RED before CURE-WAVE-1 Cure 4: the halt message at the ladder's threshold
 * was a hardcoded literal, "No compatible tracks found. Playback halted." —
 * cause-blind, fired even when all three preceding skip cards taught the
 * exact same auth fact the listener had just read (governing invariant
 * WS-I4). GREEN after: three consecutive auth-rejection skips route through
 * this predicate to an auth-fact halt instead of the cause-blind generic.
 *
 * Rite of the Walked Seam, Gate 3 TERMINAL-RECITAL ruling (Regent 2026-09-13):
 * the auth branch is now the terse terminal recap "Authentication continues to
 * be declined. Playback halted." — NOT a fourth recitation of the full teaching
 * paragraph. The full auth-fact teaching (realm, re-enter credentials, proxy
 * recourse, and the 401-vs-403 distinction) is carried by the three preceding
 * per-rejection surfaces via [ProbeFailureReason.userVisibleCopy]; this fourth/
 * terminal recital only confirms the auth fact and the terminal state. WS-I4
 * still holds — the halt reaches the listener AS AN AUTH FACT. This class pins
 * only the EMITTER's output string; that the terse recap actually CLASSIFIES as
 * an auth fact (NETWORK_PROBE_FAILED, not the generic bubble) across the full
 * `rejectionLadderHaltMessage → humanizeRawError → EngineError` seam is the
 * path-level proof in
 * [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinatorAuthFactCensusPinTest]'s
 * `the rejection-ladder terse terminal recap routes through humanizeRawError`
 * test — the two together are the WS-I4 guarantee (emitter and classifier both
 * key off the shared [com.voxmachinaaudio.player.engine.workflow.TERMINAL_AUTH_HALT_RECAP]
 * constant so they cannot drift). The terminal recap is deliberately
 * format-agnostic (401 and 403 render identically here); the 401-vs-403
 * distinction lives in recitals 1-3, not the terminal.
 */
class RejectionLadderHaltMessageTest {

    private val authReason = ProbeFailureReason.NetworkAuthRejected(
        cause = NetworkInputStream.StreamAuthRejectedException(
            "Authentication rejected at open after one refresh and retry (HTTP 401)",
        ),
    )

    @Test
    fun `all three consecutive rejections auth-rejection-bearing -- halt message is the terse terminal auth-recap`() {
        val message = rejectionLadderHaltMessage(allAuthRejections = true, rejectionReason = authReason)
        assertEquals(
            "the terminal recital is the terse auth-recap (Regent 2026-09-13), not a " +
                "fourth recitation of the full teaching paragraph; it names the auth fact " +
                "and the terminal state, got: $message",
            "Authentication continues to be declined. Playback halted.",
            message,
        )
    }

    @Test
    fun `not all rejections auth-rejection-bearing -- halt message stays the generic pre-Cure-4 copy`() {
        val message = rejectionLadderHaltMessage(allAuthRejections = false, rejectionReason = authReason)
        assertEquals("No compatible tracks found. Playback halted.", message)
    }

    @Test
    fun `allAuthRejections true but no typed reason available -- falls back to the generic copy defensively`() {
        val message = rejectionLadderHaltMessage(allAuthRejections = true, rejectionReason = null)
        assertEquals("No compatible tracks found. Playback halted.", message)
    }

    @Test
    fun `a format-mismatch reason with allAuthRejections false never surfaces auth copy`() {
        val message = rejectionLadderHaltMessage(
            allAuthRejections = false,
            rejectionReason = ProbeFailureReason.LocalCodecError("unsupported format"),
        )
        assertEquals("No compatible tracks found. Playback halted.", message)
    }

    // -------------------------------------------------------------------------
    // Rite of the Walked Seam, Gate 3 TERMINAL-RECITAL ruling (Regent 2026-09-13)
    // — the terminal recap is deliberately FORMAT-AGNOSTIC. Before the ruling the
    // terminal halt re-recited the full 401-vs-403-specific teaching paragraph a
    // fourth time; now it confirms the auth fact tersely, identically for both
    // codes. The 401-vs-403 distinction (cure-wave-3) is preserved UPSTREAM in
    // recitals 1-3 via [ProbeFailureReason.userVisibleCopy], not at this terminal.
    // This test pins that a 403 all-auth run yields the SAME terse terminal recap
    // as a 401 run — the intended flattening, not a regression of the distinction.
    // -------------------------------------------------------------------------

    private val authReason403 = ProbeFailureReason.NetworkAuthRejected(
        cause = NetworkInputStream.StreamAuthRejectedException(
            "Authentication rejected at open after one refresh and retry (HTTP 403)",
            httpCode = 403,
        ),
        httpCode = 403,
    )

    @Test
    fun `403 all-auth run yields the SAME terse terminal recap as 401 -- distinction lives upstream in recitals 1-3`() {
        val message401 = rejectionLadderHaltMessage(allAuthRejections = true, rejectionReason = authReason)
        val message403 = rejectionLadderHaltMessage(allAuthRejections = true, rejectionReason = authReason403)

        assertEquals(
            "the terminal recap is format-agnostic by ruling — 403 renders the same terse " +
                "terminal as 401, got 403: $message403",
            "Authentication continues to be declined. Playback halted.",
            message403,
        )
        assertEquals(
            "401 and 403 terminal recaps must be identical (the distinction is upstream)",
            message401,
            message403,
        )
        assertFalse(
            "the terse terminal recap must never carry the header-forwarding recourse",
            message403.contains("confirm the proxy forwards the Authorization header"),
        )
    }
}
