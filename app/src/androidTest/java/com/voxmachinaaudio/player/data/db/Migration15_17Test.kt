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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 15 -> 17 destructive-fallback validation via [MigrationTestHelper].
 *
 * Schema 16 (Loosened Collation Gate 1, 2026-05-10) and schema 17 (Gate 2,
 * 2026-05-11) both have NO migration script registered — Regent-authorized
 * destructive at each hop. Combined: any device on schema <= 15 upgrading to
 * the current head 17 takes the destructive path; user-authored dedup state
 * is accepted-loss; first post-upgrade sync re-ingests + re-groups.
 *
 * TA1: A schema-15 fixture pre-populated with one `user_dedup_overrides`
 *      row + one `song_split_override` row is destructively migrated to
 *      schema 17 by Room's `fallbackToDestructiveMigration(dropAllTables =
 *      true)` path. All four affected tables (`user_dedup_overrides`,
 *      `song_split_override`, `logical_song`, `song_logical_membership`)
 *      exist and are empty post-upgrade. Room's open-time schema-hash check
 *      against `schemas/17.json` succeeds.
 *
 * TA2: A user upgrading across the 15 -> 17 boundary loses any pinned
 *      canonical choices and split markers (the rite-doc declares this as
 *      accepted loss); they do not see an `IllegalStateException` at startup.
 *
 * TA3: Migration posture is destructive at this hop. Test pins the
 *      destructive contract: post-upgrade tables exist (schema-validated by
 *      Room) but rows do not survive.
 *
 * Rite of the Loosened Collation -- Gates 1 + 2.
 */
@RunWith(AndroidJUnit4::class)
class Migration15_17Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate_15_to_17_destructive_fallback_drops_user_authored_state_and_validates_schema() {
        val dbName = "migration-test-15-to-17"

        // ---- Phase 1: Seed schema-15 with user-authored dedup state. ----
        helper.createDatabase(dbName, 15).use { db ->
            db.execSQL(
                "INSERT INTO user_dedup_overrides (fingerprint, canonicalSongId) " +
                    "VALUES ('legacy_six_axis_fp_value', 7)"
            )
            db.execSQL("INSERT INTO song_split_override (songId) VALUES (11)")
            db.close()
        }

        // ---- Phase 2: Open at schema 17 via the production builder. The
        //               MigrationTestHelper does not traverse destructive
        //               paths automatically, so we drive the upgrade through
        //               Room itself. The helper-created DB file persists
        //               under `dbName`; pointing the builder at the same
        //               name resumes it.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            dbName,
        )
            .addMigrations(AppDatabase.MIGRATION_12_13)
            .fallbackToDestructiveMigration(dropAllTables = true)
            .build()

        try {
            val openHelper = db.openHelper
            openHelper.writableDatabase.use { writable ->
                writable.query("PRAGMA user_version").use { c ->
                    assertTrue("PRAGMA user_version must be readable", c.moveToFirst())
                    assertEquals(
                        "Schema version must be 17 after destructive migration",
                        17,
                        c.getInt(0),
                    )
                }

                writable.query("SELECT COUNT(*) FROM user_dedup_overrides").use { c ->
                    assertTrue("user_dedup_overrides table must exist post-upgrade", c.moveToFirst())
                    assertEquals(
                        "user_dedup_overrides rows must NOT survive destructive 15 -> 17",
                        0,
                        c.getInt(0),
                    )
                }
                writable.query("SELECT COUNT(*) FROM song_split_override").use { c ->
                    assertTrue("song_split_override table must exist post-upgrade", c.moveToFirst())
                    assertEquals(
                        "song_split_override rows must NOT survive destructive 15 -> 17",
                        0,
                        c.getInt(0),
                    )
                }

                writable.query("SELECT COUNT(*) FROM logical_song").use { c ->
                    assertTrue("logical_song table must exist post-upgrade", c.moveToFirst())
                    assertEquals(
                        "logical_song rows must NOT survive destructive 15 -> 17",
                        0,
                        c.getInt(0),
                    )
                }
                writable.query("SELECT COUNT(*) FROM song_logical_membership").use { c ->
                    assertTrue(
                        "song_logical_membership table must exist post-upgrade",
                        c.moveToFirst(),
                    )
                    assertEquals(
                        "song_logical_membership rows must NOT survive destructive 15 -> 17",
                        0,
                        c.getInt(0),
                    )
                }
            }
        } finally {
            db.close()
        }
    }
}
