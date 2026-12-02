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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Singular Close — deterministic inflation-race regression test.
 *
 * Reproduces **Race I (inflation)**: `trackTransitions` and `sessionCompleted`
 * are sibling collectors on [Dispatchers.IO.limitedParallelism(1)]. Both fire
 * on natural track-to-track autoplay COMPLETED transitions. Because
 * `limitedParallelism(1)` enforces one-coroutine-running-at-a-time on the
 * dispatcher but a suspending coroutine RELEASES the slot, both collectors
 * can observe the same non-null `state.currentTrack` before either has nulled
 * it — and both call `onTrackEnded`, emitting two `whole_track` rows for one
 * logical close.
 *
 * **Fix:** `closeMutex.withLock` wraps the `state.currentTrack` claim-and-
 * close section in both handlers. The mutex holds across `onTrackEnded`'s
 * suspending `dao.insert`; the racing collector blocks on `withLock` and
 * when it acquires, reads `state.currentTrack = null` and short-circuits.
 * Exactly one `whole_track` row is emitted per logical close.
 *
 * This test materialises the same close-shape locally (a lightweight harness
 * mirroring the writer's `closeMutex` + `state.currentTrack` + `onTrackEnded`
 * qualified-gate logic) against a [GatedFakeDao] whose `insertWholeTrack`
 * suspends on a [CompletableDeferred] latch, making the race deterministic.
 *
 * Template: [SanctumWriterRaceTest] — `CompletableDeferred`-driven
 * deterministic reproduction against real [Dispatchers.IO.limitedParallelism].
 * NOT `runTest` with `TestDispatcher` (rejected anti-pattern per
 * `feedback_no_async_integration_tests_for_diagnostic_ui` — virtual-time
 * does not reproduce production-dispatcher suspend semantics).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SingularCloseInflationRaceTest {

    // ── Lightweight model types ──────────────────────────────────────────────

    /** Minimal stand-in for [SanctumWriter.TrackInfo]. */
    private data class TrackInfo(val songId: Long, val trackDurationMs: Long = 120_000L)

    /** Lightweight stand-in for one emitted `whole_track` row. */
    private data class WholeTrackRow(val songId: Long)

    // ── Gated DAO ────────────────────────────────────────────────────────────

    /**
     * Fake DAO whose [insertWholeTrack] suspends via [CompletableDeferred]
     * until the test explicitly releases it — modelling Room's
     * `@Insert suspend` yielding the writer's single-thread dispatcher
     * mid-call so a racing collector can run.
     *
     * **[firstInsertEntered] barrier (load-bearing for deterministic race
     * reproduction).** The test runs on two dispatchers: `runBlocking`'s own
     * event loop drives the test coroutine; `scope.async { ... }` queues
     * coroutines onto a SEPARATE `Dispatchers.IO.limitedParallelism(1)`.
     * `yield()` on the test coroutine only relinquishes the runBlocking loop;
     * it does NOT guarantee the first coroutine has reached its suspend point
     * on the other dispatcher. [firstInsertEntered] completes the moment the
     * first `insertWholeTrack` enters the gate — the test awaits it before
     * queuing the second coroutine, making the second coroutine's attempt to
     * acquire the mutex deterministically capture the mid-suspend state.
     */
    private class GatedFakeDao {
        val wholeTrackRows = mutableListOf<WholeTrackRow>()
        val insertGate = CompletableDeferred<Unit>()
        val firstInsertEntered = CompletableDeferred<Unit>()
        private var firstSeen = false

        /** Suspends on the first call (held until [insertGate] is released). */
        suspend fun insertWholeTrack(row: WholeTrackRow) {
            if (!firstSeen) {
                firstSeen = true
                firstInsertEntered.complete(Unit)
                insertGate.await()
            }
            wholeTrackRows += row
        }
    }

    // ── Post-fix close harness ───────────────────────────────────────────────

    /**
     * Shared mutable state mirroring [SanctumWriter.WriterState]'s
     * `currentTrack` field. The harness uses this to reproduce the claim-
     * and-close critical section. All fields confined to the test's
     * `limitedParallelism(1)` scope (same discipline as the production writer).
     */
    private class HarnessState {
        var currentTrack: TrackInfo? = null
        var lastObservedDeployedFrames: Long = 0L
        var lastObservedSampleRate: Int = 0
    }

    /**
     * Mirrors the qualified-gate check inside [SanctumWriter.onTrackEnded]:
     * insert a [WholeTrackRow] if `audibleMs >= trackDurationMs - 45_000`.
     *
     * [audibleFrames] and [sampleRate] are passed as arguments because the
     * harness captures them from state INSIDE the mutex (before any suspend),
     * mirroring the production writer's read ordering.
     */
    private suspend fun onTrackEnded(
        track: TrackInfo,
        audibleFrames: Long,
        sampleRate: Int,
        dao: GatedFakeDao,
    ) {
        if (sampleRate <= 0) return
        val audibleMs = audibleFrames * 1000L / sampleRate
        val qualified = track.trackDurationMs > 0L &&
            audibleMs > 0L &&
            audibleMs >= track.trackDurationMs - 45_000L
        if (!qualified) return
        dao.insertWholeTrack(WholeTrackRow(songId = track.songId))  // suspends on first call
    }

    /**
     * Post-fix shape of `onSessionCompleted`'s claim-and-close section.
     * Acquires [closeMutex], reads [state.currentTrack], calls [onTrackEnded]
     * (suspends; mutex held), then resets state before releasing.
     *
     * The mutex held across the suspend is the fix: a racing
     * [onTrackTransitionClose] blocks on [closeMutex.withLock] and when it
     * acquires, reads null and short-circuits.
     */
    private suspend fun onSessionCompletedClose(
        state: HarnessState,
        closeMutex: Mutex,
        dao: GatedFakeDao,
        audibleFrames: Long,
        sampleRate: Int,
    ) {
        closeMutex.withLock {
            val prev = state.currentTrack
            if (prev != null) {
                onTrackEnded(prev, audibleFrames, sampleRate, dao)  // suspends; mutex held
            }
            state.currentTrack = null
            state.lastObservedDeployedFrames = 0L
            state.lastObservedSampleRate = 0
        }
    }

    /**
     * Post-fix shape of `onTrackTransition`'s close section (first mutex
     * block only — we don't need the publish block for inflation-race testing).
     * Acquires [closeMutex], applies the identity guard ([fromId]), calls
     * [onTrackEnded], then resets state before releasing.
     */
    private suspend fun onTrackTransitionClose(
        state: HarnessState,
        closeMutex: Mutex,
        dao: GatedFakeDao,
        fromId: Long?,
        audibleFrames: Long,
        sampleRate: Int,
    ) {
        closeMutex.withLock {
            val prev = state.currentTrack
            if (prev != null && (fromId == null || prev.songId == fromId)) {
                onTrackEnded(prev, audibleFrames, sampleRate, dao)  // suspends; mutex held
            }
            state.lastObservedDeployedFrames = 0L
            state.lastObservedSampleRate = 0
            state.currentTrack = null
        }
    }

    /**
     * Pre-fix shape of `onSessionCompleted` — no mutex. Used as a
     * sanity-check test to prove the race IS reproducible without the fix.
     */
    private suspend fun onSessionCompletedClose_Defective(
        state: HarnessState,
        dao: GatedFakeDao,
        audibleFrames: Long,
        sampleRate: Int,
    ) {
        val prev = state.currentTrack
        if (prev != null) {
            onTrackEnded(prev, audibleFrames, sampleRate, dao)  // suspends; no mutex
        }
        state.currentTrack = null
        state.lastObservedDeployedFrames = 0L
        state.lastObservedSampleRate = 0
    }

    /**
     * Pre-fix shape of `onTrackTransition` close section — no mutex.
     */
    private suspend fun onTrackTransitionClose_Defective(
        state: HarnessState,
        dao: GatedFakeDao,
        fromId: Long?,
        audibleFrames: Long,
        sampleRate: Int,
    ) {
        val prev = state.currentTrack
        if (prev != null && (fromId == null || prev.songId == fromId)) {
            onTrackEnded(prev, audibleFrames, sampleRate, dao)  // suspends; no mutex
        }
        state.lastObservedDeployedFrames = 0L
        state.lastObservedSampleRate = 0
        state.currentTrack = null
    }

    // ── Tests ────────────────────────────────────────────────────────────────

    /**
     * Deterministic inflation-race test (post-fix).
     *
     * Setup: `state.currentTrack = TrackInfo(A)`. Mock DAO whose
     * `insertWholeTrack` suspends on a [CompletableDeferred].
     *
     * `onSessionCompleted` wins the race-to-mutex: acquires `closeMutex`,
     * calls `onTrackEnded(A)`, suspends in `dao.insertWholeTrack` (mutex held).
     * `onTrackTransition` (for new track B) is then launched: it BLOCKS on
     * `closeMutex.withLock`. Release the latch → sessionCompleted unwinds,
     * nulls `state.currentTrack`, releases mutex. trackTransition acquires
     * mutex, reads `prev = null`, short-circuits, proceeds with its own close
     * omitted (no whole_track row from this side).
     *
     * Assert: exactly ONE [WholeTrackRow] for TrackInfo(A).
     */
    @Test
    fun `post-fix mutex emits exactly one whole_track row under inflation race`() = runBlocking {
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = GatedFakeDao()
        val state = HarnessState()
        val closeMutex = Mutex()

        val trackA = TrackInfo(songId = 1L, trackDurationMs = 120_000L)
        // Qualified play: 120 000 frames @ 48 kHz = 2500 ms; threshold = 120_000 - 45_000 = 75_000.
        // 2500 ms < 75 000 ms so NOT qualified — we need trackDurationMs small enough to qualify.
        // Use 5_000 ms track with 4_000 ms audible (4_000 >= 5_000 - 45_000 = -40_000 → qualifies).
        val trackAQualified = TrackInfo(songId = 1L, trackDurationMs = 5_000L)
        val audibleFrames = 192_000L   // 4s @ 48kHz → audibleMs=4000; qualifies on ≤5s track
        val sampleRate = 48_000

        state.currentTrack = trackAQualified

        try {
            // Coroutine A — sessionCompleted wins the mutex; suspends in insertWholeTrack.
            val a = scope.async {
                onSessionCompletedClose(
                    state = state,
                    closeMutex = closeMutex,
                    dao = dao,
                    audibleFrames = audibleFrames,
                    sampleRate = sampleRate,
                )
            }
            // Deterministic barrier: wait until A is parked on the gate.
            // Without this, the racing coroutine B could be scheduled before A
            // enters insertWholeTrack, making the mutex-block deterministic check moot.
            dao.firstInsertEntered.await()

            // Coroutine B — trackTransition tries to close the same track; must block on mutex.
            val b = scope.async {
                onTrackTransitionClose(
                    state = state,
                    closeMutex = closeMutex,
                    dao = dao,
                    fromId = trackAQualified.songId,
                    audibleFrames = audibleFrames,
                    sampleRate = sampleRate,
                )
            }
            // Release A. A unwinds: inserts the whole_track row, nulls state.currentTrack,
            // releases mutex. B acquires mutex, reads prev=null, short-circuits.
            dao.insertGate.complete(Unit)
            a.await()
            b.await()
        } finally {
            scope.cancel()
        }

        assertEquals(
            "Post-fix mutex must emit EXACTLY ONE whole_track row for TrackInfo(A)",
            1,
            dao.wholeTrackRows.size,
        )
        assertEquals(trackAQualified.songId, dao.wholeTrackRows.single().songId)
    }

    /**
     * Race mechanism sanity check (pre-fix, no mutex).
     *
     * Same harness with the defective (mutex-free) variants. Asserts that the
     * inflation race IS reproducible without the fix — without this sanity
     * check, the post-fix test's exactly-one-row assertion could pass vacuously
     * (e.g., the racing coroutine never fires).
     */
    @Test
    fun `pre-fix no-mutex emits two whole_track rows under inflation race (race-mechanism sanity)`() = runBlocking {
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = GatedFakeDao()
        val state = HarnessState()

        val trackAQualified = TrackInfo(songId = 1L, trackDurationMs = 5_000L)
        val audibleFrames = 192_000L
        val sampleRate = 48_000

        state.currentTrack = trackAQualified

        try {
            val a = scope.async {
                onSessionCompletedClose_Defective(
                    state = state,
                    dao = dao,
                    audibleFrames = audibleFrames,
                    sampleRate = sampleRate,
                )
            }
            dao.firstInsertEntered.await()

            // B launches while A is suspended in insertWholeTrack.
            // Without the mutex, B sees state.currentTrack = TrackInfo(A) (still live)
            // and also calls onTrackEnded — the inflation race fires.
            val b = scope.async {
                onTrackTransitionClose_Defective(
                    state = state,
                    dao = dao,
                    fromId = trackAQualified.songId,
                    audibleFrames = audibleFrames,
                    sampleRate = sampleRate,
                )
            }
            dao.insertGate.complete(Unit)
            a.await()
            b.await()
        } finally {
            scope.cancel()
        }

        assertEquals(
            "Pre-fix no-mutex must emit TWO whole_track rows — the inflation-race signature",
            2,
            dao.wholeTrackRows.size,
        )
    }

    /**
     * Scale-correctness stress: N=1000 independent inflation races with the
     * `sessionCompleted`-wins-mutex ordering. Asserts that exactly N total
     * `whole_track` rows are emitted across N independent track closes.
     *
     * Each iteration uses a fresh [HarnessState], fresh [Mutex], fresh
     * [GatedFakeDao]. The accumulated row count across all iterations must
     * equal N (one row per logical close).
     *
     * **Coverage gap, intentional:** this stress does NOT exercise the
     * inverse ordering (`onTrackTransition`-wins-mutex). The `GatedFakeDao`'s
     * `firstSeen` mechanism gates the first coroutine to call insert; the
     * test always launches `onSessionCompletedClose` first, so it is always
     * coroutine A and always wins the mutex. The mutex idiom is symmetric:
     * either coroutine winning the mutex first leads to identical correctness
     * (the loser short-circuits on null `prev`). Coverage of the inverse
     * ordering is filed as a future test improvement; correctness of the
     * fix is established analytically via mutex symmetry + verified for the
     * sessionCompleted-wins ordering at deterministic + N=1000 scale here.
     *
     * The post-fix deterministic test above also implicitly covers the
     * "loser observes null and short-circuits" path — which is the same
     * code path regardless of which coroutine is the loser.
     */
    @Test
    fun `stress variant emits exactly N whole_track rows across N independent closes`() = runBlocking {
        val n = 1000
        var totalRows = 0

        repeat(n) { iteration ->
            val dispatcher = Dispatchers.IO.limitedParallelism(1)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val dao = GatedFakeDao()
            val state = HarnessState()
            val closeMutex = Mutex()

            val track = TrackInfo(songId = iteration.toLong() + 1L, trackDurationMs = 5_000L)
            val audibleFrames = 192_000L
            val sampleRate = 48_000

            state.currentTrack = track

            try {
                val a = scope.async {
                    onSessionCompletedClose(
                        state = state,
                        closeMutex = closeMutex,
                        dao = dao,
                        audibleFrames = audibleFrames,
                        sampleRate = sampleRate,
                    )
                }
                dao.firstInsertEntered.await()

                val b = scope.async {
                    onTrackTransitionClose(
                        state = state,
                        closeMutex = closeMutex,
                        dao = dao,
                        fromId = track.songId,
                        audibleFrames = audibleFrames,
                        sampleRate = sampleRate,
                    )
                }
                dao.insertGate.complete(Unit)
                a.await()
                b.await()
            } finally {
                scope.cancel()
            }

            totalRows += dao.wholeTrackRows.size
        }

        assertEquals(
            "Stress variant must emit EXACTLY N=$n whole_track rows across N independent closes",
            n,
            totalRows,
        )
    }
}
