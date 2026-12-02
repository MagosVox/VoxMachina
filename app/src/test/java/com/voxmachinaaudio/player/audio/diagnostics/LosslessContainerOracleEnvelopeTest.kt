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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Envelope — G1 Oracle entry-point test.
 *
 * Asserts [LosslessContainerOracle.envelopeFromContainerFormat] is a pure enum-mapper
 * that returns the correct [SourceEnvelope] for each supported FFmpeg `iformat->name`
 * + the lowercased FLAC native value, and returns null for unrecognized / null /
 * blank input. One assertion per mapping-table row plus the null/blank/unknown
 * benign-degrade cases.
 */
class LosslessContainerOracleEnvelopeTest {

    @Test
    fun `flac maps to FLAC`() {
        assertEquals(SourceEnvelope.FLAC, LosslessContainerOracle.envelopeFromContainerFormat("flac", null))
    }

    @Test
    fun `ogg maps to OGG`() {
        assertEquals(SourceEnvelope.OGG, LosslessContainerOracle.envelopeFromContainerFormat("ogg", null))
    }

    @Test
    fun `mp4 canonical FFmpeg name maps to MP4`() {
        assertEquals(SourceEnvelope.MP4, LosslessContainerOracle.envelopeFromContainerFormat("mov,mp4,m4a", null))
    }

    @Test
    fun `mp4 variants map to MP4`() {
        assertEquals(SourceEnvelope.MP4, LosslessContainerOracle.envelopeFromContainerFormat("mov", null))
        assertEquals(SourceEnvelope.MP4, LosslessContainerOracle.envelopeFromContainerFormat("mp4", null))
        assertEquals(SourceEnvelope.MP4, LosslessContainerOracle.envelopeFromContainerFormat("m4a", null))
    }

    @Test
    fun `mp3 maps to MP3`() {
        assertEquals(SourceEnvelope.MP3, LosslessContainerOracle.envelopeFromContainerFormat("mp3", null))
    }

    @Test
    fun `aac maps to AAC`() {
        assertEquals(SourceEnvelope.AAC, LosslessContainerOracle.envelopeFromContainerFormat("aac", null))
    }

    @Test
    fun `wav maps to WAV`() {
        assertEquals(SourceEnvelope.WAV, LosslessContainerOracle.envelopeFromContainerFormat("wav", null))
    }

    @Test
    fun `aiff maps to AIFF`() {
        assertEquals(SourceEnvelope.AIFF, LosslessContainerOracle.envelopeFromContainerFormat("aiff", null))
    }

    @Test
    fun `wv maps to WAVPACK`() {
        assertEquals(SourceEnvelope.WAVPACK, LosslessContainerOracle.envelopeFromContainerFormat("wv", null))
    }

    @Test
    fun `wavpack alias maps to WAVPACK`() {
        assertEquals(SourceEnvelope.WAVPACK, LosslessContainerOracle.envelopeFromContainerFormat("wavpack", null))
    }

    @Test
    fun `null containerFormat returns null benign-degrade`() {
        assertNull(LosslessContainerOracle.envelopeFromContainerFormat(null, null))
    }

    @Test
    fun `blank containerFormat returns null benign-degrade`() {
        assertNull(LosslessContainerOracle.envelopeFromContainerFormat("", null))
    }

    @Test
    fun `unknown containerFormat returns null benign-degrade`() {
        // Probe boundary should already strip "unknown" sentinel, but Oracle is
        // defense-in-depth — unrecognized values resolve to null.
        assertNull(LosslessContainerOracle.envelopeFromContainerFormat("matroska", null))
        assertNull(LosslessContainerOracle.envelopeFromContainerFormat("webm", null))
        assertNull(LosslessContainerOracle.envelopeFromContainerFormat("garbage", null))
    }

    @Test
    fun `case-folding via normalize handles uppercase verbatim and lowercase`() {
        // FFmpeg emits lowercase by convention; native FLAC path lowercases at the
        // probe boundary. Oracle normalize() lowercases defensively, so both routes
        // resolve identically.
        assertEquals(SourceEnvelope.FLAC, LosslessContainerOracle.envelopeFromContainerFormat("FLAC", null))
        assertEquals(SourceEnvelope.OGG, LosslessContainerOracle.envelopeFromContainerFormat("Ogg", null))
    }

    @Test
    fun `compressionType parameter is informational only on non-DSD path`() {
        // The compressionType parameter is reserved for symmetry; non-DSD rows
        // have null compressionType and the Oracle's verdict is invariant to it.
        // (DSD rows do not call this entry — DSD envelope rides
        // DsdStreamInfo.dsdContainer + SourceMetadata.envelope via parser-stamping
        // at session time, not via this Oracle entry.)
        assertEquals(SourceEnvelope.FLAC, LosslessContainerOracle.envelopeFromContainerFormat("flac", null))
        assertEquals(SourceEnvelope.FLAC, LosslessContainerOracle.envelopeFromContainerFormat("flac", ""))
        assertEquals(SourceEnvelope.FLAC, LosslessContainerOracle.envelopeFromContainerFormat("flac", "WVDSD"))
    }
}
