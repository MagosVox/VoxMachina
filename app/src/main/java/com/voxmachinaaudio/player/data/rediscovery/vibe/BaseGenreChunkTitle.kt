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

import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog

/**
 * Resolves the title SLUG for a BASE_GENRE vibe given a (BaseGenreFamily, Chunk) pair.
 *
 * The returned slug is a key into
 * [com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog]
 * where the actual rendered title string lives. No title strings appear here — this helper
 * returns the SLUG identity only, keeping editorial copy separate.
 *
 * Title overlap note: some slug pairs produce the same rendered editorial title as an
 * ICONIC vibe. For example, (BASE_JAZZ, MORNING) resolves to the coffee_jazz slug,
 * which shares its editorial title with the ICONIC coffee_jazz vibe. Under the
 * matching flow, ICONIC is always tried first; the BASE_GENRE fallback renders the same
 * editorial title only when the ICONIC vibe does not reach the 0.55 confidence floor for
 * the current chunk. The identical-slug overlap is lawful and intentional.
 *
 * Slugs returned by this helper match vibe slugs in the ICONIC catalog for the shared-title
 * cases, so editorial copy is genuinely shared between the ICONIC vibe and its BASE_GENRE
 * fallback path. This is by design: the same pool answers for either matching path.
 */
public object BaseGenreChunkTitle {

    /**
     * Returns the editorial slug for the given [family] and [chunk].
     *
     * The slug is a stable engine identifier suitable as a key into the VibeCatalog.
     * Unknown combinations fall back to the family's default slug.
     */
    public fun resolveSlug(family: BaseGenreFamily, chunk: Chunk): String = when (family) {
        BaseGenreFamily.BASE_JAZZ -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_COFFEE_JAZZ
            Chunk.DAY -> VibeCatalog.SLUG_MIDDAY_JAZZ
            Chunk.EVENING -> VibeCatalog.SLUG_SMOKY_JAZZ
            Chunk.LATE -> VibeCatalog.SLUG_LATE_JAZZ
        }
        BaseGenreFamily.BASE_INDIE_ROCK -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_DRIVING_INDIE_MORNING
            Chunk.DAY -> VibeCatalog.SLUG_DRIVING_INDIE_DAY
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_INDIE
            Chunk.LATE -> VibeCatalog.SLUG_LATE_INDIE
        }
        BaseGenreFamily.BASE_CLASSICAL -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_MORNING_CLASSICAL
            Chunk.DAY -> VibeCatalog.SLUG_AFTERNOON_CLASSICAL
            Chunk.EVENING, Chunk.LATE -> VibeCatalog.SLUG_EVENING_CLASSICAL
        }
        BaseGenreFamily.BASE_ELECTRONIC -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_MORNING_ELECTRONIC
            Chunk.DAY -> VibeCatalog.SLUG_DAYTIME_ELECTRONIC
            Chunk.EVENING -> VibeCatalog.SLUG_DIM_ROOM_ELECTRONIC
            Chunk.LATE -> VibeCatalog.SLUG_LATE_ELECTRONIC
        }
        BaseGenreFamily.BASE_METAL -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_MORNING_METAL
            Chunk.DAY -> VibeCatalog.SLUG_DAYTIME_METAL
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_METAL
            Chunk.LATE -> VibeCatalog.SLUG_LATE_METAL
        }
        BaseGenreFamily.BASE_FOLK -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_FIRST_LIGHT_FOLK
            Chunk.DAY -> VibeCatalog.SLUG_AFTERNOON_FOLK
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_FOLK
            Chunk.LATE -> VibeCatalog.SLUG_LATE_FOLK
        }
        BaseGenreFamily.BASE_FUNK -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_POCKET_FUNK_MORNING
            Chunk.DAY -> VibeCatalog.SLUG_POCKET_FUNK_DAY
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_FUNK
            Chunk.LATE -> VibeCatalog.SLUG_LATE_FUNK
        }
        BaseGenreFamily.BASE_AMBIENT -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_SLOW_BURN_AMBIENT
            Chunk.DAY -> VibeCatalog.SLUG_MIDDAY_AMBIENT
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_AMBIENT
            Chunk.LATE -> VibeCatalog.SLUG_LATE_AMBIENT
        }
        BaseGenreFamily.BASE_HIPHOP -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_MORNING_HIPHOP
            Chunk.DAY -> VibeCatalog.SLUG_AFTERNOON_HIPHOP
            Chunk.EVENING -> VibeCatalog.SLUG_EVENING_HIPHOP
            Chunk.LATE -> VibeCatalog.SLUG_LATE_HIPHOP
        }
        BaseGenreFamily.BASE_BLUES -> when (chunk) {
            Chunk.DAWN, Chunk.MORNING -> VibeCatalog.SLUG_MORNING_BLUES
            Chunk.DAY -> VibeCatalog.SLUG_AFTERNOON_BLUES
            Chunk.EVENING -> VibeCatalog.SLUG_THE_SLOW_HEAT
            Chunk.LATE -> VibeCatalog.SLUG_LATE_BLUES
        }
    }
}
