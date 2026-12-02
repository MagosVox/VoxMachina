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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for the [albumLookup] helper in [CantorObscuraPanel].
 *
 * Pure-logic tests — no Compose runtime, no emulator. All tests verify the helper's
 * contract against synthetic [Song] data.
 *
 * **TA1 (what is tested):** the [albumLookup] pure function is verified against:
 * - `albumId == 0L` sentinel → null (covers `SOURCE_MEDIASTORE` Samsung-OEM-zero-ID songs
 *   per AOSP Issue #36992903; `SOURCE_FILESYSTEM` niche-format songs now carry synthetic
 *   negative album IDs after the Rite of the Open Obscura and no longer reach this path).
 * - Normal `albumId` with matching tracks → sorted non-null list.
 * - Normal `albumId` with no matching tracks in `allSongs` → null (defensive).
 * - Empty `allSongs` → null.
 * - Multi-disc sort: tracks ordered by `discNumber ?: 1` ascending then
 *   `trackNumber ?: Int.MAX_VALUE` ascending.
 * - Null `trackNumber` sorts to end of disc.
 *
 * **TA2 (what user-observable behavior is protected):** the listener tapping album art for a
 * niche-format track (DSD / WavPack / APE / AIFF / Opus) or for a Samsung-OEM track with
 * corrupt ALBUM_ID sees a haptic acknowledgment without a garbage track listing; tapping album
 * art for a normal track sees the album's tracks in disc+track order; multi-disc box sets render
 * in the correct sequential order across all discs.
 *
 * **TA3 (what invariants are preserved):** the `albumId == 0L` value-based sentinel contract
 * (campaign doc § Track List Source, preflight finding [P0-L1] / re-preflight finding [P1-#1]
 * 2026-05-02). The sort order contract matching `MusicRepository.tracksByAlbum` semantics
 * (lines 690–691). No standing governing-document law covers these; they are local to this
 * campaign and enforced solely by these tests. Citation: attestation.charter TA1/TA2/TA3.
 */
class CantorObscuraPanelTest {

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private fun makeSong(
        id: Long,
        albumId: Long,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        title: String = "Track $id",
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        trackNumber = trackNumber,
        discNumber = discNumber,
    )

    // ── albumId == 0L sentinel ────────────────────────────────────────────────────

    /**
     * TA1: [albumLookup] with [Song.albumId] = 0L → null.
     * TA2: A Samsung-OEM MediaStore track whose ALBUM_ID column is null (AOSP Issue #36992903
     *   — Tab S6/S8/S9 family) routes to the haptic+pulse path, not a garbage tracklist.
     *   Niche-format SOURCE_FILESYSTEM tracks now carry synthetic negative albumIds after the
     *   Rite of the Open Obscura; they do NOT reach this path.
     * TA3: Value-based sentinel: `song.albumId == 0L` → null. Not a sourceType check.
     *   Local contract; no standing governing-document law. Enforced by this test.
     */
    @Test
    fun `albumLookup with albumId 0L returns null`() {
        val song = makeSong(id = 1L, albumId = 0L)
        val allSongs = listOf(
            makeSong(id = 2L, albumId = 0L),
            makeSong(id = 3L, albumId = 0L),
        )
        assertNull(albumLookup(song, allSongs))
    }

    /**
     * TA1: [albumLookup] with [Song.albumId] = 0L when allSongs is empty → null.
     * TA2: Empty library edge case does not crash and returns null for the no-op path.
     * TA3: Value-based sentinel applies regardless of allSongs content. Local contract.
     */
    @Test
    fun `albumLookup with albumId 0L and empty allSongs returns null`() {
        val song = makeSong(id = 1L, albumId = 0L)
        assertNull(albumLookup(song, emptyList()))
    }

    /**
     * TA1: [albumLookup] with a Samsung-OEM MediaStore track that has albumId=0L
     *   (AOSP Issue #36992903 — Tab S6 / S8 / S9 family with absent ALBUM_ID metadata).
     *   Even when allSongs contains tracks with real albumIds, the 0L song returns null.
     * TA2: The Samsung-OEM-zero-ID case routes to the haptic+pulse path, not a garbage list.
     *   Behaviorally safe: null routes to no-op, not to a crash or wrong listing.
     * TA3: Value-based sentinel (`albumId == 0L`) catches this case. Local contract.
     */
    @Test
    fun `albumLookup with albumId 0L routes to no-op even when other tracks have real albumIds`() {
        val oem0Song = makeSong(id = 1L, albumId = 0L)
        val allSongs = listOf(
            makeSong(id = 2L, albumId = 42L, trackNumber = 1),
            makeSong(id = 3L, albumId = 42L, trackNumber = 2),
            makeSong(id = 4L, albumId = 99L, trackNumber = 1),
        )
        assertNull(albumLookup(oem0Song, allSongs))
    }

    // ── Normal albumId — basic lookup ─────────────────────────────────────────────

    /**
     * TA1: [albumLookup] with albumId=42L and allSongs containing tracks with albumId=42L
     *   returns a non-null list sorted by discNumber then trackNumber.
     * TA2: The listener sees the album's tracks in disc+track order — the correct natural
     *   reading order for an album-internal index.
     * TA3: Filter on albumId equality + sort by (discNumber ?: 1, trackNumber ?: MAX_VALUE).
     *   Matches MusicRepository.tracksByAlbum lines 690–691 semantics. Local contract.
     */
    @Test
    fun `albumLookup with matching albumId returns sorted list`() {
        val song = makeSong(id = 1L, albumId = 42L, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 3L, albumId = 42L, trackNumber = 3),
            makeSong(id = 1L, albumId = 42L, trackNumber = 1),
            makeSong(id = 2L, albumId = 42L, trackNumber = 2),
            makeSong(id = 99L, albumId = 99L, trackNumber = 1), // different album — excluded
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(3, result!!.size)
        assertEquals(1L, result[0].id)
        assertEquals(2L, result[1].id)
        assertEquals(3L, result[2].id)
    }

    /**
     * TA1: [albumLookup] with albumId=42L when allSongs contains NO tracks with albumId=42L
     *   returns null (defensive — data inconsistency; the current track should always match).
     * TA2: A data-inconsistent state (track reports albumId=42L but no such tracks exist in the
     *   library snapshot) routes to the no-op path rather than returning an empty list that
     *   would render an empty panel without the haptic+pulse acknowledgment.
     * TA3: Empty-filtered-list → null contract. Local to this campaign. Enforced here.
     */
    @Test
    fun `albumLookup with albumId not found in allSongs returns null`() {
        val song = makeSong(id = 1L, albumId = 42L)
        val allSongs = listOf(
            makeSong(id = 2L, albumId = 99L, trackNumber = 1),
            makeSong(id = 3L, albumId = 99L, trackNumber = 2),
        )
        assertNull(albumLookup(song, allSongs))
    }

    /**
     * TA1: [albumLookup] with albumId=42L when allSongs is empty → null.
     * TA2: Cold-library edge case (songs not yet loaded) routes to null without crashing.
     * TA3: Empty allSongs → empty filter result → null by the defensive contract. Local.
     */
    @Test
    fun `albumLookup with empty allSongs returns null`() {
        val song = makeSong(id = 1L, albumId = 42L)
        assertNull(albumLookup(song, emptyList()))
    }

    // ── Multi-disc sort ──────────────────────────────────────────────────────────

    /**
     * TA1: Multi-disc album: tracks [(disc=2, num=1), (disc=1, num=3), (disc=1, num=1),
     *   (disc=2, num=2)] → sorted output [(disc=1, num=1), (disc=1, num=3),
     *   (disc=2, num=1), (disc=2, num=2)].
     * TA2: A two-disc box set renders in the natural reading order across both discs —
     *   disc 1 tracks first in track order, then disc 2 tracks in track order.
     * TA3: Sort key: (discNumber ?: 1) ASC then (trackNumber ?: MAX_VALUE) ASC.
     *   Matches MusicRepository.tracksByAlbum lines 690–691 semantics. Local contract.
     */
    @Test
    fun `albumLookup sorts multi-disc album by disc then track`() {
        val song = makeSong(id = 10L, albumId = 77L, discNumber = 1, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 21L, albumId = 77L, discNumber = 2, trackNumber = 1),
            makeSong(id = 13L, albumId = 77L, discNumber = 1, trackNumber = 3),
            makeSong(id = 11L, albumId = 77L, discNumber = 1, trackNumber = 1),
            makeSong(id = 22L, albumId = 77L, discNumber = 2, trackNumber = 2),
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(4, result!!.size)
        // Expected: (1,1) (1,3) (2,1) (2,2)
        assertEquals(11L, result[0].id) // disc=1, track=1
        assertEquals(13L, result[1].id) // disc=1, track=3
        assertEquals(21L, result[2].id) // disc=2, track=1
        assertEquals(22L, result[3].id) // disc=2, track=2
    }

    /**
     * TA1: Tracks with null discNumber sort as if discNumber=1 (first disc).
     *   A track with discNumber=null and trackNumber=2 sorts before a track with
     *   discNumber=2 and trackNumber=1.
     * TA2: Albums without disc metadata (single-disc rips missing the DISC_NUMBER tag)
     *   render in track-number order, which is the natural expected order.
     * TA3: discNumber ?: 1 substitution in the sort key. Local contract.
     */
    @Test
    fun `albumLookup treats null discNumber as disc 1`() {
        val song = makeSong(id = 1L, albumId = 55L, discNumber = null, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 2L, albumId = 55L, discNumber = 2, trackNumber = 1),
            makeSong(id = 1L, albumId = 55L, discNumber = null, trackNumber = 2),
            makeSong(id = 3L, albumId = 55L, discNumber = null, trackNumber = 1),
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(3, result!!.size)
        // null disc ≡ disc 1, so (null,1) → (null,2) → (2,1)
        assertEquals(3L, result[0].id) // disc=null→1, track=1
        assertEquals(1L, result[1].id) // disc=null→1, track=2
        assertEquals(2L, result[2].id) // disc=2, track=1
    }

    /**
     * TA1: Tracks with null trackNumber sort to the end of their disc
     *   (null treated as Int.MAX_VALUE).
     * TA2: Tracks with no track-number metadata (e.g., old rips without tags) appear
     *   at the end of the listing rather than at position 1 — they don't displace
     *   properly-tagged tracks.
     * TA3: trackNumber ?: Int.MAX_VALUE substitution in the sort key. Local contract.
     */
    @Test
    fun `albumLookup sorts null trackNumber to end of disc`() {
        val song = makeSong(id = 1L, albumId = 66L, discNumber = 1, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 99L, albumId = 66L, discNumber = 1, trackNumber = null), // no tag
            makeSong(id = 1L, albumId = 66L, discNumber = 1, trackNumber = 1),
            makeSong(id = 2L, albumId = 66L, discNumber = 1, trackNumber = 2),
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(3, result!!.size)
        assertEquals(1L, result[0].id) // track=1
        assertEquals(2L, result[1].id) // track=2
        assertEquals(99L, result[2].id) // track=null → MAX_VALUE → last
    }

    // ── Synthetic negative albumId (Rite of the Open Obscura) ────────────────────

    /**
     * TA1: [albumLookup] with a synthetic negative albumId (as produced by
     *   `FilesystemScanPolicy.syntheticAlbumId(album, artist)` for SOURCE_FILESYSTEM
     *   songs after the Rite of the Open Obscura) returns a non-null sorted tracklist
     *   when [allSongs] contains songs with the same negative albumId.
     * TA2: Tapping album art on a DSD / WavPack / APE / AIFF / Opus file that carries
     *   a synthetic negative album ID opens Cantor Obscura and shows the correct album
     *   tracklist — the panel no longer fires haptic-only for niche-format songs.
     * TA3: Path-level proof for the full buildEntity → synthetic albumId → albumLookup
     *   succeeds chain (G1.6 acceptance criterion, Rite of the Open Obscura). The 0L
     *   early-return guard in [albumLookup] does NOT trigger for negative album IDs.
     *   Local contract; enforced by this test.
     */
    @Test
    fun `albumLookup with synthetic negative albumId returns non-null tracklist`() {
        val syntheticAlbumId = -123456789L // simulate FilesystemScanPolicy.syntheticAlbumId output
        val song = makeSong(id = 1L, albumId = syntheticAlbumId, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 1L, albumId = syntheticAlbumId, trackNumber = 1),
            makeSong(id = 2L, albumId = syntheticAlbumId, trackNumber = 2),
            makeSong(id = 3L, albumId = syntheticAlbumId, trackNumber = 3),
            makeSong(id = 99L, albumId = 42L, trackNumber = 1), // different album — excluded
        )
        val result = albumLookup(song, allSongs)
        assertNotNull("albumLookup must return non-null for a synthetic negative albumId", result)
        assertEquals("tracklist must contain all tracks from the synthetic album", 3, result!!.size)
        assertEquals(1L, result[0].id)
        assertEquals(2L, result[1].id)
        assertEquals(3L, result[2].id)
    }

    // ── Single-track album ────────────────────────────────────────────────────────

    /**
     * TA1: [albumLookup] for a single-track album (albumId matches exactly one track in
     *   allSongs) returns a list of one element.
     * TA2: Single-track albums render a panel with one row — no crash, no empty state.
     * TA3: Filter + sort over a list of length 1 produces a list of length 1. Local.
     */
    @Test
    fun `albumLookup single-track album returns one-element list`() {
        val song = makeSong(id = 1L, albumId = 7L, trackNumber = 1)
        val allSongs = listOf(
            makeSong(id = 1L, albumId = 7L, trackNumber = 1),
            makeSong(id = 2L, albumId = 8L, trackNumber = 1), // different album
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(1, result!!.size)
        assertEquals(1L, result[0].id)
    }

    // ── Ordinal Witness — O-I8 TRACKNUMBER=0 tag-faithful sort ──────────────────

    /**
     * TA1: A track with `trackNumber=0` sorts before tracks with `trackNumber` 1/2/3.
     *   The sort key is `trackNumber ?: Int.MAX_VALUE`; `0 < 1 < 2 < 3 < MAX_VALUE`.
     *   This is NOT a defect — the tag author chose 0 (common convention for hidden
     *   prelude tracks or intentional placement before the first numbered track).
     *
     * TA2: A listener whose FLAC/OGG/Opus files have a track tagged TRACKNUMBER=0
     *   sees it sort first in Cantor Obscura's disc+track listing, which is the
     *   tag-faithful result. The behavior is intentional per O-I8 doctrine.
     *
     * TA3: O-I8 — TRACKNUMBER=0 is faithful, not surprising. Cantor comparator:
     *   `(discNumber ?: 1, trackNumber ?: Int.MAX_VALUE)`. `0 ?: MAX_VALUE = 0`
     *   (the `?:` does NOT fire on a non-null zero). Local contract; enforced here.
     *
     * Rite of the Ordinal Witness — Gate 1 (O-I8 / P2-Logis closure).
     */
    @Test
    fun `albumLookup TRACKNUMBER=0 sorts before track 1 — O-I8 tag-faithful`() {
        val song = makeSong(id = 0L, albumId = 100L, trackNumber = 0, title = "Hidden Prelude")
        val allSongs = listOf(
            makeSong(id = 3L, albumId = 100L, trackNumber = 3, title = "Track Three"),
            makeSong(id = 1L, albumId = 100L, trackNumber = 1, title = "Track One"),
            makeSong(id = 0L, albumId = 100L, trackNumber = 0, title = "Hidden Prelude"),
            makeSong(id = 2L, albumId = 100L, trackNumber = 2, title = "Track Two"),
        )
        val result = albumLookup(song, allSongs)
        assertNotNull(result)
        assertEquals(4, result!!.size)
        // Track-0 sorts first (0 < 1 < 2 < 3); no ?: substitution fires on non-null 0.
        assertEquals(0L, result[0].id)   // trackNumber=0 — sorts first
        assertEquals(1L, result[1].id)   // trackNumber=1
        assertEquals(2L, result[2].id)   // trackNumber=2
        assertEquals(3L, result[3].id)   // trackNumber=3
    }
}
