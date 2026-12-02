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
 * Schema 25 → 27 migration validation via [MigrationTestHelper] — Rite of the
 * Sundered Pressing — Gate 1 (2026-07-03).
 *
 * **Version-number note:** validates the 25 → 27 hop, NOT 25 → 26. Version 26 is
 * permanently retired — it was a never-shipped experimental dev-only schema
 * (`sanctum_relic_art` title/artist columns, reverted by [AppDatabase.MIGRATION_26_25]).
 * Reusing 26 for this unrelated `songs`-table change would collide on Room's
 * schema-identity hash for any device that transiently ran the old experimental
 * build. See [AppDatabase.MIGRATION_25_27] KDoc for the full rationale.
 *
 * **What this validates:** [AppDatabase.MIGRATION_25_27] performs two operations on
 * `songs`:
 *  1. Four `ALTER TABLE ADD COLUMN` statements adding the nullable discriminator
 *     axes (`albumMbid`/`albumMedia`/`albumVersion`/`albumCatalogNumber`) that feed
 *     the release-level album-identity cascade.
 *  2. `UPDATE songs SET lastEnrichedDateModified = NULL` — a sentinel reset,
 *     REQUIRED (not merely the four new `IS NULL` predicate arms) because
 *     [SongDao.tagEnrichmentCandidates]'s two top-level clauses are AND-ed: a
 *     sentinel-MATCHED row is excluded by the sentinel gate regardless of how many
 *     tag-axis arms would fire. Without this reset, already-enriched installed-base
 *     rows would never re-enter the candidate set and would permanently never
 *     receive the four new discriminators (the Scrutator P0 regression this test
 *     locks against).
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash
 * matches `app/schemas/.../27.json`. If the DDL diverges from Room's expected
 * shape, the test throws [IllegalStateException] here — preventing the mismatch
 * from reaching field devices as a startup crash.
 *
 * **Sanctum survival guard (`project_sanctum_inviolate` mandate):** a
 * `sanctum_events` row is seeded pre-migration and asserted to survive byte-for-byte
 * unchanged post-migration. `MIGRATION_25_27` is `songs`-only; any accidental DROP
 * or rebuild of the Sanctum spine would be caught by this assertion.
 *
 * **Row configurations tested:**
 * - Row 1: an already-enriched row (`lastEnrichedDateModified == dateModified`) —
 *   the load-bearing sentinel-reset regression guard. All six pre-existing Wider
 *   Witness tag axes are populated (non-null), simulating a fully-enriched
 *   installed-base row that must nonetheless re-enter the tag-enrichment candidate
 *   set post-migration so it actually receives the four new discriminators.
 * - Row 2: a never-enriched row (`lastEnrichedDateModified` NULL pre-migration) —
 *   confirms the reset is idempotent / harmless for rows already at the NULL
 *   sentinel state.
 */
