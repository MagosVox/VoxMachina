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

package com.voxmachinaaudio.player.network.library

import com.voxmachinaaudio.player.data.LibraryViewMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Protocol-agnostic browse contract for a single server.
 * Extracted from the concrete [NetworkLibrarySource] (DLNA/UPnP
 * ContentDirectory:1).
 *
 * This is the seam a native-lane server (Subsonic/Jellyfin/Plex)
 * implements alongside [NetworkLibrarySource]: it exposes exactly the surface
 * today's consumers already use — [serverId], [friendlyName], and
 * [browseTracks] over the existing protocol-agnostic [BrowsePageResult]
 * sealed contract (`charter.§I.1`) — no more. Anything
 * DLNA-specific (the SOAP `controlUrl`, the coordinator's reconciliation-owned
 * `scope`) stays on [NetworkLibrarySource] and is deliberately NOT part of
 * this interface.
 */
public interface LibrarySource {

    /** Canonical server identity — [com.voxmachinaaudio.player.network.discovery.DiscoveredDevice.uuid] for DLNA. */
    public val serverId: String

    /**
     * Human-readable server name for display. Equality/identity is keyed on
     * [serverId]; this field is display-only.
     */
    public val friendlyName: String

    /**
     * Paginates through all items in [containerId], emitting [BrowsePageResult]
     * variants progressively. See [NetworkLibrarySource.browseTracks] for the
     * full termination/cancellation contract this seam preserves.
     *
     * @param containerId Protocol-native container/directory identifier
     *   (e.g. `"0"` for the DLNA root).
     * @param requestedPageSize Maximum items per page request.
     * @param sort Server-delegated sort.
     *   [BrowseSort.ServerDefault] (the default) reproduces today's exact
     *   per-lane output; any other value MUST be one this lane's own
     *   [sortCapabilities] declared for [containerId], the caller's
     *   responsibility to check before offering a value here (this method
     *   does not itself re-validate against [sortCapabilities] — see each
     *   lane's own mapper for its degrade-on-unsupported posture, if any).
     * @return Cold [Flow] of [BrowsePageResult]; each collection is a fresh pagination.
     */
    public fun browseTracks(
        containerId: String,
        requestedPageSize: Int = DEFAULT_PAGE_SIZE,
        sort: BrowseSort = BrowseSort.ServerDefault,
    ): Flow<BrowsePageResult>

    /**
     * The [BrowseSort] subset this lane honors for [containerId] — the
     * HONESTY GATE for the sort control.
     * Synchronous and pure: answered from the SAME containerId-prefix
     * dispatch [browseTracks] itself uses, never a network call. An empty
     * set means "no sort control for this container" — the UI renders none,
     * rather than offering a control this lane cannot honor (album-track
     * containers on every lane; DLNA everywhere; each lane's own
     * non-sortable sweeps — see implementer KDoc for the per-lane matrix).
     */
    public fun sortCapabilities(containerId: String): Set<BrowseSort>

    /**
     * The [BrowseSort] CANDIDATE keys this lane can honestly re-sort
     * CLIENT-SIDE for [containerId] over an already-accumulated (fully
     * loaded) [com.voxmachinaaudio.player.ui.viewmodel.BrowseState] —
     * the SECOND, CLIENT tier introduced alongside the server-delegated
     * [sortCapabilities] tier above.
     * Synchronous and pure, answered from the SAME containerId-prefix
     * dispatch [browseTracks] itself uses — never a network call, exactly
     * like [sortCapabilities].
     *
     * **The completeness gate is the CALLER's responsibility, not this
     * method's** (mirrors [sortCapabilities]'s own "the caller checks
     * membership before offering a value" posture): a client re-sort over a
     * PARTIAL accumulation would silently misrepresent an incomplete browse
     * as a correctly-ordered complete one, so the caller must additionally
     * gate on `isComplete && !hasPartialResults` before consulting this set
     * at all.
     *
     * **A container is EITHER server-tier or client-tier, never both.** An
     * implementer that returns a non-empty set here for a given
     * [containerId] MUST return [emptySet] from [sortCapabilities] for that
     * SAME [containerId], and vice-versa — the two tiers partition every
     * sortable container, they do not overlap.
     *
     * The set returned here is the STRUCTURAL candidate set only — keys
     * this lane's wire shape COULD honor at this [containerId] shape. The
     * caller further prunes the enriched keys ([BrowseSort.ALBUM_ARTIST]/
     * [BrowseSort.RECENT]) against ACTUAL data presence over the loaded
     * set, because a candidate key can be structurally offered here yet
     * genuinely absent from a given server's response (e.g. Subsonic
     * album-artist is an OpenSubsonic extension a legacy server never
     * populates) — this method cannot know that at declare-time, only the
     * caller holding the loaded [com.voxmachinaaudio.player.network.library.NetworkTrack]/
     * [com.voxmachinaaudio.player.network.library.NetworkContainer] instances can.
     *
     * Default [emptySet] — "no client sort for this lane/container."
     */
    public fun clientSortCapabilities(containerId: String): Set<BrowseSort> = emptySet()

