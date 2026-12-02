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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [NetworkTrackWitnessDao.upsertWitness] AN-4 evidence-never-degrades-on-
 * absence coverage — Rite of the Abiding Name, Gate B ("The Three
 * Witnesses"), cure W-B2 (5-seat Veritas P1 finding). Drives the interface's
 * own default `@Transaction` method through [FakeNetworkTrackWitnessDao]
 * directly — no library-source fixture needed, this is the DAO's own merge
 * law, independent of either lane's wire shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTrackWitnessDaoMergeTest {

    private lateinit var dao: FakeNetworkTrackWitnessDao
    private val serverId = "merge-server"
    private val nativeId = "song-1"

    @Before
    fun setUp() {
        dao = FakeNetworkTrackWitnessDao()
    }

    @Test
    fun `thin re-browse after MBID_ANCHORED stamp keeps tier AND keeps mbid`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = "11111111-2222-3333-4444-555555555555",
            locatorPath = "Mechanicum/Litanies/05 Binary Psalm.flac",
            locatorBasename = "05 Binary Psalm.flac",
            atMs = 1_000L,
        )

        // A transient thin re-browse: server momentarily omits Album/mbid.
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = null,
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 2_000L,
        )

        val row = dao.byServerAndNativeId(serverId, nativeId)
        assertNotNull(row)
        assertEquals(WitnessTier.MBID_ANCHORED, row!!.witnessTier)
        assertEquals("11111111-2222-3333-4444-555555555555", row.mbid)
        assertEquals("Litanies", row.album) // held from the first stamp, not demoted to null
        // Rite of the Steadied Tongue ST-I4 -- the merge above resolves to a
        // row byte-identical to what the first stamp already held (the thin
        // re-browse's nulls all fall back to existing evidence, no genuine
        // delta), and the row is neither ghosted nor orphaned -- Shape 2's
        // idempotent-write elision (NetworkTrackWitnessDao.upsertWitness KDoc)
        // now skips the write entirely, so lastWitnessedAtMs stays at the
        // FIRST stamp, not the thin re-browse's.
        assertEquals(1_000L, row.lastWitnessedAtMs)
    }

    @Test
    fun `genuine promotion still works -- SERVER_METADATA row later observed with mbid promotes to MBID_ANCHORED`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        assertEquals(WitnessTier.SERVER_METADATA, dao.byServerAndNativeId(serverId, nativeId)!!.witnessTier)

        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = "11111111-2222-3333-4444-555555555555",
            locatorPath = null,
            locatorBasename = null,
            atMs = 2_000L,
        )

        val row = dao.byServerAndNativeId(serverId, nativeId)
        assertEquals(WitnessTier.MBID_ANCHORED, row!!.witnessTier)
        assertEquals("11111111-2222-3333-4444-555555555555", row.mbid)
    }

    @Test
    fun `genuine retag with a DIFFERENT non-null value overwrites`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )

        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies (Remastered)",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 2_000L,
        )

        assertEquals("Litanies (Remastered)", dao.byServerAndNativeId(serverId, nativeId)!!.album)
    }

    @Test
    fun `Rite of the Steadied Tongue ST-I4 -- byte-identical re-browse of a live, non-ghosted row is elided -- lastWitnessedAtMs NOT bumped`() = runTest {
        // Superseded assertion (was "re-browse still refreshes lastWitnessedAtMs
        // and clears orphanedSinceMs") -- this scenario's second call carries
        // all-null incoming evidence, which the merge law falls back to the
        // FIRST call's values verbatim (no genuine delta), and the row was
        // already ghost=false/orphanedSinceMs=null after the first call. Under
        // Shape 2's idempotent-write elision (NetworkTrackWitnessDao.upsertWitness
        // KDoc "Idempotent-write elision") this is now a byte-identical no-op:
        // the write is skipped entirely, so lastWitnessedAtMs stays at the
        // FIRST call's stamp, not the second's.
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )

        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = null,
            album = null,
            title = null,
            trackNumber = null,
            durationSec = null,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 5_000L,
        )

        val row = dao.byServerAndNativeId(serverId, nativeId)
        assertEquals(
            "byte-identical no-op re-browse must be elided -- lastWitnessedAtMs stays at the FIRST stamp",
            1_000L,
            row!!.lastWitnessedAtMs,
        )
        assertNull(row.orphanedSinceMs)
        assertTrue(!row.ghost)
    }

    @Test
    fun `ST-I4 -- re-browse with a genuine evidence delta still bumps lastWitnessedAtMs (write not elided)`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )

        // A genuine retag -- album changes to a non-null different value.
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies (Remastered)",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 5_000L,
        )

        val row = dao.byServerAndNativeId(serverId, nativeId)
        assertEquals("an evidence delta must NOT be elided", 5_000L, row!!.lastWitnessedAtMs)
        assertEquals("Litanies (Remastered)", row.album)
    }

    @Test
    fun `ST-I4 -- re-browse of a GHOSTED row bumps lastWitnessedAtMs and clears ghost even with byte-identical evidence`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        val rowId = dao.byServerAndNativeId(serverId, nativeId)!!.rowId
        dao.setOrphanedSinceIfUnset(rowId, 500L)
        dao.setGhost(rowId, 500L)
        assertTrue("precondition -- row must be ghosted before the re-browse", dao.byRowId(rowId)!!.ghost)

        // Live re-observation, byte-identical evidence to what the row already
        // held -- must still clear ghost and bump lastWitnessedAtMs (AN-3 live-
        // row-clears-the-clock; ST-I4's own HARD constraint).
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 9_000L,
        )

        val row = dao.byRowId(rowId)!!
        assertTrue("a ghosted row's write must NEVER be elided", !row.ghost)
        assertNull(row.orphanedSinceMs)
        assertEquals(9_000L, row.lastWitnessedAtMs)
    }

    @Test
    fun `ST-I4 -- re-browse of an ORPHANED (not yet ghosted) row bumps lastWitnessedAtMs and clears orphanedSinceMs even with byte-identical evidence`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        val rowId = dao.byServerAndNativeId(serverId, nativeId)!!.rowId
        dao.setOrphanedSinceIfUnset(rowId, 500L)
        assertNotNull("precondition -- row must be orphaned before the re-browse", dao.byRowId(rowId)!!.orphanedSinceMs)

        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 9_000L,
        )

        val row = dao.byRowId(rowId)!!
        assertNull("an orphaned row's grace clock must ALWAYS clear on a live write, never elided", row.orphanedSinceMs)
        assertEquals(9_000L, row.lastWitnessedAtMs)
    }

    @Test
    fun `ST-I4 -- byte-identical elision does not fire the touchExisting write primitive`() = runTest {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 1_000L,
        )
        val touchCallsAfterFirstStamp = dao.touchCalls.size

        // Byte-identical re-browse.
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Mechanicum",
            album = "Litanies",
            title = "Binary Psalm",
            trackNumber = 5,
            durationSec = 300,
            mbid = null,
            locatorPath = null,
            locatorBasename = null,
            atMs = 2_000L,
        )

        assertEquals(
            "a byte-identical no-op re-browse must never reach touchExisting -- the write itself is elided",
            touchCallsAfterFirstStamp,
            dao.touchCalls.size,
        )
    }
}
