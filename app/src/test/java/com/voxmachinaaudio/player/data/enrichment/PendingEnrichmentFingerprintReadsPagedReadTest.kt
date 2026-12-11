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

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The fingerprint-carrying list reads of [PendingEnrichmentDao] ([PendingEnrichmentDao.submittableFingerprintCandidates],
 * [PendingEnrichmentDao.observeUnsubmittedCandidates], [PendingEnrichmentDao.attestedUnsentCandidates],
 * [PendingEnrichmentDao.pollableSubmissions], [PendingEnrichmentDao.observeSubmittedRows]) through their
 * public names, against more than one page of each and mixed-sign song ids.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentFingerprintReadsPagedReadTest : PagedReadTestBase() {

    /** 900 distinct ids, both signs: three groups of 300 by index. */
    private val ids: List<Long> = mixedIds + (1..450).map { if (it % 2 == 0) -(it * 53_000_000_003L) - 1L else it * 17L + 1_000_003L }

    private val noMatch = "acoustid_no_match"

    /**
     * Group 0: submittable (some with a null fingerprint or another stage, which the read excludes).
     * Group 1: attested, not sent (every other one holds a pending submission id). Group 2: attested and sent.
     */
    private suspend fun seed() {
        check(ids.toSet().size == 900)
        db.songDao().upsert(ids.map { song(it) })
        val dao = db.pendingEnrichmentDao()
        ids.forEachIndexed { n, id ->
            val base = PendingEnrichmentEntity(
                songId = id,
                stage = EnrichmentStage.FAILED,
                createdAtMs = 1L,
                updatedAtMs = 1L,
                failureReason = noMatch,
                fingerprint = "fp$n",
            )
            dao.upsert(
                when (n % 3) {
                    0 -> when {
                        n % 30 == 0 -> base.copy(fingerprint = null)
                        n % 33 == 0 -> base.copy(stage = EnrichmentStage.MBID)
                        else -> base
                    }
                    1 -> base.copy(
                        attestedAtMs = 1_000L + n * 7L,
                        submissionId = if (n % 2 == 0) "sub$n" else null,
                        submissionStatus = if (n % 2 == 0) "pending" else null,
                    )
                    else -> base.copy(
                        attestedAtMs = 1_000L + n * 7L,
                        submittedAtMs = 100_000L + n * 11L,
                        submissionId = "sub$n",
                        submissionStatus = if (n % 4 == 2) "accepted" else "pending",
                    )
                },
            )
        }
        // Two folders excluded: their songs are not submittable.
        exec("INSERT INTO excluded_fingerprint_folders (folderPath) VALUES ('loc/${ids[0]}'), ('loc/${ids[3]}')")
    }

    private val submittableDirect =
        "SELECT pe.songId FROM pending_enrichment AS pe INNER JOIN songs ON songs.id = pe.songId " +
            "WHERE pe.stage = 'FAILED' AND pe.failureReason = '$noMatch' AND pe.fingerprint IS NOT NULL " +
            "AND pe.submittedAtMs IS NULL AND pe.attestedAtMs IS NULL " +
            "AND NOT EXISTS (SELECT 1 FROM excluded_fingerprint_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')) " +
            "ORDER BY pe.songId"

    private val attestedUnsentDirect =
        "SELECT songId FROM pending_enrichment WHERE attestedAtMs IS NOT NULL AND submittedAtMs IS NULL ORDER BY songId"

    private val pollableDirect =
        "SELECT songId FROM pending_enrichment WHERE submissionId IS NOT NULL AND submissionStatus = 'pending' ORDER BY songId"

    private val submittedDirect =
        "SELECT pe.songId FROM pending_enrichment AS pe INNER JOIN songs ON songs.id = pe.songId " +
            "WHERE pe.attestedAtMs IS NOT NULL ORDER BY COALESCE(pe.submittedAtMs, pe.attestedAtMs) DESC"

    @Test
    fun `submittableFingerprintCandidates equals the direct read in songId order across pages`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val got = pagedRead("pending_enrichment") { dao.submittableFingerprintCandidates() }
        val direct = longs(submittableDirect)
        assertTrue(direct.size > 200)
        assertTrue(direct.any { it < 0 } && direct.any { it > 0 })
        assertEquals(direct, got.map { it.songId })
        assertEquals(got.size, got.map { it.songId }.toSet().size)
        assertTrue(got.all { it.fingerprint.isNotEmpty() })

        exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4, ids).joinToString(",")})")
        exec("UPDATE pending_enrichment SET attestedAtMs = 9 WHERE songId IN (${every(5, ids).joinToString(",")})")
        exec("DELETE FROM songs WHERE id IN (${every(7, ids).joinToString(",")})")
        assertEquals(longs(submittableDirect), dao.submittableFingerprintCandidates().map { it.songId })
    }

    @Test
    fun `observeUnsubmittedCandidates equals the list read and re-emits after update-only writes`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val first = pagedRead("pending_enrichment") { dao.observeUnsubmittedCandidates().first() }
        assertEquals(longs(submittableDirect), first.map { it.songId })
        assertTrue(first.size > 200)

        // Attesting rows is an UPDATE-only write on pending_enrichment: they leave the list.
        val (before, afterAttest) = latestAfterWrite(dao.observeUnsubmittedCandidates()) {
            exec("UPDATE pending_enrichment SET attestedAtMs = 7 WHERE songId IN (${every(3, ids).joinToString(",")})")
        }
        assertEquals(longs(submittableDirect), afterAttest.map { it.songId })
        assertTrue(afterAttest.size < before.size)

        // A write to songs alone changes a displayed column.
        val (_, afterTitle) = latestAfterWrite(dao.observeUnsubmittedCandidates()) {
            exec("UPDATE songs SET title = 'renamed' WHERE id IN (${every(2, ids).joinToString(",")})")
        }
        assertEquals(longs(submittableDirect), afterTitle.map { it.songId })
        val renamed = every(2, ids).toSet()
        assertTrue(afterTitle.all { (it.title == "renamed") == (it.songId in renamed) })

        // A write to excluded_fingerprint_folders alone drops rows from the list.
        val victim = afterTitle.first().songId
        val (_, afterExclude) = latestAfterWrite(dao.observeUnsubmittedCandidates()) {
            exec("INSERT INTO excluded_fingerprint_folders (folderPath) VALUES ('loc/$victim')")
        }
        assertTrue(victim !in afterExclude.map { it.songId })
        assertEquals(longs(submittableDirect), afterExclude.map { it.songId })
    }

    @Test
    fun `attestedUnsentCandidates equals the direct read in songId order across pages`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val got = pagedRead("pending_enrichment") { dao.attestedUnsentCandidates() }
        val direct = longs(attestedUnsentDirect)
        assertTrue(direct.size > 200)
        assertTrue(direct.any { it < 0 } && direct.any { it > 0 })
        assertEquals(direct, got.map { it.songId })

        exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4, ids).joinToString(",")})")
        exec("UPDATE pending_enrichment SET submittedAtMs = 5 WHERE songId IN (${every(3, ids).joinToString(",")})")
        assertEquals(longs(attestedUnsentDirect), dao.attestedUnsentCandidates().map { it.songId })
    }

    @Test
    fun `pollableSubmissions equals the direct read, across more than one 5000-row page`() = runBlocking {
        val dao = db.pendingEnrichmentDao()
        // No songs are needed for this read: 5200 pending submissions, ids of both signs.
        for (i in 0 until 5200) {
            dao.upsert(
                PendingEnrichmentEntity(
                    songId = (i - 2600) * 1_000_003L,
                    stage = EnrichmentStage.FAILED,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                    submissionId = "s$i",
                    submissionStatus = if (i % 13 == 0) "accepted" else "pending",
                ),
            )
        }
        // Every row pending, so the read must cross the 5000-row page boundary.
        exec("UPDATE pending_enrichment SET submissionStatus = 'pending'")
        val all = longs(pollableDirect)
        assertEquals(5200, all.size)
        val got = pagedRead("pending_enrichment") { dao.pollableSubmissions() }
        assertEquals(all, got.map { it.songId })

        exec("DELETE FROM pending_enrichment WHERE songId % 4 = 0")
        exec("UPDATE pending_enrichment SET submissionStatus = 'accepted' WHERE songId % 5 = 0")
        assertEquals(longs(pollableDirect), dao.pollableSubmissions().map { it.songId })
    }

    @Test
    fun `pollableSubmissions over a mixed seed equals the direct read`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        assertEquals(longs(pollableDirect), dao.pollableSubmissions().map { it.songId })
        assertTrue(dao.pollableSubmissions().isNotEmpty())
    }

    @Test
    fun `observeSubmittedRows equals the direct read, newest first, and re-emits after update-only writes`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val first = pagedRead("pending_enrichment") { dao.observeSubmittedRows().first() }
        val direct = longs(submittedDirect)
        assertEquals(600, direct.size)
        assertEquals(direct, first.map { it.songId })

        // Status change is an UPDATE-only write.
        val (_, afterStatus) = latestAfterWrite(dao.observeSubmittedRows()) {
            exec("UPDATE pending_enrichment SET submissionStatus = 'rejected' WHERE songId IN (${every(3, ids).joinToString(",")}) AND attestedAtMs IS NOT NULL")
        }
        assertEquals(
            strings("SELECT submissionStatus FROM pending_enrichment WHERE attestedAtMs IS NOT NULL AND submissionStatus = 'rejected'").size,
            afterStatus.count { it.submissionStatus == "rejected" },
        )
        assertEquals(longs(submittedDirect), afterStatus.map { it.songId })

        val (_, afterDelete) = latestAfterWrite(dao.observeSubmittedRows()) {
            exec("DELETE FROM songs WHERE id IN (${every(4, ids).joinToString(",")})")
        }
        assertEquals(longs(submittedDirect), afterDelete.map { it.songId })
    }
}
