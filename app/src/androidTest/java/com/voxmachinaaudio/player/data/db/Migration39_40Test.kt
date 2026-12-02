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
 * Schema 39 → 40 migration validation via [MigrationTestHelper] — Rite of the
 * Memento Mori Gate 1 (2026-09-19).
 *
 * **Sanctum Tripwire mandate (`project_sanctum_inviolate.md`):** any migration
 * touching `AppDatabase` requires a `Migration*Test.kt` Sanctum-survival assertion.
 * This file is that assertion for the v40 hop.
 *
 * **What this validates:** [AppDatabase.MIGRATION_39_40] performs, in full:
 *  1. One `CREATE TABLE` (`sanctum_loss_ledger`) — purely additive, no existing
 *     table touched.
 *  2. The pre-existing `sanctum_events` row survives byte-identical — the
 *     load-bearing Sanctum-survival guard. `MIGRATION_39_40` never references
 *     `sanctum_events`; this proves it by construction.
 *  3. The new table has the exact column shape Room expects
 *     (fingerprint/title/artist/firstHeldTs/detectedTs, PK on fingerprint,
 *     NOT NULL on title + detectedTs, nullable artist + firstHeldTs) and starts
 *     empty; a row round-trips including the two Open-Hand nullables.
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate] with
 * `validateDroppedTables = true` enforces that the post-migration schema hash
 * matches `app/schemas/.../40.json`. A DDL divergence from Room's expected shape
 * throws [IllegalStateException] here — before it can reach field devices as a
 * startup crash.
 *
 * **Not archived at G1:** `sanctum_loss_ledger` is a Sanctum-surface table but is
 * NOT carried in the `SanctumArchive` envelope until Memento Mori G4; this hop
 * therefore correctly does NOT co-bump `SanctumArchive.CURRENT_SCHEMA_VERSION`
 * (see [AppDatabase.MIGRATION_39_40] KDoc).
 */
@RunWith(AndroidJUnit4::class)
class Migration39_40Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_39_to_40_adds_loss_ledger_preserving_sanctum_events() {
        val dbName = "migration-test-39-to-40"

        // Phase 1: create a v39 database, seed one sanctum_events row as the
        // Sanctum-survival guard (v39 sanctum_events shape — the additive Native
        // Tongues chain never altered its columns since songFingerprint at v29).
        helper.createDatabase(dbName, 39).use { db ->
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

        // Phase 2: run MIGRATION_39_40 with identity-hash validation against 40.json.
        helper.runMigrationsAndValidate(
            dbName,
            40,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_39_40,
        ).use { db ->

            // ---- Assertion A: the new table exists. ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_loss_ledger'"
            ).use { c ->
                assertTrue(
                    "sanctum_loss_ledger must be created by MIGRATION_39_40",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion B: exact column shape + PK. ----
            val columns = mutableMapOf<String, Pair<Int, Int>>() // name -> (notNull, pk)
            db.query("PRAGMA table_info(sanctum_loss_ledger)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                val notNullIdx = c.getColumnIndex("notnull")
                val pkIdx = c.getColumnIndex("pk")
                while (c.moveToNext()) {
                    columns[c.getString(nameIdx)] = c.getInt(notNullIdx) to c.getInt(pkIdx)
                }
            }
            assertEquals(
                "sanctum_loss_ledger must have exactly the five declared columns",
                setOf("fingerprint", "title", "artist", "firstHeldTs", "detectedTs"),
                columns.keys,
            )
            assertEquals("fingerprint must be the PRIMARY KEY", 1, columns["fingerprint"]!!.second)
            assertEquals("fingerprint must be NOT NULL", 1, columns["fingerprint"]!!.first)
            assertEquals("title must be NOT NULL", 1, columns["title"]!!.first)
            assertEquals("detectedTs must be NOT NULL", 1, columns["detectedTs"]!!.first)
            assertEquals("artist must be nullable (Open Hand)", 0, columns["artist"]!!.first)
            assertEquals("firstHeldTs must be nullable (Open Hand)", 0, columns["firstHeldTs"]!!.first)

            // ---- Assertion C: the new table starts empty. ----
            db.query("SELECT COUNT(*) FROM sanctum_loss_ledger").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(
                    "sanctum_loss_ledger must be empty immediately after a purely-additive migration",
                    0L,
                    c.getLong(0),
                )
            }

            // ---- Assertion D: a row round-trips, including the Open-Hand nullables. ----
            db.execSQL(
                "INSERT INTO sanctum_loss_ledger " +
                    "(fingerprint, title, artist, firstHeldTs, detectedTs) " +
                    "VALUES ('fp|artist|30', 'A Title', NULL, NULL, 1700000700)"
            )
            db.query(
                "SELECT title, artist, firstHeldTs, detectedTs FROM sanctum_loss_ledger " +
                    "WHERE fingerprint = 'fp|artist|30'"
            ).use { c ->
                assertTrue("the inserted ledger row must read back", c.moveToFirst())
                assertEquals("A Title", c.getString(0))
                assertTrue("artist must round-trip null (Open Hand)", c.isNull(1))
                assertTrue("firstHeldTs must round-trip null (Open Hand)", c.isNull(2))
                assertEquals(1_700_000_700L, c.getLong(3))
            }

            // ---- Assertion E (load-bearing, Sanctum Tripwire): sanctum_events
            // table survives (no accidental DROP). ----
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive MIGRATION_39_40 (additive-only)",
                    c.moveToFirst(),
                )
            }

            // ---- Assertion F (load-bearing): seeded sanctum_events row survives
            // byte-identical, and remains the only row. ----
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, songId, albumId, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row (id=1) must survive MIGRATION_39_40 with all columns intact",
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
        }
    }
}
