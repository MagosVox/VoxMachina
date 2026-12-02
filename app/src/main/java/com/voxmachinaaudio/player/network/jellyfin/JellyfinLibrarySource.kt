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

package com.voxmachinaaudio.player.network.jellyfin

import android.util.Log
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.parseIso8601ToEpochMs
import com.voxmachinaaudio.player.network.library.stampNetworkTrack
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import java.io.IOException

/**
 * [LibrarySource] implementation for the Jellyfin REST API: the third implementation, sibling of
 * [com.voxmachinaaudio.player.network.library.NetworkLibrarySource] (DLNA)
 * and [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 * (Subsonic) — this class deliberately MIRRORS [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own structure (credential resolution, containerId convention, page-clamp
 * discipline, typed failure mapping) rather than inventing a parallel shape.
 *
 * **Credential resolution.** Mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own "resolve fresh, per collection, via [CredentialProviderRegistry]"
 * discipline — [serverId] is the ONLY identity this class holds; a `null` or
 * non-Jellyfin registry entry is a typed [BrowsePageResult.Error]
 * (`isAuthRequired = true`), never a thrown exception. **Unlike** the Subsonic
 * lane's stateless per-call credential minting, [JellyfinCredentialProvider]
 * is STATEFUL (its own class KDoc) — this class calls
 * [JellyfinCredentialProvider.currentHeaders] ONCE per [browseTracks]
 * collection and does not retry mid-collection on a 401
 * ([JellyfinApiException.AuthRejected]); that retry-and-refresh machinery
 * belongs to [JellyfinCredentialProvider.onAuthRejected] (invoked today only
 * from [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
 * own auth-retry sites), an explicit, named, in-boundary-declared open seam
 * — see "Auth-retry (open seam)" below.
 *
 * **containerId scheme (mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own design freedom, applied to
 * Jellyfin's Items-tree shape):**
 * - [LibrarySource.browseTracks] root ([ROOT_CONTAINER_ID], `"0"` — mirrors
 *   both siblings' DLNA-derived root convention): the artist index, paged via
 *   [JellyfinApiClient.getArtists] (`IncludeItemTypes=MusicArtist&Recursive=true`
 *   `/Artists` is obsolete). No tracks at
 *   this level.
 * - `"$ARTIST_PREFIX<id>"`: that artist's albums, paged via
 *   [JellyfinApiClient.getAlbumsByArtist].
 * - `"$ALBUM_PREFIX<id>"`: **resolve tracks via [JellyfinApiClient.getTracksByAlbum]**
 *   (`Fields=MediaSources`, the browse-time source-truth fetch). The only
 *   containerId shape that yields [NetworkTrack]s.
 * - `"$SEARCH_PREFIX<query>"`: [JellyfinApiClient.search] results
 *   (`searchTerm=<query>&IncludeItemTypes=Audio&Recursive=true&Fields=MediaSources`
 *   the mandatory `Recursive=true`, jellyfin#11276). Yields
 *   [NetworkTrack]s directly, the search entry point onto this same
 *   [BrowsePageResult] contract.
 * - [PLAYLISTS_CONTAINER_ID] (`"playlists"`):
 *   the server-playlists index, paged via [JellyfinApiClient.getPlaylists]
 *   (`IncludeItemTypes=Playlist&Recursive=true`). Reached from a synthetic
 *   `NetworkContainer` prepended ahead of [ROOT_CONTAINER_ID]'s own first
 *   page (see [FirstPageFolderDecorator]'s own KDoc, and
 *   [browseArtistIndex]'s own KDoc for why the prepend lives at that one
 *   call site rather than inside the shared [pageItems] core).
 * - `"$PLAYLIST_PREFIX<id>"`: that playlist's tracks, paged via
 *   [JellyfinApiClient.getPlaylistItems] (`/Playlists/{id}/Items`), in
 *   SERVER ENTRY ORDER — the second containerId shape (besides [ALBUM_PREFIX])
 *   that yields [NetworkTrack]s.
 *
 * **Paging termination.** Every
 * branch below pages with a client-side clamp ([JellyfinApiClient.clampItemsPageSize],
 * the same outbound-ceiling shape as
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.clampAlbumListSize])
 * and terminates on EITHER the RAW fetched-row count reaching
 * [JellyfinItemsPage.totalRecordCount] when the server declares one, OR a
 * truly EMPTY raw page. A short page alone does NOT terminate: a server may cap a response
 * below the client's ask without that being its last page (Plex and Infuse field evidence),
 * and this lane carries the identical `||` shape. Subsonic's `getAlbumList2` declares no total
 * at all, so that sweep terminates on an EMPTY page only. A server
 * whose total is never reached and whose pages never empty is still bounded
 * by [MAX_PAGE_ITERATIONS] below, never an unbounded loop.
 * **Cursor advances by raw rows.**
 * `totalRecordCount` is the server's raw, mixed-type-inclusive count (it counts
 * every row the server considered, not just the ones this class kept after
 * [validateShape]/[toContainer]/[toTrack] filtering — see
 * [JellyfinApiClient.getPlaylistItems]'s own KDoc on `rawItemCount`). Comparing
 * it against the FILTERED accumulated container/track count under-counts
 * whenever a page holds a stray non-matching row, understating progress and
 * risking either a phantom extra request past the server's own cursor or —
 * worse — a `startIndex` that double-fetches rows the filtered count silently
 * dropped. [pageItems] therefore tracks a separate raw counter (`fetchedRaw`,
 * summing [JellyfinItemsPage.rawItemCount] every page) for BOTH the
 * termination check and the `startIndex` cursor advance; the emitted
 * [BrowsePageResult.Completed.totalTracks] stays the FILTERED count actually
 * delivered to the caller — the listener is told what they got, not what the
 * server counted. Bounded
 * by [MAX_PAGE_ITERATIONS] regardless, mirroring
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.MAX_ALBUM_PAGE_ITERATIONS]'s
 * own defensive cap against a buggy/malicious server always returning a full
 * page.
 *
 * **Shape-validation guard (jellyfin#13084).** Jellyfin silently IGNORES an unrecognized
 * `IncludeItemTypes` value and returns the whole library unfiltered rather
 * than refusing the request. [validateShape] asserts every [JellyfinItem.type]
 * in a page matches the [expectedType] the request declared; a single
 * mismatched row is treated as total browse-shape drift for that page — this
 * class refuses TYPED (a [BrowsePageResult.Error]/[BrowsePageResult.PartialWithError],
 * per the same accumulated-vs-empty fork [mapFailureToBrowsePageResult] uses)
 * rather than silently widening the result set with rows the caller never
 * asked for.
 *
 * **Advertised.SourceFile.** Every [NetworkTrack] this
 * class produces carries [Advertised.SourceFile] built from the [JellyfinItem]'s
 * `primaryMediaSource` — [JellyfinMediaSource.container] (SOURCE-FILE catalog
 * truth, threaded as [Advertised.SourceFile.suffix] — Jellyfin's own lowercase
 * extension vocabulary already matches `NetworkExtensions.SOURCE_FILE_SUFFIX_TO_MIME`'s
 * keys, e.g. `"flac"`/`"dsf"`, so no Jellyfin-specific MIME table is needed) and
 * [JellyfinMediaSource.primaryAudioStream]'s `bitDepth`/`sampleRate` (the SAME
 * Step 6-ter contradiction-trigger seam
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]
 * already populates for OpenSubsonic servers — this lane populates the
 * identical [Advertised.SourceFile] fields, so
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]'s
 * existing Step 6-ter fires for Jellyfin tracks with ZERO resolver changes).
 * [Advertised.SourceFile.transcodedContentType]/[Advertised.SourceFile.transcodedSuffix]
 * are left null — Jellyfin's `/Items` catalog response carries no
 * transcode-declared pairing analogous to Subsonic's Child
 * `transcodedContentType`/`transcodedSuffix` fields, so [Advertised.SourceFile.transcodeDeclared]
 * is honestly always false for this lane; the byte-witness at stream open
 * (`static=true` + Content-Length:0 typed refusal per
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open])
 * remains the actual guarantee.
 *
 * **`id`/`uri` — the sole [NetworkTrack] mapping site for this lane.** [uri]
 * is built via [JellyfinApiClient.buildStreamUrl] (credential-free:
 * decoration happens only at
 * [com.voxmachinaaudio.player.network.credential.CredentialProvider.decorateUrl]'s
 * three sanctioned sites, never here; Jellyfin auth is header-only, so
 * `decorateUrl` stays identity for this lane entirely). [NetworkTrack.id] is
 * the Jellyfin `ItemId` verbatim; this class never persists it
 * anywhere beyond the session-scoped [NetworkTrack]/[NetworkContainer] values
 * this [Flow] emits; downstream, the SAME lane-neutral `nativeSongId`/
 * `sourceServerId` producer wire
 * [com.voxmachinaaudio.player.network.library.NetworkExtensions]'s
 * `scrobbleMetadataForTrack` already implements for [Advertised.SourceFile]
 * tracks fires for this lane too, with ZERO changes to that file (it keys
 * off `advertised is Advertised.SourceFile`, not a lane check).
 *
 * **Auth-retry (open seam, named not silent).** A browse call that fails with
 * [JellyfinApiException.AuthRejected] is mapped to a typed
 * [BrowsePageResult.Error]/[BrowsePageResult.PartialWithError] with
 * `isAuthRequired = true` — this class does NOT attempt
 * [JellyfinCredentialProvider.onAuthRejected] itself (unlike
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s own
 * open/seek/reconnect call sites, which DO retry once). [onPositiveCredentialRejection]
 * is fired only when [JellyfinCredentialProvider.hasPositivelyRejected]
 * ALREADY reads `true` at the moment of the failure — i.e. only when that
 * provider's own latched state (set by a PRIOR [JellyfinCredentialProvider.onAuthRejected]
 * call, e.g. from a stream-open auth-retry) has already reached a positive
 * verdict; a single unretried browse-level 401 is never, on its own,
 * escalated to a positive-credential-rejection verdict — composing with,
 * never duplicating, [JellyfinCredentialProvider]'s own two-shape state
 * machine.
 *
 * **Transfer-tier acquisition.** [browseSession], when supplied, wraps
 * every Jellyfin network call this class makes in
 * [NetworkBrowseSession.withTransferWork] — identical discipline to
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own use of this parameter. Nullable with a null default.
 */
