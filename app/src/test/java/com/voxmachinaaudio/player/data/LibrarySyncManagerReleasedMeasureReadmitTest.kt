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

import android.net.FakeUriForQuietAnnalistTests
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Measure G2, I12 (L6): a changed file is re-admitted to the loudness scan. Pure JVM.
 *
 * Scope, stated: `sync()` itself needs a live MediaStore and SAF tree and is not driven here. The two decisions
 * (pure functions), the delete the seam performs ([LibrarySyncManager.readmitChangedSongs] against a recording fake
 * ledger) and the delete-before-upsert ORDER at both call sites (a source-order pin, comments blanked) are proven
 * separately; the recording fake records into one event log shared with a recording [SongDao] so an ordering
 * regression in `readmitChangedSongs` itself would show.
 *
 * TA1: pure inputs to both decisions; a recording DAO for the delete; source text for the call-site order.
 * TA2: a set-aside track returns to the scan when, and only when, its file really changed; the sentinel's restore,
 *      a missing cache and a broken mtime never re-admit.
 * TA3: I12; campaign section 6c G2 item 2.
 */
class LibrarySyncManagerReleasedMeasureReadmitTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = createTempDir("readmit_test")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun item(lastModified: Long) = ScanItem(
        documentUri = FakeUriForQuietAnnalistTests("content://x/doc/1"),
        displayName = "a.flac", size = 1L, mimeType = "audio/flac", lastModified = lastModified,
        parentDocId = "root:", treeAuthority = "com.android.externalstorage.documents",
    )

    private fun cached(dateModified: Long) = SongDao.SafCanonicalProjection(
        id = 5L, canonicalLocation = "/storage/ABCD-1234/a.flac", fileName = "a.flac", dateModified = dateModified,
        uri = "content://x/doc/1",
    )

    // ---- SAF key ----

    @Test
    fun `SAF - a different non-zero mtime against a non-zero cached value is a change`() {
        assertTrue(isSafFileChangedSincePriorSync(item(2_000L), cached(1_000L)))
        assertTrue("older mtime is a change too", isSafFileChangedSincePriorSync(item(500L), cached(1_000L)))
    }

    @Test
    fun `SAF - an equal mtime is not a change`() {
        assertFalse(isSafFileChangedSincePriorSync(item(1_000L), cached(1_000L)))
    }

    // TA1: cached dateModified 0 (the niche sentinel's value) against a real item mtime; asserts not a change.
    @Test
    fun `SAF - a prior dateModified of 0 (sentinel restore) is not a change`() {
        assertFalse(isSafFileChangedSincePriorSync(item(2_000L), cached(0L)))
    }

    @Test
    fun `SAF - a missing cache or a broken item mtime is not a change`() {
        assertFalse("no cached row", isSafFileChangedSincePriorSync(item(2_000L), null))
        assertFalse("mtime 0", isSafFileChangedSincePriorSync(item(0L), cached(1_000L)))
        assertFalse("negative mtime", isSafFileChangedSincePriorSync(item(-1L), cached(1_000L)))
    }

    // ---- MediaStore key ----

    @Test
    fun `MediaStore - changed ids are kept unless their prior cached value was 0`() {
        val cachedIdMap = mapOf(1L to 100L, 2L to 0L, 3L to 300L)
        assertEquals(listOf(1L, 3L), mediaStoreChangedIdsToReadmit(listOf(1L, 2L, 3L), cachedIdMap))
        assertEquals(emptyList<Long>(), mediaStoreChangedIdsToReadmit(listOf(2L), cachedIdMap))
        assertEquals(emptyList<Long>(), mediaStoreChangedIdsToReadmit(emptyList(), cachedIdMap))
    }

    // ---- the delete ----

    private class EventLog { val events = mutableListOf<String>() }

    private class RecordingFailureDao(private val log: EventLog) : LoudnessScanFailureDao {
        val deletedChunks = mutableListOf<List<Long>>()
        override suspend fun countLowBandParked(): Int = 0
        override suspend fun findBySongId(songId: Long): LoudnessScanFailureEntity? = null
        override suspend fun upsert(row: LoudnessScanFailureEntity) {}
        override suspend fun clearOnSuccess(songId: Long) {}
        override suspend fun deleteForSongs(songIds: List<Long>) {
            deletedChunks += songIds.toList()
            log.events += "failure.deleteForSongs(${songIds.size})"
        }
        override suspend fun deleteOrphans(): Int = 0
        override suspend fun countParked(): Int = 0
    }

    private class RecordingSongDao(private val log: EventLog) : NoopSongDao() {
        override suspend fun upsert(songs: List<com.voxmachinaaudio.player.data.db.SongEntity>) {
            log.events += "song.upsert"
        }
    }

    private fun makeManager(fake: LoudnessScanFailureDao?, songDao: SongDao = NoopSongDao()): LibrarySyncManager {
        val f = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        return LibrarySyncManager(
            ctx = null,
            songDao = songDao,
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
            sdkInt = Build.VERSION_CODES.TIRAMISU,
            loudnessScanFailureDaoOverride = fake,
        )
    }

    // TA1: readmitChangedSongs over three ids, then an upsert on the song fake, one shared event log; asserts the
    //      delete event precedes the upsert event and the DAO saw exactly those ids.
    @Test
    fun `the failure rows are deleted, and a following upsert comes after the delete`() = runTest {
        val log = EventLog()
        val dao = RecordingFailureDao(log)
        val songDao = RecordingSongDao(log)
        val manager = makeManager(dao, songDao)

        manager.readmitChangedSongs(listOf(10L, 11L, 12L))
        songDao.upsert(emptyList())

        assertEquals(listOf(listOf(10L, 11L, 12L)), dao.deletedChunks)
        assertEquals(listOf("failure.deleteForSongs(3)", "song.upsert"), log.events)
    }

    @Test
    fun `an empty id set deletes nothing and never calls the DAO`() = runTest {
        val dao = RecordingFailureDao(EventLog())
        makeManager(dao).readmitChangedSongs(emptyList())
        assertTrue(dao.deletedChunks.isEmpty())
    }

    @Test
    fun `a large id set is chunked to the bind-parameter limit`() = runTest {
        val dao = RecordingFailureDao(EventLog())
        val ids = (1L..2_500L).toList()
        makeManager(dao).readmitChangedSongs(ids)
        assertTrue(dao.deletedChunks.all { it.size <= FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS })
        assertEquals(ids, dao.deletedChunks.flatten())
        assertEquals(3, dao.deletedChunks.size)
    }

    @Test
    fun `with no DAO and no context readmit does nothing and does not throw`() = runTest {
        makeManager(null).readmitChangedSongs(listOf(1L, 2L))
    }

    // ---- the order at the call sites ----

    // TA1: STRUCTURAL: reads LibrarySyncManager.kt with comment lines removed. MediaStore seam: from the
    //      `if (changedIds.isNotEmpty()) {` block opener to the readmit call there is no `upsert`, and the readmit
    //      call precedes the changed-songs upsert that follows it. SAF seam: the readmit call follows the partition
    //      that collects the ids and precedes every later `upsert`. A planted-source control proves the check fails
    //      when an upsert precedes the call.
    // TA2: a crash between the delete and the upsert re-detects the change at the next sync (the old mtime is still
    //      cached): delete-first fails safe, upsert-first would lose the change forever.
    // TA3: I12 ("deletes the song's failure rows before the upsert").
    @Test
    fun `both call sites delete before any upsert`() {
        fun orderedBefore(src: String, anchor: String, call: String): Boolean {
            val a = src.indexOf(anchor)
            val c = src.indexOf(call, a)
            if (a < 0 || c < 0) return false
            val between = src.substring(a, c)
            val nextUpsert = src.indexOf(".upsert(", c).takeIf { it >= 0 } ?: Int.MAX_VALUE
            return !between.contains("upsert") && c < nextUpsert
        }
        assertFalse(orderedBefore("anchor(\n x.upsert(a)\n readmit(", "anchor(", "readmit("))
        assertTrue(orderedBefore("anchor(\n readmit(\n x.upsert(a)", "anchor(", "readmit("))

        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val src = File(root, "com/voxmachinaaudio/player/data/LibrarySyncManager.kt").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")

        assertTrue(
            "MediaStore seam: readmit first in the changedIds block",
            orderedBefore(src, "if (changedIds.isNotEmpty()) {", "readmitChangedSongs(mediaStoreChangedIdsToReadmit(changedIds, cachedIdMap))"),
        )
        assertTrue(
            "SAF seam: readmit after the partition, before any later upsert",
            orderedBefore(src, "val changedSafSongIds = HashSet<Long>()", "readmitChangedSongs(changedSafSongIds)"),
        )
        assertTrue(
            "the SAF ids are collected with the pure key, never the quiet gate's verdict",
            src.contains("isSafFileChangedSincePriorSync(item, cached)"),
        )
    }
}
