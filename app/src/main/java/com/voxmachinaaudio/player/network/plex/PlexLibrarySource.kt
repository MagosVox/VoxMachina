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

package com.voxmachinaaudio.player.network.plex

import android.util.Log
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.stampNetworkTracks
import com.voxmachinaaudio.player.network.library.witnessStampOf
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import java.io.IOException

/**
 * [LibrarySource] implementation for the Plex Media Server REST API.
 * Mirrors
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own ID3-style two-level-descent shape,
 * adapted to Plex's own
 * section→artist→album→track hierarchy and single generic `/children`
 * traversal endpoint ([PlexApiClient.getChildren]).
 *
 * **Credential resolution** mirrors both siblings' own "resolve fresh, per
 * collection, via [CredentialProviderRegistry]" discipline — [serverId] is
 * the only identity this class holds.
 *
 * **containerId scheme (modelled on
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * scheme, adapted to Plex's section-scoped
 * hierarchy — Plex, unlike Subsonic/Jellyfin, can expose MULTIPLE
 * independent libraries, of which only `type == "artist"` (music) sections
 * are ever surfaced by this class):**
 * - [ROOT_CONTAINER_ID] (`"0"`): the music-section index
 *   ([PlexApiClient.getSections], filtered to `type == "artist"` HERE — the
 *   endpoint itself returns every section type, music included). Each
 *   becomes a `"$SECTION_PREFIX<key>"` container.
 * - `"$SECTION_PREFIX<key>"`: that section's artist index
 *   ([PlexApiClient.getArtists]), each becoming `"$ARTIST_PREFIX<ratingKey>"`.
 * - `"$ARTIST_PREFIX<id>"`: that artist's albums
 *   ([PlexApiClient.getChildren] — real Plex API's own generic
 *   parent→children traversal), each becoming `"$ALBUM_PREFIX<ratingKey>"`.
 * - `"$ALBUM_PREFIX<id>"`: that album's tracks (also [PlexApiClient.getChildren] —
 *   the SAME endpoint, yielding [com.voxmachinaaudio.player.network.library.NetworkTrack]s
 *   this time because [id] identifies an album, not an artist; this class
 *   makes no type assumption of its own, it simply reads whichever of
 *   [PlexItemsPage.directories]/[PlexItemsPage.tracks] the response
 *   populated).
 * - `"$SEARCH_PREFIX<query>"`: [PlexApiClient.search] results, directly
 *   [NetworkTrack]-yielding — mirrors every sibling lane's own search entry
 *   point.
 * - [PLAYLISTS_CONTAINER_ID] (`"playlists"`):
 *   the server-wide audio-playlist index, paged via
 *   [PlexApiClient.getPlaylists] (`/playlists?playlistType=audio`). Reached
 *   from a synthetic `NetworkContainer` prepended ahead of [ROOT_CONTAINER_ID]'s
 *   own single-shot page.
 * - `"$PLAYLIST_PREFIX<id>"`: that playlist's tracks, single-shot via
 *   [PlexApiClient.getPlaylistItems] (`/playlists/{id}/items`), in SERVER
 *   ENTRY ORDER — [PlexApiClient.getPlaylistItems]'s own `playlistItemID`
 *   discard happens entirely client-side, never surfacing here.
 *
 * **Byte-honesty / Advertised.SourceFile.** Every [NetworkTrack] this
 * class produces carries [Advertised.SourceFile] built from
 * [PlexTrack.media]'s `Part.container`/`bitDepth`/`samplingRate` — SOURCE-FILE
 * catalog truth from the browse response, never a stream-open negotiated
 * value, mirroring both siblings' own discipline. [uri] is
 * [PlexApiClient.buildStreamUrl] against `Part.key` — the raw source file's
 * own server-relative path, never a transcode-request URL (this class never
 * constructs a Plex transcode-decision URL at all — mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
 * own `static=true` "never even asks for a transcode" posture).
 * `transcodedContentType`/`transcodedSuffix` are always left null — Plex's
 * `Part` element carries no catalog-declared-transcode-profile pairing
 * analogous to Subsonic's `Child.transcodedContentType`, so
 * [Advertised.SourceFile.transcodeDeclared] is honestly always `false` for
 * this lane (mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
 * own identical posture and identical KDoc reasoning) — the byte-witness at
 * stream open remains the actual guarantee.
 *
 * **Typed pre-open refusal — no direct-playable Part.**
 * Because this class NEVER
 * builds a Plex server-side-transcode-decision URL (see above — [uri] is
 * always the raw `Part.key` path), there is no live "server chose to
 * transcode" case this class could ever observe from a successful browse
 * response; the one structurally-possible non-direct-play shape a Plex
 * `/children` response can present is a [PlexTrack] whose [PlexTrack.media]
 * (or its own [PlexMedia.part]) is entirely ABSENT — a library item with no
 * direct file to point at at all (e.g. a cloud-only or otherwise
 * proxy-backed entry). [toNetworkTrack] REFUSES such a row (returns `null`,
 * dropped from the emitted page, one `Log.w` line per refusal) rather than
 * emitting a [NetworkTrack] whose `uri` would be empty/malformed — this is
 * this class's own honest, in-boundary refusal (mirrors
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * own "never drop a transcode-declared track silently, but never fabricate a
 * URI either" discipline, adapted to the shape THIS protocol can actually
 * present). Whether Plex ever answers a genuine
 * server-side-transcode-required row this class needs to refuse
 * DIFFERENTLY is not yet verified against a live server.
 *
 * **Witness stamping (`includeGuids=1` `Guid[]`-array mbid parse).**
 * [PlexTrack.mbidGuid] (populated only from an
 * ARRAY-shaped `Guid[]` entry `mbid://...` — see that field's own KDoc) is
 * the ONLY source of [NetworkTrack.mbid]/the witness stamp's `mbid` argument
 * for this lane; [PlexTrack.locatorGuid] (the scalar `guid` field,
 * `plex://...`/`local://...`) is NEVER treated as MBID-anchoring evidence —
 * threaded only as [com.voxmachinaaudio.player.network.library.stampNetworkTracks]'s
 * `locatorPath` argument instead (via [PlexPart.key], preferred when
 * present, since a file path is a stronger locator witness than an opaque
 * Plex-internal guid string; [PlexTrack.locatorGuid] is not currently
 * threaded anywhere — an explicit, named gap, not a silent one: no witness
 * field on [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity]
 * is shaped to carry a second, non-path locator value, and inventing one
 * would be schema-touching construction outside this lane's
 * scope). **Only survivors of [toNetworkTrack]'s own pre-open refusal are
 * ever stamped**— see [stampWitnesses]'s own
 * KDoc for why [toNetworkTrack] is the single refusal owner.
 *
 * **Transfer-tier acquisition.** [browseSession] mirrors
 * both siblings' own nullable, null-default, wired parameter exactly.
 */
