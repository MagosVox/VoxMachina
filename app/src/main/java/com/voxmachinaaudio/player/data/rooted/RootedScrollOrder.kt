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

package com.voxmachinaaudio.player.data.rooted

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.scan.joinPath
import java.text.Normalizer

/**
 * The listener's order of a Rooted Scroll: a SORT KEY over the derived
 * members, never membership. The rule stores path keys ([keyOf]), never song ids, so the order survives
 * a song-id re-key and the granted-tree reconcile (which clears only the `playlists` store). Pure: no Android,
 * no I/O, no state. Every function is total.
 *
 * Three pieces: [keyOf] (the one key the write and the merge share), [apply] (the merge of a stored order
 * over the live members, run inside [RootedScrollViews.derive]) and [writtenOrder] (the merge of a settled
 * drag over the stored order, run inside the store's one `edit`).
 */
object RootedScrollOrder {

    /**
     * The path key of [song]: `NFC(joinPath(folderPath, fileName))`, the path identity the M3U8 resolver and
     * writer already use (`M3uScrollResolver` keys its index on the same expression). A text that is already
     * NFC is returned as it is (the fast path); only a decomposed one is normalized. A blank `fileName` has no
     * key (null): such a member cannot hold a stored place and always falls in the tail.
     */
    fun keyOf(song: Song): String? {
        if (song.fileName.isBlank()) return null
        val joined = joinPath(song.folderPath, song.fileName)
        return if (Normalizer.isNormalized(joined, Normalizer.Form.NFC)) joined else Normalizer.normalize(joined, Normalizer.Form.NFC)
    }

    /**
     * [members] (in folder order) arranged by the stored [order]. `null` or empty is the identity. Otherwise
     * a STABLE sort: the keyed members whose key stands in [order] come first, by the key's first position;
     * members sharing one key (an NFC/NFD twin) share a position and so stay adjacent, in folder order. Then
     * every other member (new since the order was written, or unkeyed), in folder order, at the end.
     * A key with no present member is simply never met: it is unseen, never shown, counted or surfaced.
     * Over no members (an untrusted or Pending derive) it is a no-op, so nothing latches.
     */
    fun apply(members: List<Song>, order: List<String>?): List<Song> {
        if (order.isNullOrEmpty() || members.isEmpty()) return members
        val place = HashMap<String, Int>(order.size * 2)
        order.forEachIndexed { i, key -> place.putIfAbsent(key, i) }
        val placed = ArrayList<Pair<Int, Song>>(members.size)
        val tail = ArrayList<Song>()
        for (song in members) {
            val at = keyOf(song)?.let(place::get)
            if (at != null) placed += at to song else tail += song
        }
        return placed.sortedBy { it.first }.map { it.second } + tail
    }

    /**
     * The order to store after a settled drag: the [visibleKeys] in their new order, with every UNSEEN
     * key of the [old] stored order (one with no present member) re-inserted directly after the nearest
     * preceding VISIBLE key of [old], or at the head when none precedes it. A run of consecutive unseen keys
     * therefore moves as one group, in its old relative order: `old = [a, u1, u2, b]` with `a` moved gives
     * `... a, u1, u2 ...`. Both inputs are de-duplicated (first occurrence wins). Over no visible keys the
     * old order is returned as it stands.
     */
    fun writtenOrder(old: List<String>, visibleKeys: List<String>): List<String> {
        val visible = visibleKeys.distinct()
        val visibleSet = visible.toHashSet()
        val head = ArrayList<String>()
        val after = HashMap<String, MutableList<String>>()
        var anchor: String? = null
        for (key in old.distinct()) {
            when {
                key in visibleSet -> anchor = key
                anchor == null -> head += key
                else -> after.getOrPut(anchor) { ArrayList() } += key
            }
        }
        val written = ArrayList<String>(head)
        for (key in visible) {
            written += key
            after[key]?.let(written::addAll)
        }
        return written
    }
}
