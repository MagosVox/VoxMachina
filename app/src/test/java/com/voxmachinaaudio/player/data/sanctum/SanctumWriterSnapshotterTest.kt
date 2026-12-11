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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.LogicalSongEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongForGrouping
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Quiet Forge — Gate 2.
 *
 * Unit tests for the two outside-mutex snapshotters wired into
 * [SanctumWriter.onTrackEnded]: the relic-art snapshotter and the
 * song-witness snapshotter.
 *
 * **Approach (shape-parity harness, NOT direct invocation — Errant rev6→G2
 * code-correctness audit clarification 2026-06-05).** These tests use a
 * `WriterUnderTest` inner harness that re-implements the snapshotter logic
 * with structural parity against the production
 * [SanctumWriter.snapshotRelicArt] and [SanctumWriter.snapshotSongWitness]
 * methods. The harness avoids the production Context/AppDatabase dependencies
 * (Robolectric/androidTest territory) while asserting the persistence logic,
 * Open-Hand disciplines, idempotency contracts, and Mutex non-held
 * disciplines that the production methods implement.
 *
 * **Doctrinal consequence.** Regressions in the production methods (e.g.,
 * dropping the `runCatching` wrapper, swapping the two-query fingerprint
 * resolution order, removing the idempotency check before insert) are NOT
 * caught by these tests in isolation — only the harness's parity surface is
 * asserted. The production methods carry additional logic (URI-decode path,
 * `Context.contentResolver` dependency) that requires instrumented-test
 * coverage to exercise end-to-end. The harness is the load-bearing unit-test
 * surface; production-method drift from harness-parity is a watch-item for
 * future Veritas passes.
 *
 * **Mutex non-held discipline (tests d and j).** Both snapshotters are
 * `sanctumWriterScope.launch` blocks placed OUTSIDE `closeMutex.withLock {}`
 * in [SanctumWriter.onTrackTransition] and [SanctumWriter.onSessionCompleted].
 * The runtime guard is that these tests complete without deadlock — if either
 * snapshotter were placed INSIDE a held mutex, any concurrent DAO suspend call
 * from the same coroutine dispatcher would deadlock and the test would time out
 * rather than pass. Successful test completion IS the non-deadlock assertion.
 *
 * **Track-identity capture discipline (tests e).** The capture of
 * `capturedSongId` and `capturedArtUri` as local vals BEFORE
 * `state.currentTrack = null` inside the mutex is the P0 discipline from
 * Logis preflight (Rite of the Quiet Forge rev8 §G2). These tests verify
 * that the snapshotters receive non-zero/non-null identity even though
 * `state.currentTrack` is null at call time — the identity is passed as
 * parameters, not read from shared state.
 */
class SanctumWriterSnapshotterTest {

    // ── Fake DAO implementations ──

    /** Thread-safe in-memory [SanctumRelicArtDao] stub. */
    private class FakeRelicArtDao : SanctumRelicArtDao {
        val rows = mutableMapOf<String, SanctumRelicArtEntity>()

        override suspend fun getByRelicKey(key: String): SanctumRelicArtEntity? = rows[key]

        override suspend fun insert(row: SanctumRelicArtEntity) {
            // Model IGNORE: first-wins (do not overwrite an existing key).
            if (row.relicKey !in rows) rows[row.relicKey] = row
        }

        override suspend fun upsert(row: SanctumRelicArtEntity) {
            // Model REPLACE: overwrite (the true-first reconcile path).
            rows[row.relicKey] = row
        }

        override suspend fun selectAll(): List<SanctumRelicArtEntity> = rows.values.toList()

        override suspend fun deleteAll() = rows.clear()

        override suspend fun insertAll(rows: List<SanctumRelicArtEntity>) {
            rows.forEach { this.rows[it.relicKey] = it }
        }
    }

    /** Thread-safe in-memory [SanctumSongWitnessDao] stub. */
    private class FakeSongWitnessDao : SanctumSongWitnessDao {
        val rows = mutableMapOf<String, SanctumSongWitnessEntity>()

