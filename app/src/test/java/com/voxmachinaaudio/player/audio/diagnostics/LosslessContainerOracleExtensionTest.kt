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
 * Rite of the Disclosed Envelope — Tier 1 backfill test.
 *
 * Asserts [LosslessContainerOracle.containerFormatFromExtension] produces
 * Oracle-shaped containerFormat strings that round-trip cleanly through
 * [LosslessContainerOracle.envelopeFromContainerFormat] to the expected
 * [SourceEnvelope] for each supported extension, and returns null for
 * unknown / blank / dotless / trailing-dot input.
 */
class LosslessContainerOracleExtensionTest {

    @Test fun `flac extension`() {
        assertEquals("flac", LosslessContainerOracle.containerFormatFromExtension("track.flac"))
    }

    @Test fun `ogg family maps to ogg`() {
        assertEquals("ogg", LosslessContainerOracle.containerFormatFromExtension("a.ogg"))
        assertEquals("ogg", LosslessContainerOracle.containerFormatFromExtension("a.oga"))
        assertEquals("ogg", LosslessContainerOracle.containerFormatFromExtension("a.opus"))
    }

    @Test fun `mp4 family maps to FFmpeg canonical`() {
        assertEquals("mov,mp4,m4a", LosslessContainerOracle.containerFormatFromExtension("a.mp4"))
        assertEquals("mov,mp4,m4a", LosslessContainerOracle.containerFormatFromExtension("a.m4a"))
        assertEquals("mov,mp4,m4a", LosslessContainerOracle.containerFormatFromExtension("a.m4b"))
    }

    @Test fun `mp3 wav aac`() {
        assertEquals("mp3", LosslessContainerOracle.containerFormatFromExtension("a.mp3"))
        assertEquals("wav", LosslessContainerOracle.containerFormatFromExtension("a.wav"))
        assertEquals("aac", LosslessContainerOracle.containerFormatFromExtension("a.aac"))
    }

    @Test fun `aiff family`() {
        assertEquals("aiff", LosslessContainerOracle.containerFormatFromExtension("a.aif"))
        assertEquals("aiff", LosslessContainerOracle.containerFormatFromExtension("a.aiff"))
    }

    @Test fun `wv maps to wv`() {
        assertEquals("wv", LosslessContainerOracle.containerFormatFromExtension("a.wv"))
    }

    @Test fun `case insensitive`() {
        assertEquals("flac", LosslessContainerOracle.containerFormatFromExtension("Track.FLAC"))
        assertEquals("mov,mp4,m4a", LosslessContainerOracle.containerFormatFromExtension("X.M4A"))
    }

    @Test fun `path components stripped via lastIndexOf`() {
        assertEquals("flac", LosslessContainerOracle.containerFormatFromExtension("song.title.with.dots.flac"))
    }

    @Test fun `null blank dotless trailing-dot return null`() {
        assertNull(LosslessContainerOracle.containerFormatFromExtension(null))
        assertNull(LosslessContainerOracle.containerFormatFromExtension(""))
        assertNull(LosslessContainerOracle.containerFormatFromExtension("   "))
        assertNull(LosslessContainerOracle.containerFormatFromExtension("noextension"))
        assertNull(LosslessContainerOracle.containerFormatFromExtension("trailing."))
    }

    @Test fun `unknown extension returns null`() {
        assertNull(LosslessContainerOracle.containerFormatFromExtension("a.exe"))
        assertNull(LosslessContainerOracle.containerFormatFromExtension("a.dsf"))
        assertNull(LosslessContainerOracle.containerFormatFromExtension("a.dff"))
    }

    @Test fun `round-trip extension to envelope`() {
        val cases = mapOf(
            "track.flac" to SourceEnvelope.FLAC,
            "track.ogg" to SourceEnvelope.OGG,
            "track.opus" to SourceEnvelope.OGG,
            "track.mp4" to SourceEnvelope.MP4,
            "track.m4a" to SourceEnvelope.MP4,
            "track.mp3" to SourceEnvelope.MP3,
            "track.aac" to SourceEnvelope.AAC,
            "track.wav" to SourceEnvelope.WAV,
            "track.aiff" to SourceEnvelope.AIFF,
            "track.wv" to SourceEnvelope.WAVPACK,
        )
        for ((fileName, expected) in cases) {
            val cf = LosslessContainerOracle.containerFormatFromExtension(fileName)
            assertEquals(
                "round-trip failed for $fileName (containerFormat=$cf)",
                expected,
                LosslessContainerOracle.envelopeFromContainerFormat(cf, null),
            )
        }
    }
}
