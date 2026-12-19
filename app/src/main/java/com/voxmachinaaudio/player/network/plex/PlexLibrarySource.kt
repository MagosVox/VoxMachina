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
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.discTrackTitleComparator
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FOLDER_SORTABLE_KEYS
import com.voxmachinaaudio.player.network.library.FirstPageFolderDecorator
import com.voxmachinaaudio.player.network.library.FolderEntry
import com.voxmachinaaudio.player.network.library.FolderListing
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.RepeatedValueCanon
import com.voxmachinaaudio.player.network.library.ViewCheck
import com.voxmachinaaudio.player.network.library.ViewCheckRunner
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.library.isTrustFault
import com.voxmachinaaudio.player.network.library.serverPathBasename
import com.voxmachinaaudio.player.network.library.stampNetworkTracks
import com.voxmachinaaudio.player.network.library.walkFolderTree
import com.voxmachinaaudio.player.network.library.witnessStampOf
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * [LibrarySource] implementation for the Plex Media Server REST API.
 * Mirrors
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
 * view roots, gathered roots, artist pages and per-view search, adapted to Plex's own
 * section→artist→album→track hierarchy and single generic `/children`
 * traversal endpoint ([PlexApiClient.getChildren]).
 *
 * **Credential resolution** mirrors both siblings' own "resolve fresh, per
 * collection, via [CredentialProviderRegistry]" discipline — [serverId] is
 * the only identity this class holds.
 *
 * **containerId scheme (Plex, unlike Subsonic/Jellyfin, can expose MULTIPLE
 * independent libraries, of which only `type == "artist"` (music) sections
 * are ever surfaced by this class):**
 * - [ROOT_CONTAINER_ID] (`"0"`), [ALBUM_ARTISTS_CONTAINER_ID] and [TRACKS_CONTAINER_ID]: the Albums, Album
 *   Artists and Tracks views. Each reads the music sections ([PlexApiClient.getSections], filtered to
 *   `type == "artist"` HERE — the endpoint itself returns every section type). One music section shows the
 *   view directly; several show one row per section, each opening that view inside the section
 *   ([PlexView.sectionPrefix]); none completes empty. The Artists view is greyed ([browseViews]).
 * - `"sectionalbums:<key>"`, `"sectionartists:<key>"`, `"sectiontracks:<key>"`: one section's albums
 *   (`/all?type=9`), album artists (`/all?type=8`, each row an `"$ARTIST_PREFIX<ratingKey>"`) or tracks
 *   (`/all?type=10`, gathered whole), each paged to completion ([browseSection]).
 * - [FOLDERS_CONTAINER_ID] (`"folders"`): the Folders view, offered once [foldersCheck] settles it. One music
 *   section lists its file tree's top level directly; several list one row per section
 *   (`"$SECTION_FOLDERS_PREFIX<key>"`); each folder opens as `"$FOLDER_PREFIX<key>:<query>"` ([browseFolder],
 *   `/library/sections/{key}/folder?<query>`, the folder row's own query, paged to completion). Play Folder walks the tree
 *   ([folderTreeTracks]): `/folder` has no recursive form.
 * - `"$ARTIST_PREFIX<id>"`: one artist's page — the artist's albums ([PlexApiClient.getChildren], each a
 *   `"$ALBUM_PREFIX<ratingKey>"`), then each album's tracks, in one flow with one terminal ([browseArtistPage]).
 * - `"$ALBUM_PREFIX<id>"`: that album's tracks (also [PlexApiClient.getChildren] — the SAME endpoint), paged to
 *   completion and ordered disc, track number, title ([browseAlbumTracks]).
 * - `"$SEARCH_PREFIX<tag><query>"`: a search of the held view over every music section
 *   (`/all?type=&title=`), paged to completion ([browseSearch]). The tag ([SearchKind.tag]) names what is searched.
 * - [PLAYLISTS_CONTAINER_ID] (`"playlists"`):
 *   the server-wide audio-playlist index, paged via
 *   [PlexApiClient.getPlaylists] (`/playlists?playlistType=audio`). Reached
 *   from a synthetic `NetworkContainer` prepended ahead of the first page of every view root
 *   ([FirstPageFolderDecorator]).
 * - `"$PLAYLIST_PREFIX<id>"`: that playlist's tracks, paged to completion via
 *   [PlexApiClient.getPlaylistItems] (`/playlists/{id}/items`), in SERVER
 *   ENTRY ORDER — [PlexApiClient.getPlaylistItems]'s own `playlistItemID`
 *   discard happens entirely client-side, never surfacing here.
 *
 * **Paging.** Every listing is one sweep ([sweepRows]): it pages at [PlexApiClient.clampPageSize], advances the
 * cursor by the rows the server returned, and ends on a declared total reached or an EMPTY page. A short page
 * after the first never ends it (a server may answer fewer rows than asked without that being its last page).
 * The one exception is a first page that declares no `totalSize`, echoes no `offset` and holds fewer rows than
 * were asked for: that is an unpaged reply, the whole set, and its `size` is the total.
 * There is no iteration cap; a sweep ends on its total, an empty page, or a named stop, each a
 * [BrowsePageResult.PartialWithError] (an [BrowsePageResult.Error] when nothing was gathered), never a
 * [BrowsePageResult.Completed]: a page whose rows were all seen already ([BROWSE_SAME_ITEMS_CAUSE]), or a
 * sweep whose distinct rows fall short of the declared total ([BROWSE_STOPPED_ITEMS_CAUSE]). A flow of several
 * sweeps shares one [Gathered], so every stop carries all rows gathered so far, a stop in an earlier sweep
 * ends the flow with no later sweep, and the caller emits the flow's one [BrowsePageResult.Completed].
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
     *  `witnessDao` parameter. Stamped for every track the sweeps keep: the tracks views, an artist's
     *  tracks, an album's and a playlist's tracks, and a song search. */
    private val witnessDao: NetworkTrackWitnessDao? = null,
    /** The store the Folders check records its verdict in. Without one the check can never run or be
     *  recorded, so the Folders view stays greyed ([GreyedReason.UNANSWERED]). */
    private val dossierDao: ServerEndpointDossierDao? = null,
    /** The scope the Folders check runs in (on [Dispatchers.IO]), so it never runs on the caller's thread or
     *  outlives a browse collector. The coordinator passes a child of its own scope and cancels it when the
     *  source is replaced or removed. The default is a scope of its own, never cancelled. */
    private val probeScope: CoroutineScope = CoroutineScope(SupervisorJob()),
) : LibrarySource {

    /**
     * The three views read from the music sections. Each has a root (its offer's container, which lists
     * the sections when there are several) and a section container prefix (the view inside one section).
     */
    private enum class PlexView(val rootId: String, val sectionPrefix: String) {
        ALBUMS(ROOT_CONTAINER_ID, ALBUMS_SECTION_PREFIX),
        ALBUM_ARTISTS(ALBUM_ARTISTS_CONTAINER_ID, ARTISTS_SECTION_PREFIX),
        TRACKS(TRACKS_CONTAINER_ID, TRACKS_SECTION_PREFIX),
    }

    /** The view [containerId] is the root of, or a section container of; null for every other container. */
    private fun viewOf(containerId: String): PlexView? = PlexView.entries.firstOrNull {
        containerId == it.rootId || containerId.startsWith(it.sectionPrefix)
    }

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
        returnFoldersToUnchecked(credential)

        val view = viewOf(containerId)
        if (view != null && containerId == view.rootId) viewCheckRunner.launchViewCheck(foldersCheck, credential)
        when {
            view != null && containerId == view.rootId ->
                with(withPlaylistsFolder()) { browseViewRoot(credential, headers, view, requestedPageSize, sort) }
            containerId == FOLDERS_CONTAINER_ID -> with(withPlaylistsFolder()) { browseFoldersRoot(credential, headers, requestedPageSize) }
            containerId.startsWith(SECTION_FOLDERS_PREFIX) ->
                browseFolder(credential, headers, containerId.removePrefix(SECTION_FOLDERS_PREFIX), null, requestedPageSize)
            containerId.startsWith(FOLDER_PREFIX) -> {
                val (sectionKey, query) = folderIdParts(containerId)
                browseFolder(credential, headers, sectionKey, query, requestedPageSize)
            }
            view != null ->
                browseSection(credential, headers, view, containerId.removePrefix(view.sectionPrefix), requestedPageSize, sort)
            containerId.startsWith(ARTIST_PREFIX) ->
                browseArtistPage(credential, headers, containerId.removePrefix(ARTIST_PREFIX), requestedPageSize)
            containerId.startsWith(ALBUM_PREFIX) ->
                browseAlbumTracks(credential, headers, containerId.removePrefix(ALBUM_PREFIX), requestedPageSize)
            containerId.startsWith(SEARCH_PREFIX) && searchKindOf(containerId.removePrefix(SEARCH_PREFIX)) != null -> {
                val (kind, query) = searchKindOf(containerId.removePrefix(SEARCH_PREFIX))!!
                browseSearch(credential, headers, kind, query, requestedPageSize)
            }
            containerId == PLAYLISTS_CONTAINER_ID -> browsePlaylistIndex(credential, headers, requestedPageSize)
            containerId.startsWith(PLAYLIST_PREFIX) ->
                browsePlaylistTracks(credential, headers, containerId.removePrefix(PLAYLIST_PREFIX), requestedPageSize)
            else -> {
                Log.w(TAG, "browseTracks: unrecognized containerId shape (server=$serverId)")
                emit(BrowsePageResult.Error(cause = "This folder could not be found.", isAuthRequired = false, realm = null))
            }
        }
    }

    /**
     * This collector, decorated so the "Server Playlists" folder leads the first page of a view root
     * when this lane supports playlists (see [FirstPageFolderDecorator]); the receiver itself when it does
     * not. The prepend lives at the root call sites, not inside [sweepRows]: the paging core builds and
     * counts no folder.
     */
    private fun FlowCollector<BrowsePageResult>.withPlaylistsFolder(): FlowCollector<BrowsePageResult> =
        if (supportsPlaylists()) FirstPageFolderDecorator(this, PLAYLISTS_FOLDER) else this

    /**
     * The music sections ([PlexApiClient.getSections] filtered to `type == "artist"`, one per key), or
     * null after emitting the failure.
     */
    private suspend fun FlowCollector<BrowsePageResult>.musicSections(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
    ): List<PlexSection>? {
        val sections = try {
            withTransferWork { client.getSections(headers) }
        } catch (e: Exception) {
            if (e !is PlexApiException && e !is IOException) throw e
            emit(mapFailureToBrowsePageResult(e, credential, Gathered()))
            return null
        }
        return sections.filter { it.type == "artist" }.distinctBy { it.key }.also { learnSectionCount(it.size) }
    }

    /** True once a view root's own read found several music sections: those roots then list one row per section. */
    @Volatile private var severalSections: Boolean = false

    private val answersRevision = MutableStateFlow(0)

    /** Keeps whether the music sections are several, and changes [answersRevision] when that changes. */
    private fun learnSectionCount(count: Int) {
        val several = count > 1
        if (several != severalSections) {
            severalSections = several
            answersRevision.update { it + 1 }
        }
    }

    /** Whether [containerId] is a view root that lists one row per music section (several sections known). */
    private fun isSectionRowsRoot(containerId: String): Boolean =
        severalSections && viewOf(containerId)?.rootId == containerId

    /**
     * Changes when [learnSectionCount] finds the music sections to be several or not: the view roots' answers
     * ([sortCapabilities], [clientSortCapabilities], [containersHeader], [gatheredSort]) change with it.
     */
    public override fun answersRevision(): StateFlow<Int> = answersRevision

    /**
     * A view root. One music section runs the view inside it ([browseSection]); several list one row per
     * section (`"<section prefix><key>"`), each opening the view inside that section; none completes empty.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseViewRoot(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        view: PlexView,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val sections = musicSections(credential, headers) ?: return
        if (sections.size == 1) {
            browseSection(credential, headers, view, sections.single().key, requestedPageSize, sort)
            return
        }
        val containers = sections.map {
            NetworkContainer(id = "${view.sectionPrefix}${it.key}", title = it.title, childCount = null)
        }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One view inside one section, paged to completion: the albums (`type=9`) and the album artists (`type=8`)
     * server-sorted by [sort], the tracks (`type=10`) gathered whole (the screen orders them, see [gatheredSort]).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseSection(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        view: PlexView,
        sectionKey: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val gathered = Gathered()
        val ended = when (view) {
            PlexView.ALBUMS -> sweepRows(credential, gathered, requestedPageSize, dirPrefix = ALBUM_PREFIX) { start, limit ->
                client.getAlbums(headers, sectionKey, start, limit, sort.toPlexAlbumSort()).toRows()
            }
            PlexView.ALBUM_ARTISTS -> sweepRows(credential, gathered, requestedPageSize, dirPrefix = ARTIST_PREFIX) { start, limit ->
                client.getArtists(headers, sectionKey, start, limit, sort.toPlexArtistSort()).toRows()
            }
            PlexView.TRACKS -> sweepRows(credential, gathered, requestedPageSize) { start, limit ->
                client.getTracks(headers, sectionKey, start, limit, PLEX_TRACK_SORT).toRows()
            }
        }
        if (ended) emit(gathered.completed())
    }

    /**
     * The Folders root. One music section lists that section's top-level folders and tracks
     * ([browseFolder]); several list one row per section (`"$SECTION_FOLDERS_PREFIX<key>"`), each opening
     * that section's listing; none completes empty.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFoldersRoot(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        val sections = musicSections(credential, headers) ?: return
        if (sections.size == 1) {
            browseFolder(credential, headers, sections.single().key, null, requestedPageSize)
            return
        }
        val containers = sections.map {
            NetworkContainer(id = "$SECTION_FOLDERS_PREFIX${it.key}", title = it.title, childCount = null)
        }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One directory of a section's file tree ([PlexApiClient.getFolder]; [query] null is the section's top
     * level), paged to completion: its subfolders first, as `"$FOLDER_PREFIX<key>:<query>"` containers, then its
     * tracks, each kind in the order the server lists it. A track the server lists that cannot be played ends the
     * sweep ([sweepRows]'s `strictTracks`), never vanishes from the listing.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFolder(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        sectionKey: String,
        query: String?,
        requestedPageSize: Int,
    ) {
        val gathered = Gathered()
        val ended = sweepRows(credential, gathered, requestedPageSize, dirPrefix = "$FOLDER_PREFIX$sectionKey:", strictTracks = true) { start, limit ->
            client.getFolder(headers, sectionKey, query, start, limit).toRows()
        }
        if (ended) emit(gathered.completed())
    }

    /**
     * The section key and the folder's query in a [FOLDER_PREFIX] container id: the section key is everything
     * before the first `:`, the query (opaque, as the server gave it) everything after it, so it round-trips
     * whatever characters it holds.
     */
    private fun folderIdParts(containerId: String): Pair<String, String> {
        val rest = containerId.removePrefix(FOLDER_PREFIX)
        return rest.substringBefore(':') to rest.substringAfter(':')
    }

    /**
     * One artist's page: the albums first ([PlexApiClient.getChildren] of the artist), then each album's
     * tracks ([PlexApiClient.getChildren] of the album, in the albums' order), each paged to completion.
     * The sweeps share one [Gathered] and end in one [BrowsePageResult.Completed]: a stop in any carries every
     * row gathered so far, and one in the albums sweep ends the page with no tracks sweep.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistPage(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        artistId: String,
        requestedPageSize: Int,
    ) {
        val gathered = Gathered()
        val albumsEnded = sweepRows(credential, gathered, requestedPageSize, dirPrefix = ALBUM_PREFIX) { start, limit ->
            client.getChildren(headers, artistId, start, limit).toRows()
        }
        if (!albumsEnded) return
        val albumIds = gathered.containers.map { it.id.removePrefix(ALBUM_PREFIX) }
        for (albumId in albumIds) {
            val tracksEnded = sweepRows(credential, gathered, requestedPageSize) { start, limit ->
                client.getChildren(headers, albumId, start, limit).toRows()
            }
            if (!tracksEnded) return
        }
        emit(gathered.completed())
    }

    /**
     * One album's tracks, paged to completion and ordered disc, then track number, then title, as the local
     * album page. The order needs the whole album, so the sweep holds its pages back and the ordered tracks
     * are emitted as one page.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumTracks(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        albumId: String,
        requestedPageSize: Int,
    ) {
        val gathered = Gathered(
            trackOrder = discTrackTitleComparator<NetworkTrack>(albumCollator(), { it.discNumber }, { it.trackNumber }, { it.title }),
        )
        val ended = sweepRows(credential, gathered, requestedPageSize, emitPages = false) { start, limit ->
            client.getChildren(headers, albumId, start, limit).toRows()
        }
        if (!ended) return
        emit(BrowsePageResult.Page(tracks = gathered.orderedTracks(), containers = emptyList()))
        emit(gathered.completed())
    }

    /** What a search id asks for, read from its tag: the songs, album artists or albums of the music sections. */
    private enum class SearchKind(val tag: String, val type: String, val dirPrefix: String?, val sort: String) {
        SONGS(SEARCH_TAG_SONGS, PlexApiClient.TYPE_TRACK, null, PLEX_TRACK_SORT),
        ALBUM_ARTISTS(SEARCH_TAG_ALBUM_ARTISTS, PlexApiClient.TYPE_ARTIST, ARTIST_PREFIX, BrowseSort.ServerDefault.toPlexArtistSort()),
        ALBUMS(SEARCH_TAG_ALBUMS, PlexApiClient.TYPE_ALBUM, ALBUM_PREFIX, BrowseSort.ServerDefault.toPlexAlbumSort()),
    }

    /** Splits the text after [SEARCH_PREFIX] into its kind and query; null when it carries no known tag. */
    private fun searchKindOf(remainder: String): Pair<SearchKind, String>? =
        SearchKind.entries.firstOrNull { remainder.startsWith(it.tag) }?.let { it to remainder.removePrefix(it.tag) }

    /**
     * Search results of one [kind]: in each music section in turn, `/all?type=&title=<query>` paged to
     * completion ([PlexApiClient.searchSection]), all under one [Gathered] and one terminal. A stop in one
     * section carries every row gathered so far and searches no later section.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseSearch(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        kind: SearchKind,
        query: String,
        requestedPageSize: Int,
    ) {
        val sections = musicSections(credential, headers) ?: return
        val gathered = Gathered()
        for (section in sections) {
            val ended = sweepRows(credential, gathered, requestedPageSize, dirPrefix = kind.dirPrefix) { start, limit ->
                client.searchSection(headers, section.key, kind.type, query, start, limit, kind.sort).toRows()
            }
            if (!ended) return
        }
        emit(gathered.completed())
    }

    /** Playlist index (`"playlists"`), paged via [PlexApiClient.getPlaylists] through the same [sweepRows] core. */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistIndex(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        requestedPageSize: Int,
    ) {
        val gathered = Gathered()
        val ended = sweepRows(credential, gathered, requestedPageSize) { start, limit ->
            client.getPlaylists(headers, start, limit).toRows()
        }
        if (ended) emit(gathered.completed())
    }

    /**
     * One playlist's tracks (`"playlist:<id>"`), paged to completion via [PlexApiClient.getPlaylistItems] in
     * SERVER ENTRY ORDER — the playlist's own order is its meaning. Mapped via the SAME
     * [toNetworkTrackSurvivors]/[toNetworkTrack] pre-open refusal path every other track-yielding branch uses
     * (one witness identity for a track seen via either entry point). A playlist may hold one track twice, so
     * its rows are keyed by their membership id ([PlexTrack.playlistItemId]), not by the track.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistTracks(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        playlistId: String,
        requestedPageSize: Int,
    ) {
        val gathered = Gathered()
        val ended = sweepRows(credential, gathered, requestedPageSize) { start, limit ->
            client.getPlaylistItems(headers, playlistId, start, limit).toRows()
        }
        if (ended) emit(gathered.completed())
    }

    /**
     * The rows gathered across the sweeps of one browse flow (see [sweepRows]). [trackOrder], when set, orders
     * the tracks it hands back ([orderedTracks]), a partial result's included.
     */
    private class Gathered(private val trackOrder: Comparator<NetworkTrack>? = null) {
        val tracks = mutableListOf<NetworkTrack>()
        val containers = mutableListOf<NetworkContainer>()

        fun orderedTracks(): List<NetworkTrack> = trackOrder?.let { tracks.sortedWith(it) } ?: tracks.toList()

        fun completed(): BrowsePageResult.Completed =
            BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = containers.size)
    }

    /** A [BrowsePageResult.PartialWithError] holding everything [gathered], or an [BrowsePageResult.Error] when it holds nothing. */
    private fun partialOrError(gathered: Gathered, cause: String): BrowsePageResult =
        if (gathered.tracks.isNotEmpty() || gathered.containers.isNotEmpty()) {
            BrowsePageResult.PartialWithError(
                tracks = gathered.orderedTracks(),
                containers = gathered.containers.toList(),
                cause = cause,
            )
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = false, realm = null)
        }

    /**
     * Shared paging core for every branch above: one offset-loop sweep of [fetch] at [requestedPageSize]
     * (clamped by [PlexApiClient.clampPageSize]), terminating on the declared total reached or an empty page (a
     * short page after the first does not terminate: a server may legitimately return fewer rows than asked
     * without that being its last page; the one exception is the unpaged first page described below). It adds what it gathers to [gathered] and emits each page (unless [emitPages] is
     * false, for a flow that orders its rows whole), and it NEVER emits [BrowsePageResult.Completed]: it returns
     * `true` when it ended cleanly, for the caller to emit the flow's one terminal (after a following sweep, if
     * any), and `false` after emitting its own [BrowsePageResult.PartialWithError]/[BrowsePageResult.Error]
     * carrying every row in [gathered]. A directory row becomes a container under [dirPrefix] (a sweep with no
     * prefix keeps no directory row).
     *
     * **Cursor and total count raw rows.** [PlexRows.rawCount] is every row the server returned, including a
     * row dropped before it reached [fetch]'s page or refused by [toNetworkTrack]; the cursor advances by it and
     * a declared total is measured against it, so a dropped row never shifts the cursor or the count.
     *
     * Rows are de-duplicated by [PlexRow.id] across the sweep before a page is emitted (a playlist's rows are
     * keyed by their membership id, so one track held twice is two rows). A non-empty page whose rows were all
     * seen ends the sweep before it is emitted ([BROWSE_SAME_ITEMS_CAUSE]). The declared total is the last one
     * any page carried; when the sweep ends and a total was declared, the raw rows gathered less the duplicates
     * must reach it, else the end is [BROWSE_STOPPED_ITEMS_CAUSE], never a completion. A first page that
     * declares no `totalSize`, echoes no `offset` and holds fewer rows than were asked for is the whole set (its
     * `size` is the total, as python-plexapi reads it); with no total otherwise, only an empty page ends the
     * sweep. The first page is emitted even when it is empty, so a decorated root shows its pinned row. With
     * [strictTracks], a track row the page lists that [toNetworkTrackSurvivors] refuses (no playable part) ends the
     * sweep with [BROWSE_STOPPED_ITEMS_CAUSE] after the page is gathered, instead of being left out of the list.
     */
    private suspend fun FlowCollector<BrowsePageResult>.sweepRows(
        credential: PlexCredentialProvider,
        gathered: Gathered,
        requestedPageSize: Int,
        dirPrefix: String? = null,
        emitPages: Boolean = true,
        strictTracks: Boolean = false,
        fetch: suspend (start: Int, limit: Int) -> PlexRows,
    ): Boolean {
        val limit = PlexApiClient.clampPageSize(requestedPageSize)
        var start = 0
        var fetchedRaw = 0
        var duplicates = 0
        var declared: Int? = null
        val seenIds = HashSet<String>()
        val canon = RepeatedValueCanon()

        while (true) {
            val page = try {
                withTransferWork { fetch(start, limit) }
            } catch (e: Exception) {
                if (e !is PlexApiException && e !is IOException) throw e
                emit(mapFailureToBrowsePageResult(e, credential, gathered))
                return false
            }

            // No-progress terminal on the raw rows' ids, BEFORE the total arm and before the page is emitted
            // or accumulated: a short page alone does not end a sweep, so a server that ignores the offset
            // and keeps re-serving the same rows must be caught here or it loops forever.
            val rowIds = page.rows.map { it.id }
            if (rowIds.isNotEmpty() && rowIds.all { it in seenIds }) {
                Log.w(TAG, "sweepRows: server repeated rows at start=$start — no progress (server=$serverId)")
                emit(partialOrError(gathered, BROWSE_SAME_ITEMS_CAUSE))
                return false
            }

            val fresh = page.rows.filter { seenIds.add(it.id) }
            duplicates += page.rows.size - fresh.size
            val containers = fresh.mapNotNull { it.toContainer(dirPrefix) }
            val survivors = fresh.filterIsInstance<PlexRow.Track>().map { it.track }.toNetworkTrackSurvivors(serverId, client, TAG)
            val tracks = survivors.map { canon.track(it.networkTrack) }
            if (emitPages) emit(BrowsePageResult.Page(tracks = tracks, containers = containers))
            gathered.containers.addAll(containers)
            gathered.tracks.addAll(tracks)
            if (survivors.isNotEmpty()) stampWitnesses(survivors)
            if (strictTracks && survivors.size < fresh.count { it is PlexRow.Track }) {
                Log.w(TAG, "sweepRows: a listed track cannot be played at start=$start (server=$serverId)")
                emit(partialOrError(gathered, BROWSE_STOPPED_ITEMS_CAUSE))
                return false
            }

            fetchedRaw += page.rawCount
            page.total?.let { declared = it }
            if (declared == null && start == 0 && page.offset == null && page.rawCount < limit) {
                declared = page.size ?: page.rawCount
            }
            val total = declared
            // Only a declared total reached, or a truly empty raw page, ends the sweep; the declared total
            // may come from the unpaged first page above, never from a short page after the first.
            if ((total != null && fetchedRaw >= total) || page.rawCount == 0) {
                if (total != null && fetchedRaw - duplicates < total) {
                    Log.w(TAG, "sweepRows: gathered ${fetchedRaw - duplicates} of $total (server=$serverId)")
                    emit(partialOrError(gathered, BROWSE_STOPPED_ITEMS_CAUSE))
                    return false
                }
                return true
            }
            start += page.rawCount
        }
    }

    /** Witness stamp site — see class KDoc "Witness stamping". No-op
     *  when [witnessDao] is null. [survivors] is [toNetworkTrackSurvivors]'s
     *  own output — [toNetworkTrack] is the SOLE refusal-condition owner
     *  : this method does not re-derive its own
     *  "does this track have a witness-worthy locator" guard, so there is no
     *  parallel-condition drift between this site's own
     *  `media?.part == null` check and [toNetworkTrack]'s stricter
     *  `part?.key == null` refusal (a structurally-permitted `Part` element
     *  with a `null`/absent `key` would be REFUSED by browse yet still
     *  STAMPED a witness row with `locatorPath = null` — a witness-store
     *  integrity seam for a track with no stream URI at all). The locator is
     *  [PlexPart.key], the stream path; [PlexPart.file] feeds only the track's file name.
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
        gathered: Gathered,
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
        return if (gathered.tracks.isNotEmpty() || gathered.containers.isNotEmpty()) {
            partialOrError(gathered, cause)
        } else {
            BrowsePageResult.Error(cause = cause, isAuthRequired = isAuthRequired, realm = null)
        }
    }

    /**
     * The SERVER tier ([LibrarySource.sortCapabilities]): the Albums view ([ROOT_CONTAINER_ID], and inside a
     * section [ALBUMS_SECTION_PREFIX]) and the Album Artists view ([ALBUM_ARTISTS_CONTAINER_ID], and
     * [ARTISTS_SECTION_PREFIX]) honor a `sort=` parameter on `/all` ([ALBUM_SORTABLE_KEYS],
     * [ARTIST_SORTABLE_KEYS]); every other id is [emptySet], named here so no id falls to a default.
     * [PlexApiClient.getChildren] (an artist's albums, an album's tracks) and a section's track listing do not
     * reliably honor `sort=`, so those sort on the phone ([clientSortCapabilities]) or keep their own order.
     * A view root that lists one row per music section ([isSectionRowsRoot]) is [emptySet] too: its rows have
     * no order to choose.
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> = when (viewOf(containerId).takeUnless { isSectionRowsRoot(containerId) }) {
        PlexView.ALBUMS -> ALBUM_SORTABLE_KEYS
        PlexView.ALBUM_ARTISTS -> ARTIST_SORTABLE_KEYS
        PlexView.TRACKS -> emptySet()
        null -> emptySet()
    }

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]): the containers [sortCapabilities] does not
     * claim, each named here, never both tiers for one id.
     *
     * - The Albums and Album Artists views and their section containers: [emptySet], already server-tier.
     * - A view root that lists one row per music section ([isSectionRowsRoot], when the server has several):
     *   [emptySet], its rows have no order to choose.
     * - The Tracks view ([TRACKS_CONTAINER_ID], [TRACKS_SECTION_PREFIX]), an artist's page ([ARTIST_PREFIX])
     *   and search results ([SEARCH_PREFIX]): the full native candidate set ([CLIENT_SORTABLE_KEYS]). Each is
     *   accumulated whole before a client re-sort runs (the caller's completeness gate), and a search is paged
     *   to its true total, so a re-sort over it is honest.
     * - A folder listing ([FOLDERS_CONTAINER_ID], [SECTION_FOLDERS_PREFIX], [FOLDER_PREFIX]): [FOLDER_SORTABLE_KEYS],
     *   the folder sort's own choices; the caller prunes the ones its rows carry no field for.
     * - [ALBUM_PREFIX]: [emptySet]. An album's tracks keep disc, track number and title order, with no sort control.
     * - [PLAYLISTS_CONTAINER_ID]: [PLAYLISTS_INDEX_SORTABLE_KEYS] ([BrowseSort.TITLE]): playlist rows carry no
     *   artist/album/album-artist axis at all (a playlist is a list of tracks, not a music-catalog entity).
     * - [PLAYLIST_PREFIX]: [emptySet]; a playlist's authored order IS its meaning, and a re-sort would erase it.
     *   The chip hides because both tiers are empty (`NetworkBrowseSort.shouldShowSortChip` union rule).
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = when {
        isSectionRowsRoot(containerId) -> emptySet()
        viewOf(containerId) == PlexView.TRACKS ||
            containerId.startsWith(ARTIST_PREFIX) ||
            isSearchContainer(containerId) -> CLIENT_SORTABLE_KEYS
        isFolderListing(containerId) -> FOLDER_SORTABLE_KEYS
        viewOf(containerId) != null -> emptySet()
        containerId.startsWith(ALBUM_PREFIX) -> emptySet()
        containerId == PLAYLISTS_CONTAINER_ID -> PLAYLISTS_INDEX_SORTABLE_KEYS
        containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        else -> emptySet()
    }

    /**
     * Plex's `/library/sections/{key}/all?title=` filter is consumed by this class's own [browseSearch]
     * branch, one request kind per view.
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

    private val browseViewOffers = MutableStateFlow(
        mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Live(ROOT_CONTAINER_ID),
            LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live(ALBUM_ARTISTS_CONTAINER_ID),
            LibraryViewMode.ARTISTS to ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES),
            LibraryViewMode.TRACKS to ViewOffer.Live(TRACKS_CONTAINER_ID),
            // Without a dossier the check can never run or be recorded.
            LibraryViewMode.FOLDERS to
                if (dossierDao == null) ViewOffer.Greyed(GreyedReason.UNANSWERED) else ViewOffer.Checking,
        ),
    )

    /**
     * The Folders check. `/folder` is not in Plex's published API, so the view is offered only once a
     * server has answered it: the first music section whose call lists a folder or a track makes it live, and a server whose
     * every music section refuses it (a 403 or 404) greys it [GreyedReason.NO_FOLDERS_LISTED]; either verdict is
     * recorded, so later sessions start from it and the server is not asked again. A server that answers but
     * lists nothing (an account with content restrictions is shown an empty folder view) and a server with no
     * music section are undecided: nothing is recorded, the view is greyed [GreyedReason.NO_FOLDERS_LISTED] and
     * the next visit to a view root asks again. A transport or server fault is unanswered: nothing is recorded,
     * the view is greyed [GreyedReason.UNANSWERED] and the next visit asks again. A credential rejection goes through
     * [mapFailureToBrowsePageResult] for its trigger, and a trust fault is not an answer either (it propagates).
     */
    private val foldersCheck = ViewCheck<PlexCredentialProvider>(
        view = LibraryViewMode.FOLDERS,
        endpointClass = ENDPOINT_CLASS_FOLDERS,
        liveRootId = FOLDERS_CONTAINER_ID,
        notCapableReason = GreyedReason.NO_FOLDERS_LISTED,
        undecidedReason = GreyedReason.NO_FOLDERS_LISTED,
        probe = ::probeFolders,
    )

    /**
     * `/folder` asked of the music sections in turn, one size-1 call each (a 403 or 404 counts as a refusal only when
     * the `/folder` response itself gave it; one from hydrating its stub rows adds nothing showable and no refusal), stopping at the first that lists a
     * folder or track (true). A section that parses but lists nothing we can show (no rows, or only rows that are
     * neither a folder nor a track) is not an answer: a server answers an account with
     * content restrictions an empty folder view. A credential rejection or a trust fault is thrown at once; any
     * other fault with no section having listed a row is thrown after the last section (the check is then
     * unanswered). Otherwise every section refusing (a 403 or 404) is false, and anything else (no music
     * section, or every section that answered listing nothing, with or without refusals) is null.
     */
    private suspend fun probeFolders(credential: PlexCredentialProvider): Boolean? {
        val headers = credential.currentHeaders()
        val sections = client.getSections(headers).filter { it.type == "artist" }.distinctBy { it.key }
        if (sections.isEmpty()) return null
        var fault: Exception? = null
        var refused = 0
        for (section in sections) {
            try {
                val stubs = client.getFolderStubs(headers, section.key, null, 0, 1)
                val page = try {
                    client.hydrateFolderStubs(headers, stubs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is PlexApiException.OpsFailure && (e.httpCode == 403 || e.httpCode == 404) && !isTrustFault(e)) {
                        // The hydrate call's refusal is not the section's: its stubs show nothing and refuse
                        // nothing; its folder rows still count.
                        stubs.copy(tracks = emptyList())
                    } else {
                        throw e
                    }
                }
                if (page.directories.size + page.tracks.size > 0) return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A trust fault arrives as an OpsFailure with a TLS cause, so it is tested before the refusals.
                if (e is PlexApiException.AuthRejected || isTrustFault(e)) throw e
                if (e is PlexApiException.OpsFailure && (e.httpCode == 403 || e.httpCode == 404)) refused++ else fault = fault ?: e
            }
        }
        fault?.let { throw it }
        return if (refused == sections.size) false else null
    }

    /** The credential provider the last browse call ran under; a re-sign-in registers a new one. */
    private val lastBrowseCredential = java.util.concurrent.atomic.AtomicReference<PlexCredentialProvider?>(null)

    /**
     * A re-sign-in registers a new [PlexCredentialProvider] and clears the recorded Folders row; this source
     * outlives it, so a Folders offer settled before it is returned to [ViewOffer.Checking] when a browse call
     * first runs under the new provider, and the next view-root visit settles it fresh (a live offer would
     * otherwise be kept through an undecided check). Without a dossier the offer is never checked, so it stays.
     */
    private fun returnFoldersToUnchecked(credential: PlexCredentialProvider) {
        val previous = lastBrowseCredential.getAndSet(credential)
        if (previous != null && previous !== credential && dossierDao != null) {
            viewCheckRunner.setOffer(LibraryViewMode.FOLDERS, ViewOffer.Checking)
        }
    }

    /** The read-or-probe of this server's Folders row and the offer settled from it (see [ViewCheckRunner]). */
    private val viewCheckRunner = ViewCheckRunner<PlexCredentialProvider>(
        serverId = serverId,
        lane = ServerLane.PLEX,
        dossierDao = dossierDao,
        probeScope = probeScope,
        browseSession = browseSession,
        offers = browseViewOffers,
        tag = TAG,
        isAuthFault = { it is PlexApiException.AuthRejected },
        onFailure = { e, credential -> mapFailureToBrowsePageResult(e, credential, Gathered()) },
    )

    init {
        // A recorded row decides the offer before any visit opens; an absent row leaves it checking until a
        // visit's check settles it.
        viewCheckRunner.applyRecordedVerdicts(listOf(foldersCheck))
    }

    /**
     * Albums ([ROOT_CONTAINER_ID]), Album Artists ([ALBUM_ARTISTS_CONTAINER_ID]) and Tracks
     * ([TRACKS_CONTAINER_ID]) are always live on this lane: each root reads the music sections when browsed
     * and shows its view directly for one section, or one row per section for several ([browseViewRoot]).
     * Artists is greyed ([GreyedReason.NO_PERFORMER_ROLES]): Plex does not separate performers from other
     * credits. Folders ([FOLDERS_CONTAINER_ID]) follows [foldersCheck]: [ViewOffer.Checking] until the
     * server answers a `/folder` call or a recorded row decides it, then live, greyed
     * [GreyedReason.NO_FOLDERS_LISTED] (the server refused the call, listed nothing, or has no music section) or greyed
     * [GreyedReason.UNANSWERED] (the check got no answer, and always without a dossier).
     */
    public override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = browseViewOffers

    /**
     * The Album Artists view and an album artist search list artists; the Albums view, an artist's page and an
     * album search list albums; a view root that lists one row per music section ([isSectionRowsRoot]) is
     * [ContainersHeader.LIBRARIES]; every other container is [ContainersHeader.FOLDERS].
     */
    public override fun containersHeader(containerId: String): ContainersHeader = when {
        isSectionRowsRoot(containerId) -> ContainersHeader.LIBRARIES
        viewOf(containerId) == PlexView.ALBUMS -> ContainersHeader.ALBUMS
        viewOf(containerId) == PlexView.ALBUM_ARTISTS -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUM_ARTISTS") -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUMS") -> ContainersHeader.ALBUMS
        containerId.startsWith(ARTIST_PREFIX) -> ContainersHeader.ALBUMS
        else -> ContainersHeader.FOLDERS
    }

    /**
     * The Tracks view (the root and a section's), an artist's page, and a song or album-artist search are
     * gathered whole, then shown in title order. The Albums and Album Artists views and an album search are not
     * gathered, and neither is a view root that lists one row per music section ([isSectionRowsRoot]).
     */
    public override fun gatheredSort(containerId: String): BrowseSort? =
        if ((viewOf(containerId) == PlexView.TRACKS && !isSectionRowsRoot(containerId)) ||
            isArtistPage(containerId) || isGatheredSearch(containerId)
        ) {
            BrowseSort.TITLE
        } else {
            null
        }

    /** A song or album-artist search: the searches whose results are gathered whole. */
    private fun isGatheredSearch(containerId: String): Boolean =
        containerId.startsWith(SEARCH_PREFIX) &&
            searchKindOf(containerId.removePrefix(SEARCH_PREFIX))?.first.let { it != null && it != SearchKind.ALBUMS }

    /** An album search opens in title order, the order the Title sort gives. */
    public override fun defaultClientSort(containerId: String): BrowseSort? =
        if (isSearchContainer(containerId) && !isGatheredSearch(containerId)) BrowseSort.TITLE else null

    /** An artist's page: an album artist's (`"artist:"`). */
    public override fun isArtistPage(containerId: String): Boolean = containerId.startsWith(ARTIST_PREFIX)

    /** One album's tracks page (`"album:"`). */
    public override fun isAlbumPage(containerId: String): Boolean = containerId.startsWith(ALBUM_PREFIX)

    /** A folder listing: the Folders root, one section's top level, or a folder. */
    public override fun isFolderListing(containerId: String): Boolean =
        containerId == FOLDERS_CONTAINER_ID ||
            containerId.startsWith(SECTION_FOLDERS_PREFIX) ||
            containerId.startsWith(FOLDER_PREFIX)

    /** Why a folder walk stopped: the [reason] a failed sweep of one directory carried. */
    private class FolderWalkStop(val reason: String) : Exception(reason)

    /**
     * One directory read whole for the folder walk: its subfolders and tracks, paged to completion
     * ([sweepRows], which stamps the tracks). Any sweep that does not complete stops the walk
     * ([FolderWalkStop]).
     */
    private suspend fun readFolder(
        credential: PlexCredentialProvider,
        headers: Map<String, String>,
        sectionKey: String,
        query: String?,
    ): FolderListing<NetworkTrack> {
        val gathered = Gathered()
        var failure: String? = null
        flow<BrowsePageResult> {
            sweepRows(credential, gathered, PlexApiClient.MAX_PAGE_SIZE, dirPrefix = "$FOLDER_PREFIX$sectionKey:", emitPages = false, strictTracks = true) { start, limit ->
                client.getFolder(headers, sectionKey, query, start, limit).toRows()
            }
        }.collect { result ->
            when (result) {
                is BrowsePageResult.PartialWithError -> failure = result.cause
                is BrowsePageResult.Error -> failure = result.cause
                is BrowsePageResult.Page, is BrowsePageResult.Completed -> Unit
            }
        }
        failure?.let { throw FolderWalkStop(it) }
        return FolderListing(gathered.containers.map { FolderEntry(it.id, it.title) }, gathered.tracks)
    }

    /**
     * The whole tree under a section's top level or a folder ([walkFolderTree]): its own tracks, then each
     * subfolder's, depth-first, every level's subfolders by name, one directory read at a time, each folder and
     * track taken once, no cap. That walk order is the order of tracks the caller's own ordering leaves tied: the
     * screen plays the tree by file name, or shuffled. The walk runs off the caller's thread. Any directory whose
     * read does not complete (a fault, a repeated page, a short list, a track that cannot be played) and any
     * other exception ends the walk as [FolderTreeResult.Failed] with no track. Null for the Folders root and for
     * any other container.
     */
    public override suspend fun folderTreeTracks(
        containerId: String,
        onProgress: (Int) -> Unit,
    ): FolderTreeResult? {
        if (containerId == FOLDERS_CONTAINER_ID || !isFolderListing(containerId)) return null
        val credential = CredentialProviderRegistry.lookup(serverId) as? PlexCredentialProvider
            ?: return FolderTreeResult.Failed("This server's credentials are not available.")
        val headers = credential.currentHeaders()
        val tracks = try {
            withContext(Dispatchers.Default) {
                if (containerId.startsWith(SECTION_FOLDERS_PREFIX)) {
                    val sectionKey = containerId.removePrefix(SECTION_FOLDERS_PREFIX)
                    walkFolderTree(
                        collator = albumCollator(),
                        rootId = null,
                        fetchRoot = { readFolder(credential, headers, sectionKey, null) },
                        fetchDirectory = { id -> folderIdParts(id).let { (key, query) -> readFolder(credential, headers, key, query) } },
                        songId = { it.id },
                        onProgress = onProgress,
                    )
                } else {
                    val (sectionKey, rootQuery) = folderIdParts(containerId)
                    walkFolderTree(
                        collator = albumCollator(),
                        rootId = containerId,
                        fetchRoot = { readFolder(credential, headers, sectionKey, rootQuery) },
                        fetchDirectory = { id -> folderIdParts(id).let { (key, query) -> readFolder(credential, headers, key, query) } },
                        songId = { it.id },
                        onProgress = onProgress,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FolderWalkStop) {
            return FolderTreeResult.Failed(e.reason)
        } catch (e: Exception) {
            val failure = mapFailureToBrowsePageResult(e, credential, Gathered())
            return FolderTreeResult.Failed((failure as? BrowsePageResult.Error)?.cause ?: "The server could not be reached.")
        }
        return FolderTreeResult.Tracks(tracks)
    }

    /**
     * The search id for [query] issued from [view]: the [SEARCH_PREFIX] followed by a kind tag and the query.
     * Folders has no search of its own and uses the song form; the Artists view (greyed on this lane) has no
     * performers to search and uses the album artist form.
     */
    public override fun searchContainerId(query: String, view: LibraryViewMode): String {
        val tag = when (view) {
            LibraryViewMode.TRACKS, LibraryViewMode.FOLDERS -> SEARCH_TAG_SONGS
            LibraryViewMode.ARTISTS, LibraryViewMode.ALBUM_ARTISTS -> SEARCH_TAG_ALBUM_ARTISTS
            LibraryViewMode.ALBUMS -> SEARCH_TAG_ALBUMS
        }
        return "$SEARCH_PREFIX$tag$query"
    }

    /** The 1-arg form is the songs form, so every id this lane builds is tagged. */
    public override fun searchContainerId(query: String): String = "$SEARCH_PREFIX$SEARCH_TAG_SONGS$query"

    /** See [LibrarySource.isSearchContainer] — this lane's own [SEARCH_PREFIX]. */
    public override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith(SEARCH_PREFIX)

    // isPlaylistsContainer is not overridden.
    // [PLAYLISTS_CONTAINER_ID] is the literal `"playlists"`, so this
    // lane inherits [LibrarySource.isPlaylistsContainer]'s default
    // (`containerId == "playlists"`) unchanged; see that KDoc for the census.

    public companion object {
        /** Root containerId — the Albums view. Mirrors DLNA's/Subsonic's `"0"` root convention. */
        public const val ROOT_CONTAINER_ID: String = "0"

        /** Sentinel containerId for the Album Artists view. */
        public const val ALBUM_ARTISTS_CONTAINER_ID: String = "albumartists"

        /** Sentinel containerId for the Folders root. */
        public const val FOLDERS_CONTAINER_ID: String = "folders"

        /** containerId prefix for one music section's top-level folder listing (a server with several): `"sectionfolders:<key>"`. */
        internal const val SECTION_FOLDERS_PREFIX: String = "sectionfolders:"

        /** containerId prefix for one folder: `"folder:<section key>:<query>"`, the query of the folder row's key as received. */
        internal const val FOLDER_PREFIX: String = "folder:"

        /**
         * `endpointClass` of the dossier row that records whether this server answers a `/folder` call;
         * `rangeSupported` carries answers or refuses, and an absent row is unknown. Written by [ViewCheckRunner.readOrProbe].
         */
        public const val ENDPOINT_CLASS_FOLDERS: String = "plex-folders"

        /** Sentinel containerId for the Tracks view. */
        public const val TRACKS_CONTAINER_ID: String = "tracks"

        /** containerId prefixes for one music section's Albums, Album Artists and Tracks views: `"sectionalbums:<key>"` and its siblings. */
        internal const val ALBUMS_SECTION_PREFIX: String = "sectionalbums:"
        internal const val ARTISTS_SECTION_PREFIX: String = "sectionartists:"
        internal const val TRACKS_SECTION_PREFIX: String = "sectiontracks:"

        internal const val ARTIST_PREFIX: String = "artist:"
        internal const val ALBUM_PREFIX: String = "album:"

        /** Sentinel containerId for the server-playlists index entry point. */
        public const val PLAYLISTS_CONTAINER_ID: String = "playlists"

        /** containerId prefix for one playlist's own track listing.
         *  Round-trip discipline mirrors
         *  [ARTIST_PREFIX]/[ALBUM_PREFIX]. */
        internal const val PLAYLIST_PREFIX: String = "playlist:"

        /** The synthetic root-folder row.
         *  See [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
         *  own `PLAYLISTS_FOLDER` KDoc for the shared shape discipline. */
        private val PLAYLISTS_FOLDER = NetworkContainer(id = PLAYLISTS_CONTAINER_ID, title = "Server Playlists", childCount = null)

        /** containerId prefix for the search entry point. The remainder after it is a kind tag
         *  ([SEARCH_TAG_SONGS] and its siblings) and then the literal search query string. */
        public const val SEARCH_PREFIX: String = "search:"

        private const val SEARCH_TAG_SONGS: String = "t:"
        private const val SEARCH_TAG_ALBUM_ARTISTS: String = "aa:"
        private const val SEARCH_TAG_ALBUMS: String = "al:"

        private const val TAG = "PlexLibrarySource"

        /**
         * [BrowseSort] subset [sortCapabilities] offers for the Albums view (`/all?type=9`): title, the album
         * artist (`artist.titleSort`) and recently added. ALBUM is EXCLUDED: an album row's own title is the
         * album title, so it would map to the same ordering as TITLE. The values are Plex's documented
         * `/all` sorts for albums, not yet witnessed against a live server.
         */
        private val ALBUM_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] subset [sortCapabilities] offers for a section's artist index
         * (`/all?type=8`):
         * limited to the orderings [toPlexArtistSort] produces at this scope. ARTIST and ALBUM_ARTIST are both
         * DROPPED — each maps to the identical value as TITLE (this is an artist-index listing, so the artist
         * axes and the name read the same field), so offering them would let a listener pick one expecting a
         * different ordering from Title and see no change.
         */
        private val ARTIST_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ALBUM,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers for the Tracks view, an artist's page and
         * search results. These containers' [NetworkTrack]/[NetworkContainer] instances
         * genuinely carry every field this set names (subject to the
         * caller's own actual-data prune — see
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
         *  [PLAYLISTS_CONTAINER_ID]:
         *  TITLE only. See [clientSortCapabilities]'s own KDoc. */
        private val PLAYLISTS_INDEX_SORTABLE_KEYS: Set<BrowseSort> = setOf(BrowseSort.TITLE)
    }
}

/**
 * One row of a page as the sweep sees it: a directory (an artist or album), a playlist, or a track. Its [id] is
 * the key rows are de-duplicated by: the `ratingKey`, or a playlist track's membership id.
 */
private sealed interface PlexRow {
    val id: String

    class Directory(val ref: PlexDirectoryRef) : PlexRow {
        // Folder rows carry a token, not a ratingKey; the prefix keeps one kind of row from shadowing another's id.
        override val id: String get() = "directory:${ref.ratingKey}"
    }

    class Playlist(val ref: PlexPlaylistRef) : PlexRow {
        override val id: String get() = ref.ratingKey
    }

    class Track(val track: PlexTrack) : PlexRow {
        override val id: String get() = track.playlistItemId ?: track.ratingKey
    }
}

/** One page for the sweep: its [rows], the [rawCount] the server returned, its declared [total], echoed [offset] and [size]. */
private class PlexRows(val rows: List<PlexRow>, val rawCount: Int, val total: Int?, val offset: Int?, val size: Int?)

private fun PlexItemsPage.toRows(): PlexRows = PlexRows(
    rows = directories.map { PlexRow.Directory(it) } + tracks.map { PlexRow.Track(it) },
    rawCount = rawCount,
    total = totalSize,
    offset = offset,
    size = size,
)

private fun PlexPlaylistsPage.toRows(): PlexRows = PlexRows(
    rows = playlists.map { PlexRow.Playlist(it) },
    rawCount = rawCount,
    total = totalSize,
    offset = offset,
    size = size,
)

/**
 * The container a row opens: a directory under [dirPrefix] (null when the sweep keeps no directory), or a
 * playlist; null for a track.
 */
private fun PlexRow.toContainer(dirPrefix: String?): NetworkContainer? = when (this) {
    is PlexRow.Directory -> dirPrefix?.let { prefix ->
        // albumArtist/addedAt thread through from PlexDirectoryRef whenever the row genuinely
        // carries them (album rows: parentTitle/addedAt; a top-level artist row's albumArtist is
        // honestly null, no parent of its own). addedAt converts Plex's native epoch-SECONDS to
        // epoch milliseconds (× 1000), mirroring PlexTrack's own conversion.
        NetworkContainer(
            id = "$prefix${ref.ratingKey}",
            title = ref.title,
            childCount = ref.childCount,
            albumArtist = ref.albumArtist,
            dateAddedEpochMs = ref.addedAt?.let { sec -> sec * 1000L },
        )
    }
    is PlexRow.Playlist -> ref.toContainer()
    is PlexRow.Track -> null
}

/** The `sort=` of a track listing: an order Plex pages stably (every sort here ends in an id, see [toPlexAlbumSort]). */
private const val PLEX_TRACK_SORT: String = "track.id"

/**
 * Maps [BrowseSort] onto Plex's own `sort=` vocabulary for an ALBUM listing (`/all?type=9`). Each sort is
 * qualified by its type (`album.titleSort`, `artist.titleSort`, as python-plexapi's `sort=` examples write
 * them) and ends in the row's id, so rows that tie on the sort key keep one order between pages and a paged
 * sweep neither repeats nor skips a row. [BrowseSort.ServerDefault] and the title orders sort by title;
 * [BrowseSort.RECENT] by newest added. Unwitnessed against a live server.
 */
private fun BrowseSort.toPlexAlbumSort(): String = when (this) {
    // TRACK, FILENAME and OLDEST are client-only orders; no server sort is offered them.
    BrowseSort.ServerDefault, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST,
    BrowseSort.TITLE, BrowseSort.ALBUM,
    -> "album.titleSort,album.id"
    BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST -> "artist.titleSort,album.titleSort,album.id"
    BrowseSort.RECENT -> "album.addedAt:desc,album.id"
}

/**
 * The same for an ARTIST listing (`/all?type=8`): both lane-neutral artist axes read `artist.titleSort`,
 * [BrowseSort.ALBUM] orders by the artist's albums, [BrowseSort.RECENT] by newest added; each ends in the artist's id.
 */
private fun BrowseSort.toPlexArtistSort(): String = when (this) {
    BrowseSort.ServerDefault, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST,
    BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST,
    -> "artist.titleSort,artist.id"
    BrowseSort.ALBUM -> "album.titleSort,artist.id"
    BrowseSort.RECENT -> "artist.addedAt:desc,artist.id"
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
        trackNumber = index,
        discNumber = parentIndex,
        fileName = serverPathBasename(part.file),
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
 * (the sweep of every track-yielding branch)
 * reads output-then-stamp from the SAME filtered set, never two independently
 * derived ones.
 */
private fun List<PlexTrack>.toNetworkTrackSurvivors(serverId: String, client: PlexApiClient, tag: String): List<PlexTrackSurvivor> =
    mapNotNull { track -> track.toNetworkTrack(serverId, client, tag)?.let { PlexTrackSurvivor(track, it) } }
