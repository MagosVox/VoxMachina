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

package com.voxmachinaaudio.player.ui.verse

/*
 * The transition table of the verse band's state machine, as a PURE reducer.
 *
 * Pure means: (state, event, context) in, (state, effects) out. No clock, no coroutine, no
 * Compose. Time lives in VerseMachine, which owns the two timers the effects ask for.
 */

/** The states of the machine. */
internal enum class VersePhase {
    /** The column follows position. */
    TRACKING,

    /** A pointer is down (drag or hold): tracking is paused. */
    TOUCHED,

    /** The pointer is up and a fling is running. */
    SETTLING,

    /** Settled and scrolled away from "now": the dwell clock runs. */
    DWELL,

    /** The dwell elapsed: waiting for the next line change (or the ceiling). */
    AWAIT_LINE,

    /** The animated return to "now". */
    GLIDE_BACK,
}

/**
 * The machine's state. A new track is a new machine (see the note at [VerseEvent]), so the state names no
 * track. [touchedFrom] is the one field the tap-return needs: the state a
 * TOUCHED was entered from (or TRACKING after a seek release under the finger). [referenceIndex] is the active index captured at dwell expiry,
 * not at release.
 */
internal data class VerseState(
    val phase: VersePhase = VersePhase.TRACKING,
    val touchedFrom: VersePhase? = null,
    val referenceIndex: Int = NO_REFERENCE,
) {
    companion object {
        const val NO_REFERENCE = Int.MIN_VALUE
    }
}

/**
 * What the reducer may know besides the event. All of it is read at the moment of the event:
 * the reducer holds no clock and no list.
 *
 * @property synced `false` for an UNSYNCED text: the column is moved only by the listener's
 *   hand and never paced or recentred against position, so every event is inert.
 * @property activeIndex the first line of the active group; negative before the first stamp.
 * @property activeGroupInView the active group is wholly or partly within the viewport (the
 *   DWELL-entry guard's one question).
 * @property reduceMotion every glide becomes an instant scroll.
 * @property dwellMs the dwell figure (a START value, ratified on device).
 * @property ceilingMs the ceiling figure, measured from settle (a START value).
 */
internal data class VerseContext(
    val synced: Boolean,
    val activeIndex: Int,
    val activeGroupInView: Boolean,
    val reduceMotion: Boolean,
    val dwellMs: Long = VerseTuning.DWELL_MS,
    val ceilingMs: Long = VerseTuning.CEILING_MS,
)

/** The events of the machine. */
internal sealed interface VerseEvent {
    /** A pointer went down in the band (drag, hold or tap). */
    data object PointerDown : VerseEvent

    /** The pointer went up (a `Cancel` is treated as an up). [scrolling]: the list reports a scroll in progress. */
    data class PointerUp(val scrolling: Boolean) : VerseEvent

    /** The list's scroll finished (`isScrollInProgress` went false). */
    data object ScrollSettled : VerseEvent

    /** The dwell timer fired. */
    data object DwellElapsed : VerseEvent

    /** The ceiling timer fired. */
    data object CeilingElapsed : VerseEvent

    /** The active index changed; the new index is in the context. */
    data object ActiveIndexChanged : VerseEvent

    /** The return glide ran to its end (an interrupted glide never reports this). */
    data object GlideCompleted : VerseEvent

    // There is NO track-change event. A track change is realised by STRUCTURE: the band
    // is re-created under `key(contentKey)` (the track key, plus the swap choice), so a
    // track change disposes the machine, its scope (timers and glide) and its list
    // state, and the new band positions before its first draw. `key()` is also
    // load-bearing for the swap, the re-read and entry positioning.

    /** The seek bar released a seek or tap-seeked: the listener named a new place. */
    data object SeekReleased : VerseEvent
}

/** What the machine must do as a consequence of a transition. */
internal sealed interface VerseEffect {
    data class StartDwell(val ms: Long) : VerseEffect

    /** Measured from settle, so it starts together with the dwell. */
    data class StartCeiling(val ms: Long) : VerseEffect

    /** Cancel the dwell and the ceiling. */
    data object CancelTimers : VerseEffect

    /** Cancel a running glide (it runs in its own child scope, so its cancellation never reaches the machine). */
    data object CancelGlide : VerseEffect

    /** Centre the active group: one glide, retargeting if the index advances mid-glide. `animated=false` is `scrollToItem`. */
    data class Glide(val animated: Boolean) : VerseEffect

    /** Keep the active group centred as position advances (tracking). `animated=false` is `scrollToItem`. */
    data class Follow(val animated: Boolean) : VerseEffect
}

internal data class VerseTransition(val state: VerseState, val effects: List<VerseEffect> = emptyList())

internal object VerseReducer {

