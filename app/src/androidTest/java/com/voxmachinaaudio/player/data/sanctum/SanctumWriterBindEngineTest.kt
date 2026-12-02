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

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.SessionCompletionEvent
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.ConnectionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSessionState
import com.voxmachinaaudio.player.engine.coordinator.HardwareState
import com.voxmachinaaudio.player.engine.coordinator.ProfileState
import com.voxmachinaaudio.player.engine.queue.TrackTransitionEvent
import com.voxmachinaaudio.player.engine.queue.TransitionCommitPath
import com.voxmachinaaudio.player.engine.queue.TransitionFeasibility
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Seam-wiring smoke test for [SanctumWriter.bindEngineFlows] — Rite of the
 * Tributary Sanctum (rev6.4.3) G4 fixup-2 deliverable.
 *
 * Closes the long-standing path-level proof gap on the four collectors
 * launched inside `bindEngineFlows`. Each test exercises ONE of the four
 * `bindEngineFlows` collectors via its DAO-observable side-effect.
 * Seam ordinals below match the launch order at `SanctumWriter.bindEngineFlows`:
 *
 *  1. `playbackDiagnostics.collect { ... }` — proven via `fault` row from a
 *     coordinator-error fault-watermark crossing.
 *  2. `trackTransitions.collect { ... }`    — proven via `session_start` row.
 *  3. `sessionCompleted.collect { ... }`    — proven via `session/whole_track`
 *     row from the 45s-forgiveness qualification gate.
 *  4. `sessionPaused.collect { ... }`       — proven via `fidelity` close row
 *     materialising when the pause-cleave fires on an open fidelity interval.
 *
 * A regression that dropped any one of the `launch { ... }` blocks (or
 * silently swapped the wrong source flow into one of them) fails exactly the
 * one test for the affected seam — the failure message points at the right
 * collector.
 *
 * **Scope discipline** ([[feedback-no-async-integration-tests-for-diagnostic-ui]]):
 * each test verifies one collector is wired and produces its expected
 * DAO-observable side-effect. Per-seam handler edge cases live in
 * [SanctumWriterTest] (unit). Polling barrier reused from the original
 * single-method fixture, generalised to dispatch on axis name.
 */
@RunWith(AndroidJUnit4::class)
class SanctumWriterBindEngineTest {

    private lateinit var db: AppDatabase
    private lateinit var writer: SanctumWriter

    // Fake engine surfaces — mirror PlaybackEngine's six observable inputs to
    // the writer. Each MutableX gives us emission control from test code.
    private val diagnostics = MutableStateFlow(PlaybackDiagnostics())
    private val transitions = MutableSharedFlow<TrackTransitionEvent>(extraBufferCapacity = 8)
    private val sessionCompleted = MutableSharedFlow<SessionCompletionEvent>(extraBufferCapacity = 4)
    private val paused = MutableStateFlow(false)

