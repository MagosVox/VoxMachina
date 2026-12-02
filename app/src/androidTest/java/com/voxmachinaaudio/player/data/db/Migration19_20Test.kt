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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 19 → 20 migration validation via [MigrationTestHelper].
 *
 * Crusade of the Folded Cadence — Gate 1 (Folded Cadence G1-I14, I15).
 *
 * Schema 20 supplies an additive [AppDatabase.MIGRATION_19_20] that:
 *  1. ALTER TABLE songs ADD COLUMN compressionType TEXT (defaults NULL).
 *  2. UPDATE songs SET compressionType='DSD ' WHERE LOWER(mimeType) IN (
 *     'audio/dsf','application/dsf','audio/x-dsf',
 *     'audio/dff','application/dff','audio/x-dff',
 *     'audio/dsd','audio/x-dsd'
 *     )
 *  3. UPDATE songs SET dateModified=-1 WHERE LOWER(SUBSTR(fileName, -3)) = '.wv'
 *
 * Four seed scenarios verify the body:
 *  - **DSF row** (`mimeType='audio/dsf'`) → `compressionType='DSD '` post-migration.
 *  - **`.wv` row** (`dateModified=1700000000`) → `dateModified=-1` post-migration.
 *  - **FLAC row** → untouched (compressionType=null, dateModified preserved).
 *  - **null-mimeType DFF row** → `compressionType=null` (lockstep-with-derivation —
 *    these rows were already `isDsd=false` pre-Folded-Cadence; matches the
 *    `toSong()` MIME-set derivation contract, no regression introduced).
 *
 * The test also validates the post-migration schema's identity hash via
 * `runMigrationsAndValidate` — Folded Cadence G1-I15 closure (Errant FW2-P1-1).
 * If the migration body fails to produce a schema identical to `20.json`, Room's
 * validator throws; the in-builder `fallbackToDestructiveMigration` does NOT
 * rescue a registered-migration identity-hash mismatch — boot would crash on
 * first launch on a real device.
 */
@RunWith(AndroidJUnit4::class)
class Migration19_20Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_19_to_20_adds_compressionType_and_backfills_dsd_rows_and_invalidates_wv_rows() {
        val dbName = "migration-test-19-to-20"

        // ---- Phase 1: Create schema-19 database and seed four rows. ----
        helper.createDatabase(dbName, 19).use { db ->
            // (a) DSF row — must be backfilled to compressionType='DSD '.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear) " +
                    "VALUES (1, 'DsfTitle', 'A', 'AlbumDsf', 7, 200000, " +
                    "'content://media/external/audio/media/1', NULL, NULL, 0, " +
                    "'saf://tree-a/dir', NULL, NULL, 1700000001, NULL, 2822400, " +
                    "1700000001, 'audio/dsf', 1, 1, 'A', NULL, 'track.dsf', 0, " +
                    "12345678, NULL, NULL, NULL)"
            )

