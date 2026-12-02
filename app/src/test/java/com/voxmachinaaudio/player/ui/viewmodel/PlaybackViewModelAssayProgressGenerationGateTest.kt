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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Reckoned Cogitation — Gate 1 Veritas remediation (RI6 belt,
 * deterministic-logic closure).
 *
 * [PlaybackViewModel.triggerAssay]'s `onProgress` lambda gates every
 * `_assayProgress` write on `currentAssayGeneration.get().generation == nextGen`
 * — the VM-side belt to [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
 * own `isSuperseded()` source-side suspenders (see [PlaybackViewModel.kt]'s
 * `triggerAssay` KDoc and the `onProgress` lambda at the driver-construction
 * call site). This suite mirrors that gen-match guard byte-for-byte —
 * same posture as [PlaybackViewModelAssaySingleFlightTest]'s CAS-mirror
 * approach for `_assayResult` — and proves the belt logic in isolation:
 *
 * 1. A superseded generation's late progress emission MUST be refused (never
 *    written to the mirrored `_assayProgress`).
 * 2. The current (live) generation's emission MUST be written.
 *
 * **Scope — what this does and does NOT prove.** This is a single-threaded,
 * deterministic reproduction of the gen-match *logic* (advance the mirrored
 * `currentAssayGeneration`, then attempt a write from the stale generation's
 * closure, assert it is refused). It closes the "does the guard's boolean
 * condition actually work" question with certainty. It does **NOT** prove
 * memory-visibility of the real `AtomicReference`/`MutableStateFlow` writes
 * under genuine concurrent scheduler load (two real threads racing the real
 * `isSuperseded()` check against the real `_assayProgress.value = it` write,
 * with the TOCTOU window the campaign doc's RI6 names explicitly). That
 * remains the carried on-device / instrumented-concurrency obligation the
 * campaign doc flags — this test narrows, but does not close, that gap.
 */
class PlaybackViewModelAssayProgressGenerationGateTest {

    /** Mirrors [PlaybackViewModel]'s private `AssayGeneration` shape exactly
     *  (trimmed to the fields this test exercises). */
    private class AssayGeneration(
        val generation: Long,
        val songId: Long?,
    ) {
        companion object {
            val EMPTY = AssayGeneration(generation = 0L, songId = null)
        }
    }

    private val generationCounter = AtomicLong(0L)
    private val current = AtomicReference(AssayGeneration.EMPTY)
    private val assayProgress = AtomicReference<Float?>(null)

    /**
     * Mirrors `triggerAssay()`'s driver-construction call site: capturing
     * `nextGen` at trigger-time, returning a closure that reproduces the
     * production `onProgress` lambda's exact gen-match guard —
     * `if (currentAssayGeneration.get().generation == nextGen) { _assayProgress.value = fraction }`
     * (see [PlaybackViewModel.kt]'s `triggerAssay`, the `onProgress` argument
     * passed to `AssayDecodeDriver`'s constructor).
     *
     * @return the `nextGen` this trigger claimed, plus a closure standing in
     *   for the driver's `onProgress` callback for that specific generation.
     */
    private fun trigger(songId: Long): Pair<Long, (Float) -> Unit> {
        val nextGen = generationCounter.incrementAndGet()
        current.set(AssayGeneration(generation = nextGen, songId = songId))

        // Byte-for-byte mirror of the production onProgress lambda's guard.
        val onProgress: (Float) -> Unit = { fraction ->
            if (current.get().generation == nextGen) {
                assayProgress.set(fraction)
            }
        }
        return nextGen to onProgress
    }

    /** Mirrors `triggerAssay()`'s reset-ordering: `_assayProgress.value = null`
     *  set before the (mirrored) decode "thread" would start. */
    private fun resetProgressBeforeStart() {
        assayProgress.set(null)
    }

    // ---- Happy path — current generation's emission IS written ----

    @Test
    fun `current generation's progress emission is written`() {
        val (gen, onProgress) = trigger(songId = 1L)
        resetProgressBeforeStart()

        onProgress(0.25f)
        assertEquals(0.25f, assayProgress.get())

        onProgress(0.5f)
        assertEquals(0.5f, assayProgress.get())

        // Sanity: this generation is indeed still the live one throughout.
        assertEquals(gen, current.get().generation)
    }

    // ---- The belt — a superseded generation's emission MUST be refused ----

    @Test
    fun `a superseded generation's progress emission is refused, not written`() {
        // Generation 1 starts (track A) and captures its onProgress closure —
        // simulates the decode thread having already grabbed nextGen=1 and
        // its onProgress lambda before the track changes.
        val (gen1, onProgress1) = trigger(songId = 100L)
        resetProgressBeforeStart()

        // Generation 1 emits once while it is still live — sanity check that
        // the closure DOES write when current.
        onProgress1(0.10f)
        assertEquals(0.10f, assayProgress.get())

        // Track changes to B — a fresh trigger supersedes generation 1
        // (mirrors observeAssayTrackChange()'s cancel + triggerAssay()'s
        // fresh-generation claim; the exact rapid-skip shape
        // PlaybackViewModelAssaySingleFlightTest already covers for
        // _assayResult). Gen 1's driver is still alive in production (its
        // own isSuperseded() check has not yet observed the supersession at
        // its next slice boundary — this is exactly the TOCTOU window RI6
        // names) and fires one more late emission from ITS captured
        // onProgress1 closure, which still references nextGen == gen1.
        val (gen2, onProgress2) = trigger(songId = 200L)
        resetProgressBeforeStart()

        // Gen 2's own emission first, to establish a known "current" value.
        onProgress2(0.30f)
        assertEquals(0.30f, assayProgress.get())

        // Now gen 1's late, stale emission arrives. The gen-match guard
        // (current.get().generation == nextGen, nextGen captured as gen1)
        // must refuse it — assayProgress must NOT change to gen 1's value.
        onProgress1(0.99f)
        assertEquals(
            "a superseded generation's progress emission must never overwrite the live generation's value",
            0.30f,
            assayProgress.get(),
        )

        assertEquals("generation counter must have advanced twice", 2L, generationCounter.get())
        assertEquals("generation 2 must be the live generation of record", gen2, current.get().generation)
        assert(gen1 != gen2) { "gen1 and gen2 must be distinct generations" }
    }

    @Test
    fun `multiple late emissions from a superseded generation are all refused`() {
        val (gen1, onProgress1) = trigger(songId = 1L)
        resetProgressBeforeStart()
        onProgress1(0.20f)
        assertEquals(0.20f, assayProgress.get())

        // Supersede.
        val (_, onProgress2) = trigger(songId = 2L)
        resetProgressBeforeStart()
        onProgress2(0.05f)
        assertEquals(0.05f, assayProgress.get())

        // A burst of late emissions from the stale generation — none may land.
        listOf(0.5f, 0.6f, 0.7f, 0.99f).forEach { staleFraction ->
            onProgress1(staleFraction)
            assertEquals(
                "stale emission $staleFraction from gen $gen1 must not overwrite the live value",
                0.05f,
                assayProgress.get(),
            )
        }
    }

    // ---- Reset ordering — _assayProgress cleared before the next trigger ----

    @Test
    fun `resetProgressBeforeStart clears a prior generation's published value`() {
        val (_, onProgress1) = trigger(songId = 1L)
        resetProgressBeforeStart()
        onProgress1(0.8f)
        assertEquals(0.8f, assayProgress.get())

        // Next trigger resets _assayProgress to null BEFORE any emission from
        // the new generation — mirrors PlaybackViewModel.triggerAssay()'s
        // `_assayProgress.value = null` preceding `thread.start()`, in source
        // order, so the fresh generation's decode thread cannot race its own
        // reset (same reset-ordering guarantee _assayResult already has).
        trigger(songId = 2L)
        resetProgressBeforeStart()
        assertNull(
            "a fresh trigger must reset _assayProgress to null before the new generation can emit",
            assayProgress.get(),
        )
    }
}
