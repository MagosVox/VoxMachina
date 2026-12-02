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

package com.voxmachinaaudio.player.audio.dsd

/**
 * What one modulated track's CHAIN is: the source rate it is decoded at, the DSD rate it is
 * modulated to, and the modulating unit's own description of the chain between them.
 * The modulated session's modulator facts, its Signal Path card and its
 * format line are built from this, never from constants: [description] comes from
 * [DsdModulatorBridge.describe] (the unit's answer for this exact source/target pair), so a changed
 * chain changes every reader of it.
 *
 * Minimal on purpose: what the reader and the per-track modulator facts need, nothing speculative.
 * The SOURCE's own truth (codec, bit depth, channels) is not carried here: it is `SourceMetadata`,
 * which the session and the boundary publish already receive separately. It is NOT a
 * `DsdStreamInfo` (there is no DSD file) and is never converted to one.
 *
 * @property sourceRateHz the source's sample rate in Hz.
 * @property target the DSD rate the track is modulated to.
 * @property description the unit's description of the chain for ([sourceRateHz], [target]).
 */
data class ModulatedStreamSpec(
    val sourceRateHz: Int,
    val target: DsdRate,
    val description: DsdModulatorBridge.Description,
) {
    /** The unit's intrinsic headroom in dB re PCM full scale (the SACD 50 % modulation reference; never a "loss"). */
    val headroomDb: Double get() = description.headroomDb

    /**
     * The oversampling chain for the Signal Path, derived from [description]: the exact rational
     * front end when the source is in the 48 kHz family, then the halfband stages' product.
     * `"147/80 -> x64"` or `"x64"` (the arrow is the ASCII form; the card draws its own glyph).
     */
    val oversampleLabel: String
        get() {
            val halfband = 1 shl description.stageCount
            return if (description.rationalFrontEnd) {
                "${description.rationalP}/${description.rationalQ} -> x$halfband"
            } else {
                "x$halfband"
            }
        }

    /** Total source frames expressed in the packed native transport rate, multiply-first (see [ModulatedTimeline]). */
    fun packedFramesFor(sourceFrames: Long, packedRateHz: Long): Long =
        ModulatedTimeline.framesAtRate(sourceFrames, packedRateHz, sourceRateHz.toLong())

    companion object {
        /**
         * Builds the spec for a (source, target) pair, asking the unit for its description.
         * [describe] is injectable so a JVM test can stand in for the native library.
         *
         * @throws DsdModulatorBridge.DsdModulatorRefusedException when the unit refuses the pair
         *   (a conforming caller checked [DsdModulatorSupport.supports] first).
         */
        fun of(
            sourceRateHz: Int,
            target: DsdRate,
            describe: (sourceRateHz: Int, targetRateHz: Int) -> DsdModulatorBridge.Description =
                DsdModulatorBridge.Companion::describe,
        ): ModulatedStreamSpec = ModulatedStreamSpec(
            sourceRateHz = sourceRateHz,
            target = target,
            description = describe(sourceRateHz, target.bitRateHz.toInt()),
        )
    }
}
