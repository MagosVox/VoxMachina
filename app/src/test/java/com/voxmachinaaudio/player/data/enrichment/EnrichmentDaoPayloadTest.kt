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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [EnrichmentDao]'s metadata reads, column-scoped writes and piece read, against the raw table. The
 * JVM database does not prove the device cursor window; an instrumented test does that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentDaoPayloadTest : PagedReadTestBase() {

    private val piece = 1024 * 1024

    private val dao get() = db.enrichmentDao()

    private val anchorColumns = setOf(
        "fingerprint", "bitDepth", "sampleRate", "mimeType", "fileSize", "canonicalLocation", "fileName",
    )

    /** Differs from [fullEnrichmentRow] in every column but the key. */
    private fun candidate(songId: Long) = EnrichmentEntity(
        songId = songId,
        fingerprint = "new-fingerprint",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 999L,
        canonicalLocation = "/new/location",
        fileName = "new.flac",
        backupTagBlob = "candidate-backup".toByteArray(),
        backupCapturedAtMs = 7_000L,
        appliedFieldsJson = """{"title":"candidate"}""",
        appliedProvenanceJson = """{"title":"CANDIDATE"}""",
        appliedAtMs = 7_001L,
        lastRevertedAtMs = 7_002L,
        batchId = "candidate-batch",
        orphanedSinceMs = 7_003L,
    )

    private fun seedFull(songId: Long = 1L, backup: ByteArray? = "stored-backup".toByteArray()): Map<String, Any?> {
        db.seedEnrichment(fullEnrichmentRow(songId, backup))
        val row = db.rawEnrichment(songId)!!
        if (backup != null) assertTrue("seed must leave no column null: $row", row.values.none { it == null })
        return row
    }

    /** Every column of [songId] equals [before] except [changed], which hold the given values. */
    private fun assertColumns(before: Map<String, Any?>, changed: Map<String, Any?>, songId: Long = 1L) {
        assertEquals(before + changed, db.rawEnrichment(songId))
    }

    private fun anchorsOf(row: EnrichmentEntity): Map<String, Any?> = mapOf(
        "fingerprint" to row.fingerprint,
        "bitDepth" to row.bitDepth?.toLong(),
        "sampleRate" to row.sampleRate?.toLong(),
        "mimeType" to row.mimeType,
        "fileSize" to row.fileSize,
        "canonicalLocation" to row.canonicalLocation,
        "fileName" to row.fileName,
    ).also { assertEquals(anchorColumns, it.keys) }

    // --- the backup commit ---

    /**
     * TA1 (what tested): commitBackup with a candidate differing in every column, over a full row;
     *   compares all raw columns: only the seven anchor columns change.
     *
     * TA2 (user-observable): Accepting new tags a second time still lets the listener get the first
     *   original tags back.
     *
     * TA3 (semantics): Local contract: a stored tag backup is never overwritten, shortened or cleared.
     */
    @Test
    fun `commitBackup on a row holding a backup changes the seven anchor columns only`() = runBlocking {
        val before = seedFull()
        dao.commitBackup(candidate(1L))
        assertColumns(before, anchorsOf(candidate(1L)))
    }

    /**
     * TA1 (what tested): commitBackup over a row with a NULL backup; only anchors, the backup and its time
     *   change.
     *
     * TA2 (user-observable): A song that first had only a folder cover accepted can have its tags undone
     *   after a later tag change, and keeps its history.
     *
     * TA3 (semantics): Local contract: each write changes only its own columns.
     */
    @Test
    fun `commitBackup on a row with no backup adds the backup and its time, and nothing else but anchors`() = runBlocking {
        val before = seedFull(backup = null)
        dao.commitBackup(candidate(1L))
        assertColumns(
            before,
            anchorsOf(candidate(1L)) + mapOf(
                "backupTagBlob" to "candidate-backup".toByteArray().toList(),
                "backupCapturedAtMs" to 7_000L,
            ),
        )
    }

    /**
     * TA1 (what tested): commitBackup with no row; the raw row equals the candidate in every column.
     *
     * TA2 (user-observable): The first accepted change can be undone.
     *
     * TA3 (semantics): Local contract: a backup is stored before the file is written.
     */
    @Test
    fun `commitBackup with no row inserts the candidate whole`() = runBlocking {
        dao.commitBackup(candidate(1L))
        val inserted = db.rawEnrichment(1L)
        db.seedEnrichment(candidate(2L))
        assertEquals(db.rawEnrichment(2L)!! + ("songId" to 1L), inserted)
    }

    /**
     * TA1 (what tested): commitBackup over a zero-length stored backup; only anchor columns change.
     *
     * TA2 (user-observable): What was captured first is what a revert restores, even when it was empty.
     *
     * TA3 (semantics): Local contract: a stored tag backup is never overwritten, shortened or cleared.
     */
    @Test
    fun `an empty stored backup counts as a backup and is not overwritten`() = runBlocking {
        val before = seedFull(backup = ByteArray(0))
        dao.commitBackup(candidate(1L))
        assertColumns(before, anchorsOf(candidate(1L)))
    }

    // --- column-scoped writes ---

    /**
     * TA1 (what tested): insertIfAbsent over an existing row, with and without a backup in the candidate;
     *   returns -1 and no column changes.
     *
     * TA2 (user-observable): A second accept or a cover accept never costs the listener the ability to
     *   undo.
     *
     * TA3 (semantics): Local contract: a stored tag backup is never overwritten, shortened or cleared.
     */
    @Test
    fun `insertIfAbsent never replaces a row holding a backup`() = runBlocking {
        val before = seedFull()
        assertEquals(-1L, dao.insertIfAbsent(candidate(1L)))
        assertEquals(-1L, dao.insertIfAbsent(candidate(1L).copy(backupTagBlob = null)))
        assertColumns(before, emptyMap())
    }

    /**
     * TA1 (what tested): insertIfAbsent with negative ids, -1 among them; the row is stored and a repeat
     *   returns -1.
     *
     * TA2 (user-observable): Songs from folder libraries, whose ids are negative, get their history and
     *   undo like any other.
     *
     * TA3 (semantics): Local contract: -1 marks a refused insert, apart from the row id a new row returns.
     */
    @Test
    fun `insertIfAbsent stores a negative song id and reports minus one only when the row exists`() = runBlocking {
        for (id in listOf(-40_000_000_007L, -1L, -2L)) {
            assertTrue("id $id: a new row must not report -1", id == -1L || dao.insertIfAbsent(candidate(id)) != -1L)
            if (id == -1L) dao.insertIfAbsent(candidate(id))
            assertEquals(candidate(id).asRecordRow(), dao.findBySongId(id))
            assertEquals(-1L, dao.insertIfAbsent(candidate(id)))
        }
    }

    /**
     * TA1 (what tested): updateApplied with values, then nulls, over a full row; compares all raw columns.
     *
     * TA2 (user-observable): Recent Updates shows what was last written, and the original tags stay
     *   available.
     *
     * TA3 (semantics): Local contract: each write changes only its own columns.
     */
    @Test
    fun `updateApplied writes both documents, the time and the batch, and nulls overwrite`() = runBlocking {
        val before = seedFull()
        dao.updateApplied(1L, "{\"a\":1}", "{\"a\":2}", 900L, "b2")
        assertColumns(
            before,
            mapOf("appliedFieldsJson" to "{\"a\":1}", "appliedProvenanceJson" to "{\"a\":2}", "appliedAtMs" to 900L, "batchId" to "b2"),
        )
        dao.updateApplied(1L, null, null, 901L, null)
        assertColumns(
            before,
            mapOf("appliedFieldsJson" to null, "appliedProvenanceJson" to null, "appliedAtMs" to 901L, "batchId" to null),
        )
    }

    /**
     * TA1 (what tested): updateAppliedKeepingBatch over a full row; only both documents and the applied
     *   time change.
     *
     * TA2 (user-observable): Accepting a cover keeps the song in its batch and keeps its undo.
     *
     * TA3 (semantics): Local contract: each write changes only its own columns.
     */
    @Test
    fun `updateAppliedKeepingBatch leaves the batch and every other column`() = runBlocking {
        val before = seedFull()
        dao.updateAppliedKeepingBatch(1L, "{\"a\":1}", "{\"a\":2}", 900L)
        assertColumns(before, mapOf("appliedFieldsJson" to "{\"a\":1}", "appliedProvenanceJson" to "{\"a\":2}", "appliedAtMs" to 900L))
    }

    /**
     * TA1 (what tested): updateAppliedOnRevert over a full row; only both documents and the revert time
     *   change.
     *
     * TA2 (user-observable): Undoing one item leaves the rest of the history and the original tags intact.
     *
     * TA3 (semantics): Local contract: each write changes only its own columns.
     */
    @Test
    fun `updateAppliedOnRevert writes the documents and the revert time only`() = runBlocking {
        val before = seedFull()
        dao.updateAppliedOnRevert(1L, "{\"a\":1}", null, 900L)
        assertColumns(before, mapOf("appliedFieldsJson" to "{\"a\":1}", "appliedProvenanceJson" to null, "lastRevertedAtMs" to 900L))
    }

    // --- metadata reads ---

    /**
     * TA1 (what tested): Every row read over rows with a backup, none and an empty one; each returns all
     *   other columns and hasBackup.
     *
     * TA2 (user-observable): Scans, review and Recent Updates show the right state, and revert is offered
     *   exactly where a backup exists.
     *
     * TA3 (semantics): Local contract: no row read carries a payload.
     */
    @Test
    fun `every row read returns every column but the payload, with the backup flag`() = runBlocking {
        val rows = listOf(
            fullEnrichmentRow(1L),
            fullEnrichmentRow(2L, backup = null),
            fullEnrichmentRow(3L, backup = ByteArray(0)),
        )
        rows.forEach(db::seedEnrichment)
        val expected = rows.map { it.asRecordRow() }
        assertEquals(listOf(true, false, true), expected.map { it.hasBackup })

        assertEquals(expected, rows.map { dao.findBySongId(it.songId) })
        assertEquals(expected, dao.allRows())
        assertEquals(expected, dao.allApplied())
        assertEquals(expected, dao.findByBatchId("stored-batch"))
        assertEquals(expected, dao.findBySongIds(listOf(3L, 1L, 2L)))
        assertEquals(expected.toSet(), dao.appliedHistory().first().toSet())
    }

    /**
     * TA1 (what tested): Collects appliedHistory across the three applied updates; asserts the emitted
     *   order after each.
     *
     * TA2 (user-observable): Recent Updates refreshes and reorders as soon as something is accepted or
     *   reverted.
     *
     * TA3 (semantics): Local contract: appliedHistory is applied rows, newest first, re-emitted on every
     *   write.
     */
    @Test
    fun `appliedHistory reorders and re-emits after each column-scoped write`() = runBlocking {
        for (id in 1L..3L) db.seedEnrichment(fullEnrichmentRow(id).copy(appliedAtMs = id * 100))
        val latest = MutableStateFlow<List<Long>>(emptyList())
        val collector = launch(Dispatchers.Default) {
            dao.appliedHistory().collect { rows -> latest.value = rows.map { it.songId } }
        }
        suspend fun awaitOrder(vararg ids: Long) {
            val seen = withTimeoutOrNull(10_000) { latest.first { it == ids.toList() } }
            assertEquals(ids.toList(), seen ?: latest.value)
        }
        try {
            awaitOrder(3L, 2L, 1L)
            dao.updateApplied(1L, "{}", "{}", 1_000L, null)
            awaitOrder(1L, 3L, 2L)
            dao.updateAppliedKeepingBatch(2L, "{}", "{}", 2_000L)
            awaitOrder(2L, 1L, 3L)
            dao.updateAppliedOnRevert(2L, null, null, 3_000L)
            awaitOrder(1L, 3L)
        } finally {
            collector.cancel()
        }
    }

    // --- piece read ---

    /**
     * TA1 (what tested): Stores an empty and a multi-piece backup; the DAO read returns equal bytes.
     *
     * TA2 (user-observable): A large original tag block, pictures included, can be restored whole.
     *
     * TA3 (semantics): Local contract: stored bytes and read bytes are equal.
     */
    @Test
    fun `readBackupTagBlob returns an empty and a multi-piece payload whole`() = runBlocking {
        for ((i, size) in listOf(0, 5 * piece + 7).withIndex()) {
            val id = 10L + i
            val stored = payloadBytes(size, i)
            db.seedEnrichment(fullEnrichmentRow(id, stored))
            val read = dao.readBackupTagBlob(id)
            assertArrayEquals("size $size", stored, read)
        }
    }

    /**
     * TA1 (what tested): readBackupTagBlob on a row with a NULL backup and on an unknown id returns null.
     *
     * TA2 (user-observable): A song with no tag backup offers no tag restore.
     *
     * TA3 (semantics): Local contract: null means nothing stored.
     */
    @Test
    fun `readBackupTagBlob returns null for no row and for a null payload`() = runBlocking {
        db.seedEnrichment(fullEnrichmentRow(1L, backup = null))
        assertNull(dao.readBackupTagBlob(1L))
        assertNull(dao.readBackupTagBlob(2L))
    }

    /**
     * TA1 (what tested): Re-keys a row twice through reanchorGuarded; reads the backup under the new id.
     *
     * TA2 (user-observable): A renamed or re-scanned song can still be reverted.
     *
     * TA3 (semantics): Local contract: a stored tag backup is never overwritten, shortened or cleared.
     */
    @Test
    fun `a re-key moves the backup unchanged`() = runBlocking {
        val stored = payloadBytes(2 * piece + 3)
        db.seedEnrichment(fullEnrichmentRow(1L, stored))
        assertTrue(dao.reanchorGuarded(1L, 2L))
        assertArrayEquals(stored, dao.readBackupTagBlob(2L))
        assertTrue(dao.reanchorGuarded(2L, 3L, refreshFileSize = 5L))
        assertArrayEquals(stored, dao.readBackupTagBlob(3L))
        assertNull(dao.readBackupTagBlob(1L))
    }
}
