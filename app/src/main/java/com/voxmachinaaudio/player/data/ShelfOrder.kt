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

package com.voxmachinaaudio.player.data

/**
 * The typed answer to a reorder of the Playlists tab's cards, shared by
 * both stores ([PlaylistRepository.reorderPlaylists] for the manual cards, `RootedScrollStore.reorder` for the
 * folder cards). Every reorder answers one of these three states; none is silent.
 */
sealed interface ShelfOrderResult {
    /**
     * The order was persisted. [order] is the full readable id order as the store will read it back, computed
     * inside the same `edit` after the permute.
     */
    data class Applied(val order: List<String>) : ShelfOrderResult

    /**
     * Nothing was written and nothing failed: the settled order named nothing movable, or it equals the stored
     * order. The manual store also answers it, with no write, for stored text it cannot parse (that parses to
     * no playlists, so nothing is movable and the text is left as it stood).
     */
    data object Unchanged : ShelfOrderResult

    /**
     * The store threw while being read or written, or (the rooted store) holds a value that is not a well-formed
     * array, which it never overwrites. Nothing was written.
     */
    data object Failed : ShelfOrderResult
}

/**
 * The one pure rule behind both stores' reorder: a settled order of ids
 * written into the slots those ids already occupy. Pure and total: no Android, no I/O, no state, and no input
 * throws. It lives beside [PlaylistRepository] (package `data`) and not in `data.rooted`, because the rooted
 * package already imports from `data` and `data` imports nothing from `data.rooted`; one rule for both stores
 * can only sit on the shared side.
 */
object ShelfOrder {

    /**
     * Where each slot's element comes from once [orderedIds] is written into [slotIds]; `null` when nothing
     * would change.
     *
     * [slotIds] holds one entry per stored slot, in stored order: the id of the element there, or `null` for a
     * slot that names nothing (a rooted element this build cannot read). Of several slots bearing one id the
     * FIRST owns it; a later duplicate holds no id.
     *
     * [orderedIds] is de-duplicated (the first occurrence wins) and every id that owns no slot is dropped. The
     * ids that remain are written, in that order, into the slots they already occupy. Every other slot keeps its
     * element: an unreadable element, a later duplicate, an element created by a concurrent edit, an element the
     * settled order did not name. So `[a, x, b, c]` (`x` unnamed) with `[c, a]` gives `[c, x, b, a]`.
     *
     * The answer is `sources`: slot `i` is to hold the element that stood at slot `sources[i]`. It moves a
     * caller's elements without reading them, which is what lets the rooted store carry each element's source
     * text unchanged. `null` for: empty [slotIds], empty [orderedIds], nothing in [orderedIds] owning a slot,
     * and a permutation that is the identity (equal to the current order).
     */
    fun permute(slotIds: List<String?>, orderedIds: List<String>): List<Int>? {
        if (slotIds.isEmpty() || orderedIds.isEmpty()) return null
        val slotOf = HashMap<String, Int>(slotIds.size * 2)
        slotIds.forEachIndexed { slot, id -> if (id != null) slotOf.putIfAbsent(id, slot) }
        val wanted = orderedIds.distinct().mapNotNull(slotOf::get)
        val sources = MutableList(slotIds.size) { it }
        wanted.sorted().forEachIndexed { rank, slot -> sources[slot] = wanted[rank] }
        return sources.takeUnless { src -> src.indices.all { it == src[it] } }
    }
}