    /**
     * Whether this lane exposes a server-native search entry point at all —
     * the capability gate for the search
     * field (mirrors [sortCapabilities]'s own capability-gate posture).
     * Synchronous and pure — NEVER a network call; every implementer answers
     * this from a fixed per-lane truth, not a live capability probe (a probe
     * answers a DIFFERENT question — see
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     * own KDoc on why `search3.view` support and
     * the paged empty-query capability are not the same fact). `false` means the UI renders no search field at all for
     * this lane (hide-when-unsupported default:
     * DLNA/UPnP ContentDirectory:1 exposes no client-facing `Search()` action
     * this class negotiates).
     */
    public fun supportsSearch(): Boolean

    /**
     * Whether this lane exposes server-side playlists as a READ-ONLY browse
     * container,
     * the capability gate for
     * the synthetic `"Server Playlists"` root folder (mirrors
     * [supportsSearch]'s own capability-gate posture).
     * Synchronous and pure — NEVER a network call, exactly like
     * [supportsSearch]; every implementer answers from a fixed per-lane
     * truth. Default `false` (mirrors [supportsSearch]'s own
     * hide-when-unsupported default): DLNA (`ContentDirectoryClient`)
     * declares no override (that class's UPnP `<item @refID>` playlist
     * entries would need `BrowseMetadata`, which `ContentDirectoryClient`
     * does not implement, `:81-83`) and stays on this default. This interface gains ONLY
     * this boolean
     * gate — the `PLAYLISTS_CONTAINER_ID`/`PLAYLIST_PREFIX` containerId
     * scheme stays per-lane, never hoisted here (no shared constant, same
     * discipline [searchContainerId]'s own KDoc names for `SEARCH_PREFIX`).
     */
    public fun supportsPlaylists(): Boolean = false

    /**
     * Builds the opaque, lane-owned containerId this lane's own [browseTracks]
     * dispatch recognizes as a search request for [query] — the search-field
     * submit handler calls this rather than depending on any hoisted
     * `SEARCH_PREFIX` constant (the prefix
     * scheme stays encapsulated per-lane, never entrenched at this
     * interface). Only meaningful when [supportsSearch] is `true`; a lane
     * whose [supportsSearch] is `false` is never called through this method
     * in practice (the UI gates the search field itself on [supportsSearch]),
     * so the default below — the literal `"search:"` prefix every native
     * lane happens to also use for its own const, but NOT a shared const
     * itself — is a safe, inert fallback rather than a forced per-lane
     * override.
     */
    public fun searchContainerId(query: String): String = "search:$query"

    /**
     * Whether [containerId] is a search-result container this lane itself
     * produced via [searchContainerId] — the screen's stale-query
     * reset predicate (clearing the half-typed search field once navigation
     * leaves a search result view), asked without the screen hardcoding any
     * lane's prefix literal. Default mirrors [searchContainerId]'s own
     * inert `"search:"` fallback; a lane may override alongside its own
     * [searchContainerId] override for locality.
     */
    public fun isSearchContainer(containerId: String): Boolean = containerId.startsWith("search:")

    /**
     * Whether [containerId] is the server-playlists INDEX container this
     * lane itself produces (the `"playlists"` sentinel):
     * the zero-playlist empty state's own
     * completeness check, mirroring [isSearchContainer]'s "screen asks the
     * lane, never hardcodes a literal" posture exactly. **Deliberately NOT
     * the general "is this ANY playlist-shaped container" question** — a
     * single playlist's own track listing (`"playlist:<id>"`) is an ordinary
     * track container and reads today's `network_browse_empty` string like
     * any other empty album/artist folder; only the INDEX itself ("this
     * server holds no playlists" vs. "this location holds nothing") needs a
     * distinct claim.
     *
     * The default is the
     * bare-literal exact-equality test `containerId == "playlists"`, mirroring
     * [isSearchContainer]'s own bare-literal-at-the-interface, zero-overrides
     * shape exactly (no lane-owned constant is hoisted here:
     * this is a literal, not
     * `PLAYLISTS_CONTAINER_ID` reborn). Subsonic, Jellyfin and Plex
     * inherit the
     * default; DLNA inherits it too, though its [supportsPlaylists] is
     * `false` so the predicate is inert there — a lane whose
     * [supportsPlaylists] is `false` never emits a `"playlists"` containerId
     * in practice, so this method is never asked a live question for that
     * lane. The only consumers are the empty-state copy fork and the
     * pin-first reorder, both of which also gate on
     * [supportsPlaylists] before consulting this predicate.
     */
    public fun isPlaylistsContainer(containerId: String): Boolean = containerId == "playlists"

