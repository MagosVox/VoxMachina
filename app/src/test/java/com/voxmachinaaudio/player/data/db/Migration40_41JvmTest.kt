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

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 40 → 41 on the JVM (Rite of the Tempered Foundation G1, execution doc §5.2: "tested from v40 and from
 * fresh"). The instrumented [Migration40_41Test] validates the identity hash against `41.json` on a device; this
 * proof runs in the unit suite:
 *  - **From v40:** a database built from `schemas/40.json`'s own DDL (every table and index, the identity hash),
 *    holding one loudness row, is opened by Room at v41 with [AppDatabase.MIGRATION_40_41] only. Room runs the
 *    migration and validates every table against the v41 entities (a missing or mistyped column throws), and the
 *    row reads back unchanged with its twenty-seven new columns NULL.
 *  - **Fresh:** a v41 database created by Room round-trips a row carrying all twenty-seven scalars (G1's four, G2a's
 *    four shelf ratios, G3a's nine tier inputs, G3b's four net-level inputs, G3d round two's scan rate, the Basshead's Coda G1's five upper-band figures).
 *
 * TA1: the migration's columns against the v41 entities, a v40 row's survival, and a fresh v41 round-trip.
 * TA2: a migration that misses or mistypes a column fails Room's open on every upgrading device, and one missing
 * from the production list falls through to the destructive fallback; the device test cannot run in the unit suite.
 * TA3: exact equality of every stored value; Room's schema validation is itself exact.
 *
 * Room opens at the current version, so the later rungs run after the one under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Migration40_41JvmTest {

    private lateinit var dbFile: File

    @Before
    fun setUp() {
        dbFile = RuntimeEnvironment.getApplication().getDatabasePath("migration_40_41_jvm.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
    }

    @After
    fun tearDown() {
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
    }

    private fun schema40(): File =
        listOf("schemas", "app/schemas").map { File(it, "com.voxmachinaaudio.player.data.db.AppDatabase/40.json") }
            .first { it.exists() }

    private fun buildV40() {
        val db = Json.parseToJsonElement(schema40().readText()).jsonObject["database"]!!.jsonObject
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            for (e in db["entities"]!!.jsonArray) {
                val entity = e.jsonObject
                val table = entity["tableName"]!!.jsonPrimitive.content
                sqlite.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray?.forEach { i ->
                    sqlite.execSQL(i.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            for (q in db["setupQueries"]!!.jsonArray) sqlite.execSQL(q.jsonPrimitive.content)
            sqlite.execSQL(
                "INSERT INTO loudness_measurements (songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, " +
                    "integratedLufs, truePeakDbtp, measuredAtMs, provenance, reverifyPending) VALUES " +
                    "(42, 't|a|7000', 24, 96000, 'audio/flac', 123456, -13.5, -0.75, 1794268800001, 'SCANNED', 0)",
            )
            sqlite.version = 40
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `a v40 database migrates to v41 with its loudness row intact and the new columns NULL`() = runBlocking {
        buildV40()
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, dbFile.absolutePath)
            // The production schema is v42 (Rite of the Kept Witness — G1), so Room needs the
            // 41 -> 42 hop as well to open the database; the 40 -> 41 proof is unchanged.
            .addMigrations(AppDatabase.MIGRATION_40_41, AppDatabase.MIGRATION_41_42, AppDatabase.MIGRATION_42_43)
            .allowMainThreadQueries()
            .build()
        try {
            val row = db.loudnessMeasurementDao().findBySongId(42L)!!
            assertEquals("t|a|7000", row.fingerprint)
            assertEquals(24, row.bitDepth)
            assertEquals(96_000, row.sampleRate)
            assertEquals(123_456L, row.fileSize)
            assertEquals(-13.5, row.integratedLufs, 0.0)
            assertEquals(-0.75, row.truePeakDbtp, 0.0)
            assertEquals(1_794_268_800_001L, row.measuredAtMs)
            assertEquals(LoudnessProvenance.SCANNED, row.provenance)
            assertTrue(row.lacksLowBandScalars())
            assertEquals(null, row.lowBandLevelDb)
            assertEquals(null, row.lowCornerHz)
            assertEquals(null, row.sourceEnvelopePeakDbtp)
            assertEquals(null, row.shelfLowCross)
            assertEquals(null, row.shelfLowPower)
            assertEquals(null, row.shelfLoudnessCross)
            assertEquals(null, row.shelfLoudnessPower)
            assertEquals(null, row.emptyBand40Db)
            assertEquals(null, row.emptyBand50Db)
            assertEquals(null, row.emptyBand63Db)
            assertEquals(null, row.emptyBand80Db)
            assertEquals(null, row.synthBand40Db)
            assertEquals(null, row.synthBand50Db)
            assertEquals(null, row.synthBand63Db)
            assertEquals(null, row.synthBand80Db)
            assertEquals(null, row.shapingPeakDbtp)
            assertEquals(null, row.bandReferenceDb)
            assertEquals(null, row.shapingLoudnessCross)
            assertEquals(null, row.shapingShelfLoudnessCross)
            assertEquals(null, row.shapingLoudnessPower)
            assertEquals(null, row.scanSampleRateHz)
            assertEquals(null, row.upperPeakDbtp)
            assertEquals(null, row.upperLoudnessCross)
            assertEquals(null, row.upperShelfLoudnessCross)
            assertEquals(null, row.upperShapingLoudnessCross)
            assertEquals(null, row.upperLoudnessPower)
            assertEquals(43, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a fresh v41 database round-trips all twenty-seven scalars`() = runBlocking {
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, dbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        try {
            val written = LoudnessMeasurementEntity(
                songId = 7L, fingerprint = "t|a|1", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
                fileSize = 9L, integratedLufs = -11.0, truePeakDbtp = -0.5, measuredAtMs = 1L,
                provenance = LoudnessProvenance.SCANNED,
                lowBandLevelDb = -3.25, lowCornerHz = 63.0, lowPeakDbtp = -7.5, sourceEnvelopePeakDbtp = -12.0,
                shelfLowCross = 0.875, shelfLowPower = 0.8125, shelfLoudnessCross = 0.25, shelfLoudnessPower = 0.1875,
                emptyBand40Db = -9.5, emptyBand50Db = -1.25, emptyBand63Db = 2.5, emptyBand80Db = 0.75,
                synthBand40Db = -16.25, synthBand50Db = 1.5, synthBand63Db = null, synthBand80Db = null,
                shapingPeakDbtp = 4.125,
                bandReferenceDb = -22.5, shapingLoudnessCross = 0.015625, shapingShelfLoudnessCross = 0.0078125,
                shapingLoudnessPower = 0.00390625, scanSampleRateHz = 96_000,
                upperPeakDbtp = -10.5, upperLoudnessCross = 0.5, upperShelfLoudnessCross = -0.125,
                upperShapingLoudnessCross = -0.0625, upperLoudnessPower = 0.4375,
            )
            db.loudnessMeasurementDao().upsert(written)
            assertEquals(written, db.loudnessMeasurementDao().findBySongId(7L))
        } finally {
            db.close()
        }
    }
}
