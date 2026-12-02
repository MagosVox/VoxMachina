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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.engine.policy.AdmissionReason

/**
 * The resampler could not be built for a conversion: its working set would pass the memory ceiling
 * ([AdmissionReason.RESAMPLER_MEMORY_CEILING]), or the native layer answered with no handle
 * ([AdmissionReason.RESAMPLER_BUILD_FAILED]).
 *
 * Thrown by [NativeResamplingPcmSource]'s constructor, the one funnel every construction site passes through
 * (admission's [TransformationFactory] RESAMPLE arm and the hot-swappable wrapper's rebuilds alike), so a build
 * that yields no handle is loud and typed and NEVER a source that reads zeros.
 *
 * It is also the ONE HOME of the listener's sentence for the refusal: the admission door builds the same exception
 * from the rates it knows ([com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult.Rejected.resamplerRefusal])
 * and carries it through the probe outcome ([com.voxmachinaaudio.player.engine.workflow.ProbeOutcome.Rejected]) to
 * every door that refuses a track: the cold-start door adds its [com.voxmachinaaudio.player.engine.EngineError]
 * from it, the queue's pipeline-build and prewarm doors and [TransformationFactory] throw it (their callers catch, and
 * the cold-start door's re-probe surfaces it). Every path ends at
 * `SessionCreationDispatcher.humanizeSessionError`, which keys it by CLASS to E23 SKIP_UNSUPPORTED as
 * "Track skipped — [message]". [message] is the listener-facing sentence, in the voice of the lane's static refusal
 * copy ("…, so it was not played."), with this conversion's rates named.
 */
class ResamplerBuildRefusedException(
    val reason: AdmissionReason,
    sourceRateHz: Int,
    targetRateHz: Int,
) : RuntimeException(
    when (reason) {
        AdmissionReason.RESAMPLER_MEMORY_CEILING ->
            "The sample-rate conversion from $sourceRateHz Hz to $targetRateHz Hz would take more memory than the " +
                "resampler may hold, so it was not played."
        else ->
            "The sample-rate conversion from $sourceRateHz Hz to $targetRateHz Hz could not be built, so it was not played."
    },
)
