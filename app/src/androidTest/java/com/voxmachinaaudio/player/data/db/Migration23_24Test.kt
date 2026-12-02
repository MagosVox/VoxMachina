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
 * Schema 23 → 24 migration validation via [MigrationTestHelper] — Rite of the
 * Witnessed Wire (2026-05-31); amended by Rite of the Quiet Forge G1 (2026-06-05).
 *
 * **What this validates:** the squashed [AppDatabase.MIGRATION_23_24] body that
 * absorbs the five un-released internal-dev schemas (Patient Witness adds
 * `lastEnrichedDateModified`; Wider Witness adds genre/composer/compilation/bpm/
 * initialKey + 2 indices; Rediscovery Augury G1 creates 3 tables;
 * Rediscovery Augury G5 + Knowing Auguries G1 add 9 more columns to
 * `shelf_materializations`, subsumed into the CREATE TABLE) PLUS the three
 * Quiet Forge tables (`sanctum_relic_art`, `sanctum_song_witness`,
 * `sanctum_reconciler_memo`) added to the migration body as a pre-release
 * amendment.
 *
 * **Schema-hash-mismatch crash failure mode (load-bearing):** if the squashed
 * MIGRATION_23_24 body's DDL diverges from Room's expected v24 schema hash, Room
 * throws `IllegalStateException` at app startup → the app crashes for any device
 * upgrading from v23 (the last released schema, versionCode 58 / 1.4a @ 53e08f841).
 * `fallbackToDestructiveMigration` does NOT rescue from a registered-migration
 * identity-hash mismatch. Both [MigrationTestHelper.runMigrationsAndValidate] and the
 * `true` `validateDroppedTables` parameter enforce the identity-hash check.
 *
 * **Sanctum events survival (P-I10 safety net):** the migration MUST NOT touch
 * `sanctum_events`. Seeding a `sanctum_events` row and asserting it survives
 * post-migration is the load-bearing guard against accidentally issuing a DROP TABLE
 * or destructive rebuild of the Sanctum spine. Loss of `sanctum_events` rows would
 * permanently erase the listener's play history — the highest-blast-radius failure.
 *
 * **CREATE INDEX discipline** ([[feedback-room-index-migration-create-index-discipline]]):
 * SongEntity declares `@Index("genre")` and `@Index("compilation")` — the migration
 * body must include matching `CREATE INDEX` statements; otherwise Room's identity-hash
 * validation throws on first launch. The hotfix 2026-05-30 (device crash for the
 * pre-squash MIGRATION_24_25 body) established this discipline; the squashed body
 * preserves it inline.
 */
@RunWith(AndroidJUnit4::class)
class Migration23_24Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_23_to_24_applies_full_squashed_delta_preserving_existing_rows_and_sanctum() {
        val dbName = "migration-test-23-to-24-squashed"

        // Phase 1: Create schema-23 database. Seed one songs row (v23 column shape —
        // no Patient/Wider/Augury columns at v23) and one sanctum_events row
        // (Sanctum survival guard).
        helper.createDatabase(dbName, 23).use { db ->
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear, compressionType, " +
                    "containerFormat) " +
                    "VALUES (42, 'Patient Song', 'Artist One', 'Album One', 99, 240000, " +
                    "'content://media/external/audio/media/42', NULL, NULL, 0, " +
                    "'saf://tree/music', NULL, NULL, 1700000042, 24, 96000, " +
                    "1700000042, 'audio/flac', 1, NULL, NULL, NULL, 'patient.flac', 0, " +
                    "9876543, NULL, NULL, 2022, NULL, NULL)"
            )

