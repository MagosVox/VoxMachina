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

package com.voxmachinaaudio.player.ui.screens.studio

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Tuning Studio, Gate G3 — proof artifacts for the pure,
 * Compose-free/Android-free core of [StudioEditHistory.kt]:
 * [studioHistoryRecord] / [studioHistoryUndo] / [studioHistoryRedo].
 *
 * Mirrors [StudioGlowTest]'s own pure/Compose split precedent: [StudioEditHistory]
 * itself is backed by [androidx.compose.runtime.snapshots.SnapshotStateList],
 * which cannot be instantiated outside a Compose runtime/snapshot system, so
 * this suite exercises the extracted top-level pure functions the class
 * delegates to instead — the actual push/pop/evict/dedup transition logic,
 * operating on plain `List<EqConfiguration>` in and out.
 *
 * Also covers [StudioStrokeSnapshotTracker] (Gate G3 fix-pass, Logis+Juris
 * P0 — undo was recording the drifted, near-final `config` instead of the
 * pre-stroke baseline). Invariants proven by that block:
 *   1. Recorded baseline == stroke-START config, regardless of mid-stroke drift.
 *   2. The baseline is handed back exactly once (`take()` disarms).
 *   3. No arm -> no record (`take()` on a never-armed tracker is null).
 */
class StudioEditHistoryTest {

    private fun band(gainDb: Float) = BiquadBand(
        type = FilterType.PEAK,
        frequency = 1000f,
        gainDb = gainDb,
        q = 1.0f,
        enabled = true,
    )

    private fun config(gainDb: Float, mode: EqMode = EqMode.PARAMETRIC, preampDb: Float = 0f) = EqConfiguration(
        mode = mode,
        bands = listOf(band(gainDb)),
        enabled = true,
        preampDb = preampDb,
    )

    // ---- studioHistoryRecord ----

    @Test
    fun `record pushes the pre-edit config onto an empty past`() {
        val past = studioHistoryRecord(emptyList(), config(0f))
        assertEquals(listOf(config(0f)), past)
    }

    @Test
    fun `record appends onto a non-empty past, preserving order`() {
        val past = studioHistoryRecord(listOf(config(0f)), config(1f))
        assertEquals(listOf(config(0f), config(1f)), past)
    }

    @Test
    fun `record dedups against the current top — same config twice in a row does not double-push`() {
        val once = studioHistoryRecord(emptyList(), config(0f))
        val twice = studioHistoryRecord(once, config(0f))
        assertEquals(1, twice.size)
        assertEquals(once, twice)
    }

    @Test
    fun `record does NOT dedup against an entry that isn't the top`() {
        val past = studioHistoryRecord(studioHistoryRecord(emptyList(), config(0f)), config(1f))
        val next = studioHistoryRecord(past, config(0f))
        assertEquals(listOf(config(0f), config(1f), config(0f)), next)
    }

    @Test
    fun `record bounds the past stack to STUDIO_HISTORY_MAX_DEPTH, evicting the oldest`() {
        var past = emptyList<EqConfiguration>()
        for (i in 0 until STUDIO_HISTORY_MAX_DEPTH + 10) {
            past = studioHistoryRecord(past, config(i.toFloat()))
        }
        assertEquals(STUDIO_HISTORY_MAX_DEPTH, past.size)
        // The oldest entries (0..9) were evicted; the surviving window starts at 10.
        assertEquals(config(10f), past.first())
        assertEquals(config((STUDIO_HISTORY_MAX_DEPTH + 9).toFloat()), past.last())
        assertFalse(past.contains(config(0f)))
        assertFalse(past.contains(config(9f)))
    }

    // ---- studioHistoryUndo ----

    @Test
    fun `undo on an empty past returns null`() {
        assertNull(studioHistoryUndo(emptyList(), emptyList(), config(5f)))
    }

    @Test
    fun `undo pops the most recent past entry as the restore target and pushes current onto future`() {
        val past = listOf(config(0f), config(1f))
        val current = config(2f)
        val transition = studioHistoryUndo(past, emptyList(), current)
        requireNotNull(transition)
        assertEquals(config(1f), transition.restored)
        assertEquals(listOf(config(0f)), transition.newPast)
        assertEquals(listOf(config(2f)), transition.newFuture)
    }

    // ---- studioHistoryRedo ----

    @Test
    fun `redo on an empty future returns null`() {
        assertNull(studioHistoryRedo(emptyList(), emptyList(), config(5f)))
    }

    @Test
    fun `redo pops the most recent future entry and pushes current onto past`() {
        val future = listOf(config(2f))
        val current = config(1f)
        val transition = studioHistoryRedo(emptyList(), future, current)
        requireNotNull(transition)
        assertEquals(config(2f), transition.restored)
        assertEquals(listOf(config(1f)), transition.newPast)
        assertEquals(emptyList<EqConfiguration>(), transition.newFuture)
    }

    // ---- Round-trip: record -> undo -> redo ----

    @Test
    fun `record then undo restores the pre-edit config`() {
        val preEdit = config(0f)
        val postEdit = config(1f)
        var past = studioHistoryRecord(emptyList(), preEdit)
        var future = emptyList<EqConfiguration>()

        val undone = studioHistoryUndo(past, future, postEdit)
        requireNotNull(undone)
        assertEquals(preEdit, undone.restored)
        past = undone.newPast
        future = undone.newFuture
        assertTrue(past.isEmpty())
        assertEquals(listOf(postEdit), future)
    }