    // Sample-rate provider — mutable so per-test setup can install a positive
    // rate before any seam emission. Required by the whole_track qualification
    // gate (onTrackEnded returns early on sampleRate <= 0) and by the writer's
    // lastObservedSampleRate memo.
    private var currentSampleRateHz: Int = 0

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        writer = SanctumWriter.newTestInstance(ctx, db)
        writer.bindEngineFlows(
            playbackDiagnostics = diagnostics,
            trackTransitions = transitions,
            sessionCompleted = sessionCompleted,
            sessionPaused = paused,
            classificationInputSnapshot = { null },
            currentSampleRateHzProvider = { currentSampleRateHz },
            currentPacingProvider = { null },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    /**
     * Seam 2 — `trackTransitions.collect { ... }`.
     *
     * Emit one TrackTransition → assert exactly one `axis='session_start'`
     * row lands. Failure mode caught: a dropped `launch { trackTransitions
     * .collect { ... } }` would leave countSessionStarts() == 0.
     */
    @Test
    fun bindEngineFlows_wires_trackTransitions_seam() = runBlocking {
        val dao = db.sanctumEventDao()

        // `transitions` is replay-0 — await the writer's collector subscription before
        // emitting or the event is dropped in cold isolation (same guard the sibling
        // seam tests use; see whole_track_stamps_album_identity_artist...).
        awaitTransitionsSubscribed()
        transitions.emit(makeTransition(songId = 1L))
        waitForRowCount(targetAxis = "session_start", expected = 1, timeoutMs = 5_000L)

        assertEquals(
            "TrackTransition emission must produce exactly one session_start row",
            1, dao.countSessionStarts(),
        )
    }

    /**
     * Seam 1 — `playbackDiagnostics.collect { ... }` via fault watermark.
     *
     * Emit a PlaybackDiagnostics whose `coordinator.errors` carries one new
     * EngineError with id > 0 (seed is 0). The writer's onSample path
     * inserts one `axis='fault'` row per crossing. Failure mode caught: a
     * dropped diagnostics collector leaves countFaults() == 0.
     */
    @Test
    fun bindEngineFlows_wires_playbackDiagnostics_seam_via_fault() = runBlocking {
        val dao = db.sanctumEventDao()

        diagnostics.value = PlaybackDiagnostics(
            coordinator = makeCoordinatorWithErrors(
                listOf(EngineError(id = 42L, code = "E_TEST", summary = "test fault")),
            ),
        )
        waitForRowCount(targetAxis = "fault", expected = 1)

        assertEquals(
            "PlaybackDiagnostics emission carrying a new EngineError must " +
                "produce exactly one fault row via the watermark crossing",
            1, dao.countFaults(),
        )
    }

    /**
     * Seam 4 — `sessionPaused.collect { ... }` via fidelity-interval cleave.
     *
     * Open a fidelity interval (emit a diagnostic with non-null
     * `render.fidelity = BIT_PERFECT`); then flip `sessionPaused = true`.
     * The pause-cleave collector must close every open axis interval,
     * materialising exactly one `axis='fidelity' value='BIT_PERFECT'` row
     * with `endTs > startTs`. Failure mode caught: a dropped sessionPaused
     * collector leaves the fidelity interval open and zero fidelity rows
     * in the DB.
     */
    @Test
    fun bindEngineFlows_wires_sessionPaused_seam_via_fidelity_cleave() = runBlocking {
        val dao = db.sanctumEventDao()

        // 1. Open a fidelity interval via a render-bearing diagnostic.
        diagnostics.value = PlaybackDiagnostics(
            render = makeBitPerfectRender(),
        )
        // Brief wait so the sample collector lands the open-interval state
        // before the pause flip races it. No DB row yet — Open-Interval
        // Discipline: rows materialise on close, not open.
        kotlinx.coroutines.delay(100L)

        // 2. Cleave via pause flip.
        paused.value = true
        waitForRowCount(targetAxis = "fidelity", expected = 1)

        val fidelityRows = dao.selectAllFidelityRows()
        assertEquals(
            "sessionPaused = true must close the open fidelity interval and " +
                "materialise exactly one BIT_PERFECT fidelity row (got=$fidelityRows)",
            1, fidelityRows.size,
        )
        // Sanity: the row's value is what we opened with (not some other
        // axis collapsed into 'fidelity').
        val histogram = dao.durationHistogramByAxis("fidelity")
        assertTrue(
            "Fidelity row must carry value='BIT_PERFECT' (got=$histogram)",
            histogram.any { it.bucket == "BIT_PERFECT" && it.totalMs >= 0L },
        )
    }

    /**
     * Seam 3 — `sessionCompleted.collect { ... }` via whole_track gate.
     *
     * Stage a track that qualifies under the 45s-forgiveness gate:
     *   • Song row inserted with durationMs = 60_000ms.
     *   • Sample-rate provider returns 48000Hz.
     *   • TrackTransition opens the track + seeds session state.
     *   • SessionCompletionEvent carries pacing.trackDeployedFrames = 720_000
     *     (= 15_000ms audible @ 48kHz, meets >= 60_000 - 45_000) on its OWN
     *     playbackDiagnostics — onTrackEnded's cold-start fallback
     *     (`pacing?.trackDeployedFrames`, SanctumWriter.kt:1372) qualifies the
     *     track DETERMINISTICALLY, with no dependency on the onSample-memo hop.
     *
     * Assert one `axis='session' value='whole_track'` row lands via
     * countWholeTrackSessions(). Failure mode caught: a dropped
     * sessionCompleted collector leaves the open track unclosed and
     * countWholeTrackSessions() == 0.
     */
    @Test
    fun bindEngineFlows_wires_sessionCompleted_seam_via_whole_track_qualification() = runBlocking {
        val dao = db.sanctumEventDao()

        // Seed the song the writer's onTrackTransition will look up — it
        // reads durationMs off the SongEntity to drive the qualification
        // gate's `track.trackDurationMs - 45_000L` arithmetic.
        db.songDao().upsert(
            listOf(
                SongEntity(
                    id = 99L,
                    title = "Test Track",
                    artist = "Artist",
                    album = "Album",
                    albumId = 0L,
                    durationMs = 60_000L,
                    uri = "content://test/99",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "/storage/test",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 48_000,
                    dateModified = 0L,
                    mimeType = "audio/flac",
                    fileName = "song99.flac",
                ),
            ),
        )
        currentSampleRateHz = 48_000

        // 1. Open the track. `transitions` is replay-0, so an emit before the
        //    writer's collector has subscribed is silently dropped (the documented
        //    cold-isolation race — see whole_track_stamps_album_identity_artist... and
        //    negative_synthetic_albumId... which already guard it this way). Await the
        //    subscription first so this seam test is deterministic on-device.
        awaitTransitionsSubscribed()
        transitions.emit(makeTransition(songId = 99L))
        waitForRowCount(targetAxis = "session_start", expected = 1)

        // 2. Fire session-completed carrying the qualifying frame count on the
        //    completion event's OWN pacing snapshot. 15_000 ms audible @ 48 kHz =
        //    720_000 frames → meets the forgiveness gate (60_000 - 45_000 =
        //    15_000 ms threshold). onTrackEnded's cold-start fallback
        //    (`pacing?.trackDeployedFrames`, SanctumWriter.kt:1372) reads it
        //    directly, and the gate's sample rate falls back to the provider's
        //    sr (48_000). Both are INDEPENDENT of the onSample-memo collector hop.
        //
        //    This replaces the old diagnostic-emission + delay(100L) dance, which
        //    seeded state.lastObservedDeployedFrames via a SEPARATE collector and
        //    then fired an EMPTY completion — losing the diagnostics→completion
        //    race under cold-JIT isolation (memo stayed 0 → audibleMs == 0 → the
        //    audibleMs > 0L gate rejected the track → got=0, deterministic 3/3
        //    fail on isolated --rerun-tasks). The sibling
        //    whole_track_stamps_album_identity_artist... adopted this same
        //    makeCompletion(trackDeployedFrames=…) overload for the same reason.
        sessionCompleted.emit(makeCompletion(trackDeployedFrames = 720_000L))
        waitForRowCount(targetAxis = "session_whole_track", expected = 1)

        assertEquals(
            "SessionCompletionEvent on a track meeting the 45s-forgiveness " +
                "gate must produce exactly one session/whole_track row",
            1L, dao.countWholeTrackSessions(),
        )
    }

    /**
     * Sundered Pressing G3 P0 regression guard — the album-DISPLAY-artist
     * stamp at `SanctumWriter` TrackInfo construction (`albumDisplayArtist =
     * newSong?.albumArtist?.takeUnless{isBlank} ?: newSong?.artist`,
     * SanctumWriter.kt:1300).
     *
     * The guard's ONLY job is to prove that stamp resolves to the ALBUM-IDENTITY
     * artist ("Various Artists"), NOT the raw per-track `artist` ("Gustavo
     * Cerati"). That SAME stamped value is written — from the SAME expression —
     * onto BOTH the `session_start` row (unconditionally, at `onTrackTransition`,
     * SanctumWriter.kt ~1304-1306) and the later `whole_track` row. This guard
     * reads it off the `session_start` row, which materialises DETERMINISTICALLY
     * on transition with NO audible-frames qualification gate — decoupling the
     * guard from the onSample-memo-vs-completion collector-hop race that made
     * the old topAlbums-consumer variant flaky (got=[] in cold isolation).
     *
     * A revert of SanctumWriter.kt:1300 to raw `newSong?.artist` fails this
     * assertion (displayArtist would come back "Gustavo Cerati") — the entire
     * purpose of the guard. The unit suite and DAO/render tests hand-build
     * already-coherent pairs and would NOT catch such a revert. The
     * `topAlbums`/`MAX(albumDisplayArtist)` grouping behaviour that a wrong
     * stamp corrupts is covered by the real-Room DAO test
     * `SanctumEventDaoTest.topAlbums_constant_within_group_returns_that_pair_no_frankenstein`.
     */
    @Test
    fun whole_track_stamps_album_identity_artist_not_raw_track_artist() = runBlocking {
        val dao = db.sanctumEventDao()

        // Seed a compilation-shaped row: albumArtist ("Various Artists") is the
        // album identity; artist ("Gustavo Cerati") is the per-track credit and
        // diverges from it.
        db.songDao().upsert(
            listOf(
                SongEntity(
                    id = 77L,
                    title = "Track On A Compilation",
                    artist = "Gustavo Cerati",
                    albumArtist = "Various Artists",
                    album = "A Compilation",
                    albumId = 555L,
                    durationMs = 60_000L,
                    uri = "content://test/77",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "/storage/test77",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 48_000,
                    dateModified = 0L,
                    mimeType = "audio/flac",
                    fileName = "song77.flac",
                ),
            ),
        )
        currentSampleRateHz = 48_000

        // Open the track — writer's onTrackTransition looks up song 77 and
        // stamps albumDisplayName/albumDisplayArtist from the album-identity
        // expression onto the session_start row it writes unconditionally. This
        // is fully deterministic: NO whole_track qualification, NO audible-frames
        // gate, NO onSample-memo dependency. Await the collector's subscription
        // first — `transitions` is replay-0, so an emit before `.collect` starts
        // would be lost (the cold-isolation failure mode).
        awaitTransitionsSubscribed()
        transitions.emit(makeTransition(songId = 77L))
        waitForRowCount(targetAxis = "session_start", expected = 1, timeoutMs = 5_000L)

        // Assert directly on the session_start row's stamp via a raw DAO read.
        val stamps = dao.sessionStartDisplayStampForSong(songId = 77L)
        val stamp = stamps.firstOrNull()
        assertTrue(
            "a session_start row for song 77 must be present (got=$stamps, " +
                "totalSessionStarts=${dao.countSessionStarts()})",
            stamp != null,
        )
        assertEquals(
            "albumDisplayArtist must be the ALBUM-IDENTITY artist (albumArtist), " +
                "NOT the raw per-track artist. A revert of the SanctumWriter stamp at " +
                "SanctumWriter.kt:1328 to raw newSong?.artist reintroduces the Sundered " +
                "Pressing G3 P0 (got='${stamp?.displayArtist}')",
            "Various Artists", stamp?.displayArtist,
        )
        // Companion: the title stamp stays the album title (guards the sibling field).
        assertEquals(
            "albumDisplayName must be the album title",
            "A Compilation", stamp?.displayName,
        )
    }

    /**
     * Rite of the Reunified Annal P0-A — the negative-synthetic-albumId guard regression.
     *
     * Every synthetic albumId is NEGATIVE (`FilesystemScanPolicy.syntheticAlbumId` →
     * `fnv1aNegative`). The pre-G2 writer guard `takeIf { it > 0L }` NULLED every such id,
     * so the forward album Refrain (`topAlbums`/`allAlbumGroups` WHERE albumId IS NOT NULL)
     * counted nothing. The fix is `takeIf { it != 0L }` — keep the negative id, exclude only
     * the 0L unset sentinel.
     *
     * This test drives a REAL negative synthetic albumId through the REAL writer close-flow
     * (transition → session_start; qualified completion → whole_track) and asserts BOTH rows
     * carry the negative id (NOT null) and that `allAlbumGroups`/`topAlbums` count it. The
     * pre-existing G3 tests seeded POSITIVE ids (555L) / inserted entities directly — which
     * is exactly why every panel missed this. A revert to `> 0L` fails this test: the group
     * count drops to 0 (both ids nulled).
     */
    @Test
    fun negative_synthetic_albumId_survives_guard_and_counts_in_refrain() = runBlocking {
        val dao = db.sanctumEventDao()

        // A REAL negative synthetic id (what the re-keyed ingest paths now produce).
        val negativeAlbumId = com.voxmachinaaudio.player.data.FilesystemScanPolicy
            .syntheticAlbumId("Bocanada", "Gustavo Cerati")
        assertTrue("precondition: synthetic albumId must be negative (got=$negativeAlbumId)",
            negativeAlbumId < 0L)

        db.songDao().upsert(
            listOf(
                SongEntity(
                    id = 88L,
                    title = "Test Track",
                    artist = "Gustavo Cerati",
                    album = "Bocanada",
                    albumId = negativeAlbumId,
                    durationMs = 60_000L,
                    uri = "content://test/88",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "/storage/test88",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 48_000,
                    dateModified = 0L,
                    mimeType = "audio/flac",
                    fileName = "song88.flac",
                ),
            ),
        )
        currentSampleRateHz = 48_000

        // 1. Open the track → session_start row (deterministic, no qualification gate).
        awaitTransitionsSubscribed()
        transitions.emit(makeTransition(songId = 88L))
        waitForRowCount(targetAxis = "session_start", expected = 1, timeoutMs = 5_000L)

        // session_start row MUST carry the negative id — the guard kept it (would be null
        // under the old `> 0L`). sessionStartDisplayStampForSong proves the row exists for 88.
        assertTrue(
            "a session_start row must exist for song 88",
            dao.sessionStartDisplayStampForSong(songId = 88L).isNotEmpty(),
        )

        // 2. Accumulate audible frames + fire completion → qualified whole_track row.
        diagnostics.value = PlaybackDiagnostics(
            render = makeBitPerfectRender(),
            pacing = makePacing(trackDeployedFrames = 720_000L), // 15s @ 48kHz meets forgiveness gate
        )
        kotlinx.coroutines.delay(100L)
        sessionCompleted.emit(makeCompletion())
        waitForRowCount(targetAxis = "session_whole_track", expected = 1, timeoutMs = 5_000L)

        // The load-bearing assertions: the whole_track group is counted under the NEGATIVE id
        // (NOT null-dropped). Both the limited and un-limited queries must see it.
        val topById = dao.topAlbums(5).associateBy { it.id }
        assertEquals(
            "forward whole_track row must count under the NEGATIVE synthetic albumId " +
                "(a revert to `> 0L` nulls it → group absent). topAlbums=$topById",
            1, topById[negativeAlbumId]?.plays,
        )
        val allById = dao.allAlbumGroups().associateBy { it.id }
        assertEquals(
            "allAlbumGroups (un-limited) must also count the negative synthetic group",
            1, allById[negativeAlbumId]?.plays,
        )
    }

    // ── helpers ──

    private fun makeTransition(songId: Long): TrackTransitionEvent =
        TrackTransitionEvent(
            fromTrack = null,
            toTrack = OneFilePlaybackRequest(
                id = songId,
                uriString = "content://test/$songId",
                displayName = "Test Track $songId",
            ),
            transitionType = TransitionPolicy.PREWARMED_HARD_CUT,
            feasibility = TransitionFeasibility.UNKNOWN,
            commitPath = TransitionCommitPath.COLD_START,
            generation = 1L,
            timestampMs = System.currentTimeMillis(),
        )

    private fun makeCompletion(trackDeployedFrames: Long? = null): SessionCompletionEvent =
        SessionCompletionEvent(
            trialType = "test",
            timestamp = "2026-05-25T00:00:00Z",
            durationMs = 0L,
            outcome = SessionOutcome.COMPLETED,
            error = null,
            // When trackDeployedFrames is supplied, the completion carries a
            // pacing snapshot so onTrackEnded's cold-start fallback
            // (`pacing?.trackDeployedFrames`, SanctumWriter.kt) qualifies the
            // track deterministically — independent of onSample memo timing.
            playbackDiagnostics = if (trackDeployedFrames != null) {
                PlaybackDiagnostics(pacing = makePacing(trackDeployedFrames))
            } else {
                PlaybackDiagnostics()
            },
        )

    private fun makeBitPerfectRender(): RenderTruth.PcmRender =
        RenderTruth.PcmRender(
            outputSampleRateHz = 48_000,
            outputBitDepth = 16,
            outputChannelCount = 2,
            payloadFormat = PayloadFormat.S16_LE,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = emptyList(),
            headroomDb = 0f,
            fidelity = RenderFidelity.BIT_PERFECT,
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
        )

    private fun makeCoordinatorWithErrors(errors: List<EngineError>): CoordinatorSnapshot =
        CoordinatorSnapshot(
            hardwareState = HardwareState.NO_DEVICE,
            connectionState = ConnectionState.ABSENT,
            profileState = ProfileState.NOT_SCANNED,
            sessionState = CoordinatorSessionState.ABSENT,
            errors = errors,
        )

    private fun makePacing(trackDeployedFrames: Long): PacingDiagnostics =
        PacingDiagnostics(
            framesEmitted = trackDeployedFrames,
            targetFrames = trackDeployedFrames,
            elapsedMs = 0L,
            framesPerChunk = 1024,
            driftNs = 0L,
            peakDriftNs = 0L,
            peakPositiveDriftNs = 0L,
            positiveDriftOver250usCount = 0L,
            positiveDriftOver500usCount = 0L,
            positiveDriftOver1msCount = 0L,
            positiveDriftOver2msCount = 0L,
            lateChunkCount = 0L,
            emptyReadCount = 0L,
            firstFrameArrivalMs = null,
            preRollFrames = 0L,
            sessionThreadPriority = 0,
            wakeLockHeld = false,
            trackPositionFrames = trackDeployedFrames,
            pipelineDepthFrames = 0L,
            trackDeployedFrames = trackDeployedFrames,
        )

    /**
     * Poll the writer's serialised DAO until a row count matches [expected]
     * (or [timeoutMs] elapses). The writer's collectors run on a single-
     * thread `Dispatchers.IO.limitedParallelism(1)` scope; we cannot
     * `runCurrent()` from outside that scope, so polling is the simplest
     * deterministic-enough synchronisation. Bounded short poll — well
     * within the per-test budget; failure to converge fails the test on the
     * assertion that follows.
     *
     * [targetAxis] dispatches to the axis-specific DAO query; new axes
     * needed by future seam tests get a `when` arm here.
     */
    private suspend fun waitForRowCount(targetAxis: String, expected: Int, timeoutMs: Long = 2_000L) {
        val dao = db.sanctumEventDao()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val count = when (targetAxis) {
                "session_start" -> dao.countSessionStarts()
                "fault" -> dao.countFaults()
                "fidelity" -> dao.selectAllFidelityRows().size
                "session_whole_track" -> dao.countWholeTrackSessions().toInt()
                else -> error("unhandled targetAxis=$targetAxis in test helper")
            }
            if (count >= expected) return
            kotlinx.coroutines.delay(25L)
        }
    }

    /**
     * Block until the writer's `trackTransitions` collector has actually
     * SUBSCRIBED (`subscriptionCount >= 1`), or [timeoutMs] elapses.
     *
     * `transitions` is a replay-0 [MutableSharedFlow]: a value emitted while no
     * collector is subscribed is LOST (extraBufferCapacity only prevents `emit`
     * from suspending — it does not retain values for a future subscriber when
     * replay is 0). Under cold/isolation the writer's
     * `sanctumWriterScope.launch { trackTransitions.collect { … } }` has not yet
     * reached `.collect` when the test thread races to `emit`, so the
     * `session_start` row never lands (got=[], totalSessionStarts=0). Awaiting
     * the subscription first makes the emission deterministically delivered.
     */
    private suspend fun awaitTransitionsSubscribed(timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (transitions.subscriptionCount.value >= 1) return
            kotlinx.coroutines.delay(10L)
        }
    }
}
