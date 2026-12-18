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
 * A gathered container's tracks ([source], by identity) in [order] as [sorted]. The screen
 * computes it and hands it to [ContentDirectoryBrowseViewModel.holdOrdering]; the ViewModel
 * only holds it.
 */
class GatheredOrdering(
    val source: List<NetworkTrack>,
    val order: BrowseSort,
    val sorted: List<NetworkTrack>,
    /** First index of each letter in [sorted] (empty unless the order is alphabetical by title). */
    val letterIndex: Map<Char, Int> = emptyMap(),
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
 * return from Now Playing or a tab switch is no refetch). One extra slot holds the complete
 * result of a gathered root (see [LibrarySource.gatheredSort]), so leaving it for a search or
 * another view and coming back shows it at once. Every other call browses afresh. Incomplete
 * and partial results are never held, and every hold ends with the ViewModel.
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

    /** The complete, non-partial result of the last gathered root browsed, with its key. */
    private var gatheredHold: Pair<HeldKey, BrowseState>? = null

    /**
     * Holds [ordering] (computed by the screen) on the current state when it belongs to the
     * state's own tracks, and on the gathered hold when that is the held result.
     */
    fun holdOrdering(ordering: GatheredOrdering) {
        val state = _browseState.value
        if (state.tracks !== ordering.source) return
        val next = state.copy(ordering = ordering)
        _browseState.value = next
        gatheredHold?.takeIf { it.second.tracks === ordering.source }?.let { gatheredHold = it.first to next }
    }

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
        browseJob?.cancel()
        currentKey = key
        gatheredHold?.takeIf { it.first == key }?.let { held ->
            browseJob = null
            _browseState.value = held.second
            return
        }
        _browseState.value = BrowseState(isLoading = true)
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
                        _browseState.value = _browseState.value.copy(
                            tracks = AppendOnlyView(accTracks),
                            containers = AppendOnlyView(accContainers),
                            isLoading = true,
                        )
                    }
                    is BrowsePageResult.Completed -> {
                        _browseState.value = _browseState.value.copy(
                            tracks = AppendOnlyView(accTracks),
                            containers = AppendOnlyView(accContainers),
                            isLoading = false,
                            isComplete = true,
                        )
                        val completed = _browseState.value
                        if (source.gatheredSort(containerId) != null && !completed.hasPartialResults &&
                            completed.tracks.isNotEmpty()
                        ) {
                            gatheredHold = key to completed
                        }
                    }
                    is BrowsePageResult.PartialWithError -> {
                        accTracks = ArrayList(result.tracks)
                        accContainers = ArrayList(result.containers)
                        _browseState.value = _browseState.value.copy(
                            tracks = AppendOnlyView(accTracks),
                            containers = AppendOnlyView(accContainers),
                            isLoading = false,
                            hasPartialResults = true,
                            partialError = result.cause,
                        )
                    }
                    is BrowsePageResult.Error -> {
                        _browseState.value = _browseState.value.copy(
                            isLoading = false,
                            error = result.cause,
                            isAuthError = result.isAuthRequired,
                            authRealm = result.realm,
                        )
                    }
                }
            }
        }
    }
}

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
