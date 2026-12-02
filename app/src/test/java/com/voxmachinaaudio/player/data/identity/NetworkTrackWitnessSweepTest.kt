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

package com.voxmachinaaudio.player.data.identity

import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.db.WitnessTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [NetworkTrackWitnessSweep] — Rite of the Abiding Name, G3 Gate C Leg 3.
 * `memory/proposed/campaign_rite_of_the_abiding_name.md` §4 Gate C, §5 AN-3.
 *
 * Mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]'s
 * own grace-clock test shape (Antecessor-cited precedent) at the unit grain:
 * clock-on-first-miss, never-restart-the-clock, ghost-not-delete past grace.
 */
class NetworkTrackWitnessSweepTest {

    private lateinit var dao: FakeNetworkTrackWitnessDao
    private var clockMs = 1_000_000L

    @Before
    fun setUp() {
        dao = FakeNetworkTrackWitnessDao()
        clockMs = 1_000_000L
        // W-C2 -- inFlight moved to the companion (genuinely process-wide);
        // clear it between tests, mirroring every other process-wide
        // singleton's resetForTest() discipline in this codebase.
        NetworkTrackWitnessSweep.resetForTest()
    }

    private fun sweep(graceWindowMs: Long = 5_000L) =
        NetworkTrackWitnessSweep(dao, graceWindowMs = graceWindowMs, nowMs = { clockMs })

