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

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [NetworkTrackWitnessDao.allForServer] against a real database, across page boundaries of its primary key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkTrackWitnessDaoPagedReadTest : PagedReadTestBase() {

    private fun row(rowId: Long, serverId: String) = NetworkTrackWitnessEntity(
        rowId = rowId,
        serverId = serverId,
        lane = ServerLane.SUBSONIC,
        nativeId = "n$rowId",
        artist = "ar",
        album = "al",
        title = "t$rowId",
        trackNumber = 1,
        durationSec = 100,
        mbid = null,
        locatorPath = "p/$rowId",
        locatorBasename = "b$rowId",
        witnessTier = WitnessTier.LOCATOR_ONLY,
        lastWitnessedAtMs = 1L,
    )

    /** Mixed-sign explicit keys (the integer primary key takes any 64-bit value); every third row belongs to another server. */
    private suspend fun seed() {
        val dao = db.networkTrackWitnessDao()
        mixedIds.forEachIndexed { n, id -> dao.insertIfAbsent(row(id, if (n % 3 == 0) "other" else "srv")) }
    }

    private fun directIds(server: String) =
        longs("SELECT rowId FROM network_track_witness WHERE serverId = '$server' ORDER BY rowId")

    @Test
    fun `allForServer equals the server rows in key order across pages and excludes other servers`() = runBlocking {
        seed()
        val dao = db.networkTrackWitnessDao()
        val got = pagedRead("network_track_witness") { dao.allForServer("srv") }
        assertTrue("seed must span more than one page", got.size > 200)
        assertEquals(directIds("srv"), got.map { it.rowId })
        assertTrue(got.all { it.serverId == "srv" })
        assertTrue("negative and positive keys are both read", got.any { it.rowId < 0 } && got.any { it.rowId > 0 })
        assertEquals(directIds("other"), dao.allForServer("other").map { it.rowId })
        assertTrue(dao.allForServer("absent").isEmpty())
        // Whole rows, not just keys.
        assertEquals(row(got.first().rowId, "srv"), got.first())
    }

    @Test
    fun `allForServer matches the live table after deletes and updates`() = runBlocking {
        seed()
        val dao = db.networkTrackWitnessDao()
        assertEquals(directIds("srv"), dao.allForServer("srv").map { it.rowId })
        exec("DELETE FROM network_track_witness WHERE rowId IN (${every(4).joinToString(",")})")
        exec("UPDATE network_track_witness SET serverId = 'moved' WHERE rowId IN (${every(5).joinToString(",")})")
        exec("UPDATE network_track_witness SET title = 'changed' WHERE rowId IN (${every(3).joinToString(",")})")
        for (server in listOf("srv", "other", "moved")) {
            val live = dao.allForServer(server)
            assertEquals(directIds(server), live.map { it.rowId })
            assertEquals(longs("SELECT rowId FROM network_track_witness WHERE serverId = '$server' AND title = 'changed' ORDER BY rowId"),
                live.filter { it.title == "changed" }.map { it.rowId })
        }
    }
}