public class JellyfinLibrarySource(
    private val client: JellyfinApiClient,
    public override val serverId: String,
    public override val friendlyName: String,
    private val browseSession: NetworkBrowseSession? = null,
    /** See class KDoc "Auth-retry (open seam, named not silent)". Production
     *  default is a no-op; mirrors
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     * own [onPositiveCredentialRejection] constructor parameter. Production threads the same
     *  [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.handlePositiveCredentialRejection]
     *  binding down to instances of this class too. */
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
    /** Rung 4 trigger wire, the Jellyfin-lane twin of
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     *  own `onTrustChanged` parameter; see that class's KDoc for the full
     *  contract. Reachable here ONLY because [JellyfinApiException.OpsFailure]
     * threads `cause` through [JellyfinApiClient.executeAndReadBody], so a
     *  [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException]
     * can be found downstream of it. */
    private val onTrustChanged: suspend (String) -> Unit = {},
    /** Jellyfin-lane twin of
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     *  own `witnessDao` parameter; see that class's KDoc for the full
     *  contract. Stamped for every `Audio`-typed page ([pageItems]'s
     *  `expectedType == "Audio"` branches: [browseAlbumTracks]/[browseSearch]). */
    private val witnessDao: NetworkTrackWitnessDao? = null,
) : LibrarySource {

    public override fun browseTracks(
        containerId: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ): Flow<BrowsePageResult> = flow {
        val credential = CredentialProviderRegistry.lookup(serverId) as? JellyfinCredentialProvider
        if (credential == null) {
            Log.w(TAG, "browseTracks: no JellyfinCredentialProvider registered for server=$serverId")
            emit(
                BrowsePageResult.Error(
                    cause = "This server's credentials are not available.",
                    isAuthRequired = true,
                    realm = null,
                ),
            )
            return@flow
        }
        val headers = credential.currentHeaders()

        when {
            containerId == ROOT_CONTAINER_ID -> browseArtistIndex(credential, headers, requestedPageSize, sort)
            containerId.startsWith(ARTIST_PREFIX) ->
                browseArtistAlbums(credential, headers, containerId.removePrefix(ARTIST_PREFIX), requestedPageSize, sort)
            containerId.startsWith(ALBUM_PREFIX) ->
                browseAlbumTracks(credential, headers, containerId.removePrefix(ALBUM_PREFIX), requestedPageSize)
            containerId.startsWith(SEARCH_PREFIX) ->
                browseSearch(credential, headers, containerId.removePrefix(SEARCH_PREFIX), requestedPageSize)
            containerId == PLAYLISTS_CONTAINER_ID -> browsePlaylistIndex(credential, headers, requestedPageSize)
            containerId.startsWith(PLAYLIST_PREFIX) ->
                browsePlaylistTracks(credential, headers, containerId.removePrefix(PLAYLIST_PREFIX), requestedPageSize)
            else -> {
                Log.w(TAG, "browseTracks: unrecognized containerId shape (server=$serverId)")
                emit(
                    BrowsePageResult.Error(
                        cause = "This folder could not be found.",
                        isAuthRequired = false,
                        realm = null,
                    ),
                )
            }
        }
    }

    /**
     * Root — artist index, paged via [JellyfinApiClient.getArtists].
     *
     * **The synthetic "Server playlists" folder prepend lives HERE, not inside [pageItems].**
     * [pageItems] is the shared paging core every branch uses (artist index,
     * an artist's albums, an album's tracks, search, the playlists index, a
     * playlist's own tracks) — it has no reason to know about this ONE
     * root-only concern, and threading a folder-shaped parameter through it
     * put knowledge of a root-only concept into a helper five OTHER call
     * sites share for nothing. This method instead wraps its own emissions
     * through [FirstPageFolderDecorator] — collecting through a different
     * [FlowCollector] receiver than `this` (`with(emitTarget) { pageItems(...) }`)
     * decorates [pageItems]'s own [BrowsePageResult.Page]/[BrowsePageResult.Completed]/
     * [BrowsePageResult.PartialWithError] emissions from OUTSIDE it, so
     * [pageItems] itself never sees, builds, or counts the folder — see that
     * method's own KDoc (`accumulatedContainers`/`accumulatedTracks` termination
     * math needs no synthetic-item exclusion). The folder is emitted first on every [BrowseSort] this branch
     * sends (the folder is "not sorted among albums": [FirstPageFolderDecorator]
     * decorates whichever page arrives first, unconditionally of sort key).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistIndex(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val (sortBy, sortOrder) = sort.toJellyfinSort()
        val emitTarget: FlowCollector<BrowsePageResult> =
            if (supportsPlaylists()) FirstPageFolderDecorator(this, PLAYLISTS_FOLDER) else this
        with(emitTarget) {
            pageItems(
                credential = credential,
                expectedType = "MusicArtist",
                requestedPageSize = requestedPageSize,
                fetch = { startIndex, limit -> client.getArtists(headers, startIndex, limit, sortBy, sortOrder) },
                toContainer = { it.toContainer() },
            )
        }
    }

    /** One artist's albums, paged via [JellyfinApiClient.getAlbumsByArtist]. */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistAlbums(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        artistId: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val (sortBy, sortOrder) = sort.toJellyfinSort()
        pageItems(
            credential = credential,
            expectedType = "MusicAlbum",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getAlbumsByArtist(headers, artistId, startIndex, limit, sortBy, sortOrder) },
            toContainer = { it.toAlbumContainer() },
        )
    }

    /** One album's tracks, paged via [JellyfinApiClient.getTracksByAlbum] —
     *  the only branch that yields [NetworkTrack]s. */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumTracks(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        albumId: String,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Audio",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getTracksByAlbum(headers, albumId, startIndex, limit) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
    }

    /** Search results, paged via [JellyfinApiClient.search]: the search
     *  entry point onto this same [BrowsePageResult] contract. */
    private suspend fun FlowCollector<BrowsePageResult>.browseSearch(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        query: String,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Audio",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.search(headers, query, startIndex, limit) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
    }

    /**
     * Playlist index (`"playlists"`).
     * Paged via [JellyfinApiClient.getPlaylists], routed through the SAME
     * [pageItems] core every other branch uses (mirrors [browseArtistIndex]'s
     * own shape).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistIndex(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Playlist",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getPlaylists(headers, startIndex, limit) },
            toContainer = { it.toPlaylistContainer() },
        )
    }

    /**
     * One playlist's tracks (`"playlist:<id>"`).
     * Paged via [JellyfinApiClient.getPlaylistItems], in SERVER
     * ENTRY ORDER (the playlist's own order is its meaning) -- routed
     * through the SAME [pageItems] core, `toTrack = { it.toNetworkTrack(...) }`
     * exactly as [browseAlbumTracks] maps album tracks (same mapper,
     * same witness key).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistTracks(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        playlistId: String,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Audio",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getPlaylistItems(headers, playlistId, startIndex, limit) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
    }

    /**
     * Shared paging core for every branch above: offset-loop fetch, shape-validation, and
     * repeated-page-or-total-reached-or-empty-page termination (a short page alone
     * does not terminate: a server may
     * legitimately return fewer rows than asked without that being its last
     * page; see [pageItems]'s own inline comment at the total-arm site).
     * Exactly one of [toContainer]/[toTrack] is non-null-shaped for any given caller
     * (both default to null-producing lambdas so a caller need supply only
     * the one it uses) — mirrors
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     * own per-branch container-vs-track split, generalized here into one
     * loop since all four Jellyfin branches share identical paging math
     * (unlike Subsonic, whose artist/album single-shot calls have no offset
     * loop at all).
     *
     * **This method carries no knowledge of the synthetic "Server Playlists" root folder.**
     * The folder concern lives entirely at one call site ([browseArtistIndex]) via [FirstPageFolderDecorator] (see its own KDoc).
     * `total`/`reachedTotal` reads the RAW `fetchedRaw`
     * counter (see the class KDoc's "cursor advances by raw rows" note), not
     * the filtered [NetworkContainer]/[NetworkTrack] accumulation.
     */
    private suspend fun FlowCollector<BrowsePageResult>.pageItems(
        credential: JellyfinCredentialProvider,
        expectedType: String,
        requestedPageSize: Int,
        fetch: suspend (startIndex: Int, limit: Int) -> JellyfinItemsPage,
        toContainer: (JellyfinItem) -> NetworkContainer? = { null },
        toTrack: (JellyfinItem) -> NetworkTrack? = { null },
    ) {
        val effectivePageSize = JellyfinApiClient.clampItemsPageSize(requestedPageSize)
        var startIndex = 0
        var iterations = 0
        var fetchedRaw = 0
        var previousRawIds: List<String>? = null
        val accumulatedContainers = mutableListOf<NetworkContainer>()
        val accumulatedTracks = mutableListOf<NetworkTrack>()

        while (iterations < MAX_PAGE_ITERATIONS) {
            val page = try {
                withTransferWork { fetch(startIndex, effectivePageSize) }
            } catch (e: Exception) {
                if (e !is JellyfinApiException && e !is IOException) throw e
                emit(mapFailureToBrowsePageResult(e, credential, accumulatedTracks, accumulatedContainers))
                return
            }

            if (!validateShape(page.items, expectedType)) {
                Log.w(TAG, "pageItems: shape-validation drift (expected=$expectedType, server=$serverId)")
                val cause = "The server returned an unexpected item shape."
                emit(
                    if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
                        BrowsePageResult.PartialWithError(
                            tracks = accumulatedTracks.toList(),
                            containers = accumulatedContainers.toList(),
                            cause = cause,
                        )
                    } else {
                        BrowsePageResult.Error(cause = cause, isAuthRequired = false, realm = null)
                    },
                )
                return
            }

            // No-progress terminal on item `Id`s
            // (post-filter on the playlist lane: getPlaylistItems
            // strips non-Audio rows out of `page.items` and stamps only
            // `page.rawItemCount` with the pre-filter count, which this guard does
            // not read; on the non-filtering browse lanes items == raw, so the same
            // guard compares raw ids there), placed BEFORE the total arm below: a short page
            // alone does not terminate the sweep, so a server that
            // ignores `startIndex` and keeps re-serving the same page must be
            // caught here or it loops forever against `reachedTotal`. Mirrors
            // [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseAlbumSweep]'s
            // own guard verbatim, lane-swapped — stop BEFORE emitting or
            // accumulating the repeat; say only what is known.
            val rawIds = page.items.map { it.id }
            if (rawIds.isNotEmpty() && rawIds == previousRawIds) {
                Log.w(TAG, "pageItems: server repeated the page at startIndex=$startIndex — no progress (server=$serverId)")
                // The surface's own noun (items), no "page"/
                // "offset"/"listing" vocabulary on glass.
                val cause = "The server sent the same items twice; the items gathered so far are shown."
                emit(
                    if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
                        BrowsePageResult.PartialWithError(
                            tracks = accumulatedTracks.toList(),
                            containers = accumulatedContainers.toList(),
                            cause = cause,
                        )
                    } else {
                        BrowsePageResult.Error(cause = cause, isAuthRequired = false, realm = null)
                    },
                )
                return
            }
            previousRawIds = rawIds

            val pageContainers = page.items.mapNotNull(toContainer)
            val pageTracks = page.items.mapNotNull(toTrack)
            emit(BrowsePageResult.Page(tracks = pageTracks, containers = pageContainers))
            accumulatedContainers.addAll(pageContainers)
            accumulatedTracks.addAll(pageTracks)
            if (expectedType == "Audio") {
                stampWitnesses(page.items)
            }

            fetchedRaw += page.rawItemCount
            val total = page.totalRecordCount
            val reachedTotal = total != null && fetchedRaw >= total
            // A short page alone does not terminate: a server may legitimately return fewer rows than
            // asked without that being its last page (the same
            // termination-law reasoning [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]'s
            // own KDoc states for DLNA). Terminate only on a declared total
            // reached, or a truly empty raw page — an unreached total under a
            // short-but-nonzero page CONTINUES to the next fetch.
            if (reachedTotal || page.rawItemCount == 0) {
                emit(
                    BrowsePageResult.Completed(
                        totalTracks = accumulatedTracks.size,
                        totalContainers = accumulatedContainers.size,
                    ),
                )
                return
            }
            startIndex += page.rawItemCount
            iterations++
        }

        Log.w(TAG, "pageItems: pagination cap hit at $MAX_PAGE_ITERATIONS iterations (server=$serverId)")
        emit(
            BrowsePageResult.PartialWithError(
                tracks = accumulatedTracks.toList(),
                containers = accumulatedContainers.toList(),
                // The cap is this pager's ceiling, not a
                // fact about the server — the copy claims only what is known.
                cause = "This browse stopped before the server finished; the items gathered so far are shown.",
            ),
        )
    }

    /** Transfer-tier acquisition wrapper; see class KDoc. */
    private suspend fun <T> withTransferWork(block: suspend () -> T): T =
        browseSession?.withTransferWork(block) ?: block()

    /**
     * Witness stamp site; see [witnessDao]'s
     * own KDoc. No-op when [witnessDao] is null.
     * Stamps from the raw [JellyfinItem] page (still in scope in [pageItems]),
     * NOT the mapped [NetworkTrack] list — [JellyfinMediaSource.path]/
     * [JellyfinItem.indexNumber] have no equivalent on [NetworkTrack]. **Duration conversion (a new conversion
     * site, do NOT reuse [JellyfinItem.toNetworkTrack]'s existing ms
     * division):** `runTimeTicks` are 100ns ticks; `durationSec =
     * ticks / 10_000_000`.
     */
    private suspend fun stampWitnesses(items: List<JellyfinItem>) {
        val dao = witnessDao ?: return
        val nowMs = System.currentTimeMillis()
        items.forEach { item ->
            val mediaSource = item.primaryMediaSource
            val durationSec = item.runTimeTicks?.let { (it / 10_000_000L).toInt() }
            with(dao) {
                stampNetworkTrack(
                    serverId = serverId,
                    lane = ServerLane.JELLYFIN,
                    nativeId = item.id,
                    artist = item.artists.firstOrNull() ?: item.albumArtist,
                    album = item.album,
                    title = item.name,
                    trackNumber = item.indexNumber,
                    durationSec = durationSec,
                    mbid = item.musicBrainzTrackId,
                    locatorPath = mediaSource?.path,
                    nowMs = nowMs,
                )
            }
        }
    }

    /** Shape-validation guard; see class KDoc. `null`-typed items (a
     *  row Jellyfin returned with no `Type` field at all) are treated as
     *  drift too — an untyped row is not evidence the filter was honoured. */
    private fun validateShape(items: List<JellyfinItem>, expectedType: String): Boolean =
        items.all { it.type == expectedType }

    /**
     * Maps a caught [JellyfinApiException]/[IOException] to the typed
     * [BrowsePageResult] failure shape — mirrors
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.mapFailureToBrowsePageResult]'s
     * own accumulated-vs-empty fork. [JellyfinApiException.AuthRejected] sets
     * `isAuthRequired = true`; every other [JellyfinApiException]/[IOException]
     * does not. See class KDoc "Auth-retry (open seam, named not silent)" for
     * [onPositiveCredentialRejection]'s firing condition.
     */
    private suspend fun mapFailureToBrowsePageResult(
        e: Exception,
        credential: JellyfinCredentialProvider,
        accumulatedTracks: List<NetworkTrack>,
        accumulatedContainers: List<NetworkContainer>,
    ): BrowsePageResult {
        val isAuthRequired = e is JellyfinApiException.AuthRejected
        if (isAuthRequired && credential.hasPositivelyRejected()) {
            runCatching { onPositiveCredentialRejection(serverId) }
        }
        // Rung 4 live translation,
        // reachable via JellyfinApiException.OpsFailure's own cause-threading
        // (see that class's KDoc).
        if (TlsRefusalClassifier.pinMismatch(e) != null) {
            runCatching { onTrustChanged(serverId) }
        }
        val cause = when (e) {
            is JellyfinApiException.AuthRejected -> "The server rejected this request."
            is JellyfinApiException.OpsFailure -> "The server rejected this request."
            is JellyfinApiException.MalformedEnvelope -> "The server sent a response that could not be understood."
            else -> "The server could not be reached."
        }
        // Log hygiene: never log e.message for a MalformedEnvelope -- it
        // may echo a fragment of the malformed response body itself, matching
        // the SAME JSONException posture SubsonicLibrarySource's own
        // mapFailureToBrowsePageResult already documents.
        val logDetail = if (e is JellyfinApiException.MalformedEnvelope) "malformed response body" else e.message
        Log.w(TAG, "browseTracks failure (server=$serverId): $logDetail")
        return if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
            BrowsePageResult.PartialWithError(
                tracks = accumulatedTracks,
                containers = accumulatedContainers,
                cause = cause,
            )
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = isAuthRequired, realm = null)
        }
    }

    /**
     * The artist index (root) and one
     * artist's album listing are sortable ([browseArtistIndex]/
     * [browseArtistAlbums], both threading `SortBy`/`SortOrder` onto
     * `/Items`); an album's tracks (the `ParentIndexNumber,IndexNumber`
     * authored-order pin, [JellyfinApiClient.getTracksByAlbum]) and search results
     * both get [emptySet].
     *
     * SCOPE-CONDITIONAL, not a single flat
     * set: root and artist-prefix query DIFFERENT Jellyfin item types
     * (`MusicArtist` vs `MusicAlbum`), and live Jellyfin master server-source
     * (`AlbumComparer.cs`/`AlbumArtistComparer.cs`) type-gates each field
     * comparer to `Audio`-descended items only — a non-`Audio` item type
     * returns empty/null from the comparer, so `OrderBy(primary).ThenBy(SortName)`
     * silently falls through to the `SortName` tie-break. See
     * [ROOT_SORTABLE_KEYS] and [ARTIST_SORTABLE_KEYS] KDoc for the per-scope
     * collapse reasoning this produces.
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId == ROOT_CONTAINER_ID -> ROOT_SORTABLE_KEYS
        containerId.startsWith(ARTIST_PREFIX) -> ARTIST_SORTABLE_KEYS
        else -> emptySet()
    }

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]) offers the
     * full native candidate set ([CLIENT_SORTABLE_KEYS]) for the containers
     * NOT already claimed by [sortCapabilities] above. An album's own track
     * listing ([ALBUM_PREFIX]) and search
     * results ([SEARCH_PREFIX]) are single-shot and fully accumulated by
     * the time a client re-sort would run, so this lane offers the full
     * native candidate set there. [ROOT_CONTAINER_ID] and [ARTIST_PREFIX]
     * stay [emptySet] here — they are ALREADY server-tier above, never
     * both. [PLAYLISTS_CONTAINER_ID] and [PLAYLIST_PREFIX] carve two
     * further exceptions out of that "full native candidate set" claim —
     * see their own paragraphs below — so this is NOT an exact complement
     * of [sortCapabilities]; it is that complement further narrowed for
     * the two playlist shapes.
     *
     * **[SEARCH_PREFIX] stays CLIENT-SORTABLE here, a per-lane wire-truth distinction from
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]/
     * [com.voxmachinaaudio.player.network.plex.PlexLibrarySource], which
     * WITHHOLD client sort on their own search containers.** [browseSearch]
     * routes through the SAME [pageItems] paging core as every other branch
     * — it accumulates to [JellyfinItemsPage.totalRecordCount], not a fixed
     * relevance-bounded window with no total signal. By the time this
     * lane's own completeness gate admits a client re-sort at all
     * (`isComplete && !hasPartialResults`), the accumulated Jellyfin search
     * result genuinely IS every match, so client-sorting it is honest —
     * unlike Subsonic's `search3.view`/Plex's `/hubs/search`, which return a
     * top-N window with no way to know whether more matches exist beyond it.
     *
     * **[PLAYLISTS_CONTAINER_ID]
     * offers only [PLAYLISTS_INDEX_SORTABLE_KEYS] ([BrowseSort.TITLE] +
     * [BrowseSort.RECENT]): playlist rows carry no artist/album/album-artist
     * axis at all (a playlist is a list of tracks, not a music-catalog
     * entity), mirroring both sibling lanes' own [PLAYLISTS_CONTAINER_ID]
     * posture. [BrowseSort.RECENT] IS offered here — unlike the sibling
     * lanes' own withholding of it at this same container — because
     * `getPlaylists`'s own `Fields=...,DateCreated` request genuinely
     * populates `JellyfinItem.dateCreated` for Playlist-typed rows, the
     * SAME opt-in field `getTracksByAlbum` already relies on for track
     * rows.**
     *
     * **[PLAYLIST_PREFIX] (one playlist's own tracks) is WITHHELD entirely ([emptySet]): a playlist's authored order IS
     * its meaning; a client re-sort would erase it. The chip hides because
     * both tiers are empty (`NetworkBrowseSort.shouldShowSortChip` union
     * rule).**
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId == ROOT_CONTAINER_ID || containerId.startsWith(ARTIST_PREFIX) -> emptySet()
        // Playlist rows carry no
        // artist/album/album-artist axis (a playlist is a list of tracks,
        // not a music-catalog entity); TITLE only, mirroring
        // com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource's
        // own PLAYLISTS_CONTAINER_ID posture. RECENT is offered here
        // (unlike Subsonic's own withholding) because getPlaylists's own
        // Fields=...,DateCreated request genuinely populates JellyfinItem.dateCreated
        // for Playlist-typed rows -- the SAME opt-in field getTracksByAlbum
        // already relies on for track rows.
        containerId == PLAYLISTS_CONTAINER_ID -> PLAYLISTS_INDEX_SORTABLE_KEYS
        // WITHHELD: a playlist's authored order IS
        // its meaning; a client re-sort would erase it. The chip hides
        // because both tiers are empty (NetworkBrowseSort.shouldShowSortChip
        // union rule).
        containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        else -> CLIENT_SORTABLE_KEYS
    }

    /**
     * Jellyfin's `/Items` endpoint honors `searchTerm=` universally (this
     * class's own [browseSearch] branch already consumes it).
     */
    public override fun supportsSearch(): Boolean = true

    /**
     * `/Items?IncludeItemTypes=Playlist`/
     * `/Playlists/{id}/Items` are baseline `/Items`-family endpoints this
     * class already speaks for every other browse branch -- mirrors
     * [supportsSearch]'s own unconditional-`true` posture, no live capability
     * probe needed.
     */
    public override fun supportsPlaylists(): Boolean = true

    /** See [LibrarySource.searchContainerId] — this lane's own [SEARCH_PREFIX]. */
    public override fun searchContainerId(query: String): String = "$SEARCH_PREFIX$query"

    /** See [LibrarySource.isSearchContainer] — this lane's own [SEARCH_PREFIX]. */
    public override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith(SEARCH_PREFIX)

    // isPlaylistsContainer is not overridden. [PLAYLISTS_CONTAINER_ID] is the literal `"playlists"`, so this
    // lane inherits [LibrarySource.isPlaylistsContainer]'s default
    // (`containerId == "playlists"`) unchanged.

    public companion object {
        /** Root containerId — the artist index. Mirrors DLNA's/Subsonic's `"0"`
         *  root convention. */
        public const val ROOT_CONTAINER_ID: String = "0"

        internal const val ARTIST_PREFIX: String = "artist:"
        internal const val ALBUM_PREFIX: String = "album:"

        /** Sentinel containerId for the server-playlists index
         * entry point. */
        public const val PLAYLISTS_CONTAINER_ID: String = "playlists"

        /** containerId prefix for one playlist's own track listing. Round-trip discipline
         * mirrors
         *  [ARTIST_PREFIX]/[ALBUM_PREFIX]. */
        internal const val PLAYLIST_PREFIX: String = "playlist:"

        /** The synthetic root-folder row.
         * See [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
         * own `PLAYLISTS_FOLDER` KDoc for the shared shape discipline. */
        private val PLAYLISTS_FOLDER = NetworkContainer(id = PLAYLISTS_CONTAINER_ID, title = "Server Playlists", childCount = null)

        /** containerId prefix for the search entry point. The
         *  remainder of the containerId after this prefix is the literal
         *  search query string, round-tripped exactly as
         *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
         *  `artist:`/`album:` prefixes round-trip their ids. */
        public const val SEARCH_PREFIX: String = "search:"

        /** Pagination safety cap — mirrors
         *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.MAX_ALBUM_PAGE_ITERATIONS]. */
        internal const val MAX_PAGE_ITERATIONS: Int = 500

        /**
         * Dossier `endpointClass` row constant for the Jellyfin stream
         * endpoint's Range-support witness. **Named here, not yet wired to a live
         * [com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao.recordWitness]
         * call** — no lane's actual streaming call site (this one included,
         * nor [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s)
         * consults or writes the dossier's `rangeSupported` column today; that
         * observation-point wiring does not exist anywhere in the codebase yet
         * to mirror, and standing one up from scratch for this lane alone
         * would be a new construction.
         * Range support is instead detected LIVE, per
         * session, by [com.voxmachinaaudio.player.network.stream.NetworkInputStream.seek]'s
         * own 206-vs-200 adjudication — exactly as it is for every lane today.
         * Open item: wiring [ServerEndpointDossierDao.recordWitness]
         * calls at [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s
         * seek-adjudication points, for whichever lane is live, is not yet done.
         */
        public const val ENDPOINT_CLASS_STREAM: String = "jellyfin-stream"

        private const val TAG = "JellyfinLibrarySource"

        /**
         * [BrowseSort] subset [sortCapabilities] offers at [ROOT_CONTAINER_ID]
         * (the artist index, queries `MusicArtist` items):
         * **ALBUM and ALBUM_ARTIST are EXCLUDED here**,
         * not merely tightened. Jellyfin's live master server-source
         * `AlbumComparer`/`AlbumArtistComparer` are type-gated to `Audio`-
         * descended items; a `MusicArtist` item is neither, so both
         * comparers return empty/null and `OrderBy(...).ThenBy(SortName)`
         * silently collapses to the `SortName` tie-break — i.e. ALBUM and
         * ALBUM_ARTIST would be indistinguishable from TITLE at THIS scope,
         * a faked capability the server cannot actually honor. ARTIST is
         * excluded for the pre-existing reason (maps to the identical
         * `AlbumArtist,SortName` value ALBUM_ARTIST does — moot here since
         * ALBUM_ARTIST itself collapses). Honest distinct set: TITLE + RECENT.
         */
        private val ROOT_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] subset [sortCapabilities] offers for an
         * [ARTIST_PREFIX]-scoped container (one artist's album listing,
         * queries `MusicAlbum` items).
         * ALBUM is EXCLUDED for the same `Audio`-type-gating reason as
         * [ROOT_SORTABLE_KEYS] (`AlbumComparer` returns empty/null for a
         * non-`Audio` `MusicAlbum` item, collapsing to the `SortName`
         * tie-break — identical to TITLE at this scope). ALBUM_ARTIST is
         * genuinely DISTINCT here: `MusicAlbum` implements `IHasAlbumArtist`,
         * so `AlbumArtistComparer` resolves a real, non-empty value at this
         * scope (unlike at [ROOT_CONTAINER_ID]'s `MusicArtist` scope). ARTIST
         * remains excluded — it maps to the identical `AlbumArtist,SortName`
         * value ALBUM_ARTIST does at this scope (no per-track guest-performer
         * axis distinct from the album-credited artist). Honest distinct
         * set: TITLE + ALBUM_ARTIST + RECENT.
         */
        private val ARTIST_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers for an
         * album's own track listing ([ALBUM_PREFIX]) and search results
         * ([SEARCH_PREFIX]). The full
         * native candidate: this lane's [NetworkTrack]/[NetworkContainer]
         * instances genuinely carry every field this set names (subject to
         * the caller's own actual-data prune — see
         * [LibrarySource.clientSortCapabilities]'s own KDoc).
         */
        private val CLIENT_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /** [BrowseSort] candidate set [clientSortCapabilities] offers for
         * [PLAYLISTS_CONTAINER_ID]:
         *  TITLE + RECENT (this lane genuinely populates `DateCreated` on
         *  Playlist-typed rows via the same `Fields=` opt-in every other
         *  branch already uses -- see [clientSortCapabilities]'s own KDoc). */
        private val PLAYLISTS_INDEX_SORTABLE_KEYS: Set<BrowseSort> = setOf(BrowseSort.TITLE, BrowseSort.RECENT)
    }
}

