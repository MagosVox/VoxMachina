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
 * Genre-family discriminators for BASE_GENRE vibes.
 *
 * Each entry corresponds to one BASE_GENRE [Vibe] in the catalog. The enum value is
 * referenced by the [BaseGenreChunkTitle] helper to resolve the chunk-modifier-templated
 * title slug for a given (family, chunk) pair — all rendered titles live in editorial
 * copy ([com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog]),
 * not inline here.
 *
 * Approximately 10 families (~10–12 entries). The collection is conservative
 * and stable.
 */
public enum class BaseGenreFamily {
    /**
     * Jazz family — bebop, cool jazz, vocal jazz, swing, fusion.
     * Chunk-modifier title slugs: coffee_jazz / midday_jazz / smoky_jazz / late_jazz
     * (editorial — see [BaseGenreChunkTitle]).
     */
    BASE_JAZZ,

    /**
     * Indie rock / alternative rock family — guitar-driven, independent-label aesthetic.
     * Chunk-modifier title slugs: driving_indie_morning / driving_indie_day / evening_indie.
     */
    BASE_INDIE_ROCK,

    /**
     * Classical / orchestral / chamber music family.
     * Chunk-modifier title slugs: morning_classical / afternoon_classical / evening_classical.
     */
    BASE_CLASSICAL,

    /**
     * Electronic music family — broadly: house, techno, synth, ambient electronic.
     * Chunk-modifier title slugs: morning_electronic / daytime_electronic / evening_electronic.
     */
    BASE_ELECTRONIC,

    /**
     * Metal family — heavy, power, death, doom, sludge.
     * Chunk-modifier title slugs: morning_metal / daytime_metal / evening_metal / late_metal.
     *
     * Note on title overlap: some BASE_JAZZ base-genre slugs share rendered titles with
     * ICONIC vibes (e.g. the smoky_jazz slug is used by both). Under the matching flow
     * ICONIC is always tried first; BASE_GENRE fallback fires only when the ICONIC vibe
     * does not reach the 0.55 confidence floor. The overlap is lawful and intentional.
     */
    BASE_METAL,

    /**
     * Folk / Americana / acoustic singer-songwriter family.
     * Chunk-modifier title slugs: first_light_folk / afternoon_folk / evening_folk.
     */
    BASE_FOLK,

    /**
     * Funk / soul / R&B family — groove-centred, rhythmically driven.
     * Chunk-modifier title slugs: pocket_funk_morning / pocket_funk_day / evening_funk.
     */
    BASE_FUNK,

    /**
     * Ambient / drone / new age family.
     * Chunk-modifier title slugs: slow_burn_ambient / midday_ambient / evening_ambient / late_ambient.
     */
    BASE_AMBIENT,

    /**
     * Hip-hop / rap / boom-bap / trap family.
     * Chunk-modifier title slugs: morning_hiphop / afternoon_hiphop / evening_hiphop.
     */
    BASE_HIPHOP,

    /**
     * Blues / rhythm and blues family — 12-bar, delta, electric blues.
     * Chunk-modifier title slugs: morning_blues / afternoon_blues / late_blues.
     */
    BASE_BLUES,
}
