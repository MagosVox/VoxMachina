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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.isAuthRejectionFact

/**
 * Single-owner consecutive-rejection ladder. Adapted from
 * [com.voxmachinaaudio.player.audio.hvc.HvcStallSuppressor]'s shape: an
 * intent-named mutator ([recordRejection]) that self-limits at [threshold] and
 * RETURNS a signal on trip, and a [reset] that shares no code path with
 * [recordRejection]'s increment arm.
 *
 * **Why one ladder:** a raw `@Volatile var consecutiveRejections` ladder count
 * PLUS a PARALLEL `@Volatile var consecutiveAuthRejections` counter wired at only one of the
 * 17 total mutation sites across both files (9 in [QueueEventBridge] + 8 in
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]; see
 * [rejectionLadderHaltMessage]'s own KDoc in [QueueEventBridge] for the site
 * breakdown), meant to let the terminal halt name an auth fact, would desync: every site that moved
 * `consecutiveRejections` without also moving `consecutiveAuthRejections`
 * (in particular the success-reset path) could leave `allAuthRejections`
 * true while the tripping window actually held a non-auth failure, minting a
 * false "re-enter your credentials" halt for e.g. a USB-profile mismatch.
 *
 * This holder closes the desync structurally: there is exactly ONE mutable
 * surface (this class), fed by every ladder site in the engine, and the
 * trip-time "were all N rejections auth facts" verdict is DERIVED FROM A
 * BOUNDED WINDOW of the actual pushed causes — never a second accumulator
 * that some sites can forget to touch.
 *
 * @param threshold Number of consecutive rejections before the ladder trips.
 *   Also the fixed size of the classified-cause window.
 */
internal class RejectionLadder(
    private val threshold: Int,
) {

    /**
     * The verdict returned by [recordRejection] when a call trips the ladder.
     *
     * @param allAuth `true` only when every one of the last [threshold] pushed
     *   causes was non-null AND [ProbeFailureReason.isAuthRejectionFact] —
     *   a genuine run of auth facts, not a mix that merely ends on one.
     * @param freshestReason The reason passed to the [recordRejection] call
     *   that tripped the ladder (may be `null` — a site with no typed reason
     *   in hand). [rejectionLadderHaltMessage] consults this alongside
     *   [allAuth] to select the halt copy.
     * @param allCreedRefusals `true` only when every one of the last [threshold] pushed causes
     *   carried a `MODULATED_DSD` [TrackRejectionReason] - derived
     *   from the SAME window as [allAuth], never a second accumulator. A run of the creed's own
     *   refusals halts with the creed's words; a mixed run keeps the generic copy.
     */
    internal data class TripVerdict(
        val allAuth: Boolean,
        val freshestReason: ProbeFailureReason?,
        val allCreedRefusals: Boolean = false,
    )

    /**
     * One pushed cause: the probe-failure reason (null when the site has none) and, for a classifier
     * rejection, the typed track-rejection reason. A slot is auth when [probe] is an auth fact; it is
     * a creed refusal when [track] is one of the creed's reasons. The two never hold together.
     */
    private data class Cause(val probe: ProbeFailureReason?, val track: TrackRejectionReason?, val creed: Boolean)

    /**
     * Guards [count] and [window] together. A private lock object, not `synchronized(this)`
     * — this instance is never itself exposed as a lock target to a caller
     * outside this class, so a private lock cannot be starved by an unrelated
     * external synchronization on the same object.
     *
     * **The race this closes:** `count++` and `window[...] = reason` are each
     * individually non-atomic, and the pair together is a compound mutation.
     * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.executeQueueStartTrack]'s
     * own comment (cancel cannot interrupt a blocking `Call.execute()`) already
     * documents that two `queueStartTrackJob` generations can run concurrently
     * on `Dispatchers.IO`. Two concurrent [recordRejection] calls without the lock
     * could interleave their `count++` and
     * `window[...] =` steps, producing not just a lost count but CROSS-ATTEMPT WINDOW
     * CONTAMINATION — a trip verdict computed over a window mixing causes from
     * two unrelated concurrent attempts, corrupting the exact truth property
     * ([TripVerdict.allAuth]) this holder exists to guard. Wrapping the WHOLE
     * increment-push-and-maybe-trip body (and [reset]'s clear) in `synchronized`
     * on this single lock makes the holder its own sole thread-safe owner —
     * every mutation of the pair is atomic with respect to every other.
     */
    private val lock = Any()

    private var count: Int = 0

    /**
     * Bounded ring window of the last (up to) [threshold] pushed causes.
     * Indexed by `(count - 1) % threshold` at push time, so the window always
     * holds the most recent [threshold] pushes seen since the last clear —
     * ring-overwrite, never appended without bound.
     */
    private val window = arrayOfNulls<Cause>(threshold)

    /**
     * Record one consecutive rejection with its classified [reason] (`null`
     * when the caller has no typed [ProbeFailureReason] in hand — a safe,
     * non-auth-by-construction push, since [TripVerdict.allAuth] requires
     * every window slot to be non-null).
     *
     * Increments the count and pushes [reason] into the ring window. When
     * [threshold] is reached, computes [TripVerdict.allAuth] from the window
     * (never a parallel accumulator), clears count and window together
     * (sharing the SAME clear as [reset] — never a second mutation channel),
     * and returns the verdict. Below threshold, returns `null` and leaves the
     * count/window state for the next call.
     *
     * `synchronized` on [lock] — see [lock]'s own KDoc for
     * the race this closes.
     *
     * @param trackReason the classifier's typed [TrackRejectionReason] when the site is a classification
     *   rejection (default `null`: every other site is unchanged). It enters the SAME window as
     *   [reason], so the creed-kind verdict below is derived from the one source of truth.
     * @param underCreed true when the creed (`MODULATED_DSD`) is the live policy at the push: only then is
     *   `NO_NATIVE_DSD` (a DSD file the DAC cannot carry natively) the creed's own refusal
     *   ([TrackRejectionReason.isCreedRefusal]); the reason alone cannot say, because BIT_PERFECT refuses
     *   with it too.
     * @return A [TripVerdict] the instant the ladder trips; `null` otherwise.
     */
    fun recordRejection(
        reason: ProbeFailureReason?,
        trackReason: TrackRejectionReason? = null,
        underCreed: Boolean = false,
    ): TripVerdict? =
        synchronized(lock) {
            count++
            window[(count - 1) % threshold] = Cause(reason, trackReason, trackReason?.isCreedRefusal(underCreed) == true)
            if (count < threshold) return@synchronized null
            val allAuth = window.all { cause -> cause?.probe?.isAuthRejectionFact() == true }
            val allCreed = window.all { it?.creed == true }
            val verdict = TripVerdict(allAuth = allAuth, freshestReason = reason, allCreedRefusals = allCreed)
            clear()
            verdict
        }

    /**
     * Clear count AND window together — the success/clear path. Shares its
     * body with the trip arm of [recordRejection] via [clear] (the same
     * discipline [com.voxmachinaaudio.player.audio.hvc.HvcStallSuppressor.reset]
     * follows: reset is a separate function, never routed through the
     * record path itself, so a post-reset auth run never inherits a stale
     * window entry from before the reset). `synchronized` on the SAME [lock]
     * [recordRejection] uses — a concurrent reset() can
     * never interleave with a concurrent recordRejection()'s compound mutation.
     */
    fun reset() {
        synchronized(lock) {
            clear()
        }
    }

    private fun clear() {
        count = 0
        for (i in window.indices) window[i] = null
    }
}
