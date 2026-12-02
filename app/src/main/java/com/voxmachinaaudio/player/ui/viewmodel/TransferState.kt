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
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which way a playlist transfer ran: the Playlists tab's bulk export or its bulk import.
 */
enum class TransferKind { EXPORT, IMPORT }

/**
 * The transfer's observable state, published by [PlaybackViewModel.transferState]: [Idle], then [Working] while a run is in flight, then [Done] holding the
 * [TransferSummary] until the listener dismisses it. A rotation, navigation or tab switch
 * mid-write loses neither the work nor its summary, because the ViewModel owns this.
 */
sealed interface TransferState {
    /** No transfer in flight and no summary pending — the only state a transfer may start from. */
    data object Idle : TransferState

    /** A run is in flight: [done] of [total] items have finished (written or created, or individually failed). */
    data class Working(val done: Int, val total: Int) : TransferState

    /** A run ended (or was refused); [summary] stays until dismissed. */
    data class Done(val summary: TransferSummary) : TransferState
}

/**
 * What a finished (or refused) transfer says for itself. The raw outcomes travel unprocessed; the
 * listener-facing row models are derived from them by [ExportSummaryModel.of] and
 * [ImportSummaryModel.of]. No user-facing string lives here — the copy is the renderer's.
 */
sealed interface TransferSummary {
    /**
     * An export run: [outcome] is the transfer layer's own verdict ([ExportOutcome.Completed], or
     * [ExportOutcome.Refused] for a run that never started). [vanished] is the count of selected
     * playlists that no longer existed when the run launched, so "N of M" never shrinks M
     * silently.
     */
    data class Export(val outcome: ExportOutcome, val vanished: Int) : TransferSummary

    /** An import run: one outcome per picked file, in pick order. */
    data class Import(val outcomes: List<ImportOutcome>) : TransferSummary

    /**
     * The system picker could not be opened (`ActivityNotFoundException`) — nothing was
     * transferred. Published by [PlaybackViewModel.reportPickerUnavailable].
     */
    data class PickerUnavailable(val kind: TransferKind) : TransferSummary

    /**
     * The run died on an unexpected throw. What it can truthfully say depends on how far
     * it got, as `stoppedHeadline` in `TransferSummaryText` words it:
     * - **nothing to process** (`total <= 0`): it died before any item, so nothing was written;
     * - **every item finished** (`finished >= total`): nothing was in flight and nothing is left
     *   unattempted — the individual outcomes are what is lost, not any item;
     * - **partway**: [finished] of [total] items had completed and stand as they were left; the
     *   item in flight at the stop may have been written or created in whole or in part, and the
     *   rest were never attempted.
     *
     * The individual outcomes of the finished items are not recoverable from a run that did not
     * return.
     */
    data class StoppedUnexpectedly(val kind: TransferKind, val finished: Int, val total: Int) : TransferSummary
}

/**
 * The single-flight transfer state machine. A plain class — no Android, no
 * coroutines of its own — owning one [MutableStateFlow]. Every transition is a compare-and-set
 * from the one state it is lawful from, so two callers racing (a double tap on two threads) cannot
 * both win, and a stale writer cannot clobber a newer state:
 *
 * | call | lawful from | to |
 * |---|---|---|
 * | [tryStart] | [TransferState.Idle] | `Working(0, total)` |
 * | [progress] | `Working` | `Working(done, total)` |
 * | [finish] | `Working` | `Done(summary)` |
 * | [tryReport] | [TransferState.Idle] | `Done(summary)` (a launch refused before it began) |
 * | [abandon] | `Working` | `Idle` (the run was cancelled; no summary) |
 * | [dismiss] | `Done` | `Idle` |
 *
 * Each returns whether it changed the state; from any other state it is a no-op.
 */
class TransferStateMachine {

    private val _state = MutableStateFlow<TransferState>(TransferState.Idle)

    /** The published state. */
    val state: StateFlow<TransferState> = _state.asStateFlow()

    /**
     * Claims single-flight SYNCHRONOUSLY on the calling thread: `compareAndSet(Idle, Working(0, total))`.
     * False means a transfer is already Working or an undismissed summary is pending — the launch is refused.
     */
    fun tryStart(total: Int): Boolean = transition { if (it is TransferState.Idle) TransferState.Working(0, total) else null }

    /** `Working(done, total)`; ignored unless a run is Working. */
    fun progress(done: Int, total: Int): Boolean =
        transition { if (it is TransferState.Working) TransferState.Working(done, total) else null }

    /** The run ended: `Done(summary)`; ignored unless a run is Working. */
    fun finish(summary: TransferSummary): Boolean =
        transition { if (it is TransferState.Working) TransferState.Done(summary) else null }

    /**
     * Publishes [summary] for a launch that was refused before it began (not ready, picker
     * unavailable): `Idle` → `Done(summary)`. Never from `Working` or `Done`, so it cannot
     * clobber a run in flight or an unread summary.
     */
    fun tryReport(summary: TransferSummary): Boolean =
        transition { if (it is TransferState.Idle) TransferState.Done(summary) else null }

    /** A cancelled run leaves no summary: `Working` → `Idle`. A `Done` or `Idle` state is untouched. */
    fun abandon(): Boolean = transition { if (it is TransferState.Working) TransferState.Idle else null }

    /** The listener has read the summary: `Done` → `Idle`; ignored from any other state. */
    fun dismiss(): Boolean = transition { if (it is TransferState.Done) TransferState.Idle else null }

    private inline fun transition(next: (TransferState) -> TransferState?): Boolean {
        while (true) {
            val current = _state.value
            val target = next(current) ?: return false
            if (_state.compareAndSet(current, target)) return true
        }
    }
}
