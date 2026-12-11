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

package com.voxmachinaaudio.player.data.db.sanctum

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The `sanctum_events` list reads ([SanctumArchiveDao.selectAllEvents], [SanctumEventDao.selectAllSessions],
 * [SanctumEventDao.selectAllFidelityRows]) through their public names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SanctumEventsPagedReadTest : PagedReadTestBase() {

    private fun event(i: Int, axis: String, value: String) = SanctumEventEntity(
        // Distinct start stamps of mixed sign, inserted out of order.
        startTs = mixedIds[(i * 7) % 450] / 4,
        endTs = 5L,
        dayKey = "d",
        axis = axis,
        value = value,
        intValue = i.toLong(),
        localHour = 1,
    )

    private suspend fun seed() {
        val dao = db.sanctumEventDao()
        // Index i maps to a distinct start stamp: 7 is coprime with 450.
        dao.insertAll((0 until 450).map { event(it, "session", "whole_track") })
        dao.insertAll((0 until 450).map { event(it, "fidelity", "tier${it % 5}") })
        dao.insertAll((0 until 450).map { event(it, "laurel_conferred", "laurel$it") })
        dao.insertAll((0 until 100).map { event(it, "session", "partial_track") })
        dao.insertAll((0 until 60).map { event(it, "dac_laurel_conferred", "dac$it") })
    }

    private fun starts(sql: String) = longs(sql)

    @Test
    fun `selectAllEvents returns every row exactly once`() = runBlocking {
        seed()
        val archive = db.sanctumArchiveDao()
        val all = archive.selectAllEvents()
        assertEquals(1510, all.size)
        assertEquals(longs("SELECT id FROM sanctum_events").sorted(), all.map { it.id }.sorted())
        assertEquals(all.size, all.map { it.id }.toSet().size)

        exec("DELETE FROM sanctum_events WHERE id % 4 = 0")
        exec("UPDATE sanctum_events SET dayKey = 'upd' WHERE id % 3 = 0")
        val live = archive.selectAllEvents()
        assertEquals(longs("SELECT id FROM sanctum_events").sorted(), live.map { it.id }.sorted())
        assertEquals(
            longs("SELECT id FROM sanctum_events WHERE dayKey = 'upd'").sorted(),
            live.filter { it.dayKey == "upd" }.map { it.id }.sorted(),
        )
    }

    @Test
    fun `selectAllSessions and selectAllFidelityRows return their axis in start order`() = runBlocking {
        seed()
        val dao = db.sanctumEventDao()
        fun check() {
            val sessions = runBlocking { dao.selectAllSessions() }
            assertEquals(
                starts("SELECT startTs FROM sanctum_events WHERE axis = 'session' AND value = 'whole_track' ORDER BY startTs ASC"),
                sessions.map { it.startTs },
            )
            val fidelity = runBlocking { dao.selectAllFidelityRows() }
            assertEquals(
                starts("SELECT startTs FROM sanctum_events WHERE axis = 'fidelity' ORDER BY startTs ASC"),
                fidelity.map { it.startTs },
            )
            assertEquals(
                strings("SELECT value FROM sanctum_events WHERE axis = 'fidelity' ORDER BY startTs ASC"),
                fidelity.map { it.value },
            )
        }
        check()
        assertEquals(450, dao.selectAllSessions().size)
        assertEquals(450, dao.selectAllFidelityRows().size)
        exec("DELETE FROM sanctum_events WHERE id % 5 = 0")
        check()
        exec("UPDATE sanctum_events SET value = 'part' WHERE id % 7 = 0 AND axis = 'session'")
        check()
    }

    /** [n] rows of one axis and value: distinct start stamps, none of them equal to a seeded one. */
    private fun bulk(axis: String, value: String, n: Int, startBase: Long) = exec(
        "INSERT INTO sanctum_events (startTs, endTs, dayKey, axis, value, intValue, localHour) " +
            "WITH RECURSIVE c(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < $n) " +
            "SELECT $startBase + n * 13, 5, 'd', '$axis', '$value', n, 1 FROM c",
    )

    @Test
    fun `reads over more than a narrow page cross every page boundary`() = runBlocking {
        bulk("session", "whole_track", 5300, 1_000_000_000L)
        bulk("fidelity", "tier1", 5300, -5_000_000_000L)
        bulk("laurel_conferred", "laurel_bulk", 2600, 7_000_000_000L)
        val dao = db.sanctumEventDao()
        val archive = db.sanctumArchiveDao()

        val all = pagedRead("sanctum_events") { archive.selectAllEvents() }
        assertEquals(13_200, all.size)
        assertEquals(longs("SELECT id FROM sanctum_events").sorted(), all.map { it.id }.sorted())
        assertEquals(all.size, all.map { it.id }.toSet().size)

        val sessions = pagedRead("sanctum_events") { dao.selectAllSessions() }
        assertEquals(
            longs("SELECT startTs FROM sanctum_events WHERE axis = 'session' AND value = 'whole_track' ORDER BY startTs ASC"),
            sessions.map { it.startTs },
        )
        val fidelity = pagedRead("sanctum_events") { dao.selectAllFidelityRows() }
        assertEquals(
            longs("SELECT startTs FROM sanctum_events WHERE axis = 'fidelity' ORDER BY startTs ASC"),
            fidelity.map { it.startTs },
        )

        exec("DELETE FROM sanctum_events WHERE id % 3 = 0")
        exec("UPDATE sanctum_events SET dayKey = 'upd' WHERE id % 5 = 0")
        assertEquals(longs("SELECT id FROM sanctum_events").sorted(), archive.selectAllEvents().map { it.id }.sorted())
        assertEquals(
            longs("SELECT startTs FROM sanctum_events WHERE axis = 'session' AND value = 'whole_track' ORDER BY startTs ASC"),
            dao.selectAllSessions().map { it.startTs },
        )
        assertEquals(
            longs("SELECT startTs FROM sanctum_events WHERE axis = 'fidelity' ORDER BY startTs ASC"),
            dao.selectAllFidelityRows().map { it.startTs },
        )
    }
}
