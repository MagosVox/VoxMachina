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

// MIRROR: copied from audio/transform/DownmixSupport.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.transform.ChannelLayout.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Answers whether a given [ChannelLayout] is supported for downmix to stereo.
 *
 * Prevents policy logic and transform implementation from drifting apart
 * by centralizing the "is this layout downmixable?" decision.
 */
object DownmixSupport {

    /** Layouts for which a lawful stereo downmix is implemented. */
    private val SUPPORTED_LAYOUTS: Set<ChannelLayout> = setOf(
        ChannelLayout.THREE_POINT_ZERO,
        ChannelLayout.FIVE_POINT_ONE,
    )

    /**
     * Whether the given layout has a lawful downmix path to stereo.
     *
     * MONO and STEREO are not downmix targets — they are handled by
     * direct admission or mono duplication.
     */
    fun isDownmixSupported(layout: ChannelLayout): Boolean =
        layout in SUPPORTED_LAYOUTS

    /**
     * Human-readable reason why a known layout is not supported for downmix.
     */
    fun unsupportedReason(layout: ChannelLayout): String = when (layout) {
        ChannelLayout.MONO -> "Mono sources use duplication, not downmix."
        ChannelLayout.STEREO -> "Stereo sources are admitted directly, not downmixed."
        else -> "Layout ${layout.label} (${layout.channelCount}ch) is not supported for downmix."
    }

    /**
     * Human-readable reason why a raw channel count cannot be downmixed.
     * Used when [ChannelLayout.inferFromChannelCount] returns null.
     */
    fun unsupportedReasonForCount(channelCount: Int): String =
        "No declared channel layout for $channelCount channels. " +
                "Cannot determine channel semantics for downmix."
}
