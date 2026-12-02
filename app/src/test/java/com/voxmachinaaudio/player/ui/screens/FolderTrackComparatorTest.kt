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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit coverage for [folderTrackComparator] — the load-bearing, **test-guarded, not
 * compiler-guarded** ordering for `SortMode.TRACK_NUMBER` in the folder browser's
 * `folderTracks` `when` ([LibraryScreen.kt]). That `when` carries an `else` arm, so an
 * omitted or malformed `TRACK_NUMBER` branch compiles silently and falls through to
 * unsorted `tracks` — this test is the actual guard (Invariant I3, campaign rev2).
 *
 * Extracted from the composable's inline `remember { }` block into a pure `internal`
 * function so the ordering can be exercised here without a Compose test harness — the
 * cleanest maintainable seam per the Regent's "clean, coherent, maintainable" directive.
 *
 * Rite of the Numbered Track — Gate 2 (2026-07-02).
 */
class FolderTrackComparatorTest {

    private val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
        strength = java.text.Collator.SECONDARY
    }

    private fun song(
        id: Long,
        title: String,
        trackNumber: Int?,
        discNumber: Int?,
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = 0L,
        fileSize = null,
    )

    /** Baseline: single-disc album, clean tags, out-of-order input — disc→track→title restores sequence. */
    @Test
    fun `sorts by disc then track then title on clean single-disc tags`() {
        val t3 = song(id = 1L, title = "Track Three", trackNumber = 3, discNumber = 1)
        val t1 = song(id = 2L, title = "Track One", trackNumber = 1, discNumber = 1)
        val t2 = song(id = 3L, title = "Track Two", trackNumber = 2, discNumber = 1)
        val input = listOf(t3, t1, t2)

        val sorted = input.sortedWith(folderTrackComparator(collator))

        assertEquals(listOf(t1, t2, t3), sorted)
    }

    /** Multi-disc: disc is the primary key — disc 1's tracks all precede disc 2's, regardless of track number. */
    @Test
    fun `disc number is the primary key ahead of track number`() {
        val d2t1 = song(id = 1L, title = "Disc 2 Track 1", trackNumber = 1, discNumber = 2)
        val d1t5 = song(id = 2L, title = "Disc 1 Track 5", trackNumber = 5, discNumber = 1)
        val d1t1 = song(id = 3L, title = "Disc 1 Track 1", trackNumber = 1, discNumber = 1)
        val input = listOf(d2t1, d1t5, d1t1)

        val sorted = input.sortedWith(folderTrackComparator(collator))

        assertEquals(listOf(d1t1, d1t5, d2t1), sorted)
    }

    /** Null disc coerces to 1 — interleaves correctly with explicit disc-1 tracks. */
    @Test
    fun `null disc number coerces to 1`() {
        val explicitDisc1 = song(id = 1L, title = "Explicit Disc One", trackNumber = 2, discNumber = 1)
        val nullDisc = song(id = 2L, title = "Null Disc", trackNumber = 1, discNumber = null)

        val sorted = listOf(explicitDisc1, nullDisc).sortedWith(folderTrackComparator(collator))

        // Both coerce to disc 1; track 1 (nullDisc) sorts before track 2 (explicitDisc1).
        assertEquals(listOf(nullDisc, explicitDisc1), sorted)
    }

    /** Null track number sinks to Int.MAX_VALUE — untagged tracks trail tagged ones, never lead. */
    @Test
    fun `null track number sinks to last within its disc`() {
        val untagged = song(id = 1L, title = "Untagged", trackNumber = null, discNumber = 1)
        val trackOne = song(id = 2L, title = "Track One", trackNumber = 1, discNumber = 1)
        val trackNine = song(id = 3L, title = "Track Nine", trackNumber = 9, discNumber = 1)
        val input = listOf(untagged, trackNine, trackOne)

        val sorted = input.sortedWith(folderTrackComparator(collator))

        assertEquals(listOf(trackOne, trackNine, untagged), sorted)
    }

    /** Full degradation: a folder with zero track-number tags sinks every track to the title tie-break — stable, no crash. */
    @Test
    fun `zero tagged tracks in the folder sorts stably by title alone`() {
        val zebra = song(id = 1L, title = "Zebra", trackNumber = null, discNumber = null)
        val alpha = song(id = 2L, title = "Alpha", trackNumber = null, discNumber = null)
        val mid = song(id = 3L, title = "Mid", trackNumber = null, discNumber = null)
        val input = listOf(zebra, alpha, mid)

        val sorted = input.sortedWith(folderTrackComparator(collator))

        assertEquals(listOf(alpha, mid, zebra), sorted)
    }

    /** Title tie-break: same disc/track (or both null and colliding) falls through to Collator-consistent title order. */
    @Test
    fun `title is the tie-break when disc and track are equal`() {
        val bravo = song(id = 1L, title = "Bravo", trackNumber = 1, discNumber = 1)
        val alpha = song(id = 2L, title = "Alpha", trackNumber = 1, discNumber = 1)
        val input = listOf(bravo, alpha)

        val sorted = input.sortedWith(folderTrackComparator(collator))

        assertEquals(listOf(alpha, bravo), sorted)
    }
}