    private suspend fun seed(serverId: String, nativeId: String, atMs: Long = clockMs): Long {
        dao.upsertWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            nativeId = nativeId,
            artist = "Artist",
            album = "Album",
            title = "Title",
            trackNumber = 1,
            durationSec = 200,
            mbid = null,
            locatorPath = "music/track.flac",
            locatorBasename = "track.flac",
            atMs = atMs,
        )
        return dao.byServerAndNativeId(serverId, nativeId)!!.rowId
    }

    // -- markObservedAbsent -------------------------------------------------

    @Test
    fun `markObservedAbsent stamps the clock on first miss, does not ghost immediately`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep().markObservedAbsent("server-1", "native-1")

        val row = dao.byRowId(rowId)!!
        assertEquals(clockMs, row.orphanedSinceMs)
        assertFalse(row.ghost)
    }

    @Test
    fun `markObservedAbsent never restarts an already-set clock`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep().markObservedAbsent("server-1", "native-1")
        val firstClock = dao.byRowId(rowId)!!.orphanedSinceMs

        clockMs += 1_000L
        sweep().markObservedAbsent("server-1", "native-1")

        assertEquals("the ORIGINAL onset survives a repeated miss", firstClock, dao.byRowId(rowId)!!.orphanedSinceMs)
    }

    @Test
    fun `markObservedAbsent ghosts once the grace window elapses`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1") // clocks it
        clockMs += 6_000L
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1") // aged past grace

        val row = dao.byRowId(rowId)!!
        assertTrue("row must be ghosted, not deleted", row.ghost)
        assertNotNull("AN-3 -- ghosting never clears the row", dao.byRowId(rowId))
    }

    @Test
    fun `markObservedAbsent is a no-op for an unknown (serverId, nativeId) pair`() = runBlocking {
        sweep().markObservedAbsent("server-x", "no-such-id") // must not throw
    }

    @Test
    fun `markObservedAbsent skips an already-ghosted row`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 0L).markObservedAbsent("server-1", "native-1")
        assertTrue(dao.byRowId(rowId)!!.ghost)

        // A second call after ghosting must not throw or otherwise misbehave.
        sweep(graceWindowMs = 0L).markObservedAbsent("server-1", "native-1")
        assertTrue(dao.byRowId(rowId)!!.ghost)
    }

    // -- sweepAgedOrphans -----------------------------------------------------

    @Test
    fun `sweepAgedOrphans never stamps a fresh clock on a live row`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep().sweepAgedOrphans("server-1")

        val row = dao.byRowId(rowId)!!
        assertNull("a never-orphaned row must not be touched", row.orphanedSinceMs)
        assertFalse(row.ghost)
    }

    @Test
    fun `sweepAgedOrphans ghosts a row already clocked and aged past grace`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 10_000L

        sweep(graceWindowMs = 5_000L).sweepAgedOrphans("server-1")

        assertTrue(dao.byRowId(rowId)!!.ghost)
    }

    @Test
    fun `sweepAgedOrphans leaves an orphaned-but-not-yet-aged row untouched`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 1_000L // under the grace window

        sweep(graceWindowMs = 5_000L).sweepAgedOrphans("server-1")

        assertFalse(dao.byRowId(rowId)!!.ghost)
    }

    @Test
    fun `sweepAgedOrphans only touches rows for the named server`() = runBlocking {
        val rowIdA = seed("server-1", "native-1")
        val rowIdB = seed("server-2", "native-2")
        sweep(graceWindowMs = 0L).markObservedAbsent("server-1", "native-1")
        sweep(graceWindowMs = 0L).markObservedAbsent("server-2", "native-2")
        // Un-ghost server-2's row to isolate the assertion (markObservedAbsent
        // above already ghosted it at graceWindowMs=0 -- reseed instead).
        val freshRowId = seed("server-2", "native-3")

        sweep(graceWindowMs = 0L).sweepAgedOrphans("server-1")

        assertTrue(dao.byRowId(rowIdA)!!.ghost)
        assertFalse("server-2's untouched row must not be swept by a server-1 pass", dao.byRowId(freshRowId)!!.ghost)
    }

    // -- W-C1 -- setGhost TOCTOU guard ----------------------------------------

    /** Decorates [setGhost] to simulate a concurrent live browse-time
     *  [FakeNetworkTrackWitnessDao.upsertWitness] clearing the orphan clock
     *  in the window between a sweep's read and its ghost write — the exact
     *  race W-C1 closes. */
    private class RaceSimulatingDao(private val delegate: FakeNetworkTrackWitnessDao) : NetworkTrackWitnessDao by delegate {
        override suspend fun setGhost(rowId: Long, expectedOrphanedSinceMs: Long) {
            delegate.forceOrphanedSinceMs(rowId, null) // the concurrent clear
            delegate.setGhost(rowId, expectedOrphanedSinceMs)
        }
    }

    @Test
    fun `W-C1 -- markObservedAbsent -- a concurrent clear between read and write leaves the row live, not ghosted`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        val raceDao = RaceSimulatingDao(dao)
        NetworkTrackWitnessSweep(raceDao, graceWindowMs = 5_000L, nowMs = { clockMs })
            .markObservedAbsent("server-1", "native-1") // clocks it (setGhost not reached -- under grace)
        clockMs += 6_000L

        NetworkTrackWitnessSweep(raceDao, graceWindowMs = 5_000L, nowMs = { clockMs })
            .markObservedAbsent("server-1", "native-1") // aged past grace -- would ghost, but the race fires first

        val row = dao.byRowId(rowId)!!
        assertFalse("a row a concurrent browse just proved live must never be marked ghost", row.ghost)
    }

    @Test
    fun `W-C1 -- sweepAgedOrphans -- a concurrent clear between the snapshot read and the write leaves the row live`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 10_000L
        val raceDao = RaceSimulatingDao(dao)

        NetworkTrackWitnessSweep(raceDao, graceWindowMs = 5_000L, nowMs = { clockMs }).sweepAgedOrphans("server-1")

        assertFalse(
            "a row cleared between the sweep's own snapshot read and its per-row write must survive as live",
            dao.byRowId(rowId)!!.ghost,
        )
    }

    @Test
    fun `W-C1 -- the normal aged path (no race) still ghosts -- the guard only blocks a genuine mismatch`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 10_000L

        sweep(graceWindowMs = 5_000L).sweepAgedOrphans("server-1")

        assertTrue("an unraced, genuinely-aged row must still ghost", dao.byRowId(rowId)!!.ghost)
    }

    // -- W-C2 -- process-wide single-flight guard -----------------------------

    /** Suspends the first [allForServer] call until [gate] completes —
     *  simulates [sweepAgedOrphans] being mid-flight (holding the
     *  companion-object [NetworkTrackWitnessSweep] guard) so a SECOND,
     *  DIFFERENT [NetworkTrackWitnessSweep] instance's call for the SAME
     *  `serverId` can be proven to no-op against it. */
    private class GatedDao(private val delegate: FakeNetworkTrackWitnessDao, private val gate: CompletableDeferred<Unit>) :
        NetworkTrackWitnessDao by delegate {
        var allForServerCalls = 0
        override suspend fun allForServer(serverId: String): List<NetworkTrackWitnessEntity> {
            allForServerCalls++
            gate.await()
            return delegate.allForServer(serverId)
        }
    }

    @Test
    fun `W-C2 -- two DIFFERENT sweep instances for the same serverId single-flight via the process-wide guard`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 10_000L // aged past grace

        val gate = CompletableDeferred<Unit>()
        val gatedDao = GatedDao(dao, gate)
        val sweep1 = NetworkTrackWitnessSweep(gatedDao, graceWindowMs = 5_000L, nowMs = { clockMs })
        // A genuinely DIFFERENT instance (pre-W-C2, this would have carried
        // its OWN empty inFlight set and proceeded regardless) -- the real
        // (unwrapped) dao, same serverId.
        val sweep2 = NetworkTrackWitnessSweep(dao, graceWindowMs = 5_000L, nowMs = { clockMs })

        val job1 = launch { sweep1.sweepAgedOrphans("server-1") }
        yield() // let job1 reach and suspend inside allForServer, holding the guard

        sweep2.sweepAgedOrphans("server-1") // must no-op immediately -- guard already held

        assertFalse(
            "sweep2 must have no-op'd while sweep1 held the process-wide guard for this serverId",
            dao.byRowId(rowId)!!.ghost,
        )
        assertEquals("sweep2 must never even reach the DAO read", 1, gatedDao.allForServerCalls)

        gate.complete(Unit)
        job1.join()

        assertTrue("sweep1 must complete the ghost write once its own call proceeds", dao.byRowId(rowId)!!.ghost)
    }

    @Test
    fun `W-C2 -- resetForTest clears the process-wide guard between test cases`() = runBlocking {
        val rowId = seed("server-1", "native-1")
        sweep(graceWindowMs = 5_000L).markObservedAbsent("server-1", "native-1")
        clockMs += 10_000L

        // A prior (hypothetical) test's guard entry for "server-1" must not
        // survive into this one -- resetForTest already ran in @Before, so
        // this ordinary aged-path sweep must still succeed.
        sweep(graceWindowMs = 5_000L).sweepAgedOrphans("server-1")

        assertTrue(dao.byRowId(rowId)!!.ghost)
    }
}
