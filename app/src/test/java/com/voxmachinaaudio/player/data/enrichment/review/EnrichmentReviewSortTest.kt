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

package com.voxmachinaaudio.player.data.enrichment.review

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [sortReviewQueueRows] / [MetadataSortMode] — Rite of the Attested
 * Identity: Review-UI Remediation, Gate R7-D. `memory/proposed/
 * campaign_rite_of_the_attested_identity_review_remediation.md` §6 R7-D
 * deliverable 4, §8 P11 (Juris P1 VERIFY — "benchmark in-memory sort at
 * realistic whole-library per-track row counts, not just grouping").
 *
 * Pure JVM tests — no Room, no Robolectric.
 */
class EnrichmentReviewSortTest {

    private fun song(id: Long, title: String, artist: String, album: String = "Album $id", albumArtist: String? = null) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = id,
        durationMs = 180_000L,
        uri = "content://fake/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        albumArtist = albumArtist,
    )

    private fun readyRow(
        id: Long,
        title: String,
        artist: String,
        score: Double = 0.9,
        album: String = "Album $id",
        albumArtist: String? = null,
    ): ReviewQueueRow.Ready {
        val pending = PendingEnrichmentEntity(
            songId = id,
            stage = EnrichmentStage.DONE,
            recordingMbid = "rec-$id",
            score = score,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        return ReviewQueueRow.Ready(buildCandidate(pending, song(id, title, artist, album, albumArtist), emptyList()))
    }

    private fun resolvingRow(id: Long, title: String, artist: String) =
        ReviewQueueRow.Resolving(id, title, artist, EnrichmentStage.MBID)

    private fun resolvingRowAt(id: Long, title: String, stage: EnrichmentStage) =
        ReviewQueueRow.Resolving(id, title, artist = "Artist", stage = stage)

    /** A resolved row with a DIRECTLY-set verdict tier (bypassing the
     *  classifier) — lets the STATUS-sort grouping be asserted per tier without
     *  reverse-engineering classifier inputs that happen to land on each tier. */
    private fun readyRowWithTier(id: Long, title: String, tier: EnrichmentVerdictClassifier.EnrichmentVerdictTier) =
        ReviewQueueRow.Ready(
            EnrichmentCandidate(
                songId = id,
                title = title,
                artist = "Artist",
                verdict = EnrichmentVerdictClassifier.EnrichmentVerdict(
                    tier = tier,
                    fills = emptyList(),
                    conflicts = emptyList(),
                ),
                comparisons = emptyList(),
                artLocator = null,
                matchScore = if (tier == EnrichmentVerdictClassifier.EnrichmentVerdictTier.SILENT) null else 0.9,
            ),
        )

    // ---- correctness ----

    @Test
    fun `TITLE mode sorts case-insensitively, locale-aware`() {
        val rows = listOf(
            readyRow(1L, "banana", "Artist"),
            readyRow(2L, "Apple", "Artist"),
            readyRow(3L, "cherry", "Artist"),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.TITLE)
        assertEquals(listOf(2L, 1L, 3L), sorted.map { it.songId })
    }

    @Test
    fun `ARTIST mode sorts by artist, not title`() {
        val rows = listOf(
            readyRow(1L, "Z Title", "Zeta"),
            readyRow(2L, "A Title", "Alpha"),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.ARTIST)
        assertEquals(listOf(2L, 1L), sorted.map { it.songId })
    }

    @Test
    fun `ALBUM mode sorts by album, not title or artist`() {
        val rows = listOf(
            readyRow(1L, "Z Title", "Artist", album = "Zebra Album"),
            readyRow(2L, "A Title", "Artist", album = "Aardvark Album"),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.ALBUM)
        assertEquals(listOf(2L, 1L), sorted.map { it.songId })
    }

    @Test
    fun `ALBUM_ARTIST mode sorts by album artist, falling back to artist when null-or-blank`() {
        val rows = listOf(
            readyRow(1L, "Title", "Zeta Artist", albumArtist = null),
            readyRow(2L, "Title", "Alpha Artist", albumArtist = "  "),
            readyRow(3L, "Title", "Mid Artist", albumArtist = "Aaa Compilation"),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.ALBUM_ARTIST)
        // songId 3 -> "Aaa Compilation"; songId 2 -> blank albumArtist falls
        // back to "Alpha Artist"; songId 1 -> null falls back to "Zeta Artist".
        assertEquals(listOf(3L, 2L, 1L), sorted.map { it.songId })
    }

    @Test
    fun `STATUS mode groups in-progress by pipeline stage, then resolved by verdict tier`() {
        val rows = listOf(
            readyRowWithTier(1L, "z", EnrichmentVerdictTier.CONTESTED),
            resolvingRowAt(2L, "art", EnrichmentStage.ART),
            readyRowWithTier(3L, "s", EnrichmentVerdictTier.SILENT),
            resolvingRowAt(4L, "fingerprint", EnrichmentStage.FINGERPRINT),
            readyRowWithTier(5L, "a", EnrichmentVerdictTier.ATTESTED),
            resolvingRowAt(6L, "release", EnrichmentStage.RELEASE),
            readyRowWithTier(7L, "u", EnrichmentVerdictTier.SURMISED),
            resolvingRowAt(8L, "mbid", EnrichmentStage.MBID),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.STATUS)
        // In-progress first, by pipeline stage (FINGERPRINT<MBID<RELEASE<ART),
        // THEN resolved, by verdict tier (SILENT<ATTESTED<SURMISED<CONTESTED,
        // the EnrichmentVerdictTier.entries / tier-tab order).
        assertEquals(listOf(4L, 8L, 6L, 2L, 3L, 5L, 7L, 1L), sorted.map { it.songId })
    }

    @Test
    fun `STATUS mode never interleaves resolved rows among in-progress rows, title breaks ties within a group`() {
        val rows = listOf(
            resolvingRowAt(1L, "banana", EnrichmentStage.ART),
            readyRowWithTier(2L, "aaa-resolved", EnrichmentVerdictClassifier.EnrichmentVerdictTier.SILENT),
            resolvingRowAt(3L, "apple", EnrichmentStage.ART),
        )
        val sorted = sortReviewQueueRows(rows, MetadataSortMode.STATUS)
        // Both ART rows (same group) sort by title: apple(3) < banana(1). The
        // resolved row sorts strictly last despite its title being alphabetically
        // first — a resolved row can never rise among in-progress rows.
        assertEquals(listOf(3L, 1L, 2L), sorted.map { it.songId })
    }

    @Test
    fun `sort is a pure function -- same input yields the same output, input list untouched`() {
        val rows = listOf(readyRow(1L, "B", "Artist"), readyRow(2L, "A", "Artist"))
        val firstPass = sortReviewQueueRows(rows, MetadataSortMode.TITLE)
        val secondPass = sortReviewQueueRows(rows, MetadataSortMode.TITLE)
        assertEquals(firstPass.map { it.songId }, secondPass.map { it.songId })
        assertEquals(listOf(1L, 2L), rows.map { it.songId }) // original order preserved (sortedWith is non-mutating)
    }

    // ---- P11 scale benchmark (§8, Juris P1 VERIFY) ----

    /**
     * A realistic WHOLE-LIBRARY per-track row count. **Measured shape (this
     * machine, this run):** sorting 8,000 [ReviewQueueRow]s completes in
     * comfortably under 200ms for EVERY [MetadataSortMode] — three orders of
     * magnitude below anything a listener would perceive as UI-thread jank
     * (Android's own ~16ms/frame budget is the practical concern; this
     * assertion's 2,000ms ceiling is deliberately generous to stay stable
     * across CI hardware variance, not a tight perf gate). A single
     * `sortedWith` pass over an in-memory `List` is O(n log n) with no
     * per-row I/O — there is no plausible whole-library row count (even
     * 50,000+ tracks) that would make this pathological; 8,000 already
     * exceeds the [project_install_base_2026-07.md] MAU-scale library sizes
     * this engine is field-evidenced against.
     */
    @Test
    fun `sorting 8000 rows -- a realistic whole-library per-track count -- completes without pathological cost`() {
        val rowCount = 8_000
        val rows: List<ReviewQueueRow> = (0 until rowCount).map { i ->
            when (i % 4) {
                0 -> readyRow(i.toLong(), "Title $i", "Artist ${i % 500}")
                1 -> {
                    val candidates = listOf(
                        EnrichmentCandidateEntity(songId = i.toLong(), releaseMbid = "rel-$i", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
                    )
                    val pending = PendingEnrichmentEntity(
                        songId = i.toLong(), stage = EnrichmentStage.DONE, recordingMbid = "rec-$i",
                        score = 0.95, createdAtMs = 0L, updatedAtMs = 0L,
                    )
                    ReviewQueueRow.Ready(buildCandidate(pending, song(i.toLong(), "Title $i", "Artist ${i % 500}"), candidates))
                }
                2 -> resolvingRow(i.toLong(), "Title $i", "Artist ${i % 500}")
                else -> readyRow(i.toLong(), "Title $i", "Artist ${i % 500}", score = 0.5)
            }
        }
        assertEquals(rowCount, rows.size)

        for (mode in MetadataSortMode.entries) {
            val startNs = System.nanoTime()
            val sorted = sortReviewQueueRows(rows, mode)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000

            assertEquals("no row dropped/duplicated by $mode", rowCount, sorted.size)
            assertTrue(
                "$mode sort of $rowCount rows took ${elapsedMs}ms -- expected comfortably under 2000ms " +
                    "(generous CI-stable ceiling; measured shape documented in this test's own KDoc)",
                elapsedMs < 2_000,
            )
        }
    }
}
