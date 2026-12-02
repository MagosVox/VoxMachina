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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The read-only face of the seek-display record: the six facts a consumer
 * other than the slider may read. All six are
 * written ONLY by gesture handlers ([SeekDisplayState.beginDrag], [SeekDisplayState.dragTo],
 * [SeekDisplayState.pinAnchor], [SeekDisplayState.endDrag]) and by the one stamp the screen makes
 * at seek dispatch ([SeekDisplayState.stampSeekTargetMs]), and never during composition, so a
 * reader composed after the slider in the same frame sees no order-dependent skew. The anchor
 * itself ([SeekDisplayState.seekAnchorProgress]) is deliberately absent: it carries the slider's
 * composition-time release clause, which the verse must not inherit.
 */
internal interface SeekDisplayReader {
    /** A scrub is in progress. */
    val isDragging: Boolean

    /** The fraction under the finger while [isDragging]. */
    val dragProgress: Float

    /** The fraction of the most recent seek, or `-1f` before any; release-independent. */
    val lastSeekTargetProgress: Float

    /** Count of seeks made so far; one per tap-seek or drag-release, never reset. */
    val seekSerial: Int

    /**
     * The exact millisecond target of the most recent seek, as the screen dispatched it
     * (`onSeekMs`), or `-1L` before any. Stamped at seek time, so it is correct even inside
     * the post-track-change window where the reported duration is still the previous track's.
     */
    val lastSeekTargetMs: Long

    /** Count of scrubs begun so far (one per [SeekDisplayState.beginDrag]), never reset: the edge a stuck [isDragging] cannot fake. */
    val dragSerial: Int
}

/**
 * The Now Playing seek bar's
 * **seek-display record** -- the one place that holds what the bar is *showing* as opposed to
 * what the engine last *reported*.
 *
 * Until this gate the five pieces below were private locals of `ElegantSlider`. They now live
 * here, remembered once at screen level above the slider's call site and passed in, so a later
 * gate can read the same record without a second position flow:
 *
 *  1. [isDragging] -- a scrub is in progress.
 *  2. [dragProgress] -- the fraction under the finger while scrubbing.
 *  3. [seekAnchorProgress] -- the pinned seek-target fraction (`-1f` = unset) that holds the
 *     displayed position at the seek target until the engine catches up. It prevents the flash
 *     where a stale engine snapshot briefly shows the old position between seek dispatch and
 *     the pacing loop's processing (~10-100 ms).
 *  4. [releaseAnchorIfSettled] -- the release clause (state write; see "Frame order" below).
 *  5. [displayProgress] / [displayMs] -- the derived displayed fraction and millisecond value,
 *     with the precedence `isDragging -> dragProgress`, else the anchor, else the live value.
 *
 * ### The slider's use of the record
 * `ElegantSlider` calls these members at exactly the points in composition and in its gesture
 * handlers where it reads and writes the record; same values on the same frames, same
 * release timing, same callbacks.
 *
 * ### Frame order (load-bearing -- preserved verbatim from the pre-hoist slider)
 * In one composition of `ElegantSlider` the order is: [displayProgress] is read **first**;
 * then [releaseAnchorIfSettled] runs (a state write *during composition*); then [displayMs] is
 * read later, while the timestamp row is built. Consequently on the frame where the anchor
 * releases, [displayProgress] still reports the anchor (it was read before the release), while
 * [displayMs] already reports the live position; the write to [seekAnchorProgress] invalidates
 * the slider's scope and the next frame shows the live value in both. That one-frame ordering
 * is today's shipped behaviour; any consumer, and any future edit, must not reorder these
 * three calls without a doctrinal amendment.
 *
 * ### Recomposition scope
 * The fields are Compose snapshot state, read only **inside** the members above. The holder
 * itself is a stable reference that no composable reads state through at screen level, so the
 * screen composable does not subscribe to any of it; only the composable that calls a member
 * (today, `ElegantSlider`) is invalidated by it -- the same scope that owned the locals before.
 * The writers are methods (setters are private) so every mutation passes through a named seam.
 *
 * ### The verse's read
 * The verse reads the record only through [SeekDisplayReader] (`VerseSeekHold`): [isDragging] and
 * [dragProgress] to follow a live scrub, [lastSeekTargetProgress], [lastSeekTargetMs] and [seekSerial]
 * to hold its own anchor through the USB coherence-zero window, and [dragSerial] to distrust a drag
 * left standing across a track change. It owns its own release clause (a non-zero position report
 * after a zero, convergence, or a track change) and does NOT inherit the `progress < 0.005f`
 * zero-release that [releaseAnchorIfSettled] applies on the USB path. The frame-order contract above
 * is per-composable: it binds `ElegantSlider`'s own read / release / read order; the verse's read
 * point is its own.
 *
 * Writers: `ElegantSlider` only, plus the one stamp `NowPlayingScreen`'s `onSeekMs` makes at
 * dispatch ([stampSeekTargetMs]); every other reader is read-only ([SeekDisplayReader]).
 */
@Stable
internal class SeekDisplayState : SeekDisplayReader {

    /** A scrub is in progress. */
    override var isDragging: Boolean by mutableStateOf(false)
        private set

    /** The fraction (0f..1f) under the finger while [isDragging]; meaningless otherwise. */
    override var dragProgress: Float by mutableFloatStateOf(0f)
        private set

