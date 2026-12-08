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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Outcome of [performMarkerGuardedSwap] — distinguishes "the durable marker
 * could not even be recorded" (the destructive [DocumentWritePort.swap] call
 * was NEVER made) from "the swap actually ran" (the caller inspects the
 * ordinary [DocumentWritePort.SwapOutcome] to decide what happens next).
 */
sealed class MarkerGuardedSwapResult {
    /** [PendingSwapStorePort.record] itself threw — per the
     *  fail-closed contract, the destructive [DocumentWritePort.swap] call
     *  is NEVER attempted when no durable marker could be persisted first. */
    data object MarkerRecordFailed : MarkerGuardedSwapResult()

    /** The swap ran; [outcome] is [DocumentWritePort.swap]'s own return.
     *  The marker has ALREADY been resolved by the time this is returned:
     *  cleared (best-effort) on [DocumentWritePort.SwapOutcome.Promoted] /
     *  [DocumentWritePort.SwapOutcome.OriginalUntouched], or deliberately
     *  left pending on [DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery]
     *  for [SwapMarkerRecovery]'s own startup pass — see
     *  [performMarkerGuardedSwap]'s own KDoc for the full lifecycle. */
    data class SwapCompleted(val outcome: DocumentWritePort.SwapOutcome) : MarkerGuardedSwapResult()
}

/**
 * Durable-marker choreography, extracted as a SHARED helper.
 *
 * **Why this exists as a standalone function.** Crash-safety
 * is NOT inherited by reusing `swap()` — [DocumentWritePort.swap] is a bare
 * SAF primitive with NO knowledge of the durable [PendingSwapStorePort]
 * ledger; the record-before-swap / clear-after-swap discipline lives here,
 * not inline in [TagWriteBackOrchestrator]. A second
 * caller (the sidecar-art write path, [SidecarArtWritePort]) that
 * called [DocumentWritePort.swap] directly would silently reopen the exact
 * byte-loss window [PendingSwapStore]'s whole design exists to close — a
 * crash between "original deleted" and "temp promoted" with NO durable
 * record naming the in-flight swap. Having the choreography here means
 * BOTH callers reuse the actual crash-safety GUARANTEE, not merely the bare
 * SAF primitive underneath it.
 *
 * **Behavior:** records [marker] durably (awaited)
 * BEFORE the destructive [DocumentWritePort.swap] call; a `record()` throw
 * fails CLOSED ([MarkerGuardedSwapResult.MarkerRecordFailed] — the caller
 * reaps its own temp and aborts); after a genuine swap
 * outcome, [DocumentWritePort.SwapOutcome.Promoted] /
 * [DocumentWritePort.SwapOutcome.OriginalUntouched] clear the marker
 * best-effort (a `clear()` throw here is logged and swallowed — the
 * physical outcome is already final by that point, and a stale marker
 * self-heals at [SwapMarkerRecovery]'s next startup pass); [DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery]
 * DELIBERATELY leaves the marker pending — same-session recovery is out of
 * scope, [SwapMarkerRecovery]'s own startup pass resolves it. A cancellation
 * during `record()` reaps [tempUri] (the swap was never called) and rethrows;
 * a cancellation after the swap call reaps nothing, since the temp may
 * already be the promoted file.
 */
suspend fun performMarkerGuardedSwap(
    documentWritePort: DocumentWritePort,
    pendingSwapStore: PendingSwapStorePort,
    marker: PendingSwapMarker,
    originalUri: Uri,
    tempUri: Uri,
    finalDisplayName: String,
    logTag: String,
): MarkerGuardedSwapResult {
    val documentUriKey = marker.documentUriKey

    // record() here MUST fail closed rather than
    // let the destructive swap proceed with no durable marker naming the
    // in-flight motion — that's why THIS call site rethrows/aborts rather
    // than swallows. (TagWriteBackOrchestrator's
    // `rebind()` sibling-collision branch wraps its own `strandedRebindStore.record()`
    // the same shape, but swallows-and-logs there instead of failing closed,
    // since that record is diagnostic and the durable byte-write has already
    // succeeded by that point.)
    val recordSucceeded = try {
        pendingSwapStore.record(marker)
        true
    } catch (e: CancellationException) {
        // The swap was never called, so the temp is not the listener's file:
        // reap it. If the marker was persisted before the cancel landed, the
        // startup recovery pass finds the temp absent and clears the marker.
        documentWritePort.reap(tempUri)
        throw e
    } catch (e: Throwable) {
        Log.e(
            logTag,
            "performMarkerGuardedSwap: pendingSwapStore.record() threw for $documentUriKey -- aborting BEFORE " +
                "the destructive swap call rather than proceed with no durable marker naming this in-flight motion",
            e,
        )
        false
    }
    if (!recordSucceeded) return MarkerGuardedSwapResult.MarkerRecordFailed

    val outcome = documentWritePort.swap(originalUri, tempUri, finalDisplayName)
    when (outcome) {
        is DocumentWritePort.SwapOutcome.Promoted,
        DocumentWritePort.SwapOutcome.OriginalUntouched,
        -> clearPendingSwapMarkerBestEffort(pendingSwapStore, documentUriKey, logTag)
        is DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery -> Unit // deliberately left pending — see KDoc.
    }
    return MarkerGuardedSwapResult.SwapCompleted(outcome)
}

/**
 * Best-effort [PendingSwapStorePort.clear] after a swap outcome that needs
 * no marker left pending — shared by [performMarkerGuardedSwap] and (via it)
 * both [TagWriteBackOrchestrator] and [SidecarArtWritePort]. A throw here is
 * logged and swallowed, NEVER propagated: by the time this runs, the
 * physical outcome (swap landed, or never touched the original at all) is
 * already final and correct on disk; this call is pure bookkeeping tidiness
 * — a stale marker left behind by a failed `clear()` self-heals on the next
 * [SwapMarkerRecovery] startup pass.
 */
suspend fun clearPendingSwapMarkerBestEffort(
    pendingSwapStore: PendingSwapStorePort,
    documentUriKey: String,
    logTag: String,
) {
    try {
        pendingSwapStore.clear(documentUriKey)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.e(
            logTag,
            "clearPendingSwapMarkerBestEffort: pendingSwapStore.clear() threw for $documentUriKey -- swallowed, " +
                "the physical write already succeeded; a stale marker self-heals at the next SwapMarkerRecovery " +
                "startup pass",
            e,
        )
    }
}
