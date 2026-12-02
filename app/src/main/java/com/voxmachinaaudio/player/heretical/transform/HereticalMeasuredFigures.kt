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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import java.util.Locale

/**
 * The measured passband ripple, -3 dB point and phase deviation of the running pair under a minimum-phase mode, read from the
 * native `describe` (mirror of the engine lane's declared-figures copy in `audio/diagnostics/ResamplerConfigurationCopy.kt`; the
 * lanes are segregated, so the words are written twice). [parts] is empty where the pair was not measured.
 */
internal class HereticalMeasuredFigures(private val parts: List<String>) {

    /** The plain readout (the Pipeline Card's "Measured" row). */
    val readout: String
        get() = if (parts.isEmpty()) "unmeasured for this pair" else "measured: " + parts.joinToString(", ")

    /** The picker's elevated sentence. */
    val pickerText: String
        get() = if (parts.isEmpty()) "For the pair that plays, these figures are unmeasured."
        else "For the pair that plays, declared as measured: " + parts.joinToString(", ") + "."
}

/**
 * The figures of [src] to [tgt] under [mode] at [channels] channels, or null when [mode] is not a minimum-phase mode, the pair does
 * not convert, the native layer is absent or the description is refused.
 */
internal fun hereticalMeasuredFigures(src: Int, tgt: Int, channels: Int, mode: ResamplerFilterMode): HereticalMeasuredFigures? {
    if (mode != ResamplerFilterMode.MINIMUM_PHASE && mode != ResamplerFilterMode.APODIZING) return null
    if (src <= 0 || tgt <= 0 || src == tgt) return null
    val d = try {
        NativeResamplerBridge.describe(src, tgt, mode.nativeValue, channels.coerceAtLeast(1))
    } catch (_: LinkageError) {
        null
    } ?: return null
    if (d.status != 0) return null
    val parts = buildList {
        if (!d.passbandRippleDb.isNaN()) {
            add(if (d.passbandRippleDb < 0.0005) "ripple below 0.001 dB" else "ripple ${String.format(Locale.US, "%.3f", d.passbandRippleDb)} dB")
        }
        if (!d.minus3dBHz.isNaN()) add("−3 dB at ${String.format(Locale.US, "%.2f", d.minus3dBHz / 1000.0)} kHz")
        if (!d.phaseDeviationDeg.isNaN()) add("phase deviation ${String.format(Locale.US, "%.1f", d.phaseDeviationDeg)}°")
    }
    return HereticalMeasuredFigures(parts)
}
