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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [Advertised.SourceFile.transcodeDeclared].
 *
 * Native Tongues G1 Gate B (Fabricator "The Spoken Tongue") — L21/R-G1-7.
 * [Advertised.SourceFile.transcodeDeclared] is the exposed seam a future
 * pre-open admission check (Gate B's `SubsonicLibrarySource`, out of this
 * surface) consults; it is deliberately NOT read by
 * [NetworkTrack.toPlaybackRequest]'s MIME derivation (see
 * [NetworkTrackSourceFileMappingTest] for that contract).
 */
class AdvertisedSourceFileTest {

    @Test
    fun `transcodeDeclared false when both transcoded fields null`() {
        val advertised = Advertised.SourceFile(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = null,
            transcodedSuffix = null,
        )

        assertFalse(advertised.transcodeDeclared)
    }

    @Test
    fun `transcodeDeclared true when only transcodedContentType present`() {
        val advertised = Advertised.SourceFile(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = null,
        )

        assertTrue(advertised.transcodeDeclared)
    }

    @Test
    fun `transcodeDeclared true when only transcodedSuffix present`() {
        val advertised = Advertised.SourceFile(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = null,
            transcodedSuffix = "mp3",
        )

        assertTrue(advertised.transcodeDeclared)
    }

    @Test
    fun `transcodeDeclared true when both transcoded fields present`() {
        val advertised = Advertised.SourceFile(
            suffix = "flac",
            contentType = "audio/flac",
            transcodedContentType = "audio/mpeg",
            transcodedSuffix = "mp3",
        )

        assertTrue(advertised.transcodeDeclared)
    }

    @Test
    fun `transcodeDeclared false for the two-arg convenience constructor (transcoded fields default null)`() {
        val advertised = Advertised.SourceFile(
            suffix = "dsf",
            contentType = null,
        )

        assertFalse(
            "The default-argument construction path (no transcode fields supplied) " +
                "must not spuriously declare a transcode.",
            advertised.transcodeDeclared,
        )
    }
}
