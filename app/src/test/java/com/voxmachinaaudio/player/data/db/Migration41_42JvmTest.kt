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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Schema 41 → 42 on the JVM (Rite of the Kept Witness — G1, ruling F1 "Bump now"). A database built
 * from `schemas/41.json`'s own DDL, holding one enriched `songs` row and one row in each protected
 * table (`user_dedup_overrides`, `song_split_override`), is opened by Room at v42 with
 * [AppDatabase.MIGRATION_41_42] only. Room runs the migration and validates every table against the
 * v42 entities (a missing or mistyped column throws). Then:
 *  - the row reads back with every stored value unchanged (bitDepth included: invariant I1), its new
 *    `codec` NULL, and its Patient Witness sentinel reset to NULL;
 *  - the row is therefore a Patient Witness candidate again, and only through the reset (its tag
 *    axes are all filled; only `codec IS NULL` admits it);
 *  - the protected rows survive.
 *
 * TA1: the migration's column against the v42 entities, the reset, a v41 row's survival, the
 * protected tables. TA2: a migration that misses the column fails Room's open; one that skips the
 * reset leaves every existing row unread for its codec (the candidate assertion goes red). TA3:
 * exact equality of every stored value.
 *
 * Room opens at the current version, so the later rungs run after the one under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Migration41_42JvmTest {

    private lateinit var dbFile: File

    @Before
    fun setUp() {
        dbFile = RuntimeEnvironment.getApplication().getDatabasePath("migration_41_42_jvm.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
    }

    @After
    fun tearDown() {
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
    }

    private fun schema41(): File =
        listOf("schemas", "app/schemas").map { File(it, "com.voxmachinaaudio.player.data.db.AppDatabase/41.json") }
            .first { it.exists() }

    private fun buildV41() {
        val db = Json.parseToJsonElement(schema41().readText()).jsonObject["database"]!!.jsonObject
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
            // One fully enriched AAC row: every tag axis filled, sentinel == dateModified, and the
            // fake MediaStore depth (16) a lossy file carries.
            sqlite.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, artResolved, " +
                    "canonicalLocation, dateAdded, bitDepth, sampleRate, dateModified, mimeType, albumArtist, " +
                    "lastEnrichedDateModified, fileName, sourceType, genre, composer, compilation, bpm, initialKey, " +
                    "albumMbid, albumMedia, albumVersion, albumCatalogNumber, albumBarcode, recordLabel, " +
                    "enrichmentWriteBackGeneration, isrc, releaseDate, style, country, producer, engineer, mixer) VALUES " +
                    "(7, 'T', 'A', 'Al', 70, 200000, 'content://media/external/audio/media/7', 1, " +
                    "'/storage/emulated/0/Music', 100, 16, 44100, 5000, 'audio/mp4', 'AA', " +
                    "5000, 't.m4a', 0, 'g', 'c', 0, 120, '8A', " +
                    "'mb', 'CD', 'v', 'cat', 'bar', 'lab', " +
                    "0, 'isrc', '2001', 's', 'UK', 'p', 'e', 'm')",
            )
            sqlite.execSQL("INSERT INTO user_dedup_overrides (fingerprint, canonicalSongId) VALUES ('t|a|200000', 7)")
            sqlite.execSQL("INSERT INTO song_split_override (songId) VALUES (7)")
            sqlite.version = 41
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `a v41 database migrates to v42 adding a NULL codec and resetting the sentinel, all else intact`() = runBlocking {
        buildV41()
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_41_42, AppDatabase.MIGRATION_42_43)
            .allowMainThreadQueries()
            .build()
        try {
            val row = db.songDao().findSongById(7L)!!
            assertNull("the new column reads NULL on a migrated row", row.codec)
            assertNull("the Patient Witness sentinel is reset", row.lastEnrichedDateModified)
            assertEquals("I1: stored depth untouched", 16, row.bitDepth)
            assertEquals(44_100, row.sampleRate)
            assertEquals("audio/mp4", row.mimeType)
            assertEquals(5_000L, row.dateModified)
            assertEquals("AA", row.albumArtist)
            assertEquals("g", row.genre)
            assertEquals("m", row.mixer)

            val candidates = db.songDao().tagEnrichmentCandidates()
            assertEquals("the reset row is read once for its codec", listOf(7L), candidates.map { it.id })
            assertNull(candidates.single().codec)

            db.openHelper.readableDatabase.query("SELECT canonicalSongId FROM user_dedup_overrides WHERE fingerprint = 't|a|200000'").use { c ->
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