public class PlexLibrarySource(
    private val client: PlexApiClient,
    public override val serverId: String,
    public override val friendlyName: String,
    private val browseSession: NetworkBrowseSession? = null,
    /** Mirrors both siblings' own trigger wire — see
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
     *  own KDoc for the full contract. Fires when a browse call's caught
     *  [PlexApiException.AuthRejected] coincides with
     *  [PlexCredentialProvider.hasPositivelyRejected] already reading `true`
     *  — mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
     *  own idempotent guard (this lane has no scheme-mismatch code ladder
     *  the way Subsonic does; every [PlexApiException.AuthRejected] is a
     *  credential-shaped rejection by construction). */
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
    /** Plex-lane twin of both siblings' own
     *  `witnessDao` parameter. Stamped for every track-yielding branch
     *  ([browseAlbumTracks]/[browseSearch]). */
    private val witnessDao: NetworkTrackWitnessDao? = null,
) : LibrarySource {

    public override fun browseTracks(
        containerId: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ): Flow<BrowsePageResult> = flow {
        val credential = CredentialProviderRegistry.lookup(serverId) as? PlexCredentialProvider
        if (credential == null) {
            Log.w(TAG, "browseTracks: no PlexCredentialProvider registered for server=$serverId")
            emit(BrowsePageResult.Error(cause = "This server's credentials are not available.", isAuthRequired = true, realm = null))
            return@flow
        }
        val headers = credential.currentHeaders()

        when {
            containerId == ROOT_CONTAINER_ID -> browseSectionIndex(credential, headers)
            containerId.startsWith(SECTION_PREFIX) -> browseArtistIndex(credential, headers, containerId.removePrefix(SECTION_PREFIX), requestedPageSize, sort)
            containerId.startsWith(ARTIST_PREFIX) -> browseArtistAlbums(credential, headers, containerId.removePrefix(ARTIST_PREFIX), requestedPageSize)
            containerId.startsWith(ALBUM_PREFIX) -> browseAlbumTracks(credential, headers, containerId.removePrefix(ALBUM_PREFIX))
            containerId.startsWith(SEARCH_PREFIX) -> browseSearch(credential, headers, containerId.removePrefix(SEARCH_PREFIX), requestedPageSize)
            containerId == PLAYLISTS_CONTAINER_ID -> browsePlaylistIndex(credential, headers, requestedPageSize)
            containerId.startsWith(PLAYLIST_PREFIX) -> browsePlaylistTracks(credential, headers, containerId.removePrefix(PLAYLIST_PREFIX))
            else -> {
                Log.w(TAG, "browseTracks: unrecognized containerId shape (server=$serverId)")
                emit(BrowsePageResult.Error(cause = "This folder could not be found.", isAuthRequired = false, realm = null))
            }
        }
    }

    /** Root — music-section index, single-shot (Plex `/library/sections` is
     *  spec-unpaged, mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseArtistIndex]'s
     *  own single-shot artist index). */
    private suspend fun FlowCollector<BrowsePageResult>.browseSectionIndex(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
    ) {
        val sections = try {
            withTransferWork { client.getSections(headers) }
        } catch (e: Exception) {
            if (e !is PlexApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, emptyList(), emptyList()))
            return
        }
        val sectionContainers = sections.filter { it.type == "artist" }.map {
            NetworkContainer(id = "$SECTION_PREFIX${it.key}", title = it.title, childCount = null)
        }
        // The synthetic "Server Playlists"
        // folder leads this single-shot root's ONE emitted page (this
        // method never pages, so "first page" and "the whole sweep" are the
        // same event here) -- least-invasive insertion point: prepend ahead
        // of the native section containers this method already builds.
        // This root has no
        // BrowseSort parameter of its own (this method never threads one),
        // so the folder is emitted first, exactly once, unconditionally --
        // the same "leads regardless of ordering" guarantee
        // SubsonicLibrarySource.browseAlbumSweep's own KDoc states for its
        // sort-parameterized root, restated here for the sort-FREE case.
        val containers = if (supportsPlaylists()) listOf(PLAYLISTS_FOLDER) + sectionContainers else sectionContainers
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /** One section's artist index. */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistIndex(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        sectionKey: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val sortParam = sort.toPlexSort()
        pageDirectories(credential, requestedPageSize, ARTIST_PREFIX) { start, limit -> client.getArtists(headers, sectionKey, start, limit, sortParam) }
    }

    /** One artist's albums (via [PlexApiClient.getChildren]). */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistAlbums(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        artistId: String,
        requestedPageSize: Int,
    ) {
        pageDirectories(credential, requestedPageSize, ALBUM_PREFIX) { start, limit -> client.getChildren(headers, artistId, start, limit) }
    }

    /** Shared directory-paging core for [browseArtistIndex]/[browseArtistAlbums] —
     *  both yield [PlexItemsPage.directories], differing only in the fetch
     *  call and the child-prefix used to build their containerIds. */
    private suspend fun FlowCollector<BrowsePageResult>.pageDirectories(
        credential: PlexCredentialProvider,
        requestedPageSize: Int,
        childPrefix: String,
        fetch: suspend (start: Int, limit: Int) -> PlexItemsPage,
    ) {
        val effectivePageSize = PlexApiClient.clampPageSize(requestedPageSize)
        var start = 0
        var iterations = 0
        var previousRawIds: List<String>? = null
        val accumulated = mutableListOf<NetworkContainer>()
        while (iterations < MAX_PAGE_ITERATIONS) {
            val page = try {
                withTransferWork { fetch(start, effectivePageSize) }
            } catch (e: Exception) {
                if (e !is PlexApiException && e !is IOException) throw e
                emit(mapFailureToBrowsePageResult(e, credential, emptyList(), accumulated))
                return
            }
            // No-progress terminal:
            // raw `ratingKey`s
            // (pre-filter), placed BEFORE the total arm below: mirrors
            // [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseAlbumSweep]'s
            // own guard verbatim, lane-swapped — stop BEFORE emitting or
            // accumulating the repeat; say only what is known.
            val rawIds = page.directories.map { it.ratingKey }
            if (rawIds.isNotEmpty() && rawIds == previousRawIds) {
                Log.w(TAG, "pageDirectories: server repeated the page at start=$start — no progress (server=$serverId)")
                // The surface's own noun (items) — no "page"/
                // "offset"/"listing" vocabulary on glass.
                emit(
                    BrowsePageResult.PartialWithError(
                        tracks = emptyList(),
                        containers = accumulated.toList(),
                        cause = BROWSE_SAME_ITEMS_CAUSE,
                    ),
                )
                return
            }
            previousRawIds = rawIds

            // albumArtist/addedAt
            // thread through from PlexDirectoryRef whenever the row genuinely
            // carries them (album rows: parentTitle/addedAt; a top-level
            // artist row's albumArtist is honestly null, no parent of its
            // own). addedAt converts Plex's native epoch-SECONDS to epoch
            // milliseconds (× 1000), mirroring PlexTrack's own conversion.
            val containers = page.directories.map {
                NetworkContainer(
                    id = "$childPrefix${it.ratingKey}",
                    title = it.title,
                    childCount = it.childCount,
                    albumArtist = it.albumArtist,
                    dateAddedEpochMs = it.addedAt?.let { sec -> sec * 1000L },
                )
            }
            emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
            accumulated.addAll(containers)
            val reachedTotal = page.totalSize != null && accumulated.size >= page.totalSize
            // There is no short-page arm
            // (same reasoning as the Jellyfin
            // lane's own [pageItems] cure): terminate only on a declared
            // total reached, or a truly empty raw page.
            if (reachedTotal || containers.isEmpty()) {
                emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = accumulated.size))
                return
            }
            start += containers.size
            iterations++
        }
        Log.w(TAG, "pageDirectories: pagination cap hit at $MAX_PAGE_ITERATIONS iterations (server=$serverId)")
        // The cap is this pager's ceiling, not a fact
        // about the server — the copy claims only what is known.
        emit(BrowsePageResult.PartialWithError(tracks = emptyList(), containers = accumulated.toList(), cause = BROWSE_STOPPED_ITEMS_CAUSE))
    }

    /** One album's tracks (via [PlexApiClient.getChildren]) — the only
     *  branch (besides search) that yields [NetworkTrack]s. Single-shot: this
     *  class does not page an album's own track list — real Plex `/children`
     *  responses for one album are typically small enough (mirrors
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseAlbumTracks]'s
     *  own single-shot `getAlbum` call). **Completeness.**
     *  A single-shot fetch is not the same
     *  claim as a COMPLETE one: for an album holding more tracks than
     *  [PlexApiClient.MAX_PAGE_SIZE] (500 — an unusual but real shape, e.g. a
     *  multi-disc box set folded into one Plex "album"), the fetched
     *  [tracks] is a TRUNCATED set. Emitting an unconditional [BrowsePageResult.Completed]
     *  over that truncated set would let the
     *  client-tier sort (gated on "isComplete && !hasPartialResults" — see
     *  [com.voxmachinaaudio.player.ui.screens.gatedClientSortKeys])
     *  silently reorder a partial listing as though it were the whole album —
     *  a FALSE order. This method mirrors [pageDirectories]'s own
     *  completeness check: a [page] whose [PlexItemsPage.totalSize] exceeds the
     *  fetched count emits [BrowsePageResult.PartialWithError] instead.
     *  Full pagination of a >500-track album is not built:
     *  the single-shot fetch is kept and only the false-
     *  completeness claim is prevented. */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumTracks(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        albumId: String,
    ) {
        val page = try {
            withTransferWork { client.getChildren(headers, albumId, 0, PlexApiClient.MAX_PAGE_SIZE) }
        } catch (e: Exception) {
            if (e !is PlexApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, emptyList(), emptyList()))
            return
        }
        val survivors = page.tracks.toNetworkTrackSurvivors(serverId, client, TAG)
        val tracks = survivors.map { it.networkTrack }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        if (page.totalSize != null && tracks.size < page.totalSize) {
            emit(
                BrowsePageResult.PartialWithError(
                    tracks = tracks,
                    containers = emptyList(),
                    cause = "This album holds more tracks than can be shown; the first ones are listed.",
                ),
            )
        } else {
            emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        }
        stampWitnesses(survivors)
    }

    /** Search results. */
    private suspend fun FlowCollector<BrowsePageResult>.browseSearch(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        query: String,
        requestedPageSize: Int,
    ) {
        val page = try {
            withTransferWork { client.search(headers, query, 0, requestedPageSize) }
        } catch (e: Exception) {
            if (e !is PlexApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, emptyList(), emptyList()))
            return
        }
        val survivors = page.tracks.toNetworkTrackSurvivors(serverId, client, TAG)
        val tracks = survivors.map { it.networkTrack }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        stampWitnesses(survivors)
    }

    /**
     * Playlist index (`"playlists"`).
     * Paged via [PlexApiClient.getPlaylists], mirroring [pageDirectories]'s
     * own paging shape but over the dedicated [PlexPlaylistRef] row type (see
     * that class's own KDoc for why it is not [PlexDirectoryRef]).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistIndex(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        val effectivePageSize = PlexApiClient.clampPageSize(requestedPageSize)
        var start = 0
        var iterations = 0
        var previousRawIds: List<String>? = null
        val accumulated = mutableListOf<NetworkContainer>()
        while (iterations < MAX_PAGE_ITERATIONS) {
            val page = try {
                withTransferWork { client.getPlaylists(headers, start, effectivePageSize) }
            } catch (e: Exception) {
                if (e !is PlexApiException && e !is IOException) throw e
                emit(mapFailureToBrowsePageResult(e, credential, emptyList(), accumulated))
                return
            }
            // No-progress terminal:
            // raw `ratingKey`s
            // (pre-filter), placed BEFORE the total arm below: mirrors
            // [pageDirectories]'s own sibling guard verbatim (this method's
            // own KDoc already names [pageDirectories] as its paging twin).
            val rawIds = page.playlists.map { it.ratingKey }
            if (rawIds.isNotEmpty() && rawIds == previousRawIds) {
                Log.w(TAG, "browsePlaylistIndex: server repeated the page at start=$start — no progress (server=$serverId)")
                // The surface's own noun (playlists) — no
                // "page"/"offset"/"listing" vocabulary on glass.
                emit(
                    BrowsePageResult.PartialWithError(
                        tracks = emptyList(),
                        containers = accumulated.toList(),
                        cause = "The server sent the same playlists twice; the playlists gathered so far are shown.",
                    ),
                )
                return
            }
            previousRawIds = rawIds

            val containers = page.playlists.map { it.toContainer() }
            emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
            accumulated.addAll(containers)
            val reachedTotal = page.totalSize != null && accumulated.size >= page.totalSize
            // No short-page arm,
            // mirrors [pageDirectories]'s own identical cure.
            if (reachedTotal || containers.isEmpty()) {
                emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = accumulated.size))
                return
            }
            start += containers.size
            iterations++
        }
        Log.w(TAG, "browsePlaylistIndex: pagination cap hit at $MAX_PAGE_ITERATIONS iterations (server=$serverId)")
        // Cap copy claims only what is known (see pageDirectories).
        emit(BrowsePageResult.PartialWithError(tracks = emptyList(), containers = accumulated.toList(), cause = "This browse stopped before the server finished; the playlists gathered so far are shown."))
    }

    /**
     * One playlist's tracks (`"playlist:<id>"`).
     * Single-shot via [PlexApiClient.getPlaylistItems] (mirrors
     * [browseAlbumTracks]'s own single-shot fetch AND its
     * completeness check — a [page] whose [PlexItemsPage.totalSize] exceeds the
     * fetched count emits [BrowsePageResult.PartialWithError] rather than a
     * false-complete [BrowsePageResult.Completed], the identical
     * cure [browseAlbumTracks] already carries). Tracks are emitted in
     * SERVER ENTRY ORDER — the playlist's own order is its meaning. Mapped
     * via the SAME [toNetworkTrackSurvivors]/[toNetworkTrack] pre-open
     * refusal path every other track-yielding branch uses (one
     * witness identity for a track seen via either entry point);
     * [PlexApiClient.getPlaylistItems]'s own `playlistItemID` discard
     * happens entirely inside the client — this method never sees the raw
     * JSON row at all.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistTracks(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        playlistId: String,
    ) {
        val page = try {
            withTransferWork { client.getPlaylistItems(headers, playlistId, 0, PlexApiClient.MAX_PAGE_SIZE) }
        } catch (e: Exception) {
            if (e !is PlexApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, emptyList(), emptyList()))
            return
        }
        val survivors = page.tracks.toNetworkTrackSurvivors(serverId, client, TAG)
        val tracks = survivors.map { it.networkTrack }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        if (page.totalSize != null && tracks.size < page.totalSize) {
            emit(
                BrowsePageResult.PartialWithError(
                    tracks = tracks,
                    containers = emptyList(),
                    cause = "This playlist holds more tracks than can be shown; the first ones are listed.",
                ),
            )
        } else {
            emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        }
        stampWitnesses(survivors)
    }

    /** Witness stamp site — see class KDoc "Witness stamping". No-op
     *  when [witnessDao] is null. [survivors] is [toNetworkTrackSurvivors]'s
     *  own output — [toNetworkTrack] is the SOLE refusal-condition owner
     * : this method does not re-derive its own
     *  "does this track have a witness-worthy locator" guard, so there is no
     *  parallel-condition drift between this site's own
     *  `media?.part == null` check and [toNetworkTrack]'s stricter
     *  `part?.key == null` refusal (a structurally-permitted `Part` element
     *  with a `null`/absent `key` would be REFUSED by browse yet still
     *  STAMPED a witness row with `locatorPath = null` — a witness-store
     *  integrity seam for a track with no stream URI at all).
     *
     *  **Re-split caveat (
     *  currently inert).** The `artist` value fed to the witness shadow-tuple
     *  below (`track.artist`) is, since the re-split ([PlexApiClient.parseTrack]'s
     *  own KDoc), the track PERFORMER (`originalTitle ?: grandparentTitle`)
     *  rather than always the album artist — a compilation track's performer
     *  now differs from `grandparentTitle` whenever Plex populates
     *  `originalTitle`. Currently a no-op change for the witness store: no
     *  identity-heal consumer reads Plex witness rows yet (the resolver is
     *  unwired for this lane). Any FUTURE Plex identity-heal consumer must
     *  treat witness rows stamped BEFORE the re-split as potentially holding a
     *  stale album-artist-shaped value in `artist` — a fresh corroboration
     *  pass against the live catalog, not a strict equality check against
     *  the stored value, is required for those pre-re-split rows. */
    private suspend fun stampWitnesses(survivors: List<PlexTrackSurvivor>) {
        val dao = witnessDao ?: return
        val nowMs = System.currentTimeMillis()
        val stamps = survivors.map { survivor ->
            val track = survivor.track
            val locatorPath = requireNotNull(track.media?.part?.key) {
                "toNetworkTrackSurvivors invariant violated: every survivor must carry a non-null Part.key"
            }
            witnessStampOf(
                nativeId = track.ratingKey,
                artist = track.artist,
                album = track.album,
                title = track.title,
                trackNumber = track.index,
                durationSec = track.durationMs?.let { (it / 1000L).toInt() },
                mbid = track.mbidGuid,
                locatorPath = locatorPath,
            )
        }
        dao.stampNetworkTracks(serverId, ServerLane.PLEX, stamps, nowMs)
    }

    private suspend fun <T> withTransferWork(block: suspend () -> T): T =
        browseSession?.withTransferWork(block) ?: block()

    /** Maps a caught [PlexApiException]/[IOException] to the typed
     *  [BrowsePageResult] failure shape — mirrors both siblings' own
     *  accumulated-vs-empty fork. */
    private suspend fun mapFailureToBrowsePageResult(
        e: Exception,
        credential: PlexCredentialProvider,
        accumulatedTracks: List<NetworkTrack>,
        accumulatedContainers: List<NetworkContainer>,
    ): BrowsePageResult {
        val isAuthRequired = e is PlexApiException.AuthRejected
        if (isAuthRequired && credential.hasPositivelyRejected()) {
            runCatching { onPositiveCredentialRejection(serverId) }
        }
        val cause = when (e) {
            is PlexApiException.AuthRejected -> "The server rejected this request."
            is PlexApiException.OpsFailure -> "The server rejected this request."
            is PlexApiException.MalformedEnvelope -> "The server sent a response that could not be understood."
            else -> "The server could not be reached."
        }
        val logDetail = if (e is PlexApiException.MalformedEnvelope) "malformed response body" else e.message
        Log.w(TAG, "browseTracks failure (server=$serverId): $logDetail")
        return if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
            BrowsePageResult.PartialWithError(tracks = accumulatedTracks, containers = accumulatedContainers, cause = cause)
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = isAuthRequired, realm = null)
        }
    }

    /**
     * ONLY the section-scoped artist index
     * ([browseArtistIndex], `/library/sections/{key}/all`) honors a `sort=`
     * parameter reliably enough to offer a control for; [PlexApiClient.getChildren]
     * (both ROOT's section sweep is separate, and ARTIST_PREFIX's own
     * artist→album descent, and ALBUM_PREFIX's album→track descent) and
     * [PlexApiClient.search] (`/hubs/search`) do NOT reliably honor `sort=`
     * — all get [emptySet].
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> =
        if (containerId.startsWith(SECTION_PREFIX)) SORTABLE_KEYS else emptySet()

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]) offers the
     * full native candidate set ([CLIENT_SORTABLE_KEYS]) ONLY in the `else`
     * arm below: a [ROOT_CONTAINER_ID]
     * section sweep, an [ARTIST_PREFIX] artist's albums, and an
     * [ALBUM_PREFIX] album's tracks are single-shot/unpaged and fully
     * accumulated by the time a client re-sort would run, so this lane
     * offers the full native candidate set there. A [SECTION_PREFIX]
     * container stays [emptySet] here — it is ALREADY server-tier above,
     * never both. This is NOT an exact complement of [sortCapabilities]; a
     * [SEARCH_PREFIX] container, [PLAYLISTS_CONTAINER_ID], and
     * [PLAYLIST_PREFIX] carve three further exceptions out of that "full
     * native candidate set" claim — see their own paragraphs below.
     *
     * **A [SEARCH_PREFIX] container is ALSO WITHHELD.**
     * [PlexApiClient.search] (`/hubs/search`)
     * returns a relevance-bounded window with [PlexItemsPage.totalSize]
     * hardcoded `null` — this class has NO total-match signal for a search
     * result at all. Client-sorting that window by title would silently
     * reorder a truncated slice and could hide a top-sorting match ranked
     * below the window — a FALSE order. Fidelity truth outranks "offer sort
     * everywhere."
     *
     * **[PLAYLISTS_CONTAINER_ID] is carved out of that "full native candidate
     * set" claim and offers only
     * [PLAYLISTS_INDEX_SORTABLE_KEYS] ([BrowseSort.TITLE]): playlist rows
     * carry no artist/album/album-artist axis at all (a playlist is a list
     * of tracks, not a music-catalog entity), mirroring both sibling lanes'
     * own [PLAYLISTS_CONTAINER_ID] posture.**
     *
     * **[PLAYLIST_PREFIX] (one playlist's own tracks) is likewise withheld
     * entirely — see the WITHHELD arm below.**
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId.startsWith(SECTION_PREFIX) || isSearchContainer(containerId) -> emptySet()
        // Playlist rows carry no
        // artist/album/album-artist axis (a playlist is a list of tracks,
        // not a music-catalog entity); TITLE only, mirroring both sibling
        // lanes' own PLAYLISTS_CONTAINER_ID posture. RECENT withheld even
        // though PlexPlaylistRef.addedAt genuinely threads through:
        // Title-only for the playlist index
        // is a fixed design choice, not a per-lane wire-truth gap.
        containerId == PLAYLISTS_CONTAINER_ID -> PLAYLISTS_INDEX_SORTABLE_KEYS
        // WITHHELD:
        // a playlist's authored order IS
        // its meaning; a client re-sort would erase it. The chip hides
        // because both tiers are empty (NetworkBrowseSort.shouldShowSortChip
        // union rule); completeness is a separate concern.
        containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        else -> CLIENT_SORTABLE_KEYS
    }

    /**
     * Plex's `/hubs/search` endpoint is already consumed by this class's own
     * [browseSearch] branch.
     */
    public override fun supportsSearch(): Boolean = true

    /**
     * `/playlists`/`/playlists/{id}/items`
     * are baseline Plex Media Server endpoints this class already speaks the
     * SAME `Metadata[]` envelope shape for as every other browse branch --
     * mirrors [supportsSearch]'s own unconditional-`true` posture, no live
     * capability probe needed.
     */
    public override fun supportsPlaylists(): Boolean = true

    /** See [LibrarySource.searchContainerId] — this lane's own [SEARCH_PREFIX]. */
    public override fun searchContainerId(query: String): String = "$SEARCH_PREFIX$query"

    /** See [LibrarySource.isSearchContainer] — this lane's own [SEARCH_PREFIX]. */
    public override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith(SEARCH_PREFIX)

    // isPlaylistsContainer is not overridden.
    // [PLAYLISTS_CONTAINER_ID] is the literal `"playlists"`, so this
    // lane inherits [LibrarySource.isPlaylistsContainer]'s default
    // (`containerId == "playlists"`) unchanged; see that KDoc for the census.

    public companion object {
        public const val ROOT_CONTAINER_ID: String = "0"
        internal const val SECTION_PREFIX: String = "section:"
        internal const val ARTIST_PREFIX: String = "artist:"
        internal const val ALBUM_PREFIX: String = "album:"

        /** Sentinel containerId for the server-playlists index entry point. */
        public const val PLAYLISTS_CONTAINER_ID: String = "playlists"

        /** containerId prefix for one playlist's own track listing.
         *  Round-trip discipline mirrors
         *  [SECTION_PREFIX]/[ARTIST_PREFIX]/[ALBUM_PREFIX]. */
        internal const val PLAYLIST_PREFIX: String = "playlist:"

        /** The synthetic root-folder row.
         *  See [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
         *  own `PLAYLISTS_FOLDER` KDoc for the shared shape discipline. */
        private val PLAYLISTS_FOLDER = NetworkContainer(id = PLAYLISTS_CONTAINER_ID, title = "Server Playlists", childCount = null)

        public const val SEARCH_PREFIX: String = "search:"
        internal const val MAX_PAGE_ITERATIONS: Int = 500
        private const val TAG = "PlexLibrarySource"

        /**
         * [BrowseSort] subset [sortCapabilities] offers for a section's
         * artist index:
         * limited to the DISTINCT orderings [toPlexSort] actually produces
         * at this scope. ARTIST is DROPPED — it maps to the identical
         * `"artist.titleSort"` value as ALBUM_ARTIST (this is an artist-index
         * listing, so both lane-neutral artist axes read the same field),
         * so offering both would let a listener pick "Artist" expecting a
         * different ordering from "Album Artist" and see no change. TITLE
         * and ALBUM remain — [toPlexSort] maps them to genuinely distinct
         * values (`titleSort` vs `album.titleSort`).
         */
        private val SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ALBUM,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers at its
         * `else` arm, reached by the
         * root section sweep, an artist's albums, and an album's tracks.
         * These containers' [NetworkTrack]/[NetworkContainer] instances
         * genuinely carry every field this set names (subject to the
         * caller's own actual-data prune — see
         * [LibrarySource.clientSortCapabilities]'s own KDoc). Three
         * container shapes are withheld or narrowed short of this set
         * instead — a [SEARCH_PREFIX] container ([emptySet]; relevance-
         * bounded, no total-match signal), [PLAYLISTS_CONTAINER_ID]
         * (narrowed to [PLAYLISTS_INDEX_SORTABLE_KEYS]), and a
         * [PLAYLIST_PREFIX] container ([emptySet]) — see
         * [clientSortCapabilities]'s own KDoc for the per-shape reasoning.
         */
        private val CLIENT_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /** [BrowseSort] candidate set [clientSortCapabilities] offers for
         *  [PLAYLISTS_CONTAINER_ID]:
         *  TITLE only. See [clientSortCapabilities]'s own KDoc. */
        private val PLAYLISTS_INDEX_SORTABLE_KEYS: Set<BrowseSort> = setOf(BrowseSort.TITLE)
    }
}

