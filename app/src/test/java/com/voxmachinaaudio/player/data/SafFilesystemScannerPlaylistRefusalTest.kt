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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Refused Manifest — Gate 1 TA1–TA4.
 *
 * Pure-JVM unit tests of the SAF admission predicate
 * ([SafFilesystemScanner.Companion.acceptAudioDocument]). Enforces I1–I5.
 */
class SafFilesystemScannerPlaylistRefusalTest {

    private fun accept(displayName: String, mimeType: String?): Boolean =
        SafFilesystemScanner.acceptAudioDocument(displayName, mimeType)

    /** TA1 — Playlist extension refused regardless of MIME. Enforces I1. */
    @Test
    fun ta1_playlistExtensionRefusedRegardlessOfMime() {
        val mimes = listOf(null, "audio/x-mpegurl", "audio/flac", "application/octet-stream")
        for (ext in FilesystemScanPolicy.PLAYLIST_EXTENSIONS) {
            for (mime in mimes) {
                val name = "playlist.$ext"
                assertFalse(
                    "Expected refusal for (name=$name, mime=$mime)",
                    accept(name, mime),
                )
            }
        }
    }

    /** TA2 — Playlist MIME refused regardless of extension. Enforces I2. */
    @Test
    fun ta2_playlistMimeRefusedRegardlessOfExtension() {
        val exts = listOf("flac", "wv", "unknown_ext")
        for (mime in FilesystemScanPolicy.PLAYLIST_MIME_TYPES) {
            for (ext in exts) {
                val name = "thing.$ext"
                assertFalse(
                    "Expected refusal for (name=$name, mime=$mime)",
                    accept(name, mime),
                )
            }
        }
    }

    /** TA3 — Legitimate audio admission unbroken. Enforces I3 + I4. */
    @Test
    fun ta3_legitimateAudioStillAdmitted() {
        assertTrue(accept("track.flac", "audio/flac"))
        assertTrue(accept("track.wv", "audio/x-wavpack"))
        // Niche extension caught even with null MIME.
        assertTrue(accept("track.wv", null))
        // `audio/` arm admits unknown extension if MIME claims audio.
        assertTrue(accept("track.unknown_ext", "audio/some-future-codec"))
    }

    /** TA4 — Refusal precedence over `audio/` admission arm. Enforces I5. */
    @Test
    fun ta4_refusalPrecedenceOverAudioArm() {
        // .m3u mislabeled as audio/mpeg: extension refusal must precede MIME admission.
        assertFalse(accept("playlist.m3u", "audio/mpeg"))
    }

    /**
     * TA5 — `.oga` admitted via the extension arm even when the SAF provider reports a
     * generic/absent MIME (the rescued cohort), at full parity with `.ogg`.
     * Rite of the Admitted Sibling — G1-I1.
     */
    @Test
    fun ta5_ogaAdmittedViaExtensionArmAtOggParity() {
        // The gap this rite closes: provider returns octet-stream / nothing for `.oga`.
        assertTrue("oga + null MIME must admit via extension arm", accept("album.oga", null))
        assertTrue(
            "oga + octet-stream must admit via extension arm",
            accept("album.oga", "application/octet-stream"),
        )
        // Parity: `.ogg` already behaves this way; `.oga` must match exactly.
        assertEquals(accept("album.ogg", null), accept("album.oga", null))
        assertEquals(
            accept("album.ogg", "application/octet-stream"),
            accept("album.oga", "application/octet-stream"),
        )
        // Case-insensitive extension lookup.
        assertTrue("uppercase .OGA must admit", accept("ALBUM.OGA", null))
        // The `audio/` arm still admits a provider-typed `.oga` (unchanged path).
        assertTrue(accept("album.oga", "audio/ogg"))
        // `.oga` is not a playlist extension — the refuse-first guard must not catch it.
        assertTrue("oga must not be refused as a playlist", accept("set.oga", null))
        // ...but a playlist MIME on a `.oga` displayname is still refused (MIME-axis precedence).
        assertFalse(
            "playlist MIME on .oga must be refused on the MIME axis",
            accept("track.oga", "audio/x-mpegurl"),
        )
    }
}
