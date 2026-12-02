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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 12 → 13 migration validation via [MigrationTestHelper].
 *
 * Schema 13 (Rite of the Discerning Sieve Gate 1) supplies an explicit additive migration
 * script [AppDatabase.MIGRATION_12_13] that adds the `releaseYear` column and five new
 * indexes to the `songs` table. The other five tables in the database
 * (`filesystem_dir_cache`, `logical_song`, `song_logical_membership`,
 * `song_split_override`, `user_dedup_overrides`) are structurally unchanged and must
 * preserve their data through the upgrade.
 *
 * **Why the script-backed migration, not destructive fallback (Forge World post-Gate-1
 * [P1] closure 2026-05-06):** `song_split_override` and `user_dedup_overrides` carry
 * the listener's manual split/canonical decisions. The "cache rebuilds on schema bump"
 * rationale in `SongEntity.kt` applies to the songs table alone, not the whole database.
 * Destructive fallback would silently erase user-authored data; an additive ALTER TABLE
 * + CREATE INDEX migration preserves it.
 *
 * TA1: Opens a schema-12 database, **seeds rows in songs, song_split_override, and
 *      user_dedup_overrides**, then upgrades to schema 13 via the registered
 *      [AppDatabase.MIGRATION_12_13] script. Asserts:
 *        - `songs` rows are preserved (count + a sampled row's id).
 *        - `releaseYear` column exists and is NULL for pre-migration rows.
 *        - `song_split_override` rows are preserved (count + sampled songId).
 *        - `user_dedup_overrides` rows are preserved (count + sampled fingerprint and
 *          canonicalSongId).
 *        - Five new indexes (`index_songs_mimeType`, `index_songs_bitDepth`,
 *          `index_songs_sampleRate`, `index_songs_durationMs`, `index_songs_releaseYear`)
 *          exist on the `songs` table.
 *
 * TA2: After an app update that bumps the schema from 12 to 13, the user's manual
 *      split/canonical decisions survive intact. The library cache is unchanged
 *      (existing songs rows retain all data) but each row now has a `releaseYear`
 *      column initially NULL — populated on the next [LibrarySyncManager.sync] pass
 *      with year data from `MediaStore.Audio.Media.YEAR` (MediaStore-origin) or
 *      `MediaAnnalist` (filesystem-origin). No user-visible regression.
 *
 * TA3: Preserves user-authored data integrity per honor-or-refuse posture
 *      ([charter.§I.1] truth, not convenience). Schema migrations must not silently
 *      erase data the user has authored. Where a schema change is purely additive on
 *      a single table, the migration must be additive — destructive fallback is
 *      reserved for unexpected mismatches, not for known additive bumps.
 *
 * Rite of the Discerning Sieve — Gate 1 (schema 13). Forge World post-Gate-1
 * [P1] closure: explicit migration script preserves user-authored dedup state.
 */
@RunWith(AndroidJUnit4::class)
class Migration12_13Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_12_to_13_adds_releaseYear_column_and_indexes_preserves_user_authored_state() {
        val dbName = "migration-test-12-to-13"

        // ---- Phase 1: Create schema-12 database and seed all tables. ----
        helper.createDatabase(dbName, 12).use { db ->
            // songs: two rows with realistic data.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType, fileSize, apicOffset, apicSize) " +
                    "VALUES (1, 'Title1', 'ArtistA', 'AlbumA', 7, 200000, " +
                    "'content://media/external/audio/media/1', " +
                    "'content://media/external/audio/albumart/7', NULL, 0, " +
                    "'/storage/Music', 1700000000, 24, 96000, 0, 'audio/flac', " +
                    "1, 1, 'ArtistA', NULL, 'track1.flac', 0, 12345678, NULL, NULL)"
            )
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType, fileSize, apicOffset, apicSize) " +
                    "VALUES (2, 'Title2', 'ArtistB', 'AlbumB', 8, 180000, " +
                    "'content://media/external/audio/media/2', " +
                    "'content://media/external/audio/albumart/8', NULL, 0, " +
                    "'/storage/Music', 1700000001, NULL, NULL, 0, 'audio/mpeg', " +
                    "2, 1, 'ArtistB', NULL, 'track2.mp3', 0, 5678910, NULL, NULL)"
            )

            // song_split_override: one row — listener manually split a logical group.
            db.execSQL("INSERT INTO song_split_override (songId) VALUES (1)")

            // user_dedup_overrides: one row — listener pinned songId 2 as canonical for fingerprint.
            db.execSQL(
                "INSERT INTO user_dedup_overrides (fingerprint, canonicalSongId) " +
                    "VALUES ('abc123_test_fingerprint', 2)"
            )

            db.close()
        }

        // ---- Phase 2: Run MIGRATION_12_13 (additive script) and validate against schema 13. ----
        helper.runMigrationsAndValidate(
            dbName,
            13,
            true, // validateDroppedTables = true: nothing should be dropped.
            AppDatabase.MIGRATION_12_13,
        ).use { db ->
            // ---- songs table: rows preserved, releaseYear column added (NULL by default). ----
            db.query("SELECT COUNT(*) FROM songs").use { c ->
                assertTrue("songs table must exist", c.moveToFirst())
                assertEquals("songs rows must be preserved", 2, c.getInt(0))
            }
            db.query("SELECT releaseYear FROM songs WHERE id = 1").use { c ->
                assertTrue("Pre-migration row 1 must be readable", c.moveToFirst())
                assertTrue(
                    "releaseYear must be NULL for pre-migration rows (not populated by ALTER)",
                    c.isNull(0),
                )
            }
            // Confirm a fresh insert with releaseYear works post-migration.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, folderPath, dateAdded, " +
                    "bitDepth, sampleRate, dateModified, mimeType, trackNumber, discNumber, " +
                    "albumArtist, mbid, fileName, sourceType, fileSize, apicOffset, apicSize, " +
                    "releaseYear) VALUES " +
                    "(3, 'Title3', 'ArtistC', 'AlbumC', 9, 240000, " +
                    "'content://media/external/audio/media/3', " +
                    "'content://media/external/audio/albumart/9', NULL, 0, " +
                    "'/storage/Music', 1700000002, 16, 44100, 0, 'audio/flac', " +
                    "1, 1, 'ArtistC', NULL, 'track3.flac', 0, 987654, NULL, NULL, 1985)"
            )
            db.query("SELECT releaseYear FROM songs WHERE id = 3").use { c ->
                assertTrue("Post-migration insert must be readable", c.moveToFirst())
                assertEquals(
                    "releaseYear must round-trip correctly on post-migration insert",
                    1985,
                    c.getInt(0),
                )
            }

            // ---- song_split_override: row preserved. CRITICAL — user-authored state. ----
            db.query("SELECT COUNT(*) FROM song_split_override").use { c ->
                assertTrue("song_split_override table must exist", c.moveToFirst())
                assertEquals(
                    "song_split_override rows must be preserved (user-authored split decision)",
                    1,
                    c.getInt(0),
                )
            }
            db.query("SELECT songId FROM song_split_override WHERE songId = 1").use { c ->
                assertTrue("song_split_override row must be readable", c.moveToFirst())
                assertEquals(
                    "song_split_override.songId must round-trip from schema 12",
                    1,
                    c.getInt(0),
                )
            }

            // ---- user_dedup_overrides: row preserved. CRITICAL — user-authored state. ----
            db.query("SELECT COUNT(*) FROM user_dedup_overrides").use { c ->
                assertTrue("user_dedup_overrides table must exist", c.moveToFirst())
                assertEquals(
                    "user_dedup_overrides rows must be preserved (user-authored canonical choice)",
                    1,
                    c.getInt(0),
                )
            }
            db.query(
                "SELECT fingerprint, canonicalSongId FROM user_dedup_overrides " +
                    "WHERE fingerprint = 'abc123_test_fingerprint'"
            ).use { c ->
                assertTrue("user_dedup_overrides row must be readable", c.moveToFirst())
                assertEquals(
                    "user_dedup_overrides.fingerprint must round-trip from schema 12",
                    "abc123_test_fingerprint",
                    c.getString(0),
                )
                assertEquals(
                    "user_dedup_overrides.canonicalSongId must round-trip from schema 12",
                    2L,
                    c.getLong(1),
                )
            }

            // ---- Five new indexes on `songs` must exist post-migration. ----
            val expectedIndexes = listOf(
                "index_songs_mimeType",
                "index_songs_bitDepth",
                "index_songs_sampleRate",
                "index_songs_durationMs",
                "index_songs_releaseYear",
            )
            for (indexName in expectedIndexes) {
                db.query(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?",
                    arrayOf(indexName),
                ).use { c ->
                    assertTrue("sqlite_master query must succeed", c.moveToFirst())
                    assertEquals(
                        "Index $indexName must exist post-migration",
                        1,
                        c.getInt(0),
                    )
                }
            }
        }
    }
}
