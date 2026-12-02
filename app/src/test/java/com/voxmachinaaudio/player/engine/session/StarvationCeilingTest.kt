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

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.ErrorCode

/**
 * Risen Wire Gate 6, stall-visibility wave — starvation-ceiling selection.
 *
 * Pins [PacedStreamingSession.starvationTimeoutNsFor] (pure companion function,
 * callable without Android/USB construction — same pattern as
 * [ClockSelectorSessionPolicyTest]):
 *
 * - LOCAL sessions keep the historical 5s fuse **byte-identical** — the
 *   stall-visibility wave must not perturb local starvation semantics.
 * - NETWORK sessions get the 30s transport-budget ceiling, matching the OkHttp
 *   streaming client's readTimeout so the transport layer (blocking read →
 *   bounded mid-stream reconnect) exhausts its own budget before the session
 *   declares death.
 *
 * The live `isNetworkSourced` provider feeding this function (wired at
 * adoption to `PrewarmController.isHttpUri(activeTrackUriString())`) and the
 * pacing-loop consumption sites are not unit-reachable without live USB
 * construction — that seam is owed to the Gate 6 device-proof.
 */
class StarvationCeilingTest {

    @Test
    fun `local sessions keep the historical 5s fuse byte-identical`() {
        assertEquals(5_000_000_000L, PacedStreamingSession.starvationTimeoutNsFor(networkSourced = false))
        assertEquals(
            PacedStreamingSession.STARVATION_TIMEOUT_NS,
            PacedStreamingSession.starvationTimeoutNsFor(networkSourced = false),
        )
    }

    @Test
    fun `network sessions get the 30s transport-budget ceiling`() {
        assertEquals(30_000_000_000L, PacedStreamingSession.starvationTimeoutNsFor(networkSourced = true))
        assertEquals(
            PacedStreamingSession.NETWORK_STARVATION_TIMEOUT_NS,
            PacedStreamingSession.starvationTimeoutNsFor(networkSourced = true),
        )
    }

    @Test
    fun `network ceiling matches the streaming client read-timeout budget`() {
        // The 30s figure is not arbitrary: it mirrors VoxNetworkModule.streamingClient's
        // 30s readTimeout (Amendment AP), so a blocked network read gets its full
        // transport chance (timeout → bounded reconnect) before the session dies.
        assertEquals(
            30_000L,
            PacedStreamingSession.NETWORK_STARVATION_TIMEOUT_NS / 1_000_000L,
        )
    }

    /**
     * TA1 (what tested): [PacedStreamingSession.starvationMessageFor] returns exactly
     *   "Decoder starvation: no frames for 5.0s" for a non-modulated session (byte-identical to the
     *   historical text); for a modulated session it returns a text that starts with
     *   [ErrorCode.MODULATED_STALL_MARKER], carries the elapsed seconds, and does NOT contain
     *   "starvation"; fed as an IllegalStateException to the dispatcher's humanizer the modulated text
     *   is E17 and the plain text is E02 (FILE_UNREADABLE).
     * TA2 (user-observable): A modulated stream that stops being fed is reported as a stalled stream
     *   (E17, cause-neutral: it says the stream stalled, never why), never as an unreadable file
     *   (E02); every other session reports exactly as before.
     * TA3 (semantics): Gate 2-B fuse-message selector (pure, pinned like starvationTimeoutNsFor);
     *   `charter.B2` (errors named by code); the E02 arm's behaviour for ordinary sessions is unmoved.
     */
    @Test
    fun `the fuse message speaks the stalled-stream voice only for a modulated session`() {
        val plain = PacedStreamingSession.starvationMessageFor(modulated = false, elapsedSeconds = "5.0")
        assertEquals("Decoder starvation: no frames for 5.0s", plain)

        val modulated = PacedStreamingSession.starvationMessageFor(modulated = true, elapsedSeconds = "5.0")
        assertTrue(modulated.startsWith(ErrorCode.MODULATED_STALL_MARKER))
        assertTrue(modulated.contains("5.0s"))
        assertFalse("must not carry the E02 arm's key", modulated.contains("starvation"))

        assertEquals(
            ErrorCode.MODULATED_STALL,
            SessionCreationDispatcher.humanizeSessionError(IllegalStateException(modulated)).code,
        )
        assertEquals(
            ErrorCode.FILE_UNREADABLE,
            SessionCreationDispatcher.humanizeSessionError(IllegalStateException(plain)).code,
        )
    }

    /**
     * TA1 (what tested): In PacedStreamingSession's code (comments stripped) exactly two
     *   `starvationMessageFor(isModulatedDsd,` call sites exist (the main-loop fuse and the
     *   drain-wait fuse), and no `"Decoder starvation: no frames` string literal remains outside the
     *   selector (the literal occurs once, in the selector).
     * TA2 (user-observable): Neither fuse can bypass the selector and report a modulated stall as an
     *   unreadable file.
     * TA3 (semantics): The pacing loop is not unit-reachable (FR-1: USB types), so the call sites are
     *   pinned at source level, the tier of `ModulatedBuilderWiringTest`.
     */
    @Test
    fun `both fuse sites take their message from the selector`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("engine/session/PacedStreamingSession.kt"))
        assertEquals(2, Regex("""starvationMessageFor\(\s*isModulatedDsd\s*,""").findAll(code).count())
        assertEquals(1, Regex("""Decoder starvation: no frames""").findAll(code).count())
    }
}