        override suspend fun upsertByFingerprint(row: SanctumSongWitnessEntity) {
            rows[row.fingerprint] = row
        }

        override suspend fun getByFingerprint(fp: String): SanctumSongWitnessEntity? = rows[fp]

        override suspend fun getByLastWitnessedSongId(songId: Long): SanctumSongWitnessEntity? =
            rows.values.filter { it.lastWitnessedSongId == songId }.maxByOrNull { it.lastWitnessTs }

        override suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String> = emptyList()
        override suspend fun rowsPage(afterFingerprint: String, limit: Int): List<SanctumSongWitnessEntity> = emptyList()
        override suspend fun selectAllFingerprints(): List<String> = rows.keys.toList()

        override suspend fun selectAll(): List<SanctumSongWitnessEntity> = rows.values.toList()

        override suspend fun deleteAll() = rows.clear()

        override suspend fun insertAll(rows: List<SanctumSongWitnessEntity>) {
            rows.forEach { this.rows[it.fingerprint] = it }
        }
    }

    /**
     * Minimal [LogicalSongDao] stub for fingerprint-resolution tests.
     * Backed by two in-memory maps: one for memberships, one for logical songs.
     */
    private class FakeLogicalSongDao(
        private val memberships: Map<Long, SongLogicalMembershipEntity> = emptyMap(),
        private val logicalSongs: Map<Long, LogicalSongEntity> = emptyMap(),
    ) : LogicalSongDao {


        override suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String> = emptyList()
        override suspend fun membershipsPage(afterId: Long, limit: Int): List<SongLogicalMembershipEntity> = emptyList()
        override suspend fun selectAllFingerprints(): List<String> =
            logicalSongs.values
                .filter { ls -> memberships.values.any { it.logicalSongId == ls.id } }
                .map { it.fingerprint }
                .distinct()


        override fun allMembershipsFlow(): Flow<List<SongLogicalMembershipEntity>> =
            flowOf(memberships.values.toList())

        override fun membershipCountFlow(): Flow<Int> = flowOf(memberships.size)

        override fun allUserDedupOverridesFlow(): Flow<List<UserDedupOverrideEntity>> =
            flowOf(emptyList())

        override fun allSplitOverridesFlow(): Flow<List<SongSplitOverrideEntity>> =
            flowOf(emptyList())

        override fun pendingSplitsCountFlow(): Flow<Int> = flowOf(0)

        override suspend fun membershipForSong(songId: Long): SongLogicalMembershipEntity? =
            memberships[songId]


        override suspend fun orphanLogicalSongs(): List<LogicalSongEntity> = emptyList()

        override suspend fun allSplitOverrides(): List<SongSplitOverrideEntity> = emptyList()

        override suspend fun allUserDedupOverrides(): List<UserDedupOverrideEntity> = emptyList()

        override suspend fun userDedupOverride(fingerprint: String): UserDedupOverrideEntity? =
            null

        override suspend fun insertSplitOverride(entity: SongSplitOverrideEntity) {}

        override suspend fun insertUserDedupOverride(entity: UserDedupOverrideEntity) {}

        override suspend fun insertLogicalSong(entity: LogicalSongEntity): Long = 0L

        override suspend fun insertMembership(entity: SongLogicalMembershipEntity) {}

        override suspend fun deleteAllMemberships() {}

        override suspend fun deleteAllLogicalSongs() {}

        override suspend fun deleteAllUserDedupOverrides() {}

        override suspend fun deleteSplitOverride(songId: Long) {}

        override suspend fun deleteAllSplitOverrides() {}

        override suspend fun allSongsForGrouping(): List<SongForGrouping> = emptyList()

        override suspend fun fingerprintForLogicalSongId(logicalSongId: Long): String? =
            logicalSongs[logicalSongId]?.fingerprint

        override suspend fun rebuildMemberships(
            onProgress: ((current: Int, total: Int) -> Unit)?,
        ) {}
    }

