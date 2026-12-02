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

package com.voxmachinaaudio.player.audio.scrobble.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Runtime migration test for [ScrobbleDatabase.MIGRATION_1_2] — Rite of the
 * First Tongue Gate A, R-G1-6 (`memory/proposed/
 * campaign_rite_of_the_first_tongue.md` §2).
 *
 * **Chosen approach and why (Gate A brief §3):** [ScrobbleDatabase] carries
 * `exportSchema = false` by original design (its own class KDoc: destructive
 * fallback was judged an acceptable loss for this queue) — no schema JSON
 * exists under `app/schemas/`, so `androidx.room.testing.MigrationTestHelper`
 * (the pattern [com.voxmachinaaudio.player.data.db.AppDatabase]'s own
 * sealed migration chain would use) has nothing to load. Rather than a
 * text-matching "source-structural" assertion on [MIGRATION_1_2]'s SQL
 * strings, this test exercises the REAL migration through Room itself: it
 * builds a genuine v1 database via a shadow [ScrobbleDatabaseV1] (same table
 * name, same v1 column set — Room-generated, not hand-rolled SQL, so the
 * schema Room validates the post-migration table against is authentic), then
 * reopens the SAME file as the real [ScrobbleDatabase] with [ScrobbleDatabase.MIGRATION_1_2]
 * registered. Room's own migration validator runs — if [MIGRATION_1_2]'s
 * `ALTER TABLE` statements didn't produce a schema matching
 * [PendingScrobbleEntity] exactly, this test would throw
 * `IllegalStateException` on the second `.build()`/first query, not merely
 * fail an assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScrobbleDatabaseMigrationTest {

    private lateinit var dbFile: File

    @Before
    fun setUp() {
        dbFile = RuntimeEnvironment.getApplication().getDatabasePath("scrobble_migration_test.db")
        dbFile.delete()
    }

    @After
    fun tearDown() {
        dbFile.delete()
    }

    @Test
    fun `MIGRATION_1_2 declares the 1 to 2 hop`() {
        assertEquals(1, ScrobbleDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, ScrobbleDatabase.MIGRATION_1_2.endVersion)
    }

    @Test
    fun `MIGRATION_1_2 preserves pre-existing rows and adds nullable columns`() = runBlocking {
        val v1 = Room.databaseBuilder(
            RuntimeEnvironment.getApplication(),
            ScrobbleDatabaseV1::class.java,
            dbFile.absolutePath,
        )
            .allowMainThreadQueries()
            .build()

        v1.scrobbleDaoV1().insert(
            PendingScrobbleEntityV1(
                serviceId = "lastfm",
                artist = "Artist",
                trackTitle = "Track",
                album = "Album",
                albumArtist = null,
                durationMs = 200_000L,
                trackNumber = 3,
                mbid = "mbid-1",
                timestampMs = 1_700_000_000_000L,
            )
        )
        v1.close()

        // Reopen the SAME file as the real v2 ScrobbleDatabase, with the real
        // MIGRATION_1_2 registered — mirrors ScrobbleDatabase.getInstance's
        // .addMigrations(MIGRATION_1_2) wiring.
        val v2 = Room.databaseBuilder(
            RuntimeEnvironment.getApplication(),
            ScrobbleDatabase::class.java,
            dbFile.absolutePath,
        )
            .addMigrations(ScrobbleDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()

        val rows = v2.scrobbleDao().getAll()
        assertEquals("Pre-existing row must survive the migration (no data loss)", 1, rows.size)
        val row = rows[0]
        assertEquals("lastfm", row.serviceId)
        assertEquals("Artist", row.artist)
        assertEquals("Track", row.trackTitle)
        assertEquals("Album", row.album)
        assertEquals(200_000L, row.durationMs)
        assertEquals(3, row.trackNumber)
        assertEquals("mbid-1", row.mbid)
        assertEquals(1_700_000_000_000L, row.timestampMs)
        assertNull("New nullable column reads NULL for a pre-existing row", row.nativeSongId)
        assertNull("New nullable column reads NULL for a pre-existing row", row.deadLetteredAtMs)
        assertNull(
            "Gate C cure wave Cure 4 column also reads NULL for a pre-existing row",
            row.sourceServerId,
        )

        v2.close()
    }
}

// -------------------------------------------------------------------------
// v1 shadow schema — test-only. Mirrors PendingScrobbleEntity/ScrobbleDao/
// ScrobbleDatabase exactly as they stood before this campaign's nativeSongId/
// deadLetteredAtMs columns, so Room (not hand-written SQL) produces the v1
// database Room itself will accept as a legitimate migration source.
// -------------------------------------------------------------------------

@Entity(tableName = "pending_scrobbles")
internal data class PendingScrobbleEntityV1(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val serviceId: String,
    val artist: String,
    val trackTitle: String,
    val album: String?,
    val albumArtist: String?,
    val durationMs: Long,
    val trackNumber: Int?,
    val mbid: String?,
    val timestampMs: Long,
    val retryCount: Int = 0,
)

@Dao
internal interface ScrobbleDaoV1 {
    @Insert
    suspend fun insert(entry: PendingScrobbleEntityV1)
}

@Database(entities = [PendingScrobbleEntityV1::class], version = 1, exportSchema = false)
internal abstract class ScrobbleDatabaseV1 : RoomDatabase() {
    abstract fun scrobbleDaoV1(): ScrobbleDaoV1
}
