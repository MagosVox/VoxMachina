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
 * Schema 27 → 28 migration validation via [MigrationTestHelper] — Rite of the
 * Sundered Pressing — Gate 3 (Enduring Refrain, 2026-07-03).
 *
 * **What this validates:** [AppDatabase.MIGRATION_27_28] performs two additive
 * `ALTER TABLE ADD COLUMN` statements on `sanctum_events`, appending the nullable
 * forward-denormalization display columns (`albumDisplayName`, `albumDisplayArtist`)
 * that let the Refrain survive a future album-identity re-key (Gate 2 re-splits
 * editions into new albumIds, orphaning the frozen `sanctum_events.albumId`; the
 * denormalized display string persists).
 *
 * **Sanctum byte-inviolate ACROSS the migration (`project_sanctum_schema_locked`
 * mandate):** the Sanctum spine is the accretive, unrebuildable table. A pre-migration
 * `sanctum_events` row is seeded and asserted to survive byte-for-byte; the migration
 * ADDS columns and must never rewrite, clear, or drop an existing row. Additive nullable
 * column under the standing gated pattern is lawful (v22-lock resolved).
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash matches
 * `app/schemas/.../28.json`. A DDL divergence throws [IllegalStateException] here rather
 * than shipping a startup crash to field devices.
 */
@RunWith(AndroidJUnit4::class)
class Migration27_28Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v27 `sanctum_events` table with one row (pre-G3
     * shape — no display columns). Runs [AppDatabase.MIGRATION_27_28] with identity-hash
     * validation against `28.json`. Asserts: (a) the two new display columns exist;
     * (b) they are NULL on the pre-existing row (additive default, no backfill);
     * (c) every pre-existing `sanctum_events` column survives byte-identical.
     *
     * TA2 (user-observable): Users upgrading from v27 to v28 retain their full lifetime
     * play history unchanged; the new display columns arrive empty and populate from the
     * first qualified play post-upgrade. No Refrain entry is lost or misattributed.
     *
     * TA3 (semantics): Preserves the Sundered Pressing Gate 3 invariants — the two
     * columns are additive-nullable, existing rows are byte-preserved (Sanctum inviolate
     * across the migration), and `AppDatabase.version` is 28.
     */
    @Test
    fun migration_27_to_28_adds_display_columns_preserving_sanctum_rows() {
        val dbName = "migration-test-27-to-28"

        // Phase 1: Create a v27 database. Seed one pre-G3 sanctum_events row.
        helper.createDatabase(dbName, 27).use { db ->
            db.execSQL(
                "INSERT INTO sanctum_events " +
                    "(id, startTs, endTs, dayKey, axis, value, intValue, " +
                    " songId, albumId, artistId, deviceKey, localHour) " +
                    "VALUES " +
                    "(1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    " 'whole_track', NULL, 42, 99, 'artist-one', 'device-a', 10)"
            )
            db.close()
        }

        // Phase 2: Run MIGRATION_27_28 with identity-hash validation against 28.json.
        helper.runMigrationsAndValidate(
            dbName,
            28,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_27_28,
        ).use { db ->

            // ---- Assertion A: the two new display columns exist ----
            val foundColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(sanctum_events)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundColumns += c.getString(nameIdx)
                }
            }
            assertTrue(
                "sanctum_events must have albumDisplayName column after MIGRATION_27_28",
                "albumDisplayName" in foundColumns,
            )
            assertTrue(
                "sanctum_events must have albumDisplayArtist column after MIGRATION_27_28",
                "albumDisplayArtist" in foundColumns,
            )
            // All pre-migration columns must still be present.
            val expectedPreMigrationColumns = setOf(
                "id", "startTs", "endTs", "dayKey", "axis", "value", "intValue",
                "songId", "albumId", "artistId", "deviceKey", "localHour",
            )
            expectedPreMigrationColumns.forEach { col ->
                assertTrue(
                    "sanctum_events.$col must survive MIGRATION_27_28 intact",
                    col in foundColumns,
                )
            }

            // ---- Assertion B: seeded row survives byte-identical; new columns NULL ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, intValue, " +
                    "songId, albumId, artistId, deviceKey, localHour, " +
                    "albumDisplayName, albumDisplayArtist " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row id=1 must survive MIGRATION_27_28 (Sanctum inviolate " +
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
                assertTrue(
                    "albumDisplayName must be NULL on the pre-G3 row (additive column, no backfill)",
                    c.isNull(12),
                )
                assertTrue(
                    "albumDisplayArtist must be NULL on the pre-G3 row (additive column, no backfill)",
                    c.isNull(13),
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
        }
    }
}
