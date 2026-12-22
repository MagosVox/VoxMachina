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

import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.dedup.makeSong
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Backups larger than the platform cursor window, against the device's own SQLite: a row read of
 * such a payload throws, while the metadata reads, a reconcile pass and the piece reads succeed.
 */
@RunWith(AndroidJUnit4::class)
class LargeBackupPayloadDeviceTest {

    private lateinit var db: AppDatabase

    private val size = 5 * 1024 * 1024
    private val tagBackup = ByteArray(size) { ((it * 31) xor (it ushr 11)).toByte() }
    private val artBackup = ByteArray(size + 7) { ((it * 17) xor (it ushr 13)).toByte() }

    private val liveId = 1L
    private val orphanId = 100L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    /** A record anchored at the live song's path but keyed by an id no song has. */
    private fun orphanRecord() = EnrichmentEntity(
        songId = orphanId,
        fingerprint = "no-live-song-has-this",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 1L,
        canonicalLocation = "/storage/test",
        fileName = "song1.flac",
        backupTagBlob = tagBackup,
        backupCapturedAtMs = 1L,
        appliedFieldsJson = """{"title":"t"}""",
        appliedAtMs = 2L,
        batchId = "batch",
    )

    private fun readRawRow(sql: String) {
        db.openHelper.readableDatabase.query(sql).use { c ->
            c.moveToFirst()
            for (i in 0 until c.columnCount) if (c.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB) c.getBlob(i)
        }
    }

    /**
     * TA1 (what tested): On the device database, stores a 5 MB tag backup, shows SELECT * throws, then
     *   runs the metadata reads, a reconcile pass that re-anchors the row and the piece read.
     *
     * TA2 (user-observable): A library that already holds a large backup opens and scans without closing,
     *   and the song can still be reverted.
     *
     * TA3 (semantics): Local contract: every stored row is readable at the platform cursor window.
     */
    @Test
    fun oversizedTagBackupIsReadByMetadataAndPiecesAcrossAReconcilePass() = runBlocking {
        val dao = db.enrichmentDao()
        db.songDao().upsert(listOf(makeSong(id = liveId)))
        assertTrue(dao.insertIfAbsent(orphanRecord()) != -1L)

        assertThrows(SQLiteBlobTooBigException::class.java) {
            readRawRow("SELECT * FROM enrichment_records WHERE songId = $orphanId")
        }

        assertTrue(dao.findBySongId(orphanId)!!.hasBackup)
        assertEquals(listOf(orphanId), dao.allRows().map { it.songId })
        assertEquals(listOf(orphanId), dao.allApplied().map { it.songId })
        assertEquals(listOf(orphanId), dao.findByBatchId("batch").map { it.songId })
        assertEquals(listOf(orphanId), dao.appliedHistory().first().map { it.songId })

        EnrichmentAnchorReconciler(
            scanGeneration = MutableStateFlow(0L),
            songDao = db.songDao(),
            enrichmentDao = dao,
        ).runReconcile()

        assertNull(dao.findBySongId(orphanId))
        val moved = dao.findBySongId(liveId)!!
        assertTrue(moved.hasBackup)
        assertNull(moved.orphanedSinceMs)

        assertArrayEquals(tagBackup, dao.readBackupTagBlob(liveId))
    }

    /**
     * TA1 (what tested): On the device database, stores a 5 MB folder image, shows SELECT * throws, then
     *   checks existence and the piece read.
     *
     * TA2 (user-observable): A large replaced cover can be restored without the app closing.
     *
     * TA3 (semantics): Local contract: every stored payload is readable at the platform cursor window.
     */
    @Test
    fun oversizedFolderImageBackupIsReadInPieces() = runBlocking {
        val dao = db.sidecarArtBackupDao()
        dao.upsert(SidecarArtBackupEntity("authority", "parent", artBackup, "cover.jpg", 1L))

        assertThrows(SQLiteBlobTooBigException::class.java) {
            readRawRow("SELECT * FROM sidecar_art_backup")
        }

        assertTrue(dao.existsByFolderKey("authority", "parent", "cover.jpg"))
        assertArrayEquals(artBackup, dao.readBackupArt("authority", "parent", "cover.jpg"))
    }
}
