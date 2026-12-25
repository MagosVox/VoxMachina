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

package com.voxmachinaaudio.player.ui.components

import kotlin.math.abs

/**
 * Derives the track-change surge from the engine's own published truth, PER TICK. It fires at the beginning of a prewarm, or
 * the beginning of a crossfade, or at a cold start; one crossfaded
 * change surges ONCE, at its prewarm; a seek never surges.
 *
 * ONE CHANGE, ONE SURGE, whatever reaches it first. A change is ANNOUNCED once a kick has fired for it, and an
 * announced change is never kicked again:
 *  - **Markers.** Every marker edge is gated by `!announced`: the prewarm window opening (not while a seek is in
 *    progress, because a scrub or tap-seek across the tail boundary re-opens the window), a session start in flight, a
 *    session going from stopped to active (the HERETICAL cold start, which never raises `starting`), and a Passage
 *    mixing. A marker that kicks marks the change announced.
 *  - **The change itself is the current entry's IDENTITY changing** (`entryId`, stable across removals, moves and
 *    shuffles). The index delta is used for direction only, so a queue edit or a shuffle toggle with the same track never
 *    surges. An identity change that kicks also marks the change announced, so a later `starting` or crossfade edge of
 *    the same change adds nothing (no reversed spin after a backward skip).
 *  - On an identity change: a pager skip dispatched within [DISPATCH_WINDOW_S] is a NEW change and always surges, even
 *    inside a prewarm window that surged long ago; with no dispatch, an announced change is consumed silently (the
 *    natural advance its marker announced, announcement cleared), and an unannounced one surges.
 *  - **Expiry.** An announcement lapses after [ANNOUNCE_LAPSE_S] of every marker being quiet. A prewarm that opens
 *    inside the lapse belongs to the announced change and kicks nothing; one that opens after a longer quiet belongs to
 *    the next change and kicks (an accepted false surge for a prewarm later withdrawn).
 *
 * Direction. A pager dispatch (the screen's own skip event, which carries its truthful direction) names the direction of
 * the surge it causes, including a skip back from a STOPPED session. With no dispatch, a marker kicks forward (a natural
 * change has not moved the index) and an unannounced identity change takes the sign of the index's move, the queue's wrap
 * read as the skip it is.
 *
 * Residue, stated exactly. The engine publishes no record of HOW a change was made: `QueueSnapshot.lastCommitPath` says
 * only the commit MECHANISM (source swap, transport cycle, cold start; cold start covers skips, failed prewarms and
 * repeat-one restarts alike) and `currentGeneration` is a bare counter (bumped by skips, jumps and queue loads; the
 * HERETICAL snapshot is synthesized with commit path inert and a revision raised by any change of entries or index). So with no pager dispatch (a media-key or
 * notification skip) the 2-track wrap and a coalesced `size - 1` jump are ambiguous in the delta, and such a skip made
 * inside an announced window reads as the announced change (no second surge). To resolve them truthfully the coordinator
 * would have to publish, per change, a kind (skip next, skip previous, restart, jump, natural) and a sequence number, on
 * both routes; none is added here.
 *
 * Restart. A forward skip under repeat-one is a known restart (the screen's own event, `restartCount`). `skipPrevious`
 * past the engine's threshold is also a restart, but that decision lives in the pipelines and nothing publishes it, so it
 * is INFERRED: a skip-back dispatch that no identity change and no marker answers within [RESTART_WAIT_S] is read as a
 * restart ([restart], one tick; the whip lags the swipe by that wait, and a real skip back whose cut lands later gets a
 * spurious whip before its surge). A restart never surges.
 */
internal class SurgeMarkers {
    private var seen = false
    private var prevActive = false
    private var prevCrossfade = false
    private var prevStarting = false
    private var prevSession = false
    private var prevRestart = 0
    private var prevEntry = -1L
    private var prevIndex = -1
    private var prevDispatch = 0

    private var announced = false
    private var quietAge = 0f
    private var dispatchOpen = false
    private var dispatchDir = 0
    private var dispatchAge = 0f

    /** A skip back restarted the track (set for the one tick that detects it). */
    var restart = false
        private set

    /** Forget the previous tick (the stage was torn down and rebuilt): the next tick only records. */
    fun reset() {
        seen = false
        announced = false
        dispatchOpen = false
        restart = false
        prevRestart = 0
    }

