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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, campaign close: [isDsdByMimeOrCompression], the ONE statement of the DSD union that the mappers, [BackfillCandidateRow], [isDsdContent]
 * and the loudness decoder now call (it was written four times). Pure JVM. Each test carries TA1/TA2/TA3 per Doctrine/test_attestation_charter.md.
 */
class IsDsdByMimeOrCompressionTest {

    // TA1: every MIME in SongEntity.DSD_MIME_TYPES is DSD with a null compression type, and in upper case (case-folded); every 4CC in SongEntity.DSD_COMPRESSION_TYPES (WVDSD, DST, DSD) is DSD with a null
    //   MIME, bare and with trailing spaces ("DST ", "DSD ", "DST  "); both signals together are DSD; the set sizes are asserted non-trivial so an emptied set cannot pass.
    // TA2: a DSD file the scanner classified by either signal is treated as DSD everywhere (the decimator-stale re-measure, the loudness dispatch, the Source readout); a trailing-space 4CC ("DST "
    //   as the DSDIFF CMPR chunk stores it) that was missed would send a DST track down the PCM path.
    // TA3: Rite of the Unfolded Descent F-UD-M and the union fold (Reductor "the DSD union stated four times"); the SQL RTRIM in staleDsdDecimatorCandidates trims spaces exactly as trimEnd(' ').
    @Test
    fun `the union accepts every DSD MIME and every DSD 4CC with trailing spaces`() {
        assertTrue(SongEntity.DSD_MIME_TYPES.size >= 8)
        assertTrue(SongEntity.DSD_COMPRESSION_TYPES.size >= 3)
        for (mime in SongEntity.DSD_MIME_TYPES) {
            assertTrue("mime $mime", isDsdByMimeOrCompression(mime, null))
            assertTrue("mime ${mime.uppercase()}", isDsdByMimeOrCompression(mime.uppercase(), null))
            assertTrue("mime $mime with a PCM 4CC", isDsdByMimeOrCompression(mime, "FLAC"))
        }
        for (cc in SongEntity.DSD_COMPRESSION_TYPES) {
            assertTrue("4CC $cc", isDsdByMimeOrCompression(null, cc))
            assertTrue("4CC '$cc '", isDsdByMimeOrCompression(null, "$cc "))
            assertTrue("4CC '$cc  '", isDsdByMimeOrCompression(null, "$cc  "))
            assertTrue("4CC $cc with a PCM mime", isDsdByMimeOrCompression("audio/flac", cc))
        }
        assertTrue("DST ", isDsdByMimeOrCompression(null, "DST "))
        assertTrue("DSD ", isDsdByMimeOrCompression(null, "DSD "))
    }

    // TA1: null/null, a PCM MIME with a null or PCM compression type, an empty and a blank compression type, a 4CC with a LEADING space (" DST"), a 4CC with trailing non-space whitespace ("DST\t"
    //   and "DST\n", which SQL RTRIM does not trim), a lower-case 4CC ("dst"), and a near-miss ("DSX ", "WVDSDX") are all NOT DSD; and BackfillCandidateRow.isDsd agrees with the function on a probe set (the entity and list-row mappers are one-line delegations, covered by their own parity tests).
    // TA2: a FLAC or MP3 track is never routed to the decimator, and a malformed 4CC is not guessed at (no identity heuristics): the Engine plays DSD only where it has been witnessed as DSD.
    // TA3: the union fold; "no identity heuristics until 100% witnessed" (standing rule); SQL RTRIM parity (spaces only).
    @Test
    fun `the union rejects PCM, null, near-miss and non-space-trimmed forms and the callers agree`() {
        assertFalse(isDsdByMimeOrCompression(null, null))
        assertFalse(isDsdByMimeOrCompression("audio/flac", null))
        assertFalse(isDsdByMimeOrCompression("audio/mpeg", "MPEG"))
        assertFalse(isDsdByMimeOrCompression(null, ""))
        assertFalse(isDsdByMimeOrCompression(null, "   "))
        assertFalse(isDsdByMimeOrCompression(null, " DST"))
        assertFalse("tab is not trimmed by RTRIM", isDsdByMimeOrCompression(null, "DST\t"))
        assertFalse("newline is not trimmed by RTRIM", isDsdByMimeOrCompression(null, "DST\n"))
        assertFalse(isDsdByMimeOrCompression(null, "dst"))
        assertFalse(isDsdByMimeOrCompression(null, "DSX "))
        assertFalse(isDsdByMimeOrCompression(null, "WVDSDX"))

        val probes = listOf<Pair<String?, String?>>(
            null to null, "audio/dsf" to null, "AUDIO/DFF" to "FLAC", null to "DST ", null to "DSD ", null to "WVDSD", "audio/flac" to "DST", null to "DST\t",
        )
        for ((mime, cc) in probes) {
            val want = isDsdByMimeOrCompression(mime, cc)
            val row = BackfillCandidateRow(
                id = 1L, durationMs = 1L, bitDepth = null, sampleRate = null, albumId = 1L, artist = "a", canonicalLocation = "x", mimeType = mime, compressionType = cc,
            )
            assertEquals("BackfillCandidateRow.isDsd for ($mime, $cc)", want, row.isDsd)
        }
    }
}