/**
 * Maps [BrowseSort] onto Plex's own `sort=` query-param vocabulary.
 * `null` ([BrowseSort.ServerDefault]) omits the
 * param entirely — reproducing exactly what [PlexLibrarySource.browseArtistIndex]
 * sent without a sort (see [BrowseSort] class KDoc);
 * Plex's own server-side default then governs. [BrowseSort.TITLE] maps to
 * `"titleSort"`; [BrowseSort.ARTIST]/[BrowseSort.ALBUM_ARTIST] both map to
 * `"artist.titleSort"` — this is an ARTIST-index listing, so both lane-neutral
 * artist axes read the same field. [BrowseSort.ALBUM] maps to
 * `"album.titleSort"`; [BrowseSort.RECENT] maps to `"addedAt:desc"`.
 */
private fun BrowseSort.toPlexSort(): String? = when (this) {
    // TRACK and FILENAME are client-only orders; no server sort is offered them.
    BrowseSort.ServerDefault, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST -> null
    BrowseSort.TITLE -> "titleSort"
    BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST -> "artist.titleSort"
    BrowseSort.ALBUM -> "album.titleSort"
    BrowseSort.RECENT -> "addedAt:desc"
}

/**
 * Adapts a [PlexPlaylistRef] into a lane-neutral [NetworkContainer].
 * [leafCount] threads onto [NetworkContainer.childCount]
 * (NOT [PlexDirectoryRef.childCount] -- a different wire field, see
 * [PlexPlaylistRef]'s own KDoc); [addedAt] converts Plex's native
 * epoch-SECONDS to epoch milliseconds (× 1000), mirroring every other Plex
 * row's own conversion.
 */
