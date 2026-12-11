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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.ART_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * [LibrarySyncManager.resolveArt] over a real in-memory Room database with more unresolved rows
 * than one [ART_PAGE_SIZE] page: every row is handled exactly once across pages, a failing row
 * still settles, and progress never exceeds the total and ends with the terminal null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ResolveArtPagedRoomTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun row(id: Long, failing: Boolean = false) = SongEntity(
        id = id,
        title = "t$id",
        artist = "a",
        album = "b",
        albumId = 1L,
        durationMs = 1000L,
        uri = if (failing) "file:///nonexistent/dir/$id.flac" else "content://media/external/audio/media/${id.toString().replace('-', 'n')}",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        fileName = "f$id.flac",
        sourceType = if (failing) SongEntity.SOURCE_FILESYSTEM else SongEntity.SOURCE_MEDIASTORE,
        apicOffset = if (failing) 0L else null,
        apicSize = if (failing) 10 else null,
    )

    @Test
    fun `more than one page of unresolved rows are each resolved exactly once`() {
        val total = 450
        assertTrue(total > 2 * ART_PAGE_SIZE)
        val ids = (1..total).map { (it - 150).toLong() * 7L }  // mixed negative / zero / positive
        val failingIds = setOf(ids[3], ids[ART_PAGE_SIZE + 5], ids.last())
        runBlocking { db.songDao().upsert(ids.map { row(it, it in failingIds) }) }

        val real = db.songDao()
        val pageCalls = Collections.synchronizedList(mutableListOf<Long>())
        val handled = Collections.synchronizedList(mutableListOf<Long>())
        val countingDao = object : SongDao by real {
            override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<UnresolvedArtWithApic> {
                pageCalls += afterId
                return real.unresolvedArtPage(afterId, limit).also { page -> handled += page.map { it.songId } }
            }
        }
        val progress = Collections.synchronizedList(mutableListOf<LibrarySyncManager.ArtScanProgress?>())
        val store = LibraryUpgradeStateStore(
            PreferenceDataStoreFactory.create(produceFile = { tempFolder.newFile("art_paged.preferences_pb") }),
        )
        val manager = object : LibrarySyncManager(
            ctx = RuntimeEnvironment.getApplication(),
            songDao = countingDao,
            upgradeStateStore = store,
        ) {
            override fun emitArtScanProgress(value: ArtScanProgress?) {
                progress += value
                super.emitArtScanProgress(value)
            }
        }

        runBlocking { manager.resolveArt() }

        // More than one page was drained (450 rows, 200 per page: pages of 200, 200, 50, then none).
        assertTrue("expected >1 page, got ${pageCalls.size}", pageCalls.size > 1)
        assertEquals(Long.MIN_VALUE, pageCalls.first())
        // Each row was handed to resolution exactly once.
        assertEquals(ids.sorted(), handled.sorted())
        // Every row, including the failing ones, is settled in the database.
        val unresolved = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM songs WHERE artResolved = 0")
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals(0, unresolved)
        // Progress: never above total, seeded at 0, terminal null last and only once.
        val nonNull = progress.filterNotNull()
        assertTrue(nonNull.isNotEmpty())
        assertTrue(nonNull.all { it.total == total && it.current in 0..total })
        assertEquals(0, nonNull.first().current)
        assertNull(progress.last())
        assertEquals(1, progress.count { it == null })
    }
}