            // (b) `.wv` row — must have dateModified set to -1 (rescan trigger).
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear) " +
                    "VALUES (2, 'WvTitle', 'B', 'AlbumWv', 8, 240000, " +
                    "'content://media/external/audio/media/2', NULL, NULL, 0, " +
                    "'saf://tree-a/dir', NULL, NULL, 1700000002, 8, 352800, " +
                    "1700000002, 'audio/x-wavpack', 1, 1, 'B', NULL, 'track.wv', 0, " +
                    "9999999, NULL, NULL, NULL)"
            )

            // (c) FLAC row — must be untouched.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear) " +
                    "VALUES (3, 'FlacTitle', 'C', 'AlbumFlac', 9, 180000, " +
                    "'content://media/external/audio/media/3', NULL, NULL, 0, " +
                    "'saf://tree-a/dir', NULL, NULL, 1700000003, 24, 96000, " +
                    "1700000003, 'audio/flac', 1, 1, 'C', NULL, 'track.flac', 0, " +
                    "5555555, NULL, NULL, NULL)"
            )

            // (d) DFF row with NULL mimeType — must remain compressionType=null
            //     (lockstep-with-derivation: these rows were already isDsd=false
            //     pre-migration, no regression).
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear) " +
                    "VALUES (4, 'DffNullMime', 'D', 'AlbumDff', 10, 220000, " +
                    "'content://media/external/audio/media/4', NULL, NULL, 0, " +
                    "'saf://tree-a/dir', NULL, NULL, 1700000004, NULL, 2822400, " +
                    "1700000004, NULL, 1, 1, 'D', NULL, 'track.dff', 0, " +
                    "7777777, NULL, NULL, NULL)"
            )

            db.close()
        }

        // ---- Phase 2: Run MIGRATION_19_20 and validate post-state. ----
        // runMigrationsAndValidate enforces identity-hash match against 20.json
        // (Folded Cadence G1-I15 / Errant FW2-P1-1 closure).
        helper.runMigrationsAndValidate(
            dbName,
            20,
            true, // validateDroppedTables = true
            AppDatabase.MIGRATION_19_20,
        ).use { db ->
            // (a) DSF row: compressionType='DSD ' (note the trailing space).
            db.query("SELECT compressionType, dateModified FROM songs WHERE id = 1").use { c ->
                assertTrue("DSF row must be readable", c.moveToFirst())
                assertEquals(
                    "DSF mimeType must trigger 'DSD ' backfill",
                    "DSD ",
                    c.getString(0),
                )
                assertEquals(
                    "DSF row dateModified must be untouched",
                    1700000001L,
                    c.getLong(1),
                )
            }

            // (b) `.wv` row: dateModified invalidated to -1; compressionType unchanged
            //     by backfill (mimeType=audio/x-wavpack is not in DSD_MIME_TYPES).
            db.query("SELECT compressionType, dateModified FROM songs WHERE id = 2").use { c ->
                assertTrue(".wv row must be readable", c.moveToFirst())
                assertTrue(
                    ".wv row compressionType must remain NULL until rescan re-extracts it",
                    c.isNull(0),
                )
                assertEquals(
                    ".wv row dateModified must be invalidated to -1 (rescan trigger)",
                    -1L,
                    c.getLong(1),
                )
            }

            // (c) FLAC row: untouched.
            db.query("SELECT compressionType, dateModified FROM songs WHERE id = 3").use { c ->
                assertTrue("FLAC row must be readable", c.moveToFirst())
                assertTrue("FLAC compressionType must remain NULL", c.isNull(0))
                assertEquals(
                    "FLAC dateModified must be untouched",
                    1700000003L,
                    c.getLong(1),
                )
            }

            // (d) DFF row with null mimeType: compressionType=null (lockstep-with-
            //     derivation). These rows were already isDsd=false pre-migration —
            //     the migration introduces no regression because the toSong()
            //     derivation (mimeType-only pre-FC) already produced isDsd=false on them.
            db.query("SELECT compressionType, dateModified FROM songs WHERE id = 4").use { c ->
                assertTrue("Null-mimeType DFF row must be readable", c.moveToFirst())
                assertTrue(
                    "Null-mimeType row must NOT receive 'DSD ' backfill (lockstep-with-derivation)",
                    c.isNull(0),
                )
                assertEquals(
                    "Null-mimeType DFF dateModified must be untouched",
                    1700000004L,
                    c.getLong(1),
                )
            }

            // Confirm compressionType column accepts post-migration inserts.
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "albumArtUri, embeddedArtPath, artResolved, canonicalLocation, " +
                    "treeAuthority, parentDocId, dateAdded, bitDepth, sampleRate, dateModified, " +
                    "mimeType, trackNumber, discNumber, albumArtist, mbid, fileName, " +
                    "sourceType, fileSize, apicOffset, apicSize, releaseYear, compressionType) " +
                    "VALUES (5, 'WvDsdNew', 'E', 'AlbumWvDsd', 11, 200000, " +
                    "'content://x/5', NULL, NULL, 0, 'saf://tree-a/dir', NULL, NULL, " +
                    "1700000005, NULL, 2822400, 1700000005, 'audio/x-wavpack', 1, 1, " +
                    "'E', NULL, 'sacd.wv', 1, 4444444, NULL, NULL, NULL, 'WVDSD')"
            )
            db.query("SELECT compressionType FROM songs WHERE id = 5").use { c ->
                assertTrue("Post-migration insert must be readable", c.moveToFirst())
                assertEquals(
                    "compressionType column must round-trip 'WVDSD' on post-migration insert",
                    "WVDSD",
                    c.getString(0),
                )
            }
        }
    }
}
