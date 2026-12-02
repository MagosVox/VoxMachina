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
import com.voxmachinaaudio.player.data.rediscovery.AnchorAlbumParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams

/**
 * AnchorReplayDensity signal implementation.
 *
 * Computes: wholeTrackCount(albumId, last30d) / topAnchorAlbumCount.
 *
 * "wholeTrackCount(albumId, last30d)" is derived from [AnchorAlbumParams.anchorAlbumDensities] —
 * the pre-computed per-album anchor-track count (songs with >= 5 plays in last 30d).
 *
 * Returns 0.0 if:
 *   - topAnchorAlbumCount is 0 or negative (no anchor albums in the library)
 *   - the song's albumId is not present in anchorAlbumDensities (album not in top-10)
 *
 * Range: [0.0, 1.0]. Params: [AnchorAlbumParams].
 */
public object AnchorReplayDensitySignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val anchorParams = params as AnchorAlbumParams
        if (anchorParams.topAnchorAlbumCount <= 0) return 0.0
        val albumDensity = anchorParams.anchorAlbumDensities[song.albumId] ?: return 0.0
        return (albumDensity.toDouble() / anchorParams.topAnchorAlbumCount).coerceIn(0.0, 1.0)
    }
}
