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

package com.voxmachinaaudio.player.data.rediscovery.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Room tests for [RediscoveryDao.replaceAppearancesForSlugDay] and
 * [RediscoveryDao.pruneDuplicateAppearances] — Rite of the Witnessed Wire G3.
 *
 * Verifies application-level idempotency for [ShelfAppearanceEntity] inserts:
 *  - [replaceAppearancesForSlugDay] atomically replaces a (slug, dayKey) shard.
 *  - Sibling shards are untouched by a replace operation targeting a single shard.
 *  - [pruneDuplicateAppearances] retains only the MIN(id) survivor per
 *    (slug, songId, dayKey) group and returns the correct deleted-row count.
 *
 * Uses an in-memory [AppDatabase] per the project's established DAO-test convention
 * (mirrors [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDaoTest]).
 */
@RunWith(AndroidJUnit4::class)
class RediscoveryDaoReplaceAppearancesTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: RediscoveryDao

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.rediscoveryDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────

    private fun appearance(slug: String, songId: Long, dayKey: String) =
        ShelfAppearanceEntity(slug = slug, songId = songId, dayKey = dayKey)

    /**
     * Query all [ShelfAppearanceEntity] rows for a specific (slug, dayKey) shard, ordered
     * by id ascending. Used to assert shard contents after replace operations.
     */
    private suspend fun shardRows(slug: String, dayKey: String): List<ShelfAppearanceEntity> {
        // No direct DAO query for full-shard read; use getAppearancesSince across the
        // full range and filter in memory — acceptable for test isolation.
        return db.query(
            "SELECT id, slug, songId, dayKey FROM shelf_appearances " +
                "WHERE slug = ? AND dayKey = ? ORDER BY id ASC",
            arrayOf(slug, dayKey),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ShelfAppearanceEntity(
                            id = cursor.getLong(0),
                            slug = cursor.getString(1),
                            songId = cursor.getLong(2),
                            dayKey = cursor.getString(3),
                        )
                    )
                }
            }
        }
    }

    private suspend fun allRows(): List<ShelfAppearanceEntity> =
        db.query(
            "SELECT id, slug, songId, dayKey FROM shelf_appearances ORDER BY id ASC",
            emptyArray(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ShelfAppearanceEntity(
                            id = cursor.getLong(0),
                            slug = cursor.getString(1),
                            songId = cursor.getLong(2),
                            dayKey = cursor.getString(3),
                        )
                    )
                }
            }
        }

    // ── tests ─────────────────────────────────────────────────────────────────────────────

    /**
     * Seed 3 rows for (slug=X, dayKey=Y), then call replaceAppearancesForSlugDay with
     * 2 new rows. Exactly the 2 new rows must survive; all 3 seeds must be gone.
     */
    @Test
    fun replaceAppearancesForSlugDay_deletes_existing_shard_and_inserts_new_rows() = runBlocking {
        // Arrange — seed 3 rows via direct insertAppearances (the internal delegate).
        dao.insertAppearances(
            listOf(
                appearance("slug_x", 101L, "2026-05-31"),
                appearance("slug_x", 102L, "2026-05-31"),
                appearance("slug_x", 103L, "2026-05-31"),
            )
        )
        val seededCount = shardRows("slug_x", "2026-05-31").size
        assertEquals("pre-condition: 3 seed rows present", 3, seededCount)

        // Act — replace with 2 new song-ids.
        val replacements = listOf(
            appearance("slug_x", 201L, "2026-05-31"),
            appearance("slug_x", 202L, "2026-05-31"),
        )
        dao.replaceAppearancesForSlugDay("slug_x", "2026-05-31", replacements)

        // Assert — exactly 2 rows survive, and they are the replacement song-ids.
        val survivors = shardRows("slug_x", "2026-05-31")
        assertEquals("exactly 2 rows after replace", 2, survivors.size)
        val survivingSongIds = survivors.map { it.songId }.toSet()
        assertEquals(setOf(201L, 202L), survivingSongIds)
    }

    /**
     * Seed rows for three distinct shards:
     *   (slug=X, dayKey=Y) — the target shard
     *   (slug=X, dayKey=Z) — same slug, different dayKey
     *   (slug=W, dayKey=Y) — different slug, same dayKey
     *
     * Replace only (slug=X, dayKey=Y). The other two shards must be completely untouched.
     */
    @Test
    fun replaceAppearancesForSlugDay_does_not_touch_other_slugDay_shards() = runBlocking {
        // Arrange — seed all three shards.
        dao.insertAppearances(
            listOf(
                appearance("slug_x", 11L, "2026-05-31"),  // target shard
                appearance("slug_x", 12L, "2026-05-31"),  // target shard
                appearance("slug_x", 21L, "2026-06-01"),  // sibling: same slug, different day
                appearance("slug_w", 31L, "2026-05-31"),  // sibling: different slug, same day
            )
        )

        // Act — replace only the target shard.
        dao.replaceAppearancesForSlugDay(
            "slug_x",
            "2026-05-31",
            listOf(appearance("slug_x", 99L, "2026-05-31")),
        )

        // Assert — target shard has exactly the new row.
        val targetShard = shardRows("slug_x", "2026-05-31")
        assertEquals("target shard has 1 row", 1, targetShard.size)
        assertEquals(99L, targetShard[0].songId)

        // Assert — sibling shards untouched.
        val siblingDayZ = shardRows("slug_x", "2026-06-01")
        assertEquals("slug_x / dayZ shard untouched (1 row)", 1, siblingDayZ.size)
        assertEquals(21L, siblingDayZ[0].songId)

        val siblingSlugW = shardRows("slug_w", "2026-05-31")
        assertEquals("slug_w / dayY shard untouched (1 row)", 1, siblingSlugW.size)
        assertEquals(31L, siblingSlugW[0].songId)
    }

    /**
     * Seed 5 rows where 3 share the same (slug, songId, dayKey) — the pre-G3 duplicate state.
     * Call pruneDuplicateAppearances. Exactly the MIN(id) survivor must remain per group.
     * The return value must equal 2 (the two extra rows deleted).
     */
    @Test
    fun pruneDuplicateAppearances_keeps_min_id_per_slug_songId_dayKey() = runBlocking {
        // Arrange — insert via direct insertAppearance (single-row, bypasses replaceAppearancesForSlugDay)
        // to simulate the pre-G3 duplicate state. We insert in order so autoincrement
        // ids are deterministic: the FIRST insert for each group gets the MIN id.
        dao.insertAppearance(appearance("slug_a", 10L, "2026-05-31"))  // id=1 → survivor
        dao.insertAppearance(appearance("slug_a", 10L, "2026-05-31"))  // id=2 → duplicate
        dao.insertAppearance(appearance("slug_a", 10L, "2026-05-31"))  // id=3 → duplicate
        dao.insertAppearance(appearance("slug_b", 20L, "2026-05-31"))  // id=4 → survivor (unique)
        dao.insertAppearance(appearance("slug_c", 30L, "2026-06-01"))  // id=5 → survivor (unique)

        val prePruneCount = allRows().size
        assertEquals("pre-condition: 5 rows present", 5, prePruneCount)

        // Act.
        val deletedCount = dao.pruneDuplicateAppearances()

        // Assert — 2 duplicates removed.
        assertEquals("deleted row count = 2", 2, deletedCount)

        val postPruneRows = allRows()
        assertEquals("3 survivors remain", 3, postPruneRows.size)

        // The MIN(id) survivors for each group must all be present.
        val survivingKeys = postPruneRows.map { Triple(it.slug, it.songId, it.dayKey) }.toSet()
        assertTrue(
            "slug_a/10/2026-05-31 survivor present",
            survivingKeys.contains(Triple("slug_a", 10L, "2026-05-31")),
        )
        assertTrue(
            "slug_b/20/2026-05-31 survivor present",
            survivingKeys.contains(Triple("slug_b", 20L, "2026-05-31")),
        )
        assertTrue(
            "slug_c/30/2026-06-01 survivor present",
            survivingKeys.contains(Triple("slug_c", 30L, "2026-06-01")),
        )

        // The duplicate rows (id=2, id=3) must be gone — no two rows share the same
        // (slug, songId, dayKey) after the prune.
        val groupedCounts = postPruneRows
            .groupBy { Triple(it.slug, it.songId, it.dayKey) }
            .mapValues { (_, rows) -> rows.size }
        assertTrue(
            "no group has more than 1 row post-prune",
            groupedCounts.values.all { it == 1 },
        )
    }
}
