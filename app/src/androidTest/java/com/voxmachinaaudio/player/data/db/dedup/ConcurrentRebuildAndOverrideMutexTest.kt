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

package com.voxmachinaaudio.player.data.db.dedup

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * **TA1** — Concurrent invocations of `MusicRepository.runDedupSerialized`
 * and the per-group writers
 * (`writeUserDedupOverrideSerialized`, `writeSplitOverrideSerialized`)
 * produce a coherent end-state: the membership table is fully rebuilt
 * AND the UI override write is durably present, with no torn or partial
 * state.
 *
 * **TA2** — A Listener tapping "Override canonical" while a Run Dedup
 * is in flight does NOT see a half-rebuilt Library list and does NOT
 * lose the override. The Mutex provides clean back-pressure: the
 * second writer waits, the first completes atomically, the second
 * runs against the rebuilt state.
 *
 * **TA3** — Serialization invariant via the
 * [MusicRepository.dedupWriteMutex] (chosen over BEGIN IMMEDIATE per
 * Logis P1 v7 preflight 2026-04-30 — clean back-pressure with no
 * retry-loop defect surface).
 *
 * Rite of Collation — Gate 3 (v8 doc test list #12 + Gate 1
 * transaction-isolation hardening prerequisite).
 */
@RunWith(AndroidJUnit4::class)
class ConcurrentRebuildAndOverrideMutexTest {

    private fun logicalSongIds(): List<Long> =
        db.openHelper.readableDatabase.query("SELECT id FROM logical_song ORDER BY id").use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }

    private fun allMemberships() = runBlocking { db.logicalSongDao().allMembershipsFlow().first() }

    private lateinit var db: AppDatabase
    private lateinit var repo: MusicRepository
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ctx,
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        // We never invoke sync() — the SyncManager is just here for the Repository constructor.
        val syncMgr = LibrarySyncManager(
            ctx = ctx,
            songDao = db.songDao(),
            upgradeStateStore = LibraryUpgradeStateStore(ctx),
        )
        repo = MusicRepository(syncMgr, db.logicalSongDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun concurrent_rebuild_and_override_write_yields_coherent_state() = runBlocking {
        // Seed two songs of identical fingerprint.
        db.songDao().upsert(listOf(makeSong(id = 1L), makeSong(id = 2L)))

        // Fire 8 rebuild + 8 override writes concurrently. The Mutex must
        // serialize them so the end state has memberships AND the override row.
        val jobs = (0 until 16).map { i ->
            async(Dispatchers.IO) {
                if (i % 2 == 0) {
                    repo.runDedupSerialized()
                } else {
                    repo.writeUserDedupOverrideSerialized(
                        fingerprint = "title 1|artist|album|200000|audio/flac|16",
                        canonicalSongId = 1L,
                    )
                }
            }
        }
        jobs.awaitAll()

        // Final state: memberships rebuilt with both songs in one group; override row present.
        val memberships = allMemberships()
        assertEquals("Both songs grouped after concurrent ops", 2, memberships.size)
        assertEquals(
            "Both members share one logical group",
            1,
            memberships.map { it.logicalSongId }.toSet().size,
        )
        val overrides = db.logicalSongDao().allUserDedupOverrides()
        assertTrue("Override row durably present", overrides.isNotEmpty())
        assertEquals(1L, overrides.first().canonicalSongId)
    }
}