    fun reduce(state: VerseState, event: VerseEvent, ctx: VerseContext): VerseTransition {
        // An UNSYNCED text is never paced, paused or recentred.
        if (!ctx.synced) return stay(state)

        val animated = !ctx.reduceMotion
        return when (event) {
            // The "any | seek released | TRACKING" row: under a finger (TOUCHED) a seek release does
            // NOT change phase, because a TRACKING with the pointer still down would run the
            // follow under the thumb and drop the floor; it only records that the touch began
            // from TRACKING, so the pointer-up runs the normal settle and guard path.
            VerseEvent.SeekReleased -> if (state.phase == VersePhase.TOUCHED) {
                VerseTransition(state.copy(touchedFrom = VersePhase.TRACKING))
            } else {
                VerseTransition(
                    state.copy(phase = VersePhase.TRACKING, touchedFrom = null, referenceIndex = VerseState.NO_REFERENCE),
                    listOf(VerseEffect.CancelTimers, VerseEffect.CancelGlide, VerseEffect.Follow(animated)),
                )
            }

            VerseEvent.PointerDown -> pointerDown(state)
            is VerseEvent.PointerUp -> pointerUp(state, event, ctx, animated)
            VerseEvent.ScrollSettled ->
                if (state.phase == VersePhase.SETTLING) guard(state, ctx, animated) else stay(state)

            VerseEvent.DwellElapsed -> when (state.phase) {
                // The reference index is captured at dwell expiry, not at release.
                VersePhase.DWELL -> VerseTransition(
                    state.copy(phase = VersePhase.AWAIT_LINE, referenceIndex = ctx.activeIndex),
                )
                else -> stay(state)
            }

            VerseEvent.CeilingElapsed -> when (state.phase) {
                // Release-to-return is bounded by the ceiling, measured from settle.
                VersePhase.DWELL, VersePhase.AWAIT_LINE -> glideBack(state, animated)
                else -> stay(state)
            }

            VerseEvent.ActiveIndexChanged -> when (state.phase) {
                VersePhase.TRACKING -> VerseTransition(state, listOf(VerseEffect.Follow(animated)))
                VersePhase.AWAIT_LINE ->
                    if (ctx.activeIndex != state.referenceIndex) glideBack(state, animated) else stay(state)
                // The glide retargets if the index advances mid-glide.
                VersePhase.GLIDE_BACK -> VerseTransition(state, listOf(VerseEffect.Glide(animated)))
                else -> stay(state)
            }

            VerseEvent.GlideCompleted ->
                if (state.phase == VersePhase.GLIDE_BACK) {
                    VerseTransition(state.copy(phase = VersePhase.TRACKING, referenceIndex = VerseState.NO_REFERENCE))
                } else {
                    stay(state)
                }

        }
    }

    private fun stay(state: VerseState) = VerseTransition(state)

    private fun pointerDown(state: VerseState): VerseTransition {
        if (state.phase == VersePhase.TOUCHED) return stay(state)
        // A resting thumb suspends dwell and ceiling; a touch on a glide stops it (no counter-glide).
        val effects = buildList {
            add(VerseEffect.CancelTimers)
            if (state.phase == VersePhase.GLIDE_BACK) add(VerseEffect.CancelGlide)
        }
        return VerseTransition(
            state.copy(phase = VersePhase.TOUCHED, touchedFrom = state.phase, referenceIndex = VerseState.NO_REFERENCE),
            effects,
        )
    }

    private fun pointerUp(state: VerseState, event: VerseEvent.PointerUp, ctx: VerseContext, animated: Boolean): VerseTransition {
        if (state.phase != VersePhase.TOUCHED) return stay(state)
        if (event.scrolling) {
            return VerseTransition(state.copy(phase = VersePhase.SETTLING, touchedFrom = null))
        }
        return when (state.touchedFrom) {
            // A tap on a scrolled-away or returning verse returns to now.
            VersePhase.DWELL, VersePhase.AWAIT_LINE, VersePhase.GLIDE_BACK -> glideBack(state.copy(touchedFrom = null), animated)
            // A tap, or a hold released, on a tracking or settling verse: the one guard decides.
            else -> guard(state.copy(touchedFrom = null), ctx, animated)
        }
    }

    /**
     * The DWELL-entry guard: evaluated at **settle**, never at pointer up. The active group wholly
     * or partly in view returns to TRACKING (this absorbs the stray tap); otherwise
     * the dwell starts now, with the ceiling measured from the same settle.
     */
    private fun guard(state: VerseState, ctx: VerseContext, animated: Boolean): VerseTransition =
        if (ctx.activeGroupInView) {
            VerseTransition(
                state.copy(phase = VersePhase.TRACKING, touchedFrom = null, referenceIndex = VerseState.NO_REFERENCE),
                listOf(VerseEffect.Follow(animated)),
            )
        } else {
            VerseTransition(
                state.copy(phase = VersePhase.DWELL, touchedFrom = null, referenceIndex = VerseState.NO_REFERENCE),
                listOf(VerseEffect.StartDwell(ctx.dwellMs), VerseEffect.StartCeiling(ctx.ceilingMs)),
            )
        }

    private fun glideBack(state: VerseState, animated: Boolean): VerseTransition =
        VerseTransition(
            state.copy(phase = VersePhase.GLIDE_BACK, touchedFrom = null),
            listOf(VerseEffect.CancelTimers, VerseEffect.Glide(animated)),
        )
}
