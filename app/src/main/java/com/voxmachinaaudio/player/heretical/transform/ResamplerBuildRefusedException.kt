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

// MIRROR: audio/transform/ResamplerBuildRefusedException.kt per charter.H1 (zero cross-imports).
// HERETICAL DELTA: the engine lane's AdmissionReason is replaced by the lane's own [ResamplerRefusalReason].
package com.voxmachinaaudio.player.heretical.transform

/** Why a resampler build or filter-mode offer was refused (the heretical twin of the engine's AdmissionReason pair). */
enum class ResamplerRefusalReason(val message: String) {
    /** The conversion's working set would pass the resampler's per-handle memory ceiling (the sole refusal ground). */
    MEMORY_CEILING("resampler memory ceiling"),

    /** The native layer answered a build with no handle for a reason other than the ceiling. */
    BUILD_FAILED("resampler could not be built"),
}

/**
 * The resampler could not be built for a conversion ([ResamplerRefusalReason]).
 *
 * Thrown by [NativeResamplingPcmSource]'s constructor, the one funnel every construction site passes through, so a
 * build that yields no handle is loud and typed and NEVER a source that reads zeros. The session factory catches it
 * at its two resampler-construction sites and returns the lane's typed rejection. [message] is the listener-facing
 * sentence.
 */
class ResamplerBuildRefusedException(
    val reason: ResamplerRefusalReason,
    sourceRateHz: Int,
    targetRateHz: Int,
) : RuntimeException(
    when (reason) {
        ResamplerRefusalReason.MEMORY_CEILING ->
            "The sample-rate conversion from $sourceRateHz Hz to $targetRateHz Hz would take more memory than the " +
                "resampler may hold, so it was not played."
        ResamplerRefusalReason.BUILD_FAILED ->
            "The sample-rate conversion from $sourceRateHz Hz to $targetRateHz Hz could not be built, so it was not played."
    },
)
