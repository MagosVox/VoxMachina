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

package com.voxmachinaaudio.player.data

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.ArtLivenessCandidate
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Behavioral proof for [LibrarySyncManager.sweepDeadArt] and the `.tmp`-age-threshold
 * carry on [LibrarySyncManager.reapOrphanArt] — Rite of the Unfading Ikon, Gate 2
 * ("The Liveness Sweep"). `memory/proposed/campaign_rite_of_the_unfading_ikon.md`
 * §12 Gate 2, remediating the Gate 2 Veritas [P0] "no tests for the Gate 2 mechanism"
 * finding (the previously-checked-in ~28 test-file diffs were only no-op DAO-interface
 * stubs, not behavioral coverage).
 *
 * Uses the plain-JVM `MinimalContext` idiom from [LibrarySyncManagerGate1Test] (real
 * `cacheDir` via a temp directory, stub `ContentResolver`) rather than Robolectric —
 * no [android.graphics.Bitmap] is involved in the sweep path, only [java.io.File] I/O
 * and a content-URI liveness probe. [FakeSongDao] extends [NoopSongDao] and overrides
 * only [SongDao.resolvedArtForLivenessSweep] / [SongDao.rearmArtForLivenessSweep] /
 * [SongDao.allIds] — the three seams the sweep and reaper actually touch.
 *
 * The DAO-level SQL projection (INV-2 both-null exclusion, INV-3 convergence-by-query)
 * is covered separately in `SongDaoLivenessSweepQueryTest` against a real in-memory
 * Room database; this file covers the sweep's own liveness-probe DECISION logic given
 * whatever the DAO returns.
 */
class LibrarySyncManagerLivenessSweepTest {

    private lateinit var tempDir: File
    private lateinit var artDir: File

    @Before
    fun setUp() {
        tempDir = createTempDir("liveness_sweep_test")
        artDir = File(tempDir, "art").also { it.mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // -------------------------------------------------------------------------
    // FakeSongDao — seeded liveness-sweep candidates + call recording.
    // -------------------------------------------------------------------------

    private class FakeSongDao(
        private val candidates: List<ArtLivenessCandidate> = emptyList(),
        private val knownIds: List<Long> = emptyList(),
    ) : NoopSongDao() {
        /** Every chunk passed to rearmArtForLivenessSweep, flattened, in call order. */
        val rearmedIds = mutableListOf<Long>()
        var rearmCallCount = 0

        override suspend fun allIds(): List<Long> = knownIds

        override suspend fun resolvedArtForLivenessSweep(): List<ArtLivenessCandidate> = candidates

        override suspend fun rearmArtForLivenessSweep(ids: List<Long>) {
            rearmCallCount++
            rearmedIds += ids
        }
    }

    /**
     * Test-only [LibrarySyncManager] subclass overriding [probeContentUriLive] — the
     * production seam is `internal open` specifically so a test can drive a "live URI"
     * case; `ContentResolver.openInputStream` is `final` in the Android stub jar and
     * cannot itself be subclass-overridden (verified: compilation fails with
     * "'openInputStream' in 'ContentResolver' is final and cannot be overridden").
     */
    private class ProbeControllableManager(
        ctx: Context?,
        dao: SongDao,
        upgradeStateStore: LibraryUpgradeStateStore,
        private val liveUris: Set<String>,
    ) : LibrarySyncManager(
        ctx = ctx,
        songDao = dao,
        upgradeStateStore = upgradeStateStore,
        sdkInt = Build.VERSION_CODES.TIRAMISU,
    ) {
        override fun probeContentUriLive(uriString: String): Boolean = uriString in liveUris
    }

    private fun makeContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val f = File(tempDir, "upgrade_state_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeManager(
        dao: FakeSongDao,
        liveUris: Set<String> = emptySet(),
    ): ProbeControllableManager = ProbeControllableManager(
        ctx = makeContext(),
        dao = dao,
        upgradeStateStore = makeUpgradeStateStore(),
        liveUris = liveUris,
    )

    // =========================================================================
    // Local cache-file liveness
    // =========================================================================

    @Test
    fun `resolved row whose local jpg is missing is re-armed`() = runTest {
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 1L, embeddedArtPath = "/cache/art/1.jpg", albumArtUri = null),
            ),
        )
        val manager = makeManager(dao)
        // No file written to artDir for id=1 — the {id}.jpg is missing.

        manager.sweepDeadArt()

