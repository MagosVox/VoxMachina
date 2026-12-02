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

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The heard law of one Passage crossfade, pure and immutable. Terms: [gA] and [gB] are the
 * two tracks' levels (linear), U = max(gA, gB), R the crossfade in frames. Track X is heard at min(gX, g(k)) with
 * g(k) = gFrom + (gB - gFrom) * (k + 1) / R for k = 0 ... R - 1, and the mix scales it relative to the wire factor [wire]:
 * cX(k) = min(gX, g(k)) / wire, so each scale is at most 1.
 *
 * - **[held]**: the wire factor is held at U for the crossfade (the gain changes once, at the crossfade's edge): gFrom = gA,
 *   wire = U. Into a louder track (gA < gB) that is the wire (B's factor from the cut) and it is always held; into a
 *   quieter one (gA > gB) it is held only when the sink moved its factor to the crossfade's end: cA(k) = g(k) / gA gliding
 *   down to gB / gA, cB = gB / gA.
 * - **Not held** (a quieter track whose sink did not move its factor): the wire is B's from the cut, so g(k) = gB throughout
 *   and wire = gB (cA = min(1, gA / gB), cB = 1).
 *
 * gA = gB gives cA = cB = 1 in either form. An unreadable level (zero, negative, non-finite) on either side gives
 * both levels 1, so the scales are 1.
 */
internal class PassageLaw private constructor(val gA: Float, val gB: Float, val held: Boolean) {
    /** g(0)'s origin: A's level when the wire is held at U, else B's (g is constant). */
    val gFrom: Float = if (held) gA else gB

    /** The wire factor the scales are relative to: U when held, else B's level. */
    val wire: Float = if (held) max(gA, gB) else gB

    /** The same levels with the wire held at U. */
    fun withWireHeld(): PassageLaw = PassageLaw(gA, gB, held = true)

    companion object {
        /** No scaling: both levels 1. */
        val UNITY = PassageLaw(1f, 1f, held = false)

        /** The law for levels [levelA] and [levelB]: held into a louder or an equal track (the wire is B's from the cut), not held into a quieter one. */
        fun of(levelA: Float, levelB: Float): PassageLaw {
            val readable = levelA > 0f && levelB > 0f && levelA.isFinite() && levelB.isFinite()
            if (!readable) return UNITY
            return PassageLaw(levelA, levelB, held = levelA <= levelB)
        }
    }
}

/**
 * The Passage's one mixing site (`charter.C1(a)`): a pure function.
 *
 * out = cA(k) * wA * A + cB(k) * wB * B, with wA = cos(theta) / (cos(theta) + sin(theta)) and
 * wB = sin(theta) / (cos(theta) + sin(theta)), theta = (pi/2) * (i / span) for frame index i of the span, and
 * cA(k), cB(k) <= 1 from the [PassageLaw]. The weights sum to 1, so the sum is a convex combination of cA*A and cB*B, and no
 * sample exceeds the larger of |cA*A| and |cB*B|: the mix cannot clip where its inputs alone would not. The bound is
 * also enforced on the result, so float rounding cannot exceed it by an ulp.
 *
 * It is the only summation of the outgoing tail and the incoming stream. The Passage's host calls it, for the natural fade
 * with the held tail and the chain's output, and for the skip fade with the withdrawn segment and the chain's output. Each frame
 * costs one cos, one sin and the law's two scales, in double. No allocation, no state.
 */
internal object PassageMix {
    /**
     * Mix [frames] interleaved frames of [a] (from [aOffsetFrames]) with [b] (from [bOffsetFrames]) into [out]
     * (from [outOffsetFrames]); the first frame mixed is frame [firstIndex] of a [span]-frame fade. [out] may be
     * the same array as [a] or [b] at the same offset (each sample is read before it is written).
     *
     * @param law the crossfade's heard law; the per-frame scales are cA(k) = min(gA, g(k)) / wire and cB(k) = min(gB, g(k)) / wire.
     */
    fun mix(
        a: FloatArray, aOffsetFrames: Int,
        b: FloatArray, bOffsetFrames: Int,
        out: FloatArray, outOffsetFrames: Int,
        frames: Int, channels: Int,
        firstIndex: Int, span: Int,
        law: PassageLaw,
    ) {
        val gA = law.gA.toDouble()
        val gB = law.gB.toDouble()
        val gFrom = law.gFrom.toDouble()
        val wire = law.wire.toDouble()
        for (f in 0 until frames) {
            val i = firstIndex + f
            val theta = (Math.PI / 2.0) * (i.toDouble() / span.toDouble())
            val c = cos(theta)
            val s = sin(theta)
            val d = c + s
            // The heard law at this frame (the per-frame ramp of FloatPayloadAssembler.applyRampedGain), and its two scales.
            val g = gFrom + (gB - gFrom) * ((i + 1).toDouble() / span.toDouble())
            val cA = (min(gA, g) / wire).toFloat()
            val cB = (min(gB, g) / wire).toFloat()
            val gainA = (cA * (c / d)).toFloat()
            val gainB = (cB * (s / d)).toFloat()
            val aBase = (aOffsetFrames + f) * channels
            val bBase = (bOffsetFrames + f) * channels
            val oBase = (outOffsetFrames + f) * channels
            for (ch in 0 until channels) {
                val av = cA * a[aBase + ch]
                val bv = cB * b[bBase + ch]
                val bound = max(abs(av), abs(bv))
                val sum = gainA * a[aBase + ch] + gainB * b[bBase + ch]
                out[oBase + ch] = if (sum > bound) bound else if (sum < -bound) -bound else sum
            }
        }
    }
}
