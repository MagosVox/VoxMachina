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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 24 → 25 migration validation via [MigrationTestHelper] — Rite of the
 * Ephemeral Census Gate 2 (2026-06-06).
 *
 * **What this validates:** [AppDatabase.MIGRATION_24_25] adds `volumeUuid TEXT`
 * (nullable) to `library_root` via a single `ALTER TABLE ADD COLUMN`. Every
 * pre-migration row must survive byte-identical, gaining only a NULL `volumeUuid`
 * column. No other table is structurally modified by this migration.
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash
 * matches `app/schemas/.../25.json`. If the DDL diverges from Room's expected
 * shape, the test throws [IllegalStateException] here — preventing the mismatch
 * from reaching field devices as a startup crash.
 *
 * **Sanctum survival guard:** `sanctum_events` is seeded and asserted to survive
 * unchanged. MIGRATION_24_25 is `library_root`-only; any accidental DROP or
 * rebuild of Sanctum-surface tables would be caught by the row-survival assertion.
 *
 * **Row configurations tested:**
 * - Row 1: primary emulated storage (externalstorage authority, "primary" segment).
 * - Row 2: SD card grant (externalstorage authority, UUID segment "1234-5678").
 * - Row 3: hypothetical vendor-authority grant (Samsung MyFiles authority shape).
 *   Such a row requires that the old schema admitted it at the DAO level; it is
 *   included here to verify vendor-authority rows survive the migration intact and
 *   that `volumeUuid` appears as NULL on all three configurations.
 */
