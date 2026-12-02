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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.modulatedCreedRefusedOnlyForUnreadRates
import com.voxmachinaaudio.player.engine.regime.modulatedDacAdmissibleRates

/**
 * Typed refusal of a fidelity-policy admission.
 *
 * A policy that cannot be honoured is refused AT THE ENGINE, by name, and the refusal is handed
 * back to the caller - never swallowed into a log line while the listener's surface believes the
 * policy is current (charter I.1, VI.1). The service returns the verdict typed from
 * `PlaybackService.applyFidelityPolicy`; the listener-facing surface is the picker gate's.
 */
enum class FidelityPolicyRefusal {
    /**
     * `MODULATED_DSD` was requested while the attached DAC offers no rate the creed can use: the
     * ADMISSIBLE set ([modulatedDacAdmissibleRates]: the DAC's witnessed native alternates, with a
     * profile, intersected with the modulator's targets) is empty, or no DAC is witnessed. The creed
     * emits native DSD only (no DoP) and only at the rates its modulator produces; with none of those on
     * the DAC it has nowhere to send a bit. A DAC with native DSD only ABOVE the modulator's targets is
     * refused exactly as one with none (the row enables on the
     * admissible set, so the row never enables onto a state where no track can play). The set the
     * constant names is the admissible one.
     */
    NO_WITNESSED_NATIVE_DSD_ALT,

    /**
     * `MODULATED_DSD` was requested while the attached DAC's sample rates were never READ (the clock-range query
     * failed and the Engine substituted its own probe list): every native alternate at a modulator rate is credited
     * by that guess alone ([modulatedCreedRefusedOnlyForUnreadRates]), so the creed offers none of them.
     * This is a refusal for want of knowledge, not a verdict on the DAC: the DAC may carry the rates, and
     * the Engine withholds only on absolute certainty. The witness trigger HOLDS the stored creed on this cause
     * instead of consuming it; the picker's grey reason and the refusal copy say the rates could not be read.
     */
    DAC_RATES_UNREAD,
}

/**
 * Pure admission verdict for [policy] against the witnessed DSD profile - `null` means admitted.
 * The ONE policy predicate: the picker's enable, the Engine's admission and the witness trigger's
 * consumption decision all read it, and it keys on the admissible rate set, never on the raw native set.
 *
 * A refusal carries its CAUSE: [FidelityPolicyRefusal.DAC_RATES_UNREAD] when the admissible set is empty only
 * because the DAC's rates were never read ([modulatedCreedRefusedOnlyForUnreadRates]), otherwise
 * [FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT]. Every caller that only asks "admitted or not" reads
 * `!= null`, unchanged.
 *
 * Only `MODULATED_DSD` is conditional today; the sacred three are admitted unconditionally
 * (their behaviour is unchanged). Wayward values are reported as admitted here (the service
 * consults this before its fork); the engine's own allowlist guard rejects them.
 */
internal fun fidelityPolicyRefusalFor(
    policy: FidelityPolicy,
    dsdProfile: DsdCapabilityScanner.DacDsdProfile?,
): FidelityPolicyRefusal? =
    if (policy == FidelityPolicy.MODULATED_DSD && modulatedDacAdmissibleRates(dsdProfile).isEmpty()) {
        if (modulatedCreedRefusedOnlyForUnreadRates(dsdProfile)) {
            FidelityPolicyRefusal.DAC_RATES_UNREAD
        } else {
            FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT
        }
    } else {
        null
    }