private fun PlexPlaylistRef.toContainer(): NetworkContainer =
    NetworkContainer(
        id = "${PlexLibrarySource.PLAYLIST_PREFIX}$ratingKey",
        title = title,
        childCount = leafCount,
        dateAddedEpochMs = addedAt?.let { it * 1000L },
    )

/**
 * Adapts a [PlexTrack] into a lane-neutral [NetworkTrack] — the ONLY mapping
 * site from [PlexTrack] to [NetworkTrack]. Returns `null` (pre-open refusal —
 * see [PlexLibrarySource] class KDoc "Typed pre-open refusal") when
 * [PlexTrack.media]/[PlexMedia.part] is absent — no direct file to point at.
 */
private fun PlexTrack.toNetworkTrack(serverId: String, client: PlexApiClient, tag: String): NetworkTrack? {
    val part = media?.part
    if (part?.key == null) {
        Log.w(tag, "toNetworkTrack: refusing '$title' — no direct-playable Part (server=$serverId)")
        return null
    }
    return NetworkTrack(
        serverId = serverId,
        id = ratingKey,
        uri = client.buildStreamUrl(part.key),
        title = title,
        artist = artist,
        album = album,
        albumArtUri = if (hasThumb) client.buildArtUrl("/library/metadata/$ratingKey/thumb") else null,
        durationMs = durationMs,
        advertised = Advertised.SourceFile(
            suffix = part.container,
            contentType = null,
            transcodedContentType = null,
            transcodedSuffix = null,
            bitDepth = media.bitDepth,
            samplingRate = media.samplingRate,
        ),
        mbid = mbidGuid,
        // albumArtist is the
        // re-split's grandparentTitle (see PlexApiClient.parseTrack's own
        // KDoc); dateAddedEpochMs converts Plex's native epoch-SECONDS
        // addedAt to epoch milliseconds (× 1000), null-tolerant.
        albumArtist = albumArtist,
        dateAddedEpochMs = addedAt?.let { it * 1000L },
    )
}

