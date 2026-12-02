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

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * Schema 9 -> 10 migration round-trip via [MigrationTestHelper].
 *
 * TA1: MIGRATION_9_10 preserves all rows in `songs` and `filesystem_dir_cache`,
 *      and the four new tables (`logical_song`, `song_logical_membership`,
 *      `song_split_override`, `user_dedup_overrides`) exist and are queryable
 *      with zero rows.
 * TA2: A user upgrading from a Release that ran schema 9 to a Release that
 *      runs schema 10 does not lose existing library cache or directory cache
 *      entries, and starts the new release with logical-song state empty
 *      (nothing to display in the toggle until the dedup pass runs).
 * TA3: Room migration discipline (Rite of Collation Gate 1 schema bump). The
 *      MigrationTestHelper.runMigrationsAndValidate identity-hash check
 *      pinpoints any divergence between the migration's hand-written DDL and
 *      Room's canonical createSql in schemas/.../10.json.
 */
@RunWith(AndroidJUnit4::class)
class SchemaMigration9To10Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate_9_to_10_preserves_existing_rows_and_creates_empty_new_tables() {
        val dbName = "migration-test-9-to-10"

        // Seed schema-9 with one songs row + one filesystem_dir_cache row.
        helper.createDatabase(dbName, 9).use { db ->
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType) VALUES " +
                    "(42, 'TheTitle', 'TheArtist', 'TheAlbum', 7, 200000, 'content://x', " +
                    "NULL, NULL, 0, '/storage/test', 1700000000, 16, 44100, 0, 'audio/flac', " +
                    "1, 1, NULL, NULL, 'song.flac', 0)"
            )
            db.execSQL(
                "INSERT INTO filesystem_dir_cache (canonicalPath, mtime) VALUES " +
                    "('/storage/test', 12345)"
            )
            // close() implicit via use{}.
        }

        // Run MIGRATION_9_10 with validation.
        helper.runMigrationsAndValidate(
            dbName,
            10,
            true, // validateDroppedTables — no tables dropped here, but cheap.
            AppDatabase.MIGRATION_9_10,
        ).use { db ->
            // Existing rows preserved.
            db.query("SELECT id, title FROM songs WHERE id = 42").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(42L, c.getLong(0))
                assertEquals("TheTitle", c.getString(1))
            }
            db.query("SELECT mtime FROM filesystem_dir_cache WHERE canonicalPath = '/storage/test'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(12345L, c.getLong(0))
            }

            // Four new tables exist and are empty.
            for (table in listOf(
                "logical_song",
                "song_logical_membership",
                "song_split_override",
                "user_dedup_overrides",
            )) {
                db.query("SELECT COUNT(*) FROM $table").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("Table $table should be empty after migration", 0, c.getInt(0))
                }
            }
        }
    }
}
