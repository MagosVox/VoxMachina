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

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 11 -> 12 migration round-trip via [MigrationTestHelper].
 *
 * TA1: [AppDatabase.MIGRATION_11_12] adds `apicOffset INTEGER` and `apicSize INTEGER`
 *      columns to `songs` with NULL values for all pre-existing rows, and no other
 *      rows or columns are affected.
 * TA2: A user upgrading from a Release that ran schema 11 (no APIC locator columns) to
 *      a Release that runs schema 12 retains all existing library data. Existing rows
 *      carry null for the new columns until the Niche Fidelity extraction pass writes
 *      real values for SOURCE_FILESYSTEM rows on the next sync.
 * TA3: Room migration discipline — [MigrationTestHelper.runMigrationsAndValidate] performs
 *      an identity-hash check, pinpointing any divergence between the hand-written DDL in
 *      [AppDatabase.MIGRATION_11_12] and Room's canonical createSql in `schemas/12.json`.
 *
 * Rite of Niche Fidelity — Gate 2.
 */
@RunWith(AndroidJUnit4::class)
class Migration11_12Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate_11_to_12_adds_apic_columns_with_null_values_and_preserves_existing_rows() {
        val dbName = "migration-test-11-to-12"

        // Seed schema-11 with one SOURCE_FILESYSTEM row and one SOURCE_MEDIASTORE row.
        helper.createDatabase(dbName, 11).use { db ->
            // SOURCE_FILESYSTEM row (sourceType = 1)
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType, fileSize) VALUES " +
                    "(-1001, 'NicheTitle', 'NicheArtist', 'NicheAlbum', 0, 180000, " +
                    "'file:///storage/Music/track.dsf', NULL, NULL, 0, '/storage/Music', " +
                    "1700000000, 1, 2822400, 1700000001, 'audio/dsf', 1, 1, NULL, NULL, " +
                    "'track.dsf', 1, 52428800)"
            )
            // SOURCE_MEDIASTORE row (sourceType = 0)
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType, fileSize) VALUES " +
                    "(42, 'MediaTitle', 'MediaArtist', 'MediaAlbum', 7, 200000, " +
                    "'content://media/external/audio/media/42', " +
                    "'content://media/external/audio/albumart/7', NULL, 0, " +
                    "'/storage/Music', 1700000000, 16, 44100, 0, 'audio/flac', " +
                    "3, 1, NULL, NULL, 'track.flac', 0, 20971520)"
            )
        }

        // Run MIGRATION_11_12 with full validation (identity-hash check against schemas/12.json).
        helper.runMigrationsAndValidate(
            dbName,
            12,
            true, // validateDroppedTables — no tables dropped; validates schema hash.
            AppDatabase.MIGRATION_11_12,
        ).use { db ->
            // ---- SOURCE_FILESYSTEM row: new columns are null; existing data preserved. ----
            db.query("SELECT id, title, apicOffset, apicSize FROM songs WHERE id = -1001").use { c ->
                assertTrue("SOURCE_FILESYSTEM row must exist after migration", c.moveToFirst())
                assertEquals(-1001L, c.getLong(0))
                assertEquals("NicheTitle", c.getString(1))
                // apicOffset (column index 2) must be null
                assertTrue("apicOffset must be null for pre-existing row", c.isNull(2))
                // apicSize (column index 3) must be null
                assertTrue("apicSize must be null for pre-existing row", c.isNull(3))
            }

            // ---- SOURCE_MEDIASTORE row: same guarantees apply. ----
            db.query("SELECT id, title, apicOffset, apicSize FROM songs WHERE id = 42").use { c ->
                assertTrue("SOURCE_MEDIASTORE row must exist after migration", c.moveToFirst())
                assertEquals(42L, c.getLong(0))
                assertEquals("MediaTitle", c.getString(1))
                assertTrue("apicOffset must be null for MediaStore row", c.isNull(2))
                assertTrue("apicSize must be null for MediaStore row", c.isNull(3))
            }

            // ---- Total row count must be exactly 2 — no rows added or lost. ----
            db.query("SELECT COUNT(*) FROM songs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Row count must be unchanged after migration", 2, c.getInt(0))
            }
        }
    }
}
