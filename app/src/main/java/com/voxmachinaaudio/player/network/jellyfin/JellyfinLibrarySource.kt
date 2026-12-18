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
import com.voxmachinaaudio.player.common.foldForIdentity
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.library.serverPathBasename
import com.voxmachinaaudio.player.network.library.serverPathDirectories
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.FirstPageFolderDecorator
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.parseIso8601ToEpochMs
import com.voxmachinaaudio.player.network.library.stampNetworkTracks
import com.voxmachinaaudio.player.network.library.witnessStampOf
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.Collator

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
 *   both siblings' DLNA-derived root convention): the Albums view, every album of the library
 *   (`IncludeItemTypes=MusicAlbum&Recursive=true`), server-sorted.
 * - [ALBUM_ARTISTS_CONTAINER_ID] / [ARTISTS_CONTAINER_ID]: the Album Artists view (`/Artists/AlbumArtists`)
 *   and the Artists view (`/Artists`, performers included), paged via [JellyfinApiClient.getArtists].
 * - [TRACKS_CONTAINER_ID]: the Tracks view, every `Audio` item of the library, gathered whole.
 * - `"$ARTIST_PREFIX<id>"` / `"$PERFORMER_PREFIX<id>"`: one artist's page, the albums credited to the
 *   artist (`AlbumArtistIds`) or the albums the artist appears on (`ArtistIds`), then the tracks
 *   under the same filter, in one flow with one terminal ([browseArtistPage]).
 * - `"$ALBUM_PREFIX<id>"`: **resolve tracks via [JellyfinApiClient.getTracksByAlbum]**
 *   (`Fields=MediaSources`, the browse-time source-truth fetch).
 * - `"$SEARCH_PREFIX<tag><query>"`: search results for the held view. The tag ([SEARCH_TAG_SONGS],
 *   [SEARCH_TAG_ARTISTS], [SEARCH_TAG_ALBUM_ARTISTS], [SEARCH_TAG_ALBUMS]) names what is searched
 *   (`/Items?searchTerm=...&IncludeItemTypes=Audio|MusicAlbum&Recursive=true`, the mandatory
 *   `Recursive=true`, jellyfin#11276, or `/Artists[/AlbumArtists]?searchTerm=...`).
 * - [FOLDERS_CONTAINER_ID] (`"folders"`): the Folders view, the physical tree (see [browseFoldersRoot]):
 *   the contents of the one music library, or one `"$FOLDER_PREFIX<id>"` row per music library when the
 *   user has several.
 * - `"$FOLDER_PREFIX<id>"`: one library's or folder's direct children (see [browseFolderListing]), folder rows
 *   opening further `"$FOLDER_PREFIX<id>"` listings and `Audio` rows as tracks. Its whole subtree's tracks are
 *   one ancestor-scoped sweep ([folderTreeTracks]).
 * - [PLAYLISTS_CONTAINER_ID] (`"playlists"`):
 *   the server-playlists index, paged via [JellyfinApiClient.getPlaylists]
 *   (`IncludeItemTypes=Playlist&Recursive=true`). Reached from a synthetic
 *   `NetworkContainer` prepended ahead of the first page of every view root (see
 *   [FirstPageFolderDecorator]'s own KDoc, and [withPlaylistsFolder] for why the prepend lives at
 *   the root call sites rather than inside the shared [sweepItems] core).
 * - `"$PLAYLIST_PREFIX<id>"`: that playlist's tracks, paged via
 *   [JellyfinApiClient.getPlaylistItems] (`/Playlists/{id}/Items`), in
 *   SERVER ENTRY ORDER.
 *
 * **Paging termination.** Every
 * branch below pages with a client-side clamp ([JellyfinApiClient.clampItemsPageSize],
 * the same outbound-ceiling shape as
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient.clampAlbumListSize])
 * and terminates on EITHER the RAW fetched-row count reaching
 * [JellyfinItemsPage.totalRecordCount] when the server declares one, OR a
 * truly EMPTY raw page. A short page alone does NOT terminate: a server may cap a response
 * below the client's ask without that being its last page (Plex and Infuse field evidence).
 * There is no iteration cap: a sweep ends on its total, an empty page, or one of the
 * named stops below, each a [BrowsePageResult.PartialWithError] (or an [BrowsePageResult.Error]
 * when nothing was gathered), never a [BrowsePageResult.Completed]:
 * - **No progress:** a page whose items were all seen already (a server that ignores `startIndex`
 *   and re-serves a page) stops the sweep before that page is emitted. A playlist's tracks are
 *   exempt from the seen-id test, since a playlist may hold one track twice; they stop when the
 *   `StartIndex` the server echoed differs from the one requested, and, when the server echoed
 *   nothing or declared no total, on a page identical to the one before.
 * - **Short of the total:** the distinct items gathered, with the rows the playlist path filters out,
 *   fall short of the declared total (the server's order shifted under the sweep, or it ended
 *   early); [BROWSE_STOPPED_ITEMS_CAUSE].
 *
 * Items are de-duplicated by id before a page is emitted. **Cursor advances by raw rows.**
 * `totalRecordCount` is the server's raw, mixed-type-inclusive count (it counts
 * every row the server considered, not just the ones this class kept after
 * [validateShape]/[toContainer]/[toTrack] filtering — see
 * [JellyfinApiClient.getPlaylistItems]'s own KDoc on `rawItemCount`). [sweepItems] therefore tracks
 * a separate raw counter (`fetchedRaw`, summing [JellyfinItemsPage.rawItemCount] every page) for
 * BOTH the termination check and the `startIndex` cursor advance; the emitted
 * [BrowsePageResult.Completed.totalTracks] stays the FILTERED count actually
 * delivered to the caller — the listener is told what they got, not what the
 * server counted.
 *
 * **One terminal per flow.** [sweepItems] never emits a [BrowsePageResult.Completed]; it returns
 * whether it ended cleanly. A flow of several sweeps (an artist's albums, then its tracks) shares
 * one [Gathered] across them, so every stop carries all rows gathered so far, a stop in an
 * earlier sweep ends the flow with no later sweep, and the one [BrowsePageResult.Completed] is
 * emitted by the caller after the last.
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
     *  contract. Stamped for every `Audio` row [sweepItems] keeps: the tracks root, an artist's tracks,
     *  an album's and a playlist's tracks, a song search, and the `Audio` rows of a folder listing
     *  or of a folder's subtree. */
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
            containerId == ROOT_CONTAINER_ID ->
                with(withPlaylistsFolder()) { browseAlbumsRoot(credential, headers, requestedPageSize, sort) }
            containerId == ALBUM_ARTISTS_CONTAINER_ID ->
                with(withPlaylistsFolder()) { browseArtistsRoot(credential, headers, requestedPageSize, albumArtistsOnly = true) }
            containerId == ARTISTS_CONTAINER_ID ->
                with(withPlaylistsFolder()) { browseArtistsRoot(credential, headers, requestedPageSize, albumArtistsOnly = false) }
            containerId == TRACKS_CONTAINER_ID ->
                with(withPlaylistsFolder()) { browseTracksRoot(credential, headers, requestedPageSize) }
            containerId.startsWith(ARTIST_PREFIX) ->
                browseArtistPage(credential, headers, containerId.removePrefix(ARTIST_PREFIX), requestedPageSize, asPerformer = false)
            containerId.startsWith(PERFORMER_PREFIX) ->
                browseArtistPage(credential, headers, containerId.removePrefix(PERFORMER_PREFIX), requestedPageSize, asPerformer = true)
            containerId.startsWith(ALBUM_PREFIX) ->
                browseAlbumTracks(credential, headers, containerId.removePrefix(ALBUM_PREFIX), requestedPageSize)
            containerId.startsWith(SEARCH_PREFIX) && searchKindOf(containerId.removePrefix(SEARCH_PREFIX)) != null -> {
                val (kind, query) = searchKindOf(containerId.removePrefix(SEARCH_PREFIX))!!
                browseSearch(credential, headers, kind, query, requestedPageSize)
            }
            containerId == FOLDERS_CONTAINER_ID ->
                with(withPlaylistsFolder()) { browseFoldersRoot(credential, headers, requestedPageSize) }
            containerId.startsWith(FOLDER_PREFIX) ->
                browseFolderListing(credential, headers, containerId.removePrefix(FOLDER_PREFIX), requestedPageSize)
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
     * This collector, decorated so the "Server Playlists" folder leads the first page of a
     * view root when this lane supports playlists (see [FirstPageFolderDecorator]); the receiver
     * itself when it does not. **The synthetic folder prepend lives at the root call sites, not
     * inside [sweepItems]:** the shared paging core has no reason to know about a root-only
     * concern, and decorating from OUTSIDE it means its termination math never sees, builds or
     * counts the folder. The folder leads whichever page arrives first, on every [BrowseSort].
     */
    private fun FlowCollector<BrowsePageResult>.withPlaylistsFolder(): FlowCollector<BrowsePageResult> =
        if (supportsPlaylists()) FirstPageFolderDecorator(this, PLAYLISTS_FOLDER) else this

    /** The Albums view (root): every album of the library, server-sorted by [sort]. */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumsRoot(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val (sortBy, sortOrder) = sort.toJellyfinSort()
        pageItems(
            credential = credential,
            expectedType = "MusicAlbum",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getAlbums(headers, startIndex, limit, sortBy = sortBy, sortOrder = sortOrder) },
            toContainer = { it.toAlbumContainer() },
        )
    }

    /**
     * The Album Artists view ([albumArtistsOnly]: each row opens that artist's page, `artist:`) or
     * the Artists view (every credited artist, performers included: each row opens a `performer:` page).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistsRoot(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
        albumArtistsOnly: Boolean,
    ) {
        pageItems(
            credential = credential,
            expectedType = "MusicArtist",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getArtists(headers, startIndex, limit, albumArtistsOnly) },
            toContainer = { if (albumArtistsOnly) it.toContainer() else it.toPerformerContainer() },
        )
    }

    /** The Tracks view: every track of the library, gathered whole (the screen orders it, see [gatheredSort]). */
    private suspend fun FlowCollector<BrowsePageResult>.browseTracksRoot(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Audio",
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit -> client.getTracks(headers, startIndex, limit) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
    }

    /**
     * One artist's page: the albums first ([JellyfinApiClient.getAlbums]), then the tracks
     * ([JellyfinApiClient.getTracks]), both under the artist's `AlbumArtistIds` filter, or under
     * `ArtistIds` when [asPerformer]. The two sweeps share one [Gathered] and end in one
     * [BrowsePageResult.Completed]: a stop in either carries every row gathered so far, and one in
     * the albums sweep ends the page with no tracks sweep.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistPage(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        artistId: String,
        requestedPageSize: Int,
        asPerformer: Boolean,
    ) {
        val gathered = Gathered()
        val pageSize = JellyfinApiClient.clampItemsPageSize(requestedPageSize)
        val albumsEnded = sweepItems(
            credential = credential,
            gathered = gathered,
            expectedType = "MusicAlbum",
            pageSize = pageSize,
            fetch = { startIndex, limit -> client.getAlbums(headers, startIndex, limit, artistId, asPerformer) },
            toContainer = { it.toAlbumContainer() },
        )
        if (albumsEnded != true) return
        val tracksEnded = sweepItems(
            credential = credential,
            gathered = gathered,
            expectedType = "Audio",
            pageSize = pageSize,
            fetch = { startIndex, limit -> client.getTracks(headers, startIndex, limit, artistId, asPerformer) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
        if (tracksEnded == true) emit(gathered.completed())
    }

    /** One album's tracks, paged via [JellyfinApiClient.getTracksByAlbum]. */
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

    /** What a search id asks for, read from its tag. */
    private enum class SearchKind { SONGS, ARTISTS, ALBUM_ARTISTS, ALBUMS }

    /** Splits the text after [SEARCH_PREFIX] into its kind and query; null when it carries no known tag. */
    private fun searchKindOf(remainder: String): Pair<SearchKind, String>? = when {
        remainder.startsWith(SEARCH_TAG_SONGS) -> SearchKind.SONGS to remainder.removePrefix(SEARCH_TAG_SONGS)
        remainder.startsWith(SEARCH_TAG_ARTISTS) -> SearchKind.ARTISTS to remainder.removePrefix(SEARCH_TAG_ARTISTS)
        remainder.startsWith(SEARCH_TAG_ALBUM_ARTISTS) ->
            SearchKind.ALBUM_ARTISTS to remainder.removePrefix(SEARCH_TAG_ALBUM_ARTISTS)
        remainder.startsWith(SEARCH_TAG_ALBUMS) -> SearchKind.ALBUMS to remainder.removePrefix(SEARCH_TAG_ALBUMS)
        else -> null
    }

    /**
     * Search results of one [kind], every match paged in. Artists and album artists page the
     * artist listings with the term ([JellyfinApiClient.getArtists]), whose total is the true count of
     * matches. Songs and albums are asked of the server only while its answer is whole: one lean
     * request ([JellyfinApiClient.searchTotal]) at `StartIndex` three times [SEARCH_WINDOW] reports the
     * total, and when that is under three times [SEARCH_WINDOW] the matches are paged from `/Items`
     * at [SEARCH_WINDOW] rows a request. A larger total means the server may have cut its answer, so the
     * view's own listing is paged at the normal size ([JellyfinApiClient.getTracks] or
     * [JellyfinApiClient.getAlbums]) and the rows whose title holds the query are kept ([titleMatches]),
     * each page emitting its matches as it arrives. The server path trusts the probe's total only
     * while every page agrees with it: a page declaring another total ends the search partial, and a
     * first page shorter than the window shows the server did not honour the `Limit`, so the view's own
     * listing is paged instead, with nothing emitted from the short page.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseSearch(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        kind: SearchKind,
        query: String,
        requestedPageSize: Int,
    ) {
        when (kind) {
            SearchKind.ARTISTS, SearchKind.ALBUM_ARTISTS -> {
                val albumArtistsOnly = kind == SearchKind.ALBUM_ARTISTS
                pageItems(
                    credential = credential,
                    expectedType = "MusicArtist",
                    requestedPageSize = requestedPageSize,
                    fetch = { startIndex, limit -> client.getArtists(headers, startIndex, limit, albumArtistsOnly, query) },
                    toContainer = { if (albumArtistsOnly) it.toContainer() else it.toPerformerContainer() },
                )
            }
            SearchKind.SONGS, SearchKind.ALBUMS -> {
                val songs = kind == SearchKind.SONGS
                val itemType = if (songs) "Audio" else "MusicAlbum"
                val total = try {
                    withTransferWork { client.searchTotal(headers, query, itemType, SEARCH_WINDOW) }
                } catch (e: Exception) {
                    if (e !is JellyfinApiException && e !is IOException) throw e
                    emit(mapFailureToBrowsePageResult(e, credential, Gathered()))
                    return
                }
                val gathered = Gathered()
                val toContainer: (JellyfinItem) -> NetworkContainer? = { if (songs) null else it.toAlbumContainer() }
                val toTrack: (JellyfinItem) -> NetworkTrack? = { if (songs) it.toNetworkTrack(serverId, client) else null }
                val serverEnded = if (total != null && total < JellyfinApiClient.SEARCH_SLICE_FACTOR * SEARCH_WINDOW) {
                    sweepItems(
                        credential = credential,
                        gathered = gathered,
                        expectedType = itemType,
                        pageSize = SEARCH_WINDOW,
                        expectedTotal = total,
                        fetch = { startIndex, limit -> client.searchItems(headers, query, itemType, startIndex, limit) },
                        toContainer = toContainer,
                        toTrack = toTrack,
                    )
                } else {
                    null
                }
                val ended = serverEnded ?: run {
                    val folded = query.foldForIdentity()
                    sweepItems(
                        credential = credential,
                        gathered = gathered,
                        expectedType = itemType,
                        pageSize = JellyfinApiClient.clampItemsPageSize(requestedPageSize),
                        accept = { titleMatches(it.name, folded) },
                        fetch = { startIndex, limit ->
                            if (songs) client.getTracks(headers, startIndex, limit) else client.getAlbums(headers, startIndex, limit)
                        },
                        toContainer = toContainer,
                        toTrack = toTrack,
                    )
                }
                if (ended == true) emit(gathered.completed())
            }
        }
    }

    /**
     * The Folders root (`"folders"`). One music library lists that library's own contents (see
     * [browseFolderListing]); several list one `"$FOLDER_PREFIX<id>"` row per music library, each opening
     * that library's contents. A music library is a `/UserViews` row whose `CollectionType` is `"music"`.
     * No music library completes empty.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFoldersRoot(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        val views = try {
            withTransferWork { client.getUserViews(headers) }
        } catch (e: Exception) {
            if (e !is JellyfinApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, Gathered()))
            return
        }
        val libraries = views.items.filter { it.collectionType == "music" }.distinctBy { it.id }
        if (libraries.size == 1) {
            browseFolderListing(credential, headers, libraries.first().id, requestedPageSize)
            return
        }
        val containers = libraries.map { it.toFolderContainer() }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One library's or folder's direct children, paged ([JellyfinApiClient.getFolderItems]). A page
     * mixes types and each row is decoded by its own: an `Audio` row is a track, any other row
     * ([FOLDER_LISTING_TYPES], the shape the request declared) a folder container opening its own
     * listing.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFolderListing(
        credential: JellyfinCredentialProvider,
        headers: Map<String, String>,
        parentId: String,
        requestedPageSize: Int,
    ) {
        pageItems(
            credential = credential,
            expectedType = "Audio",
            alsoExpected = FOLDER_LISTING_TYPES,
            requestedPageSize = requestedPageSize,
            fetch = { startIndex, limit ->
                client.getFolderItems(headers, parentId, FOLDER_LISTING_ITEM_TYPES, startIndex, limit)
            },
            toContainer = { if (it.type != "Audio") it.toFolderContainer() else null },
            toTrack = { if (it.type == "Audio") it.toNetworkTrack(serverId, client) else null },
        )
    }

    /**
     * Playlist index (`"playlists"`).
     * Paged via [JellyfinApiClient.getPlaylists], routed through the SAME
     * [pageItems] core every other branch uses.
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
     * same witness key). A playlist may hold one track twice, so its sweep does not
     * de-duplicate by id.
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
            dedupe = false,
            fetch = { startIndex, limit -> client.getPlaylistItems(headers, playlistId, startIndex, limit) },
            toTrack = { it.toNetworkTrack(serverId, client) },
        )
    }

    /** The rows gathered across the sweeps of one browse flow (see [sweepItems]). */
    private class Gathered {
        val tracks = mutableListOf<NetworkTrack>()
        val containers = mutableListOf<NetworkContainer>()

        fun completed(): BrowsePageResult.Completed =
            BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = containers.size)
    }

    /** A flow of one sweep: [sweepItems], then the one [BrowsePageResult.Completed] when it ended cleanly. */
    private suspend fun FlowCollector<BrowsePageResult>.pageItems(
        credential: JellyfinCredentialProvider,
        expectedType: String,
        requestedPageSize: Int,
        dedupe: Boolean = true,
        alsoExpected: Set<String> = emptySet(),
        fetch: suspend (startIndex: Int, limit: Int) -> JellyfinItemsPage,
        toContainer: (JellyfinItem) -> NetworkContainer? = { null },
        toTrack: (JellyfinItem) -> NetworkTrack? = { null },
    ) {
        val gathered = Gathered()
        val ended = sweepItems(
            credential = credential,
            gathered = gathered,
            expectedType = expectedType,
            alsoExpected = alsoExpected,
            pageSize = JellyfinApiClient.clampItemsPageSize(requestedPageSize),
            dedupe = dedupe,
            fetch = fetch,
            toContainer = toContainer,
            toTrack = toTrack,
        )
        if (ended == true) emit(gathered.completed())
    }

    /** A [BrowsePageResult.PartialWithError] holding everything [gathered], or an [BrowsePageResult.Error] when it holds nothing. */
    private fun partialOrError(gathered: Gathered, cause: String): BrowsePageResult =
        if (gathered.tracks.isNotEmpty() || gathered.containers.isNotEmpty()) {
            BrowsePageResult.PartialWithError(
                tracks = gathered.tracks.toList(),
                containers = gathered.containers.toList(),
                cause = cause,
            )
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = false, realm = null)
        }

    /**
     * Shared paging core for every branch above: one offset-loop sweep of [fetch] at [pageSize],
     * shape-validation, and termination on the declared total reached or an empty page (a short
     * page alone does not terminate: a server may legitimately return fewer rows than asked
     * without that being its last page). It adds what it gathers to [gathered] and emits each
     * page, and it NEVER emits [BrowsePageResult.Completed]: it returns `true` when it ended
     * cleanly, for the caller to emit the flow's one terminal (after a following sweep, if any),
     * and `false` after emitting its own [BrowsePageResult.PartialWithError]/[BrowsePageResult.Error]
     * carrying every row in [gathered].
     *
     * Items are de-duplicated by id across the sweep before a page is emitted (unless [dedupe] is
     * false: a playlist may hold one track twice, and a playlist made of itself repeats whole pages,
     * so a page counts as no progress when the `StartIndex` the server echoed differs from the one
     * requested (it ignored the offset); when the echo matches and the server declared a total, an
     * identical page is genuine content and the sweep goes on, and only when the server echoed nothing,
     * or echoed but declared no total (so nothing else would end the sweep), does a page whose item ids
     * match the page before it, in order, count as no progress). A non-empty page whose items were all seen ends the sweep before
     * that page is emitted. When the sweep ends and the server declared a total, the raw rows
     * gathered less those duplicates must reach it, else the end is
     * [BROWSE_STOPPED_ITEMS_CAUSE], never a completion; with no declared total the empty page ends it.
     * The first page is emitted even when it is empty, so a decorated root shows its pinned row.
     * With [accept] set, only the fresh rows it accepts are emitted, gathered and stamped; the
     * termination and total checks still count every row fetched, and a later page that keeps nothing
     * is not emitted. [alsoExpected] names further item types a mixed page may hold beside [expectedType]
     * (a folder listing); a row of any other type is shape drift. With [expectedTotal] set (a total already reported for this request), a page
     * declaring any other total ends the sweep as [BROWSE_STOPPED_ITEMS_CAUSE], and a first page with
     * fewer raw rows than the smaller of [expectedTotal] and [pageSize] returns `null` before anything
     * is emitted, for the caller to take another path.
     */
    private suspend fun FlowCollector<BrowsePageResult>.sweepItems(
        credential: JellyfinCredentialProvider,
        gathered: Gathered,
        expectedType: String,
        pageSize: Int,
        dedupe: Boolean = true,
        alsoExpected: Set<String> = emptySet(),
        accept: ((JellyfinItem) -> Boolean)? = null,
        expectedTotal: Int? = null,
        fetch: suspend (startIndex: Int, limit: Int) -> JellyfinItemsPage,
        toContainer: (JellyfinItem) -> NetworkContainer? = { null },
        toTrack: (JellyfinItem) -> NetworkTrack? = { null },
    ): Boolean? {
        var startIndex = 0
        var fetchedRaw = 0
        var duplicates = 0
        var previousRawIds: List<String>? = null
        val seenIds = HashSet<String>()
        val canon = RepeatedValueCanon()

        while (true) {
            val page = try {
                withTransferWork { fetch(startIndex, pageSize) }
            } catch (e: Exception) {
                if (e !is JellyfinApiException && e !is IOException) throw e
                emit(mapFailureToBrowsePageResult(e, credential, gathered))
                return false
            }

            if (expectedTotal != null) {
                if (startIndex == 0 && page.rawItemCount < minOf(expectedTotal, pageSize)) return null
                if (page.totalRecordCount != expectedTotal) {
                    Log.w(TAG, "sweepItems: total ${page.totalRecordCount} differs from expected $expectedTotal (server=$serverId)")
                    emit(partialOrError(gathered, BROWSE_STOPPED_ITEMS_CAUSE))
                    return false
                }
            }

            if (!validateShape(page.items, expectedType, alsoExpected)) {
                Log.w(TAG, "sweepItems: shape-validation drift (expected=$expectedType, server=$serverId)")
                emit(partialOrError(gathered, "The server returned an unexpected item shape."))
                return false
            }

            // No-progress terminal on item `Id`s (post-filter on the playlist lane: getPlaylistItems
            // strips non-Audio rows out of `page.items` and stamps only `page.rawItemCount` with the
            // pre-filter count, which this guard does not read), placed BEFORE the total arm below:
            // a short page alone does not terminate the sweep, so a server that ignores `startIndex`
            // and keeps re-serving the same items must be caught here or it loops forever. Without
            // de-duplication (a playlist) a page whose echoed `StartIndex` is not the requested one is the
            // repeat; with no echo, or with an echo but no declared total, a page whose ids equal the
            // previous page's, in order, is. Stop BEFORE emitting or accumulating the repeat; say only
            // what is known.
            val rawIds = page.items.map { it.id }
            val echoed = page.startIndex
            val noProgress = rawIds.isNotEmpty() && when {
                dedupe -> rawIds.all { it in seenIds }
                echoed != null -> echoed != startIndex || (page.totalRecordCount == null && rawIds == previousRawIds)
                else -> rawIds == previousRawIds
            }
            if (noProgress) {
                Log.w(TAG, "sweepItems: server repeated items at startIndex=$startIndex — no progress (server=$serverId)")
                emit(partialOrError(gathered, BROWSE_SAME_ITEMS_CAUSE))
                return false
            }
            previousRawIds = rawIds

            val fresh = if (dedupe) page.items.filter { seenIds.add(it.id) } else page.items
            duplicates += page.items.size - fresh.size
            val kept = if (accept == null) fresh else fresh.filter(accept)
            val pageContainers = kept.mapNotNull(toContainer)
            val pageTracks = kept.mapNotNull(toTrack).map(canon::track)
            // A filtered sweep emits a page only when it kept something (its first page always, so a
            // decorated root shows its pinned row).
            if (accept == null || kept.isNotEmpty() || startIndex == 0) {
                emit(BrowsePageResult.Page(tracks = pageTracks, containers = pageContainers))
            }
            gathered.containers.addAll(pageContainers)
            gathered.tracks.addAll(pageTracks)
            val keptTracks = kept.filter { it.type == "Audio" }
            if (keptTracks.isNotEmpty()) {
                stampWitnesses(keptTracks)
            }

            fetchedRaw += page.rawItemCount
            val total = page.totalRecordCount
            // A short page alone does not terminate (see above): only a declared total reached, or
            // a truly empty raw page.
            if ((total != null && fetchedRaw >= total) || page.rawItemCount == 0) {
                if (total != null && fetchedRaw - duplicates < total) {
                    Log.w(TAG, "sweepItems: gathered ${fetchedRaw - duplicates} of $total (server=$serverId)")
                    emit(partialOrError(gathered, BROWSE_STOPPED_ITEMS_CAUSE))
                    return false
                }
                return true
            }
            startIndex += page.rawItemCount
        }
    }

    /** Transfer-tier acquisition wrapper; see class KDoc. */
    private suspend fun <T> withTransferWork(block: suspend () -> T): T =
        browseSession?.withTransferWork(block) ?: block()

    /**
     * Witness stamp site; see [witnessDao]'s
     * own KDoc. No-op when [witnessDao] is null.
     * Stamps from the raw [JellyfinItem] page (still in scope in [sweepItems]),
     * NOT the mapped [NetworkTrack] list — the stamp's locator path ([JellyfinMediaSource.path])
     * is the whole server path, where [NetworkTrack] carries only its file name. **Duration conversion (a new conversion
     * site, do NOT reuse [JellyfinItem.toNetworkTrack]'s existing ms
     * division):** `runTimeTicks` are 100ns ticks; `durationSec =
     * ticks / 10_000_000`.
     */
    private suspend fun stampWitnesses(items: List<JellyfinItem>) {
        val dao = witnessDao ?: return
        val nowMs = System.currentTimeMillis()
        val stamps = items.map { item ->
            witnessStampOf(
                nativeId = item.id,
                artist = item.artists.firstOrNull() ?: item.albumArtist,
                album = item.album,
                title = item.name,
                trackNumber = item.indexNumber,
                durationSec = item.runTimeTicks?.let { (it / 10_000_000L).toInt() },
                mbid = item.musicBrainzTrackId,
                locatorPath = item.primaryMediaSource?.path,
            )
        }
        dao.stampNetworkTracks(serverId, ServerLane.JELLYFIN, stamps, nowMs)
    }

    /** Shape-validation guard; see class KDoc. `null`-typed items (a
     *  row Jellyfin returned with no `Type` field at all) are treated as
     *  drift too — an untyped row is not evidence the filter was honoured. */
    private fun validateShape(items: List<JellyfinItem>, expectedType: String, alsoExpected: Set<String>): Boolean =
        items.all { it.type == expectedType || it.type in alsoExpected }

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
        gathered: Gathered,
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
        return if (gathered.tracks.isNotEmpty() || gathered.containers.isNotEmpty()) {
            partialOrError(gathered, cause)
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = isAuthRequired, realm = null)
        }
    }

    /**
     * Only the Albums root ([ROOT_CONTAINER_ID], [browseAlbumsRoot]) is sorted by the server
     * ([ALBUM_SORTABLE_KEYS], threaded onto `/Items` as `SortBy`/`SortOrder`); every other id is
     * [emptySet], named here so no id falls to a default. The artist listings, the tracks root, an
     * artist's page and search results sort on the phone ([clientSortCapabilities]); an album's
     * tracks and a playlist's keep their own order; a folder listing sorts on the phone with the
     * folder sort's own choices.
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId == ROOT_CONTAINER_ID -> ALBUM_SORTABLE_KEYS
        containerId == ALBUM_ARTISTS_CONTAINER_ID ||
            containerId == ARTISTS_CONTAINER_ID ||
            containerId == TRACKS_CONTAINER_ID ||
            containerId.startsWith(ARTIST_PREFIX) ||
            containerId.startsWith(PERFORMER_PREFIX) ||
            containerId.startsWith(ALBUM_PREFIX) ||
            isFolderListing(containerId) ||
            isSearchContainer(containerId) ||
            containerId == PLAYLISTS_CONTAINER_ID ||
            containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        else -> emptySet()
    }

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]): the containers
     * [sortCapabilities] does not claim, each named here, never both tiers for one id.
     *
     * - [ROOT_CONTAINER_ID]: [emptySet], already server-tier.
     * - The two artist roots, the tracks root, an artist's page ([ARTIST_PREFIX], [PERFORMER_PREFIX])
     *   and search results ([SEARCH_PREFIX]): the full native candidate set ([CLIENT_SORTABLE_KEYS]).
     *   Each is accumulated whole before a client re-sort runs (the caller's completeness gate), and a
     *   search is paged to its true total, so a re-sort over it is honest, unlike a top-N window.
     * - [ALBUM_PREFIX]: [emptySet]. An album's tracks keep the server's disc and track order, with no sort control.
     * - A folder listing ([FOLDERS_CONTAINER_ID], [FOLDER_PREFIX]): [FOLDER_SORTABLE_KEYS], the folder sort's own
     *   choices; the caller prunes the ones its rows carry no field for.
     * - [PLAYLISTS_CONTAINER_ID]: [PLAYLISTS_INDEX_SORTABLE_KEYS] (title and recent: a playlist
     *   row carries no artist or album, and `getPlaylists` requests `DateCreated`).
     * - [PLAYLIST_PREFIX]: [emptySet]; a playlist's authored order IS its meaning, and a re-sort
     *   would erase it. The chip hides because both tiers are empty (`NetworkBrowseSort.shouldShowSortChip`
     *   union rule).
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId == ROOT_CONTAINER_ID -> emptySet()
        containerId == ALBUM_ARTISTS_CONTAINER_ID ||
            containerId == ARTISTS_CONTAINER_ID ||
            containerId == TRACKS_CONTAINER_ID ||
            containerId.startsWith(ARTIST_PREFIX) ||
            containerId.startsWith(PERFORMER_PREFIX) ||
            isSearchContainer(containerId) -> CLIENT_SORTABLE_KEYS
        isFolderListing(containerId) -> FOLDER_SORTABLE_KEYS
        containerId.startsWith(ALBUM_PREFIX) -> emptySet()
        containerId == PLAYLISTS_CONTAINER_ID -> PLAYLISTS_INDEX_SORTABLE_KEYS
        containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        else -> emptySet()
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

    private val browseViewOffers: StateFlow<Map<LibraryViewMode, ViewOffer>> = MutableStateFlow(
        mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Live(ROOT_CONTAINER_ID),
            LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live(ALBUM_ARTISTS_CONTAINER_ID),
            LibraryViewMode.ARTISTS to ViewOffer.Live(ARTISTS_CONTAINER_ID),
            LibraryViewMode.TRACKS to ViewOffer.Live(TRACKS_CONTAINER_ID),
            LibraryViewMode.FOLDERS to ViewOffer.Live(FOLDERS_CONTAINER_ID),
        ),
    )

    /**
     * Albums ([ROOT_CONTAINER_ID]), Album Artists ([ALBUM_ARTISTS_CONTAINER_ID]), Artists
     * ([ARTISTS_CONTAINER_ID]), Tracks ([TRACKS_CONTAINER_ID]) and Folders ([FOLDERS_CONTAINER_ID]) are
     * always live on this lane: each is a paged `/Items` or `/Artists` call every Jellyfin server
     * answers (Folders also reads `/UserViews`, one unpaged call, for the music libraries).
     */
    public override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = browseViewOffers

    /**
     * The artist listings list artists; the albums root, an artist's page and an album search list
     * albums; every other container is [ContainersHeader.FOLDERS].
     */
    public override fun containersHeader(containerId: String): ContainersHeader = when {
        containerId == ROOT_CONTAINER_ID -> ContainersHeader.ALBUMS
        containerId == ALBUM_ARTISTS_CONTAINER_ID || containerId == ARTISTS_CONTAINER_ID -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ARTISTS") ||
            containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUM_ARTISTS") -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUMS") -> ContainersHeader.ALBUMS
        containerId.startsWith(ARTIST_PREFIX) || containerId.startsWith(PERFORMER_PREFIX) -> ContainersHeader.ALBUMS
        else -> ContainersHeader.FOLDERS
    }

    /**
     * The tracks root, the Artists root ([ARTISTS_CONTAINER_ID]), an artist's page, and a song or
     * artist search (artists or album artists) are gathered whole, then shown in title (name)
     * order. The Album Artists root and an album search are not gathered.
     */
    public override fun gatheredSort(containerId: String): BrowseSort? =
        if (containerId == TRACKS_CONTAINER_ID || containerId == ARTISTS_CONTAINER_ID || isArtistPage(containerId) ||
            isGatheredSearch(containerId)
        ) {
            BrowseSort.TITLE
        } else {
            null
        }

    /** A song, artist or album-artist search: the searches whose results are gathered whole. */
    private fun isGatheredSearch(containerId: String): Boolean =
        isSearchContainer(containerId) && !containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUMS")

    /** An album search opens in title order, the order the Title sort gives, not the server's relevance order. */
    public override fun defaultClientSort(containerId: String): BrowseSort? =
        if (isSearchContainer(containerId) && !isGatheredSearch(containerId)) BrowseSort.TITLE else null

    /** An artist's page: an album artist's (`"artist:"`) or a performer's (`"performer:"`). */
    public override fun isArtistPage(containerId: String): Boolean =
        containerId.startsWith(ARTIST_PREFIX) || containerId.startsWith(PERFORMER_PREFIX)

    /** A folder listing: the Folders root, or one library's or folder's contents. */
    public override fun isFolderListing(containerId: String): Boolean =
        containerId == FOLDERS_CONTAINER_ID || containerId.startsWith(FOLDER_PREFIX)

    /**
     * Every track under a library or folder, at any depth: one ancestor-scoped sweep
     * ([JellyfinApiClient.getFolderTracks]) paged to completion, its `Audio` rows stamped as in every
     * track listing. The sweep returns server order, so the gathered tracks are put into walk order
     * (a folder's own files, then its subfolders by name, depth-first) from each track's server
     * path before they are returned; a track with no path follows the pathed ones in server order.
     * The screen orders the result by file name, and rows it leaves tied keep that walk order. A stop
     * midway (a fault, a repeated page, a listing that moved under the sweep) is
     * [FolderTreeResult.Failed] and returns no track. Null for the Folders root and for any other
     * container.
     */
    public override suspend fun folderTreeTracks(
        containerId: String,
        onProgress: (Int) -> Unit,
    ): FolderTreeResult? {
        if (!containerId.startsWith(FOLDER_PREFIX)) return null
        val credential = CredentialProviderRegistry.lookup(serverId) as? JellyfinCredentialProvider
            ?: return FolderTreeResult.Failed("This server's credentials are not available.")
        val headers = credential.currentHeaders()
        val parentId = containerId.removePrefix(FOLDER_PREFIX)
        val gathered = Gathered()
        val directoriesByTrackId = HashMap<String, List<String>>()
        // One instance per distinct directory name, shared by every track's segment list.
        val internedNames = HashMap<String, String>()
        var failure: String? = null
        flow<BrowsePageResult> {
            sweepItems(
                credential = credential,
                gathered = gathered,
                expectedType = "Audio",
                pageSize = JellyfinApiClient.MAX_ITEMS_PAGE_SIZE,
                fetch = { startIndex, limit -> client.getFolderTracks(headers, parentId, startIndex, limit) },
                toTrack = { item ->
                    item.primaryMediaSource?.path?.let { directoriesByTrackId[item.id] = serverPathDirectories(it).map { name -> internedNames.getOrPut(name) { name } }
                    }
                    item.toNetworkTrack(serverId, client)
                },
            )
        }.collect { result ->
            when (result) {
                is BrowsePageResult.Page -> onProgress(gathered.tracks.size + result.tracks.size)
                is BrowsePageResult.PartialWithError -> failure = result.cause
                is BrowsePageResult.Error -> failure = result.cause
                is BrowsePageResult.Completed -> Unit
            }
        }
        failure?.let { return FolderTreeResult.Failed(it) }
        return withContext(Dispatchers.Default) {
            val collator = albumCollator()
            val firstSeen = HashMap<List<String>, Int>()
            gathered.tracks.forEachIndexed { index, track ->
                val directories = directoriesByTrackId[track.id] ?: return@forEachIndexed
                for (depth in 1..directories.size) firstSeen.putIfAbsent(directories.subList(0, depth), index)
            }
            val walkOrder = Comparator<NetworkTrack> { a, b ->
                val left = directoriesByTrackId[a.id]
                val right = directoriesByTrackId[b.id]
                when {
                    left == null -> if (right == null) 0 else 1
                    right == null -> -1
                    else -> compareWalk(left, right, collator, firstSeen)
                }
            }
            FolderTreeResult.Tracks(gathered.tracks.sortedWith(walkOrder))
        }
    }

    /**
     * Walk order of two directory paths: at the first segment that differs, the name that collates
     * first (names that collate equal go by where [firstSeen] first met each folder); a directory
     * that is a prefix of the other (its own files) comes before it.
     */
    private fun compareWalk(
        left: List<String>,
        right: List<String>,
        collator: Collator,
        firstSeen: Map<List<String>, Int>,
    ): Int {
        for (i in 0 until minOf(left.size, right.size)) {
            if (left[i] == right[i]) continue
            val byName = collator.compare(left[i], right[i])
            if (byName != 0) return byName
            // Names that collate equal but differ (case twins): each folder stays whole, in the order the server listed it.
            return firstSeen.getValue(left.subList(0, i + 1)).compareTo(firstSeen.getValue(right.subList(0, i + 1)))
        }
        return left.size.compareTo(right.size)
    }

    /**
     * The search id for [query] issued from [view]: the [SEARCH_PREFIX] followed by a kind tag
     * and the query. Folders has no search of its own and uses the song form.
     */
    public override fun searchContainerId(query: String, view: LibraryViewMode): String {
        val tag = when (view) {
            LibraryViewMode.TRACKS, LibraryViewMode.FOLDERS -> SEARCH_TAG_SONGS
            LibraryViewMode.ARTISTS -> SEARCH_TAG_ARTISTS
            LibraryViewMode.ALBUM_ARTISTS -> SEARCH_TAG_ALBUM_ARTISTS
            LibraryViewMode.ALBUMS -> SEARCH_TAG_ALBUMS
        }
        return "$SEARCH_PREFIX$tag$query"
    }

    /** The 1-arg form is the songs form, so every id this lane builds is tagged. */
    public override fun searchContainerId(query: String): String = "$SEARCH_PREFIX$SEARCH_TAG_SONGS$query"

    /** See [LibrarySource.isSearchContainer] — this lane's own [SEARCH_PREFIX]. */
    public override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith(SEARCH_PREFIX)

    // isPlaylistsContainer is not overridden. [PLAYLISTS_CONTAINER_ID] is the literal `"playlists"`, so this
    // lane inherits [LibrarySource.isPlaylistsContainer]'s default
    // (`containerId == "playlists"`) unchanged.

    public companion object {
        /** Root containerId — the Albums view. Mirrors DLNA's/Subsonic's `"0"` root convention. */
        public const val ROOT_CONTAINER_ID: String = "0"

        /** Sentinel containerId for the Album Artists view. */
        public const val ALBUM_ARTISTS_CONTAINER_ID: String = "albumartists"

        /** Sentinel containerId for the Artists view (performers included). */
        public const val ARTISTS_CONTAINER_ID: String = "artists"

        /** Sentinel containerId for the Tracks view. */
        public const val TRACKS_CONTAINER_ID: String = "tracks"

        /** Sentinel containerId for the Folders view: the music library's (or libraries') physical tree. */
        public const val FOLDERS_CONTAINER_ID: String = "folders"

        /** containerId prefix for one library's or folder's contents: `"folder:<id>"`. */
        internal const val FOLDER_PREFIX: String = "folder:"

        /** The item types a folder listing's request declares ([JellyfinApiClient.getFolderItems]) besides `Audio`. */
        private val FOLDER_LISTING_TYPES: Set<String> = setOf("Folder", "MusicAlbum", "MusicArtist")

        /** The `IncludeItemTypes` value of a folder listing's request: [FOLDER_LISTING_TYPES] and `Audio`. */
        private val FOLDER_LISTING_ITEM_TYPES: String = (FOLDER_LISTING_TYPES + "Audio").joinToString(",")

        internal const val ARTIST_PREFIX: String = "artist:"
        internal const val PERFORMER_PREFIX: String = "performer:"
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

        /** containerId prefix for the search entry point. The remainder after it is a kind tag
         *  ([SEARCH_TAG_SONGS] and its siblings) and then the literal search query string. */
        public const val SEARCH_PREFIX: String = "search:"

        private const val SEARCH_TAG_SONGS: String = "t:"
        private const val SEARCH_TAG_ARTISTS: String = "ar:"
        private const val SEARCH_TAG_ALBUM_ARTISTS: String = "aa:"
        private const val SEARCH_TAG_ALBUMS: String = "al:"

        /**
         * The fixed `Limit` of a song or album search asked of the server, and so the most rows any
         * one such response holds. A 12.x server cuts a search to three times its `Limit` and
         * takes `Limit` as the slice size too, so one search is paged at this size throughout, never
         * another. A result of fewer than [JellyfinApiClient.SEARCH_SLICE_FACTOR] times this many
         * rows (under 6000) is whole on the server; a larger one is matched on the device.
         */
        private const val SEARCH_WINDOW: Int = 2000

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
         * [BrowseSort] subset [sortCapabilities] offers at [ROOT_CONTAINER_ID] (the Albums root,
         * queries `MusicAlbum` items).
         * ALBUM is EXCLUDED: Jellyfin's live master server-source `AlbumComparer` is type-gated to
         * `Audio`-descended items, so a `MusicAlbum` row returns empty/null from it and
         * `OrderBy(...).ThenBy(SortName)` silently collapses to the `SortName` tie-break, identical
         * to TITLE at this scope. ALBUM_ARTIST is genuinely DISTINCT here: `MusicAlbum` implements
         * `IHasAlbumArtist`, so `AlbumArtistComparer` resolves a real, non-empty value. ARTIST
         * remains excluded — it maps to the identical `AlbumArtist,SortName` value ALBUM_ARTIST does
         * at this scope (no per-track guest-performer axis distinct from the album-credited artist).
         * Honest distinct set: TITLE + ALBUM_ARTIST + RECENT.
         */
        private val ALBUM_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers for the artist listings, the
         * tracks root, an artist's page and search results. The full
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

        /**
         * The folder sort's choices, the local folder sort's own (title, artist, album, file name,
         * track number, recently added, oldest added). File name, track number and the two recency
         * orders are pruned on a listing whose tracks carry no such field.
         */
        private val FOLDER_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
            BrowseSort.FILENAME,
            BrowseSort.TRACK,
            BrowseSort.RECENT,
            BrowseSort.OLDEST,
        )

        /** [BrowseSort] candidate set [clientSortCapabilities] offers for
         * [PLAYLISTS_CONTAINER_ID]:
         *  TITLE + RECENT (this lane genuinely populates `DateCreated` on
         *  Playlist-typed rows via the same `Fields=` opt-in every other
         *  branch already uses). */
        private val PLAYLISTS_INDEX_SORTABLE_KEYS: Set<BrowseSort> = setOf(BrowseSort.TITLE, BrowseSort.RECENT)
    }
}