        assertEquals("missing local file must be re-armed", listOf(1L), dao.rearmedIds)
    }

    @Test
    fun `resolved row whose local jpg is present and non-empty is NOT re-armed`() = runTest {
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 2L, embeddedArtPath = "/cache/art/2.jpg", albumArtUri = null),
            ),
        )
        File(artDir, "2.jpg").writeBytes(byteArrayOf(1, 2, 3))
        val manager = makeManager(dao)

        manager.sweepDeadArt()

        assertTrue("live local file must not be re-armed", dao.rearmedIds.isEmpty())
        assertEquals(0, dao.rearmCallCount)
    }

    @Test
    fun `resolved row whose local jpg is present but zero-length is re-armed (torn write)`() = runTest {
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 3L, embeddedArtPath = "/cache/art/3.jpg", albumArtUri = null),
            ),
        )
        File(artDir, "3.jpg").createNewFile() // present, zero-length
        val manager = makeManager(dao)

        manager.sweepDeadArt()

        assertEquals("zero-length file counts as dead", listOf(3L), dao.rearmedIds)
    }

    // =========================================================================
    // Genuinely-artless rows (INV-2)
    // =========================================================================

    @Test
    fun `sweep never re-arms a genuinely-artless row`() = runTest {
        // A real DAO excludes both-null rows from resolvedArtForLivenessSweep (proven at
        // the Room layer in SongDaoLivenessSweepQueryTest); this test proves the sweep
        // ITSELF never re-arms such a row even if the DAO seam were somehow to hand one
        // back (belt-and-suspenders on the `when` branch's `else -> false`).
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 4L, embeddedArtPath = null, albumArtUri = null),
            ),
        )
        val manager = makeManager(dao)

        manager.sweepDeadArt()

        assertTrue("both-null candidate must never be re-armed", dao.rearmedIds.isEmpty())
    }

    // =========================================================================
    // Dual-locator gate (Gate 1 Veritas / Logis P0)
    // =========================================================================

    @Test
    fun `dual-locator row with live local file is NOT re-armed even when albumArtUri is dead`() = runTest {
        val deadUri = "content://media/external/audio/media/5"
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 5L, embeddedArtPath = "/cache/art/5.jpg", albumArtUri = deadUri),
            ),
        )
        File(artDir, "5.jpg").writeBytes(byteArrayOf(9))
        // liveUris does NOT include deadUri — if the sweep ever probed it, it would be dead.
        val manager = makeManager(dao, liveUris = emptySet())

        manager.sweepDeadArt()

        assertTrue(
            "the vestigial albumArtUri must never be probed once embeddedArtPath is live",
            dao.rearmedIds.isEmpty(),
        )
    }

    // =========================================================================
    // MediaStore live-URI case (embeddedArtPath == null)
    // =========================================================================

    @Test
    fun `albumArtUri-only row with a dead URI is re-armed`() = runTest {
        val uri = "content://media/external/audio/media/6"
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 6L, embeddedArtPath = null, albumArtUri = uri),
            ),
        )
        val manager = makeManager(dao, liveUris = emptySet())

        manager.sweepDeadArt()

        assertEquals(listOf(6L), dao.rearmedIds)
    }

    @Test
    fun `albumArtUri-only row with a live URI is NOT re-armed`() = runTest {
        val uri = "content://media/external/audio/media/7"
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 7L, embeddedArtPath = null, albumArtUri = uri),
            ),
        )
        val manager = makeManager(dao, liveUris = setOf(uri))

        manager.sweepDeadArt()

        assertTrue("a live MediaStore URI must not be re-armed", dao.rearmedIds.isEmpty())
    }

    // =========================================================================
    // Mixed cohort — proves per-row independence and no false cross-contamination
    // =========================================================================

    @Test
    fun `mixed cohort re-arms only the dead rows`() = runTest {
        val liveUri = "content://media/external/audio/media/live"
        val deadUri = "content://media/external/audio/media/dead"
        File(artDir, "10.jpg").writeBytes(byteArrayOf(1)) // live local file
        // 11.jpg intentionally absent (dead local file)
        val dao = FakeSongDao(
            candidates = listOf(
                ArtLivenessCandidate(id = 10L, embeddedArtPath = "/cache/art/10.jpg", albumArtUri = null),
                ArtLivenessCandidate(id = 11L, embeddedArtPath = "/cache/art/11.jpg", albumArtUri = null),
                ArtLivenessCandidate(id = 12L, embeddedArtPath = null, albumArtUri = liveUri),
                ArtLivenessCandidate(id = 13L, embeddedArtPath = null, albumArtUri = deadUri),
            ),
        )
        val manager = makeManager(dao, liveUris = setOf(liveUri))

        manager.sweepDeadArt()

        assertEquals(setOf(11L, 13L), dao.rearmedIds.toSet())
    }

    // =========================================================================
    // `.tmp` age-threshold reaping (Gate 1 carry, lands on reapOrphanArt)
    // =========================================================================

    @Test
    fun `fresh orphan tmp file younger than the age threshold is NOT reaped`() = runTest {
        val dao = FakeSongDao(knownIds = emptyList())
        val manager = makeManager(dao)
        val tmp = File(artDir, "42.${'a'}bcd-1234.tmp")
        tmp.createNewFile()
        tmp.setLastModified(System.currentTimeMillis()) // fresh — well within TMP_REAP_AGE_MS

        manager.reapOrphanArt()

        assertTrue("a fresh in-flight-write temp file must survive the reaper", tmp.exists())
    }

    @Test
    fun `aged orphan tmp file older than the age threshold IS reaped`() = runTest {
        val dao = FakeSongDao(knownIds = emptyList())
        val manager = makeManager(dao)
        val tmp = File(artDir, "43.${'a'}bcd-5678.tmp")
        tmp.createNewFile()
        val agedMtime = System.currentTimeMillis() -
            (LibrarySyncManager.TMP_REAP_AGE_MS + 60_000L) // safely past the threshold
        tmp.setLastModified(agedMtime)

        manager.reapOrphanArt()

        assertFalse("a stale (writer-died) temp file must be reaped", tmp.exists())
    }

    @Test
    fun `tmp reap does not disturb known-id jpg files in the same directory`() = runTest {
        val dao = FakeSongDao(knownIds = listOf(50L))
        val manager = makeManager(dao)
        File(artDir, "50.jpg").createNewFile().also {
            File(artDir, "50.jpg").setLastModified(System.currentTimeMillis() - 120_000L)
        }
        val agedTmp = File(artDir, "50.someuuid.tmp")
        agedTmp.createNewFile()
        agedTmp.setLastModified(System.currentTimeMillis() - (LibrarySyncManager.TMP_REAP_AGE_MS + 60_000L))

        manager.reapOrphanArt()

        assertTrue("known-id jpg must survive", File(artDir, "50.jpg").exists())
        assertFalse("aged orphan tmp for the same id must still be reaped", agedTmp.exists())
    }
}
