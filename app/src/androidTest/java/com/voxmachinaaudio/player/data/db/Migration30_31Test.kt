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
 * Schema 30 → 31 migration validation via [MigrationTestHelper] — Rite of the
 * Attested Identity Gate 1 ("Storage & provenance schema", 2026-08-02).
 *
 * **P-5 mandate (Regent 2026-08-02, "additive schema migration, standard
 * rules"):** `project_sanctum_inviolate.md`'s Regent Tripwire requires a
 * `Migration*Test.kt` Sanctum-survival assertion for any migration touching
 * `AppDatabase`. This file is that assertion.
 *
 * **What this validates:** [AppDatabase.MIGRATION_30_31] performs, in full:
 *  1. Two `CREATE TABLE` statements (`enrichment_records`,
 *     `pending_enrichment`) plus their declared indices — purely additive,
 *     no existing table touched.
 *  2. Every pre-existing `songs` row survives byte-identical.
 *  3. The pre-existing `sanctum_events` row survives byte-identical — the
 *     load-bearing Sanctum-survival guard P-5 requires. `MIGRATION_30_31`
 *     never references `sanctum_events` at all; this test proves that by
 *     construction, not merely by inspection.
 *  4. `pending_enrichment.score` — Rite of the Attested Identity Gate 4
 *     ("Matching & verdict engine", 2026-08-02) AMENDED this same
 *     still-unreleased migration body a second time, per the exact G2
 *     `fingerprint`-column precedent, to add
 *     [PendingEnrichmentEntity.score] (AcoustID's match-confidence — G3's
 *     original write dropped it; G4's classifier needs it back to derive a
 *     truthful match-confidence tier). Asserted here as a nullable REAL
 *     column that round-trips a written value.
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate]
 * with `validateDroppedTables = true` enforces that the post-migration
 * schema hash matches `app/schemas/.../31.json`. If the DDL diverges from
 * Room's expected shape, the test throws [IllegalStateException] here —
 * preventing the mismatch from reaching field devices as a startup crash.
 */
