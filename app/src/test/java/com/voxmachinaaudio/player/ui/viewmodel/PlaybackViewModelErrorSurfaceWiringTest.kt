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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WIRING-level proof artifact for the Gate 3 merge cure (Logis P0).
 *
 * [PlaybackViewModelMergeCoordinatorErrorsTest] pins the pure [mergeCoordinatorErrors]
 * contract — but a revert of the collector line itself
 * (`_errors.update { mergeCoordinatorErrors(...) }` back to the defective
 * `_errors.value = errors`) would pass every pure-function test. This suite closes
 * that hole by exercising the LIVE collector coroutines — the same code
 * [PlaybackViewModel.bindService] launches — in a REAL [PlaybackViewModel] instance:
 *
 *   entrypoint (real flow emissions)
 *     → [PlaybackViewModel.launchErrorSurfaceCollectors] (the production collectors,
 *       extracted verbatim from `bindService` and called by it with the real
 *       engine/service sources)
 *     → boundary (public [PlaybackViewModel.errors] StateFlow).
 *
 * Seam honesty: JVM tests cannot construct [com.voxmachinaaudio.player.service.PlaybackService]
 * (a final Android `Service` whose `engine` is a live [com.voxmachinaaudio.player.engine.PlaybackEngine]),
 * so the flows are injected through the internal seam — the codebase's established
 * `bind...ForTest` posture. What remains unproven here is only the one-line call in
 * `bindService` that passes `eng.playbackDiagnostics` / `service.downloadErrorFlow` /
 * `service.hereticalErrorFlow` / `service.clearHereticalErrorsFlow` into the seam;
 * everything downstream of that call — the collector coroutines, the merge, the
 * appends, the clear, and the public boundary — is the production code under test.
 *
 * Determinism: single [UnconfinedTestDispatcher] shared by [runTest] and
 * [Dispatchers.setMain] (the `viewModelScope` dispatcher), drained via
 * [advanceUntilIdle]. No real timing, no sleeps — per the sibling fixture idiom
 * ([PlaybackViewModelManageDuplicatesCombineTest]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelErrorSurfaceWiringTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---------------------------------------------------------------------------
    // Fixture — real VM, injected flow sources (same shapes as the production ones:
    // diagnostics is a StateFlow like PlaybackEngine.playbackDiagnostics; the three
    // service flows are replay=0 SharedFlows like PlaybackService's).
    // ---------------------------------------------------------------------------

    private class Harness {
        val vm = PlaybackViewModel()
        val diagnostics = MutableStateFlow(PlaybackDiagnostics())
        val downloadErrors = MutableSharedFlow<EngineError>(replay = 0, extraBufferCapacity = 8)
        val hereticalErrors = MutableSharedFlow<EngineError>(replay = 0, extraBufferCapacity = 8)
        val clearHereticalErrors = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)

        init {
            vm.launchErrorSurfaceCollectors(
                diagnostics = diagnostics,
                downloadErrors = downloadErrors,
                hereticalErrors = hereticalErrors,
                clearHereticalErrors = clearHereticalErrors,
            )
        }

        /** Emits a coordinator diagnostics update carrying exactly [errors]. */
        fun emitCoordinatorErrors(errors: List<EngineError>) {
            diagnostics.value = PlaybackDiagnostics(
                coordinator = CoordinatorSnapshot.EMPTY.copy(errors = errors),
            )
        }
    }

    private fun coordinatorError(id: Long, code: String = "E01") = EngineError(
        id = id,
        code = code,
        summary = "Coordinator error [$code]",
    )

    private fun downloadError(id: Long) = EngineError(
        id = id,
        code = "E16",
        summary = "Unverifiable fidelity [E16]",
        downloadFailureReason = DownloadFailureReason.MimeUnverifiable(
            advertised = "audio/flac",
            serverFriendlyName = "Music Vault",
            trackDisplayName = "Dawn.flac",
        ),
    )

    private fun hereticalError(id: Long, code: String = "H01") = EngineError(
        id = id,
        code = code,
        summary = "Heretical session error [$code]",
    )

    // ---------------------------------------------------------------------------
    // Scenario A: bridge-appended entry + coordinator emission → BOTH at the boundary
    // ---------------------------------------------------------------------------

    @Test
    fun `download bridge entry and coordinator entry both reach the public errors boundary`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            // Entrypoint 1: download-origin EngineError through the download-flow seam.
            h.downloadErrors.emit(downloadError(id = 1_000_000_000L))
            advanceUntilIdle()
            assertEquals(listOf(1_000_000_000L), h.vm.errors.value.map { it.id })

            // Entrypoint 2: coordinator diagnostics update carrying a DIFFERENT error.
            h.emitCoordinatorErrors(listOf(coordinatorError(id = 42L)))
            advanceUntilIdle()

            // Boundary: public StateFlow contains BOTH.
            val boundary = h.vm.errors.value
            assertTrue(
                "Coordinator entry must be present at the boundary",
                boundary.any { it.id == 42L },
            )
            assertTrue(
                "Download bridge entry must SURVIVE the coordinator emission " +
                    "(the defect class: `_errors.value = errors` drops it)",
                boundary.any { it.id == 1_000_000_000L && it.downloadFailureReason != null },
            )
            assertEquals(2, boundary.size)

            // 1A single-latest typed error tracks the coordinator surface only.
            assertEquals(42L, h.vm.engineError.value?.id)

            h.vm.cancelScopeChildrenForTest()
        }

    @Test
    fun `heretical bridge entry survives a coordinator emission at the boundary`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            h.hereticalErrors.emit(hereticalError(id = 7L))
            advanceUntilIdle()
            h.emitCoordinatorErrors(listOf(coordinatorError(id = 42L)))
            advanceUntilIdle()

            val boundary = h.vm.errors.value
            assertTrue(boundary.any { it.id == 7L && it.code == "H01" })
            assertTrue(boundary.any { it.id == 42L })
            assertEquals(2, boundary.size)

            h.vm.cancelScopeChildrenForTest()
        }

    // ---------------------------------------------------------------------------
    // Scenario B: revert-detector — bridge entries persist across N coordinator
    // emissions. This is the assertion that FAILS if the collector regresses from
    // `_errors.update { mergeCoordinatorErrors(...) }` to `_errors.value = errors`.
    // ---------------------------------------------------------------------------

    @Test
    fun `bridge entries persist across N distinct coordinator emissions`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            h.downloadErrors.emit(downloadError(id = 1_000_000_000L))
            h.hereticalErrors.emit(hereticalError(id = 7L))
            advanceUntilIdle()

            // N distinct coordinator emissions (distinct so distinctUntilChanged
            // passes each one through to the collector body).
            for (n in 1L..5L) {
                h.emitCoordinatorErrors(listOf(coordinatorError(id = 100L + n)))
                advanceUntilIdle()

                val boundary = h.vm.errors.value
                assertTrue(
                    "After coordinator emission #$n the download bridge entry must " +
                        "still be present — its only removal path is explicit dismissal",
                    boundary.any { it.id == 1_000_000_000L },
                )
                assertTrue(
                    "After coordinator emission #$n the heretical bridge entry must " +
                        "still be present — its only removal paths are per-id dismissal " +
                        "and the V.6-D10c clear signal",
                    boundary.any { it.id == 7L },
                )
                // Coordinator subset is replaced wholesale each emission — the stale
                // coordinator entry from emission #(n-1) is gone, no accumulation.
                assertEquals(
                    "Boundary = 1 live coordinator entry + 2 preserved bridge entries",
                    3, boundary.size,
                )
                assertTrue(boundary.any { it.id == 100L + n })
            }

            // An EMPTY coordinator emission (all engine errors cleared) must not
            // clobber the bridge entries either.
            h.emitCoordinatorErrors(emptyList())
            advanceUntilIdle()
            assertEquals(listOf(1_000_000_000L, 7L), h.vm.errors.value.map { it.id })

            h.vm.cancelScopeChildrenForTest()
        }

    // ---------------------------------------------------------------------------
    // Scenario C: the lawful removal paths still function through the live wiring
    // ---------------------------------------------------------------------------

    @Test
    fun `clear signal purges heretical entries but preserves download entries`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            h.hereticalErrors.emit(hereticalError(id = 7L))
            h.downloadErrors.emit(downloadError(id = 1_000_000_000L))
            advanceUntilIdle()
            assertEquals(2, h.vm.errors.value.size)

            // V.6-D10c flip-to-USB clear: SOLE bulk removal path for H-prefix entries.
            h.clearHereticalErrors.emit(Unit)
            advanceUntilIdle()

            assertEquals(listOf(1_000_000_000L), h.vm.errors.value.map { it.id })

            h.vm.cancelScopeChildrenForTest()
        }

    @Test
    fun `re-emitted bridge errors are deduplicated by id through the live collectors`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            val dl = downloadError(id = 1_000_000_000L)
            h.downloadErrors.emit(dl)
            h.downloadErrors.emit(dl) // replay — idempotent append
            h.hereticalErrors.emit(hereticalError(id = 7L))
            h.hereticalErrors.emit(hereticalError(id = 7L))
            advanceUntilIdle()

            assertEquals(listOf(1_000_000_000L, 7L), h.vm.errors.value.map { it.id })

            h.vm.cancelScopeChildrenForTest()
        }
}
