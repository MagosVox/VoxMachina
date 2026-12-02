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
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.dedup.GroupingPass
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * **TA1** — `user_dedup_overrides` and `song_split_override` rows
 * survive a database close + reopen cycle (the persistence proxy for
 * "survives app restart"); manual merge of two distinct logical groups
 * remains out-of-scope for v1 and the LogicalSongDao surface offers no
 * such API.
 *
 * **TA2** — A user's manual dedup decisions (canonical override, member
 * split) survive app restart. A user who has chosen to merge two
 * distinct logical groups manually does NOT find such an action exists
 * — manual merge is deferred per the v1 § Out Of Scope, and no UI
 * affordance for it exists.
 *
 * **TA3** — Persistence invariant on the override tables; explicit
 * "merge action deferred" guard.
 *
 * Rite of Collation — Gate 3 (v8 doc test list #1).
 */
@RunWith(AndroidJUnit4::class)
class OverrideAndSplitPersistAcrossRestartTest {

    private lateinit var dbFile: File
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        // Use a real on-disk DB so close+reopen actually re-loads from storage.
        dbFile = ctx.getDatabasePath("collation_persist_test.db")
        if (dbFile.exists()) dbFile.delete()
    }

    @After
    fun tearDown() {
        if (dbFile.exists()) dbFile.delete()
    }

    @Test
    fun override_and_split_persist_across_close_and_reopen() = runBlocking {
        // Phase 1: open DB, write override + split, close.
        Room.databaseBuilder(ctx, AppDatabase::class.java, dbFile.name)
            .allowMainThreadQueries()
            .build()
            .also { db ->
                db.songDao().upsert(listOf(makeSong(id = 1L), makeSong(id = 2L)))
                GroupingPass(db.logicalSongDao()).run()

                db.logicalSongDao().insertUserDedupOverride(
                    UserDedupOverrideEntity(
                        fingerprint = "title 1|artist|album|200000|audio/flac|16",
                        canonicalSongId = 1L,
                    )
                )
                db.logicalSongDao().insertSplitOverride(SongSplitOverrideEntity(songId = 2L))
                db.close()
            }

        // Phase 2: reopen the same DB file, verify both rows are still there.
        Room.databaseBuilder(ctx, AppDatabase::class.java, dbFile.name)
            .allowMainThreadQueries()
            .build()
            .also { db ->
                val overrides = db.logicalSongDao().allUserDedupOverrides()
                assertEquals(1, overrides.size)
                assertEquals(1L, overrides.first().canonicalSongId)

                val splits = db.logicalSongDao().allSplitOverrides()
                assertEquals(1, splits.size)
                assertEquals(2L, splits.first().songId)
                db.close()
            }
    }

    /**
     * **Merge-deferred guard** — the LogicalSongDao surface MUST NOT
     * expose any "merge two logical groups" function. The v1 § Out Of
     * Scope explicitly defers manual merge; if a Fabricator adds the
     * feature without amending the spec this test fails.
     */
    @Test
    fun merge_action_remains_unavailable_in_v1() {
        // Reflective surface check — sufficient for the deferred-feature guard.
        val daoMethods = com.voxmachinaaudio.player.data.db.LogicalSongDao::class.java
            .declaredMethods
            .map { it.name.lowercase() }
        for (forbidden in listOf("mergegroups", "mergelogicalsongs", "joingroups", "merge")) {
            assertTrue(
                "Manual merge is deferred per v1 § Out Of Scope but found method matching '$forbidden': " +
                    "$daoMethods",
                daoMethods.none { it.contains(forbidden) },
            )
        }
    }
}
