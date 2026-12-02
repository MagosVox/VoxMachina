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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for the Rite of the Capable Witness — forge-witnessed MIME correction at
 * MediaStore cursor extraction.
 *
 * The defect: most ROMs label a `.opus` file with the generic container MIME `audio/ogg`
 * (Opus is Ogg-contained). On the capable ingest tier (Tier 1/2) that raw OEM MIME was
 * persisted verbatim — bypassing the Annalist's [FilesystemScanPolicy.NICHE_EXTENSIONS]
 * witness (Gate Invariant I3) — so the Library Format chip rendered "OGG" for an Opus file.
 *
 * The fix routes the cursor MIME through [witnessedMimeType], which prefers the unambiguous
 * file-extension witness over the OEM MIME for the niche-extension set. This mirrors the
 * MS-seed NICHE-first precedence and the sibling `containerFormat` extension witness on the
 * same cursor row.
 *
 * Per Regent Option-1 ruling (2026-05-10): exercise the extracted pure function directly,
 * bypassing cursor-row construction entirely — pure-JVM Cursor stubs cannot drive
 * `queryMediaStoreSongs` end-to-end without Robolectric (Forgiving Query precedent,
 * `LibrarySyncManagerDsdBitDepthTest` sibling).
 *
 * Rite of the Capable Witness — G1.
 */
class LibrarySyncManagerOpusWitnessTest {

    // =========================================================================
    // .opus — the defect: OEM ogg-family MIME overridden to audio/opus
    // =========================================================================

    @Test
    fun `opus mislabelled audio ogg is witnessed to audio opus`() {
        assertEquals(
            "the dominant defect — .opus reported as audio/ogg must witness to audio/opus",
            "audio/opus",
            witnessedMimeType("Escape (Extended Mix).opus", "audio/ogg"),
        )
    }

    @Test
    fun `opus mislabelled audio vorbis is witnessed to audio opus`() {
        assertEquals(
            "any ogg-family OEM MIME is overridden for .opus — the extension is the witness",
            "audio/opus",
            witnessedMimeType("track.opus", "audio/vorbis"),
        )
    }

    @Test
    fun `opus already labelled audio opus is idempotent`() {
        assertEquals(
            "a ROM that already labelled .opus canonically yields the same value (idempotent)",
            "audio/opus",
            witnessedMimeType("track.opus", "audio/opus"),
        )
    }

    @Test
    fun `opus with null OEM mime is witnessed by extension alone`() {
        assertEquals(
            "extension witnesses even when MediaStore supplied no MIME",
            "audio/opus",
            witnessedMimeType("track.opus", null),
        )
    }

    @Test
    fun `opus extension match is case insensitive`() {
        assertEquals(
            "uppercase extension must still witness — the lookup lowercases the extension",
            "audio/opus",
            witnessedMimeType("TRACK.OPUS", "audio/ogg"),
        )
    }

    @Test
    fun `dotfile opus is witnessed by its extension`() {
        // A hidden file named ".opus" — substringAfterLast('.') yields "opus" (the dot is
        // the last delimiter; only a TRAILING dot yields ""), so the extension witness fires.
        assertEquals(
            "a dotfile '.opus' has extension 'opus' and must witness to audio/opus",
            "audio/opus",
            witnessedMimeType(".opus", "audio/ogg"),
        )
    }

    @Test
    fun `trailing dot name falls through to OEM mime`() {
        // "x.OPUS." → substringAfterLast('.', "") == "" → map miss → OEM MIME. A trailing-dot
        // name is not a normal audio filename; falling through is the conservative outcome.
        assertEquals(
            "trailing-dot filename yields empty extension → OEM MIME stands",
            "audio/ogg",
            witnessedMimeType("x.OPUS.", "audio/ogg"),
        )
    }

    // =========================================================================
    // .ogg / .oga — ambiguous container: deliberately NOT witnessed
    // =========================================================================

    @Test
    fun `genuine ogg is not overridden`() {
        assertEquals(
            ".ogg is absent from NICHE_EXTENSIONS (Vorbis/FLAC/Opus/Speex) — OEM MIME stands",
            "audio/ogg",
            witnessedMimeType("song.ogg", "audio/ogg"),
        )
    }

    @Test
    fun `oga is not overridden`() {
        assertEquals(
            ".oga is also ambiguous — falls through to the OEM MIME",
            "audio/ogg",
            witnessedMimeType("song.oga", "audio/ogg"),
        )
    }

    // =========================================================================
    // Other niche extensions — canonical, idempotent
    // =========================================================================

    @Test
    fun `wavpack extension witnesses even with null OEM mime`() {
        assertEquals(
            ".wv → audio/x-wavpack from the extension witness",
            "audio/x-wavpack",
            witnessedMimeType("album.wv", null),
        )
    }

    @Test
    fun `aiff niche extension is idempotent`() {
        assertEquals(
            ".aiff already canonical from MediaStore yields the same value",
            "audio/aiff",
            witnessedMimeType("take.aiff", "audio/aiff"),
        )
    }

    // =========================================================================
    // Non-niche & degenerate inputs — raw OEM MIME preserved
    // =========================================================================

    @Test
    fun `non-niche extension preserves OEM mime`() {
        assertEquals(
            "standard formats (.flac) are not in NICHE_EXTENSIONS — OEM MIME passes through",
            "audio/flac",
            witnessedMimeType("track.flac", "audio/flac"),
        )
    }

    @Test
    fun `extensionless name preserves OEM mime`() {
        assertEquals(
            "no extension → no witness → OEM MIME stands",
            "audio/mpeg",
            witnessedMimeType("noextension", "audio/mpeg"),
        )
    }

    @Test
    fun `null filename preserves OEM mime`() {
        assertEquals(
            "null filename degrades to the OEM MIME without crashing",
            "audio/ogg",
            witnessedMimeType(null, "audio/ogg"),
        )
    }

    @Test
    fun `non-niche extension with null OEM mime stays null`() {
        assertNull(
            "no witness and no OEM MIME → null (unchanged from prior behaviour)",
            witnessedMimeType("track.flac", null),
        )
    }

    @Test
    fun `both null yields null - G1-I4 fully-null type preservation`() {
        assertNull(
            "double-null: map miss on empty extension, Elvis of null → null (String? preserved)",
            witnessedMimeType(null, null),
        )
    }
}