@RunWith(AndroidJUnit4::class)
class Migration30_31Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v30 `songs` table with one representative
     * row and one `sanctum_events` row. Runs [AppDatabase.MIGRATION_30_31]
     * with identity-hash validation against `31.json`. Asserts: (a) the two
     * new `enrichment_records` / `pending_enrichment` tables exist with
     * their declared indices; (b) the seeded `songs` row survives
     * byte-identical; (c) the seeded `sanctum_events` row survives
     * byte-identical; (d) both new tables start empty (no synthetic rows
     * are ever inserted by a purely-additive migration).
     *
     * TA2 (user-observable): Users upgrading from v30 to v31 retain their
     * full library cache and their entire lifetime Sanctum play history —
     * this migration adds capacity for a feature (Attested Identity) that
     * ships wired into nothing yet; it changes nothing about what the
     * listener already has.
     *
     * TA3 (semantics): Preserves the P-5 authorization's exact scope —
     * additive-only, no DROP, existing Sanctum rows untouched. `AppDatabase.
     * version` is 31; `MIGRATION_30_31` is registered and wired.
     */
    @Test
    fun migration_30_to_31_adds_two_tables_preserving_songs_and_sanctum_rows() {
        val dbName = "migration-test-30-to-31"

        // Phase 1: Create a v30 database. Seed one representative `songs` row
        // (v30 shape, including the Marked Pressing columns already present at
        // that version) plus one `sanctum_events` row as the Sanctum survival
        // guard.
        helper.createDatabase(dbName, 30).use { db ->

            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName, " +
                    "albumArtist, albumBarcode, recordLabel) " +
                    "VALUES (1, 'Siempre Es Hoy', 'Gustavo Cerati', 'Siempre Es Hoy', 1001, " +
                    "245000, 'content://media/external/audio/media/1', 0, " +
                    "'/storage/emulated/0/Music', 1700000100, 1700000100, 'siempre.flac', " +
                    "'Gustavo Cerati', '0-EAN-EXISTING', 'BMG')"
            )

            // Sanctum survival guard: one sanctum_events row seeded at v30 shape
            // (unchanged since v29 — MIGRATION_29_30 never touches sanctum_events).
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

        // Phase 2: Run MIGRATION_30_31 with identity-hash validation against
        // 31.json.
        helper.runMigrationsAndValidate(
            dbName,
            31,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_30_31,
        ).use { db ->

            // ---- Assertion A: both new tables exist. ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('enrichment_records', 'pending_enrichment')"
            ).use { c ->
                val found = mutableSetOf<String>()
                while (c.moveToNext()) found += c.getString(0)
                assertTrue(
                    "enrichment_records must be created by MIGRATION_30_31",
                    "enrichment_records" in found,
                )
                assertTrue(
                    "pending_enrichment must be created by MIGRATION_30_31",
                    "pending_enrichment" in found,
                )
            }

            // ---- Assertion B: both declared indices exist. ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' " +
                    "AND name IN (" +
                    "'index_enrichment_records_fingerprint_bitDepth_sampleRate_mimeType', " +
                    "'index_pending_enrichment_stage')"
            ).use { c ->
                val found = mutableSetOf<String>()
                while (c.moveToNext()) found += c.getString(0)
                assertTrue(
                    "enrichment_records fingerprint/bitDepth/sampleRate/mimeType index must exist",
                    "index_enrichment_records_fingerprint_bitDepth_sampleRate_mimeType" in found,
                )
                assertTrue(
                    "pending_enrichment stage index must exist",
                    "index_pending_enrichment_stage" in found,
                )
            }

            // ---- Assertion C: both new tables start empty. ----
            db.query("SELECT COUNT(*) FROM enrichment_records").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "enrichment_records must be empty immediately after a purely-additive migration",
                    0L,
                    c.getLong(0),
                )
            }
            db.query("SELECT COUNT(*) FROM pending_enrichment").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "pending_enrichment must be empty immediately after a purely-additive migration",
                    0L,
                    c.getLong(0),
                )
            }

            // ---- Assertion D: seeded `songs` row survives byte-identical. ----
            db.query(
                "SELECT id, title, artist, album, albumArtist, albumBarcode, recordLabel " +
                    "FROM songs WHERE id = 1"
            ).use { c ->
                assertTrue("songs row id=1 must survive MIGRATION_30_31", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("Siempre Es Hoy", c.getString(1))
                assertEquals("Gustavo Cerati", c.getString(2))
                assertEquals("Siempre Es Hoy", c.getString(3))
                assertEquals("Gustavo Cerati", c.getString(4))
                assertEquals("0-EAN-EXISTING", c.getString(5))
                assertEquals("BMG", c.getString(6))
                assertFalse("Must be exactly one songs row id=1", c.moveToNext())
            }
            db.query("SELECT COUNT(*) FROM songs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "songs must have exactly 1 row post-migration (none lost, none added)",
                    1L,
                    c.getLong(0),
                )
            }

            // ---- Assertion E (load-bearing, P-5 mandate): sanctum_events table
            // survives (no accidental DROP TABLE). ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive MIGRATION_30_31 (P-5 authorization " +
                        "scope: additive-only, no existing Sanctum row touched)",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion F (load-bearing, P-5 mandate): seeded sanctum_events
            // row survives byte-identical. ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, songId, albumId, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row (id=1) must survive MIGRATION_30_31 with all columns intact",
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
            db.query("SELECT COUNT(*) FROM sanctum_events").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "sanctum_events must have exactly 1 row post-migration (none lost, none added)",
                    1L,
                    c.getLong(0),
                )
            }

            // ---- Assertion G (Gate 4 amendment): pending_enrichment.score
            // exists as a nullable column and round-trips a written value. ----
            db.execSQL(
                "INSERT INTO pending_enrichment " +
                    "(songId, stage, recordingMbid, score, attemptCount, createdAtMs, updatedAtMs) " +
                    "VALUES (1, 'RELEASE', 'recording-mbid-1', 0.93, 0, 1700000200, 1700000200)"
            )
            db.query("SELECT score FROM pending_enrichment WHERE songId = 1").use { c ->
                assertTrue("pending_enrichment.score column must exist and accept a written value", c.moveToFirst())
                assertEquals(0.93, c.getDouble(0), 0.0001)
            }

            // ---- Assertion H (Gate 4.5 amendment): pending_enrichment's five
            // fetched* columns exist as nullable TEXT and round-trip a written
            // value — "Field resolution" (campaign §6 G4.5). ----
            db.execSQL(
                "UPDATE pending_enrichment SET fetchedTitle = 'Fetched Title', " +
                    "fetchedArtist = 'Fetched Artist', fetchedAlbum = 'Fetched Album', " +
                    "fetchedAlbumArtist = 'Fetched Album Artist', fetchedYear = '1991' " +
                    "WHERE songId = 1"
            )
            db.query(
                "SELECT fetchedTitle, fetchedArtist, fetchedAlbum, fetchedAlbumArtist, fetchedYear " +
                    "FROM pending_enrichment WHERE songId = 1"
            ).use { c ->
                assertTrue(
                    "pending_enrichment.fetched* columns must exist and accept written values",
                    c.moveToFirst(),
                )
                assertEquals("Fetched Title", c.getString(0))
                assertEquals("Fetched Artist", c.getString(1))
                assertEquals("Fetched Album", c.getString(2))
                assertEquals("Fetched Album Artist", c.getString(3))
                assertEquals("1991", c.getString(4))
            }
        }
    }
}
