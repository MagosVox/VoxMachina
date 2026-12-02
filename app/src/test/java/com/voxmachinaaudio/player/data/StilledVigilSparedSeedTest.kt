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

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Stilled Vigil — G1 (Spared Witness): unit coverage of [isSparedSidecarSeed],
 * the pre-filter predicate that excludes sidecar-cultured rows with a LIVE SAF twin from the
 * MS-leg new-row demux ([LibrarySyncManager.buildSeedEntitiesParallel] at the `newIds` site).
 *
 * Proves the campaign invariants without driving `sync()` (precedent for pure-predicate
 * extraction: [isSidecarAuthoritative], [applyQuietAnnalistGate]):
 *  - I-G1-1 / I-G1-2 (self-healing / no-vanish): a sidecar row WITHOUT a SAF twin is NOT spared
 *    (it falls through to normal SOURCE_MEDIASTORE ingest); a non-sidecar row is NEVER spared.
 *    So no library state suppresses a real file from both legs.
 *  - I-G1-4 (.wv parity): WavPack is treated identically to dsf/dff.
 *  - key-equality: the predicate keys on `(canonicalLocation, fileName)` — a same-name twin in a
 *    different folder must NOT spare.
 */
class StilledVigilSparedSeedTest {

    private fun seed(
        fileName: String,
        canonicalLocation: String = "/storage/emulated/0/Music",
    ): SongEntity = SongEntity(
        id = 1L,
        title = "SeedTitle",
        artist = "SeedArtist",
        album = "SeedAlbum",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        dateModified = 0L,
        bitDepth = null,
        sampleRate = null,
        mimeType = null,
        fileSize = 0L,
        apicOffset = null,
        apicSize = null,
        releaseYear = null,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    private fun keys(vararg pairs: Pair<String, String>): Set<Pair<String, String>> = pairs.toSet()

    @Test
    fun dsf_with_live_twin_is_spared() {
        val e = seed("01 - track.dsf")
        assertTrue(isSparedSidecarSeed(e, keys(e.canonicalLocation to e.fileName)))
    }

    @Test
    fun dff_with_live_twin_is_spared() {
        val e = seed("01 - track.dff")
        assertTrue(isSparedSidecarSeed(e, keys(e.canonicalLocation to e.fileName)))
    }

    @Test
    fun wv_with_live_twin_is_spared_I_G1_4_parity() {
        val e = seed("01 - track.wv")
        assertTrue(isSparedSidecarSeed(e, keys(e.canonicalLocation to e.fileName)))
    }

    @Test
    fun dsf_without_twin_is_NOT_spared_self_healing_I_G1_1() {
        val e = seed("01 - track.dsf")
        assertFalse(isSparedSidecarSeed(e, emptySet()))
    }

    @Test
    fun flac_with_twin_is_never_spared() {
        val e = seed("01 - track.flac")
        assertFalse(isSparedSidecarSeed(e, keys(e.canonicalLocation to e.fileName)))
    }

    @Test
    fun mp3_without_twin_is_never_spared() {
        val e = seed("01 - track.mp3")
        assertFalse(isSparedSidecarSeed(e, emptySet()))
    }

    @Test
    fun dsf_twin_at_different_folder_is_NOT_spared_key_equality() {
        // The key includes canonicalLocation: a same-name twin in a DIFFERENT folder must not spare.
        val e = seed("01 - track.dsf", canonicalLocation = "/storage/emulated/0/Music/A")
        assertFalse(
            isSparedSidecarSeed(e, keys("/storage/emulated/0/Music/B" to e.fileName)),
        )
    }
}