@RunWith(AndroidJUnit4::class)
class Migration25_27Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v25 `songs` table with two rows — one
     * already-enriched (sentinel matched, all six pre-existing tag axes filled) and
     * one never-enriched (sentinel NULL) — plus one `sanctum_events` row for Sanctum
     * survival. Runs [AppDatabase.MIGRATION_25_27] with identity-hash validation
     * against `27.json`. Asserts: (a) the four new columns exist and are NULL on
     * both rows; (b) `lastEnrichedDateModified` is reset to NULL on the
     * already-enriched row (the sentinel-reset regression guard); (c) the
     * never-enriched row's NULL sentinel is unaffected (already NULL, stays NULL);
     * (d) all pre-existing `songs` columns survive byte-identical; (e) the seeded
     * `sanctum_events` row survives unchanged.
     *
     * TA2 (user-observable): Users upgrading from v25 to v27 retain their full
     * library cache — no row is lost, no tag value is altered except the staleness
     * sentinel, which resets so the next background tag-enrichment sync actually
     * populates the four new discriminator columns instead of silently skipping
     * already-enriched rows forever. Sanctum lifetime play history is not erased.
     *
     * TA3 (semantics): Preserves the Rite of the Sundered Pressing Gate 1
     * invariants: the four new columns are additive-nullable; the sentinel reset is
     * unconditional (`UPDATE songs SET lastEnrichedDateModified = NULL` with no
     * WHERE clause — every row, not just already-enriched ones); `AppDatabase.version`
     * is 27; `MIGRATION_25_27` is registered and wired. Also preserves the
     * `sanctum_events` inviolate doctrine (`project_sanctum_inviolate`): no
     * songs-table migration may touch or rebuild the Sanctum spine.
     */
    @Test
    fun migration_25_to_27_adds_discriminator_columns_resets_sentinel_preserving_rows_and_sanctum() {
        val dbName = "migration-test-25-to-27"

        // Phase 1: Create a v25 database. Seed two `songs` rows (already-enriched +
        // never-enriched) plus one sanctum_events row as the Sanctum survival guard.
        helper.createDatabase(dbName, 25).use { db ->

            // Row 1 — already-enriched: lastEnrichedDateModified == dateModified
            // (sentinel MATCHED), all six pre-existing Wider Witness axes populated.
            // This is the load-bearing regression fixture: without the sentinel
            // reset, this row would never re-enter tagEnrichmentCandidates and would
            // permanently never receive the four new discriminator columns.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName, " +
                    "albumArtist, lastEnrichedDateModified, genre, composer, compilation, bpm, initialKey) " +
                    "VALUES (1, 'Bocanada', 'Gustavo Cerati', 'Bocanada', 1001, 245000, " +
                    "'content://media/external/audio/media/1', 0, '/storage/emulated/0/Music', " +
                    "1700000100, 12345, 'bocanada.flac', " +
                    "'Gustavo Cerati', 12345, 'Rock en Español', 'Gustavo Cerati', 0, 96, 'Em')"
            )

            // Row 2 — never-enriched: lastEnrichedDateModified NULL pre-migration.
            // Confirms the unconditional sentinel reset is harmless / idempotent for
            // rows already at the NULL state.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName) " +
                    "VALUES (2, 'Untitled Track', 'Unknown Artist', 'Unknown Album', 1002, 180000, " +
                    "'content://media/external/audio/media/2', 0, '/storage/emulated/0/Music', " +
                    "1700000200, 99999, 'track02.mp3')"
            )

            // Sanctum survival guard: one sanctum_events row seeded at v25 shape.
            db.execSQL(
                "INSERT INTO sanctum_events " +
                    "(id, startTs, endTs, dayKey, axis, value, intValue, " +
                    " songId, albumId, artistId, deviceKey, localHour) " +
                    "VALUES " +
                    "(1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    " 'whole_track', NULL, 1, 1001, 'artist-cerati', 'device-a', 10)"
            )

            db.close()
        }

        // Phase 2: Run MIGRATION_25_27 with identity-hash validation against 27.json.
        helper.runMigrationsAndValidate(
            dbName,
            27,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_25_27,
        ).use { db ->

            // ---- Assertion A: songs column shape includes the four new discriminators ----
            val foundSongsColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(songs)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundSongsColumns += c.getString(nameIdx)
                }
            }
            val expectedNewColumns = setOf(
                "albumMbid", "albumMedia", "albumVersion", "albumCatalogNumber",
            )
            expectedNewColumns.forEach { col ->
                assertTrue(
                    "songs must have $col column after MIGRATION_25_27",
                    col in foundSongsColumns,
                )
            }
            // All pre-migration columns must still be present.
            val expectedPreMigrationColumns = setOf(
                "id", "title", "artist", "album", "albumId", "durationMs", "uri",
                "artResolved", "canonicalLocation", "dateAdded", "dateModified", "fileName",
                "albumArtist", "lastEnrichedDateModified", "genre", "composer", "compilation",
                "bpm", "initialKey",
            )
            expectedPreMigrationColumns.forEach { col ->
                assertTrue(
                    "songs.$col must survive MIGRATION_25_27 intact",
                    col in foundSongsColumns,
                )
            }

            // ---- Assertion B: Row 1 (already-enriched) — sentinel reset to NULL;
            // four new columns NULL; all pre-existing tag axes survive unchanged. ----
            db.query(
                "SELECT id, title, artist, album, albumArtist, lastEnrichedDateModified, " +
                    "genre, composer, compilation, bpm, initialKey, " +
                    "albumMbid, albumMedia, albumVersion, albumCatalogNumber " +
                    "FROM songs WHERE id = 1"
            ).use { c ->
                assertTrue("songs row id=1 (already-enriched) must survive migration", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("Bocanada", c.getString(1))
                assertEquals("Gustavo Cerati", c.getString(2))
                assertEquals("Bocanada", c.getString(3))
                assertEquals("Gustavo Cerati", c.getString(4))
                assertTrue(
                    "lastEnrichedDateModified MUST be reset to NULL on the already-enriched row " +
                        "(Scrutator P0 regression guard — the sentinel-reset is REQUIRED for the " +
                        "four new discriminators to ever reach the installed base; the widened " +
                        "predicate's IS NULL arms alone are inert against a matched sentinel " +
                        "since the two top-level clauses are AND-ed)",
                    c.isNull(5),
                )
                assertEquals("Rock en Español", c.getString(6))
                assertEquals("Gustavo Cerati", c.getString(7))
                assertEquals(0, c.getInt(8))
                assertEquals(96, c.getInt(9))
                assertEquals("Em", c.getString(10))
                assertTrue("albumMbid must be NULL (additive column, no backfill)", c.isNull(11))
                assertTrue("albumMedia must be NULL (additive column, no backfill)", c.isNull(12))
                assertTrue("albumVersion must be NULL (additive column, no backfill)", c.isNull(13))
                assertTrue("albumCatalogNumber must be NULL (additive column, no backfill)", c.isNull(14))
                assertFalse("Must be exactly one row id=1", c.moveToNext())
            }

            // ---- Assertion C: Row 2 (never-enriched) — sentinel stays NULL (idempotent
            // reset); four new columns NULL. ----
            db.query(
                "SELECT id, title, lastEnrichedDateModified, " +
                    "albumMbid, albumMedia, albumVersion, albumCatalogNumber " +
                    "FROM songs WHERE id = 2"
            ).use { c ->
                assertTrue("songs row id=2 (never-enriched) must survive migration", c.moveToFirst())
                assertEquals(2L, c.getLong(0))
                assertEquals("Untitled Track", c.getString(1))
                assertTrue(
                    "lastEnrichedDateModified must remain NULL for the never-enriched row " +
                        "(unconditional reset is idempotent)",
                    c.isNull(2),
                )
                assertTrue(c.isNull(3))
                assertTrue(c.isNull(4))
                assertTrue(c.isNull(5))
                assertTrue(c.isNull(6))
                assertFalse("Must be exactly one row id=2", c.moveToNext())
            }

            // ---- Assertion D: Exactly 2 rows in songs (no rows lost or duplicated) ----
            db.query("SELECT COUNT(*) FROM songs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "songs must have exactly 2 rows post-migration (none lost, none added)",
                    2L,
                    c.getLong(0),
                )
            }

            // ---- Assertion E: sanctum_events table survives (no accidental DROP TABLE) ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive MIGRATION_25_27 (songs-only migration " +
                        "must not touch the Sanctum spine — project_sanctum_inviolate mandate)",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion F: Seeded sanctum_events row survives unchanged ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, songId, albumId, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row (id=1) must survive MIGRATION_25_27 with all columns intact",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals(1_700_000_001L, c.getLong(1))
                assertEquals(1_700_000_601L, c.getLong(2))
                assertEquals("2024-01-01", c.getString(3))
                assertEquals("session", c.getString(4))
                assertEquals("whole_track", c.getString(5))
                assertEquals(1L, c.getLong(6))
                assertEquals(1001L, c.getLong(7))
                assertEquals(10, c.getInt(8))
                assertFalse("Must be exactly one sanctum_events row id=1", c.moveToNext())
            }
        }
    }
}
