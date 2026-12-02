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

package com.voxmachinaaudio.player.ui.viewmodel

/**
 * The three presentations of Now Playing.
 *
 * Ordered: [COLLAPSED] and [LUMINOUS] both vacate the transport zone, so every reader of the old collapse Boolean
 * means "level >= COLLAPSED" ([PlaybackViewModel.isPlayerCollapsed] is derived that way).
 */
enum class PlayerLevel {
    /** The full player. */
    NORMAL,

    /** The Immersive Collapse: transport vacated, art and header kept. */
    COLLAPSED,

    /** The live waveform stage over a photographic ambient; chrome gone, seekbar and lyrics band kept. */
    LUMINOUS,
    ;

    /**
     * The step the header and tablet-corner chevrons take: NORMAL and COLLAPSED toggle; LUMINOUS holds (those
     * chevrons are inert there, so a stale read can never write a level the listener did not choose).
     */
    fun chevronStep(): PlayerLevel = when (this) {
        NORMAL -> COLLAPSED
        COLLAPSED -> NORMAL
        LUMINOUS -> LUMINOUS
    }
}
