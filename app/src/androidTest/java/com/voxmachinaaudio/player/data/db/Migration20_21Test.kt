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
 * Schema 20 → 21 migration validation via [MigrationTestHelper].
 *
 * Rite of the Disclosed Envelope — G1 (Errant E-P2-1, E-P2-2 closures).
 *
 * Schema 21 supplies an additive [AppDatabase.MIGRATION_20_21] that adds the
 * `containerFormat TEXT` column to the `songs` table. **No data backfill**, no
 * `dateModified=-1` invalidation, no DEFAULT clause. Pre-rite-scanned rows
 * carry NULL and elide cleanly at the UI render seam (G2-I4 mixed-provenance
 * benign-degrade).
 *
 * **Test scope pinned per Errant E-P2-1 closure** — does **not** mirror
 * `Migration19_20Test`'s four-seed scaffolding (which became stale relative to
 * its own production code after R6 collapsed the body to a bare ALTER). This
 * test validates only the identity-hash via `runMigrationsAndValidate` plus a
 * post-migration round-trip of the new column.
 *
 * `runMigrationsAndValidate` enforces identity-hash match against `21.json`
 * (Folded Cadence G1-I15 / Errant FW2-P1-1 precedent). If the migration body
 * fails to produce a schema identical to `21.json`, Room's validator throws;
 * `fallbackToDestructiveMigration` does NOT rescue a registered-migration
 * identity-hash mismatch — boot would crash on first launch on a real device.
 */
@RunWith(AndroidJUnit4::class)
class Migration20_21Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_20_to_21_adds_containerFormat_column_and_round_trips_value() {
        val dbName = "migration-test-20-to-21"

        // ---- Phase 1: Create schema-20 database, seed one row. ----
        helper.createDatabase(dbName, 20).use { db ->
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear, compressionType) " +
                    "VALUES (1, 'PreRite', 'A', 'Album', 7, 200000, " +
                    "'content://media/external/audio/media/1', NULL, NULL, 0, " +
                    "'saf://tree/dir', NULL, NULL, 1700000001, 16, 44100, " +
                    "1700000001, 'audio/flac', NULL, NULL, NULL, NULL, 'track.flac', 0, " +
                    "12345678, NULL, NULL, NULL, NULL)"
            )
            db.close()
        }

        // ---- Phase 2: Run MIGRATION_20_21 and validate. ----
        helper.runMigrationsAndValidate(
            dbName,
            21,
            true, // validateDroppedTables
            AppDatabase.MIGRATION_20_21,
        ).use { db ->
            // Pre-existing row: containerFormat must be NULL (no backfill).
            db.query("SELECT containerFormat FROM songs WHERE id = 1").use { c ->
                assertTrue("Pre-rite row must be readable", c.moveToFirst())
                assertTrue(
                    "Pre-rite row containerFormat must be NULL (no backfill)",
                    c.isNull(0),
                )
            }

            // Post-migration insert must accept and round-trip the new column.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear, compressionType, " +
                    "containerFormat) " +
                    "VALUES (2, 'PostRite', 'B', 'Album', 8, 240000, " +
                    "'content://media/external/audio/media/2', NULL, NULL, 0, " +
                    "'saf://tree/dir', NULL, NULL, 1700000002, 24, 96000, " +
                    "1700000002, 'audio/flac', NULL, NULL, NULL, NULL, 'track.flac', 0, " +
                    "9999999, NULL, NULL, NULL, NULL, 'flac')"
            )
            db.query("SELECT containerFormat FROM songs WHERE id = 2").use { c ->
                assertTrue("Post-migration insert must be readable", c.moveToFirst())
                assertEquals(
                    "containerFormat column must round-trip 'flac' on post-migration insert",
                    "flac",
                    c.getString(0),
                )
            }
        }
    }
}
