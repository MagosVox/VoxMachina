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

import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult

/**
 * The Playlists tab's export selection mode as pure functions, over the exportable playlists
 * (the manual playlists and the folder playlists).
 * The mode and its selection are ONE value, an `ArrayList<String>?` of playlist ids held by
 * `rememberSaveable` at the host: `null` is mode OFF; a list — even an empty one — is mode ON with
 * that selection, so the mode and the selection cannot drift apart.
 *
 * **No function mutates its input, and every change is a NEW list** — a mutated list is the same
 * instance and recomposition would miss the toggle. Exactly which functions hand back their input
 * instance:
 * - [enter] when the mode is already on; [prune] when nothing is dropped, when the list has not
 *   loaded, or while Working (with an EMPTY manual list loaded it returns `null`, not the input);
 *   [pickerCancelled] always; [afterSummaryDismissed] when its summary is not a completed export
 *   (the selection is kept whole);
 * - every function, while a transfer is Working (see below), and every function but [enter] with
 *   the mode off (`null` in, `null` out).
 *
 * With the mode on and no transfer Working, [afterSummaryDismissed] over a completed export
 * never hands back its input: `null` when every playlist was written, otherwise a FRESH list of
 * the failed ids in result order — fresh even when those ids equal the selection.
 *
 * Two more return a fresh list where "nothing to do" might be expected: [selectAll] over an
 * already-full selection and [deselectAll] over an already-empty one, with the mode on and no
 * transfer Working — [selectAll] one holding the same ids, in the manual list's order (which differs
 * from the input's order when the selection was made in another order), [deselectAll] an empty one.
 * They never test for "nothing to do". Callers must not read instance identity as "unchanged" for
 * those two, nor for [afterSummaryDismissed] over a completed export (with the mode on and no
 * transfer Working).
 *
 * **While a transfer is Working** ([working] true) every function returns its input unchanged:
 * the mode can neither exit nor change while bytes are being written, so partial-failure
 * retention always lands on a mode that is still on.
 *
 * **The load gate.** `PlaybackViewModel.manualPlaylists` starts empty until the repository's first
 * emission, and the folder playlists and the library likewise, so [prune] neither prunes nor
 * auto-exits until the host's `RootedExport.pruneGateOpen` is true (the manual playlists loaded, the
 * folder playlists loaded or declared unreadable, the library ready, and the folder playlists' views
 * derived over a trusted, settled library, or the store declared unreadable); a selection restored
 * after process death is held untouched until then.
 */
object ExportSelection {

    /** Mode OFF → ON with an empty selection (Export tapped). Already on: unchanged. */
    fun enter(selection: ArrayList<String>?, working: Boolean): ArrayList<String>? = when {
        working -> selection
        selection != null -> selection
        else -> ArrayList()
    }

    /**
     * Toggles [id]: selected → removed, unselected → appended. A card's tap and its long-press are
     * the same operation (library parity). Mode OFF: unchanged (null).
     */
    fun toggle(selection: ArrayList<String>?, id: String, working: Boolean): ArrayList<String>? = when {
        working || selection == null -> selection
        id in selection -> ArrayList(selection.filterNot { it == id })
        else -> ArrayList(selection + id)
    }

    /**
     * Selects every exportable playlist, and only those: [exportableIds] is the ids of
     * `RootedExport.exportable` in display order (the manual playlists, then the folder playlists that have
     * members; never the BIT-PERFECT or Augury cards, nor a folder playlist in Pending or NoTracks).
     * Mode OFF: unchanged (null).
     */
    fun selectAll(selection: ArrayList<String>?, exportableIds: List<String>, working: Boolean): ArrayList<String>? = when {
        working || selection == null -> selection
        else -> ArrayList(exportableIds.distinct())
    }

    /** Clears the selection but stays in the mode. Mode OFF: unchanged (null). */
    fun deselectAll(selection: ArrayList<String>?, working: Boolean): ArrayList<String>? = when {
        working || selection == null -> selection
        else -> ArrayList()
    }

    /**
     * Reconciles the selection with the exportable list ([exportableIds]). Returns the input instance when
     * nothing is dropped, when the list has not loaded, or while Working; with an empty loaded
     * exportable list it returns `null`, not the input.
     * - **Not [loaded]:** unchanged — no prune and no auto-exit (the lists are still the empty seed). The
     *   caller passes `RootedExport.pruneGateOpen(...)` here, so a restored selection holding folder-playlist
     *   ids is held whole until the manual playlists, the folder playlists (or their declared unreadability)
     *   and the library have each spoken AND the folder playlists' views are current (derived over a trusted,
     *   settled library).
     * - **Loaded, [exportableIds] empty:** the mode exits on its own (`null`).
     * - **Loaded:** unknown ids are dropped (order kept); unchanged — the same instance — when none were. A
     *   folder playlist is NOT dropped through a scan: the caller's prune gate stays closed over the rescan's
     *   rebuild window and until the views are derived over the settled library, so the selection is held whole
     *   ([loaded] false). Only once the gate reopens is an id that is no longer exportable (the playlist
     *   deleted, or settled with no members) dropped.
     */
    fun prune(selection: ArrayList<String>?, exportableIds: List<String>, loaded: Boolean, working: Boolean): ArrayList<String>? {
        if (working || selection == null || !loaded) return selection
        if (exportableIds.isEmpty()) return null
        val known = exportableIds.toHashSet()
        return if (selection.all { it in known }) selection else ArrayList(selection.filter { it in known })
    }

    /** Cancel and Back are the same operation: the mode exits and the selection clears (`null`). */
    fun cancel(selection: ArrayList<String>?, working: Boolean): ArrayList<String>? =
        if (working) selection else null

    /**
     * The system folder picker returned nothing (the listener cancelled it): the mode and the
     * selection are exactly as they were. A named no-op, so the launcher's cancelled branch is
     * explicit and pinned — it must not call any other operation here.
     */
    fun pickerCancelled(selection: ArrayList<String>?): ArrayList<String>? = selection

    /**
     * The summary of an export run was dismissed. A [TransferSummary.Export] that
     * [ExportOutcome.Completed]:
     * - every playlist written → the mode exits (`null`);
     * - any failed → the mode stays with EXACTLY the failed playlists selected (result order), so a
     *   retry is one tap.
     *
     * Every other summary — a refused run, a picker that could not open, a run that stopped
     * unexpectedly (some playlists may or may not have been written) — wrote nothing the app can
     * vouch for, so the selection is kept whole for a one-tap retry; an import summary never
     * touches the export selection. Mode OFF stays off.
     */
    fun afterSummaryDismissed(selection: ArrayList<String>?, summary: TransferSummary, working: Boolean): ArrayList<String>? {
        if (working || selection == null) return selection
        if (summary is TransferSummary.Export) {
            val outcome = summary.outcome
            if (outcome is ExportOutcome.Completed) {
                val failed = outcome.results.filterIsInstance<ExportResult.Failed>().map { it.playlistId }
                return if (failed.isEmpty()) null else ArrayList(failed)
            }
        }
        return selection
    }
}
