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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sanctum Invariant Property Tests — generated writer-event sequences.
 *
 * Generates pseudo-random [WriterEventSequence]s from a range of seeds and asserts
 * that core spine invariants hold across the generated space. Failures are
 * shrunk by [SequenceShrinker] to the minimal reproducing subsequence.
 *
 * Per [memory/feedback_no_async_integration_tests_for_diagnostic_ui.md] —
 * the simulation runs purely on the JVM against [SimulatedWriterState]; no Room,
 * no coroutines, no Android. Room/DAO integration is covered by the
 * androidTest suite.
 *
 * **Architecture note.** Earlier revisions of this suite asserted accumulator-
 * style invariants tied to the burned `SanctumChronicler`'s engine_counters
 * surface (bpStreakCurrent ≤ bpStreakBest, recoverableFaultCount monotonicity,
 * etc.). Under the Rite of the Tributary Sanctum (rev6.4.1) the spine carries
 * no such accumulators — every laurel reduces over the event-log rows on the
 * read side. The property surface here therefore asserts SPINE-shape
 * invariants ([SanctumPropertyTestHarness.checkInvariants]): row-time ordering,
 * session/start row pairing, fault watermark monotonicity, axis vocabulary
 * closure, session-attribute bit-mask containment.
 */
class SanctumInvariantPropertyTest {

    companion object {
        private const val SEED_START = 1L
        private const val SEED_COUNT = 200
        private const val SEQUENCE_LENGTH = 40
    }

    @Test
    fun `property — all invariants hold across 200 generated sequences`() {
        val allViolations = mutableListOf<String>()

        for (seedOffset in 0 until SEED_COUNT) {
            val seed = SEED_START + seedOffset
            val seq = WriterEventGenerator.generate(seed = seed, length = SEQUENCE_LENGTH)

            val allInvariantsHold = { s: WriterEventSequence ->
                checkInvariants(replaySequence(s)).isEmpty()
            }

            if (!allInvariantsHold(seq)) {
                val shrunk = SequenceShrinker.shrink(seq, allInvariantsHold)
                val violations = checkInvariants(replaySequence(shrunk))
                val msg = buildString {
                    appendLine("SEED=$seed: invariant(s) violated")
                    appendLine("  Original length : ${seq.events.size}")
                    appendLine("  Shrunken length : ${shrunk.events.size}")
                    appendLine("  Shrunken events : ${shrunk.events}")
                    violations.forEach { appendLine("  $it") }
                }
                allViolations += msg
            }
        }

        assertTrue(
            buildString {
                appendLine("${allViolations.size} seed(s) produced invariant violations:")
                allViolations.forEach { appendLine(it) }
            },
            allViolations.isEmpty(),
        )
    }