/**
 * Maps [BrowseSort] onto Jellyfin's `SortBy`/`SortOrder` `/Items` query
 * params. Returns `(sortBy, sortOrder)`,
 * both nullable: [BrowseSort.ServerDefault] returns `(null, null)` — omitting
 * BOTH params, sending no sort parameters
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
    // TRACK and FILENAME are client-only orders; no server sort is offered them.
    BrowseSort.ServerDefault, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST -> null to null
    BrowseSort.TITLE -> "SortName" to null
    BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST -> "AlbumArtist,SortName" to null
    BrowseSort.ALBUM -> "Album,SortName" to null
    BrowseSort.RECENT -> "DateCreated" to "Descending"
}

/** Adapts a [JellyfinItem] (`MusicArtist`) into a lane-neutral [NetworkContainer] opening the albums credited to the artist. */
private fun JellyfinItem.toContainer(): NetworkContainer =
    NetworkContainer(id = "${JellyfinLibrarySource.ARTIST_PREFIX}$id", title = name ?: "", childCount = childCount)

/** Adapts a library or folder row into a container opening its own listing (`"folder:<id>"`). */
private fun JellyfinItem.toFolderContainer(): NetworkContainer =
    NetworkContainer(id = "${JellyfinLibrarySource.FOLDER_PREFIX}$id", title = name ?: "", childCount = null)

