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
import com.voxmachinaaudio.player.data.rediscovery.GenreParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams
import com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback

/**
 * GenreMatchScore signal implementation.
 *
 * Returns 1.0 if the song's genre matches [GenreParams.rotatedTargetGenre] via:
 *   1. Verbatim equality (publisher-verbatim), OR
 *   2. Canonical-set collapse: both sides resolved via [CanonicalGenreFallback.resolveForMatching]
 *      before comparison (verbatim primary, canonical-fallback edge-case-only).
 *
 * Returns 0.0 if the song has no genre tag (null genre), or if neither match path hits.
 *
 * Range: {0.0, 1.0}. Params: [GenreParams].
 */
public object GenreMatchScoreSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val genreParams = params as GenreParams
        val songGenre = song.genre ?: return 0.0
        val target = genreParams.rotatedTargetGenre

        if (songGenre == target) return 1.0

        val songCanonical = CanonicalGenreFallback.resolveForMatching(songGenre)
        val targetCanonical = CanonicalGenreFallback.resolveForMatching(target)
        return if (songCanonical == targetCanonical) 1.0 else 0.0
    }
}
