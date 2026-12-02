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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Engine-layer, off-Main-thread play-order publisher for the queue-domain
 * scanner.
 *
 * **Emission site.** Emission directly from
 * [com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator]
 * / [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]
 * is not used; an already-built option needs zero new engine-layer plumbing:
 * [com.voxmachinaaudio.player.engine.PlaybackEngine.playbackDiagnostics]
 * (`StateFlow<PlaybackDiagnostics>`) is **already** an engine-layer (not
 * ViewModel/Main-scoped — [com.voxmachinaaudio.player.engine.PlaybackEngine]
 * is a plain class, not an `AndroidViewModel`) `StateFlow` whose
 * `queue: `[com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot]`?`
 * field already carries `displayOrder`/`currentDisplayIndex`, and is already
 * updated via `QueueCommand.PublishSnapshot ->
 * diagnosticsPublisher.updateQueue(...)` (`QueueEventBridge.kt:1829`) — **but
 * only for USB/covenant queue-mode sessions (see scope below).**
 *
 * This class is therefore a **narrow derived adapter over the existing
 * StateFlow**, not a new parallel publish path — building a second
 * standalone StateFlow fed from the coordinator directly would duplicate
 * live engine-layer state for zero benefit and create a second source of
 * truth for "what is the queue's play order right now." [QueueOrderPublisher]
 * only narrows [PlaybackDiagnostics] down to the two fields the scanner
 * needs ([QueueOrderSnapshot]).
 *
 * **Never on Main, explicitly.** The
 * production [scope] this class is constructed with (`viewModelScope`, via
 * [LoudnessAcquisitionController]) is `Main.immediate` — [kotlinx.coroutines.flow.stateIn]
 * does NOT itself move work off the calling scope's dispatcher. [queueOrder]'s
 * own operator chain carries an
 * explicit [kotlinx.coroutines.flow.flowOn] hop; see
 * that property's KDoc for the concrete mechanism.
 *
 * **Scope.** [PlaybackDiagnostics.queue] republishes
 * on every USB/covenant coordinator handler that changes `currentIndex` or
 * queue shape (skip/jump/drain-swap-commit/immediate-cut-commit/natural-
 * completion auto-advance — every such handler in `PlaybackQueueCoordinator.kt`
 * emits `QueueCommand.PublishSnapshot`). It does **NOT** republish for the
 * Heretical output path: `PlaybackService`'s `request*` methods
 * (`requestStartQueuePlayback`, `requestPlayNext`, `requestRemoveFromQueue`,
 * `requestMoveQueueEntry`, `requestAppendToQueue`, `requestJumpToQueueIndex`,
 * `requestSetShuffleMode`, `requestSetRepeatMode` — `PlaybackService.kt`
 * 4549-4684) mutate the SHARED `QueueManager` directly under
 * `outputOwner == OutputOwner.Heretical`, entirely bypassing
 * `PlaybackQueueCoordinator`/`QueueEventBridge`/`diagnosticsPublisher.updateQueue`.
 * `PlaybackService.kt`'s own `requestSetShuffleMode` comment states this
 * plainly: "The covenant path reconciles via coordinator → playbackDiagnostics
 * → onDiagnosticsChanged... The heretical fork bypasses that flow" (line 4663).
 * **This publisher's guarantee is therefore scoped to USB/covenant queue-mode
 * sessions only** — during an active Heretical session, [queueOrder] holds
 * whatever [QueueOrderSnapshot] was last live under USB/covenant mode
 * (stale, not re-derived) until the session returns to USB/covenant.
 * This publisher does not extend emission to the Heretical
 * fork's direct `QueueManager` mutations and does not modify
 * `PlaybackService.kt`.
 *
 * **Sub-track pacing ticks do NOT re-emit here, within the USB/covenant scope
 * above (see `handlePacingUpdate`)** —
 * [PlaybackDiagnostics.queue] republishes on `QueueEvent.PacingUpdate` only
 * when prewarm state changes (BeginPrewarm / CancelPrewarm / the SR
 * stay-latch reset), not on every ~100ms pacing tick. This is exactly right
 * for the scanner's purposes: the anchor track N is `currentDisplayIndex`
 * into `playOrderSongIds`, which only changes at a genuine track boundary or
 * queue-shape mutation — the scanner has no interest in re-anchoring on
 * intra-track playhead progress (that concern is [QueueDomainScanner]'s own
 * skip-burst debounce and progress-gated cancellation, not this publisher's
 * emission cadence).
 */
