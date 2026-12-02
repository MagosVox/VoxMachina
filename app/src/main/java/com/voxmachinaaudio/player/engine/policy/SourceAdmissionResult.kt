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

package com.voxmachinaaudio.player.engine.policy

import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException

/**
 * Explicit, reasoned result of source admission evaluation.
 *
 * Never collapsed to a boolean. Every result carries the reasons
 * that led to the decision, enabling diagnostics and UI reporting.
 */
sealed class SourceAdmissionResult {

    /**
     * Source is admissible to the session path as-is.
     *
     * [reasons] lists the acceptance reasons for each evaluated dimension
     * (channel count, sample rate, PCM encoding, channel layout).
     */
    data class Admitted(
        val reasons: List<AdmissionReason>,
    ) : SourceAdmissionResult()

    /**
     * Source is not directly admissible but could become admissible
     * after the listed transformations are applied.
     *
     * [requirements] names what must occur before admission.
     * [reasons] explains why each transformation is needed.
     * [resamplePlan] carries explicit target-rate truth when RESAMPLE
     * is among the requirements. Null for channel-shape-only transforms.
     */
    data class RequiresTransformation(
        val requirements: List<TransformationRequirement>,
        val reasons: List<AdmissionReason>,
        val resamplePlan: ResamplePlan? = null,
    ) : SourceAdmissionResult()

    /**
     * Source is rejected outright. No known transformation can make
     * it admissible to the current session path.
     *
     * [reasons] explains why the source was rejected.
     * [resamplerRefusal] is the typed refusal, with its listener sentence and both rates, when
     * [AdmissionReason.RESAMPLER_MEMORY_CEILING] is among the reasons; null otherwise. Each door that refuses the
     * track hands it on instead of an untyped "rejected" (see [ResamplerBuildRefusedException]).
     */
    data class Rejected(
        val reasons: List<AdmissionReason>,
        val resamplerRefusal: ResamplerBuildRefusedException? = null,
    ) : SourceAdmissionResult()
}
