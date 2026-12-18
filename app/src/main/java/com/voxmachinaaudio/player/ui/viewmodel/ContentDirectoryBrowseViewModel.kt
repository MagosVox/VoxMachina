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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Browse result state for a single container — accumulated by
 * [ContentDirectoryBrowseViewModel.startBrowse] as it collects [BrowsePageResult]
 * and rendered directly by [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen].
 */
data class BrowseState(
    val tracks: List<NetworkTrack> = emptyList(),
    val containers: List<NetworkContainer> = emptyList(),
    val isLoading: Boolean = true,
    val isComplete: Boolean = false,
    val error: String? = null,
    val isAuthError: Boolean = false,
    val authRealm: String? = null,
    val hasPartialResults: Boolean = false,
    val partialError: String? = null,
    /** A gathered container's [tracks] in the order the screen computed, or null before it has. */
    val ordering: GatheredOrdering? = null,
)

/**
 * A gathered container's rows in [order]: its tracks ([source], by identity) as [sorted] and, when
 * [containerSource] is set, its container rows ([containerSource], by identity) as
 * [sortedContainers]. An Artists root gathers container rows only, so its [source] is the state's
 * (empty) track list and its [sorted] is empty. The screen computes it and hands it to
 * [ContentDirectoryBrowseViewModel.holdOrdering]; the ViewModel only holds it.
 */
class GatheredOrdering(
    val source: List<NetworkTrack>,
    val order: BrowseSort,
    val sorted: List<NetworkTrack>,
    /**
     * First index of each letter in [sorted], or in [sortedContainers] without its pinned rows on
     * an Artists root (empty unless the order is alphabetical by title, and always empty on an
     * artist's page).
     */
    val letterIndex: Map<Char, Int> = emptyMap(),
    val containerSource: List<NetworkContainer>? = null,
    val sortedContainers: List<NetworkContainer> = emptyList(),
)

/**
 * Browse-scoped ViewModel for [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen].
 *
 * **Sole owner of the [BrowsePageResult] collection.** The composable screen does not collect
 * `source.browseTracks(...)` itself: `browseTracks` is a cold [kotlinx.coroutines.flow.Flow], so a second
 * collection would fire a second identical network round-trip. This ViewModel runs the ONE collection and
 * exposes the full accumulated result as [browseState]; the screen renders it and performs no collection of
 * its own.
 *
 * [BrowseState] is the SOLE error surface — `error`/`isAuthError`/`authRealm` (total
 * failure) and `hasPartialResults`/`partialError` (partial failure) are populated in
 * the same collect that accumulates tracks/containers.
 *
 * **Scope contract:** [startBrowse] must be called from the composable side whenever the
 * browse source or container changes. [viewModelScope] scopes the collection. The ViewModel
 * is owned by the navigation back-stack entry of the screen (via `viewModel()` at the call
 * site): it outlives the composable (a track tap, a tab switch) and ends when the entry is popped.
 *
 * **Held results.** For a lane that offers views, a call for the same (source, container, sort)
 * as the complete result already published republishes it with no reset and no collect (a
 * return from Now Playing or a tab switch is no refetch). One hold per gathered container id keeps the complete
 * result of a gathered root (see [LibrarySource.gatheredSort]), so leaving it for a search or
 * another view and coming back shows it at once. A search is never held (its ids are unbounded),
 * so leaving a gathered search browses it afresh. Every other call browses afresh. Incomplete
 * and partial results are never held, and every hold ends with the ViewModel.
 *
 * **Detached artist-page gathers.** Opening one of an artist page's own albums while its gather
 * still runs detaches the gather instead of cancelling it; it keeps accumulating unseen and
 * lands in the hold on completion. At most one is detached per page id and at most
 * [MAX_HELD_ARTIST_PAGES] in all. A detached gather ends by completion, error or partial result
 * (it removes itself), by the user's return (re-attached, or replaced by the complete hold), by
 * eviction of its page id or of the oldest past the cap, by a source change, or by the
 * ViewModel clearing. Any other change of container cancels the gather as every browse is.
 */
class ContentDirectoryBrowseViewModel : ViewModel() {

    private val _browseState = MutableStateFlow(BrowseState())
    /**
     * Accumulated browse result for the current (source, containerId) — the SOLE
     * projection of the browse collection the screen renders.
     */
    val browseState: StateFlow<BrowseState> = _browseState.asStateFlow()

    private var browseJob: Job? = null

    private data class HeldKey(val source: LibrarySource, val containerId: String, val sort: BrowseSort)

    /** The key of the state now published. */
    private var currentKey: HeldKey? = null

