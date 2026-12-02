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
 * Schema 31 → 32 migration validation via [MigrationTestHelper] — the P0
 * identity-hash crash fix (2026-08-05). See [AppDatabase]'s own class KDoc
 * "Schema at v32" paragraph and [AppDatabase.MIGRATION_31_32]'s own KDoc for
 * the full field-observed account: `MIGRATION_30_31` was amended eight times
 * while `version` stayed pinned at 31, and this repo's own dev device ran
 * several of those intermediate shapes — producing devices whose stored
 * `identityHash` diverges from the current tree's compiled hash despite
 * BOTH declaring `user_version = 31`. Room's `checkIdentity` throws
 * `IllegalStateException` at every launch for such a device; no registered
 * migration exists for 31→31 to rescue it, and `fallbackToDestructiveMigration`
 * never fires (it only covers version-number GAPS, not same-version drift).
 *
 * **What this validates, per [AppDatabase.MIGRATION_31_32]'s own per-table
 * strategy:**
 *  1. Seeded FROM an INTERMEDIATE v31 shape deliberately older than the
 *     current tree's final shape — `enrichment_records` WITHOUT `batchId`
 *     (pre-G6-Phase-A) and with `backupTagBlob`/`backupCapturedAtMs` declared
 *     `NOT NULL` (pre-AW-N3) — the exact "which of the eight amendments does
 *     this device have" ambiguity the migration must not assume away.
 *  2. `pending_enrichment` / `enrichment_candidate` are dropped and recreated
 *     in the final shape — asserted by their post-migration column set and
 *     by both tables starting empty (disposable pipeline bookkeeping, per
 *     those entities' own class KDocs).
 *  3. `enrichment_records` is REBUILT, not dropped — every pre-existing row
 *     survives, with the never-declared `batchId` column reading back `NULL`
 *     (never fabricated) and the OLD-shape `NOT NULL` `backupTagBlob`/
 *     `backupCapturedAtMs` values carried across untouched into the
 *     now-nullable final columns.
 *  4. `sidecar_art_backup` and `songs`/`sanctum_events` are untouched —
 *     mirrors [Migration30_31Test]'s own Sanctum-survival guard (P-5
 *     mandate, `project_sanctum_inviolate.md`'s Regent Tripwire).
 *  5. `MigrationTestHelper.runMigrationsAndValidate` with
 *     `validateDroppedTables = true` enforces the post-migration schema hash
 *     matches `app/schemas/.../32.json` — the load-bearing proof this
 *     migration actually reaches the CURRENT compiled entity shape,
 *     regardless of which intermediate v31 shape it started from.
 */
@RunWith(AndroidJUnit4::class)
class Migration31_32Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v31 database via [AppDatabase.MIGRATION_30_31]
     * (the real registered 30→31 path), then MUTATES it down to an
     * intermediate shape — dropping `batchId` and rebuilding `enrichment_records`
     * with `NOT NULL` backup columns — before seeding rows and running
     * [AppDatabase.MIGRATION_31_32] with identity-hash validation against
     * `32.json`. Asserts every seeded row survives, the pipeline tables land in
     * the final empty shape, and Sanctum/songs are untouched.
     *
     * TA2 (user-observable): A listener on ANY intermediate v31 build this
     * branch ever produced upgrades cleanly to the fix — no crash-loop, no lost
     * enrichment backup/revert history, no lost library cache or Sanctum
     * history.
     *
     * TA3 (semantics): `MIGRATION_31_32` is defensive with respect to which
     * v31 shape it starts from — it does not assume `batchId` or relaxed
     * nullability are present, and it never fabricates a value for an absent
     * column.
     */
    @Test
    fun migration_31_to_32_reconciles_intermediate_v31_shape_preserving_records_and_sanctum() {
        val dbName = "migration-test-31-to-32"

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

        // Phase 1: run the REAL registered 30->31 hop, landing on the tree's
        // current (final) v31 shape.
        helper.runMigrationsAndValidate(
            dbName,
            31,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_30_31,
        ).close()

        // Phase 2: mutate the v31 database DOWN to an intermediate shape --
        // simulating a device whose install predates the batchId column
        // (G6 Phase A) and predates the backup-column nullability relaxation
        // (AW-N3). This is the exact ambiguity MIGRATION_31_32 must not assume
        // away. Bypasses MigrationTestHelper's own version bookkeeping by
        // opening the underlying file directly via a raw connection is not
        // available here, so this rebuilds the table in-place using the same
        // create-copy-swap idiom the fix itself uses, then re-seeds rows in the
        // OLD (NOT NULL / no batchId) shape.
        helper.createDatabase(dbName, 31).use { db ->
            db.execSQL("DROP TABLE `enrichment_records`")
            db.execSQL(
                "CREATE TABLE `enrichment_records` (" +
                    "`songId` INTEGER NOT NULL, `fingerprint` TEXT NOT NULL, `bitDepth` INTEGER, " +
                    "`sampleRate` INTEGER, `mimeType` TEXT, `fileSize` INTEGER, " +
                    "`backupTagBlob` BLOB NOT NULL, `backupCapturedAtMs` INTEGER NOT NULL, " +
                    "`appliedFieldsJson` TEXT, `appliedProvenanceJson` TEXT, `appliedAtMs` INTEGER, " +
                    "`lastRevertedAtMs` INTEGER, PRIMARY KEY(`songId`))"
            )
            db.execSQL(
                "INSERT INTO `enrichment_records` (songId, fingerprint, bitDepth, sampleRate, " +
                    "mimeType, fileSize, backupTagBlob, backupCapturedAtMs, appliedFieldsJson, " +
                    "appliedProvenanceJson, appliedAtMs, lastRevertedAtMs) VALUES " +
                    "(1, 'fp-siempre', 24, 96000, 'audio/flac', 40000000, X'CAFEBABE', 1700000050, " +
                    "'{\"title\":\"New Title\"}', '{\"title\":\"MBZ_LOOKUP\"}', 1700000060, NULL)"
            )

            // helper.createDatabase() deletes and recreates the underlying DB
            // file, wiping the Phase-1 seed (songs/sanctum_events) along with
            // enrichment_records -- re-seed them here too, exactly as
            // enrichment_records is re-seeded above, so the Phase-3 "untouched
            // by this migration" assertions (D and E) have real rows to check
            // rather than passing/failing on this test's own wipe.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName, " +
                    "albumArtist, albumBarcode, recordLabel) " +
                    "VALUES (1, 'Siempre Es Hoy', 'Gustavo Cerati', 'Siempre Es Hoy', 1001, " +
                    "245000, 'content://media/external/audio/media/1', 0, " +
                    "'/storage/emulated/0/Music', 1700000100, 1700000100, 'siempre.flac', " +
                    "'Gustavo Cerati', '0-EAN-EXISTING', 'BMG')"
            )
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

        // Phase 3: run MIGRATION_31_32 with identity-hash validation against
        // 32.json.
        helper.runMigrationsAndValidate(
            dbName,
            32,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_31_32,
        ).use { db ->

            // ---- Assertion A: enrichment_records row survives, batchId reads
            // NULL (never fabricated -- the intermediate shape never had it). ----
            db.query(
                "SELECT songId, fingerprint, bitDepth, backupCapturedAtMs, appliedFieldsJson, batchId " +
                    "FROM enrichment_records WHERE songId = 1"
            ).use { c ->
                assertTrue(
                    "enrichment_records row must survive the 31->32 reconciliation",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals("fp-siempre", c.getString(1))
                assertEquals(24L, c.getLong(2))
                assertEquals(1_700_000_050L, c.getLong(3))
                assertEquals("{\"title\":\"New Title\"}", c.getString(4))
                assertTrue(
                    "batchId must read NULL for a row from a pre-batchId intermediate shape " +
                        "-- never fabricated",
                    c.isNull(5),
                )
                assertFalse("must be exactly one enrichment_records row", c.moveToNext())
            }

            // ---- Assertion B: backupTagBlob round-trips the OLD-shape value into
            // the now-nullable final column. ----
            db.query("SELECT backupTagBlob FROM enrichment_records WHERE songId = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(4, c.getBlob(0).size)
            }

            // ---- Assertion C: pending_enrichment / enrichment_candidate exist in
            // the final shape and start empty (disposable, dropped + recreated). ----
            db.query("SELECT COUNT(*) FROM pending_enrichment").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0L, c.getLong(0))
            }
            db.query("SELECT COUNT(*) FROM enrichment_candidate").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0L, c.getLong(0))
            }
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('pending_enrichment', 'enrichment_candidate', 'sidecar_art_backup')"
            ).use { c ->
                val found = mutableSetOf<String>()
                while (c.moveToNext()) found += c.getString(0)
                assertTrue("pending_enrichment" in found)
                assertTrue("enrichment_candidate" in found)
                assertTrue("sidecar_art_backup" in found)
            }

            // ---- Assertion D (Sanctum survival, P-5 mandate): sanctum_events row
            // untouched by this migration. ----
            db.query("SELECT id, songId FROM sanctum_events WHERE id = 1").use { c ->
                assertTrue(
                    "sanctum_events row must survive MIGRATION_31_32 untouched",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals(1L, c.getLong(1))
            }

            // ---- Assertion E: songs row untouched. ----
            db.query("SELECT id, title FROM songs WHERE id = 1").use { c ->
                assertTrue("songs row must survive MIGRATION_31_32 untouched", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("Siempre Es Hoy", c.getString(1))
            }
        }
    }

    /**
     * TA1: seeds a v31 `enrichment_records` table that has NEVER held a row
     * (the honest "table exists, zero rows" case a G1-only dev device would
     * present) and asserts the migration completes without error and the
     * table remains empty post-migration -- the create-copy-swap's `INSERT ...
     * SELECT` from an empty source table is itself a no-op, never an error.
     *
     * TA2: A listener who enabled nothing beyond the dormant G1 schema (never
     * accepted an enrichment write) upgrades with an empty, correctly-shaped
     * `enrichment_records` table -- no crash, no phantom row.
     */
    @Test
    fun migration_31_to_32_handles_empty_enrichment_records_table() {
        val dbName = "migration-test-31-to-32-empty"

        helper.createDatabase(dbName, 30).close()
        helper.runMigrationsAndValidate(
            dbName,
            31,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_30_31,
        ).close()

        helper.runMigrationsAndValidate(
            dbName,
            32,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_31_32,
        ).use { db ->
            db.query("SELECT COUNT(*) FROM enrichment_records").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0L, c.getLong(0))
            }
        }
    }
}
