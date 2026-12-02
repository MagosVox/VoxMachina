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

import androidx.compose.runtime.Stable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration

/**
 * Stroke-level undo/redo history over [EqConfiguration] (value shape
 * from `EqScreen.kt:269 savedGraphicBands`).
 *
 * **Snapshot shape: the whole [EqConfiguration], not just a `(List<BiquadBand>,
 * preamp)` pair.** This history snapshots every
 * field — `bands`, `preampDb`, `mode`, `enabled`, `userHeadroomDb` — compared
 * by data-class structural equality. Rationale: [TuningStudioShell]'s mode-switch commit
 * path (`applyModeSwitch`) REGENERATES `bands` for the target mode
 * ([com.voxmachinaaudio.player.ui.screens.eq.generateBands]) — a mode
 * switch is itself one of the choke points this stack must be able to undo.
 * If the snapshot carried only `(bands, preamp)`, undoing past a mode switch
 * would restore the PRE-switch band list under the POST-switch `mode`, a
 * mode/bands mismatch that [FrequencyResponseCurve] and the palette's mode
 * chips would render as EITHER stale-looking bands under the new mode's
 * generation scheme OR (worse) bands whose shape doesn't match what
 * `EqMode.PARAMETRIC`/`GRAPHIC` expects. Carrying the full [EqConfiguration]
 * is a strict superset of the `(bands, preamp)` pair and is the only shape that makes undo
 * correct across a mode-switch commit. `enabled` is carried along for the
 * same "restore the whole committed record" reason, even though no choke
 * point in this gate flips it.
 *
 * ## Observable-state idiom
 *
 * Mirrors [StudioGlowController]'s split exactly: a `@Stable` class backed by
 * [androidx.compose.runtime.snapshots.SnapshotStateList] so `canUndo`/`canRedo`
 * reads recompose the palette's undo/redo [androidx.compose.material3.IconButton]s,
 * acquired once per session via [rememberStudioEditHistory] (same
 * `remember { ... }`-once shape as [rememberStudioGlowController]). Because a
 * `SnapshotStateList`-backed class cannot be instantiated outside a Compose
 * runtime/snapshot system, the actual push/pop/evict/dedup TRANSITION LOGIC is
 * extracted to the pure, JVM-testable top-level functions below
 * ([studioHistoryRecord], [studioHistoryUndo], [studioHistoryRedo]) operating
 * on a plain `List<EqConfiguration>` — [StudioEditHistoryTest] exercises
 * THOSE directly, mirroring [StudioGlowTest]'s pure/Compose split (that file's
 * own KDoc precedent: "no JVM Compose harness in this repo"). [StudioEditHistory]
 * itself is a thin imperative wrapper that calls the pure functions and
 * replaces its `SnapshotStateList` contents with the result.
 */

/**
 * Maximum number of past entries retained — bounds memory for a long tuning
 * session (a stroke can fire many commits). Oldest entry is evicted first
 * once the bound is reached. Tunable; not derived from any
 * measured session-length data, just a sane ceiling (mirrors
 * [STUDIO_GLOW_MAX_CONCURRENT_PULSES]'s own "small sane default, no field
 * evidence yet" footing).
 */
internal const val STUDIO_HISTORY_MAX_DEPTH = 50


/**
 * Push [before] onto [past] (the pre-edit snapshot for one committed edit),
 * bounded to [STUDIO_HISTORY_MAX_DEPTH] (oldest evicted first), with
 * dedup against the current top: if [before] structurally equals `past.last()`
 * (data-class equality — [EqConfiguration] and
 * [com.voxmachinaaudio.player.engine.dsp.BiquadBand] are both data
 * classes, so this covers `bands`/`preampDb`/`mode`/`enabled` by field), no
 * duplicate is pushed (guards a double-record from firing on the same commit,
 * e.g. a caller mistakenly recording twice before one `onConfigChanged`).
 *
 * Returns the new `past` list. Does not touch `future` — callers that start a
 * NEW edit (this function) must separately clear `future` themselves (a fresh
 * edit invalidates redo); [StudioEditHistory.record] does this.
 */
internal fun studioHistoryRecord(past: List<EqConfiguration>, before: EqConfiguration): List<EqConfiguration> {
    if (past.isNotEmpty() && past.last() == before) return past
    val next = if (past.size >= STUDIO_HISTORY_MAX_DEPTH) past.drop(1) else past
    return next + before
}

/** The result of an undo/redo pop: the config to restore, and the stacks' new contents. */
internal data class StudioHistoryTransition(
    val restored: EqConfiguration,
    val newPast: List<EqConfiguration>,
    val newFuture: List<EqConfiguration>,
)

/**
 * Pop the most recent entry off [past] as the undo target, pushing [current]
 * (the state being undone FROM) onto [future] so [studioHistoryRedo] can
 * restore it. Returns `null` (no-op) when [past] is empty — nothing to undo.
 */
internal fun studioHistoryUndo(
    past: List<EqConfiguration>,
    future: List<EqConfiguration>,
    current: EqConfiguration,
): StudioHistoryTransition? {
    if (past.isEmpty()) return null
    val restored = past.last()
    return StudioHistoryTransition(
        restored = restored,
        newPast = past.dropLast(1),
        newFuture = future + current,
    )
}

/** Symmetric to [studioHistoryUndo] — pops [future], pushes [current] onto [past]. */
internal fun studioHistoryRedo(
    past: List<EqConfiguration>,
    future: List<EqConfiguration>,
    current: EqConfiguration,
): StudioHistoryTransition? {
    if (future.isEmpty()) return null
    val restored = future.last()
    return StudioHistoryTransition(
        restored = restored,
        newPast = past + current,
        newFuture = future.dropLast(1),
    )
}


