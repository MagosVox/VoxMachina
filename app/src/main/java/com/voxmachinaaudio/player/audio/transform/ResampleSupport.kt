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

/**
 * Answers whether a given resample path is supported by the current
 * implementation.
 *
 * Same pattern as [DownmixSupport]: prevents policy logic and transform
 * implementation from drifting apart by centralizing the
 * "is this resample path valid?" decision.
 */
object ResampleSupport {

    /**
     * Whether resampling from [sourceRateHz] to [targetRateHz] is supported.
     *
     * Currently any positive source and target rate where source != target
     * is supported (nearest-neighbor handles arbitrary ratios).
     */
    fun isResampleSupported(sourceRateHz: Int, targetRateHz: Int): Boolean =
        sourceRateHz > 0 && targetRateHz > 0 && sourceRateHz != targetRateHz

    /**
     * Human-readable reason why a resample path is not supported.
     */
    fun unsupportedReason(sourceRateHz: Int, targetRateHz: Int): String = when {
        sourceRateHz <= 0 -> "Source sample rate $sourceRateHz is invalid (must be > 0)."
        targetRateHz <= 0 -> "Target sample rate $targetRateHz is invalid (must be > 0)."
        sourceRateHz == targetRateHz -> "Source and target rates are identical ($sourceRateHz Hz); resampling not needed."
        else -> "Resample from $sourceRateHz to $targetRateHz is not supported."
    }

    /**
     * Whether resampling is needed at all (i.e. rates differ).
     */
    fun isResampleNeeded(sourceRateHz: Int, targetRateHz: Int): Boolean =
        sourceRateHz != targetRateHz
}
