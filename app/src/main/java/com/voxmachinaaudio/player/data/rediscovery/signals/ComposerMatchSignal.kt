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
import com.voxmachinaaudio.player.data.rediscovery.ComposerParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams

/**
 * ComposerMatch signal implementation.
 *
 * Returns 1.0 if the song's composer matches [ComposerParams.targetComposer] exactly
 * (case-insensitive). Returns 0.0 if the song has no composer tag (null), or if the
 * composer does not match.
 *
 * COSMETIC REDUNDANCY NOTE: ComposerMatch with floor=1.0
 * in by_the_same_hand is cosmetically redundant because the predicate already enforces
 * composer equality before scoring. The signal is kept as a no-op consistency carrier:
 * it makes the composition explicit and ensures any future consumer of this signal slot
 * understands the component's intent.
 *
 * Range: {0.0, 1.0}. Params: [ComposerParams].
 */
public object ComposerMatchSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val composerParams = params as ComposerParams
        val songComposer = song.composer ?: return 0.0
        return if (songComposer.equals(composerParams.targetComposer, ignoreCase = true)) {
            1.0
        } else {
            0.0
        }
    }
}
