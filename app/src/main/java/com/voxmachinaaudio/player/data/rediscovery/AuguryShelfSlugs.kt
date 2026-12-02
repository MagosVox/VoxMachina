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

/**
 * Stable identity registry for all Rediscovery Augury shelf slugs.
 *
 * The slug registry is enforced at the code level, not just in
 * documentation. ACTIVE_SLUGS and RESERVED_CUT_SLUGS are the compile-checkable
 * enforcement structure; unit tests assert ACTIVE ∩ RESERVED is empty and every
 * registered shelf rule uses only active slugs.
 *
 * Slugs are permanent identity — they are persisted in `shelf_appearances` and
 * `shelf_materializations`. A rename is a migration, not a silent edit. The
 * no-expansion rule is enforced: adding a new card with
 * a cut-reserved slug fails at unit-test time (AuguryShelfSlugsTest).
 */
public object AuguryShelfSlugs {

    // The 8 live cards.
    public const val CHUNK_VIBE: String = "chunk_vibe"
    public const val THE_ANTIPHON: String = "the_antiphon"
    public const val THE_FATED: String = "the_fated"
    public const val FROM_SAME_SHELF: String = "from_same_shelf"
    public const val BY_THE_SAME_HAND: String = "by_the_same_hand"
    public const val LAPSED_BELOVEDS: String = "lapsed_beloveds"
    public const val THE_FORGES_WAGER: String = "the_forges_wager"
    public const val THE_GENRE_CODEX: String = "the_genre_codex"

    public val ACTIVE_SLUGS: Set<String> = setOf(
        CHUNK_VIBE, THE_ANTIPHON, THE_FATED, FROM_SAME_SHELF,
        BY_THE_SAME_HAND, LAPSED_BELOVEDS, THE_FORGES_WAGER, THE_GENRE_CODEX,
    )

    /**
     * Cut-reserved slugs — never reused.
     *
     * Enforces the no-V2 rule at the type/code level. Each entry was
     * considered, named, and explicitly cut; the reserve prevents accidental reuse
     * of a slug whose persistence footprint would collide with historical
     * shelf_appearances/shelf_materializations rows.
     */
    public val RESERVED_CUT_SLUGS: Set<String> = setOf(
        "the_dac_remembers",    // filter-shadow with lapsed_beloveds + hardware-state-gate refused
        "the_companion_pair",   // filter-shadow without UI exception
        "the_album_side",       // filter-shadow with from_same_shelf
        "youre_falling_for",    // filter-shadow with the_forges_wager
    )
}