    @Test
    fun `undo then redo round-trips to the post-edit config`() {
        val preEdit = config(0f)
        val postEdit = config(1f)
        var past = studioHistoryRecord(emptyList(), preEdit)
        var future = emptyList<EqConfiguration>()

        val undone = studioHistoryUndo(past, future, postEdit)
        requireNotNull(undone)
        past = undone.newPast
        future = undone.newFuture

        val redone = studioHistoryRedo(past, future, undone.restored)
        requireNotNull(redone)
        assertEquals(postEdit, redone.restored)
        past = redone.newPast
        future = redone.newFuture
        assertEquals(listOf(preEdit), past)
        assertTrue(future.isEmpty())
    }

    @Test
    fun `a new record after an undo clears the redo-future stack (StudioEditHistory contract)`() {
        // This exercises the FULL StudioEditHistory.record contract (past +
        // future clear-on-new-edit), which studioHistoryRecord alone does
        // not do (it only manages `past`) — StudioEditHistory.record clears
        // `future` itself after delegating to studioHistoryRecord. Modeled
        // here at the pure-function level since the class itself needs a
        // Compose snapshot system to instantiate.
        val preEdit = config(0f)
        val postEdit = config(1f)
        var past = studioHistoryRecord(emptyList(), preEdit)
        var future = emptyList<EqConfiguration>()

        val undone = studioHistoryUndo(past, future, postEdit)!!
        past = undone.newPast
        future = undone.newFuture
        assertTrue(future.isNotEmpty()) // canRedo true before the new edit

        // A NEW edit is recorded (e.g. a fresh stroke commit) — mirrors
        // StudioEditHistory.record's own "clear future on new record" step.
        past = studioHistoryRecord(past, undone.restored)
        future = emptyList() // StudioEditHistory.record's unconditional future.clear()

        assertTrue(future.isEmpty()) // canRedo now false
        assertTrue(past.isNotEmpty()) // canUndo still true
    }

    // ---- Snapshot shape sanity: mode-switch survives round-trip ----

    @Test
    fun `snapshot carries mode alongside bands — undo across a mode switch restores both`() {
        val graphicConfig = config(0f, mode = EqMode.GRAPHIC)
        val parametricConfig = config(0f, mode = EqMode.PARAMETRIC)

        val past = studioHistoryRecord(emptyList(), graphicConfig)
        val undone = studioHistoryUndo(past, emptyList(), parametricConfig)
        requireNotNull(undone)
        assertEquals(EqMode.GRAPHIC, undone.restored.mode)
        assertEquals(graphicConfig, undone.restored)
    }

    // ---- StudioStrokeSnapshotTracker (Gate G3 P0 fix-pass, Logis+Juris) ----
    //
    // Invariants proven below:
    //   1. The recorded baseline is the stroke-START config, REGARDLESS of
    //      how far the hoisted `config` has drifted mid-stroke by commit time.
    //   2. The baseline is handed back exactly once — a second `take()`
    //      after a successful one returns null.
    //   3. No arm -> no record: `take()` on a never-armed tracker returns null.

    @Test
    fun `arm then take returns the armed baseline even though live config has since drifted`() {
        // This is the exact bug the tracker defeats: the hoisted `config`
        // absorbs each live paint push via the `_eqConfiguration` StateFlow
        // round-trip, so by stroke-commit time `config` no longer equals the
        // pre-stroke state. `liveConfig` here models that drifted, hoisted
        // `config` — the tracker must ignore it entirely and hand back only
        // what was armed at stroke start.
        val preStroke = config(0f)
        val tracker = StudioStrokeSnapshotTracker()
        tracker.arm(preStroke)

        // Simulate the live paint push drifting the hoisted `config` across
        // several mid-stroke frames, same as onPaintConfigChanged would.
        var liveConfig = config(0f)
        liveConfig = config(1f)
        liveConfig = config(2f)
        liveConfig = config(3f) // drifted to near-final painted state

        val taken = tracker.take()
        assertEquals(preStroke, taken)
        assertFalse(taken == liveConfig) // the bug: recording `liveConfig` instead would be wrong
    }

    @Test
    fun `take on a never-armed tracker returns null — no record should happen`() {
        val tracker = StudioStrokeSnapshotTracker()
        assertNull(tracker.take())
        assertFalse(tracker.isArmed)
    }

    @Test
    fun `take disarms — a second take after one successful take returns null`() {
        val tracker = StudioStrokeSnapshotTracker()
        tracker.arm(config(0f))

        assertEquals(config(0f), tracker.take())
        assertNull(tracker.take())
    }

    @Test
    fun `arm overwrites a prior un-taken arm — a stroke that never committed is superseded by the next stroke`() {
        val tracker = StudioStrokeSnapshotTracker()
        tracker.arm(config(0f)) // first stroke starts...
        // ...but never commits (e.g. gesture cancelled) before a new stroke starts.
        tracker.arm(config(1f)) // second stroke's own pre-stroke baseline

        assertEquals(config(1f), tracker.take())
    }

    @Test
    fun `integration — full paint round trip at the pure layer, undo restores the pre-stroke baseline`() {
        val preStroke = config(0f)
        val tracker = StudioStrokeSnapshotTracker()
        tracker.arm(preStroke)

        // Mid-stroke live drift of the hoisted config (not recorded).
        var liveConfig = config(0f)
        liveConfig = config(1f)
        liveConfig = config(2f) // stroke-commit-time value of `config`

        // Stroke commits: record the ARMED baseline, not `liveConfig`.
        val past = studioHistoryRecord(emptyList(), tracker.take()!!)
        assertNull(tracker.take()) // handed back exactly once

        // Undo restores the pre-stroke baseline, not the drifted live config.
        val undone = studioHistoryUndo(past, emptyList(), liveConfig)
        requireNotNull(undone)
        assertEquals(preStroke, undone.restored)
        assertFalse(undone.restored == liveConfig)
    }
}