/**
 * Decorates the [BrowsePageResult] emissions passing through it, prepending
 * [folder] to the FIRST [BrowsePageResult.Page] it sees (never a later one:
 * one folder, not a per-page repeat) and folding +1 onto
 * [BrowsePageResult.Completed.totalContainers] once that has happened.
 * [pageItems] itself is never modified to know about this folder — see that
 * method's own KDoc "this method carries no knowledge of the synthetic...
 * folder" — this class is [JellyfinLibrarySource.browseArtistIndex]'s own
 * sole way to decorate emissions from OUTSIDE the shared paging core, by
 * collecting `pageItems` through this instance as its [FlowCollector]
 * receiver rather than the ambient one.
 *
 * **[BrowsePageResult.PartialWithError] is ALSO decorated.**
 * creep.** [com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel]'s
 * own `PartialWithError` arm REPLACES the accumulated container list with
 * that result's own `containers` field rather than appending to it (see that
 * class's `collect` loop) — undecorated, a mid-sweep pagination-cap or
 * shape-drift fault occurring AFTER a successfully-decorated first page
 * would silently erase the already-shown "Server Playlists" folder from the
 * UI the moment the partial-error state lands. [BrowsePageResult.Error] is
 * left untouched: it is reachable only when NO page has yet succeeded (see
 * [pageItems]'s own accumulated-vs-empty fork), i.e. always before
 * [folderEmitted] could ever be `true` — no folder was ever shown, so none
 * needs preserving.
 */
