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

/**
 * UnderplayedBoost signal implementation.
 *
 * Computes: 1 / (1 + wholeTrackCount(song)).
 *
 * A song never played scores 1.0 (maximum boost). A song played once scores 0.5. Heavy
 * rotation songs approach 0.0 asymptotically. This inverts the play-count density to
 * create a freshness/novelty boost for underexposed library tracks.
 *
 * wholeTrackCount is read from [RediscoveryContext.rollups.wholeTrackCountAllTime].
 * Missing entry = 0 (never played), yielding score 1.0.
 *
 * Range: (0.0, 1.0]. Params: [NoParams].
 */
public object UnderplayedBoostSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val playCount = ctx.rollups.wholeTrackCountAllTime?.get(song.id) ?: 0
        return 1.0 / (1.0 + playCount)
    }
}
