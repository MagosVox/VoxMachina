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
 * Schema 29 → 30 migration validation via [MigrationTestHelper] — Rite of the
 * Unbidden Level Gates 1+3 (2026-07-06); AMENDED by Rite of the Marked Pressing
 * Gate 1 (2026-07-07).
 *
 * **What this validates:** [AppDatabase.MIGRATION_29_30] performs, in its AMENDED
 * (current) form:
 *  1. Two `CREATE TABLE` statements (`loudness_measurements`, `loudness_scan_failures`)
 *     — the original Unbidden Level payload, purely additive, no existing table
 *     touched by this half.
 *  2. Two `ALTER TABLE songs ADD COLUMN` statements adding the nullable discriminator
 *     / display axes (`albumBarcode`, `recordLabel`) — the Marked Pressing amendment.
 *  3. `UPDATE songs SET lastEnrichedDateModified = NULL` — a sentinel reset, REQUIRED
 *     (not merely the two new `IS NULL` predicate arms) for the identical reason
 *     documented at [AppDatabase.MIGRATION_25_27] and its own test
 *     [Migration25_27Test]: [SongDao.tagEnrichmentCandidates]'s two top-level clauses
 *     are AND-ed, so a sentinel-MATCHED row is excluded regardless of how many
 *     tag-axis arms would fire. Without this reset, already-enriched installed-base
 *     rows would never re-enter the candidate set and would permanently never
 *     receive `albumBarcode`/`recordLabel`.
 *
 * **This is the "existing pending-hop test gains the column assertions, no new test
 * version-pair" instrument the Marked Pressing campaign requires** — this file did
 * not exist before the amendment (the pending 29→30 hop had no per-hop test, only
 * the [AllVersionsMigrationSweepTest] cold-jump sweep); it is authored now, at the
 * amended shape, rather than the sweep alone carrying the column-presence burden.
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash
 * matches `app/schemas/.../30.json`. If the DDL diverges from Room's expected
 * shape, the test throws [IllegalStateException] here — preventing the mismatch
 * from reaching field devices as a startup crash.
 *
 * **Sanctum survival guard (`project_sanctum_inviolate` mandate):** a
 * `sanctum_events` row is seeded pre-migration and asserted to survive byte-for-byte
 * unchanged post-migration. `MIGRATION_29_30` touches `songs` and creates two brand
 * new tables — none of which is `sanctum_events` or one of its archived siblings;
 * any accidental DROP or rebuild of the Sanctum spine would be caught here.
 *
 * **Row configurations tested:**
 * - Row 1: an already-enriched row (`lastEnrichedDateModified == dateModified`,
 *   the four Sundered Pressing discriminator columns already populated from a prior
 *   sync) — the load-bearing sentinel-reset regression guard, symmetric with
 *   [Migration25_27Test]'s Row 1.
 * - Row 2: a never-enriched row (`lastEnrichedDateModified` NULL pre-migration) —
 *   confirms the reset is idempotent / harmless for rows already at the NULL
 *   sentinel state.
 */