    @Test
    fun `property — fault watermark stays strictly monotonic across 100 error-heavy sequences`() {
        val violations = mutableListOf<String>()
        for (i in 0 until 100) {
            val seed = 20_000L + i
            val rng = kotlin.random.Random(seed)
            var nextId = 1L
            val events = mutableListOf<WriterEvent>()
            repeat(30) {
                if (rng.nextInt(3) == 0) {
                    val count = rng.nextInt(1, 5)
                    val ids = (0 until count).map { nextId++ }
                    events += WriterEvent.EngineErrors(ids)
                } else {
                    events += WriterEvent.Sample(
                        fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER",
                        codec = "FLAC", deviceKey = null, eqValue = null,
                        resampled = false, bitDepth = 24, deviceName = null,
                        deployedFrames = 480_000L, sampleRate = 48_000,
                    )
                }
            }
            val state = replaySequence(WriterEventSequence(seed, events))
            val faultIds = state.faultRows.mapNotNull { it.intValue }
            val sorted = faultIds.toSortedSet().toList()
            if (faultIds != sorted) {
                violations += "SEED=$seed: faultIds=$faultIds not strictly increasing"
            }
        }
        assertTrue(
            "Fault watermark violated monotonicity:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `property — session row count never exceeds session_start count across 100 transition-heavy sequences`() {
        val violations = mutableListOf<String>()
        for (i in 0 until 100) {
            val seed = 30_000L + i
            val rng = kotlin.random.Random(seed)
            val events = mutableListOf<WriterEvent>()
            var songId = 1L
            repeat(30) {
                events += WriterEvent.Sample(
                    fidelity = "BIT_PERFECT", renderRoute = "PCM_INTEGER",
                    codec = "FLAC", deviceKey = null, eqValue = null,
                    resampled = false, bitDepth = 24, deviceName = null,
                    deployedFrames = if (rng.nextBoolean()) 48_000L * 60L else 0L,
                    sampleRate = 48_000,
                    dwellMs = rng.nextLong(100L, 500L),
                )
                events += WriterEvent.TrackTransition(
                    newSongId = songId++,
                    newTrackDurationMs = 60_000L,
                )
            }
            val state = replaySequence(WriterEventSequence(seed, events))
            if (state.sessionRows.size > state.sessionStartRows.size) {
                violations += "SEED=$seed: sessions=${state.sessionRows.size} > starts=${state.sessionStartRows.size}"
            }
        }
        assertTrue(
            "session vs session_start invariant violated:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    // ── Wider Measure G2.5 — monotonic-rank-with-monotonic-input invariants ──
    // For each new ladder axis: given strictly increasing input values that span
    // each rank boundary, the classSortKey of the earned rank must be non-increasing
    // (higher class = lower sort key) and the rank index must be non-decreasing.

    private fun assertMonotonicRankWithMonotonicInput(axis: LadderAxis, inputs: List<Long>) {
        var prevRankIdx = -1
        for (v in inputs) {
            val rank = axis.evaluate(v) ?: continue
            val rankIdx = axis.ranks.indexOf(rank)
            assertTrue(
                "${axis.axisId}: rank index must be non-decreasing; got $rankIdx after $prevRankIdx at input $v",
                rankIdx >= prevRankIdx,
            )
            prevRankIdx = rankIdx
        }
    }

    @Test
    fun `property — twilight_watch rank is monotonically non-decreasing with increasing input`() {
        val inputs = (0..20).map { LaurelCatalog.hoursToMs(it * 300.0) }
        assertMonotonicRankWithMonotonicInput(LaurelCatalog.twilightWatch, inputs)
    }

    @Test
    fun `property — disciplined_hand rank is monotonically non-decreasing with increasing input`() {
        // Step through 0..10000 bp in 500-step increments
        val inputs = (0..20).map { it * 500L }
        assertMonotonicRankWithMonotonicInput(LaurelCatalog.disciplinedHand, inputs)
    }

    @Test
    fun `property — unhastened rank is monotonically non-decreasing with increasing input`() {
        val inputs = (0..20).map { it * 500L }
        assertMonotonicRankWithMonotonicInput(LaurelCatalog.unhastened, inputs)
    }

    @Test
    fun `property — full_cycle rank is monotonically non-decreasing with increasing input`() {
        val inputs = (0..20).map { LaurelCatalog.hoursToMs(it * 1.0) }
        assertMonotonicRankWithMonotonicInput(LaurelCatalog.fullCycle, inputs)
    }

    @Test
    fun `property — cantors_anchor rank is monotonically non-decreasing with increasing input`() {
        val inputs = (0..20).map { it * 55L }
        assertMonotonicRankWithMonotonicInput(LaurelCatalog.cantorsAnchor, inputs)
    }

    @Test
    fun `property — all five new axes have strictly ascending thresholds (regression pin)`() {
        val newAxes = listOf(
            LaurelCatalog.twilightWatch,
            LaurelCatalog.disciplinedHand,
            LaurelCatalog.unhastened,
            LaurelCatalog.fullCycle,
            LaurelCatalog.cantorsAnchor,
        )
        newAxes.forEach { axis ->
            val thresholds = axis.ranks.map { it.threshold }
            assertEquals(
                "${axis.axisId}: thresholds must be strictly ascending",
                thresholds.sorted(),
                thresholds,
            )
            assertEquals(
                "${axis.axisId}: thresholds must have no duplicates",
                thresholds.distinct(),
                thresholds,
            )
        }
    }
}
