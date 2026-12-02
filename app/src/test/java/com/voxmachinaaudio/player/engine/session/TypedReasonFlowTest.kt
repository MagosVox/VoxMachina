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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.workflow.NetworkPipelineOpenException
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Path-level proof artifact for Gate 1 — 1A.
 *
 * Verifies that [SessionCreationDispatcher.humanizeSessionError] preserves a typed
 * [ProbeFailureReason] when the incoming exception is a [NetworkPipelineOpenException].
 * This is the functional equivalent of the end-to-end path:
 *
 *   ProbeOutcome.Failed(reason) →
 *   throw NetworkPipelineOpenException(reason) (at QueueEventBridge prefetch/prewarm path) →
 *   SessionCreationDispatcher.humanizeSessionError(e) →
 *   EngineError(typedReason = reason)
 *
 * QueueEventBridge cannot be instantiated in JVM tests (requires android.content.Context).
 * [SessionCreationDispatcher.humanizeSessionError] is a pure companion-object function
 * with no Android dependencies — fully testable at JVM level.
 *
 * Network UX Gate 1 — 1A acceptance criteria.
 *
 * **DSD parse path testability note (post-audit P1-α):**
 *
 * The direct DSD-parse failure path in [QueueEventBridge]'s cold-start probe-failed door calls
 * `addCoordinatorEngineError(EngineError(typedReason = dsdParseFailure))` directly — it
 * does NOT go through [SessionCreationDispatcher.humanizeSessionError]. That path requires
 * Android Context to instantiate [QueueEventBridge] and is not testable at JVM unit level.
 * The cold-start doors are chain-pinned in QueueEventBridgeDoubtedTongueSeamTest.
 *
 * The test `humanizeSessionError preserves typed reason for UnsupportedContainerVariant` below
 * covers the adjacent [SessionCreationDispatcher.humanizeSessionError] fast-path for
 * [ProbeFailureReason.UnsupportedContainerVariant]
 * (i.e., when the variant arrives wrapped in a [NetworkPipelineOpenException] from the
 * prewarm / orchestrator probe paths). It demonstrates the type survives the serialization
 * boundary available to JVM tests.
 *
 * TODO: Add an instrumented integration test exercising [QueueEventBridge]'s cold-start
 *   probe-failed door directly —
 *   trigger a DST-compressed DFF cold start on a test stream and assert the resulting
 *   [PlaybackViewModel._engineError] carries [ProbeFailureReason.UnsupportedContainerVariant]
 *   as [com.voxmachinaaudio.player.engine.EngineError.typedReason]. (Post-audit P1-α
 *   follow-up; blocked on network-test infrastructure.)
 */
class TypedReasonFlowTest {

    // -------------------------------------------------------------------------
    // NetworkOpenFailed — SSRF case
    // -------------------------------------------------------------------------

    @Test
    fun `humanizeSessionError preserves typed reason for NetworkOpenFailed SSRF`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(
            httpCode = 403,
            message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNotNull("typedReason must be non-null for NetworkPipelineOpenException", error.typedReason)
        assertEquals(reason, error.typedReason)
        assertEquals(ErrorCode.NETWORK_PROBE_FAILED, error.code)
    }

    @Test
    fun `humanizeSessionError NetworkOpenFailed SSRF bypasses humanizeRawError string patterns`() {
        val reason = ProbeFailureReason.NetworkOpenFailed(
            httpCode = 403,
            message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        // Must NOT collapse to generic E07 "Playback error"
        assertTrue(
            "SSRF probe failure must not produce generic E07",
            error.code != ErrorCode.PLAYBACK_ERROR,
        )
        // Summary must contain the SSRF user copy, not a raw exception class name.
        // Rite of the Walked Seam, Gate 3, cure-wave-5 (Linguistica-ratified) retired
        // the older "redirected to an address outside the local network" phrasing for
        // the redirect-agnostic wording in ProbeFailureReason.userVisibleCopy() — this
        // fixture drifted from that sealed copy change. See that function's KDoc.
        assertTrue(
            "Summary must contain SSRF copy",
            error.summary.contains("This address is outside the local network"),
        )
    }

    // -------------------------------------------------------------------------
    // NetworkAuthRequired — typed reason preserved
    // -------------------------------------------------------------------------

    @Test
    fun `humanizeSessionError preserves typed reason for NetworkAuthRequired`() {
        val reason = ProbeFailureReason.NetworkAuthRequired(realm = "MediaServer")
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNotNull("typedReason must be non-null", error.typedReason)
        assertEquals(reason, error.typedReason)
        assertEquals(ErrorCode.NETWORK_PROBE_FAILED, error.code)
    }

    // -------------------------------------------------------------------------
    // NetworkError — typed reason preserved
    // -------------------------------------------------------------------------

    @Test
    fun `humanizeSessionError preserves typed reason for NetworkError`() {
        val cause = RuntimeException("connection reset")
        val reason = ProbeFailureReason.NetworkError(cause = cause)
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNotNull("typedReason must be non-null", error.typedReason)
        assertEquals(reason, error.typedReason)
        assertEquals(ErrorCode.NETWORK_PROBE_FAILED, error.code)
    }

    // -------------------------------------------------------------------------
    // Non-NetworkPipelineOpenException — typedReason remains null
    // -------------------------------------------------------------------------

    @Test
    fun `humanizeSessionError leaves typedReason null for non-network exceptions`() {
        val exception = IllegalStateException("some engine state violation")
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNull(
            "typedReason must be null for non-NetworkPipelineOpenException",
            error.typedReason,
        )
    }

    @Test
    fun `humanizeSessionError leaves typedReason null for raw Exception`() {
        val exception = Exception("Playback error")
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNull("typedReason must be null for generic Exception", error.typedReason)
    }

    // -------------------------------------------------------------------------
    // TranscodingRejected — typed reason preserved
    // -------------------------------------------------------------------------

    @Test
    fun `humanizeSessionError preserves typed reason for TranscodingRejected`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNotNull("typedReason must be non-null for TranscodingRejected", error.typedReason)
        assertEquals(reason, error.typedReason)
    }

