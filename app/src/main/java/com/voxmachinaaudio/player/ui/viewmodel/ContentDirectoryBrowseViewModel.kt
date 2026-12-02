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
 * is short-lived (screen-scoped via `viewModel()` at the call site).
 */
class ContentDirectoryBrowseViewModel : ViewModel() {

    private val _browseState = MutableStateFlow(BrowseState())
    /**
     * Accumulated browse result for the current (source, containerId) — the SOLE
     * projection of the browse collection the screen renders.
     */
    val browseState: StateFlow<BrowseState> = _browseState.asStateFlow()

    private var browseJob: Job? = null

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
     *   remains entirely unaware of the client tier: it neither computes nor
     *   is called for a client-side reorder, on any container, ever. See
     *   that screen's own KDoc for the client-tier read.
     */
    fun startBrowse(source: LibrarySource, containerId: String, sort: BrowseSort = BrowseSort.ServerDefault) {
        browseJob?.cancel()
        _browseState.value = BrowseState(isLoading = true)
        browseJob = viewModelScope.launch {
            val accTracks = mutableListOf<NetworkTrack>()
            val accContainers = mutableListOf<NetworkContainer>()

            source.browseTracks(containerId, sort = sort).collect { result ->
                when (result) {
                    is BrowsePageResult.Page -> {
                        accTracks.addAll(result.tracks)
                        accContainers.addAll(result.containers)
                        _browseState.value = _browseState.value.copy(
                            tracks = accTracks.toList(),
                            containers = accContainers.toList(),
                            isLoading = true,
                        )
                    }
                    is BrowsePageResult.Completed -> {
                        _browseState.value = _browseState.value.copy(
                            tracks = accTracks.toList(),
                            containers = accContainers.toList(),
                            isLoading = false,
                            isComplete = true,
                        )
                    }
                    is BrowsePageResult.PartialWithError -> {
                        accTracks.clear()
                        accContainers.clear()
                        accTracks.addAll(result.tracks)
                        accContainers.addAll(result.containers)
                        _browseState.value = _browseState.value.copy(
                            tracks = accTracks.toList(),
                            containers = accContainers.toList(),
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