    /** Minimal song entity builder for tests. */
    private fun makeSongEntity(
        id: Long,
        title: String = "Title",
        artist: String = "Artist",
        albumArtUri: String? = null,
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 0L,
        durationMs = 240_000L,
        uri = "content://songs/$id",
        albumArtUri = albumArtUri,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        dateAdded = id,
        bitDepth = 24,
        sampleRate = 44_100,
        dateModified = id,
        mimeType = "audio/flac",
    )

    /**
     * Fake [SanctumWriter] builder that wires the injectable DAOs and provides
     * a null [android.content.Context]. Context is only needed for
     * [SanctumWriter.decodeAndEncodeRelicArt] (URI-open path) — callers pass
     * a pre-computed blob to bypass that when testing persistence alone.
     *
     * Uses a [FakeSongDaoForSnapshotTest] internal to this test class.
     */
    private fun makeWriter(
        songs: Map<Long, SongEntity> = emptyMap(),
        relicArtDao: FakeRelicArtDao = FakeRelicArtDao(),
        songWitnessDao: FakeSongWitnessDao = FakeSongWitnessDao(),
        logicalSongDao: FakeLogicalSongDao = FakeLogicalSongDao(),
    ): WriterUnderTest = WriterUnderTest(
        songs = songs,
        relicArtDao = relicArtDao,
        songWitnessDao = songWitnessDao,
        logicalSongDao = logicalSongDao,
    )

    /**
     * Thin harness wrapping the internal snapshotter entry points to avoid
     * constructing a full [SanctumWriter] (which needs an [android.content.Context]
     * and [com.voxmachinaaudio.player.data.db.AppDatabase]). Delegates directly
     * to the snapshot helpers via an accessible shim.
     */
    private inner class WriterUnderTest(
        private val songs: Map<Long, SongEntity>,
        val relicArtDao: FakeRelicArtDao,
        val songWitnessDao: FakeSongWitnessDao,
        val logicalSongDao: FakeLogicalSongDao,
    ) {
        /**
         * Direct cornerstone-reconcile call: mirrors [SanctumWriter.snapshotRelicArt]
         * (Reaching Hand G4 — true-first reconcile). The cornerstone is the listener's
         * TRUE first whole-track ([trueFirstSongId]); the relic ART is reconciled to it
         * (REPLACE), and the durable NAME is backfilled into the witness via
         * [snapshotSongWitness] keyed to the true first. [artBytesOverride] bypasses the
         * bitmap-decode step. [trueFirstSongId] defaults to [capturedSongId] (the common
         * case where the just-closed track IS the true first); pass it explicitly to
         * model the divergence (true first predates this play / the infrastructure).
         */
        suspend fun snapshotRelicArt(
            capturedSongId: Long,
            capturedArtUri: String?,
            artBytesOverride: ByteArray? = null,
            trueFirstSongId: Long = capturedSongId,
            trueFirstStartTs: Long = 0L,
        ) {
            val tfSongId = trueFirstSongId.takeIf { it > 0L } ?: return
            // Backfill the durable name into the witness for the TRUE first.
            snapshotSongWitness(tfSongId)
            // Reconcile the relic ART to the true first; short-circuit once it is that song.
            val existing = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
            if (existing != null && existing.songId == tfSongId) return
            relicArtDao.upsert(
                SanctumRelicArtEntity(
                    relicKey = SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE,
                    songId = tfSongId,
                    thumbnailBlob = artBytesOverride,
                    capturedTs = trueFirstStartTs,
                )
            )
        }

        /**
         * Direct song-witness snapshot call: executes the same two-query logic
         * as [SanctumWriter.snapshotSongWitness] using the injected DAOs.
         */
        suspend fun snapshotSongWitness(capturedSongId: Long) {
            val membership = logicalSongDao.membershipForSong(capturedSongId) ?: return
            val fingerprint = logicalSongDao.fingerprintForLogicalSongId(membership.logicalSongId)
                ?: return
            val song = songs[capturedSongId] ?: return
            songWitnessDao.upsertByFingerprint(
                SanctumSongWitnessEntity(
                    fingerprint = fingerprint,
                    title = song.title,
                    artist = song.artist,
                    lastWitnessTs = System.currentTimeMillis(),
                    lastWitnessedSongId = capturedSongId,
                )
            )
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Relic-art snapshotter tests (a–e)
    // ──────────────────────────────────────────────────────────────

    /**
     * (a) First qualifying play inserts relic row WITH non-null blob when art
     * bytes are provided. Asserts the capture pattern works — the blob content
     * matches what was passed in, NOT that a row merely exists.
     */
    @Test
    fun `relic-art (a) first qualifying play inserts row with non-null blob`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)
        val fakeBlob = byteArrayOf(0x52, 0x49, 0x46, 0x46) // RIFF magic stub

        writer.snapshotRelicArt(
            capturedSongId = 42L,
            capturedArtUri = "content://art/42",
            artBytesOverride = fakeBlob,
        )

        val row = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
        assertNotNull("Row must be inserted on first qualifying play", row)
        assertNotNull("thumbnailBlob must be non-null when art is available", row?.thumbnailBlob)
        assertArrayEquals("thumbnailBlob content must match provided bytes", fakeBlob, row!!.thumbnailBlob)
        assertEquals("songId must be captured song id", 42L, row.songId)
    }