    /** The pinned seek-target fraction, or [ANCHOR_UNSET] when no seek is awaiting the engine. */
    var seekAnchorProgress: Float by mutableFloatStateOf(ANCHOR_UNSET)
        private set

    /** True while a seek anchor is pinned ([seekAnchorProgress] is set). */
    val hasAnchor: Boolean get() = seekAnchorProgress >= 0f

    /**
     * The fraction of the most recent seek (tap or drag-end), or [ANCHOR_UNSET] before any.
     * Stamped ONLY by [pinAnchor] and **release-independent**: [releaseAnchorIfSettled],
     * [beginDrag], [dragTo] and [endDrag] never touch it, so it survives the slider's
     * coherence-zero release. The slider does not read it; it exists so a read-only consumer
     * can hold its own anchor without a second anchor mechanism.
     */
    override var lastSeekTargetProgress: Float by mutableFloatStateOf(ANCHOR_UNSET)
        private set

    /**
     * Count of seeks made so far; incremented once per [pinAnchor] and never reset. A consumer
     * compares it with a remembered value to learn that a new seek has happened, even when
     * [lastSeekTargetProgress] repeats. Release-independent, like [lastSeekTargetProgress].
     */
    override var seekSerial: Int by mutableIntStateOf(0)
        private set

    /**
     * The exact millisecond of the
     * most recent seek, stamped by the screen's `onSeekMs` at dispatch via [stampSeekTargetMs].
     * Not read by the slider; release-independent like [lastSeekTargetProgress].
     */
    override var lastSeekTargetMs: Long by mutableLongStateOf(NO_TARGET_MS)
        private set

    /**
     * Scrubs begun so far; incremented
     * by [beginDrag] only. A consumer that must distrust an `isDragging` left standing by a
     * restarted gesture (`pointerInput(durationMs)`) waits for this to move. Not read by the slider.
     */
    override var dragSerial: Int by mutableIntStateOf(0)
        private set

    /**
     * The fraction the bar draws: the drag position while scrubbing, else the seek anchor while
     * one is pinned, else the engine-reported [progress]. Precedence is the shipped `when` order.
     *
     * @param progress engine-reported playback fraction (0f..1f).
     */
    fun displayProgress(progress: Float): Float = when {
        isDragging -> dragProgress
        hasAnchor -> seekAnchorProgress
        else -> progress
    }

    /**
     * The millisecond value the left timestamp shows; same precedence as [displayProgress].
     *
     * @param positionMs engine-reported position.
     * @param durationMs track duration used to scale a fraction back to milliseconds.
     */
    fun displayMs(positionMs: Long, durationMs: Long): Long = when {
        isDragging -> (dragProgress * durationMs).toLong()
        hasAnchor -> (seekAnchorProgress * durationMs).toLong()
        else -> positionMs
    }

    /**
     * The release clause: clears the anchor once [shouldReleaseAnchor] says the engine has
     * converged on it (or, on the USB path only, once the coherence gate's sustained zero is
     * reported). A state write performed *during composition*; see the class KDoc, "Frame order".
     * The predicate is shared with the verse's seek hold, which reads it through this hoisted record
     * with the zero escape off.
     *
     * @param progress engine-reported playback fraction (0f..1f).
     * @param hasCoherenceGateZero true on the USB path; forwarded to [shouldReleaseAnchor].
     */
    fun releaseAnchorIfSettled(progress: Float, hasCoherenceGateZero: Boolean) {
        if (hasAnchor &&
            shouldReleaseAnchor(progress, seekAnchorProgress, hasCoherenceGateZero)) {
            seekAnchorProgress = ANCHOR_UNSET
        }
    }

    /** Scrub begins at [fraction]: drag on, any pinned anchor dropped. */
    fun beginDrag(fraction: Float) {
        dragSerial += 1
        isDragging = true
        seekAnchorProgress = ANCHOR_UNSET
        dragProgress = fraction
    }

    /**
     * The finger moves to [fraction].
     *
     * @return the scrub direction: `1f` forward, `-1f` backward, `0f` for a movement of
     *   `0.001f` or less (the shipped threshold).
     */
    fun dragTo(fraction: Float): Float {
        val prev = dragProgress
        dragProgress = fraction
        return (dragProgress - prev).let {
            when { it > 0.001f -> 1f; it < -0.001f -> -1f; else -> 0f }
        }
    }

    /**
     * Pins the seek-target anchor at [fraction]: a drag released at [fraction], or a tap.
     * Drag-end calls this with [dragProgress] *before* dispatching the seek and *before*
     * [endDrag], preserving the shipped handler order.
     */
    fun pinAnchor(fraction: Float) {
        seekAnchorProgress = fraction
        lastSeekTargetProgress = fraction
        seekSerial += 1
    }

    /** Stamps the exact millisecond target of the seek being dispatched (the screen's `onSeekMs`, before the seek is sent). */
    fun stampSeekTargetMs(targetMs: Long) {
        lastSeekTargetMs = targetMs
    }

    /** Scrub ends (release or cancel): drag off. Never touches the anchor or [dragProgress]. */
    fun endDrag() {
        isDragging = false
    }

    internal companion object {
        /** Sentinel for "no anchor pinned". */
        const val ANCHOR_UNSET: Float = -1f

        /** Sentinel for "no seek has been stamped". */
        const val NO_TARGET_MS: Long = -1L
    }
}