    /**
     * @param dt seconds since the previous tick.
     * @param prewarmActive the transition activity is anything but INACTIVE.
     * @param crossfading the queue snapshot's policy is CROSSFADE.
     * @param starting a session start is in flight (the cold start; USB only, HERETICAL never raises it).
     * @param sessionActive a playback session exists (it rising from false is a start from STOPPED, not a resume).
     * @param seeking a scrub or a recent tap-seek is in progress (it may re-open the prewarm window: no surge).
     * @param entryId the current entry's identity (`displayOrder[currentDisplayIndex].entryId`), or -1 with none.
     * @param displayIndex the queue's current display index, or -1 with no queue (direction only).
     * @param queueSize the number of tracks in the display order.
     * @param skipDispatchCount increments on every pager skip dispatch (the screen's event).
     * @param skipDispatchDir +1 for a skip forward, -1 for a skip back (the last dispatch).
     * @param restartCount increments on every KNOWN restart (a forward skip under repeat-one): [restart] for one tick.
     * @return 0 for no surge, +1 for a forward surge, -1 for a backward one.
     */
    @Suppress("LongParameterList")
    fun onTick(
        dt: Float,
        prewarmActive: Boolean,
        crossfading: Boolean,
        starting: Boolean,
        sessionActive: Boolean,
        seeking: Boolean,
        entryId: Long,
        displayIndex: Int,
        queueSize: Int,
        skipDispatchCount: Int,
        skipDispatchDir: Int,
        restartCount: Int,
    ): Int {
        restart = false
        var kick = 0
        if (seen) {
            if (skipDispatchCount != prevDispatch) {
                dispatchOpen = true
                dispatchDir = if (skipDispatchDir < 0) -1 else 1
                dispatchAge = 0f
            } else {
                dispatchAge += dt
            }
            if (dispatchOpen && dispatchAge > DISPATCH_WINDOW_S) dispatchOpen = false
            val knownDir = if (dispatchOpen) dispatchDir else 0

            val identityChanged = entryId != -1L && prevEntry != -1L && entryId != prevEntry
            val markerEdge = (prewarmActive && !prevActive && !seeking) || (starting && !prevStarting) ||
                (sessionActive && !prevSession) || (crossfading && !prevCrossfade)
            if (restartCount != prevRestart) restart = true
            if (identityChanged) {
                if (knownDir != 0) {
                    kick = knownDir                       // a pager skip is a new change, always
                    dispatchOpen = false
                    announced = true
                } else if (announced) {
                    // the natural advance its marker announced: the same change, consumed
                    announced = false
                } else {
                    kick = fromDelta(prevIndex, displayIndex, queueSize)
                    announced = true
                }
            } else if (markerEdge && !announced) {
                kick = if (knownDir != 0) knownDir else 1
                if (knownDir != 0) dispatchOpen = false   // the dispatch's change is announced by this marker
                announced = true
            }
            val quiet = !prewarmActive && !crossfading && !starting
            if (quiet) {
                quietAge += dt
                if (quietAge > ANNOUNCE_LAPSE_S) announced = false
            } else {
                quietAge = 0f
            }
            // A skip back that no identity change and no marker answered within the wait: a restart (inferred).
            if (dispatchOpen && dispatchDir < 0 && dispatchAge >= RESTART_WAIT_S) {
                restart = true
                dispatchOpen = false
            }
        }
        prevActive = prewarmActive
        prevCrossfade = crossfading
        prevStarting = starting
        prevSession = sessionActive
        prevRestart = restartCount
        prevEntry = entryId
        prevIndex = displayIndex
        prevDispatch = skipDispatchCount
        seen = true
        return kick
    }

    private fun fromDelta(prev: Int, now: Int, size: Int): Int {
        if (prev < 0 || now < 0) return 1
        val delta = now - prev
        if (delta == 0) return 1
        val wrapped = size > 2 && abs(delta) == size - 1
        return if ((delta > 0) != wrapped) 1 else -1
    }

    companion object {
        /** A pager dispatch names the direction of the change it causes for this long. */
        const val DISPATCH_WINDOW_S = 2.5f

        /** A skip back unanswered for this long is read as a restart of the track. */
        const val RESTART_WAIT_S = 0.8f

        /** An announcement lapses after this long with every marker quiet (a withdrawn prewarm). */
        const val ANNOUNCE_LAPSE_S = 3f
    }
}