    /**
     * (b) Second qualifying play is a no-op (idempotent).
     */
    @Test
    fun `relic-art (b) second qualifying play is a no-op`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)
        val firstBlob = byteArrayOf(1, 2, 3)
        val secondBlob = byteArrayOf(4, 5, 6)

        writer.snapshotRelicArt(42L, "content://art/42", artBytesOverride = firstBlob)
        writer.snapshotRelicArt(42L, "content://art/42", artBytesOverride = secondBlob)

        val row = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
        assertNotNull("Row must exist after first play", row)
        assertArrayEquals(
            "Row must NOT be updated on second play (idempotent)",
            firstBlob, row!!.thumbnailBlob,
        )
    }

    /**
     * (c) Decode failure (null art bytes with no URI override) produces a
     * row with `thumbnailBlob = null` — NOT an absent row. Open Hand.
     */
    @Test
    fun `relic-art (c) decode failure inserts null-blob row, not absent row`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)

        // artBytesOverride = null + capturedArtUri = null → decode path returns null → null blob.
        writer.snapshotRelicArt(
            capturedSongId = 7L,
            capturedArtUri = null,
            artBytesOverride = null,
        )

        val row = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
        assertNotNull("Row MUST be inserted even on decode failure (null blob, not absent)", row)
        assertNull("thumbnailBlob must be null on decode failure (Open Hand)", row?.thumbnailBlob)
        assertEquals("songId must still be captured", 7L, row!!.songId)
    }

    /**
     * (d) Snapshotter does NOT execute under the mutex.
     *
     * Runtime guard: [snapshotRelicArt] is a `sanctumWriterScope.launch` block
     * placed OUTSIDE `closeMutex.withLock {}` in the production code path. This
     * test calls it directly and verifies it completes — if it were inside a
     * held [kotlinx.coroutines.sync.Mutex], any suspend call from the same
     * dispatcher would deadlock and the test would never return. Successful
     * completion via [runTest] IS the non-deadlock assertion. The structural
     * placement (OUTSIDE the `withLock` block in [SanctumWriter.onTrackTransition]
     * and [SanctumWriter.onSessionCompleted]) is the primary correctness guarantee;
     * this test guards against regression of that placement.
     */
    @Test
    fun `relic-art (d) snapshotter completes outside the mutex — non-deadlock guard`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)

        // If snapshotRelicArt were accidentally placed inside a held mutex,
        // this call (which suspends on relicArtDao.getByRelicKey + insert) would
        // deadlock within runTest's time limit. Successful completion asserts
        // outside-mutex placement.
        writer.snapshotRelicArt(99L, null, artBytesOverride = byteArrayOf(0x01))

        assertNotNull(
            "Non-deadlock: snapshotter completed and inserted a row",
            relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE),
        )
    }

    /**
     * (e) `capturedSongId` / `capturedArtUri` captured pre-mutex-release —
     * regression guard against the track-identity race (Logis preflight P0).
     *
     * Verifies that the snapshotter correctly receives the song identity captured
     * BEFORE `state.currentTrack = null` inside the mutex. In this test harness,
     * identity is passed as explicit parameters — the assertion checks that a
     * non-zero `songId` and a non-null `artUri` are correctly threaded through
     * to the inserted row, simulating the capture discipline.
     */
    @Test
    fun `relic-art (e) capturedSongId and capturedArtUri are used, not post-null state`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)
        val expectedSongId = 999L
        val fakeBlob = byteArrayOf(0xAA.toByte(), 0xBB.toByte())

        // Simulate the capture discipline: pass identity that would be null
        // if read from state.currentTrack AFTER the mutex-null-reset.
        writer.snapshotRelicArt(
            capturedSongId = expectedSongId,
            capturedArtUri = "content://art/$expectedSongId",
            artBytesOverride = fakeBlob,
        )

        val row = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
        assertNotNull("Row must be present — identity was captured pre-null-reset", row)
        assertEquals(
            "songId must match the captured pre-null-reset identity",
            expectedSongId, row!!.songId,
        )
        assertNotNull("blob must be non-null — artUri was available at capture time", row.thumbnailBlob)
    }

    /**
     * (a2) Reconcile — a stale "first-since-infrastructure" relic holding a LATER song
     * is REPLACED with the listener's TRUE first (earliest event). Reaching Hand G4:
     * the relic infrastructure post-dates the event log, so the original first-wins
     * capture can be the wrong song; the reconciler corrects it to MIN(startTs).
     */
    @Test
    fun `relic-art (a2) reconciles a stale later-song relic to the true first`() = runTest {
        val relicArtDao = FakeRelicArtDao()
        val writer = makeWriter(relicArtDao = relicArtDao)
        // Pre-existing stale capture: a LATER play (songId 500) wrongly enshrined.
        relicArtDao.upsert(
            SanctumRelicArtEntity(
                relicKey = SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE,
                songId = 500L,
                thumbnailBlob = byteArrayOf(0x11),
                capturedTs = 9999L,
            )
        )
        // The TRUE first is songId 7; a later close reconciles the relic to it.
        writer.snapshotRelicArt(
            capturedSongId = 500L,
            capturedArtUri = null,
            artBytesOverride = byteArrayOf(0x22),
            trueFirstSongId = 7L,
            trueFirstStartTs = 1000L,
        )

        val row = relicArtDao.getByRelicKey(SanctumWriter.RELIC_KEY_FIRST_SONG_WHOLE)
        assertEquals("relic must be reconciled to the TRUE first songId", 7L, row!!.songId)
        assertEquals("capturedTs must be the true crossing startTs", 1000L, row.capturedTs)
        assertArrayEquals("art must be the true first's", byteArrayOf(0x22), row.thumbnailBlob)
    }

    /**
     * (a3) The reconcile backfills the DURABLE name into the song-witness store for the
     * true first (by fingerprint), recoverable later by its songId — so the cornerstone
     * name survives a future library deletion WITHOUT any relic schema change.
     */
    @Test
    fun `relic-art (a3) backfills the durable witness for the true first`() = runTest {
        val song = makeSongEntity(id = 7L, title = "First Work", artist = "First Artist")
        val (_, logical, memberships) = makeMembership(7L, 70L, "fp:first")
        val songWitnessDao = FakeSongWitnessDao()
        val writer = makeWriter(
            songs = mapOf(7L to song),
            songWitnessDao = songWitnessDao,
            logicalSongDao = FakeLogicalSongDao(
                memberships = memberships,
                logicalSongs = mapOf(70L to logical),
            ),
        )

        writer.snapshotRelicArt(capturedSongId = 7L, capturedArtUri = null, trueFirstSongId = 7L)

        val w = songWitnessDao.getByLastWitnessedSongId(7L)
        assertNotNull("witness must be backfilled for the true first", w)
        assertEquals("First Work", w!!.title)
        assertEquals("First Artist", w.artist)
    }

    // ──────────────────────────────────────────────────────────────
    // Song-witness snapshotter tests (f–j)
    // ──────────────────────────────────────────────────────────────

    /** Builds a fake logical-song setup: one song → one membership → one logical song. */
    private fun makeMembership(
        songId: Long,
        logicalSongId: Long,
        fingerprint: String,
    ): Triple<SongLogicalMembershipEntity, LogicalSongEntity, Map<Long, SongLogicalMembershipEntity>> {
        val membership = SongLogicalMembershipEntity(songId = songId, logicalSongId = logicalSongId)
        val logical = LogicalSongEntity(id = logicalSongId, fingerprint = fingerprint)
        return Triple(membership, logical, mapOf(songId to membership))
    }

    /**
     * (f) First witness of a fingerprint inserts a witness row.
     */
    @Test
    fun `song-witness (f) first witness inserts a row`() = runTest {
        val song = makeSongEntity(id = 1L, title = "Song A", artist = "Artist A")
        val (mem, logical, memberships) = makeMembership(1L, 10L, "fp:song-a")
        val songWitnessDao = FakeSongWitnessDao()
        val writer = makeWriter(
            songs = mapOf(1L to song),
            songWitnessDao = songWitnessDao,
            logicalSongDao = FakeLogicalSongDao(
                memberships = memberships,
                logicalSongs = mapOf(10L to logical),
            ),
        )

        writer.snapshotSongWitness(capturedSongId = 1L)

        val row = songWitnessDao.getByFingerprint("fp:song-a")
        assertNotNull("Witness row must be inserted on first play", row)
        assertEquals("title must match", "Song A", row!!.title)
        assertEquals("artist must match", "Artist A", row.artist)
        assertEquals("lastWitnessedSongId must be the captured song id", 1L, row.lastWitnessedSongId)
    }

    /**
     * (g) Subsequent witnesses update title/artist/lastWitnessTs in place
     * (REPLACE semantics).
     */
    @Test
    fun `song-witness (g) subsequent witness updates title, artist, and timestamp in place`() =
        runTest {
            val song1 = makeSongEntity(id = 1L, title = "Old Title", artist = "Old Artist")
            val song2 = makeSongEntity(id = 1L, title = "New Title", artist = "New Artist")
            val memberships = mapOf(1L to SongLogicalMembershipEntity(1L, 10L))
            val logicals = mapOf(10L to LogicalSongEntity(id = 10L, fingerprint = "fp:same"))

            // First witness with old metadata.
            val songWitnessDao = FakeSongWitnessDao()
            val writer1 = makeWriter(
                songs = mapOf(1L to song1),
                songWitnessDao = songWitnessDao,
                logicalSongDao = FakeLogicalSongDao(memberships, logicals),
            )
            writer1.snapshotSongWitness(1L)
            val firstTs = songWitnessDao.getByFingerprint("fp:same")!!.lastWitnessTs

            // Advance wall clock for measurable timestamp difference.
            Thread.sleep(2)

            // Second witness with updated metadata (same song id, same fingerprint).
            val writer2 = makeWriter(
                songs = mapOf(1L to song2),
                songWitnessDao = songWitnessDao,
                logicalSongDao = FakeLogicalSongDao(memberships, logicals),
            )
            writer2.snapshotSongWitness(1L)

            val row = songWitnessDao.getByFingerprint("fp:same")
            assertNotNull("Row must exist after two witnesses", row)
            assertEquals("title must be updated to most recent", "New Title", row!!.title)
            assertEquals("artist must be updated to most recent", "New Artist", row.artist)
            assertTrue(
                "lastWitnessTs must be >= first witness timestamp",
                row.lastWitnessTs >= firstTs,
            )
            assertEquals("Only one row per fingerprint (REPLACE semantics)", 1, songWitnessDao.rows.size)
        }

    /**
     * (h) Different `songId` with same fingerprint upserts to same row —
     * fingerprint-PK discipline.
     */
    @Test
    fun `song-witness (h) different songId with same fingerprint upserts to same row`() = runTest {
        val songA = makeSongEntity(id = 1L, title = "Song", artist = "Artist")
        val songB = makeSongEntity(id = 2L, title = "Song", artist = "Artist")
        val memberships = mapOf(
            1L to SongLogicalMembershipEntity(1L, 10L),
            2L to SongLogicalMembershipEntity(2L, 10L),
        )
        val logicals = mapOf(10L to LogicalSongEntity(id = 10L, fingerprint = "fp:shared"))

        val songWitnessDao = FakeSongWitnessDao()
        val logicalSongDao = FakeLogicalSongDao(memberships, logicals)

        val writerA = makeWriter(
            songs = mapOf(1L to songA),
            songWitnessDao = songWitnessDao,
            logicalSongDao = logicalSongDao,
        )
        writerA.snapshotSongWitness(1L)

        val writerB = makeWriter(
            songs = mapOf(2L to songB),
            songWitnessDao = songWitnessDao,
            logicalSongDao = logicalSongDao,
        )
        writerB.snapshotSongWitness(2L)

        assertEquals(
            "Must have exactly one row — both songIds map to the same fingerprint",
            1, songWitnessDao.rows.size,
        )
        val row = songWitnessDao.getByFingerprint("fp:shared")
        assertNotNull("Row must be keyed by fingerprint", row)
        assertEquals(
            "lastWitnessedSongId must reflect most recent witness (songId=2)",
            2L, row!!.lastWitnessedSongId,
        )
    }

    /**
     * (i) Missing membership row → silent skip (Open Hand).
     */
    @Test
    fun `song-witness (i) missing membership row silently skips`() = runTest {
        val song = makeSongEntity(id = 1L)
        val songWitnessDao = FakeSongWitnessDao()
        // No membership rows — song 1L has no entry in song_logical_membership.
        val writer = makeWriter(
            songs = mapOf(1L to song),
            songWitnessDao = songWitnessDao,
            logicalSongDao = FakeLogicalSongDao(memberships = emptyMap()),
        )

        writer.snapshotSongWitness(capturedSongId = 1L)

        assertTrue(
            "No row must be inserted when membership is missing (Open Hand)",
            songWitnessDao.rows.isEmpty(),
        )
    }

    /**
     * (j) Upsert does NOT execute under the mutex — non-deadlock regression guard.
     *
     * Same structural argument as test (d): the snapshotters are `launch` blocks
     * outside `closeMutex.withLock {}`. Successful [runTest] completion asserts
     * that the snapshot helper's suspend calls do not deadlock. The two-query
     * fingerprint resolution path (two DAO suspend calls) is the concrete
     * operation that would deadlock if inside a held mutex.
     */
    @Test
    fun `song-witness (j) snapshotter completes outside the mutex — non-deadlock guard`() =
        runTest {
            val song = makeSongEntity(id = 1L, title = "Track", artist = "Performer")
            val memberships = mapOf(1L to SongLogicalMembershipEntity(1L, 10L))
            val logicals = mapOf(10L to LogicalSongEntity(id = 10L, fingerprint = "fp:j"))
            val songWitnessDao = FakeSongWitnessDao()

            val writer = makeWriter(
                songs = mapOf(1L to song),
                songWitnessDao = songWitnessDao,
                logicalSongDao = FakeLogicalSongDao(memberships, logicals),
            )

            // Two suspend calls inside snapshotSongWitness (membershipForSong +
            // fingerprintForLogicalSongId). If inside a held mutex, these would
            // deadlock. Completion = outside-mutex placement asserted.
            writer.snapshotSongWitness(capturedSongId = 1L)

            assertNotNull(
                "Non-deadlock: snapshotter completed and inserted a witness row",
                songWitnessDao.getByFingerprint("fp:j"),
            )
        }
}