private class FirstPageFolderDecorator(
    private val downstream: FlowCollector<BrowsePageResult>,
    private val folder: NetworkContainer,
) : FlowCollector<BrowsePageResult> {
    private var folderEmitted = false

    override suspend fun emit(value: BrowsePageResult) {
        val decorated = when (value) {
            is BrowsePageResult.Page -> if (!folderEmitted) {
                folderEmitted = true
                value.copy(containers = listOf(folder) + value.containers)
            } else {
                value
            }
            is BrowsePageResult.Completed -> if (folderEmitted) {
                value.copy(totalContainers = value.totalContainers + 1)
            } else {
                value
            }
            is BrowsePageResult.PartialWithError -> if (folderEmitted) {
                value.copy(containers = listOf(folder) + value.containers)
            } else {
                value
            }
            is BrowsePageResult.Error -> value
        }
        downstream.emit(decorated)
    }
}

/**
 * Maps [BrowseSort] onto Jellyfin's `SortBy`/`SortOrder` `/Items` query
 * params. Returns `(sortBy, sortOrder)`,
 * both nullable: [BrowseSort.ServerDefault] returns `(null, null)` — omitting
 * BOTH params, reproducing exactly what [JellyfinLibrarySource.browseArtistIndex]/
 * [JellyfinLibrarySource.browseArtistAlbums] sent with no sort parameters
 * (see [BrowseSort] class KDoc): Jellyfin's own server-side
 * default (`SortName`) then governs, unchanged. [BrowseSort.TITLE] pins that
 * same `SortName` value explicitly. [BrowseSort.ARTIST]/[BrowseSort.ALBUM_ARTIST]
 * both map to `"AlbumArtist,SortName"` — this class's own artist/album
 * listings have no per-track guest-performer axis to distinguish them by
 * (mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own single-artist-axis posture at this scope). [BrowseSort.RECENT] maps to
 * `"DateCreated"` descending — Jellyfin's own newest-first vocabulary.
 * **Never applied to [JellyfinApiClient.getTracksByAlbum]** — that method's
 * own `ParentIndexNumber,IndexNumber` pin is untouched.
 */
