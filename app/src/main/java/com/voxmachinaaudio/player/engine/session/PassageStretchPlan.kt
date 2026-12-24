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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The beat each side of one crossfade carries: the [outgoing] track's tail (its period and its last beat back from its
 * decoded end) and the [incoming] track's head (its period and its first beat from its start).
 */
internal data class PassageBeats(val outgoing: BeatGrid, val incoming: BeatGrid)

/**
 * How many of the outgoing track's frames a beat-matched crossfade holds. Pure; allocates nothing.
 *
 * With pA and pB the beat periods, e the outgoing beat back from its end, b the incoming beat from its start and D the
 * DSP chain's delay, all in output frames, and s = pB / pA (one held frame plays as s frames), the beats coincide when
 * h = e + b/s + D(1/s - 1), and again at every whole pA from there. The mix then lasts span = round(h * s).
 */
internal object PassageStretchPlan {
    /** Output frames one held frame plays as: s = pB / pA. */
    fun stretchOf(beats: PassageBeats): Double = beats.incoming.periodSec / beats.outgoing.periodSec

    /** The mix's length for [heldFrames] held frames. */
    fun spanFor(heldFrames: Long, stretch: Double): Long = (heldFrames * stretch).roundToLong()

    /**
     * The largest h that fits, or 0 for no plan. All lengths are output frames.
     *
     * @param todayFrames the fade an unmatched crossfade would run here: the mix never lasts longer, nor under half.
     * @param maxHeldFrames the bound on h: the least of half of each track, the outgoing one's remaining frames less the end
     *   slack and the hold's capacity.
     * @param minFrames the shortest hold or mix.
     */
    fun heldFrames(
        beats: PassageBeats,
        outputRateHz: Int,
        chainDelayFrames: Int,
        todayFrames: Long,
        maxHeldFrames: Long,
        minFrames: Long,
    ): Long {
        if (!PassageAdmission.admitsStretch(beats.outgoing.periodSec, beats.incoming.periodSec, outputRateHz)) return 0L
        val s = stretchOf(beats)
        val periodA = beats.outgoing.periodSec * outputRateHz
        val e = beats.outgoing.beatSec * outputRateHz
        val b = beats.incoming.beatSec * outputRateHz
        val base = e + b / s + chainDelayFrames * (1.0 / s - 1.0)
        val bound = min(maxHeldFrames, floor(todayFrames / s).toLong())
        if (bound < 1L || !base.isFinite()) return 0L
        // The last beat position that rounds to the bound or under.
        val fitted = base + floor((bound + 0.5 - base) / periodA) * periodA
        var held = fitted.roundToLong()
        if (held > bound) held = (fitted - periodA).roundToLong()
        if (held < minFrames || held < 1L) return 0L
        val span = spanFor(held, s)
        return if (span < minFrames || 2L * span < todayFrames) 0L else held
    }
}

/**
 * The plan one held tail runs under. One instance per host, filled at engagement and emptied by [clear]: nothing is
 * allocated per crossfade. Pacing thread only.
 *
 * A change to the DSP chain while the mix runs does not move the latched plan: at worst the beats part by the change in
 * the chain's delay for the rest of that one crossfade.
 */
internal class LatchedStretchPlan {
    /** h; 0 with no plan. */
    var heldFrames = 0
        private set

    /** The mix's output frames. */
    var spanFrames = 0
        private set

    var chainDelayFrames = 0
        private set

    /** Output frames per held frame; 1 with no plan. */
    var stretch = 1.0
        private set

    /** One of the outgoing track's beats, in frames from the first held frame; it may lie outside the hold. */
    var beatFrame = 0.0
        private set

    /** Held frames between beats. */
    var beatPeriodFrames = 0.0
        private set

    val active: Boolean get() = heldFrames > 0

    /** The chain's ring-out reached the hold: its end is no longer the outgoing track's end. */
    var ringOutHeld = false
        private set

    fun noteRingOut() {
        ringOutHeld = true
    }

    /** Latch [held], a figure [PassageStretchPlan.heldFrames] returned for these arguments. */
    fun latch(held: Long, beats: PassageBeats, outputRateHz: Int, chainDelay: Int) {
        heldFrames = held.toInt()
        ringOutHeld = false
        stretch = PassageStretchPlan.stretchOf(beats)
        spanFrames = PassageStretchPlan.spanFor(held, stretch).toInt()
        chainDelayFrames = chainDelay
        // Held frame 0 is mix frame 0, and the chain still holds the outgoing track's last D frames at the cut.
        beatFrame = held + chainDelay - beats.outgoing.beatSec * outputRateHz
        beatPeriodFrames = beats.outgoing.periodSec * outputRateHz
    }

    /** Whether the hold about to be mixed is still the one planned. True with no plan. */
    fun holds(held: Int, chainDelay: Int, chainBusy: Boolean): Boolean =
        !active || (held == heldFrames && chainDelay == chainDelayFrames && !chainBusy && !ringOutHeld)

    fun clear() {
        heldFrames = 0
        spanFrames = 0
        chainDelayFrames = 0
        ringOutHeld = false
        stretch = 1.0
        beatFrame = 0.0
        beatPeriodFrames = 0.0
    }
}
