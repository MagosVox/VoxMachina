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

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The four [ReviewProjectionDao] joins through their public names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReviewProjectionDaoPagedReadTest : PagedReadTestBase() {

    /** Songs without a pending row (n % 3 == 2) and pending rows without a song (orphans). */
    private val orphanIds = (1..20).map { 9_000_000_000L + it }

    private suspend fun seed() {
        db.songDao().upsert(mixedIds.map { song(it) })
        val pe = db.pendingEnrichmentDao()
        val pd = db.pendingDiscogsEnrichmentDao()
        val ec = db.enrichmentCandidateDao()
        val dc = db.discogsCandidateDao()
        (mixedIds.filterIndexed { n, _ -> n % 3 != 2 } + orphanIds).forEach { id ->
            pe.upsert(PendingEnrichmentEntity(songId = id, stage = EnrichmentStage.MBID, createdAtMs = 1L, updatedAtMs = 1L))
            ec.insertAll((0..2).map { r ->
                EnrichmentCandidateEntity(id, "rel$id-$r", "alb", "art", "2000", rank = r)
            })
        }
        (mixedIds.filterIndexed { n, _ -> n % 3 != 1 } + orphanIds).forEach { id ->
            pd.upsert(PendingDiscogsEnrichmentEntity(songId = id, stage = DiscogsFetchStage.SEARCH, createdAtMs = 1L, updatedAtMs = 1L))
            dc.insertAll((0..2).map { r ->
                DiscogsCandidateEntity(
                    songId = id, discogsReleaseId = id * 10 + r, title = "t", year = "2000", genres = "g",
                    styles = "s", labels = "l", catalogNumber = null, country = null, relevance = 1.0,
                    isExactMatch = false, rank = r,
                )
            })
        }
    }

    private fun pairs(sql: String): Set<Pair<Long, Long>> =
        db.openHelper.readableDatabase.query(sql).use { c ->
            buildSet { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) }
        }

    private val songsEnr = "SELECT songs.id FROM songs INNER JOIN pending_enrichment pe ON pe.songId = songs.id"
    private val songsDis = "SELECT songs.id FROM songs INNER JOIN pending_discogs_enrichment pde ON pde.songId = songs.id"
    private val candEnr =
        "SELECT c.songId, c.rank FROM enrichment_candidate c INNER JOIN pending_enrichment pe ON pe.songId = c.songId"
    private val candDis =
        "SELECT c.songId, c.rank FROM discogs_candidate c INNER JOIN pending_discogs_enrichment pde ON pde.songId = c.songId"

    @Test
    fun `the four joins equal their direct reads and exclude orphans`() = runBlocking {
        seed()
        val dao = db.reviewProjectionDao()

        val se = pagedRead("songs") { dao.songsPendingEnrichmentReview().first() }
        assertEquals(longs(songsEnr).sorted(), se.map { it.id }.sorted())
        assertTrue(se.size > 200)
        assertEquals(se.size, se.map { it.id }.toSet().size)
        assertTrue(se.none { it.id in orphanIds })

        val sd = pagedRead("songs") { dao.songsPendingDiscogsReview().first() }
        assertEquals(longs(songsDis).sorted(), sd.map { it.id }.sorted())
        assertEquals(sd.size, sd.map { it.id }.toSet().size)

        val ce = pagedRead("enrichment_candidate") { dao.enrichmentCandidatesPendingReview().first() }
        assertEquals(pairs(candEnr), ce.map { it.songId to it.rank.toLong() }.toSet())
        assertEquals(ce.size, ce.map { it.songId to it.rank }.toSet().size)
        assertTrue(ce.size > 400)

        val cd = pagedRead("discogs_candidate") { dao.discogsCandidatesPendingReview().first() }
        assertEquals(pairs(candDis), cd.map { it.songId to it.rank.toLong() }.toSet())
        assertEquals(cd.size, cd.map { it.songId to it.rank }.toSet().size)
    }

    @Test
    fun `the joins follow deletes and re-emit after update-only writes`() = runBlocking {
        seed()
        val dao = db.reviewProjectionDao()

        // Deleting pending rows (children cascade) and songs shrinks every join to the live tables.
        val (_, ce) = latestAfterWrite(dao.enrichmentCandidatesPendingReview()) {
            exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        }
        assertEquals(pairs(candEnr), ce.map { it.songId to it.rank.toLong() }.toSet())
        assertEquals(longs(songsEnr).sorted(), dao.songsPendingEnrichmentReview().first().map { it.id }.sorted())

        val (_, cd) = latestAfterWrite(dao.discogsCandidatesPendingReview()) {
            exec("DELETE FROM pending_discogs_enrichment WHERE songId IN (${every(5).joinToString(",")})")
        }
        assertEquals(pairs(candDis), cd.map { it.songId to it.rank.toLong() }.toSet())

        // Update-only writes on a joined table.
        val (sBefore, sAfter) = latestAfterWrite(dao.songsPendingEnrichmentReview()) {
            exec("UPDATE songs SET title = 'renamed' WHERE id IN (${every(3).joinToString(",")})")
        }
        assertTrue(sBefore.none { it.title == "renamed" })
        assertEquals(
            longs("SELECT songs.id FROM songs INNER JOIN pending_enrichment pe ON pe.songId = songs.id WHERE title = 'renamed'").sorted(),
            sAfter.filter { it.title == "renamed" }.map { it.id }.sorted(),
        )
        assertEquals(longs(songsEnr).sorted(), sAfter.map { it.id }.sorted())

        val (_, sdAfter) = latestAfterWrite(dao.songsPendingDiscogsReview()) {
            exec("UPDATE songs SET title = 'again' WHERE id IN (${every(2).joinToString(",")})")
        }
        assertEquals(longs(songsDis).sorted(), sdAfter.map { it.id }.sorted())
        assertEquals(
            longs("SELECT songs.id FROM songs INNER JOIN pending_discogs_enrichment pde ON pde.songId = songs.id WHERE title = 'again'").sorted(),
            sdAfter.filter { it.title == "again" }.map { it.id }.sorted(),
        )

        val (cBefore, cAfter) = latestAfterWrite(dao.enrichmentCandidatesPendingReview()) {
            exec("UPDATE enrichment_candidate SET fetchedAlbum = 'upd' WHERE rank = 1")
        }
        assertTrue(cBefore.none { it.fetchedAlbum == "upd" })
        assertTrue(cAfter.filter { it.rank == 1 }.all { it.fetchedAlbum == "upd" })
        assertEquals(pairs(candEnr), cAfter.map { it.songId to it.rank.toLong() }.toSet())

        val (dBefore, dAfter) = latestAfterWrite(dao.discogsCandidatesPendingReview()) {
            exec("UPDATE discogs_candidate SET title = 'upd' WHERE rank = 1")
        }
        assertTrue(dBefore.none { it.title == "upd" })
        assertTrue(dAfter.filter { it.rank == 1 }.all { it.title == "upd" })
        assertEquals(pairs(candDis), dAfter.map { it.songId to it.rank.toLong() }.toSet())
    }

    @Test
    fun `the song joins re-emit after a write to the pending table alone`() = runBlocking {
        seed()
        val dao = db.reviewProjectionDao()
        val (_, se) = latestAfterWrite(dao.songsPendingEnrichmentReview()) {
            exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        }
        assertEquals(longs(songsEnr).sorted(), se.map { it.id }.sorted())

        val (_, sd) = latestAfterWrite(dao.songsPendingDiscogsReview()) {
            exec("DELETE FROM pending_discogs_enrichment WHERE songId IN (${every(6).joinToString(",")})")
        }
        assertEquals(longs(songsDis).sorted(), sd.map { it.id }.sorted())

        // Update-only writes to the pending tables: the join flows still re-emit, content unchanged.
        val (seBefore, seAfter) = latestAfterWrite(dao.songsPendingEnrichmentReview()) {
            exec("UPDATE pending_enrichment SET stage = 'RELEASE', attemptCount = 3")
        }
        assertEquals(seBefore.map { it.id }.sorted(), seAfter.map { it.id }.sorted())
        val (_, sdAfter) = latestAfterWrite(dao.songsPendingDiscogsReview()) {
            exec("UPDATE pending_discogs_enrichment SET attemptCount = 3")
        }
        assertEquals(longs(songsDis).sorted(), sdAfter.map { it.id }.sorted())
    }
}
