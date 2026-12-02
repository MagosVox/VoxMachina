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

package com.voxmachinaaudio.player.data.rediscovery.signals

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.NoParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams
import kotlin.math.exp

/**
 * DeviceAttributedLapse signal implementation.
 *
 * Computes LapseDueness filtered to whole_tracks where deviceKey != null, and additionally
 * requires wholeTrackCount(songId, deviceKey != null) >= 2.
 *
 * If the minimum device-attributed play count is not met, returns 0.0.
 * Otherwise: 1 - exp(-daysSinceLastDeviceAttributedWholeTrack / 60).
 *
 * UNUSED NOTE: this signal is present for kit completeness. The the_dac_remembers
 * card that would consume it was cut (filter-shadow with lapsed_beloveds + hardware-state-gate
 * refused). The signal is preserved for potential future consumers.
 * No card in the register uses this signal at launch.
 *
 * Because this signal requires device-attributed event data that is not currently carried in
 * the Rollups context (which only has recencyReplayIndex for all whole_tracks), the implementation
 * returns 0.0 unconditionally. A future change that implements device-attributed play
 * tracking in the rollup layer can wire this signal fully.
 *
 * Range: [0.0, 1.0). Params: [NoParams].
 */
public object DeviceAttributedLapseSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        return 0.0
    }

    /** Exponential decay constant matching LapseDueness. */
    @Suppress("unused")
    private const val DECAY_CONSTANT: Double = 60.0
}
