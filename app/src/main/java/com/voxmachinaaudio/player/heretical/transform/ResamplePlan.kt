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

// MIRROR: copied from audio/transform/ResamplePlan.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.transform.{ResampleMode, ResamplerFilterMode}.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Immutable data holder describing an explicit resample requirement.
 *
 * Created when a rate mismatch is detected; consumed by
 * transformation assembly when constructing [NativeResamplingPcmSource].
 *
 * Target-rate truth is never implicit or guessed downstream.
 * This plan carries the exact source and target rates.
 */
data class ResamplePlan(
    /** Source sample rate in Hz (as reported by upstream). */
    val sourceRateHz: Int,
    /** Target sample rate in Hz (the session's admissible rate). */
    val targetRateHz: Int,
    /** Resampling algorithm to use. */
    val mode: ResampleMode = ResampleMode.POLYPHASE_WINDOWED_SINC,
    /**
     * Native filter mode (Iron Furnace).
     * Selects window function, passband factor, and phase characteristics.
     * Settled at session assembly. Propagated to native via
     * [ResamplerFilterMode.nativeValue].
     */
    val filterMode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
)
