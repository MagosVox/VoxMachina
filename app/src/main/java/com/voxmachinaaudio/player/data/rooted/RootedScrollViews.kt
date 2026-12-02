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
import com.voxmachinaaudio.player.data.albumCollator

/**
 * One scroll as the surfaces read it: its [rule], its derived [members] in play order, whether the
 * library was [settled] when they were derived, and which of the members are [unavailable] (the members
 * the unreachable-root hide filter hides from the browse feed, in member order). Read through
 * [RootedScrollViews.displayState], the one function every surface asks. The marker travels with the
 * view, derived in the same pass from the same reads, so the card's count and the page's list can never
 * disagree with the members they annotate. [members] is the listener's order (the folder order merged with
 * the rule's stored order, [RootedScrollOrder.apply]); [folderOrder] is the same members before that merge,
 * in the live folder order, for the page's Folder chip.
 */
data class RootedScrollView(
    val rule: RootedScroll,
    val members: List<Song>,
    val settled: Boolean,
    val unavailable: List<Song> = emptyList(),
    val folderOrder: List<Song> = members,
)

/** What a scroll may say about itself. */
enum class RootedDisplayState {
    /** The scroll has members: show the count and the list. */
    MEMBERS,

    /** No members yet and the library is not settled: quiet, no count and no empty text. */
    PENDING,

    /** No members and the library is settled: say so. */
    NO_TRACKS,
}

/** The scrolls as the ViewModel exposes them: not yet knowable, or derived. */
sealed interface RootedScrolls {
    /**
     * Until BOTH the rule store AND the library collector have spoken once (`librarySongsLoaded`, which is
     * one-way): the empty seeds of the two are indistinguishable from "no scrolls" and "no songs", so
     * nothing is derived from them. After that the scrolls are always [Ready]; a library whose list cannot
     * be trusted (a full rescan's rebuild window) makes every view PENDING instead, never Loading again.
     */
    data object Loading : RootedScrolls

    /**
     * The derived views. [overSettledLibrary] is the fact the derivation itself knew: these [views] were
     * derived over a library list that was TRUSTED and SETTLED at the moment of derivation (the same reads
     * the transform used, set inside it, never a separate latch). False for a pass over an untrusted list
     * (a rescan's rebuild window: every view PENDING) and for a pass over a trusted list whose scan had not
     * settled. The export PRUNE waits on it ([com.voxmachinaaudio.player.ui.viewmodel.RootedExport.pruneGateOpen]):
     * a selection naming a scroll is not pruned against views that are stale or still filling.
     */
    data class Ready(
        val views: List<RootedScrollView>,
        val overSettledLibrary: Boolean = false,
    ) : RootedScrolls
}

/** The pure derivation of the scrolls' views. */
object RootedScrollViews {

    /**
     * The ONE authored order: the tracks in the order the detail page's MANUAL chip shows. The page's
     * `entryOrder` ([orderIds]), Shuffle, the card's Play and Shuffle, export and Keep all read this. The page's own
     * Play All plays the order the page is showing, under whichever chip is selected. This is the MANUAL order: the
     * folder order merged with the listener's stored order (`view.members`).
     */
    fun playOrder(view: RootedScrollView): List<Song> = view.members

    /** The ids of [ordered], in order: the detail page's opening (authored-order) list. */
    fun orderIds(ordered: List<Song>): List<Long> = ordered.map { it.id }

    /**
     * One [RootedScrollView] per rule in [rules], in the rules' order, over the physical library [songs].
     * [settled] is `libraryScanCompleted && !isScanning`. [unreachable] is the id set of the physical rows the
     * unreachable-root hide filter hides; each view's `unavailable` is its members that are in it. One fresh
     * [java.text.Collator] serves the whole call. The ONE order funnel: each view's `folderOrder` is the
     * live folder order, and its `members` is that order merged with the rule's stored order
     * ([RootedScrollOrder.apply]); every consumer reads `members`.
     */
    fun derive(
        rules: List<RootedScroll>,
        songs: List<Song>,
        settled: Boolean,
        unreachable: Set<Long> = emptySet(),
    ): List<RootedScrollView> {
        val collator = albumCollator()
        return rules.map {
            val folderOrder = RootedMembership.members(it, songs, collator)
            val members = RootedScrollOrder.apply(folderOrder, it.order)
            val unavailable = if (unreachable.isEmpty()) emptyList() else members.filter { song -> song.id in unreachable }
            RootedScrollView(it, members, settled, unavailable, folderOrder)
        }
    }

    /**
     * The one display state: members make [RootedDisplayState.MEMBERS]; none, with the library not
     * settled, is [RootedDisplayState.PENDING]; none, with it settled, is [RootedDisplayState.NO_TRACKS].
     * A full rescan's wipe, a restored device whose table is empty, a cold start and the filesystem scan
     * all read PENDING, never NO_TRACKS. No latch: a scroll that had members and loses them to a rescan
     * reads PENDING until the library settles, then fills again. A scroll with no [view] yet (null: the views
     * have not caught up with its rule) is PENDING, never a fallback.
     */
    fun displayState(view: RootedScrollView?): RootedDisplayState = when {
        view == null -> RootedDisplayState.PENDING
        view.members.isNotEmpty() -> RootedDisplayState.MEMBERS
        !view.settled -> RootedDisplayState.PENDING
        else -> RootedDisplayState.NO_TRACKS
    }
}
