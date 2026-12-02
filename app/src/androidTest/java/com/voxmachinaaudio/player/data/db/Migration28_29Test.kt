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
 * Schema 28 → 29 migration validation via [MigrationTestHelper] — Sanctum
 * Stable-Anchor Recovery — Gate 1 (2026-07-04).
 *
 * **What this validates:** [AppDatabase.MIGRATION_28_29] performs one additive
 * `ALTER TABLE ADD COLUMN` on `sanctum_events`, appending the nullable
 * `songFingerprint` stable-anchor stamp that lets the song-axis Refrain survive a
 * future `songId` re-key (archive restore onto a new device, MediaStore re-index, or
 * file move all reassign `songId`; the fingerprint text — a pure function of stable
 * tag/duration fields — persists). Also creates the paired `idx_songFingerprint`
 * index declared on [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity].
 *
 * **Sanctum byte-inviolate ACROSS the migration (`project_sanctum_schema_locked`
 * mandate):** the Sanctum spine is the accretive, unrebuildable table. A pre-migration
 * `sanctum_events` row is seeded and asserted to survive byte-for-byte; the migration
 * ADDS a column and must never rewrite, clear, or drop an existing row. Additive
 * nullable column under the standing gated pattern is lawful (v22-lock resolved;
 * mirrors [Migration27_28Test] precedent).
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash matches
 * `app/schemas/.../29.json`. A DDL divergence throws [IllegalStateException] here
 * rather than shipping a startup crash to field devices.
 */
@RunWith(AndroidJUnit4::class)
class Migration28_29Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v28 `sanctum_events` table with one row (pre-Gate-1
     * shape — no `songFingerprint` column, but WITH the G3 display columns since v28
     * already carries them). Runs [AppDatabase.MIGRATION_28_29] with identity-hash
     * validation against `29.json`. Asserts: (a) the new `songFingerprint` column
     * exists; (b) it is NULL on the pre-existing row (additive default, no backfill);
     * (c) every pre-existing `sanctum_events` column survives byte-identical.
     *
     * TA2 (user-observable): Users upgrading from v28 to v29 retain their full
     * lifetime play history unchanged; the new stable-anchor column arrives empty and
     * populates from the first qualified play post-upgrade. No Refrain entry is lost
     * or misattributed.
     *
     * TA3 (semantics): Preserves the Stable-Anchor Recovery Gate 1 invariants — the
     * column is additive-nullable, existing rows are byte-preserved (Sanctum inviolate
     * across the migration), and `AppDatabase.version` is 29.
     */
    @Test
    fun migration_28_to_29_adds_song_fingerprint_preserving_sanctum_rows() {
        val dbName = "migration-test-28-to-29"

        // Phase 1: Create a v28 database. Seed one row carrying the G3 display columns
        // (v28's full shape) but no songFingerprint (introduced this hop).
        helper.createDatabase(dbName, 28).use { db ->
            db.execSQL(
                "INSERT INTO sanctum_events " +
                    "(id, startTs, endTs, dayKey, axis, value, intValue, " +
                    " songId, albumId, artistId, deviceKey, localHour, " +
                    " albumDisplayName, albumDisplayArtist) " +
                    "VALUES " +
                    "(1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    " 'whole_track', NULL, 42, 99, 'artist-one', 'device-a', 10, " +
                    " 'Bocanada', 'Gustavo Cerati')"
            )
            db.close()
        }

        // Phase 2: Run MIGRATION_28_29 with identity-hash validation against 29.json.
        helper.runMigrationsAndValidate(
            dbName,
            29,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_28_29,
        ).use { db ->

            // ---- Assertion A: the new songFingerprint column exists ----
            val foundColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(sanctum_events)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundColumns += c.getString(nameIdx)
                }
            }
            assertTrue(
                "sanctum_events must have songFingerprint column after MIGRATION_28_29",
                "songFingerprint" in foundColumns,
            )
            // All pre-migration columns (v28 shape, including the G3 display columns)
            // must still be present.
            val expectedPreMigrationColumns = setOf(
                "id", "startTs", "endTs", "dayKey", "axis", "value", "intValue",
                "songId", "albumId", "artistId", "deviceKey", "localHour",
                "albumDisplayName", "albumDisplayArtist",
            )
            expectedPreMigrationColumns.forEach { col ->
                assertTrue(
                    "sanctum_events.$col must survive MIGRATION_28_29 intact",
                    col in foundColumns,
                )
            }

            // ---- Assertion B: seeded row survives byte-identical; new column NULL ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, intValue, " +
                    "songId, albumId, artistId, deviceKey, localHour, " +
                    "albumDisplayName, albumDisplayArtist, songFingerprint " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row id=1 must survive MIGRATION_28_29 (Sanctum inviolate " +
                        "across an ADD COLUMN migration)",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals(1_700_000_001L, c.getLong(1))
                assertEquals(1_700_000_601L, c.getLong(2))
                assertEquals("2024-01-01", c.getString(3))
                assertEquals("session", c.getString(4))
                assertEquals("whole_track", c.getString(5))
                assertTrue("intValue preserved (was NULL)", c.isNull(6))
                assertEquals(42L, c.getLong(7))
                assertEquals(99L, c.getLong(8))
                assertEquals("artist-one", c.getString(9))
                assertEquals("device-a", c.getString(10))
                assertEquals(10, c.getInt(11))
                assertEquals(
                    "albumDisplayName must survive byte-identical (pre-existing v28 column)",
                    "Bocanada",
                    c.getString(12),
                )
                assertEquals(
                    "albumDisplayArtist must survive byte-identical (pre-existing v28 column)",
                    "Gustavo Cerati",
                    c.getString(13),
                )
                assertTrue(
                    "songFingerprint must be NULL on the pre-Gate-1 row (additive column, " +
                        "no backfill)",
                    c.isNull(14),
                )
                assertFalse("Must be exactly one row id=1", c.moveToNext())
            }

            // ---- Assertion C: exactly one row (none lost or duplicated) ----
            db.query("SELECT COUNT(*) FROM sanctum_events").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "sanctum_events must have exactly 1 row post-migration (none lost, none added)",
                    1L,
                    c.getLong(0),
                )
            }

            // ---- Assertion D: idx_songFingerprint index exists (schema-hash companion) ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND name='idx_songFingerprint'"
            ).use { c ->
                assertTrue(
                    "idx_songFingerprint index must exist after MIGRATION_28_29",
                    c.moveToFirst(),
                )
            }
        }
    }
}