            // Sanctum events survival row — P-I10 safety net. v23 sanctum_events has
            // 12 columns per MIGRATION_22_23 / Rite of the Tributary Sanctum G1.
            db.execSQL(
                "INSERT INTO sanctum_events (id, startTs, endTs, dayKey, axis, value, " +
                    "intValue, songId, albumId, artistId, deviceKey, localHour) " +
                    "VALUES (1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    "'whole_track', NULL, 42, 99, 'artist one', 'device-a', 10)"
            )
            db.close()
        }

        // Phase 2: Run squashed MIGRATION_23_24 with identity-hash validation against 24.json.
        helper.runMigrationsAndValidate(
            dbName,
            24,
            true, // validateDroppedTables
            AppDatabase.MIGRATION_23_24,
        ).use { db ->

            // ---- 2a. songs: 6 new nullable columns must exist ----
            val expectedNewSongsColumns = setOf(
                "lastEnrichedDateModified",
                "genre",
                "composer",
                "compilation",
                "bpm",
                "initialKey",
            )
            val foundSongsColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(songs)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundSongsColumns += c.getString(nameIdx)
                }
            }
            expectedNewSongsColumns.forEach { col ->
                assertTrue(
                    "songs.$col column must exist after squashed MIGRATION_23_24",
                    col in foundSongsColumns,
                )
            }

            // ---- 2b. songs: 2 new indices must exist ----
            val expectedNewSongsIndices = setOf("index_songs_genre", "index_songs_compilation")
            val foundIndices = mutableSetOf<String>()
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='songs'"
            ).use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundIndices += c.getString(nameIdx)
                }
            }
            expectedNewSongsIndices.forEach { idx ->
                assertTrue(
                    "$idx must exist after squashed MIGRATION_23_24 (load-bearing per " +
                        "Room identity-hash discipline)",
                    idx in foundIndices,
                )
            }

            // ---- 2c. Seeded songs row must survive with original columns intact + new cols NULL ----
            db.query(
                "SELECT id, title, artist, album, durationMs, mimeType, fileName, albumArtist, " +
                    "lastEnrichedDateModified, genre, composer, compilation, bpm, initialKey " +
                    "FROM songs WHERE id = 42"
            ).use { c ->
                assertTrue("songs survivor row (id=42) must survive squashed migration", c.moveToFirst())
                assertEquals(42L, c.getLong(0))
                assertEquals("Patient Song", c.getString(1))
                assertEquals("Artist One", c.getString(2))
                assertEquals("Album One", c.getString(3))
                assertEquals(240_000L, c.getLong(4))
                assertEquals("audio/flac", c.getString(5))
                assertEquals("patient.flac", c.getString(6))
                assertTrue("albumArtist (NULL at seed) must remain NULL", c.isNull(7))
                // All 6 new nullable columns must be NULL on pre-migration rows.
                assertTrue("lastEnrichedDateModified must be NULL on pre-migration row", c.isNull(8))
                assertTrue("genre must be NULL on pre-migration row", c.isNull(9))
                assertTrue("composer must be NULL on pre-migration row", c.isNull(10))
                assertTrue("compilation must be NULL on pre-migration row", c.isNull(11))
                assertTrue("bpm must be NULL on pre-migration row", c.isNull(12))
                assertTrue("initialKey must be NULL on pre-migration row", c.isNull(13))
                assertFalse("Must be exactly one matching row", c.moveToNext())
            }

            // ---- 2d. Three new Rediscovery tables must exist ----
            val expectedNewTables = setOf(
                "shelf_materializations",
                "shelf_appearances",
                "shelf_materialization_trace",
            )
            val foundTables = mutableSetOf<String>()
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'shelf_%'"
            ).use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundTables += c.getString(nameIdx)
                }
            }
            expectedNewTables.forEach { t ->
                assertTrue("Table $t must exist after squashed MIGRATION_23_24", t in foundTables)
            }

            // ---- 2e. shelf_materializations carries all 19 final-shape columns ----
            val expectedShelfMatColumns = setOf(
                "id", "slug", "dayKey", "chunk", "songIds", "hidden", "hiddenReason",
                "materializedAtMs", "wagerModeBySongId", "firstRenderDayKey",
                // schema-27 honest-context-snapshot (subsumed)
                "matchedVibeSlug", "composerForTitle", "genreForTitle", "anchorAlbumCount",
                // schema-28 honest-context-snapshot (subsumed)
                "topFateCountAtMaterialization", "topAnchorDensityAtMaterialization",
                "composerPlays30d", "longestLapseDaysAtMaterialization", "genrePlays30d",
            )
            val foundShelfMatColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(shelf_materializations)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundShelfMatColumns += c.getString(nameIdx)
                }
            }
            assertEquals(
                "shelf_materializations must have exactly the 19 final-shape columns",
                expectedShelfMatColumns,
                foundShelfMatColumns,
            )

            // ---- 2f. shelf_* indices must exist ----
            val expectedShelfIndices = setOf(
                "index_shelf_materializations_slug_dayKey_chunk",
                "index_shelf_appearances_slug_songId",
                "index_shelf_appearances_dayKey",
                "index_shelf_materialization_trace_slug_dayKey",
            )
            val foundShelfIndices = mutableSetOf<String>()
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name LIKE 'shelf_%'"
            ).use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundShelfIndices += c.getString(nameIdx)
                }
            }
            expectedShelfIndices.forEach { idx ->
                assertTrue("Index $idx must exist after squashed MIGRATION_23_24", idx in foundShelfIndices)
            }

            // ---- 2g. Sanctum events survival row MUST survive unchanged (P-I10) ----
            db.query(
                "SELECT id, axis, value, songId, albumId, localHour FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue("sanctum_events row (id=1) must survive squashed migration", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("session", c.getString(1))
                assertEquals("whole_track", c.getString(2))
                assertEquals(42L, c.getLong(3))
                assertEquals(99L, c.getLong(4))
                assertEquals(10, c.getInt(5))
            }

            // ---- 2h. sanctum_events table must still exist (no DROP side-effect) ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue("sanctum_events table must still exist after migration", c.moveToFirst())
            }

            // ---- Rite of the Quiet Forge G1 assertions ----

            // ---- 2i. Three new Quiet Forge tables must exist ----
            val expectedQuietForgeTables = setOf(
                "sanctum_relic_art",
                "sanctum_song_witness",
                "sanctum_reconciler_memo",
            )
            val foundQuietForgeTables = mutableSetOf<String>()
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('sanctum_relic_art', 'sanctum_song_witness', 'sanctum_reconciler_memo')"
            ).use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundQuietForgeTables += c.getString(nameIdx)
                }
            }
            assertEquals(
                "All three Quiet Forge tables must exist after MIGRATION_23_24",
                expectedQuietForgeTables,
                foundQuietForgeTables,
            )

            // ---- 2j. sanctum_relic_art must have correct column shape ----
            val expectedRelicArtColumns = setOf(
                "relicKey", "songId", "thumbnailBlob", "capturedTs",
            )
            val foundRelicArtColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(sanctum_relic_art)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundRelicArtColumns += c.getString(nameIdx)
                }
            }
            assertEquals(
                "sanctum_relic_art must have exactly the declared columns",
                expectedRelicArtColumns,
                foundRelicArtColumns,
            )

            // ---- 2k. sanctum_song_witness must have correct column shape ----
            val expectedSongWitnessColumns = setOf(
                "fingerprint", "title", "artist", "lastWitnessTs", "lastWitnessedSongId",
            )
            val foundSongWitnessColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(sanctum_song_witness)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundSongWitnessColumns += c.getString(nameIdx)
                }
            }
            assertEquals(
                "sanctum_song_witness must have exactly the declared columns",
                expectedSongWitnessColumns,
                foundSongWitnessColumns,
            )

            // ---- 2l. sanctum_reconciler_memo must have correct column shape ----
            val expectedMemoColumns = setOf(
                "fingerprint", "firstMissingTs", "consecutiveMissingScans", "lastScanTs",
            )
            val foundMemoColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(sanctum_reconciler_memo)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundMemoColumns += c.getString(nameIdx)
                }
            }
            assertEquals(
                "sanctum_reconciler_memo must have exactly the declared columns",
                expectedMemoColumns,
                foundMemoColumns,
            )

            // ---- 2m. All three Quiet Forge tables must be empty post-migration ----
            // (They start empty by design; no backfill is performed.)
            db.query("SELECT COUNT(*) FROM sanctum_relic_art").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("sanctum_relic_art must be empty post-migration", 0L, c.getLong(0))
            }
            db.query("SELECT COUNT(*) FROM sanctum_song_witness").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("sanctum_song_witness must be empty post-migration", 0L, c.getLong(0))
            }
            db.query("SELECT COUNT(*) FROM sanctum_reconciler_memo").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("sanctum_reconciler_memo must be empty post-migration", 0L, c.getLong(0))
            }

            // ---- 2n. Pre-rite v23 data (songs + sanctum_events) must survive ----
            // Re-asserted here as a grouped "v23 data survived the Quiet Forge amendment"
            // guard. The substantive column checks are in 2c and 2g above; this is the
            // Quiet Forge amendment's explicit survivability regression guard.
            db.query("SELECT COUNT(*) FROM songs WHERE id = 42").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "Pre-rite songs row (id=42) must survive the Quiet Forge amendment",
                    1L, c.getLong(0),
                )
            }
            db.query("SELECT COUNT(*) FROM sanctum_events WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "Pre-rite sanctum_events row (id=1) must survive the Quiet Forge amendment",
                    1L, c.getLong(0),
                )
            }
        }
    }
}
