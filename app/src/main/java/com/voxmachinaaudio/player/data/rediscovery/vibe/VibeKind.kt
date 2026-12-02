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

package com.voxmachinaaudio.player.data.rediscovery.vibe

/**
 * Discriminator for the two-layer hybrid vibe catalog .
 *
 * ICONIC vibes are hand-crafted with fixed evocative titles (e.g. Late Night Lo-Fi, Smoky Jazz).
 * They are tried first in the matching flow, ordered by [Vibe.priority] ASC (lower = more
 * specific first).
 *
 * BASE_GENRE vibes are pure genre-family detection with chunk-modifier-templated titles
 * (e.g. Coffee Jazz, Evening Jazz). They serve as the fallback layer when no ICONIC vibe
 * matches above the 0.55 confidence floor.
 *
 * The rendered titles for BASE_GENRE vibes are editorial content and live in
 * [com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog]
 * via the [BaseGenreChunkTitle] helper — never inline in engine code.
 */
public enum class VibeKind {
    /** Hand-crafted iconic vibe with fixed evocative title. */
    ICONIC,

    /**
     * Pure genre-family detection with chunk-modifier-templated title.
     * Rendered titles (e.g. Coffee Jazz, Evening Indie) are editorial copy
     * accessed via [BaseGenreChunkTitle.resolveSlug], not inline strings.
     */
    BASE_GENRE,
}
