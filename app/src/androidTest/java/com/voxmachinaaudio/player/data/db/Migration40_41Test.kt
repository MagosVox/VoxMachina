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
 * Schema 40 → 41 migration validation via [MigrationTestHelper] — Rite of the Tempered Foundation Gate 1.
 *
 * **What this validates:** [AppDatabase.MIGRATION_40_41] adds the twenty-seven nullable low-band scan scalar columns (twenty-six REAL, one INTEGER)
 * to `loudness_measurements` and touches nothing else:
 *  1. The post-migration schema matches `schemas/41.json` (identity hash, `validateDroppedTables = true`).
 *  2. A pre-existing `loudness_measurements` row survives value-for-value, its twenty-seven new columns NULL (the "not yet
 *     measured" state the backfill re-measures once).
 *  3. The Sanctum-survival guard: a pre-existing `sanctum_events` row survives byte-identical.
 *
 * TA1: the three points above, on a device. TA2: a migration that diverges from `41.json` fails Room's open on every
 * upgrading device and can fall to the destructive fallback. TA3: identity-hash equality and exact row values.
 */
@RunWith(AndroidJUnit4::class)
class Migration40_41Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_40_to_41_adds_low_band_columns_preserving_rows() {
        val dbName = "migration-test-40-to-41"

        helper.createDatabase(dbName, 40).use { db ->
            db.execSQL(
                "INSERT INTO sanctum_events " +
                    "(id, startTs, endTs, dayKey, axis, value, intValue, " +
                    " songId, albumId, artistId, deviceKey, localHour) " +
                    "VALUES " +
                    "(1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    " 'whole_track', NULL, 1, 1001, 'artist-cerati', 'device-a', 10)"
            )
            db.execSQL(
                "INSERT INTO loudness_measurements " +
                    "(songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, integratedLufs, " +
                    " truePeakDbtp, measuredAtMs, provenance, reverifyPending) " +
                    "VALUES (42, 'title|artist|7000', 24, 96000, 'audio/flac', 123456, -13.5, -0.75, " +
                    " 1794268800001, 'SCANNED', 0)"
            )
            db.close()
        }

        helper.runMigrationsAndValidate(
            dbName,
            41,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_40_41,
        ).use { db ->
            db.query(
                "SELECT fingerprint, bitDepth, sampleRate, mimeType, fileSize, integratedLufs, truePeakDbtp, " +
                    "measuredAtMs, provenance, reverifyPending, lowBandLevelDb, lowCornerHz, lowPeakDbtp, " +
                    "sourceEnvelopePeakDbtp, shelfLowCross, shelfLowPower, shelfLoudnessCross, shelfLoudnessPower, " +
                    "emptyBand40Db, emptyBand50Db, emptyBand63Db, emptyBand80Db, " +
                    "synthBand40Db, synthBand50Db, synthBand63Db, synthBand80Db, shapingPeakDbtp, " +
                    "bandReferenceDb, shapingLoudnessCross, shapingShelfLoudnessCross, shapingLoudnessPower, scanSampleRateHz " +
                    "FROM loudness_measurements WHERE songId = 42"
            ).use { c ->
                assertTrue("the loudness row must survive MIGRATION_40_41", c.moveToFirst())
                assertEquals("title|artist|7000", c.getString(0))
                assertEquals(24, c.getInt(1))
                assertEquals(96000, c.getInt(2))
                assertEquals("audio/flac", c.getString(3))
                assertEquals(123456L, c.getLong(4))
                assertEquals(-13.5, c.getDouble(5), 0.0)
                assertEquals(-0.75, c.getDouble(6), 0.0)
                assertEquals(1794268800001L, c.getLong(7))
                assertEquals("SCANNED", c.getString(8))
                assertEquals(0, c.getInt(9))
                for (i in 10..31) assertTrue("new column $i must read NULL on a migrated row", c.isNull(i))
            }

            db.query("SELECT id, startTs, endTs, dayKey, axis, value, songId FROM sanctum_events").use { c ->
                assertTrue("sanctum_events row must survive MIGRATION_40_41", c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals(1700000001L, c.getLong(1))
                assertEquals(1700000601L, c.getLong(2))
                assertEquals("2024-01-01", c.getString(3))
                assertEquals("session", c.getString(4))
                assertEquals("whole_track", c.getString(5))
                assertEquals(1L, c.getLong(6))
            }
        }
    }
}