class QueueOrderPublisher(
    diagnostics: StateFlow<PlaybackDiagnostics>,
    scope: CoroutineScope,
    /**
     * Dispatcher the [queueOrder] mapping chain runs on (see that property's
     * "Off Main" KDoc section) — defaults to [Dispatchers.Default] for every
     * production construction site. Exposed as a constructor parameter
     * (a test seam) so
     * [QueueOrderPublisherTest] can inject a deterministic test dispatcher —
     * a real [Dispatchers.Default] hop is a genuine thread switch that
     * `runTest`'s virtual-time scheduler cannot fast-forward through, so an
     * un-injectable hard-coded dispatcher would make this class's own
     * `.value`-read tests flaky/non-deterministic by construction.
     */
    mappingDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
) {
    /**
     * Shuffle-resolved play order + current index, narrowed from
     * [PlaybackDiagnostics.queue]. `null` queue (no active session) maps to
     * [QueueOrderSnapshot.EMPTY], never a raw `null` — [QueueDomainScanner]
     * always has a concrete (possibly empty) snapshot to compare against.
     *
     * **Cheap-key dedupe BEFORE materializing the id list.**
     * [PlaybackDiagnostics] republishes on EVERY
     * `playbackDiagnostics` emission (pacing ticks, source-metadata updates,
     * etc. — this is one combined structure, per the class's own
     * `distinctUntilChanged` note below), not only on genuine queue
     * mutations. Building the FULL `QueueOrderSnapshot` — an
     * O(queue-length) `map { it.request.id }` boxed-`Long` list allocation —
     * on every single such emission, BEFORE `distinctUntilChanged` had a
     * chance to discard the unrelated-field-change case, would be ~30k allocations
     * per emission at a 30k-track shuffle, most of them thrown away immediately. The leading [distinctUntilChanged]
     * (predicate overload — `kotlinx-coroutines-core`'s shipped version here
     * has no `distinctUntilChangedBy`) compares a [CheapQueueKey] built from
     * three fields — [QueueSnapshot.currentGeneration],
     * [QueueSnapshot.currentDisplayIndex], and `queue.displayOrder.size`
     * (an O(1) `List.size` read, NOT a materialize) — and only a genuine
     * change on any of the three proceeds to the [map] that builds the real
     * [QueueOrderSnapshot]. **The size key is load-bearing, not decorative:**
     * `PlaybackQueueCoordinator`'s own handler comments document
     * append/insert-after-current/move/remove-non-current as "no generation
     * change — queue shape mutation only" — those handlers change
     * `displayOrder`'s CONTENTS (and, for append/insert/remove, its SIZE)
     * while leaving both `currentGeneration` and `currentDisplayIndex`
     * unchanged. A generation+index-only key would silently drop every one
     * of those real queue mutations. Move-in-place (same size, same
     * generation, same index, reordered contents) is the one shape-mutation
     * case none of the three cheap keys can see — accepted here: a scanner
     * fan-out reads `playOrderSongIds` by POSITION relative to
     * `currentDisplayIndex`, and a same-content reorder that
     * leaves the anchor's own index unchanged does not change what the
     * scanner should be measuring next until the NEXT genuine mutation
     * (which will carry a real key change) catches it up.
     *
     * **Off Main.** [scope] is
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.viewModelScope]
     * (`Main.immediate`) in production ([LoudnessAcquisitionController]'s own
     * construction site) — [stateIn] runs its upstream collection on
     * whatever dispatcher [scope] carries, so absent [flowOn] every map/dedupe
     * step above would execute ON Main, once per `playbackDiagnostics` emission,
     * for the lifetime of acquisition. [flowOn] hops the upstream (this
     * operator chain) onto [Dispatchers.Default] — CPU-bound list
     * comparison/allocation is exactly what that dispatcher is for; the
     * `stateIn`-produced [StateFlow] itself remains freely readable from any
     * thread (a plain `.value` read), so [QueueDomainScanner]'s own
     * `Dispatchers.IO` workers reading [queueOrder] are unaffected — this
     * changes only which thread does the MAPPING, never the consumer
     * contract.
     */
    val queueOrder: StateFlow<QueueOrderSnapshot> = diagnostics
        .distinctUntilChanged { old, new ->
            cheapQueueKey(old.queue) == cheapQueueKey(new.queue)
        }
        .map { diag ->
            val queue = diag.queue
            if (queue == null) {
                QueueOrderSnapshot.EMPTY
            } else {
                // The deliberate network-stream wall:
                // `id == 0L` is the
                // [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.id]
                // sentinel for non-library callers — network streams have no
                // library row, no file to decode, and nothing the loudness store
                // could ever hold for them, so they are excluded from the scan
                // domain HERE, at the publisher. Without this wall each 0L entry
                // burned a wasted shared-key `broker.tryClaimForScan(0L)` claim
                // in [QueueDomainScanner.measureOne] before its DAO lookup
                // bailed; with it, the scanner's own DAO/claim path is
                // defense-in-depth, not the wall.
                //
                // POSITIONAL ALIGNMENT is load-bearing: [QueueDomainScanner]'s
                // worker loop reads `playOrderSongIds.getOrNull(position.displayIndex)`
                // against a fan-out computed from `currentDisplayIndex` +
                // `playOrderSongIds.size` — a filter WITHOUT re-deriving the
                // anchor would shift every post-stream position and skew the
                // fan-out priority (and the current-track-last ordering) by
                // the number of streams before the playhead. The anchor is
                // therefore re-based into the FILTERED list: streams before the
                // anchor subtract from it; an anchor sitting ON a stream lands
                // on the next library entry after it (the nearest forward
                // neighbor — exactly what fan-out should radiate from while a
                // stream plays); an out-of-range anchor (-1 no-current) passes
                // through untouched.
                val rawIds = queue.displayOrder.map { it.request.id }
                val rawAnchor = queue.currentDisplayIndex
                val filteredIds = rawIds.filter { it != 0L }
                val anchor = if (rawAnchor in rawIds.indices) {
                    rawAnchor - rawIds.subList(0, rawAnchor).count { it == 0L }
                } else {
                    rawAnchor
                }
                QueueOrderSnapshot(
                    playOrderSongIds = filteredIds,
                    generation = queue.currentGeneration,
                    currentDisplayIndex = anchor,
                )
            }
        }
        .distinctUntilChanged()
        .flowOn(mappingDispatcher)
        .stateIn(scope, SharingStarted.Eagerly, QueueOrderSnapshot.EMPTY)

    /**
     * The three-`Long?`/`Int?` cheap key [queueOrder]'s upstream
     * [distinctUntilChanged] predicate compares — see that property's KDoc
     * for why each of the three fields is load-bearing. A plain data class
     * (not [Triple]) for a self-documenting `equals()`/field-name pairing at
     * the call site above.
     */
    private data class CheapQueueKey(val generation: Long?, val currentDisplayIndex: Int?, val size: Int?)

    private fun cheapQueueKey(queue: com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot?): CheapQueueKey =
        CheapQueueKey(queue?.currentGeneration, queue?.currentDisplayIndex, queue?.displayOrder?.size)
}
