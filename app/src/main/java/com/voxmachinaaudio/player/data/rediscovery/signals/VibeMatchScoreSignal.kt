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
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams
import com.voxmachinaaudio.player.data.rediscovery.VibeParams
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeScoring

/**
 * VibeMatchScore signal implementation.
 *
 * Params: [VibeParams] (declared in SignalParams.kt — same package as TypedParams).
 * Pure delegate to [VibeScoring.matchAgainstSong]. Applies the confidence-multiplier math:
 * penalizes sparse-evidence songs proportionally to
 * the weight-share of their missing dimensions.
 *
 * Range: [0.0, 1.0]. Signals are pure — no I/O outside RediscoveryContext.
 *
 * DEFENSIVE GUARD: chunk_vibe and the_antiphon rules carry
 * [NoParams] in their static registry template. The materialization caller MUST
 * substitute the matched vibe via [RediscoveryShelfRule.withVibeSubstituted] before invoking
 * the scoring engine. If substitution is absent, this signal returns 0.0 rather than throwing
 * [ClassCastException]. The guard is defense-in-depth; production callers are expected to
 * substitute correctly per the registry KDoc contract.
 */
public object VibeMatchScoreSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        // Defensive guard against missing vibe substitution.
        if (params !is VibeParams) return 0.0
        return VibeScoring.matchAgainstSong(song, params.vibe)
    }
}