/**
 * One [PlexTrack] that survived [toNetworkTrack]'s own pre-open refusal,
 * paired with the [NetworkTrack] that refusal produced.
 * [PlexLibrarySource.stampWitnesses] consumes this list
 * (via [toNetworkTrackSurvivors]) rather than the raw, unfiltered
 * [PlexItemsPage.tracks] list, so [toNetworkTrack] is the ONE
 * place a track's "does it have a witness-worthy, stream-worthy locator" fate
 * is decided — no second, independently-maintained guard at the stamp site
 * that could drift out of sync with it (a `media?.part == null`
 * check would be laxer than [toNetworkTrack]'s own `part?.key == null`).
 */
private data class PlexTrackSurvivor(val track: PlexTrack, val networkTrack: NetworkTrack)

/**
 * Maps every [PlexTrack] in this list through [toNetworkTrack], pairing each
 * SURVIVOR (a non-null mapping result) with its originating [PlexTrack] —
 * the sole construction site for [PlexTrackSurvivor] lists, so every caller
 * (both [PlexLibrarySource.browseAlbumTracks] and [PlexLibrarySource.browseSearch])
 * reads output-then-stamp from the SAME filtered set, never two independently
 * derived ones.
 */
private fun List<PlexTrack>.toNetworkTrackSurvivors(serverId: String, client: PlexApiClient, tag: String): List<PlexTrackSurvivor> =
    mapNotNull { track -> track.toNetworkTrack(serverId, client, tag)?.let { PlexTrackSurvivor(track, it) } }
