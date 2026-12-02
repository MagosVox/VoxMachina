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

// MIRROR: copied from audio/dsd/DsdDecimatorRefusals.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.dsd; the engine lane keys its DsdDecimatorBuildRefusedException by class in humanizeSessionError, this lane converts it to a BuildResult.Failed at the session factory.
package com.voxmachinaaudio.player.heretical.dsd

/**
 * The DSD decimator could not be built for a conversion: the native create answered with no handle.
 *
 * Thrown by [DsdDecimatorBridge]'s constructor (and so by [DsdToPcmSource]'s), the one funnel every construction
 * passes through, so a build that yields no handle is loud and typed and NEVER a source that reads zeros.
 * [refusal] is the code of `nativeRefusalForRates` (the `Refusal` of `dsd_decimator.h`): 1 filter taps, 2 channels,
 * 3 ratio, 4 memory ceiling, 5 rate pair no plan was designed for; 0 when the pairing was lawful and the native
 * build failed (an allocation).
 *
 * Mirrors [com.voxmachinaaudio.player.heretical.transform.ResamplerBuildRefusedException]: it is caught BY CLASS in
 * the heretical session factory and converted to a typed rejection by [refusal]: the memory ceiling (code 4) is
 * `RejectionReason.DECIMATOR_MEMORY_CEILING`, every other code `RejectionReason.DECIMATOR_BUILD_FAILED`. The
 * listener-facing sentence is that reason's `displayMessage`; [message] here is the log line, in the same voice
 * ("..., so it was not played.").
 *
 * [DsdDecimatorRoomRefusedException] and [DsdDecimatorCallRefusedException] are DIAGNOSTIC ONLY: defects of the
 * caller's sizing or state, never listener-facing.
 */
class DsdDecimatorBuildRefusedException(
    val refusal: Int,
    dsdRateHz: Int,
    outputRateHz: Int,
    channels: Int,
) : RuntimeException(
    when (refusal) {
        REFUSAL_MEMORY ->
            "The DSD conversion from $dsdRateHz Hz to $outputRateHz Hz would take more memory than the " +
                "decimator may hold, so it was not played."
        REFUSAL_CHANNELS ->
            "The DSD conversion of $channels channels is not one the decimator can build, so it was not played."
        REFUSAL_FILTER_TAPS, REFUSAL_RATIO, REFUSAL_RATE_PAIR ->
            "The DSD conversion from $dsdRateHz Hz to $outputRateHz Hz is not one the decimator was designed for, " +
                "so it was not played."
        else ->
            "The DSD conversion from $dsdRateHz Hz to $outputRateHz Hz could not be built, so it was not played."
    },
) {
    companion object {
        const val REFUSAL_FILTER_TAPS = 1
        const val REFUSAL_CHANNELS = 2
        const val REFUSAL_RATIO = 3
        const val REFUSAL_MEMORY = 4
        const val REFUSAL_RATE_PAIR = 5
    }
}

/**
 * A [DsdDecimator.process] call was given less room than `framesFor(dsdBytes)` (the native `-2`). Nothing was
 * consumed and no state moved, so it is a defect of the caller's sizing and never a lost frame. DISTINCT from
 * [DsdDecimatorCallRefusedException] so the two refusals are never conflated into one "native failed".
 */
class DsdDecimatorRoomRefusedException(
    val offeredFrames: Int,
    val requiredFrames: Int,
) : IllegalStateException(
    "DSD decimator refused the call: room for $offeredFrames frame(s) is below the $requiredFrames the bytes need",
)

/**
 * Any other native refusal of a [DsdDecimator] call (the native `-1`): an unusable handle, a null or out-of-range
 * argument, a byte count that is not whole channels, a process after the flush began, or a failed JNI array pin.
 */
class DsdDecimatorCallRefusedException(
    val call: String,
) : IllegalStateException("DSD decimator refused the $call call (native -1)")
