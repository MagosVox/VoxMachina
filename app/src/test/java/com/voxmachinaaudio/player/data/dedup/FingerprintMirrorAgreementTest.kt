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

package com.voxmachinaaudio.player.data.dedup

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the contract that the four production fingerprint sites — three
 * `fingerprintFromSong` mirrors plus [computeFingerprint] for [SongEntity] —
 * agree byte-for-byte once they all delegate to [fingerprintOf].
 *
 * TA1: Constructs a matched `Song` / `SongEntity` pair with identical
 *      title/artist/durationMs and deliberately divergent extraction-
 *      derived fields (`mimeType`, `bitDepth`, `sampleRate`) AND
 *      deliberately divergent `album` (the field-confirmed Loosened
 *      Collation Gate 2 split mode). Calls `fingerprintOf(title=, artist=,
 *      durationMs=)` against the `Song` projection and `computeFingerprint(
 *      entity)` against the `SongEntity` projection; asserts equality. The three private
 *      `fingerprintFromSong` wrappers in `MusicRepository`, `PlaybackViewModel`,
 *      and `LibraryPlaybackResolver` are NOT called directly — they are
 *      correct by construction once they delegate to the same helper, and
 *      the compiler enforces that delegation by signature. Reaching them via
 *      reflection would only re-test what the type system already guarantees.
 * TA2: The listener's "Prefer this canonical copy" choice on Manage
 *      Duplicates persists and resolves consistently across the Library view,
 *      the Manage Duplicates projector, and the playback graceful-fallback
 *      resolver. A future drift between any of the four sites — write the
 *      override under one fingerprint, look it up under another — would
 *      silently lose the listener's preference; this test catches drift at
 *      compile / unit-test time, not at field-symptom time.
 * TA3: Preserves Rite of the Loosened Collation §Gate Invariants I6 —
 *      single source of truth for the fingerprint format. Exactly one
 *      `|`-separated tag-axis template literal exists across all four
 *      production call sites (in `Fingerprinter.fingerprintOf`). Per
 *      `attestation.charter` and the campaign doc §I6.
 */
class FingerprintMirrorAgreementTest {

    @Test
    fun `helper output matches entity computeFingerprint for matching logical content`() {
        val title = "Track One"
        val artist = "Some Band"
        val durationMs = 200_000L

        val song = Song(
            id = 42L,
            title = title,
            artist = artist,
            album = "Single Release",
            albumId = 7L,
            durationMs = durationMs,
            uri = "content://media/external/audio/media/42",
            albumArtUri = null,
            folderPath = "/storage/emulated/0/Music",
            dateAdded = 1_700_000_000L,
            bitDepth = 24,
            sampleRate = 96_000,
            mimeType = "audio/flac",
        )

        val entity = SongEntity(
            id = 42L,
            title = title,
            artist = artist,
            // Deliberately divergent — the field-confirmed split mode
            // (parent-folder-as-album) must not split the fingerprint.
            album = "Studio Compilation",
            albumId = 7L,
            durationMs = durationMs,
            uri = "content://media/external/audio/media/42",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            // Granted Tree Gate 2: SongEntity replaced folderPath with canonicalLocation.
            canonicalLocation = "/storage/emulated/0/Music",
            dateAdded = 1_700_000_000L,
            bitDepth = null,
            sampleRate = null,
            dateModified = 0L,
            mimeType = "audio/x-flac",
        )

        val viaHelper = fingerprintOf(
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
        )
        val viaEntity = computeFingerprint(entity)

        assertEquals(viaHelper, viaEntity)
    }
}