    /**
     * One browse collection with the state it has accumulated. While [current] it publishes to
     * [browseState]; once detached it keeps accumulating and, on completion, lands in the hold.
     */
    private inner class Run(val key: HeldKey) {
        var state = BrowseState(isLoading = true)
        var job: Job? = null

        fun publish(next: BrowseState) {
            state = next
            if (current === this) _browseState.value = next
        }
    }

    private var current: Run? = null

    /**
     * Artist-page gathers still running after the user opened one of the page's own albums, at
     * most one per page id and at most [MAX_HELD_ARTIST_PAGES] in all, oldest cancelled first.
     * A detached gather ends by: completing, failing or ending partial (it removes itself, a
     * complete one after landing in the hold); the user returning to the page (re-attach removes
     * it from here, or a complete hold replaces it); eviction of its page id from the hold cap or
     * of the oldest past the cap here; a source change; or the ViewModel clearing.
     */
    private val detachedRuns = LinkedHashMap<String, Run>()

    private fun cancelDetached(containerId: String) {
        detachedRuns.remove(containerId)?.job?.cancel()
    }

    /** The complete, non-partial, non-empty result of each gathered container browsed (one per container id, artist pages bounded to the most recent few), with its key. */
    private val gatheredHolds = LinkedHashMap<String, Pair<HeldKey, BrowseState>>()

    /**
     * Holds [ordering] (computed by the screen) on the current state when it belongs to the
     * state's own tracks or containers, and on the gathered hold when that is the held result.
     */
    fun holdOrdering(ordering: GatheredOrdering) {
        val state = _browseState.value
        if (!ordering.orders(state)) return
        val next = state.copy(ordering = ordering)
        _browseState.value = next
        current?.state = next
        gatheredHolds.entries.firstOrNull { ordering.orders(it.value.second) }
            ?.let { gatheredHolds[it.key] = it.value.first to next }
    }

    /** Whether this ordering is of the rows [state] holds, by identity of its tracks or its container rows. */
    private fun GatheredOrdering.orders(state: BrowseState): Boolean =
        state.tracks === source && (containerSource == null || state.containers === containerSource)

