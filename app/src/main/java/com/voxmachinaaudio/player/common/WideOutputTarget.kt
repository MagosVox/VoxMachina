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

package com.voxmachinaaudio.player.common

/** Desired next-track Wide PCM output. Null on either axis means that path's existing Auto behavior. */
data class WideOutputTarget(
    val rateHz: Int? = null,
    val depthBits: Int? = null,
) {
    companion object {
        val AUTO = WideOutputTarget()
    }
}

/** How a Wide selection ended, so the picker can say the true cause. */
enum class WideSelectionOutcome {
    /** Saved and published; the next boundary lands it. */
    SAVED,
    /** Refused at the door: the DAC, policy or witnessed pair no longer admits it. Nothing was written. */
    UNAVAILABLE,
    /** Refused for a transient prewarm or adoption lock; the pair may still be admissible. Nothing was written. */
    LOCKED,
    /** Admitted, but the durable write failed. Nothing was published. */
    SAVE_FAILED,
}

/** A target published with its DAC identity, so an attachment change cannot expose another DAC's preference. */
data class WideOutputTargetState(
    val vendorId: Int,
    val productId: Int,
    val target: WideOutputTarget,
)