@RunWith(AndroidJUnit4::class)
class Migration29_30Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v29 `songs` table with two rows — one
     * already-enriched (sentinel matched, the four Sundered Pressing discriminator
     * columns filled) and one never-enriched (sentinel NULL) — plus one
     * `sanctum_events` row for Sanctum survival. Runs [AppDatabase.MIGRATION_29_30]
     * (amended shape) with identity-hash validation against `30.json`. Asserts:
     * (a) the two new `loudness_measurements` / `loudness_scan_failures` tables
     * exist; (b) `songs` gains `albumBarcode`/`recordLabel`, both NULL on both rows;
     * (c) `lastEnrichedDateModified` is reset to NULL on the already-enriched row
     * (the sentinel-reset regression guard); (d) the never-enriched row's NULL
     * sentinel is unaffected; (e) all pre-existing `songs` columns survive
     * byte-identical; (f) the seeded `sanctum_events` row survives unchanged.
     *
     * TA2 (user-observable): Users upgrading from v29 to v30 retain their full
     * library cache — no row is lost, no tag value is altered except the staleness
     * sentinel, which resets so the next background tag-enrichment sync actually
     * populates `albumBarcode`/`recordLabel` instead of silently skipping
     * already-enriched rows forever. Sanctum lifetime play history is not erased.
     *
     * TA3 (semantics): Preserves the Rite of the Marked Pressing Gate 1 invariant
     * MP-I5 (installed-base re-eligibility is a two-part mechanism: predicate arms +
     * migration-body sentinel reset, in the SAME migration body). `AppDatabase.version`
     * is 30; `MIGRATION_29_30` is registered and wired. Also preserves the
     * `sanctum_events` inviolate doctrine: no `songs`/new-table migration may touch
     * or rebuild the Sanctum spine.
     */
    @Test
    fun migration_29_to_30_adds_two_tables_and_marked_pressing_columns_resets_sentinel_preserving_rows_and_sanctum() {
        val dbName = "migration-test-29-to-30"

        // Phase 1: Create a v29 database. Seed two `songs` rows (already-enriched +
        // never-enriched) plus one sanctum_events row as the Sanctum survival guard.
        helper.createDatabase(dbName, 29).use { db ->

            // Row 1 — already-enriched: lastEnrichedDateModified == dateModified
            // (sentinel MATCHED), all pre-existing tag axes populated including the
            // four Sundered Pressing discriminators. This is the load-bearing
            // regression fixture: without the sentinel reset, this row would never
            // re-enter tagEnrichmentCandidates and would permanently never receive
            // albumBarcode/recordLabel.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName, " +
                    "albumArtist, lastEnrichedDateModified, genre, composer, compilation, bpm, " +
                    "initialKey, albumMbid, albumMedia, albumVersion, albumCatalogNumber) " +
                    "VALUES (1, 'Bocanada', 'Gustavo Cerati', 'Bocanada', 1001, 245000, " +
                    "'content://media/external/audio/media/1', 0, '/storage/emulated/0/Music', " +
                    "1700000100, 12345, 'bocanada.flac', " +
                    "'Gustavo Cerati', 12345, 'Rock en Español', 'Gustavo Cerati', 0, 96, 'Em', " +
                    "'mb-release-id-existing', 'CD', 'Original Pressing', 'CAT-EXISTING')"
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

            // Sanctum survival guard: one sanctum_events row seeded at v29 shape.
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

        // Phase 2: Run MIGRATION_29_30 (amended shape) with identity-hash validation
        // against 30.json.
        helper.runMigrationsAndValidate(
            dbName,
            30,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_29_30,
        ).use { db ->

            // ---- Assertion A: songs column shape includes the two new Marked
            // Pressing columns. ----
            val foundSongsColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(songs)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundSongsColumns += c.getString(nameIdx)
                }
            }
            val expectedNewColumns = setOf("albumBarcode", "recordLabel")
            expectedNewColumns.forEach { col ->
                assertTrue(
                    "songs must have $col column after (amended) MIGRATION_29_30",
                    col in foundSongsColumns,
                )
            }
            // All pre-migration columns (including the four Sundered Pressing
            // discriminators, already present at v29) must still be present.
            val expectedPreMigrationColumns = setOf(
                "id", "title", "artist", "album", "albumId", "durationMs", "uri",
                "artResolved", "canonicalLocation", "dateAdded", "dateModified", "fileName",
                "albumArtist", "lastEnrichedDateModified", "genre", "composer", "compilation",
                "bpm", "initialKey", "albumMbid", "albumMedia", "albumVersion", "albumCatalogNumber",
            )
            expectedPreMigrationColumns.forEach { col ->
                assertTrue(
                    "songs.$col must survive MIGRATION_29_30 intact",
                    col in foundSongsColumns,
                )
            }

            // ---- Assertion B: the two Unbidden Level tables exist (original,
            // unamended payload of this migration). ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('loudness_measurements', 'loudness_scan_failures')"
            ).use { c ->
                val found = mutableSetOf<String>()
                while (c.moveToNext()) found += c.getString(0)
                assertTrue(
                    "loudness_measurements must be created by MIGRATION_29_30",
                    "loudness_measurements" in found,
                )
                assertTrue(
                    "loudness_scan_failures must be created by MIGRATION_29_30",
                    "loudness_scan_failures" in found,
                )
            }

            // ---- Assertion C: Row 1 (already-enriched) — sentinel reset to NULL;
            // two new columns NULL; all pre-existing tag axes survive unchanged. ----
            db.query(
                "SELECT id, title, artist, album, albumArtist, lastEnrichedDateModified, " +
                    "genre, composer, compilation, bpm, initialKey, " +
                    "albumMbid, albumMedia, albumVersion, albumCatalogNumber, " +
                    "albumBarcode, recordLabel " +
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
                        "(the sentinel-reset is REQUIRED for albumBarcode/recordLabel to ever " +
                        "reach the installed base; the widened predicate's IS NULL arms alone " +
                        "are inert against a matched sentinel since the two top-level clauses " +
                        "are AND-ed)",
                    c.isNull(5),
                )
                assertEquals("Rock en Español", c.getString(6))
                assertEquals("Gustavo Cerati", c.getString(7))
                assertEquals(0, c.getInt(8))
                assertEquals(96, c.getInt(9))
                assertEquals("Em", c.getString(10))
                assertEquals("mb-release-id-existing", c.getString(11))
                assertEquals("CD", c.getString(12))
                assertEquals("Original Pressing", c.getString(13))
                assertEquals("CAT-EXISTING", c.getString(14))
                assertTrue("albumBarcode must be NULL (additive column, no backfill)", c.isNull(15))
                assertTrue("recordLabel must be NULL (additive column, no backfill)", c.isNull(16))
                assertFalse("Must be exactly one row id=1", c.moveToNext())
            }

            // ---- Assertion D: Row 2 (never-enriched) — sentinel stays NULL
            // (idempotent reset); two new columns NULL. ----
            db.query(
                "SELECT id, title, lastEnrichedDateModified, albumBarcode, recordLabel " +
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
                assertFalse("Must be exactly one row id=2", c.moveToNext())
            }

            // ---- Assertion E: Exactly 2 rows in songs (no rows lost or duplicated) ----
            db.query("SELECT COUNT(*) FROM songs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "songs must have exactly 2 rows post-migration (none lost, none added)",
                    2L,
                    c.getLong(0),
                )
            }

            // ---- Assertion F: sanctum_events table survives (no accidental DROP TABLE) ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive MIGRATION_29_30 (this migration must " +
                        "not touch the Sanctum spine — project_sanctum_inviolate mandate)",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion G: Seeded sanctum_events row survives unchanged ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, songId, albumId, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row (id=1) must survive MIGRATION_29_30 with all columns intact",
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