    /**
     * Start collecting [BrowsePageResult] from [source] for [containerId].
     *
     * Cancels any prior collection job before launching a new one — safe to call on every
     * container change. Resets [browseState] and error state on entry so stale results
     * from the previous container do not bleed through.
     *
     * @param source [LibrarySource] for the target server.
     * @param containerId ContentDirectory container ID to browse.
     * @param sort Server-delegated sort —
     *   [BrowseSort.ServerDefault] (the default) reproduces today's exact
     *   output. For a SERVER-DELEGATED container
     *   ([LibrarySource.sortCapabilities] non-empty), a sort CHANGE
     *   re-queries the server via this same [startBrowse] call (a fresh
     *   collection with a new [sort] value) — this ViewModel STILL performs
     *   no client-side re-sort of an already-accumulated [browseState] for
     *   that tier.
     *
     *   A SECOND, CLIENT-SORTABLE-once-complete tier
     *   ([LibrarySource.clientSortCapabilities]) alongside the server tier
     *   above. That tier's re-sort is performed by
     *   [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen]
     *   itself — its `displayTracks`/`displayContainers` derivation reorders
     *   this ViewModel's already-published [browseState] IN MEMORY, once it
     *   is complete — and NEVER calls [startBrowse] to do so. This ViewModel
     *   computes no client-side reorder, on any container, ever; for a gathered
     *   container it only holds the ordering the screen hands it ([holdOrdering]). See
     *   that screen's own KDoc for the client-tier read.
     */
    fun startBrowse(source: LibrarySource, containerId: String, sort: BrowseSort = BrowseSort.ServerDefault) {
        val key = HeldKey(source, containerId, sort)
        val published = _browseState.value
        if (key == currentKey && source.browseViews().value.isNotEmpty()) {
            // The same browse: a complete result stands, and one still gathering keeps running
            // (a return from a tab or Now Playing mid-gather).
            if (published.isComplete && !published.hasPartialResults) return
            if (browseJob?.isActive == true) return
        }
        // A different source ends every gather detached from the old one.
        detachedRuns.values.filter { it.key.source !== source }.map { it.key.containerId }.forEach(::cancelDetached)
        // A still-running artist-page gather is detached, not cancelled, only when the container
        // being opened is one of that run's own listed containers (an album row on the page).
        // Every other change (Back to the parent, a view root, a search, a sibling artist page)
        // cancels it, as every other browse is.
        val leaving = current
        if (leaving != null && leaving.key != key && leaving.job?.isActive == true &&
            leaving.key.source === source && source.isArtistPage(leaving.key.containerId) &&
            leaving.state.containers.any { it.id == containerId }
        ) {
            cancelDetached(leaving.key.containerId)
            detachedRuns[leaving.key.containerId] = leaving
            while (detachedRuns.size > MAX_HELD_ARTIST_PAGES) cancelDetached(detachedRuns.keys.first())
        } else {
            browseJob?.cancel()
        }
        currentKey = key
        gatheredHolds[containerId]?.takeIf { it.first == key }?.let { held ->
            cancelDetached(containerId)
            current = null
            browseJob = null
            _browseState.value = held.second
            return
        }
        // Returning to a page whose gather kept running re-attaches to it at its present state.
        detachedRuns.remove(containerId)?.let { run ->
            if (run.key == key && run.job?.isActive == true) {
                current = run
                browseJob = run.job
                _browseState.value = run.state
                return
            }
            run.job?.cancel()
        }
        val run = Run(key)
        current = run
        _browseState.value = run.state
        browseJob = viewModelScope.launch {
            // Append-only accumulation: each page appends to one backing list and the
            // published state holds a view bounded to the size at that moment, so a
            // sweep's total copying is linear in its length. A PartialWithError starts
            // a fresh backing list; views already published keep reading the old one.
            var accTracks = ArrayList<NetworkTrack>()
            var accContainers = ArrayList<NetworkContainer>()

            source.browseTracks(containerId, sort = sort).collect { result ->
                when (result) {
                    is BrowsePageResult.Page -> {
                        accTracks.addAll(result.tracks)
                        accContainers.addAll(result.containers)
                        run.publish(
                            run.state.copy(
                                tracks = AppendOnlyView(accTracks),
                                containers = AppendOnlyView(accContainers),
                                isLoading = true,
                            ),
                        )
                    }
                    is BrowsePageResult.Completed -> {
                        run.publish(
                            run.state.copy(
                                tracks = AppendOnlyView(accTracks),
                                containers = AppendOnlyView(accContainers),
                                isLoading = false,
                                isComplete = true,
                            ),
                        )
                        val completed = run.state
                        // Held only with rows of its own: tracks, or container rows beyond the pinned playlists row.
                        if (source.gatheredSort(containerId) != null && !source.isSearchContainer(containerId) &&
                            !completed.hasPartialResults &&
                            (completed.tracks.isNotEmpty() || completed.containers.any { !source.isPlaylistsContainer(it.id) })
                        ) {
                            gatheredHolds.remove(containerId)
                            gatheredHolds[containerId] = key to completed
                            // Only the most recent artist pages are kept, the oldest evicted first
                            // (with any gather still detached for it); the lane's gathered roots
                            // are bounded by the lane itself.
                            val pages = gatheredHolds.entries.filter { it.value.first.source.isArtistPage(it.key) }
                            pages.take((pages.size - MAX_HELD_ARTIST_PAGES).coerceAtLeast(0))
                                .forEach {
                                    gatheredHolds.remove(it.key)
                                    cancelDetached(it.key)
                                }
                        }
                        if (detachedRuns[containerId] === run) detachedRuns.remove(containerId)
                    }
                    is BrowsePageResult.PartialWithError -> {
                        accTracks = ArrayList(result.tracks)
                        accContainers = ArrayList(result.containers)
                        run.publish(
                            run.state.copy(
                                tracks = AppendOnlyView(accTracks),
                                containers = AppendOnlyView(accContainers),
                                isLoading = false,
                                hasPartialResults = true,
                                partialError = result.cause,
                            ),
                        )
                        if (detachedRuns[containerId] === run) detachedRuns.remove(containerId)
                    }
                    is BrowsePageResult.Error -> {
                        run.publish(
                            run.state.copy(
                                isLoading = false,
                                error = result.cause,
                                isAuthError = result.isAuthRequired,
                                authRealm = result.realm,
                            ),
                        )
                        if (detachedRuns[containerId] === run) detachedRuns.remove(containerId)
                    }
                }
            }
        }
        run.job = browseJob
    }
}

/** How many completed artist pages a browse holds for the visit. */
private const val MAX_HELD_ARTIST_PAGES = 8

/**
 * A read-only view of the first [size] elements of [backing] as it stands when the view is
 * made. The owner only ever appends to [backing] (a replacement starts a new list), so the
 * view stays valid and unchanged while the owner keeps appending, and publishing it costs no copy.
 */
private class AppendOnlyView<T>(
    private val backing: ArrayList<T>,
    override val size: Int = backing.size,
) : AbstractList<T>(), RandomAccess {
    override fun get(index: Int): T {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index=$index, size=$size")
        return backing[index]
    }
}
