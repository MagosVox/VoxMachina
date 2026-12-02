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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Pure predicate for trailing-edge HVC dispatch coalescing.
 *
 * **Origin-agnostic.** Used by two independent coalescing paths, each with its own
 * [java.util.concurrent.atomic.AtomicLong] generation counter:
 * - **RG-resync origin** (`rgResyncGeneration` in `PlaybackService`) — coalesces
 *   track-boundary / sink-transition / mode-change resyncs
 * - **Gesture origin** (`hvcGestureGeneration` in `PlaybackService`) — coalesces
 *   rocker and Settings-slider SET_CUR dispatches when a newer gesture arrives
 *   while a transfer is already in flight.
 * - **Step-resolve origin** (`hvcStepResolveGeneration` in `PlaybackService`) —
 *   drops a stale per-DAC granularity-N resolve whose async DataStore read landed
 *   after a DAC hot-swap or a user `setHvcStepN` superseded it.
 *
 * The generation counters are independent; none coalesces another.
 * Cross-origin ordering is handled solely by the shared `hvcDispatchMutex`.
 *
 * Extracted from `PlaybackService.dispatchHvcResyncCoalesced` to provide a
 * testable boundary for the trailing-edge generation-bail decision.
 *
 * **Trailing-edge semantics:** every entry to a coalesced dispatch wrapper
 * increments its counter and captures the new value as its request generation.
 * Requests then serialize on the dispatch Mutex; the request whose captured
 * generation still equals the counter's live value at mutex-acquire time is the
 * trailing-edge survivor and dispatches the body — earlier-generation requests
 * bail. Under rapid input (skip-mash, fast rocker-mashing), this collapses the
 * dispatch queue to a single trailing dispatch carrying the latest intent.
 *
 * **No I/O.** This object performs no USB transfers, no coroutine dispatch, and
 * holds no state.
 */
internal object DispatchCoalescingPredicate {

    /**
     * Returns true if the request at generation [requestedGen] should proceed to
     * dispatch given the current high-water mark [currentGen].
     *
     * Decision: true iff `requestedGen == currentGen`. A later request would have
     * raised `currentGen` above `requestedGen` (monotonic counter via
     * `AtomicLong.incrementAndGet`); equal means no later request has been issued
     * since this one was captured.
     */
    fun shouldDispatchAtGeneration(requestedGen: Long, currentGen: Long): Boolean =
        requestedGen == currentGen
}
