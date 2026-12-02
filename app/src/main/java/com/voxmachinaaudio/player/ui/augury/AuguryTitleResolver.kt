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

package com.voxmachinaaudio.player.ui.augury

import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy

/**
 * Shared title resolver for Augury cards — used by both [AuguryShelfViewModel] and
 * [AuguryDetailViewModel] so the same slug + snapshot context produces the same title
 * at both render surfaces.
 *
 * Prior to extraction, [AuguryDetailViewModel] received a stub [AuguryCardRenderState]
 * from nav-arg-only routing where the title was slug-formatted ("Chunk Vibe", "By The
 * Same Hand"). This caused the detail-screen header to disagree with the shelf-card
 * title for any slug whose true title depended on the materialization snapshot
 * (matched vibe slug, composer, genre, anchor count).
 *
 * Detail VM now loads the materialization row + calls this resolver to produce the
 * same title the shelf VM emitted. The shelf VM and detail VM agree by construction.
 *
 * Returns null when the title cannot be resolved (e.g. chunk_vibe without a matched
 * vibe slug). Caller hides the card per honest-absence doctrine.
 */
internal fun resolveAuguryCardTitle(
    slug: String,
    matchedVibeSlug: String?,
    composerForTitle: String?,
    genreForTitle: String?,
): String? = when (slug) {
    AuguryShelfSlugs.CHUNK_VIBE -> {
        // chunk_vibe title from matched vibe's editorial title; null → card hides.
        RediscoveryAuguryCopy.VibeCatalog.titleForSlug(matchedVibeSlug)
    }
    AuguryShelfSlugs.THE_ANTIPHON -> RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE
    AuguryShelfSlugs.THE_FATED -> RediscoveryAuguryCopy.Ceremonial.THE_FATED_TITLE
    AuguryShelfSlugs.FROM_SAME_SHELF -> RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE
    AuguryShelfSlugs.BY_THE_SAME_HAND -> {
        if (composerForTitle != null) {
            RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE + ": " + composerForTitle
        } else {
            RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE
        }
    }
    AuguryShelfSlugs.LAPSED_BELOVEDS -> RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE
    AuguryShelfSlugs.THE_FORGES_WAGER -> RediscoveryAuguryCopy.Ceremonial.THE_FORGES_WAGER_TITLE
    AuguryShelfSlugs.THE_GENRE_CODEX -> {
        if (genreForTitle != null) {
            RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_TITLE_PREFIX +
                genreForTitle +
                RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_TITLE_SUFFIX
        } else {
            RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE
        }
    }
    else -> slug.split("_").joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
}
