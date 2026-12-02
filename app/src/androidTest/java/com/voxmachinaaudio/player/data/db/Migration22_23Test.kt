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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 22 → 23 migration validation via [MigrationTestHelper] — Rite of
 * the Tributary Sanctum (rev6.4.1) G4 instrumented test.
 *
 * The migration drops the seven pre-rite Sanctum tables
 * (`engine_counters`, `dac_bindings`, `playback_intervals`,
 * `daily_audible_marker`, `track_play_counts`, `album_play_counts`,
 * `artist_play_counts`) and creates the new `sanctum_events` event-log
 * spine with its five declared indices. Library cache (`songs` etc.) is
 * untouched.
 *
 * **Schema-hash-mismatch crash failure mode** (campaign doc Notes
 * section, load-bearing): if the Migration script's DDL diverges from
 * Room's expectation for v23, Room throws `IllegalStateException` at
 * startup → the app crashes for any device upgrading from v22.
 * `fallbackToDestructiveMigration` does NOT rescue from a registered-
 * migration identity-hash mismatch. `runMigrationsAndValidate` here
 * catches that hash mismatch in CI before deploy.
 *
 * **Library-cache preservation:** the migration touches only the seven
 * Sanctum tables; `songs` and the rest of the library cache must
 * survive row-for-row.
 */
@RunWith(AndroidJUnit4::class)
class Migration22_23Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_22_to_23_drops_seven_sanctum_tables_and_creates_sanctum_events_with_indices() {
        val dbName = "migration-test-22-to-23"

        // Phase 1: Create schema-22 database. Seed one row in songs (library
        // cache survivor) and one row in each of the seven pre-rite Sanctum
        // tables (to assert the DROP semantics).
        helper.createDatabase(dbName, 22).use { db ->
            // Library cache survivor row.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear, compressionType, " +
                    "containerFormat) " +
                    "VALUES (1, 'Survivor', 'Artist', 'Album', 7, 200000, " +
                    "'content://media/external/audio/media/1', NULL, NULL, 0, " +
                    "'saf://tree/dir', NULL, NULL, 1700000001, 16, 44100, " +
                    "1700000001, 'audio/flac', NULL, NULL, NULL, NULL, 'track.flac', 0, " +
                    "12345678, NULL, NULL, NULL, NULL, NULL)"
            )

            // Sanity assertion — confirm the seven Sanctum tables exist at v22.
            for (t in PRE_RITE_SANCTUM_TABLES) {
                db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='$t'").use { c ->
                    assertTrue("Pre-rite Sanctum table '$t' must exist at v22", c.moveToFirst())
                }
            }
            db.close()
        }

        // Phase 2: Run MIGRATION_22_23 with identity-hash validation against 23.json.
        helper.runMigrationsAndValidate(
            dbName,
            23,
            true, // validateDroppedTables
            AppDatabase.MIGRATION_22_23,
        ).use { db ->

            // 2a. All seven pre-rite Sanctum tables MUST be dropped.
            for (t in PRE_RITE_SANCTUM_TABLES) {
                db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='$t'").use { c ->
                    assertFalse(
                        "Pre-rite Sanctum table '$t' must be dropped by Migration_22_23",
                        c.moveToFirst(),
                    )
                }
            }

            // 2b. sanctum_events MUST exist.
            db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'").use { c ->
                assertTrue("sanctum_events table must be created by Migration_22_23", c.moveToFirst())
            }

            // 2c. All five declared indices MUST exist on sanctum_events.
            for (ix in SANCTUM_EVENTS_INDICES) {
                db.query(
                    "SELECT name FROM sqlite_master WHERE type='index' AND name='$ix' AND tbl_name='sanctum_events'"
                ).use { c ->
                    assertTrue("Index '$ix' must exist on sanctum_events after migration", c.moveToFirst())
                }
            }

            // 2d. Library-cache survivor row MUST be readable across a broad
            // column subset — guards against "table re-created with one default
            // row" regressions that single-column SELECTs would miss.
            db.query(
                "SELECT id, title, artist, album, durationMs, embeddedArtPath, " +
                    "compressionType, containerFormat, mimeType, fileName FROM songs WHERE id = 1"
            ).use { c ->
                assertTrue("songs row must survive Migration_22_23", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("Survivor", c.getString(1))
                assertEquals("Artist", c.getString(2))
                assertEquals("Album", c.getString(3))
                assertEquals(200_000L, c.getLong(4))
                assertTrue(
                    "embeddedArtPath (NULL at seed) must remain NULL post-migration",
                    c.isNull(5),
                )
                assertTrue("compressionType (NULL at seed) must remain NULL", c.isNull(6))
                assertTrue("containerFormat (NULL at seed) must remain NULL", c.isNull(7))
                assertEquals("audio/flac", c.getString(8))
                assertEquals("track.flac", c.getString(9))
            }
        }
    }

    companion object {
        private val PRE_RITE_SANCTUM_TABLES = listOf(
            "engine_counters",
            "dac_bindings",
            "playback_intervals",
            "daily_audible_marker",
            "track_play_counts",
            "album_play_counts",
            "artist_play_counts",
        )

        private val SANCTUM_EVENTS_INDICES = listOf(
            "idx_axis_value",
            "idx_dayKey",
            "idx_deviceKey",
            "idx_songId",
            "idx_session_start_ts",
        )
    }
}
