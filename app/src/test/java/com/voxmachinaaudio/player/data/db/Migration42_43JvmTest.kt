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
 * Schema 42 to 43 on the JVM. A database built from `schemas/42.json`'s own DDL, holding one song, one measured
 * loudness row and one row in each protected table, is opened by Room with [AppDatabase.MIGRATION_42_43] only, so
 * Room runs the migration and validates every table against the v43 entities.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Migration42_43JvmTest {

    private lateinit var dbFile: File

    @Before
    fun setUp() {
        dbFile = RuntimeEnvironment.getApplication().getDatabasePath("migration_42_43_jvm.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
    }

    @After
    fun tearDown() {
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
    }

    private fun schema42(): File =
        listOf("schemas", "app/schemas").map { File(it, "com.voxmachinaaudio.player.data.db.AppDatabase/42.json") }
            .first { it.exists() }

    private fun buildV42() {
        val db = Json.parseToJsonElement(schema42().readText()).jsonObject["database"]!!.jsonObject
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
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, artResolved, " +
                    "canonicalLocation, dateAdded, bitDepth, sampleRate, dateModified, mimeType, albumArtist, " +
                    "lastEnrichedDateModified, fileName, sourceType, genre, composer, compilation, bpm, initialKey, " +
                    "albumMbid, albumMedia, albumVersion, albumCatalogNumber, albumBarcode, recordLabel, " +
                    "enrichmentWriteBackGeneration, isrc, releaseDate, style, country, producer, engineer, mixer) VALUES " +
                    "(7, 'T', 'A', 'Al', 70, 200000, 'content://media/external/audio/media/7', 1, " +
                    "'/storage/emulated/0/Music', 100, 16, 44100, 5000, 'audio/flac', 'AA', " +
                    "5000, 't.flac', 0, 'g', 'c', 0, 120, '8A', " +
                    "'mb', 'CD', 'v', 'cat', 'bar', 'lab', " +
                    "0, 'isrc', '2001', 's', 'UK', 'p', 'e', 'm')",
            )
            sqlite.execSQL(
                "INSERT INTO loudness_measurements (songId, fingerprint, bitDepth, sampleRate, mimeType, fileSize, " +
                    "integratedLufs, truePeakDbtp, measuredAtMs, provenance, reverifyPending, lowPeakDbtp, shapingPeakDbtp) " +
                    "VALUES (7, 't|a|200000', 16, 44100, 'audio/flac', 123456, -13.5, -0.75, 1793318400000, 'SCANNED', 0, -9.5, 2.5)",
            )
            sqlite.execSQL("INSERT INTO user_dedup_overrides (fingerprint, canonicalSongId) VALUES ('t|a|200000', 7)")
            sqlite.execSQL("INSERT INTO song_split_override (songId) VALUES (7)")
            sqlite.version = 42
        } finally {
            sqlite.close()
        }
    }

    /**
     * TA1: opens a v42 file through Room with MIGRATION_42_43 only; reads the loudness row on a raw cursor, the
     *   tempo lane query and its count, the song and the two protected tables.
     * TA2: updating the app keeps every measurement, user choice and library row, and the measured track is
     *   then measured once more for tempo.
     * TA3: local contract: one nullable column, NULL meaning never tried; Room validates the v43 schema.
     */
    @Test
    fun `a v42 database migrates to v43 with a NULL tempo column and its data intact`() = runBlocking {
        buildV42()
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_42_43)
            .allowMainThreadQueries()
            .build()
        try {
            db.openHelper.readableDatabase.query(
                "SELECT tempoGrid, integratedLufs, truePeakDbtp, " +
                    "lowPeakDbtp, fileSize, provenance FROM loudness_measurements WHERE songId = 7",
            ).use { c ->
                assertTrue("the measured row survives", c.moveToFirst())
                assertTrue("tempoGrid is NULL", c.isNull(0))
                assertEquals(-13.5, c.getDouble(1), 0.0)
                assertEquals(-0.75, c.getDouble(2), 0.0)
                assertEquals(-9.5, c.getDouble(3), 0.0)
                assertEquals(123456L, c.getLong(4))
                assertEquals("SCANNED", c.getString(5))
            }
            assertTrue(db.loudnessMeasurementDao().findBySongId(7L)!!.lacksTempo())
            assertEquals(listOf(7L), db.songDao().tempoUnmeasuredCandidates().map { it.id })
            assertEquals(1, db.songDao().countTempoUnmeasured())
            assertEquals("T", db.songDao().findSongById(7L)!!.title)
            db.openHelper.readableDatabase.query("SELECT canonicalSongId FROM user_dedup_overrides").use { c ->
                assertTrue("user_dedup_overrides row survives", c.moveToFirst())
                assertEquals(7L, c.getLong(0))
            }
            db.openHelper.readableDatabase.query("SELECT songId FROM song_split_override").use { c ->
                assertTrue("song_split_override row survives", c.moveToFirst())
                assertEquals(7L, c.getLong(0))
            }
            assertEquals(43, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }
}