private fun BrowseSort.toJellyfinSort(): Pair<String?, String?> = when (this) {
    BrowseSort.ServerDefault -> null to null
    BrowseSort.TITLE -> "SortName" to null
    BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST -> "AlbumArtist,SortName" to null
    BrowseSort.ALBUM -> "Album,SortName" to null
    BrowseSort.RECENT -> "DateCreated" to "Descending"
}

/** Adapts a [JellyfinItem] (`MusicArtist`) into a lane-neutral [NetworkContainer]. */
private fun JellyfinItem.toContainer(): NetworkContainer =
    NetworkContainer(id = "${JellyfinLibrarySource.ARTIST_PREFIX}$id", title = name ?: "", childCount = childCount)

/**
 * Adapts a [JellyfinItem] (`Audio`) into a lane-neutral [NetworkTrack] — the
 * ONLY mapping site from [JellyfinItem] to [NetworkTrack] in this file. See
 * [JellyfinLibrarySource] class KDoc "Advertised.SourceFile" and
 * "id/uri — the sole NetworkTrack mapping site for this lane".
 */
private fun JellyfinItem.toNetworkTrack(serverId: String, client: JellyfinApiClient): NetworkTrack {
    val mediaSource = primaryMediaSource
    val audioStream = mediaSource?.primaryAudioStream
    return NetworkTrack(
        serverId = serverId,
        id = id,
        uri = client.buildStreamUrl(id, mediaSourceId = mediaSource?.id),
        title = name ?: "",
        artist = artists.firstOrNull() ?: albumArtist,
        album = album,
        albumArtUri = if (hasImageTag) client.buildImageUrl(id) else null,
        durationMs = runTimeTicks?.let { it / 10_000L },
        advertised = Advertised.SourceFile(
            suffix = mediaSource?.container?.lowercase(),
            contentType = null,
            transcodedContentType = null,
            transcodedSuffix = null,
            bitDepth = audioStream?.bitDepth,
            samplingRate = audioStream?.sampleRate,
        ),
        mbid = musicBrainzTrackId,
        // albumArtist is exposed DISTINCTLY here; `artist` still falls back to
        // albumArtist.
        // dateAddedEpochMs normalizes the DateCreated ISO-8601 string (
        // requested via Fields=) through the shared null-tolerant parser.
        albumArtist = albumArtist,
        dateAddedEpochMs = parseIso8601ToEpochMs(dateCreated),
    )
}

