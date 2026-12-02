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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [LibrarySyncManager] MediaStore `SELECTION` SQL fragment.
 *
 * Charter-adjacent invariant: **library completeness for niche formats.** The MediaStore
 * SELECTION OR-clause must keep WavPack/APE/AIFF/Opus visible even when the underlying
 * Android media framework does not classify them as music (IS_MUSIC=0). Standard formats
 * (mp3/wav/flac/m4a/ogg) MUST NOT appear in the MIME OR-clause — those gate on IS_MUSIC
 * exclusively, so ringtones / notifications / voice memos in those containers stay
 * excluded from the library.
 *
 * Salvaged by the Rite of the Minor Excisions (Gate 2, commit `6ef233fd1`) from a
 * suite that was deleted in the same commit. The coercion machinery is gone; these
 * SELECTION invariants are independent of coercion and remain load-bearing for the
 * library-visibility surface. (`git show 6ef233fd1` for the deletion record if the
 * original suite's full text is wanted.)
 */
class LibrarySyncManagerSelectionTest {

    /**
     * The SELECTION constant includes MIME_TYPE IN (...) for audio/x-wavpack, audio/wavpack,
     * audio/x-ape, audio/ape, audio/aiff, audio/x-aiff, audio/opus in addition to DSD MIMEs.
     * WavPack/APE/AIFF/Opus files appear in the library even when the underlying Android
     * media framework does not classify them as music.
     */
    @Test
    fun `SELECTION constant includes niche format MIME fallback for WavPack APE AIFF Opus`() {
        val selection = getSelectionString()

        // DSD — must remain present (Gate 0 baseline)
        assertTrue("DSD audio/dsf must be in SELECTION", selection.contains("audio/dsf"))
        assertTrue("DSD audio/dsd must be in SELECTION", selection.contains("audio/dsd"))

        // WavPack
        assertTrue("audio/x-wavpack must be in SELECTION", selection.contains("audio/x-wavpack"))
        assertTrue("audio/wavpack must be in SELECTION", selection.contains("audio/wavpack"))

        // APE / Monkey's Audio
        assertTrue("audio/x-ape must be in SELECTION", selection.contains("audio/x-ape"))
        assertTrue("audio/ape must be in SELECTION", selection.contains("audio/ape"))

        // AIFF
        assertTrue("audio/aiff must be in SELECTION", selection.contains("audio/aiff"))
        assertTrue("audio/x-aiff must be in SELECTION", selection.contains("audio/x-aiff"))

        // Opus
        assertTrue("audio/opus must be in SELECTION", selection.contains("audio/opus"))

        // IS_MUSIC gate still present for standard formats
        // (MediaStore constant evaluates to "is_music" in JVM).
        assertTrue("is_music clause must be in SELECTION",
            selection.contains("is_music", ignoreCase = true))
    }

    /**
     * The SELECTION query does NOT include 'audio/mpeg', 'audio/wav', etc. in the MIME
     * OR-clause — these standard formats gate on IS_MUSIC != 0 only. The user's library
     * is not polluted with system notification sounds, ringtones, or voice memos that
     * happen to be in standard audio formats.
     */
    @Test
    fun `SELECTION constant does NOT include standard format MIMEs in OR-clause`() {
        val selection = getSelectionString()

        // Standard formats must NOT appear in the MIME IN() clause
        assertFalse("audio/mpeg must NOT be in SELECTION MIME clause", selectionContainsMimeType(selection, "audio/mpeg"))
        assertFalse("audio/wav must NOT be in SELECTION MIME clause", selectionContainsMimeType(selection, "audio/wav"))
        assertFalse("audio/flac must NOT be in SELECTION MIME clause", selectionContainsMimeType(selection, "audio/flac"))
        assertFalse("audio/mp4 must NOT be in SELECTION MIME clause", selectionContainsMimeType(selection, "audio/mp4"))
        assertFalse("audio/vorbis must NOT be in SELECTION MIME clause", selectionContainsMimeType(selection, "audio/vorbis"))
    }

    // ---- Helpers ----

    private fun getSelectionString(): String = LibrarySyncManager.selectionForTest()

    private fun selectionContainsMimeType(selection: String, mimeType: String): Boolean {
        return selection.contains("'$mimeType'")
    }
}
