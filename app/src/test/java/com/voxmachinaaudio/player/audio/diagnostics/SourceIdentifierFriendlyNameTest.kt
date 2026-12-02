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

import com.voxmachinaaudio.player.common.CodecClass
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [SourceMetadataFactory.forHttpStream] friendly-name compound identifier.
 *
 * Gate 4 deliverable 33 — I42.
 *
 * Invariant I42: when [friendlyName] is non-null, [SourceMetadata.sourceIdentifier]
 * must be `"$friendlyName / $sourceIdentifier"`. When null, the identifier must be the
 * raw [sourceIdentifier] string unchanged.
 */
class SourceIdentifierFriendlyNameTest {

    // Minimal valid params shared by all test cases.
    private fun makeMetadata(
        trackUrl: String,
        friendlyName: String?,
    ): SourceMetadata = SourceMetadataFactory.forHttpStream(
        codecName = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 44100,
        channelCount = 2,
        bitDepth = 16,
        durationMs = 240_000L,
        bitrateKbps = null,
        sourceIdentifier = trackUrl,
        friendlyName = friendlyName,
        sampleEncoding = null,
    )

    @Test
    fun `non-null friendlyName prefixes sourceIdentifier with slash separator`() {
        val meta = makeMetadata(
            trackUrl = "Beethoven - Symphony No. 9",
            friendlyName = "Navidrome",
        )

        assertEquals(
            "Expected compound identifier for non-null friendlyName",
            "Navidrome / Beethoven - Symphony No. 9",
            meta.sourceIdentifier,
        )
    }

    @Test
    fun `null friendlyName leaves sourceIdentifier unchanged`() {
        val url = "http://192.168.1.100/track.flac"
        val meta = makeMetadata(trackUrl = url, friendlyName = null)

        assertEquals(
            "Expected raw sourceIdentifier when friendlyName is null",
            url,
            meta.sourceIdentifier,
        )
    }

    @Test
    fun `empty string friendlyName still prefixes with slash separator`() {
        // Empty string is non-null — it prefixes.
        val meta = makeMetadata(
            trackUrl = "Some Track",
            friendlyName = "",
        )

        assertEquals(" / Some Track", meta.sourceIdentifier)
    }

    @Test
    fun `sourceIdentifier is preserved exactly — no trimming or normalisation`() {
        val meta = makeMetadata(
            trackUrl = "  Track with spaces  ",
            friendlyName = "MyServer",
        )

        assertEquals("MyServer /   Track with spaces  ", meta.sourceIdentifier)
    }

    @Test
    fun `friendlyName with slash characters is not further escaped`() {
        val meta = makeMetadata(
            trackUrl = "Artist / Album / Track",
            friendlyName = "NAS/Server",
        )

        assertEquals("NAS/Server / Artist / Album / Track", meta.sourceIdentifier)
    }
}
