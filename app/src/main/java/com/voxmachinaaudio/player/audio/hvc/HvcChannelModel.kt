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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Describes which channels within a Feature Unit carry a usable Volume Control,
 * derived from the UAC1 bitmask or UAC2 bit-pair parse.
 *
 * [masterPresent] — channel 0 (master) has a host-programmable Volume Control.
 * [perChannelCount] — number of individual channels (1..N) with Volume Control.
 *
 * The combination drives [HvcCapability] classification:
 * - masterPresent && perChannelCount > 0  → [HvcCapability.HVC_CAPABLE_BOTH]
 * - masterPresent && perChannelCount == 0 → [HvcCapability.HVC_CAPABLE_MASTER]
 * - !masterPresent && perChannelCount > 0 → [HvcCapability.HVC_CAPABLE_PER_CHANNEL]
 * - !masterPresent && perChannelCount == 0 → no Volume Control → [HvcCapability.HVC_ABSENT]
 *
 * This type is internal to parsing and is not persisted directly; only [HvcCapability]
 * is stored in the quirks DataStore.
 */
internal data class HvcChannelModel(
    val masterPresent: Boolean,
    val perChannelCount: Int,
) {
    /**
     * Derives the [HvcCapability] classification (before range validation).
     * Range validation may further downgrade to [HvcCapability.HVC_DEGENERATE].
     */
    fun toCapabilityPreRange(): HvcCapability = when {
        masterPresent && perChannelCount > 0 -> HvcCapability.HVC_CAPABLE_BOTH
        masterPresent                        -> HvcCapability.HVC_CAPABLE_MASTER
        perChannelCount > 0                  -> HvcCapability.HVC_CAPABLE_PER_CHANNEL
        else                                 -> HvcCapability.HVC_ABSENT
    }
}
