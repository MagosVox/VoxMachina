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
package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.db.CANDIDATE_SONG_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [EnrichmentCandidateDao.unreviewedArtLocators] against a real database: a page is the candidate rows
 * of the next [CANDIDATE_SONG_PAGE_SIZE] songs, so the seed holds several pages of unreviewed songs
 * with several rows each, plus reviewed songs and null-locator rows that no page may carry or count.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentCandidateDaoPagedReadTest : PagedReadTestBase() {

    // Every third song is reviewed; every seventh unreviewed song has only null-locator rows; otherwise rank 2 has no art.
    private suspend fun seed() {
        val pending = db.pendingEnrichmentDao()
        val candidates = db.enrichmentCandidateDao()
        mixedIds.forEachIndexed { n, id ->
            pending.upsert(
                PendingEnrichmentEntity(
                    songId = id,
                    stage = EnrichmentStage.MBID,
                    attemptCount = 0,
                    lastAttemptAtMs = null,
                    createdAtMs = 1_000L + n,
                    updatedAtMs = 1L,
                    reviewedAtMs = if (n % 3 == 0) 9_000L else null,
                ),
            )
            val rows = (0 until 1 + n % 4).map { rank ->
                EnrichmentCandidateEntity(
                    songId = id,
                    releaseMbid = "rel-$n-$rank",
                    fetchedAlbum = "a",
                    fetchedAlbumArtist = "b",
                    fetchedYear = "1999",
                    artLocator = if (n % 7 == 0 || rank == 2) null else "art/$id/$rank.jpg",
                    rank = rank,
                )
            }
            candidates.insertAll(rows)
        }
    }

    private fun direct() = strings(
        "SELECT c.artLocator FROM enrichment_candidate AS c WHERE c.artLocator IS NOT NULL " +
            "AND c.songId IN (SELECT songId FROM pending_enrichment WHERE reviewedAtMs IS NULL) " +
            "ORDER BY c.songId, c.rank",
    )

    @Test
    fun `unreviewedArtLocators equals the direct read across song pages and excludes reviewed and null rows`() = runBlocking {
        seed()
        val dao = db.enrichmentCandidateDao()
        val unreviewedSongs = longs(
            "SELECT DISTINCT c.songId FROM enrichment_candidate AS c WHERE c.artLocator IS NOT NULL " +
                "AND c.songId IN (SELECT songId FROM pending_enrichment WHERE reviewedAtMs IS NULL)",
        )
        assertTrue("seed must span more than two song pages", unreviewedSongs.size > 2 * CANDIDATE_SONG_PAGE_SIZE)

        val got = pagedRead("enrichment_candidate") { dao.unreviewedArtLocators() }
        assertEquals(direct().sorted(), got.sorted())
        assertEquals("no locator is read twice", got.size, got.toSet().size)
        assertTrue(got.size > unreviewedSongs.size)
        // Reviewed songs (n % 3 == 0 in id-index order) contribute nothing.
        val reviewed = longs("SELECT songId FROM pending_enrichment WHERE reviewedAtMs IS NOT NULL").toSet()
        assertTrue(reviewed.isNotEmpty())
        assertTrue(got.none { it.split("/")[1].toLong() in reviewed })
        // Songs come in ascending songId order across the page boundaries.
        val songIds = got.map { it.split("/")[1].toLong() }
        assertEquals(songIds.sorted(), songIds)
    }

    @Test
    fun `unreviewedArtLocators matches the live table after deletes and updates`() = runBlocking {
        seed()
        val dao = db.enrichmentCandidateDao()
        assertEquals(direct().sorted(), dao.unreviewedArtLocators().sorted())

        // Cascade away some pending rows, review others, null some locators, and drop rank-0 rows of others.
        exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE pending_enrichment SET reviewedAtMs = 5 WHERE songId IN (${every(5).joinToString(",")})")
        exec("UPDATE enrichment_candidate SET artLocator = NULL WHERE songId IN (${every(6).joinToString(",")})")
        exec("DELETE FROM enrichment_candidate WHERE rank = 0 AND songId IN (${every(7).joinToString(",")})")
        val live = pagedRead("enrichment_candidate") { dao.unreviewedArtLocators() }
        assertEquals(direct().sorted(), live.sorted())
        assertTrue(live.isNotEmpty())
        assertEquals(live.size, live.toSet().size)
    }
}