@RunWith(AndroidJUnit4::class)
class Migration24_25Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v24 `library_root` table with three rows covering
     * the full field-shape space (primary emulated storage, SD card grant, hypothetical
     * vendor-authority grant) plus one `sanctum_events` row for Sanctum survival. Runs
     * [AppDatabase.MIGRATION_24_25] with identity-hash validation against `25.json`.
     * Asserts: (a) all three `library_root` rows survive with every pre-migration column
     * byte-identical; (b) `volumeUuid` appears as NULL on every row; (c) no other v24
     * table column shape changes; (d) the seeded `sanctum_events` row survives unchanged.
     *
     * TA2 (user-observable): Users upgrading from v24 to v25 retain all their persisted
     * SAF grant rows — none are lost, none are modified except gaining a new NULL column.
     * Sanctum lifetime play history is not erased. The app starts cleanly without
     * crashing or silently wiping the library.
     *
     * TA3 (semantics): Preserves G2 invariants from the Rite of the Ephemeral Census:
     * I-G2-1 (every pre-rite v24 row survives byte-identical except `volumeUuid = NULL`),
     * I-G2-2a (`AppDatabase.version` is 25), I-G2-2b (MIGRATION_24_25 is registered and
     * wired). Also preserves the `sanctum_events` inviolate doctrine declared in
     * [AppDatabase] builder KDoc: no migration may touch or rebuild the Sanctum spine.
     */
    @Test
    fun migration_24_to_25_adds_volumeUuid_column_preserving_all_rows_and_sanctum() {
        val dbName = "migration-test-24-to-25"

        // Phase 1: Create a v24 database. Seed three library_root rows covering the
        // primary, SD-card, and vendor-authority configurations, plus one sanctum_events
        // row as the Sanctum survival guard.
        helper.createDatabase(dbName, 24).use { db ->

            // Row 1 — primary emulated storage. Authority is externalstorage; displayName
            // contains no UUID segment; grantedAt/lastScanAt populated.
            db.execSQL(
                "INSERT INTO library_root (id, treeUri, displayName, authority, grantedAt, lastScanAt) " +
                    "VALUES (1, 'content://com.android.externalstorage.documents/tree/primary%3A', " +
                    "'Internal Storage', 'com.android.externalstorage.documents', " +
                    "1700000100, 1700001000)"
            )

            // Row 2 — SD card grant. Authority is externalstorage; treeUri encodes the
            // UUID segment "1234-5678". lastScanAt is NULL (never scanned).
            db.execSQL(
                "INSERT INTO library_root (id, treeUri, displayName, authority, grantedAt, lastScanAt) " +
                    "VALUES (2, 'content://com.android.externalstorage.documents/tree/1234-5678%3A', " +
                    "'SD Card', 'com.android.externalstorage.documents', " +
                    "1700000200, NULL)"
            )

            // Row 3 — hypothetical vendor-authority (Samsung MyFiles USB shape).
            // Opaque authority; no UUID-shaped rootDocId segment; volumeUuid will be NULL.
            db.execSQL(
                "INSERT INTO library_root (id, treeUri, displayName, authority, grantedAt, lastScanAt) " +
                    "VALUES (3, 'content://com.samsung.android.app.myfiles.FileProvider/tree/storage%3A1234', " +
                    "'USB Drive (Samsung)', 'com.samsung.android.app.myfiles.FileProvider', " +
                    "1700000300, 1700002000)"
            )

            // Sanctum survival guard: one sanctum_events row seeded at v24 shape.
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

        // Phase 2: Run MIGRATION_24_25 with identity-hash validation against 25.json.
        // A DDL mismatch throws IllegalStateException here — load-bearing per the
        // schema-hash discipline established by the Migration24_25Test hotfix (2026-05-30).
        helper.runMigrationsAndValidate(
            dbName,
            25,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_24_25,
        ).use { db ->

            // ---- Assertion A: library_root column shape includes volumeUuid ----
            val foundLibraryRootColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(library_root)").use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundLibraryRootColumns += c.getString(nameIdx)
                }
            }
            assertTrue(
                "library_root must have volumeUuid column after MIGRATION_24_25",
                "volumeUuid" in foundLibraryRootColumns,
            )
            // All pre-migration columns must still be present.
            val expectedPreMigrationColumns = setOf(
                "id", "treeUri", "displayName", "authority", "grantedAt", "lastScanAt",
            )
            expectedPreMigrationColumns.forEach { col ->
                assertTrue(
                    "library_root.$col must survive MIGRATION_24_25 intact",
                    col in foundLibraryRootColumns,
                )
            }

            // ---- Assertion B: Row 1 (primary) survives byte-identical; volumeUuid = NULL ----
            db.query(
                "SELECT id, treeUri, displayName, authority, grantedAt, lastScanAt, volumeUuid " +
                    "FROM library_root WHERE id = 1"
            ).use { c ->
                assertTrue("library_root row id=1 (primary) must survive migration", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals(
                    "content://com.android.externalstorage.documents/tree/primary%3A",
                    c.getString(1),
                )
                assertEquals("Internal Storage", c.getString(2))
                assertEquals("com.android.externalstorage.documents", c.getString(3))
                assertEquals(1_700_000_100L, c.getLong(4))
                assertEquals(1_700_001_000L, c.getLong(5))
                assertTrue(
                    "volumeUuid must be NULL on primary row post-migration (UUID-null first-class)",
                    c.isNull(6),
                )
                assertFalse("Must be exactly one row id=1", c.moveToNext())
            }

            // ---- Assertion C: Row 2 (SD card) survives byte-identical; volumeUuid = NULL ----
            db.query(
                "SELECT id, treeUri, displayName, authority, grantedAt, lastScanAt, volumeUuid " +
                    "FROM library_root WHERE id = 2"
            ).use { c ->
                assertTrue("library_root row id=2 (SD card) must survive migration", c.moveToFirst())
                assertEquals(2L, c.getLong(0))
                assertEquals(
                    "content://com.android.externalstorage.documents/tree/1234-5678%3A",
                    c.getString(1),
                )
                assertEquals("SD Card", c.getString(2))
                assertEquals("com.android.externalstorage.documents", c.getString(3))
                assertEquals(1_700_000_200L, c.getLong(4))
                // lastScanAt was NULL at seed; must remain NULL post-migration.
                assertTrue(
                    "lastScanAt must remain NULL for id=2 (never scanned row)",
                    c.isNull(5),
                )
                assertTrue(
                    "volumeUuid must be NULL on SD-card row post-migration (UUID-null first-class; " +
                        "back-filled at G3 grant-time resolve)",
                    c.isNull(6),
                )
                assertFalse("Must be exactly one row id=2", c.moveToNext())
            }

            // ---- Assertion D: Row 3 (vendor authority) survives byte-identical; volumeUuid = NULL ----
            db.query(
                "SELECT id, treeUri, displayName, authority, grantedAt, lastScanAt, volumeUuid " +
                    "FROM library_root WHERE id = 3"
            ).use { c ->
                assertTrue(
                    "library_root row id=3 (vendor authority) must survive migration",
                    c.moveToFirst(),
                )
                assertEquals(3L, c.getLong(0))
                assertEquals(
                    "content://com.samsung.android.app.myfiles.FileProvider/tree/storage%3A1234",
                    c.getString(1),
                )
                assertEquals("USB Drive (Samsung)", c.getString(2))
                assertEquals("com.samsung.android.app.myfiles.FileProvider", c.getString(3))
                assertEquals(1_700_000_300L, c.getLong(4))
                assertEquals(1_700_002_000L, c.getLong(5))
                assertTrue(
                    "volumeUuid must be NULL on vendor-authority row post-migration (opaque authority " +
                        "carries no UUID-shaped rootDocId segment; permanently NULL per Ephemeral Census doctrine)",
                    c.isNull(6),
                )
                assertFalse("Must be exactly one row id=3", c.moveToNext())
            }

            // ---- Assertion E: Exactly 3 rows in library_root (no rows lost or duplicated) ----
            db.query("SELECT COUNT(*) FROM library_root").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "library_root must have exactly 3 rows post-migration (none lost, none added)",
                    3L,
                    c.getLong(0),
                )
            }

            // ---- Assertion F: sanctum_events table survives (no accidental DROP TABLE) ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive MIGRATION_24_25 (library_root-only migration " +
                        "must not touch the Sanctum spine)",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion G: Seeded sanctum_events row survives unchanged (P-I10 Sanctum guard) ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, songId, albumId, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row (id=1) must survive MIGRATION_24_25 with all columns intact",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals(1_700_000_001L, c.getLong(1))
                assertEquals(1_700_000_601L, c.getLong(2))
                assertEquals("2024-01-01", c.getString(3))
                assertEquals("session", c.getString(4))
                assertEquals("whole_track", c.getString(5))
                assertEquals(42L, c.getLong(6))
                assertEquals(99L, c.getLong(7))
                assertEquals(10, c.getInt(8))
                assertFalse("Must be exactly one sanctum_events row id=1", c.moveToNext())
            }
        }
    }
}
