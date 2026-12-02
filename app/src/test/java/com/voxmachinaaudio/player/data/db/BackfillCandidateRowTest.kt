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

package com.voxmachinaaudio.player.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Side-effect-free tests for [BackfillCandidateRow.isWavPackDsd] and
 * [BackfillCandidateRow.isDsd] — Rite of the Unbidden Level, Gate 3
 * (`isWavPackDsd`, Juris [P1] fixup) and Gate 4 (`isDsd`, Warmaster fixup
 * order — the union predicate feeding [BackfillOrderingCascade]'s DSD-last
 * tier). `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §10,
 * §13 G3/G4.
 *
 * No Room — a plain computed property over the projection's own fields.
 */
class BackfillCandidateRowTest {

    private fun row(compressionType: String?, mimeType: String? = "audio/flac") = BackfillCandidateRow(
        id = 1L,
        durationMs = 1000L,
        bitDepth = 16,
        sampleRate = 44_100,
        albumId = 1L,
        artist = "Artist",
        canonicalLocation = "loc",
        mimeType = mimeType,
        compressionType = compressionType,
    )

    // =========================================================================
    // isWavPackDsd (Gate 3, unchanged shape)
    // =========================================================================

    @Test
    fun `WVDSD compressionType is WavPack-DSD`() {
        assertTrue(row("WVDSD").isWavPackDsd)
    }

    @Test
    fun `null compressionType is not WavPack-DSD`() {
        assertFalse(row(null).isWavPackDsd)
    }

    @Test
    fun `DST and DSD compressionTypes are also caught (shared rescue set)`() {
        assertTrue(row("DST").isWavPackDsd)
        assertTrue(row("DSD").isWavPackDsd)
    }

    @Test
    fun `trailing-space compressionType is trimmed before matching (DFF CMPR 4CC convention)`() {
        assertTrue(row("DST ").isWavPackDsd)
        assertTrue(row("DSD ").isWavPackDsd)
    }

    @Test
    fun `an unrelated compressionType is not WavPack-DSD`() {
        assertFalse(row("SOMETHING_ELSE").isWavPackDsd)
    }

    // =========================================================================
    // isDsd (Gate 4) — the union of mime-keyed and compressionType-keyed
    // signals, the single membership test BackfillOrderingCascade's DSD-last
    // tier consumes.
    // =========================================================================

    @Test
    fun `a canonical DSD mimeType with no compressionType is isDsd true`() {
        assertTrue(row(compressionType = null, mimeType = "audio/dsf").isDsd)
        assertTrue(row(compressionType = null, mimeType = "audio/dff").isDsd)
        assertTrue(row(compressionType = null, mimeType = "audio/dsd").isDsd)
    }

    @Test
    fun `DSD mimeType matching is case-insensitive (lowercase fold, mirrors SongEntity toSong)`() {
        assertTrue(row(compressionType = null, mimeType = "AUDIO/DSF").isDsd)
        assertTrue(row(compressionType = null, mimeType = "Audio/Dff").isDsd)
    }

    @Test
    fun `a WVDSD compressionType with a non-DSD mimeType is isDsd true`() {
        assertTrue(row(compressionType = "WVDSD", mimeType = "audio/x-wavpack").isDsd)
    }

    @Test
    fun `neither signal firing is isDsd false`() {
        assertFalse(row(compressionType = null, mimeType = "audio/flac").isDsd)
    }

    @Test
    fun `a null mimeType with no compressionType is isDsd false`() {
        assertFalse(row(compressionType = null, mimeType = null).isDsd)
    }

    @Test
    fun `both signals firing simultaneously is still isDsd true (union, not exclusive)`() {
        assertTrue(row(compressionType = "WVDSD", mimeType = "audio/dsf").isDsd)
    }

    @Test
    fun `trailing-space DST or DSD compressionType is isDsd true via isWavPackDsd delegation`() {
        assertTrue(row(compressionType = "DST ", mimeType = "audio/dff").isDsd)
        assertTrue(row(compressionType = "DSD ", mimeType = "audio/dff").isDsd)
    }
}
