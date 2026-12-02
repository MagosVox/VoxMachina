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

package com.voxmachinaaudio.player.share

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Memento Mori — Gate 4 (backup carriage).
 *
 * Behavioral proof that [SanctumArchiveIo.commitRestore] restores the
 * `sanctum_loss_ledger` by **union-merge**, NOT wholesale-replace — the single
 * point where the ledger's archive path deliberately diverges from the three
 * sibling tables (`sanctum_events`, `sanctum_relic_art`, `sanctum_song_witness`),
 * which are `deleteAll();insertAll()`-replaced.
 *
 * The mandated case (campaign §ι.2): **restoring an OLDER archive must NOT erase a
 * since-graduated on-device loss.** Because the ledger is earned, monotonic content
 * (§sanctum.SF1), a restore may only ADD losses, never remove one.
 *
 * Same in-memory Room + Robolectric pattern as [SanctumArchiveIoTest]'s sibling
 * DAO tests — runs on the JVM (no emulator), so the union-merge behavior is proven
 * at unit-test tier rather than deferred to on-device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SanctumLossLedgerRestoreMergeTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun ledgerRow(
        fingerprint: String,
        title: String,
        artist: String? = null,
        firstHeldTs: Long? = null,
        detectedTs: Long,
    ) = SanctumLossLedgerEntity(fingerprint, title, artist, firstHeldTs, detectedTs)

    private fun archiveRow(
        fingerprint: String,
        title: String,
        artist: String? = null,
        firstHeldTs: Long? = null,
        detectedTs: Long,
    ) = SanctumArchive.LossLedgerRow(fingerprint, title, artist, firstHeldTs, detectedTs)

    /**
     * The core mandated case. On-device holds a loss ("device_only") that the older
     * archive never knew. The archive carries one loss the device lacks
     * ("archive_only"). After restore: BOTH are present — the device-only loss is
     * NOT erased (the whole reason the ledger is union-merged, not replaced).
     */
    @Test
    fun restoreMergesArchiveLossesWithoutErasingOnDeviceLosses() = runBlocking {
        val dao = db.sanctumLossLedgerDao()
        // On-device: a loss graduated on THIS device, absent from the older archive.
        dao.insert(ledgerRow("device_only|fp|300000", "Device Only", "Artist D", 100L, 5_000L))

        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
            lossLedger = listOf(
                archiveRow("archive_only|fp|300000", "Archive Only", "Artist A", 200L, 6_000L),
            ),
        )

        SanctumArchiveIo.commitRestore(db, archive)

        val fps = dao.selectAllFingerprints().toSet()
        assertEquals(
            "Restore must UNION: on-device loss preserved AND archive loss inserted",
            setOf("device_only|fp|300000", "archive_only|fp|300000"),
            fps,
        )
        // The device-only loss row is intact (the mandated invariant).
        val rows = dao.selectAll().associateBy { it.fingerprint }
        assertNotNull("device-only loss must survive the restore", rows["device_only|fp|300000"])
        assertEquals("Device Only", rows["device_only|fp|300000"]!!.title)
        assertEquals("Archive Only", rows["archive_only|fp|300000"]!!.title)
    }

    /**
     * Conflict case: a fingerprint present BOTH on-device and in the archive with a
     * DIFFERENT (earlier) archived `detectedTs`. The device keeps its OWN witnessed
     * row (insert-IGNORE, no update path) — a restore never overwrites the device's
     * witnessed detection with a foreign archive's, and never duplicates the row.
     */
    @Test
    fun restoreConflictKeepsOnDeviceRowAndDoesNotDuplicate() = runBlocking {
        val dao = db.sanctumLossLedgerDao()
        dao.insert(ledgerRow("shared|fp|300000", "On-Device Title", "Artist O", 100L, 9_000L))

        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
            lossLedger = listOf(
                // Same fingerprint, earlier detectedTs and a different title.
                archiveRow("shared|fp|300000", "Archive Title", "Artist A", 50L, 3_000L),
            ),
        )

        SanctumArchiveIo.commitRestore(db, archive)

        val rows = dao.selectAll()
        assertEquals("No duplicate row for the shared fingerprint", 1, rows.size)
        assertEquals(
            "The on-device row wins on conflict (insert-IGNORE, no update path)",
            "On-Device Title",
            rows[0].title,
        )
        assertEquals("On-device detectedTs is not overwritten", 9_000L, rows[0].detectedTs)
    }

    /**
     * A pre-Gate-4 archive (empty `lossLedger`) restored over a populated on-device
     * ledger leaves every on-device loss untouched — the merge of an empty set is a
     * no-op, never a wipe.
     */
    @Test
    fun restoreOfEmptyLedgerLeavesOnDeviceLossesIntact() = runBlocking {
        val dao = db.sanctumLossLedgerDao()
        dao.insert(ledgerRow("kept|fp|300000", "Kept Loss", null, null, 7_000L))

        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
            lossLedger = emptyList(),   // pre-Gate-4 archive shape
        )

        SanctumArchiveIo.commitRestore(db, archive)

        val rows = dao.selectAll()
        assertEquals("Empty-ledger restore must not erase an on-device loss", 1, rows.size)
        assertEquals("Kept Loss", rows[0].title)
        assertNull("Open-Hand nulls intact", rows[0].artist)
    }
}
