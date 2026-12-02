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

import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unbrokered Byte, Gate C cure wave W-C2 (Linguistica P0) — the
 * ratified teaching copy reaches the COLLAPSED bubble line through the
 * [SessionCreationDispatcher][com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]
 * path.
 *
 * Pre-cure wound: the dispatcher's DSD cold-start doors dispatched
 * `CoordinatorEvent.SessionTerminated(ERROR, reason.displayMessage())`, and
 * [PlaybackCoordinator]'s `humanizeRawError` had no arm matching the transcoding
 * phrasing — the copy collapsed to a generic "Playback error [E07]" bubble, with
 * the ratified teaching surviving only in tap-to-expand detail. The cure: the
 * doors dispatch `userVisibleCopy()` (wiring pinned by
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherGateCDsdColdStartGuardPinTest],
 * since that arm is not JVM-drivable end-to-end), and `humanizeRawError` renders
 * the copy's STANDALONE LEADING SENTENCE as the collapsed line, preserving the
 * full teaching copy in `detail` (tap-to-expand). No new dialog, no persistence.
 *
 * This test drives the REAL coordinator with exactly the strings the dispatcher
 * doors now dispatch.
 */
class PlaybackCoordinatorTranscodingTeachingCopyTest {

    private fun errorFor(raw: String): com.voxmachinaaudio.player.engine.EngineError {
        val c = PlaybackCoordinator()
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.ERROR, raw))
        return c.snapshot().errors.first()
    }

    @Test
    fun `conversion refusal surfaced via SessionTerminated collapses to the leading sentence naming the server as transformer`() {
        val copy = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/dsf",
            observed = "flac",
        ).userVisibleCopy()
        val err = errorFor(copy)

        assertEquals(
            "collapsed bubble line = standalone leading sentence + E15 designation",
            "This server is converting the stream. [${ErrorCode.NETWORK_PROBE_FAILED}]",
            err.summary,
        )
        assertTrue("the summary names the SERVER as the transformer", err.summary.contains("server"))
        assertFalse("never the generic collapse", err.summary.contains("Playback error"))
        assertEquals("full teaching copy preserved for tap-to-expand", copy, err.detail)
    }

    @Test
    fun `catalog-mismatch refusal collapses to its own leading sentence without asserting conversion`() {
        val copy = ProbeFailureReason.TranscodingRejected(
            advertised = "24-bit/96000Hz",
            observed = "16-bit/44100Hz",
            catalogMismatch = true,
        ).userVisibleCopy()
        val err = errorFor(copy)

        assertEquals(
            "The stream delivered does not match what the server's catalog declares for it. " +
                "[${ErrorCode.NETWORK_PROBE_FAILED}]",
            err.summary,
        )
        assertFalse(
            "numeric leg never asserts conversion (Regent ruling 2026-09-01)",
            err.summary.contains("convert", ignoreCase = true),
        )
        assertEquals(copy, err.detail)
    }

    @Test
    fun `compressed-DSD refusal from the W-C1 dispatcher door collapses to its leading sentence`() {
        val copy = ProbeFailureReason.UnsupportedContainerVariant(
            "Compressed DSD (DST) over a network stream is not supported — " +
                "the native decoder requires a local file. A local copy of the file would play.",
        ).userVisibleCopy()
        val err = errorFor(copy)

        assertEquals(
            "Compressed DSD (DST) over a network stream is not supported — " +
                "the native decoder requires a local file. [${ErrorCode.NETWORK_PROBE_FAILED}]",
            err.summary,
        )
        assertEquals(copy, err.detail)
    }
}
