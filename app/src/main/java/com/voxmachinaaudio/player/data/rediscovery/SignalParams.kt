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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature
import com.voxmachinaaudio.player.data.rediscovery.vibe.Vibe

/**
 * Typed parameter records for all Rediscovery Augury signal implementations.
 *
 * All [TypedParams] subclasses must reside in the same package as the sealed interface
 * (per Kotlin sealed-interface package constraint). Signal implementations live in the
 * signals subpackage for organization; their params live here.
 *
 * Each signal's params are co-declared with a companion KDoc referencing the implementing
 * signal object.
 */


/**
 * Params for VibeMatchScoreSignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.VibeMatchScoreSignal
 */
public data class VibeParams(val vibe: Vibe) : TypedParams


/**
 * Params for GenreMatchScoreSignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.GenreMatchScoreSignal
 */
public data class GenreParams(val rotatedTargetGenre: String) : TypedParams


/**
 * Params for ComposerMatchSignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.ComposerMatchSignal
 */
public data class ComposerParams(val targetComposer: String) : TypedParams


/**
 * Params for AdjacencyOverlapSignal.
 *
 * Rising favorites = top 3 songs by wholeTrackCount(last7d)/max(wholeTrackCount(trailing28d),1) ratio,
 * expressed as [RisingSongSignature] records for the 4 overlap dimensions.
 *
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.AdjacencyOverlapSignal
 */
public data class RisingFavoritesParams(val signatures: List<RisingSongSignature>) : TypedParams


/**
 * Params for PastPeakDensitySignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.PastPeakDensitySignal
 */
public data class LapseAnchorParams(val lapseAnchorThreshold: Int) : TypedParams


/**
 * Params for AnchorReplayDensitySignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.AnchorReplayDensitySignal
 */
public data class AnchorAlbumParams(
    val topAnchorAlbumCount: Int,
    val anchorAlbumDensities: Map<Long, Int>,
) : TypedParams


/**
 * Params for FateCountSignal.
 * @see com.voxmachinaaudio.player.data.rediscovery.signals.FateCountSignal
 */
public data class FateRollupParams(val topFateCountInLibrary: Int) : TypedParams