/** The same artist row, opening the artist's page under every credit (`ArtistIds`), performances included. */
private fun JellyfinItem.toPerformerContainer(): NetworkContainer =
    NetworkContainer(id = "${JellyfinLibrarySource.PERFORMER_PREFIX}$id", title = name ?: "", childCount = childCount)

/**
 * Keeps one instance of each equal artist, album, album artist and advertised-source value across
 * the tracks of one sweep, so a library's many tracks per album and per artist share those values
 * instead of each holding its own parsed copy.
 */
private class RepeatedValueCanon {
    private val seen = HashMap<Any, Any>()

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> of(value: T?): T? = value?.let { seen.getOrPut(it) { it } as T }

    fun track(track: NetworkTrack): NetworkTrack = track.copy(
        artist = of(track.artist),
        album = of(track.album),
        albumArtist = of(track.albumArtist),
        advertised = of(track.advertised)!!,
    )
}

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
        trackNumber = indexNumber,
        discNumber = parentIndexNumber,
        fileName = serverPathBasename(mediaSource?.path),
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
 * [NetworkContainer.dateAddedEpochMs] via the album queries'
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

/**
 * Whether [title] holds [foldedQuery] (a query already passed through [foldForIdentity]). It tests
 * the title only, folded for case and diacritics; the library's own search tests title, artist and
 * album with lowercase only.
 */
private fun titleMatches(title: String?, foldedQuery: String): Boolean =
    (title ?: "").foldForIdentity().contains(foldedQuery)
