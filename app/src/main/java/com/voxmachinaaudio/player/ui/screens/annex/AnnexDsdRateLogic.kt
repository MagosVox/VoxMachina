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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.regime.RegimeAdmissionFilter

/**
 * Pure helper functions extracted from `ArtificersAnnexScreen.kt` for the
 * DSD transport subsection.
 *
 * All three functions are free of Compose dependencies and are testable on plain JVM.
 */

/**
 * Formats a raw sample rate in Hz as a human-readable kHz string.
 *
 * Integer multiples of 1000 Hz are rendered without a decimal (e.g. `192000 → "192 kHz"`).
 * Non-integer-kHz rates (e.g. `44100`) render to one decimal place (`"44.1 kHz"`).
 *
 * @param rateHz Raw sample rate in Hz.
 * @return Formatted kHz label suitable for dropdown display.
 */
internal fun annexFormatRateHz(rateHz: Int): String = when {
    rateHz % 1000 == 0 -> "${rateHz / 1000} kHz"
    else -> "${"%.1f".format(rateHz / 1000.0)} kHz"
}

/**
 * Formats a bit depth as a dignified full label (e.g. `24 → "24-bit"`).
 *
 * Used everywhere a surface shows a word width — the fidelity stamp and the Wide picker
 * among them — so no surface reads the undignified "24b" shorthand.
 */
internal fun annexFormatDepthBits(bits: Int): String = "$bits-bit"

/**
 * Speculative admission probe — runs [RegimeAdmissionFilter.admit] against
 * the cached descriptor profiles for each candidate PCM rate at stereo,
 * keeping only rates that survive all seven admission stages. Sorted high-to-low
 * so the dropdown default (first item) is the highest admissible rate.
 *
 * Pure function — assumes [RegimeAdmissionFilter.admit] is a pure function
 * of `(profiles, candidate format)` with no live session-state dependencies.
 *
 * @param profiles  Descriptor profiles advertised by the connected DAC.
 * @param quirkProfile  Quirk profile for the connected device.
 * @return Candidate PCM rates (in Hz) that pass all seven admission stages, sorted descending.
 */
internal fun annexComputeAdmissiblePcmRates(
    profiles: List<DescriptorProfile>,
    quirkProfile: DeviceQuirkProfile,
): List<Int> {
    if (profiles.isEmpty()) return emptyList()
    val candidateRates = profiles.flatMapTo(HashSet()) { it.sampleRates }.sortedDescending()
    return candidateRates.filter { rate ->
        val result = RegimeAdmissionFilter.admit(
            profiles = profiles,
            requestedSampleRateHz = rate,
            requestedChannelCount = 2,
            quirkProfile = quirkProfile,
        )
        result.admitted.isNotEmpty()
    }
}

/**
 * Compute the user-facing reason text when the configured override references
 * a capability the current DAC does not expose. Returns null when the override
 * is consistent with the DAC's capabilities (no warning needed).
 *
 * @param override           The currently configured [DsdTransportOverride].
 * @param dopCapableRates    DoP-capable [DsdRate] entries for the connected DAC; empty when no DoP path.
 * @param admissiblePcmRates PCM rates (Hz) that survive the speculative admission probe; empty when none.
 * @return A non-null user-facing warning string when there is a capability mismatch, null otherwise.
 */
internal fun annexComputeMismatchReason(
    override: DsdTransportOverride,
    dopCapableRates: List<DsdRate>,
    admissiblePcmRates: List<Int>,
): String? = when (override) {
    is DsdTransportOverride.Auto -> null
    DsdTransportOverride.ForceDoP -> {
        if (dopCapableRates.isEmpty()) "This DAC has no DoP path." else null
    }
    is DsdTransportOverride.ForceDoPCeiling -> {
        if (override.maxDsdRate !in dopCapableRates) {
            "This DAC has no DoP path for ${override.maxDsdRate.displayName}."
        } else null
    }
    is DsdTransportOverride.ForcePcm -> {
        if (override.outputRateHz !in admissiblePcmRates) {
            "This DAC does not advertise an admissible PCM path at ${annexFormatRateHz(override.outputRateHz)}."
        } else null
    }
}
