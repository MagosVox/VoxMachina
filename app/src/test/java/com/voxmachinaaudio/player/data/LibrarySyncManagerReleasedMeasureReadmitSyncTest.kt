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

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Rite of the Released Measure G2, I12 (L6): the PATH-level proof. The real [LibrarySyncManager.sync] runs against a
 * real Room database (the harness of [LibrarySyncManagerSteadfastCensusG1Test]), with the real
 * `loudnessScanFailureDao()` injected through `loudnessScanFailureDaoOverride`, and a [SongDao] wrapper that records
 * whether the song's failure row still exists at the instant the song upsert lands.
 *
 * Reached: the MediaStore changed-`dateModified` branch (delete-before-upsert, the cached-0 sentinel restore, crash
 * between delete and upsert then re-detection). NOT reached, and why: the SAF changed-`lastModified` branch. It lives
 * in `syncFilesystem()`, which builds `SafFilesystemScanner(ctx)` locally with no injection seam, and no fake
 * DocumentsProvider harness exists in the suite (see LibrarySyncManagerSafDocidRotationSplitTransferTest KDoc); the SAF
 * key is proven by the pure function and the source-order pin in [LibrarySyncManagerReleasedMeasureReadmitTest].
 *
 * TA1: a seeded failure row plus a changed MediaStore mtime; the row's presence is sampled inside the song upsert.
 * TA2: a set-aside track whose file changed returns to the scan, and a change that did not land is not lost.
 * TA3: I12 (delete before upsert; a prior 0 is no change; a crash between the two re-detects the change).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerReleasedMeasureReadmitSyncTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private val musicPrefix = "/storage/emulated/0/Music"

    @Suppress("DEPRECATION")
    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("readmit_sync")
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                displayName = "Music",
                authority = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY,
                grantedAt = 0L,
            ),
        )
        if (!FirstCriticalPhase.complete.isCompleted) FirstCriticalPhase.complete.complete(Unit)
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    private fun seed(id: Long, dateModified: Long) = SongEntity(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 0L, durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id", albumArtUri = null, embeddedArtPath = null,
        artResolved = false, canonicalLocation = musicPrefix, fileName = "t$id.flac", dateAdded = 0L,
        dateModified = dateModified, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    private fun failureRow(id: Long) =
        LoudnessScanFailureEntity(songId = id, failCount = 5, lastFailedAtMs = 1L, parked = true)

    /** Samples the failure row's presence at the instant each song upsert is entered; optionally throws instead. */
    private inner class ProbingSongDao(
        private val delegate: SongDao,
        var throwOnUpsert: Boolean = false,
    ) : SongDao by delegate {
        val failureRowPresentAtUpsert = mutableListOf<Boolean>()
        override suspend fun upsert(songs: List<SongEntity>) {
            failureRowPresentAtUpsert += db.loudnessScanFailureDao().findBySongId(42L) != null
            if (throwOnUpsert) throw IllegalStateException("simulated crash after the failure rows were deleted")
            delegate.upsert(songs)
        }
    }

    private fun buildManager(songDao: SongDao, idModified: Map<Long, Long>): LibrarySyncManager {
        val ctx: Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getCacheDir(): File = tempDir
            override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
            override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
        }
        val upgrade = LibraryUpgradeStateStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "u_${System.nanoTime()}.preferences_pb") }),
        )
        val runtime = LibrarySyncRuntimeStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "r_${System.nanoTime()}.preferences_pb") }),
        ).also { runBlocking { it.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) } }
        val annalist = object : MediaAnnalist() {
            override suspend fun buildFromMediaStoreSeed(mediaStoreSongEntity: SongEntity): SongEntity = mediaStoreSongEntity
        }
        return object : LibrarySyncManager(
            ctx = ctx,
            songDao = songDao,
            mediaAnnalist = annalist,
            upgradeStateStore = upgrade,
            librarySyncRuntimeStore = runtime,
            sdkInt = 33,
            loudnessScanFailureDaoOverride = db.loudnessScanFailureDao(),
        ) {
            override fun queryMediaStoreIdModified(): Map<Long, Long> = idModified
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> =
                idModified.filterKeys { it in ids }.map { (id, mtime) -> seed(id, mtime) }
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
                VersionAcquisition(mapOf("external" to "stable"), false)
        }
    }

    @Test
    fun `a changed MediaStore mtime deletes the failure row before the song upsert lands`() = runBlocking {
        db.songDao().upsert(listOf(seed(42L, 1000L)))
        db.loudnessScanFailureDao().upsert(failureRow(42L))
        val probing = ProbingSongDao(db.songDao())

        buildManager(probing, mapOf(42L to 2000L)).sync()

        assertEquals("the changed song was upserted", 2000L, db.songDao().findSongById(42L)?.dateModified)
        assertEquals(listOf(false), probing.failureRowPresentAtUpsert)
        assertNull(db.loudnessScanFailureDao().findBySongId(42L))
    }

    @Test
    fun `an unchanged mtime keeps the failure row`() = runBlocking {
        db.songDao().upsert(listOf(seed(42L, 1000L)))
        db.loudnessScanFailureDao().upsert(failureRow(42L))

        buildManager(ProbingSongDao(db.songDao()), mapOf(42L to 1000L)).sync()

        assertNotNull(db.loudnessScanFailureDao().findBySongId(42L))
    }

    @Test
    fun `a prior cached dateModified of 0 is restored without re-admitting the failure row`() = runBlocking {
        db.songDao().upsert(listOf(seed(42L, 0L)))
        db.loudnessScanFailureDao().upsert(failureRow(42L))
        val probing = ProbingSongDao(db.songDao())

        buildManager(probing, mapOf(42L to 2000L)).sync()

        assertEquals("the restore ran through the changed branch", 2000L, db.songDao().findSongById(42L)?.dateModified)
        assertEquals("the upsert was entered with the row still present", listOf(true), probing.failureRowPresentAtUpsert)
        assertNotNull("row kept", db.loudnessScanFailureDao().findBySongId(42L))
    }

    @Test
    fun `a crash after the delete leaves the old mtime cached and the next sync re-detects the change`() = runBlocking {
        db.songDao().upsert(listOf(seed(42L, 1000L)))
        db.loudnessScanFailureDao().upsert(failureRow(42L))
        val probing = ProbingSongDao(db.songDao(), throwOnUpsert = true)

        val crashed = runCatching { buildManager(probing, mapOf(42L to 2000L)).sync() }.exceptionOrNull()

        assertNotNull("the injected crash propagated out of sync()", crashed)
        assertEquals("the delete had landed before the crash", listOf(false), probing.failureRowPresentAtUpsert)
        assertNull(db.loudnessScanFailureDao().findBySongId(42L))
        assertEquals("the old mtime is still cached", 1000L, db.songDao().findSongById(42L)?.dateModified)

        // A charge lands after the crash; the re-run must delete it again because the change is re-detected.
        db.loudnessScanFailureDao().upsert(failureRow(42L))
        probing.throwOnUpsert = false
        buildManager(probing, mapOf(42L to 2000L)).sync()

        assertEquals("re-detected and landed", 2000L, db.songDao().findSongById(42L)?.dateModified)
        assertNull("re-admitted again on the re-run", db.loudnessScanFailureDao().findBySongId(42L))
        assertFalse(probing.failureRowPresentAtUpsert.last())
    }
}
