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

// Heretical-owned types that cross the segregation wall.
// Zero engine.*, audio.* or data.loudness imports (charter.H1 hermeticity): the service boundary resolves and hands the lane these primitives, as RgComputed.
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution

/**
 * What the stage does to one track at one session rate, with the level it costs. Produced service-side from the engine's ONE pure
 * resolver ([resolution] is its Tempered result in the lane's own type); a null level is identity.
 *
 * @property resolution the stage's instruction (the value the builder builds from, and the one that decided `dspActive`).
 * @property creditDb the level the stage took away that the normaliser is to give back: `max(0, -net level)`, in dB; 0 for a stage that
 *   adds level. Applied by the lane's gain only to a measured loudness selection.
 * @property netLevelDb the stage's modelled loudness change through every enabled tier and `H_t`, dB.
 * @property liftDb tier 1's lift, `20·log10(1 + a)`, dB.
 * @property reachesTarget false when tier 1 stopped short of the notch's target (the shelf's bound), which the readout says.
 * @property upperLiftDb the fourth term's lift at the top of the band, `20·log10(1 + upperGain)`, dB; 0 where the term is withheld. No default: every build site states it.
 */
internal data class HereticalTemperedLevel(
    val resolution: HereticalTemperedResolution,
    val creditDb: Float,
    val netLevelDb: Double,
    val liftDb: Double,
    val reachesTarget: Boolean = true,
    val upperLiftDb: Double,
)

/**
 * ONE read of a track's loudness row for the stage: the service reads the row once per `create`, and every consumer in that `create` takes
 * the same snapshot (the stage's `P_full`, the gain's want and ceiling).
 *
 * @property tempered whether the stage runs for this track at the notch and policy the read was made at, resolved with no rate (`resolve(..., null)`): the one
 *   bit that joins `dspActive`. It never feeds the credit.
 * @property measured the row's integrated loudness and true peak, the want's inputs ([HereticalMeasuredLoudness]); null when the row holds none.
 * @property identityReason when [tempered] is false, the engine's `IdentityReason` name (a string, so the lane imports nothing); the readout maps it back.
 * @property resolveAt the stage's level at the chain's true source rate, or null for identity. A rate-free resolution never feeds the credit.
 */
internal class HereticalTemperedSnapshot(
    val tempered: Boolean,
    val measured: HereticalMeasuredLoudness?,
    val resolveAt: (sessionRateHz: Int) -> HereticalTemperedLevel?,
    val identityReason: String? = null,
)

/** The row's measured loudness, as the lane's own type (the want's inputs: `GainSourceCascade.select`'s `measuredLufs` and `measuredTruePeakDbtp`); [songId] is the row's own track, the key the service checks its loudness cache against for a session whose row was read, or a next song. */
internal data class HereticalMeasuredLoudness(val lufs: Double?, val truePeakDbtp: Double?, val songId: Long? = null)

/**
 * The stage's build input at the chain builder: [resolution] is the stage's instruction (null builds no stage); [fromRest] and [trackFrame]
 * are its reset's arguments ([com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor.reset]); [deferReset] true leaves the reset to the factory, which
 * applies it once the seek is applied (the Penitent deferred-output arm).
 */
internal class HereticalTemperedBuild(
    val resolution: HereticalTemperedResolution?,
    val fromRest: Boolean,
    val trackFrame: Long,
    val deferReset: Boolean = false,
)

/**
 * The identity of the track one `create` was asked to build: its library songId, URI, MIME and DSD witness, supplied by the service from ONE
 * observation of the queue's current track and taken once at the top of the call, so the credit and the stage of one session can never belong to one track
 * while its audio or its tag stamp belongs to another.
 */
internal class RequestIdentity(
    val songId: Long?,
    val uri: String?,
    val mime: String?,
    val dsdWitness: HereticalDsdWitness,
    /** The catalog's duration of the track, in ms; ≤ 0 when unknown. */
    val catalogDurationMs: Long = -1L,
)

/**
 * The credit-bearing tag stamp of one session: the track's decoded tag floats and the credit its stage holds, ONE immutable object, so a reader
 * never sees one track's tags with another's credit (no tearing). Written once per `create`, after the final arm decision; read by `computeRgFromCache`.
 */
internal data class HereticalRgStamp(
    val trackGainDb: Float,
    val trackPeak: Float,
    val albumGainDb: Float,
    val albumPeak: Float,
    val isOpus: Boolean,
    val creditDb: Float,
    /**
     * The row's measured loudness from this session's row read, with or without a credit: the want's fallback inputs when the
     * service's own cache is not yet current for the track (so a refresh before the cache lands never drops a Measured want to the tag floor). The cache
     * wins once current, so a late measurement still moves the want.
     */
    val measured: HereticalMeasuredLoudness? = null,
) {
    companion object {
        /** No tags, no credit: the state before any COMMIT writes (unity until the first track). */
        val EMPTY = HereticalRgStamp(Float.NaN, Float.NaN, Float.NaN, Float.NaN, false, 0f)
    }
}