    /**
     * Unbrokered Byte Gate C, W-C7-bis (Linguistica re-verify P0): the
     * [NetworkPipelineOpenException] fast-path door applies the Gate 5
     * collapsed-bubble split — `summary` carries the copy's standalone leading
     * sentence (plus the E15 designation), `detail` carries the FULL teaching
     * copy so tap-to-expand continues the sentence the listener started
     * reading. Pre-cure, `summary` held the full multi-sentence copy
     * (mid-sentence truncation at one line) while `detail` held
     * `displayMessage()` — a different diagnostic voice.
     */
    @Test
    fun `humanizeSessionError door collapses summary to leading sentence and details the full teaching copy`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        val error = SessionCreationDispatcher.humanizeSessionError(NetworkPipelineOpenException(reason))

        assertEquals(
            "collapsed bubble line = standalone leading sentence + E15 designation",
            "This server is converting the stream. [${ErrorCode.NETWORK_PROBE_FAILED}]",
            error.summary,
        )
        assertEquals(
            "full teaching copy preserved for tap-to-expand",
            reason.userVisibleCopy(),
            error.detail,
        )
    }

    @Test
    fun `humanizeSessionError door collapses the catalog-mismatch copy to its own leading sentence`() {
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        )
        val error = SessionCreationDispatcher.humanizeSessionError(NetworkPipelineOpenException(reason))

        assertEquals(
            "The stream delivered does not match what the server's catalog declares for it. " +
                "[${ErrorCode.NETWORK_PROBE_FAILED}]",
            error.summary,
        )
        assertEquals(reason.userVisibleCopy(), error.detail)
    }

    // -------------------------------------------------------------------------
    // UnsupportedContainerVariant — DSD parse path (post-audit P1-α)
    // -------------------------------------------------------------------------

    /**
     * Proof that [ProbeFailureReason.UnsupportedContainerVariant] is preserved as a typed
     * reason through [SessionCreationDispatcher.humanizeSessionError].
     *
     * This covers the [NetworkPipelineOpenException] fast-path (prewarm / orchestrator probe
     * routes). The direct [QueueEventBridge] path calls `addCoordinatorEngineError` with
     * `typedReason = dsdParseFailure` and cannot be exercised at JVM level — see the class
     * KDoc TODO for the required instrumented follow-up.
     *
     * TA1 (what tested): Builds the open exception carrying an unsupported-container reason,
     *   hands it to the session error humanizer, and asserts the returned error keeps that exact
     *   reason attached, carries the container-refusal code (the second of the two codes the
     *   humanizer can choose between for a typed reason), and that its one-line summary ends with
     *   that same code in square brackets.
     *
     * TA2 (user-observable): When a track's file is refused because its container is unsupported,
     *   the error the listener is shown is tagged as a refusal of that one track, and not as a
     *   connection or server fault, so the listener is not sent chasing their network or server.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-3 as amended at the G2 Veritas
     *   (S-R1: a refused container takes the container-refusal code on either lane, keyed on the
     *   reason, never the link-fault code). Re-cut under ruling S-R11, 2026-10-17, for the shared
     *   code selector; the other typed reasons keep the link-fault code in the sibling tests above.
     */
    @Test
    fun `humanizeSessionError preserves typed reason for UnsupportedContainerVariant`() {
        val reason = ProbeFailureReason.UnsupportedContainerVariant(
            message = "DST-compressed DFF not supported",
        )
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertNotNull("typedReason must be non-null for UnsupportedContainerVariant", error.typedReason)
        assertEquals(reason, error.typedReason)
        assertEquals(ErrorCode.SKIP_DSD_CONTAINER_REFUSED, error.code)
        assertTrue(
            "Summary must end with the [E35] suffix: ${error.summary}",
            error.summary.endsWith("[${ErrorCode.SKIP_DSD_CONTAINER_REFUSED}]"),
        )
    }

    @Test
    fun `humanizeSessionError UnsupportedContainerVariant summary contains variant message`() {
        val variantMsg = "DST-compressed DFF not supported"
        val reason = ProbeFailureReason.UnsupportedContainerVariant(message = variantMsg)
        val exception = NetworkPipelineOpenException(reason)
        val error = SessionCreationDispatcher.humanizeSessionError(exception)

        assertTrue(
            "Summary must contain the variant message (userVisibleCopy forwards it)",
            error.summary.contains(variantMsg),
        )
    }
}