    /**
     * The browse views this lane offers, keyed by [LibraryViewMode], each as a
     * [ViewOffer]. A [StateFlow] so a lane gives its initial offers
     * synchronously (the view selector exists from the first frame) and may
     * later replace them. The default is a single shared empty map: the lane
     * offers no views and the screen renders no selector.
     */
    public fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = NO_VIEWS

    /**
     * A revision the screen keys its remembered reads of this lane's per-container answers on: the sort
     * capabilities ([sortCapabilities], [clientSortCapabilities]), [gatheredSort], whether the container is an
     * artists root (which reads [containersHeader] with [gatheredSort]) and [defaultClientSort]. A lane whose
     * answers for a container change once something is learned while that container loads (a view root that
     * finds how many sections it lists) changes the value when they do, so the screen reads them again.
     * [containersHeader] itself is read on every composition, so it follows the new answer when the revision's
     * change recomposes the screen. The default is a constant: the answers never change after the browse began.
     */
    public fun answersRevision(): StateFlow<Int> = STABLE_ANSWERS

    /**
     * The search containerId for [query] issued from [view]. The default
     * ignores [view] and returns [searchContainerId]`(query)`.
     */
    public fun searchContainerId(query: String, view: LibraryViewMode): String = searchContainerId(query)

    /**
     * The header the screen puts over the container rows of [containerId].
     * The default is [ContainersHeader.FOLDERS].
     */
    public fun containersHeader(containerId: String): ContainersHeader = ContainersHeader.FOLDERS

    /**
     * The order a complete listing of [containerId] opens in when the user has chosen
     * no client sort; non-null means the listing is gathered whole before it is shown
     * (the screen counts what is gathered meanwhile: tracks, or artists on an Artists root) and
     * then ordered by this key. An Artists root that completes with none states that the server
     * listed no artists. An artist's
     * page ([isArtistPage]) gathers both its albums and its tracks.
     * The default is null: rows show as they arrive.
     */
    public fun gatheredSort(containerId: String): BrowseSort? = null

    /**
     * The client sort [containerId] opens in when the user has chosen none its rows can honor:
     * non-null means that order is applied (once the listing is complete) in place of the server's,
     * and the sort menu offers no Default entry. The default is null: the server's order stands.
     */
    public fun defaultClientSort(containerId: String): BrowseSort? = null

    /**
     * Whether an empty gathered tracks root says that songs are found by search. The default is
     * false: an empty gathered root then reads as an ordinary empty listing.
     */
    public fun tracksRootIsSearchOnly(): Boolean = false

    /**
     * Whether [containerId] is one artist's page, which the screen shows as an Albums tab and a
     * Tracks tab with Play All and Shuffle All, as the local library's artist page. The default is
     * false.
     */
    public fun isArtistPage(containerId: String): Boolean = false

    /**
     * Whether [containerId] is one album's tracks page, which the screen shows with Play All and
     * Shuffle All over its tracks once the page is whole. The default is false.
     */
    public fun isAlbumPage(containerId: String): Boolean = false

    /**
     * Whether [containerId] is a folder listing whose own tracks the screen offers Play Folder and
     * Shuffle Folder over, and whose pinned Server Playlists row sits above the folders header.
     * The default is false.
     */
    public fun isFolderListing(containerId: String): Boolean = false

    /**
     * Every track under the folder listing [containerId]: its own tracks first, then each
     * subfolder's, depth-first, with no cap. Subfolders walk by name at every level, as the local
     * folder tree. The returned list is in that walk order, and it is the order of tracks the caller's
     * own ordering leaves tied (the screen plays the tree by file name, or shuffled). A lane may
     * gather the tree by one ancestor-scoped call, provided it returns the tracks in walk order
     * (from each track's own path). [onProgress] is called with the count
     * gathered so far. A fault midway is [FolderTreeResult.Failed] with no tracks, never a partial
     * list. Null when this lane has no folder tree to gather (the default).
     */
    public suspend fun folderTreeTracks(
        containerId: String,
        onProgress: (Int) -> Unit,
    ): FolderTreeResult? = null

    public companion object {
        /** Shared default page size — mirrors [NetworkLibrarySource]'s own default. */
        public const val DEFAULT_PAGE_SIZE: Int = 200

        private val NO_VIEWS: StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(emptyMap())

        private val STABLE_ANSWERS: StateFlow<Int> = MutableStateFlow(0)
    }
}

/** The outcome of [LibrarySource.folderTreeTracks]. */
public sealed interface FolderTreeResult {
    /** The whole tree, own tracks first. */
    public data class Tracks(val tracks: List<NetworkTrack>) : FolderTreeResult

    /** The gather stopped on a fault; [cause] is the text to show. No track is returned. */
    public data class Failed(val cause: String) : FolderTreeResult
}