/**
 * Session-lifetime undo/redo stack for the Tuning Studio — see file KDoc for
 * the snapshot-shape rationale and the pure/Compose split. `remember`ed once
 * via [rememberStudioEditHistory], mirroring [StudioGlowController]'s own
 * acquisition shape (a controller outlives any single stroke/edit).
 *
 * All mutation goes through [record]/[undo]/[redo], which delegate to the
 * pure top-level functions above and then replace the backing
 * [SnapshotStateList] contents — so `canUndo`/`canRedo` (which read
 * `.isNotEmpty()` off those lists) participate in Compose's snapshot
 * observation exactly like [StudioGlowController.activePulses].
 */
@Stable
internal class StudioEditHistory internal constructor() {
    private val _past: SnapshotStateList<EqConfiguration> = mutableStateListOf()
    private val _future: SnapshotStateList<EqConfiguration> = mutableStateListOf()

    val canUndo: Boolean get() = _past.isNotEmpty()
    val canRedo: Boolean get() = _future.isNotEmpty()

    /**
     * Record [before] — the PRE-edit [EqConfiguration] — as one undoable step,
     * and clear the redo stack (a new edit invalidates any pending redo).
     * Call BEFORE committing the mutation (see [TuningStudioShell]'s
     * `commitConfig` helper).
     */
    fun record(before: EqConfiguration) {
        val next = studioHistoryRecord(_past, before)
        if (next !== _past) {
            _past.clear()
            _past.addAll(next)
        }
        if (_future.isNotEmpty()) _future.clear()
    }

    /** Undo one step: returns the config to restore, or `null` if [canUndo] is false. */
    fun undo(current: EqConfiguration): EqConfiguration? {
        val transition = studioHistoryUndo(_past, _future, current) ?: return null
        _past.clear()
        _past.addAll(transition.newPast)
        _future.clear()
        _future.addAll(transition.newFuture)
        return transition.restored
    }

    /** Redo one step: returns the config to restore, or `null` if [canRedo] is false. */
    fun redo(current: EqConfiguration): EqConfiguration? {
        val transition = studioHistoryRedo(_past, _future, current) ?: return null
        _past.clear()
        _past.addAll(transition.newPast)
        _future.clear()
        _future.addAll(transition.newFuture)
        return transition.restored
    }
}

/**
 * `remember`ed, session-lifetime [StudioEditHistory] — see its own KDoc.
 *
 * **Precondition (session-scope assumption):** the undo/redo
 * stack assumes the Studio's own choke points (`commitConfig`,
 * `onPaintStrokeCommitted`) are the ONLY writers to the EQ config StateFlow
 * while the Studio is open (`PlaybackViewModel`
 * has exactly two writer call sites, and `EqScreen` is touch-occluded behind
 * the Studio overlay while it's shown). A future third writer — e.g. a
 * background AutoEQ auto-apply, or a remote EQ command — that pushes an
 * [EqConfiguration] while the Studio is open would insert un-recorded state
 * into the live config and silently break undo (the stack would restore a
 * stale baseline that no longer matches what the DAC is playing). Revisit if such a
 * writer is ever proposed.
 */
@Composable
internal fun rememberStudioEditHistory(): StudioEditHistory = remember { StudioEditHistory() }

/**
 * Holds the pre-stroke [EqConfiguration] baseline for exactly one in-flight
 * paint stroke, so undo records the state as it stood BEFORE the
 * stroke began — not the live, mid-stroke-drifted `config`.
 *
 * Why this exists: the Studio's `config` is HOISTED to the
 * ViewModel. A live paint push (`onPaintConfigChanged`) now calls
 * `PlaybackViewModel.previewEqConfiguration`, an engine-ONLY push that does
 * NOT write `_eqConfiguration` — so `config` does not drift mid-stroke at
 * all; it holds exactly one write, at stroke COMMIT, via `onPaintStrokeEnd` →
 * `updateEqConfiguration(immediate = true)`. This tracker still freezes the
 * baseline at stroke START (armed from the paint gesture's active-true
 * callback, which fires before that commit-time write) and hands it back
 * exactly once at commit — not to outrun mid-stroke drift (there is none now),
 * but because the pre-stroke baseline must be captured BEFORE the single
 * commit-time write overwrites `config` with the post-stroke value; without
 * this tracker, by the time `onPaintStrokeEnd` fires there would be no
 * pre-stroke value left to diff against. Pure (no Compose) — JVM-testable,
 * mirroring this file's own pure/Compose split.
 *
 * **Dormant precondition (same tripwire as
 * [rememberStudioEditHistory]'s session-scope note):** this single-arm/
 * single-take model is correct only under the documented single-pointer
 * gesture (`studioPaintGesture` uses `detectDragGestures`, not multi-touch).
 * A future genuinely multi-touch-concurrent paint gesture would let an
 * overlapping second stroke arrive while already armed — the guard would
 * block the re-arm and the tracker could hand back nothing at that stroke's
 * commit. Inert today.
 */
class StudioStrokeSnapshotTracker {
    private var pending: EqConfiguration? = null
    /** Arm with the pre-stroke baseline at stroke start. Overwrites any prior arm (a fresh stroke re-arms). */
    fun arm(preStroke: EqConfiguration) { pending = preStroke }
    /** Return the armed baseline and disarm; null if not armed (then NO history record should happen). */
    fun take(): EqConfiguration? { val p = pending; pending = null; return p }
    val isArmed: Boolean get() = pending != null
}
