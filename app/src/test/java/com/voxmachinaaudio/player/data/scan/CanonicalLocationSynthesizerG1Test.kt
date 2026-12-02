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

package com.voxmachinaaudio.player.data.scan

import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [CanonicalLocationSynthesizer.docIdForFilesystemPath] — the
 * NOVEL G1 primitive of the Rite of the Reachable File (the exact inverse of
 * the private `volumeMappedPath` helper `fromSaf`/`canonicalPrefixForTreeUri`
 * already share).
 *
 * `memory/proposed/campaign_rite_of_the_reachable_file.md` §4 G1, §5 INV-RF-2.
 */
class CanonicalLocationSynthesizerG1Test {

    private val EXT = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY

    private val sdCard = VolumeSnapshot(
        uuid = "1234-5678",
        description = "SD Card",
        isRemovable = true,
        state = "mounted",
    )

    // =========================================================================
    // Primary/emulated volume shape
    // =========================================================================

    @Test
    fun primarySubPath_mapsToPrimaryDocId() {
        assertEquals(
            "primary:Music/Artist",
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/emulated/0/Music/Artist",
                emptyList(),
            ),
        )
    }

    @Test
    fun primaryRoot_mapsToBarePrimary() {
        assertEquals(
            "primary",
            CanonicalLocationSynthesizer.docIdForFilesystemPath("/storage/emulated/0", emptyList()),
        )
    }

    @Test
    fun primaryRoot_trailingSlash_mapsToBarePrimary() {
        assertEquals(
            "primary",
            CanonicalLocationSynthesizer.docIdForFilesystemPath("/storage/emulated/0/", emptyList()),
        )
    }

    @Test
    fun primaryDoesNotRequireKnownVolumeList() {
        // Primary emulated storage has no VolumeSnapshot.uuid (Android contract) —
        // it must resolve regardless of what [volumes] contains.
        assertEquals(
            "primary:Music",
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/emulated/0/Music",
                listOf(sdCard),
            ),
        )
    }

    // =========================================================================
    // Secondary (UUID-named) volume shape
    // =========================================================================

    @Test
    fun secondaryVolume_knownUuid_mapsToVolumeDocId() {
        assertEquals(
            "1234-5678:Music/Artist",
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/1234-5678/Music/Artist",
                listOf(sdCard),
            ),
        )
    }

    @Test
    fun secondaryVolume_uuidComparisonIsCaseInsensitive() {
        // Rite of the Reachable File — FIX 5 (Juris [P2] test-bug fix). The prior
        // fixture "1234-5678" has NO alphabetic characters, so `.uppercase()` on it
        // is a no-op — the test passed even if `knownVolume`'s `ignoreCase = true`
        // (CanonicalLocationSynthesizer.kt:152) were silently removed, proving
        // nothing about case-insensitivity. A real alphabetic-hex volume UUID
        // (e.g. Android's "9016-4EF8" shape) genuinely exercises the comparison:
        // the path's own segment case ("9016-4EF8") differs from the registered
        // VolumeSnapshot's case ("9016-4ef8"), and the match must still succeed.
        assertEquals(
            "9016-4EF8:Music",
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/9016-4EF8/Music",
                listOf(sdCard.copy(uuid = "9016-4ef8")),
            ),
        )
    }

    @Test
    fun secondaryVolume_root_mapsToBareVolumeId() {
        assertEquals(
            "1234-5678",
            CanonicalLocationSynthesizer.docIdForFilesystemPath("/storage/1234-5678", listOf(sdCard)),
        )
    }

    // =========================================================================
    // Fail-closed (INV-RF-2) — NEVER mis-synthesize a docId
    // =========================================================================

    @Test
    fun blankPath_returnsNull() {
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("", emptyList()))
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("   ", emptyList()))
    }

    @Test
    fun alreadyDocIdShapedInput_returnsNull() {
        // "volume:relPath" is the fromMediaStore fallback shape, NOT a filesystem
        // path — must never be re-interpreted as one.
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("primary:Music/Artist", emptyList()))
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("1234-5678:Music", listOf(sdCard)))
    }

    @Test
    fun unknownSecondaryVolume_returnsNull() {
        // No matching VolumeSnapshot — unmounted/revoked/never-seen. Fail closed,
        // never guess.
        assertNull(
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/9999-9999/Music",
                listOf(sdCard),
            ),
        )
        assertNull(
            CanonicalLocationSynthesizer.docIdForFilesystemPath("/storage/9999-9999/Music", emptyList()),
        )
    }

    @Test
    fun nonZeroEmulatedUser_returnsNull() {
        // This app never mounts as a secondary Android user; guessing a docId
        // for another user's tree would be fabrication.
        assertNull(
            CanonicalLocationSynthesizer.docIdForFilesystemPath("/storage/emulated/10/Music", emptyList()),
        )
    }

    @Test
    fun pathOutsideStorage_returnsNull() {
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("/data/media/0/Music", emptyList()))
        assertNull(CanonicalLocationSynthesizer.docIdForFilesystemPath("relative/path", emptyList()))
    }

    @Test
    fun nullUuidVolumeSnapshot_neverMatchesSecondaryPath() {
        // A VolumeSnapshot with uuid = null (primary's own shape) must never
        // accidentally satisfy a secondary-volume lookup.
        val nullUuidVolume = VolumeSnapshot(uuid = null, description = "Internal", isRemovable = false, state = "mounted")
        assertNull(
            CanonicalLocationSynthesizer.docIdForFilesystemPath(
                "/storage/1234-5678/Music",
                listOf(nullUuidVolume),
            ),
        )
    }

    // =========================================================================
    // Round-trip against volumeMappedPath (reached indirectly via fromSaf)
    // =========================================================================

    @Test
    fun roundTrip_primarySubPath() {
        val path = "/storage/emulated/0/Music/Artist/Album"
        val docId = CanonicalLocationSynthesizer.docIdForFilesystemPath(path, emptyList())!!
        assertEquals(path, CanonicalLocationSynthesizer.fromSaf(EXT, docId))
    }

    @Test
    fun roundTrip_secondaryVolumeSubPath() {
        val path = "/storage/1234-5678/Music/Artist"
        val docId = CanonicalLocationSynthesizer.docIdForFilesystemPath(path, listOf(sdCard))!!
        assertEquals(path, CanonicalLocationSynthesizer.fromSaf(EXT, docId))
    }

    @Test
    fun roundTrip_secondaryVolumeRoot() {
        val path = "/storage/1234-5678"
        val docId = CanonicalLocationSynthesizer.docIdForFilesystemPath(path, listOf(sdCard))!!
        assertEquals(path, CanonicalLocationSynthesizer.fromSaf(EXT, docId))
    }
}
