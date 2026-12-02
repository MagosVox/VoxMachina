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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Walked Seam — Gate 7 (NT-I6, "The Whole Witness") pure-mapper tests.
 *
 * Pins the two-state [TranscodingVerdict] → value/verified mapping (Regent-ruled verbatim
 * copy strings, §7), the null-gate, the unreachable-Transcoded exhaustiveness arm, AND the
 * cross-track identity gate ([TranscodeRowDerivation.verdictForCurrentTrack]) that closes the
 * G7 Veritas Scrutator P1 torn-publish window — the boundary-effect coverage the Logis P0 asked
 * for, exercised here as a pure JVM function without a Compose runtime.
 */
class TranscodeRowDerivationTest {

    @Test
    fun `Clean maps to the ruled verified string and verified true`() {
        val content = TranscodeRowDerivation.derive(TranscodingVerdict.Clean)
        assertEquals("Verified — no transcode evidence", content?.value)
        assertTrue(content?.verified == true)
    }

    @Test
    fun `Unverifiable maps to the ruled could-not-verify string and verified false`() {
        val content = TranscodeRowDerivation.derive(TranscodingVerdict.Unverifiable)
        assertEquals("Could not verify", content?.value)
        assertFalse(content?.verified ?: true)
    }

    @Test
    fun `Transcoded maps to null -- structurally unreachable in production, row renders nothing`() {
        val transcoded = TranscodingVerdict.Transcoded(advertised = "audio/flac", observed = "audio/mpeg")
        assertNull(TranscodeRowDerivation.derive(transcoded))
    }

    @Test
    fun `null verdict maps to null -- the local-file session visibility gate`() {
        assertNull(TranscodeRowDerivation.derive(null))
    }

    // ---- Cross-track identity gate (Scrutator P1 torn-window cure) ----

    @Test
    fun `verdict passes through when the workflow URI matches the current track`() {
        val v = TranscodingVerdict.Clean
        val out = TranscodeRowDerivation.verdictForCurrentTrack(
            workflowTrackUri = "http://server/stream/A",
            currentTrackUri = "http://server/stream/A",
            verdict = v,
        )
        assertSame(v, out)
    }

    @Test
    fun `stale verdict is dropped when the workflow URI is for a different track -- the torn window`() {
        // The torn publish: source has advanced to the new (local) track, but `workflow` still
        // carries the prior network track's Clean verdict. The row must NOT paint "Verified"
        // onto a track the network witness never saw.
        val out = TranscodeRowDerivation.verdictForCurrentTrack(
            workflowTrackUri = "http://server/stream/PRIOR",
            currentTrackUri = "content://local/media/42",
            verdict = TranscodingVerdict.Clean,
        )
        assertNull(out)
    }

    @Test
    fun `verdict is dropped when the workflow has no track URI`() {
        assertNull(
            TranscodeRowDerivation.verdictForCurrentTrack(
                workflowTrackUri = null,
                currentTrackUri = "http://server/stream/A",
                verdict = TranscodingVerdict.Clean,
            )
        )
    }

    @Test
    fun `verdict is dropped when there is no current track URI`() {
        assertNull(
            TranscodeRowDerivation.verdictForCurrentTrack(
                workflowTrackUri = "http://server/stream/A",
                currentTrackUri = null,
                verdict = TranscodingVerdict.Clean,
            )
        )
    }

    @Test
    fun `two null URIs do not match -- a null-null coincidence must not admit a verdict`() {
        // Guards against the `== ` shortcut treating (null, null) as a match: both-absent is
        // NOT "same track", so a resident verdict must still be dropped.
        assertNull(
            TranscodeRowDerivation.verdictForCurrentTrack(
                workflowTrackUri = null,
                currentTrackUri = null,
                verdict = TranscodingVerdict.Clean,
            )
        )
    }
}