/**
 * Adapts a [JellyfinItem] (`MusicAlbum`) into a lane-neutral [NetworkContainer].
 * A separate function from [JellyfinItem.toContainer] (artist rows) even
 * though the mapping is structurally identical, mirroring
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own separate `SubsonicArtistRef.toContainer`/`SubsonicAlbumRef.toContainer`
 * — the ONE call site per originating shape keeps a future divergence (e.g.
 * an album-only field this class starts surfacing) from silently touching
 * the artist row shape too.
 *
 * [dateCreated] threads onto
 * [NetworkContainer.dateAddedEpochMs] via [JellyfinApiClient.getAlbumsByArtist]'s
 * `Fields=DateCreated` request. [albumArtist] threads onto
 * [NetworkContainer.albumArtist] too, but needs no `Fields=` opt-in — it is
 * a default-returned `BaseItemDto` property for music items, not a gated
 * one (same as [toNetworkTrack] above already relies on for `Audio` rows;
 * `AlbumArtist` is not a member of Jellyfin's `ItemFields` enum at all).
 */
private fun JellyfinItem.toAlbumContainer(): NetworkContainer =
    NetworkContainer(
        id = "${JellyfinLibrarySource.ALBUM_PREFIX}$id",
        title = name ?: "",
        childCount = childCount,
        albumArtist = albumArtist,
        dateAddedEpochMs = parseIso8601ToEpochMs(dateCreated),
    )

/**
 * Adapts a [JellyfinItem] (`Playlist`) into a lane-neutral [NetworkContainer]
 * A separate function from
 * [toContainer]/[toAlbumContainer] for the same one-call-site-per-originating-
 * shape reason those two are already split (see [toAlbumContainer]'s own
 * KDoc). [childCount] threads [JellyfinItem.childCount] as the playlist's
 * song count where the wire carries it.
 */
private fun JellyfinItem.toPlaylistContainer(): NetworkContainer =
    NetworkContainer(
        id = "${JellyfinLibrarySource.PLAYLIST_PREFIX}$id",
        title = name ?: "",
        childCount = childCount,
        dateAddedEpochMs = parseIso8601ToEpochMs(dateCreated),
    )
