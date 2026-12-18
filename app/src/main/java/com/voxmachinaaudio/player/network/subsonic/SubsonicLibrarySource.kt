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

package com.voxmachinaaudio.player.network.subsonic

import android.util.Log
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.FirstPageFolderDecorator
import com.voxmachinaaudio.player.network.library.FolderTreeResult
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import com.voxmachinaaudio.player.network.library.parseIso8601ToEpochMs
import com.voxmachinaaudio.player.network.library.stampNetworkTrack
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.NetworkOpenGuard
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException

/**
 * [LibrarySource] implementation for the Subsonic/OpenSubsonic REST API. The second
 * [LibrarySource] implementation after [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]
 * (DLNA/UPnP) — mirrors that class's incremental-[Flow], typed-failure,
 * no-silent-error discipline (`charter.§I.1`) over a wholly different wire
 * protocol (JSON envelopes, not SOAP; a two-level ID3 tree, not a single
 * recursive container namespace).
 *
 * **Credential resolution.** This class is constructed with only
 * [serverId] and [friendlyName] plus a bare [SubsonicApiClient] — no
 * credential is injected directly. Every [browseTracks] collection resolves
 * its [SubsonicCredentialProvider] fresh, per collection, via
 * [CredentialProviderRegistry.lookup]; a `null` or non-Subsonic entry is a
 * typed [BrowsePageResult.Error] (`isAuthRequired = true`), never a thrown
 * exception or a silently empty page. This mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s own
 * resolve-by-serverId posture and keeps "engine layers pass only serverId"
 * true of this class too, even though it sits in `network.library`
 * rather than `network.stream`.
 *
 * **containerId scheme.**
 * Subsonic's ID3 tree has two independent entry points and this class exposes
 * both under a single [browseTracks] contract via a documented containerId
 * convention (opaque server-native strings from [NetworkContainer.id] are
 * round-tripped back into this method by the browsing UI, exactly as for DLNA
 * object ids — but unlike DLNA's single namespace, Subsonic's artist/album ids
 * are NOT guaranteed globally unique against each other, so a lane-specific
 * type prefix is load-bearing here, not cosmetic):
 * - [LibrarySource.browseTracks] root ([ROOT_CONTAINER_ID], `"0"` — mirrors
 *   [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]'s
 *   DLNA root convention): the flat album sweep. Pages
 *   [SubsonicApiClient.getAlbumList2] with an offset loop (client-side size
 *   clamp already enforced inside that method; this class does not
 *   re-clamp), emitting each page's albums as [NetworkContainer]s
 *   (`"$ALBUM_PREFIX<id>"`). No tracks at this level — see "resolve tracks"
 *   below.
 * - [ARTISTS_CONTAINER_ID] (`"artists"`): the artist index, single-shot via
 *   [SubsonicApiClient.getArtists] (spec-unpaged — the whole index in one
 *   call), emitted as one [BrowsePageResult.Page] of artist containers
 *   (`"$ARTIST_PREFIX<id>"`) followed by [BrowsePageResult.Completed]. The
 *   synthetic "Server Playlists" folder leads that page, as on the album
 *   sweep's first page.
 * - `"$ARTIST_PREFIX<id>"`: that artist's albums, single-shot via
 *   [SubsonicApiClient.getArtist] (spec-unpaged), emitted the same way as
 *   album containers.
 * - `"$ALBUM_PREFIX<id>"`: **resolve tracks via [SubsonicApiClient.getAlbum]**
 *   (single-shot, unpaged) — the only containerId shape that yields
 *   [NetworkTrack]s. Reachable from either the flat root sweep or the
 *   artist-index path.
 * - [PLAYLISTS_CONTAINER_ID] (`"playlists"`): the server-playlists index, single-shot via
 *   [SubsonicApiClient.getPlaylists] (spec-unpaged), emitted as one
 *   [BrowsePageResult.Page] of playlist containers (`"$PLAYLIST_PREFIX<id>"`)
 *   followed by [BrowsePageResult.Completed]. Reached from a synthetic
 *   `NetworkContainer` prepended ahead of [ROOT_CONTAINER_ID]'s own first
 *   page (see [browseAlbumSweep]'s own KDoc).
 * - `"$PLAYLIST_PREFIX<id>"`: that playlist's tracks, single-shot via
 *   [SubsonicApiClient.getPlaylist] (spec-unpaged), in SERVER ENTRY ORDER —
 *   a containerId shape (besides [ALBUM_PREFIX] and a song search) that yields
 *   [NetworkTrack]s, carrying the SAME downloads-capability dossier fork
 *   [browseAlbumTracks] does.
 * - `"$SEARCH_PREFIX<tag><query>"`: a `search3.view` search for ONE kind of result,
 *   chosen by the tag (`t:` songs, `ar:` artists, `aa:` album artists, `al:` albums),
 *   paged to completion (see [browseSearch], [sweepSearch3]). Songs yield [NetworkTrack]s; the other
 *   kinds yield artist or album [NetworkContainer]s.
 * - [PERFORMERS_CONTAINER_ID] (`"performers"`): the Artists root, every artist row of the empty
 *   query that is marked with the `artist` role (see [browsePerformersRoot]); each row opens as
 *   `"$PERFORMER_PREFIX..."`, that artist's page ([browsePerformerAlbums]): every song credited to
 *   them and the albums those songs belong to, from one sweep. Its albums are plain `"$ALBUM_PREFIX<id>"`
 *   containers, so an album opens whole. None of these routes through `getArtist`.
 * - [TRACKS_CONTAINER_ID] (`"tracks"`): the tracks root (see [browseTracksRoot]). On a
 *   server that pages the quoted empty query it lists every song, gathered by the same
 *   paged sweep as a song search; otherwise it lists only the Server Playlists folder
 *   and search finds songs.
 * - [FOLDERS_CONTAINER_ID] (`"folders"`): the Folders root (see [browseFoldersRoot]): the top-level
 *   directories of the one music folder, or one `"musicfolder:<id>"` row per music folder when
 *   there are several. Each directory is a `"dir:<id>"` container whose listing mixes child
 *   directories and tracks ([browseFolderListing]); none of these pages.
 *
 * This two-entry-point shape (flat "Albums" via [ROOT_CONTAINER_ID], grouped
 * "Artists" via [ARTISTS_CONTAINER_ID]) mirrors how Subsonic clients
 * conventionally present the ID3 tree; UI surfacing may reshape the
 * entry-point presentation without touching this browsing contract.
 *
 * **Byte-honesty.** The rule is "streaming = download-first, format=raw fallback,
 * byte-witness ALWAYS." `download.view` is the PRIMARY fetch and
 * the LIKELIEST untranscoded path — the Subsonic spec's own prose calls it
 * "original media data without transcoding" — but no endpoint on any server
 * is TRUSTED on that documentation alone: field evidence (Navidrome's
 * `AutoTranscodeDownload` config) shows `download.view` itself can be
 * transcoded server-side when so configured, contrary to spec prose.
 * `stream.view?format=raw` is the FALLBACK for servers/paths that do not
 * expose `download.view` at all. **The byte-witness at open — reading the
 * actual bytes that land, never trusting an endpoint name — is the
 * guarantee; it is what makes either endpoint safe to use.**
 * **The save-to-device DOWNLOADS FEATURE is dormant**
 * ([com.voxmachinaaudio.player.audio.download] — `NetworkDownloadStream`),
 * NOT Subsonic's `download.view` endpoint — an unrelated
 * concern (writing a file to local storage for offline playback vs. this
 * class's in-memory streaming fetch). This class therefore builds every
 * [NetworkTrack.uri] from [SubsonicApiClient.buildDownloadUrl] (primary).
 * [SubsonicApiClient.buildStreamUrl]
 * (`format=raw`) is the documented fallback for servers where `download.view`
 * misbehaves — **the fallback trigger is dossier-driven and lands with bench
 * evidence; this class does not yet implement it** (an explicit open seam,
 * not speculative retry machinery). If a future bench proves `download.view`
 * unreliable against some server, wiring that fallback at the single call
 * site below is the entire fix.
 *
 * **Advertised.SourceFile / transcodeDeclared.** Every
 * [NetworkTrack] this class produces carries [Advertised.SourceFile] built
 * from the Subsonic `Child` (here, [SubsonicSong]) `suffix`/`contentType`/
 * `transcodedContentType`/`transcodedSuffix` fields verbatim — SOURCE-FILE
 * catalog truth, never the `stream` endpoint's negotiated response (see
 * [Advertised.SourceFile] KDoc). [Advertised.SourceFile.transcodeDeclared]
 * is therefore correctly computed for every mapped track. **Pre-open
 * admission consuming that seam is an OPEN SEAM this class does not close**:
 * this lane's surface is `network.subsonic` plus at-most-minimal
 * `network.library.NetworkExtensions` touches — it explicitly excludes
 * `engine/` and `ui/`. Wiring an actual pre-open refusal requires either (a)
 * a new carrier field on [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest]
 * consumed by [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]'s
 * admission path (`engine/` — forbidden here), or (b) refusing inside
 * `NetworkTrack.toPlaybackRequest` itself, which would change that function's
 * return shape and ripple into `ui/viewmodel/PlaybackViewModel.kt`'s call
 * site (`ui/` — forbidden here). Both routes cross this lane's declared
 * boundary. This class does the honest, in-boundary half: it never drops a
 * transcode-declared track from the browse listing (that would be a silent
 * failure, worse than the status quo) and it populates
 * [Advertised.SourceFile] completely so the seam is fully computable the
 * moment a later change wires the consumer. Pinned by
 * `SubsonicLibrarySourceMappingTest`'s transcode-declared assertions.
 *
 * **OpenSubsonic bitDepth/samplingRate — CONSUMED.**
 * [SubsonicSong.bitDepth]/
 * [SubsonicSong.samplingRate] are threaded verbatim onto
 * [Advertised.SourceFile.bitDepth]/[Advertised.SourceFile.samplingRate]
 * below — SOURCE-FILE catalog claims, same provenance discipline as
 * [Advertised.SourceFile.contentType]/[Advertised.SourceFile.suffix].
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 * consults them as an ADDITIONAL post-decode contradiction trigger
 * (Step 6-ter, mirroring the existing decoded-codec-vs-advertised-MIME
 * idiom) — never a substitute for the byte/header witness, only a widening
 * of it. Legacy (non-OpenSubsonic) servers leave both null on
 * [SubsonicSong]; the resolver skips the new trigger entirely in that case
 * and Step 6-bis's pre-existing MIME/codec witness is unchanged (byte-for-
 * byte).
 *
 * **OpenSubsonic replayGain — deliberately NOT
 * consumed.** No catalog RG path is needed:
 * [com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource.replayGain]
 * already probes RG tags from the DECODED stream's own format-metadata
 * dict via the native FFmpeg bridge (`ReplayGainTagParser.fromNativeFloats`),
 * for ANY HTTP(S) stream regardless of lane — DLNA and Subsonic tracks alike
 * open through the identical [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 * → `HttpPcmStreamSource` path. That decoded-tag value already reaches
 * [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forHttpStream]
 * → `PlaybackEngine.seedReplayGain` for every network session today,
 * Subsonic included — this is DECODE-TIME TAG TRUTH read from the same
 * bytes the byte-witness machinery already guarantees are genuine
 * (download-first / raw-fallback). [SubsonicSong.replayGain] is a
 * CATALOG-LEVEL duplicate of that same evidence, not a gap: threading a
 * second, catalog-sourced RG value onto the request would risk a value that
 * disagrees with decode-truth for the exact same track — the reverse of
 * "decoder truth supersedes catalog claims" (charter.§I.1, already
 * applied to duration on the same request type; see
 * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.durationMs]'s
 * hint-only contract). No local- or DLNA-lane precedent exists for a
 * catalog-fallback RG path either (`GainSourceCascade`'s tier-2
 * `TagBootstrap` reads the SAME decode-time [ReplayGainTags], not a catalog
 * field, and is itself DORMANT/unwired). Building one here for
 * Subsonic alone would be a NOVEL mechanism with no analog to mirror, not a
 * gap-fill. [SubsonicSong.replayGain] is therefore left honestly unconsumed
 * — verified redundant, not merely deferred.
 *
 * **Transfer-tier acquisition.** [browseSession], when supplied,
 * wraps every Subsonic network call this class makes in
 * [NetworkBrowseSession.withTransferWork] — "single-request-scoped
 * acquire/release wrapping actual network I/O" at this class's page fetches.
 * The parameter is
 * nullable with a null default (no acquisition, network call proceeds
 * directly), so a caller that supplies no session behaves exactly as before.
 */
public class SubsonicLibrarySource(
    private val client: SubsonicApiClient,
    public override val serverId: String,
    public override val friendlyName: String,
    private val browseSession: NetworkBrowseSession? = null,
    /**
     * Trigger wire for a positive credential rejection —
     * called with [serverId] the instant a browse call observes an ATTESTED
     * `error.code=40` ([SubsonicErrorCode.WRONG_CREDENTIALS], the ONE code
     * this class treats as a positive credential verdict — every other
     * [AUTH_ERROR_CODES] row is a scheme-mismatch signal, never routed here).
     * Production default is a no-op; [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]
     * threads the real [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.handlePositiveCredentialRejection]
     * binding down to every instance it constructs — see that coordinator's
     * own "@param onPositiveCredentialRejection" KDoc for why this class does
     * not import `network.enrollment` itself.
     */
    private val onPositiveCredentialRejection: suspend (String) -> Unit = {},
    /**
     * Trust-changed trigger wire —
     * [com.voxmachinaaudio.player.ui.screens.ServerRowStatus.TRUST_CHANGED]'s
     * sole production writer for this lane. Called with [serverId] the
     * instant a browse call's caught exception carries a
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException]
     * anywhere in its cause chain (see [mapFailureToBrowsePageResult]).
     * Production default is a no-op; [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]
     * threads the real [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.markTrustChanged]
     * binding down to every instance it constructs — mirrors
     * [onPositiveCredentialRejection]'s own construction-order rationale.
     */
    private val onTrustChanged: suspend (String) -> Unit = {},
    /**
     * The three-witness identity store's per-lane stamp target. Nullable with a
     * null default, mirroring [browseSession]'s own dormant-by-construction
     * posture: no production caller threads a non-null instance yet;
     * [browseAlbumTracks] stamps every [SubsonicSong] it maps whenever this
     * is non-null.
     */
    private val witnessDao: NetworkTrackWitnessDao? = null,
    /**
     * The reader
     * half of [SubsonicDownloadWitnessSink]'s witness. Nullable with a null
     * default, mirroring [witnessDao]'s own dormant-by-construction posture:
     * `null` means [browseAlbumTracks] always builds [client.buildDownloadUrl]
     * (today's behavior, byte-identical). Read FRESH per collection
     * (once per [browseAlbumTracks] call, mirroring this class's own
     * registry-lookup discipline — never cached across calls), so a verdict
     * witnessed mid-session is picked up on the very next album fetch.
     */
    private val dossierDao: ServerEndpointDossierDao? = null,
    /**
     * The scope the view checks (artist roles, real folders) run in (on [Dispatchers.IO]), so none runs on the
     * caller's thread or outlives a browse collector. The coordinator passes a child of its own
     * scope and cancels it when this source is replaced, removed or the coordinator stops, so a
     * departed server's check never writes. The default is a scope of its own, never cancelled.
     */
    private val probeScope: CoroutineScope = CoroutineScope(SupervisorJob()),
) : LibrarySource {

    public override fun browseTracks(
        containerId: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ): Flow<BrowsePageResult> = flow {
        val credential = CredentialProviderRegistry.lookup(serverId) as? SubsonicCredentialProvider
        if (credential == null) {
            Log.w(TAG, "browseTracks: no SubsonicCredentialProvider registered for server=$serverId")
            emit(
                BrowsePageResult.Error(
                    cause = "This server's credentials are not available.",
                    isAuthRequired = true,
                    realm = null,
                ),
            )
            return@flow
        }

        // A root opening is the start of a visit to a view: the checks behind the view offers settle then.
        if (containerId in VIEW_ROOT_IDS) launchViewChecks(credential)

        when {
            containerId == ROOT_CONTAINER_ID -> with(withPlaylistsFolder()) { browseAlbumSweep(credential, requestedPageSize, sort) }
            containerId == ARTISTS_CONTAINER_ID -> with(withPlaylistsFolder()) { browseArtistIndex(credential) }
            containerId == PERFORMERS_CONTAINER_ID -> with(withPlaylistsFolder()) { browsePerformersRoot(credential) }
            containerId.startsWith(PERFORMER_PREFIX) -> {
                val (artistId, name) = splitLengthPrefixed(containerId.removePrefix(PERFORMER_PREFIX))
                browsePerformerAlbums(credential, artistId, name)
            }
            containerId.startsWith(ARTIST_PREFIX) ->
                browseArtistAlbums(credential, containerId.removePrefix(ARTIST_PREFIX))
            containerId.startsWith(ALBUM_PREFIX) ->
                browseAlbumTracks(credential, containerId.removePrefix(ALBUM_PREFIX))
            containerId.startsWith(SEARCH_PREFIX) ->
                browseSearch(credential, containerId.removePrefix(SEARCH_PREFIX))
            containerId == TRACKS_CONTAINER_ID -> with(withPlaylistsFolder()) { browseTracksRoot(credential) }
            containerId == FOLDERS_CONTAINER_ID -> with(withPlaylistsFolder()) { browseFoldersRoot(credential) }
            containerId.startsWith(MUSIC_FOLDER_PREFIX) ->
                browseFolderListing(credential) { client.getIndexes(credential, containerId.removePrefix(MUSIC_FOLDER_PREFIX)) }
            containerId.startsWith(DIR_PREFIX) ->
                browseFolderListing(credential) { client.getMusicDirectory(credential, containerId.removePrefix(DIR_PREFIX)) }
            containerId == PLAYLISTS_CONTAINER_ID -> browsePlaylistIndex(credential)
            containerId.startsWith(PLAYLIST_PREFIX) ->
                browsePlaylistTracks(credential, containerId.removePrefix(PLAYLIST_PREFIX))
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
     * This collector, decorated so the "Server Playlists" folder leads the first
     * page of a root listing when this lane supports playlists (see
     * [FirstPageFolderDecorator]); the receiver itself when it does not. The
     * root emitters below never build or count the folder.
     */
    private fun FlowCollector<BrowsePageResult>.withPlaylistsFolder(): FlowCollector<BrowsePageResult> =
        if (supportsPlaylists()) FirstPageFolderDecorator(this, PLAYLISTS_FOLDER) else this

    /**
     * Root-level flat album sweep — pages [SubsonicApiClient.getAlbumList2]
     * with an offset loop, emitting each page's albums as [NetworkContainer]s.
     * No [NetworkTrack]s at this level (per class KDoc "resolve tracks via
     * getAlbum" — reached only by descending into an album containerId).
     *
     * **Termination — on an EMPTY page only.** getAlbumList2 declares no total count (unlike DLNA's
     * ContentDirectory `totalMatches`), and neither the Subsonic nor the
     * OpenSubsonic spec promises that a server fills the page it is asked
     * for — read from that silence, a server may cap `size` below the
     * client's ask at its own discretion (an inference, not spec text).
     * A SHORT page is therefore NOT proof of the last page: the
     * only "no more albums" signal a server can give is an empty one. This
     * is [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]'s
     * own termination rule, reused as-is:
     * emit the page, then stop only when the server returned nothing.
     * Bounded by [MAX_ALBUM_PAGE_ITERATIONS] regardless (a buggy or
     * malicious server always returning a non-empty page must not spin this
     * loop forever — it lands in `PartialWithError` at the cap).
     *
     * **Repeated page — the no-progress terminal.** A server that ignores `offset` answers every ask with the
     * SAME non-empty page; the empty-page rule alone would spin the loop to the cap,
     * accumulating one copy of the library per iteration. A non-empty page
     * whose album ids equal the previous page's ends the sweep at once: the
     * repeated page is neither emitted nor accumulated, and the
     * `PartialWithError` says only what is known — the server sent the same
     * albums twice, the albums gathered so far are shown. Never
     * `Completed`: this sweep cannot know the listing is whole. The cap arm's
     * own copy says the same kind of thing — the browse stopped before the
     * server finished — not what the server holds. (Glass vocabulary is the
     * surface's own — server, albums, browse — never page/offset/listing.)
     *
     * **The outbound clamp.** [SubsonicApiClient.getAlbumList2]
     * clamps `size` client-side to [SubsonicApiClient.MAX_ALBUM_LIST_SIZE]
     * before the request ever leaves the client (`SubsonicApiClient` KDoc);
     * under the empty-page rule the clamp does not feed any termination
     * comparison — `offset` advances by what the server actually returned,
     * so a clamped page is simply one more full page.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumSweep(
        credential: SubsonicCredentialProvider,
        requestedPageSize: Int,
        sort: BrowseSort,
    ) {
        val albumListType = sort.toAlbumListType()
        var offset = 0
        var iterations = 0
        var previousPageIds: List<String>? = null
        val accumulatedContainers = mutableListOf<NetworkContainer>()

        while (iterations < MAX_ALBUM_PAGE_ITERATIONS) {
            val albums = try {
                withTransferWork { client.getAlbumList2(credential, type = albumListType, size = requestedPageSize, offset = offset) }
            } catch (e: Exception) {
                if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
                emit(mapFailureToBrowsePageResult(e, emptyList(), accumulatedContainers))
                return
            }

            // No-progress terminal (KDoc "Repeated
            // page"): a non-empty page identical to the one before it means the
            // server is not honouring `offset`. Stop BEFORE emitting or
            // accumulating the repeat; say only what is known.
            val pageIds = albums.map { it.id }
            if (albums.isNotEmpty() && pageIds == previousPageIds) {
                Log.w(TAG, "browseAlbumSweep: server repeated the page at offset=$offset — no progress (server=$serverId)")
                emit(
                    BrowsePageResult.PartialWithError(
                        tracks = emptyList(),
                        containers = accumulatedContainers.toList(),
                        // The surface's own nouns only (server, albums) —
                        // no "page"/"offset"/"listing" vocabulary on glass.
                        cause = "The server sent the same albums twice; the albums gathered so far are shown.",
                    ),
                )
                return
            }
            previousPageIds = pageIds

            val pageContainers = albums.map { it.toContainer() }
            emit(BrowsePageResult.Page(tracks = emptyList(), containers = pageContainers))
            accumulatedContainers.addAll(pageContainers)

            // An empty page is the only terminal signal; a short page is
            // just a page (see KDoc "Termination").
            if (albums.isEmpty()) {
                emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = accumulatedContainers.size))
                return
            }
            offset += albums.size
            iterations++
        }

        Log.w(TAG, "browseAlbumSweep: pagination cap hit at $MAX_ALBUM_PAGE_ITERATIONS iterations (server=$serverId)")
        emit(
            BrowsePageResult.PartialWithError(
                tracks = emptyList(),
                containers = accumulatedContainers.toList(),
                // The cap is THIS sweep's ceiling, not
                // a fact about the server — the copy claims only what is known.
                cause = "This browse stopped before the server finished; the albums gathered so far are shown.",
            ),
        )
    }

    /** Artist index — single-shot via [SubsonicApiClient.getArtists] (spec-unpaged). */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistIndex(
        credential: SubsonicCredentialProvider,
    ) {
        val artists = try {
            withTransferWork { client.getArtists(credential) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        val containers = artists.map { it.toContainer() }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One artist's page: the albums, single-shot via [SubsonicApiClient.getArtist] (spec-unpaged),
     * then the songs of those albums (see below).
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseArtistAlbums(
        credential: SubsonicCredentialProvider,
        artistId: String,
    ) {
        val detail = try {
            withTransferWork { client.getArtist(credential, artistId) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        val containers = detail.albums.map { it.toContainer() }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        // The artist's songs (the Tracks tab): each album's songs through getAlbum, one album at
        // a time in the artist's album order.
        val seenSongIds = HashSet<String>()
        val tracks = mutableListOf<NetworkTrack>()
        var downloadsDisabled: Boolean? = null
        for (album in detail.albums) {
            val albumDetail = try {
                withTransferWork { client.getAlbum(credential, album.id) }
            } catch (e: Exception) {
                if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
                emit(mapFailureToBrowsePageResult(e, tracks.toList(), containers))
                return
            }
            val songs = albumDetail.songs.filter { seenSongIds.add(it.id) }
            if (songs.isEmpty()) continue
            val disabled = downloadsDisabled
                ?: resolveDownloadsDisabled(songs.first().id).also { downloadsDisabled = it }
            val page = songs.map { it.toNetworkTrack(serverId, client, disabled) }
            tracks.addAll(page)
            emit(BrowsePageResult.Page(tracks = page, containers = emptyList()))
            stampWitnesses(songs)
        }
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = containers.size))
    }

    /**
     * Fresh per-collection read of the downloads-capability dossier fork shared by
     * [browseAlbumTracks], [sweepSearch3] and [browsePlaylistTracks]. [firstSongId] is the caller's own
     * "arbitrary first track of whatever list is in hand" — the probe has
     * zero album/search/playlist-structure dependency,
     * so each of the three call sites passes
     * its own `<list>.firstOrNull()?.id` through unchanged.
     *
     * Reactive floor plus eager accelerator: a fresh per-collection dossier read (see [dossierDao]'s own KDoc), THREE-STATE:
     * a null row is ABSENT (unknown, never yet probed) and
     * gets ONE eager [probeDownloadCapability] call, keyed off [firstSongId],
     * before the verdict is re-read (gated by absence, never re-fires
     * once a verdict of either polarity persists; await-then-consult,
     * observes THIS browse's own freshly-committed verdict); an
     * existing row is WITNESSED and consulted directly. Both branches
     * converge on the same "only an explicit witnessed `false` engages the
     * fallback" read —a probe that concludes nothing (transport
     * weather, empty list, null [firstSongId]) leaves the row absent and this
     * read falls through to `false`, the reactive floor (
     * additive-floor discipline: never worse than shipped). Preserves the
     * existing null-[dossierDao] no-op identically — the `dossierDao != null`
     * guard below means a null [dossierDao] always takes the
     * `existing?.rangeSupported == false` branch with `existing == null`,
     * i.e. `false`, the plain download URL.
     */
    private suspend fun resolveDownloadsDisabled(firstSongId: String?): Boolean {
        val existingDossierRow = dossierDao?.byKey(serverId, ENDPOINT_CLASS_DOWNLOAD)
        return if (existingDossierRow == null && dossierDao != null) {
            firstSongId?.let { probeDownloadCapability(it) }
            dossierDao.byKey(serverId, ENDPOINT_CLASS_DOWNLOAD)?.rangeSupported == false
        } else {
            existingDossierRow?.rangeSupported == false
        }
    }

    /**
     * One album's tracks — single-shot via [SubsonicApiClient.getAlbum]
     * (spec-unpaged). The only branch that yields [NetworkTrack]s.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseAlbumTracks(
        credential: SubsonicCredentialProvider,
        albumId: String,
    ) {
        val detail = try {
            withTransferWork { client.getAlbum(credential, albumId) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        // See resolveDownloadsDisabled's own KDoc.
        val downloadsDisabled = resolveDownloadsDisabled(detail.songs.firstOrNull()?.id)
        // An album lists in disc, then track number, then title order, as the local album page.
        val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
        val songs = detail.songs.sortedWith(
            compareBy<SubsonicSong> { it.discNumber?.takeIf { disc -> disc > 0 } ?: 1 }
                .thenBy { it.track ?: Int.MAX_VALUE }
                .thenBy(collator) { it.title },
        )
        val tracks = songs.map { it.toNetworkTrack(serverId, client, downloadsDisabled) }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        stampWitnesses(songs)
    }

    /**
     * The Artists root (`"performers"`). It first emits an empty page, so the Server Playlists
     * folder ([withPlaylistsFolder]) shows at once, then gathers every artist row of the empty
     * query with [sweepSearch3]; only rows marked with the `artist` role are kept, and each opens
     * as a performer ([performerContainer]), never through `getArtist`.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePerformersRoot(credential: SubsonicCredentialProvider) {
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = emptyList()))
        sweepSearch3(credential, SearchKind.ARTISTS, SubsonicApiClient.EMPTY_QUERY, TRACKS_FAULT_CAUSE)
    }

    /**
     * One performer's page (`"performer:"`): the songs credited to the artist, found by a song
     * sweep for the artist's name and kept when their `artists` ids hold [artistId], shown as
     * every kept song (the Tracks tab) and the albums those songs belong to (the Albums tab), both
     * from the one sweep (see [sweepSearch3]). A name under two bytes cannot be searched, so the
     * sweep then runs over the whole song list (the tracks root's own empty query) and keeps by id
     * the same way, as does any server not declared Navidrome; a name search that keeps nothing
     * falls back once to that same full sweep. A
     * sweep that keeps nothing ends in [NO_SONGS_BY_ARTIST_CAUSE].
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePerformerAlbums(
        credential: SubsonicCredentialProvider,
        artistId: String,
        name: String,
    ) {
        val full = SubsonicApiClient.EMPTY_QUERY
        // The name query returns a superset of the artist's songs only where that is witnessed
        // (Navidrome); any other server gets the full sweep kept by id.
        val byName = isNavidrome() && !isUnderTwoBytes(name)
        sweepSearch3(
            credential,
            SearchKind.PERFORMER,
            if (byName) name else full,
            performerId = artistId,
            emptyFallbackQuery = if (byName) full else null,
        )
    }

    /**
     * The tracks root. It first emits an empty page, so the Server Playlists folder
     * ([withPlaylistsFolder]) shows at once, then reads whether this server pages the
     * quoted empty query ([pagedSweepVerdict]):
     * - capable: gathers every song with [sweepSearch3] under the empty query;
     * - not capable: completes with no songs, and the screen states that songs are found by search;
     * - undecided (the probe's first answer held fewer than two songs): lists that answer's
     *   songs (none, or the single song that is the whole library) and completes;
     * - unanswered (the check got no answer): ends with a [BrowsePageResult.PartialWithError]
     *   that says so, holding no rows, so the Playlists row stays and the banner shows;
     * - a credential rejection during the check ends the root with the typed auth error,
     *   as any other browse call would.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseTracksRoot(credential: SubsonicCredentialProvider) {
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = emptyList()))
        val verdict = try {
            pagedSweepVerdict(credential)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A credential rejection or a trust fault is a browse failure like any other.
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        when (verdict) {
            Verdict.Capable -> sweepSearch3(credential, SearchKind.SONGS, SubsonicApiClient.EMPTY_QUERY, TRACKS_FAULT_CAUSE)
            Verdict.NotCapable -> emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = 0))
            is Verdict.Undecided -> emitWholeSongList(verdict.probe.firstSongs)
            Verdict.Unanswered -> emit(
                BrowsePageResult.PartialWithError(
                    tracks = emptyList(),
                    containers = emptyList(),
                    cause = PAGED_CHECK_UNANSWERED_CAUSE,
                ),
            )
        }
    }

    /**
     * Completes the tracks root with [songs], the whole song list of a server whose check
     * could not conclude: none leaves the root empty (the screen states that songs are found by
     * search); a single song is the whole library and is listed, so it is never hidden.
     */
    private suspend fun FlowCollector<BrowsePageResult>.emitWholeSongList(songs: List<SubsonicSong>) {
        if (songs.isEmpty()) {
            emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = 0))
            return
        }
        val downloadsDisabled = resolveDownloadsDisabled(songs.first().id)
        val tracks = songs.map { it.toNetworkTrack(serverId, client, downloadsDisabled) }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        stampWitnesses(songs)
    }

    /**
     * The Folders root (`"folders"`). One music folder lists that folder's top-level entries (its
     * `getIndexes` answer); several list one row per music folder (`"musicfolder:<id>"`), each
     * opening that folder's entries. No music folder completes empty.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFoldersRoot(credential: SubsonicCredentialProvider) {
        val musicFolders = try {
            withTransferWork { client.getMusicFolders(credential) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        if (musicFolders.size == 1) {
            val only = musicFolders.first().id
            browseFolderListing(credential) { client.getIndexes(credential, only) }
            return
        }
        val containers = musicFolders.distinctBy { it.id }.map {
            NetworkContainer(id = "$MUSIC_FOLDER_PREFIX${it.id}", title = it.name, childCount = null)
        }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One folder listing, single-shot: [fetch]'s directories as `"dir:<id>"` containers and its
     * songs as tracks (the mixed container-and-track walk), each deduplicated by id. The
     * downloads capability resolves once for the listing ([resolveDownloadsDisabled]) and the
     * songs are stamped ([stampWitnesses]). A listing with nothing in it completes empty.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseFolderListing(
        credential: SubsonicCredentialProvider,
        fetch: suspend () -> SubsonicDirectoryListing,
    ) {
        val listing = try {
            withTransferWork { fetch() }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        val containers = listing.folders.distinctBy { it.id }.map {
            NetworkContainer(id = "$DIR_PREFIX${it.id}", title = it.name, childCount = null)
        }
        val songs = listing.songs.distinctBy { it.id }
        val downloadsDisabled = resolveDownloadsDisabled(songs.firstOrNull()?.id)
        val tracks = songs.map { it.toNetworkTrack(serverId, client, downloadsDisabled) }
        emit(BrowsePageResult.Page(tracks = tracks, containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = containers.size))
        stampWitnesses(songs)
    }

    /** What [readOrProbe] concluded about one capability of the server; [P] is the probe's own answer. */
    private sealed interface Verdict<out P> {
        /** The server has the capability. */
        data object Capable : Verdict<Nothing>

        /** The server does not have it. */
        data object NotCapable : Verdict<Nothing>

        /** The check could not conclude; nothing is recorded. [probe] is the check's answer. */
        class Undecided<P>(val probe: P) : Verdict<P>

        /** The check got no answer (no dossier, or a plain transport or server fault); nothing is recorded. */
        data object Unanswered : Verdict<Nothing>
    }

    /**
     * Whether this server pages the quoted empty query: the verdict of the
     * [ENDPOINT_CLASS_SEARCH3_PAGED] row (see [readOrProbe]) with
     * [SubsonicApiClient.probePagedSearchCapability] as its check. Undecided (fewer than two
     * songs: a server that reads `""` literally, or an empty or still-scanning library) carries
     * the probe's first answer, which is the server's whole song list.
     */
    private suspend fun pagedSweepVerdict(credential: SubsonicCredentialProvider): Verdict<SubsonicPagedProbe> =
        readOrProbe(
            endpointClass = ENDPOINT_CLASS_SEARCH3_PAGED,
            probe = { client.probePagedSearchCapability(credential) },
            capableOf = { it.capable },
        )

    /**
     * The one read-or-probe of a capability row: the stored verdict of the dossier row
     * [endpointClass] or, when the row is absent, the verdict of one [probe] run, recorded as
     * `true` or `false` when [capableOf] decides it. An undecided probe (`null`) records nothing,
     * so the next visit asks again. Only a plain transport or server fault (or a missing dossier)
     * is [Verdict.Unanswered]. A credential rejection ([AUTH_ERROR_CODES]) and a trust fault
     * (a pin mismatch, or a certificate or TLS refusal) are not faults of the check and
     * propagate to the caller, which routes them through [mapFailureToBrowsePageResult], as for
     * every other browse call.
     */
    private suspend fun <P> readOrProbe(
        endpointClass: String,
        probe: suspend () -> P,
        capableOf: (P) -> Boolean?,
    ): Verdict<P> {
        val dao = dossierDao ?: return Verdict.Unanswered
        return try {
            dao.byKey(serverId, endpointClass)?.rangeSupported?.let {
                return if (it) Verdict.Capable else Verdict.NotCapable
            }
            val answer = withTransferWork { probe() }
            val capable = capableOf(answer) ?: return Verdict.Undecided(answer)
            dao.recordWitness(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                endpointClass = endpointClass,
                serverVersionOrBuild = null,
                rangeSupported = capable,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = System.currentTimeMillis(),
            )
            if (capable) Verdict.Capable else Verdict.NotCapable
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e is SubsonicApiException && e.code in AUTH_ERROR_CODES) || isTrustFault(e)) throw e
            Log.w(TAG, "check fault for server=$serverId endpoint=$endpointClass, verdict left absent", e)
            Verdict.Unanswered
        }
    }

    /**
     * One view whose offer waits on a capability row: [view] turns [ViewOffer.Live] at [liveRootId]
     * when the row [endpointClass] says capable, and is greyed with [notCapableReason] when it
     * says not, or with [undecidedReason] when [probe] could not conclude; a `null` [undecidedReason]
     * leaves the view live then. [probe] returns capable, not capable, or `null` (undecided).
     */
    private class ViewCheck(
        val view: LibraryViewMode,
        val endpointClass: String,
        val liveRootId: String,
        val notCapableReason: GreyedReason,
        val undecidedReason: GreyedReason?,
        val probe: suspend (SubsonicCredentialProvider) -> Boolean?,
    ) {
        val lock = Any()
        var job: Job? = null
    }

    private val viewChecks = listOf(
        ViewCheck(
            view = LibraryViewMode.ARTISTS,
            endpointClass = ENDPOINT_CLASS_ARTIST_ROLES,
            liveRootId = PERFORMERS_CONTAINER_ID,
            notCapableReason = GreyedReason.NO_PERFORMER_ROLES,
            undecidedReason = GreyedReason.NO_ARTISTS_LISTED,
            probe = { client.probeArtistRoles(it).capable },
        ),
        ViewCheck(
            view = LibraryViewMode.FOLDERS,
            endpointClass = ENDPOINT_CLASS_REAL_FOLDERS,
            liveRootId = FOLDERS_CONTAINER_ID,
            notCapableReason = GreyedReason.FOLDERS_REPEAT_ARTISTS,
            undecidedReason = null,
            probe = { client.probeRealFolders(it).capable },
        ),
    )

    private fun setOffer(view: LibraryViewMode, offer: ViewOffer) {
        browseViewOffers.update { it + (view to offer) }
    }

    private fun ViewCheck.offerFor(capable: Boolean): ViewOffer =
        if (capable) ViewOffer.Live(liveRootId) else ViewOffer.Greyed(notCapableReason)

    /** Starts the check of every probe-dependent view (see [launchViewCheck]). */
    private fun launchViewChecks(credential: SubsonicCredentialProvider) {
        viewChecks.forEach { launchViewCheck(it, credential) }
    }

    /**
     * Settles [check]'s view offer from its row in [probeScope], off the caller's thread, one
     * check of the view at a time. A recorded row decides the offer at once; with the row absent
     * the offer shows [ViewOffer.Checking] while the probe runs and then turns [ViewOffer.Live] or
     * [ViewOffer.Greyed]. An undecided or unanswered check records nothing; an undecided one greys
     * the view with its undecided reason (or leaves it live, where that is null) and an unanswered
     * one with [GreyedReason.UNANSWERED], unless it was already live, which it stays; the next root
     * opening asks again. A credential rejection or a trust fault goes through
     * [mapFailureToBrowsePageResult] for its triggers, as in any browse; it restores a live or
     * greyed offer, and on a first check (still checking) greys the view [GreyedReason.UNANSWERED];
     * the root collection of the same visit shows the failure. Never started without a dossier: the offer then stays greyed unanswered.
     */
    private fun launchViewCheck(check: ViewCheck, credential: SubsonicCredentialProvider) {
        if (dossierDao == null) return
        synchronized(check.lock) {
            if (check.job?.isActive == true) return
            check.job = probeScope.launch(Dispatchers.IO) { settleOffer(check, credential) }
        }
    }

    private suspend fun settleOffer(check: ViewCheck, credential: SubsonicCredentialProvider) {
        val before = browseViewOffers.value[check.view] ?: ViewOffer.Checking
        val verdict = try {
            readOrProbe(
                endpointClass = check.endpointClass,
                probe = {
                    // A view already live stays live while it is asked again.
                    if (before !is ViewOffer.Live) setOffer(check.view, ViewOffer.Checking)
                    check.probe(credential)
                },
                capableOf = { it },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A credential rejection or trust fault: its triggers fire. A live or greyed offer is
            // as it was; a first check (still checking) is greyed unanswered, never left checking.
            mapFailureToBrowsePageResult(e, emptyList(), emptyList())
            setOffer(check.view, if (before is ViewOffer.Checking) ViewOffer.Greyed(GreyedReason.UNANSWERED) else before)
            return
        }
        // Once live in this instance, an undecided or unanswered check leaves it live; only a
        // recorded not-capable verdict greys it.
        val wasLive = before is ViewOffer.Live
        setOffer(
            check.view,
            when (verdict) {
                Verdict.Capable -> check.offerFor(true)
                Verdict.NotCapable -> check.offerFor(false)
                // Nothing is recorded for either; the next root opening asks again.
                is Verdict.Undecided ->
                    if (wasLive) before else check.undecidedReason?.let { ViewOffer.Greyed(it) } ?: ViewOffer.Live(check.liveRootId)
                Verdict.Unanswered -> if (wasLive) before else ViewOffer.Greyed(GreyedReason.UNANSWERED)
            },
        )
    }

    /** Whether [e] (or a cause) is a pin mismatch or a certificate or TLS refusal. */
    private fun isTrustFault(e: Throwable): Boolean =
        TlsRefusalClassifier.pinMismatch(e) != null ||
            generateSequence(e) { it.cause }.take(TRUST_CAUSE_DEPTH).any {
                it is java.security.cert.CertificateException || it is javax.net.ssl.SSLException
            }

    /** The kind of result a search containerId asks for. */
    private enum class SearchKind {
        SONGS,
        ARTISTS,
        ALBUM_ARTISTS,
        ALBUMS,

        /** A sweep over songs kept for one performer, shown as tracks and as the albums they belong to. */
        PERFORMER,
    }

    /** Splits the text after [SEARCH_PREFIX] into its kind and query; every id this lane builds carries a kind tag. */
    private fun parseSearchRemainder(remainder: String): Pair<SearchKind, String> = when {
        remainder.startsWith(SEARCH_TAG_SONGS) -> SearchKind.SONGS to remainder.removePrefix(SEARCH_TAG_SONGS)
        remainder.startsWith(SEARCH_TAG_ARTISTS) -> SearchKind.ARTISTS to remainder.removePrefix(SEARCH_TAG_ARTISTS)
        remainder.startsWith(SEARCH_TAG_ALBUM_ARTISTS) ->
            SearchKind.ALBUM_ARTISTS to remainder.removePrefix(SEARCH_TAG_ALBUM_ARTISTS)
        remainder.startsWith(SEARCH_TAG_ALBUMS) -> SearchKind.ALBUMS to remainder.removePrefix(SEARCH_TAG_ALBUMS)
        else -> error("search id without a kind tag: $remainder")
    }

    /**
     * Server-native search via `search3.view`, for the one kind the containerId
     * asks for (see [searchContainerId]); the paged gathering is [sweepSearch3].
     */
    private suspend fun FlowCollector<BrowsePageResult>.browseSearch(
        credential: SubsonicCredentialProvider,
        remainder: String,
    ) {
        val (kind, query) = parseSearchRemainder(remainder)
        sweepSearch3(credential, kind, query)
    }

    /**
     * The one paged `search3.view` sweep, for a song search, an artist, album artist
     * or album search, and the tracks root's empty query. Pages to completion: each
     * request asks [SEARCH_PAGE_SIZE] results of [kind] (the other counts are 0) and the
     * offset advances by the RAW page size; only an empty raw page ends the
     * sweep, because a server may return fewer results than asked without
     * being finished. Results are de-duplicated by id across pages, and each
     * page is emitted as it arrives. A page whose ids were all seen already
     * means the server is not honouring the offset: the sweep ends with a
     * [BrowsePageResult.PartialWithError] saying [SEARCH_REPEAT_CAUSE]. A fault after some
     * results were gathered ends it in a [BrowsePageResult.PartialWithError] with the lane's
     * fault cause, or [faultCause] when given. There is no iteration cap.
     *
     * When the FIRST raw page is empty, the server declares itself Navidrome
     * ([SubsonicApiClient.declaredServerType], always set by then because the
     * search response itself carries it) and the query, minus trailing `*` and
     * surrounding spaces, is under two UTF-8 bytes, the sweep ends with a
     * [BrowsePageResult.PartialWithError] holding no results and only the
     * message [SEARCH_TOO_SHORT_CAUSE]: that server refuses shorter queries. The
     * quoted empty query is two bytes, so a tracks sweep never meets this arm.
     *
     * Artist rows are filtered by their OpenSubsonic `roles` (see
     * [SubsonicArtistRef.roles]; an empty list reads as absent). An ARTISTS
     * search keeps only rows whose roles contain `artist`, so a row with no roles
     * is dropped. An ALBUM_ARTISTS search keeps rows whose roles contain
     * `albumartist`, and keeps every row when roles are absent.
     *
     * **`downloadsDisabled`.** Song results are probed once per sweep, keyed off the first song
     * the sweep lists (the first song of the first page that yields any, after dedupe and, for a
     * performer, the keep), through [resolveDownloadsDisabled] before any track URI is built; a
     * sweep that lists no songs skips the probe.
     *
     * **[SearchKind.PERFORMER].** A song sweep that keeps only the songs whose `artists` ids hold
     * [performerId]. Every kept song is a track row; the albums they belong to are plain album
     * containers ([songAlbumContainer], each album id once across pages), so one sweep yields
     * the performer's tracks and albums. Termination and repeat checks key on the raw page, before
     * the keep. A sweep that keeps nothing first re-runs once under [emptyFallbackQuery] when given
     * (the whole song list, kept by id), and otherwise ends with [NO_SONGS_BY_ARTIST_CAUSE]
     * instead of an empty completion.
     */
    private suspend fun FlowCollector<BrowsePageResult>.sweepSearch3(
        credential: SubsonicCredentialProvider,
        kind: SearchKind,
        query: String,
        faultCause: String? = null,
        performerId: String? = null,
        emptyFallbackQuery: String? = null,
    ) {
        val seenIds = HashSet<String>()
        val seenAlbumIds = HashSet<String>()
        val songKind = kind == SearchKind.SONGS || kind == SearchKind.PERFORMER
        val accumulatedTracks = mutableListOf<NetworkTrack>()
        val accumulatedContainers = mutableListOf<NetworkContainer>()
        var offset = 0
        var downloadsDisabled: Boolean? = null

        while (true) {
            val result = try {
                withTransferWork {
                    client.search3(
                        credential,
                        query,
                        artistCount = if (kind == SearchKind.ARTISTS || kind == SearchKind.ALBUM_ARTISTS) SEARCH_PAGE_SIZE else 0,
                        albumCount = if (kind == SearchKind.ALBUMS) SEARCH_PAGE_SIZE else 0,
                        songCount = if (songKind) SEARCH_PAGE_SIZE else 0,
                        artistOffset = if (kind == SearchKind.ARTISTS || kind == SearchKind.ALBUM_ARTISTS) offset else 0,
                        albumOffset = if (kind == SearchKind.ALBUMS) offset else 0,
                        songOffset = if (songKind) offset else 0,
                    )
                }
            } catch (e: Exception) {
                if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
                val failure = mapFailureToBrowsePageResult(e, accumulatedTracks.toList(), accumulatedContainers.toList())
                emit(
                    if (faultCause != null && failure is BrowsePageResult.PartialWithError &&
                        !(e is SubsonicApiException && e.code in AUTH_ERROR_CODES) && !isTrustFault(e)
                    ) {
                        failure.copy(cause = faultCause)
                    } else {
                        failure
                    },
                )
                return
            }

            val rawIds = when (kind) {
                SearchKind.SONGS, SearchKind.PERFORMER -> result.songs.map { it.id }
                SearchKind.ARTISTS, SearchKind.ALBUM_ARTISTS -> result.artists.map { it.id }
                SearchKind.ALBUMS -> result.albums.map { it.id }
            }
            if (rawIds.isEmpty()) {
                if (offset == 0 && isBelowNavidromeMinimum(query)) {
                    emit(
                        BrowsePageResult.PartialWithError(
                            tracks = emptyList(),
                            containers = emptyList(),
                            cause = SEARCH_TOO_SHORT_CAUSE,
                        ),
                    )
                    return
                }
                if (kind == SearchKind.PERFORMER && accumulatedTracks.isEmpty() && accumulatedContainers.isEmpty()) {
                    if (emptyFallbackQuery != null) {
                        sweepSearch3(credential, kind, emptyFallbackQuery, faultCause, performerId)
                        return
                    }
                    emit(BrowsePageResult.Error(cause = NO_SONGS_BY_ARTIST_CAUSE, isAuthRequired = false, realm = null))
                    return
                }
                emit(
                    BrowsePageResult.Completed(
                        totalTracks = accumulatedTracks.size,
                        totalContainers = accumulatedContainers.size,
                    ),
                )
                return
            }
            if (rawIds.all { it in seenIds }) {
                Log.w(TAG, "sweepSearch3: server repeated results at offset=$offset (server=$serverId)")
                emit(
                    BrowsePageResult.PartialWithError(
                        tracks = accumulatedTracks.toList(),
                        containers = accumulatedContainers.toList(),
                        cause = SEARCH_REPEAT_CAUSE,
                    ),
                )
                return
            }

            when (kind) {
                SearchKind.SONGS -> {
                    val songs = result.songs.filter { seenIds.add(it.id) }
                    val disabled = downloadsDisabled
                        ?: resolveDownloadsDisabled(songs.firstOrNull()?.id).also { downloadsDisabled = it }
                    val tracks = songs.map { it.toNetworkTrack(serverId, client, disabled) }
                    accumulatedTracks.addAll(tracks)
                    emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
                    stampWitnesses(songs)
                }
                SearchKind.PERFORMER -> {
                    val kept = result.songs
                        .filter { seenIds.add(it.id) }
                        .filter { performerId != null && performerId in it.artistIds.orEmpty() }
                    val albums = kept
                        .filter { it.albumId != null && seenAlbumIds.add(it.albumId) }
                        .map { songAlbumContainer(it) }
                    val disabled = if (kept.isEmpty()) {
                        false
                    } else {
                        downloadsDisabled ?: resolveDownloadsDisabled(kept.first().id).also { downloadsDisabled = it }
                    }
                    val tracks = kept.map { it.toNetworkTrack(serverId, client, disabled) }
                    accumulatedContainers.addAll(albums)
                    accumulatedTracks.addAll(tracks)
                    emit(BrowsePageResult.Page(tracks = tracks, containers = albums))
                    stampWitnesses(kept)
                }
                SearchKind.ARTISTS, SearchKind.ALBUM_ARTISTS -> {
                    val containers = result.artists
                        .filter { seenIds.add(it.id) }
                        .filter { it.matchesSearchKind(kind) }
                        .map { if (kind == SearchKind.ARTISTS) it.toPerformerContainer() else it.toContainer() }
                    accumulatedContainers.addAll(containers)
                    emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
                }
                SearchKind.ALBUMS -> {
                    val containers = result.albums.filter { seenIds.add(it.id) }.map { it.toContainer() }
                    accumulatedContainers.addAll(containers)
                    emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
                }
            }
            offset += rawIds.size
        }
    }

    /** Whether this artist row belongs in a search of [kind]; see [sweepSearch3]. */
    private fun SubsonicArtistRef.matchesSearchKind(kind: SearchKind): Boolean {
        val declared = roles?.takeIf { it.isNotEmpty() }
        return when (kind) {
            SearchKind.ARTISTS -> declared?.any { it.equals(ROLE_ARTIST, ignoreCase = true) } == true
            SearchKind.ALBUM_ARTISTS -> declared?.any { it.equals(ROLE_ALBUM_ARTIST, ignoreCase = true) } ?: true
            else -> true
        }
    }

    /** Whether the server is Navidrome and [query] (less trailing `*` and spaces) is under two UTF-8 bytes. */
    private fun isBelowNavidromeMinimum(query: String): Boolean =
        isNavidrome() && isUnderTwoBytes(query)

    /**
     * Whether the server declared itself Navidrome: the `type` its response envelopes carry,
     * parsed in [SubsonicApiClient] into [SubsonicApiClient.declaredServerType]. It is set by the
     * first reply of any call on this client, so it is unknown (not Navidrome) until one arrives.
     */
    private fun isNavidrome(): Boolean = client.declaredServerType.equals("navidrome", ignoreCase = true)

    /** Whether [query], less trailing `*` and surrounding spaces, is under two UTF-8 bytes: too short for a name search. */
    private fun isUnderTwoBytes(query: String): Boolean =
        query.trimEnd('*').trim().toByteArray(Charsets.UTF_8).size < 2

    /**
     * Splits `"<n>:<first><second>"` (see [lengthPrefixed]) back into [first], the `n` characters
     * after the colon, and [second], the rest.
     */
    private fun splitLengthPrefixed(text: String): Pair<String, String> {
        val colon = text.indexOf(':')
        val firstLength = text.substring(0, colon).toInt()
        return text.substring(colon + 1, colon + 1 + firstLength) to text.substring(colon + 1 + firstLength)
    }

    /**
     * Playlist index (`"playlists"`).
     * Single-shot via [SubsonicApiClient.getPlaylists] (spec-unpaged — mirrors
     * [browseArtistIndex]'s own single-shot artist-index shape exactly, same
     * emit-Page-then-Completed pattern). Emits one [NetworkContainer] per
     * playlist, then [BrowsePageResult.Completed].
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistIndex(
        credential: SubsonicCredentialProvider,
    ) {
        val playlists = try {
            withTransferWork { client.getPlaylists(credential) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        val containers = playlists.map { it.toContainer() }
        emit(BrowsePageResult.Page(tracks = emptyList(), containers = containers))
        emit(BrowsePageResult.Completed(totalTracks = 0, totalContainers = containers.size))
    }

    /**
     * One playlist's tracks (`"playlist:<id>"`).
     * Single-shot via [SubsonicApiClient.getPlaylist] (spec-unpaged),
     * emitted in SERVER ENTRY ORDER (the playlist's own order is its
     * meaning, never re-sorted server-side by this method).
     *
     * **Downloads-capability dossier fork — this body consults it via
     * [resolveDownloadsDisabled], pinned by `ServerPlaylistsSourceGrepTest`.** See its KDoc for
     * the full three-state read.
     */
    private suspend fun FlowCollector<BrowsePageResult>.browsePlaylistTracks(
        credential: SubsonicCredentialProvider,
        playlistId: String,
    ) {
        val detail = try {
            withTransferWork { client.getPlaylist(credential, playlistId) }
        } catch (e: Exception) {
            if (e !is SubsonicApiException && e !is IOException && e !is JSONException) throw e
            emit(mapFailureToBrowsePageResult(e, emptyList(), emptyList()))
            return
        }
        // See resolveDownloadsDisabled's own KDoc.
        val downloadsDisabled = resolveDownloadsDisabled(detail.entries.firstOrNull()?.id)
        val tracks = detail.entries.map { it.toNetworkTrack(serverId, client, downloadsDisabled) }
        emit(BrowsePageResult.Page(tracks = tracks, containers = emptyList()))
        emit(BrowsePageResult.Completed(totalTracks = tracks.size, totalContainers = 0))
        stampWitnesses(detail.entries)
    }

    /**
     * The eager per-server downloads-
     * capability probe. Dedicated `private suspend fun`, mirroring
     * [pagedSweepVerdict]'s own shape: best-effort
     * (explicit `try`/`catch` — see the function body, not [runCatching])
     * — a probe hiccup is NOT a verdict, it leaves the row
     * ABSENT so the sealed reactive floor at the 7 playback-open doors stays
     * the fallback — issues one header-only `download.view` open
     * through the SAME [NetworkInputStream.open] door every playback-open
     * uses, classifies it with the UNCHANGED [isDownloadsDisabledFailure]
     * (CLASSIFY-reuse, zero edits to that adjudicator), and persists BOTH
     * verdicts synchronously via the already-injected [dossierDao] — the
     * positive-write [SubsonicDownloadWitnessSink] never had (that sink is
     * fire-and-forget and
     * negative-only, so it is NOT reused here — only its CLASSIFY half is).
     *
     * **Close-after-probe.** Reads ZERO body bytes. Arms 1/2 close
     * their body inside [NetworkInputStream.open] already; the arm-3 path
     * (`Success` + envelope Content-Type, the DSD cohort) AND a
     * genuinely downloads-enabled server both hand back a LIVE
     * [NetworkInputStream] wrapping an open OkHttp `Call` — this probe is
     * not a play, so it closes that stream on every `Success` outcome
     * before returning, or leak a `Call`.
     *
     * **Main-thread safety + supersede-cancellability.**
     * [NetworkInputStream.open]
     * is a plain blocking `fun` driving `call.execute()`. The production
     * callers of this probe — transitively, via both [browseAlbumTracks] AND
     * [sweepSearch3] — are
     * [com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel.startBrowse],
     * which collects this class's [browseTracks] `Flow` on
     * `viewModelScope.launch` — `Dispatchers.Main.immediate`. Running a
     * blocking network call on that dispatcher is not merely slow, it is a
     * platform crash on-device (`android.os.NetworkOnMainThreadException`,
     * Android's unconditional default `ThreadPolicy`, not a StrictMode
     * opt-in) — silently absorbed by this function's own generic
     * `catch (e: Exception)` below, which left the dossier row permanently
     * unwritten on every device. This function therefore wraps the entire
     * blocking call in `withContext(`[Dispatchers.IO]`)`: the hop off the
     * caller's dispatcher is the load-bearing safety property that makes the
     * blocking `open()` main-thread-safe.
     *
     * That same hop is also what keeps cancellation deliverable:
     * `Job.cancel()` alone cannot interrupt a blocking `execute()` window
     * (see [NetworkOpenGuard]'s own KDoc — this is exactly why that class
     * exists), and a supersede landing on a SINGLE-THREADED collector (the
     * ambient `Dispatchers.Main.immediate` case above) has no second thread
     * on which to run a watcher while the first is blocked. On
     * [Dispatchers.IO] (multi-threaded) that constraint is gone: this block
     * launches a child **watcher** coroutine (`launch { try {
     * awaitCancellation() } finally { guard.cancel() } }`) alongside the
     * blocking `open()` call, inside a [coroutineScope]. An ambient job
     * cancellation (`browseJob` superseded on album-change, in
     * [browseAlbumTracks]'s caller) propagates down through this
     * `withContext` block to the watcher's own suspended
     * `awaitCancellation()`, resuming it with a `CancellationException`
     * immediately — because the watcher runs on its own [Dispatchers.IO]
     * thread, concurrently with (not queued behind) the still-blocked
     * `open()` on a different IO thread. Its `finally` fires `guard.cancel()`,
     * which cancels the probe's registered `Call`, unblocking the blocking
     * `open()` below in milliseconds instead of stranding it to
     * [VoxNetworkModule.probeClient]'s own read timeout. The watcher is
     * cancelled from the outer `finally` the instant `open()` returns (either
     * outcome); this still runs the watcher's own `finally { guard.cancel() }`
     * on the normal-completion path, but that call is a harmless idempotent
     * no-op by then — [NetworkInputStream.open] has already disarmed the
     * `Call` in its own `finally` before returning, so `guard`'s registry is
     * already empty and there is nothing left to cancel or close.
     *
     * A same-job `Job.invokeOnCompletion` (the public one-argument overload,
     * `onCancelling = false`) was considered and REJECTED: its handler fires
     * only when the job reaches a FINAL state (`Completed`/`Cancelled`), not
     * when `cancel()` merely requests cancellation (the transient
     * `Cancelling` state). This `withContext` block's own child job cannot
     * reach a final state until its non-suspending, blocked body — the call
     * to `open()` — returns; so an `invokeOnCompletion` handle registered on
     * that same job can never fire early enough to interrupt `open()` — it is
     * circular, not merely slow. The three-argument `invokeOnCompletion(
     * onCancelling = true, ...)` overload that WOULD fire on the transient
     * state is `@InternalCoroutinesApi` and is not used here. The dedicated
     * child watcher coroutine above is the public-surface-only fix: it is a
     * separate job from the `open()` call, so its own suspension point
     * (`awaitCancellation()`) is what receives the early cancellation signal.
     *
     * **Dedicated shorter timeout.** A probe is
     * not a play: [VoxNetworkModule.probeClient] binds a materially shorter
     * connect+read window than [VoxNetworkModule.streamingClient] (used for
     * actual playback opens), so a hung/slow server bounds the worst-case
     * inline stall this pays at most once per server, ever, rather than
     * trading a remembered failure for a remembered hang.
     *
     * Never reached when [dossierDao] is null (mirrors this class's other
     * dormant-by-construction optional collaborators — [witnessDao],
     * [browseSession]).
     */
    private suspend fun probeDownloadCapability(trackId: String) {
        val dao = dossierDao ?: return
        try {
            val url = client.buildDownloadUrl(trackId)
            val guard = NetworkOpenGuard()
            // Main-thread safety + supersede-cancellability (see this function's own KDoc
            // section of the same name): the
            // sole production caller collects on Dispatchers.Main.immediate,
            // so the blocking open() below MUST run off that dispatcher or
            // it throws NetworkOnMainThreadException on-device (silently
            // absorbed by the catch (Exception) below, inert forever).
            val outcome = withContext(Dispatchers.IO) {
                coroutineScope {
                    // Cancellation watcher: a
                    // child coroutine parked on awaitCancellation() — because
                    // withContext hops to the MULTI-THREADED Dispatchers.IO,
                    // this watcher runs on its own IO thread and can fire
                    // guard.cancel() WHILE the blocking open() below is still
                    // parked on a different IO thread. (This is why the IO
                    // hop is doubly load-bearing: it takes the blocking call
                    // off the caller's Main thread AND supplies the
                    // concurrent substrate the watcher needs. A same-job
                    // invokeOnCompletion cannot substitute — its handler only
                    // fires on the job's FINAL state, which a non-suspending
                    // blocked body cannot reach until open() returns.)
                    val watcher = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            guard.cancel()
                        }
                    }
                    try {
                        NetworkInputStream.open(
                            url = url,
                            client = VoxNetworkModule.probeClient,
                            openGuard = guard,
                            serverId = serverId,
                        )
                    } finally {
                        watcher.cancel()
                    }
                }
            }
            // Close-after-probe — every Success arm hands back a live
            // stream; arms 1/2 (Failed/TranscodingRefused) already closed
            // their body inside open() itself.
            if (outcome is StreamOpenOutcome.Success) {
                runCatching { outcome.stream.close() }
            }
            val downloadsEnabled = when {
                // Reuse the UNCHANGED reactive adjudicator (CLASSIFY) — arm-1
                // (Failed 403) and arm-3 (Success + envelope CT) are the only
                // arms reachable here; arm-2 (TranscodingRefused) is
                // structurally dead absent advertisedMimeType (do NOT thread
                // advertisedMimeType without a fresh
                // bench).
                isDownloadsDisabledFailure(url, outcome) -> false
                // Genuinely-enabled positive write — the sealed
                // negative-only sink never had this arm.
                outcome is StreamOpenOutcome.Success -> true
                // Inconclusive (NetworkError/AuthRequired/a non-envelope
                // TranscodingRefused/a non-403 Failed) — leave the row
                // absent, additive floor unchanged.
                else -> return
            }
            // Keying caveat: this verdict is keyed to (serverId,
            // ENDPOINT_CLASS_DOWNLOAD) — the SERVER identity, not any one
            // user. On a server whose downloads capability is a per-USER
            // downloadRole (Airsonic/Airsonic-Advanced) rather than a
            // server-global flag (Navidrome's EnableDownloads), this verdict
            // is only valid for the credential this probe negotiated with.
            // ServerEnrollmentFacade.editCredentials invalidates the row on a successful
            // credential edit for exactly this reason; this holds only
            // because one enrollment row carries exactly one identity today
            // — a future change admitting multiple identities per serverId
            // must re-key this row too.
            dao.recordWitness(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                endpointClass = ENDPOINT_CLASS_DOWNLOAD,
                serverVersionOrBuild = null,
                rangeSupported = downloadsEnabled,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = System.currentTimeMillis(),
            )
        } catch (e: CancellationException) {
            // Structured concurrency (mirrors witnessSubsonicDownloadCapability's
            // own "cancelled coroutine must stay cancelled" idiom) — a browse
            // superseded mid-probe must propagate, not be swallowed as a
            // probe fault.
            throw e
        } catch (e: Exception) {
            // Best-effort: a probe hiccup is NOT a
            // verdict — leave the row absent, the sealed reactive floor at
            // the 7 playback-open doors stays the fallback.
            Log.w(TAG, "probeDownloadCapability: probe fault for server=$serverId, verdict left absent", e)
        }
    }

    /**
     * Stamp site — see [witnessDao]'s own
     * KDoc. No-op when [witnessDao] is null. Stamps
     * from the raw [SubsonicSong] list (still in scope here), NOT the mapped
     * [com.voxmachinaaudio.player.network.library.NetworkTrack] list —
     * path/track# are DROPPED before that mapping.
     * [com.voxmachinaaudio.player.network.library.stampNetworkTrack]'s
     * own KDoc documents the duration-units contract; Subsonic's `duration`
     * is already native seconds, no conversion needed here.
     */
    private suspend fun stampWitnesses(songs: List<SubsonicSong>) {
        val dao = witnessDao ?: return
        val nowMs = System.currentTimeMillis()
        songs.forEach { song ->
            with(dao) {
                stampNetworkTrack(
                    serverId = serverId,
                    lane = ServerLane.SUBSONIC,
                    nativeId = song.id,
                    artist = song.artist,
                    album = song.album,
                    title = song.title,
                    trackNumber = song.track,
                    durationSec = song.duration,
                    mbid = song.musicBrainzId,
                    locatorPath = song.path,
                    nowMs = nowMs,
                )
            }
        }
    }

    /** Acquisition wrapper — see class KDoc "Transfer-tier acquisition". */
    private suspend fun <T> withTransferWork(block: suspend () -> T): T =
        browseSession?.withTransferWork(block) ?: block()

    /**
     * Maps a caught [SubsonicApiException]/[IOException]/[JSONException] to
     * the typed [BrowsePageResult] failure shape, mirroring
     * [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]'s
     * own accumulated-vs-empty PartialWithError/Error fork (`charter.§I.1` —
     * no silent failure). [SubsonicErrorCode] rows that name a credential/
     * authorization problem (40-44, 50) set `isAuthRequired = true`; every
     * other code, any [IOException] (genuine network failure), and any
     * [JSONException] (malformed response body — a
     * misconfigured reverse proxy serving HTML-as-200-JSON must surface as
     * this typed parse-failure Error, never crash the [Flow]) does not.
     *
     * **Credential-rejection trigger.** ONLY [SubsonicErrorCode.WRONG_CREDENTIALS]
     * (the attested positive-rejection code, doctrine's exact boundary — see
     * [onPositiveCredentialRejection]'s own KDoc) fires
     * [onPositiveCredentialRejection]; every other member of [AUTH_ERROR_CODES]
     * still sets `isAuthRequired = true` for the returned [BrowsePageResult]
     * but does NOT route here (a scheme-mismatch is not a credential
     * verdict). Called inline (this function already runs in a suspend
     * context) and wrapped in [runCatching] — a failure in the rejection
     * machinery must never crash the [Flow] this failure mapping serves.
     */
    private suspend fun mapFailureToBrowsePageResult(
        e: Exception,
        accumulatedTracks: List<NetworkTrack>,
        accumulatedContainers: List<NetworkContainer>,
    ): BrowsePageResult {
        val isAuthRequired = (e as? SubsonicApiException)?.code in AUTH_ERROR_CODES
        if ((e as? SubsonicApiException)?.code == SubsonicErrorCode.WRONG_CREDENTIALS) {
            runCatching { onPositiveCredentialRejection(serverId) }
        }
        // Trust-changed (ladder rung 4) live translation.
        // SubsonicApiClient never wraps IOException (class KDoc verified this
        // lane's cause chain is intact end-to-end), so a PinMismatchException
        // thrown inside TlsTrustLadder's handshake callback reaches this catch
        // as `e` itself or in `e`'s own cause chain, unwrapped.
        if (TlsRefusalClassifier.pinMismatch(e) != null) {
            runCatching { onTrustChanged(serverId) }
        }
        val cause = when (e) {
            is SubsonicApiException -> "The server rejected this request."
            is JSONException -> "The server sent a response that could not be understood."
            else -> "The server could not be reached."
        }
        // Log hygiene: never log e.message for a JSONException -- org.json's
        // messages routinely echo a fragment of the malformed response body
        // itself (e.g. "Value <html> ... of type java.lang.String cannot be
        // converted"), which would leak response-body content into the log.
        val logDetail = if (e is JSONException) "malformed response body" else e.message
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
     * The ROOT flat album sweep
     * ([browseAlbumSweep], `getAlbumList2`) is the ONLY sortable Subsonic
     * container; the artist index / an artist's albums / one album's tracks
     * all get [emptySet] — this class's own containerId-prefix
     * dispatch, same branches [browseTracks] itself uses.
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> =
        if (containerId == ROOT_CONTAINER_ID) SORTABLE_KEYS else emptySet()

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]) is NOT an
     * exact complement of [sortCapabilities] above — [isSearchContainer],
     * [PLAYLISTS_CONTAINER_ID], and [PLAYLIST_PREFIX] carve further
     * exceptions out of that complement, see their own paragraphs below.
     * Every OTHER container
     * [sortCapabilities] withholds (because
     * `getAlbumList2`'s own `type=` parameter cannot reach it) is
     * single-shot/unpaged and fully accumulated by the time a client re-sort
     * would run, so a client-side reorder is honest there. Offered for the
     * artist index ([ARTISTS_CONTAINER_ID]) and one artist's albums
     * ([ARTIST_PREFIX]) — the full
     * native candidate set (this lane's [NetworkTrack]/[NetworkContainer]
     * instances genuinely carry every field). [ROOT_CONTAINER_ID] stays
     * [emptySet] here — it is ALREADY server-tier above, never both.
     *
     * **A [SEARCH_PREFIX] container is WITHHELD too.** Search results arrive in the
     * server's relevance order, which is their meaning, and a search lists only the
     * one kind it asked for; a client re-sort would erase that order. Search is
     * paged to completion, but the withholding does not depend on completeness.
     * [TRACKS_CONTAINER_ID] is offered the full candidate set: its swept songs arrive in
     * the server's scan order, which carries no meaning, and the screen shows them in
     * the order [gatheredSort] names once the sweep is whole. On a server that does
     * not page, the tracks root lists no tracks and the screen shows no sort control.
     *
     * **The folder listings ([FOLDERS_CONTAINER_ID], [MUSIC_FOLDER_PREFIX], [DIR_PREFIX])** are
     * offered [FOLDER_SORTABLE_KEYS], the folder sort's own choices. **One album's tracks
     * ([ALBUM_PREFIX]) are WITHHELD**: the album lists in disc, track number and title order, as the
     * local album page, whatever order the views hold.
     *
     * **[PLAYLISTS_CONTAINER_ID]
     * offers only [BrowseSort.TITLE]: playlist rows carry no artist/album/
     * album-artist axis at all (a playlist is a list of tracks, not a
     * music-catalog entity), and [SubsonicApiClient.getPlaylists] is
     * single-shot (spec-unpaged), fully accumulated the instant it completes
     * -- the same client-tier completeness check [ARTISTS_CONTAINER_ID] already earns.
     * [BrowseSort.RECENT] is withheld here even though [SubsonicPlaylist.created]
     * genuinely threads onto [NetworkContainer.dateAddedEpochMs]: the playlist index offers Title only,
     * distinct
     * from an individual [PLAYLIST_PREFIX] container below, which is WITHHELD
     * entirely (see that arm's own KDoc).**
     *
     * **[PLAYLIST_PREFIX] -- WITHHELD -- [emptySet]. A
     * playlist's authored order IS its meaning; a client re-sort would erase
     * it. The chip hides because both tiers are empty
     * (`NetworkBrowseSort.shouldShowSortChip` union rule); the sort-capability rule governs
     * completeness, not this.**
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = when {
        containerId == ROOT_CONTAINER_ID || isSearchContainer(containerId) -> emptySet()
        containerId == PLAYLISTS_CONTAINER_ID -> PLAYLISTS_INDEX_SORTABLE_KEYS
        containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()
        containerId == ARTISTS_CONTAINER_ID ||
            containerId == PERFORMERS_CONTAINER_ID ||
            containerId == TRACKS_CONTAINER_ID ||
            containerId.startsWith(ARTIST_PREFIX) ||
            containerId.startsWith(PERFORMER_PREFIX) -> CLIENT_SORTABLE_KEYS
        // A folder listing: the folder sort's own choices (see [FOLDER_SORTABLE_KEYS]).
        isFolderListing(containerId) -> FOLDER_SORTABLE_KEYS
        // An album lists in disc, track and title order (see [browseAlbumTracks]); no sort applies.
        containerId.startsWith(ALBUM_PREFIX) -> emptySet()
        else -> emptySet()
    }

    /**
     * `search3.view` is baseline-universal across every Subsonic/OpenSubsonic
     * server this class targets.
     * Unconditionally `true`, deliberately NOT gated on
     * [SubsonicApiClient.probePagedSearchCapability]: that probe answers
     * a DIFFERENT question (does this server page the quoted empty query?), a suspend DB-backed read
     * incompatible with this method's synchronous-pure contract, and orthogonal
     * to whether `search3.view` itself exists (it always does).
     */
    public override fun supportsSearch(): Boolean = true

    /**
     * `getPlaylists.view`/
     * `getPlaylist.view` are baseline-universal across the
     * Subsonic/OpenSubsonic REST API surface this class targets, mirroring
     * [supportsSearch]'s own unconditional-`true` posture. Never gated on a
     * live capability probe -- this class holds no such probe for the
     * playlist endpoints (unlike [SubsonicApiClient.probePagedSearchCapability]'s
     * search-specific concern), and none is needed: `getPlaylists.view` is a
     * base-spec Subsonic REST endpoint, not an OpenSubsonic extension.
     */
    public override fun supportsPlaylists(): Boolean = true

    private val browseViewOffers = MutableStateFlow(
        mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Live(ROOT_CONTAINER_ID),
            LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live(ARTISTS_CONTAINER_ID),
            // Without a dossier a check can never run or be recorded.
            LibraryViewMode.ARTISTS to
                if (dossierDao == null) ViewOffer.Greyed(GreyedReason.UNANSWERED) else ViewOffer.Checking,
            LibraryViewMode.TRACKS to ViewOffer.Live(TRACKS_CONTAINER_ID),
            LibraryViewMode.FOLDERS to
                if (dossierDao == null) ViewOffer.Greyed(GreyedReason.UNANSWERED) else ViewOffer.Checking,
        ),
    )

    init {
        // A recorded row decides its view's offer before any visit opens; an absent row leaves it
        // checking until a visit's check settles it.
        dossierDao?.let { dao ->
            probeScope.launch(Dispatchers.IO) {
                viewChecks.forEach { check ->
                    try {
                        dao.byKey(serverId, check.endpointClass)?.rangeSupported?.let { capable ->
                            setOffer(check.view, check.offerFor(capable))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "row read fault for server=$serverId endpoint=${check.endpointClass}, offer left checking", e)
                    }
                }
            }
        }
    }

    /**
     * Albums (the flat album sweep at [ROOT_CONTAINER_ID]), Album Artists (the artist index at
     * [ARTISTS_CONTAINER_ID]) and Tracks (the tracks root at [TRACKS_CONTAINER_ID], always live: its
     * sweep is decided by the paged-search check when it loads) are live. Artists (the performers
     * root at [PERFORMERS_CONTAINER_ID]) follows the artist-roles row: [ViewOffer.Checking] while
     * the row is unknown, then live or greyed once it, or a visit's check, settles (see
     * [launchViewCheck]). Folders (the folders root at [FOLDERS_CONTAINER_ID]) follows the real-folders
     * row the same way.
     */
    public override fun browseViews(): StateFlow<Map<LibraryViewMode, ViewOffer>> = browseViewOffers

    /**
     * The artist index lists artists, the album sweep and an artist's own
     * listing list albums; every other container is [ContainersHeader.FOLDERS].
     */
    public override fun containersHeader(containerId: String): ContainersHeader = when {
        containerId == ROOT_CONTAINER_ID -> ContainersHeader.ALBUMS
        containerId == ARTISTS_CONTAINER_ID -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ARTISTS") ||
            containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUM_ARTISTS") -> ContainersHeader.ARTISTS
        containerId.startsWith("$SEARCH_PREFIX$SEARCH_TAG_ALBUMS") -> ContainersHeader.ALBUMS
        containerId == PERFORMERS_CONTAINER_ID -> ContainersHeader.ARTISTS
        containerId.startsWith(ARTIST_PREFIX) || containerId.startsWith(PERFORMER_PREFIX) -> ContainersHeader.ALBUMS
        else -> ContainersHeader.FOLDERS
    }

    /**
     * The search id for [query] issued from [view]: the [SEARCH_PREFIX] followed
     * by a kind tag (`t:` songs, `ar:` artists, `aa:` album artists, `al:`
     * albums) and the query. Folders has no search of its own and uses the song form.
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

    /**
     * The tracks root and the Artists root are gathered whole, then shown in title (name) order. The screen also reads
     * this as "this root lists no songs of its own unless its sweep gathers some": a
     * completed gathered root with no tracks states that songs are found by search.
     */
    public override fun gatheredSort(containerId: String): BrowseSort? =
        if (containerId == TRACKS_CONTAINER_ID || containerId == PERFORMERS_CONTAINER_ID || isArtistPage(containerId)) {
            BrowseSort.TITLE
        } else {
            null
        }

    /** An artist's page: a performer's (`"performer:"`) or an album artist's (`"artist:"`). */
    public override fun isArtistPage(containerId: String): Boolean =
        containerId.startsWith(ARTIST_PREFIX) || containerId.startsWith(PERFORMER_PREFIX)

    /** A folder listing: the Folders root, a music folder, or a directory. */
    public override fun isFolderListing(containerId: String): Boolean =
        containerId == FOLDERS_CONTAINER_ID ||
            containerId.startsWith(MUSIC_FOLDER_PREFIX) ||
            containerId.startsWith(DIR_PREFIX)

    /**
     * The whole tree under a music folder or a directory: its own songs, then each child
     * directory's (depth-first, the first level in [orderedChildIds] order and deeper levels by name, as the local folder tree, one `getMusicDirectory` at a time, each directory and song taken
     * once, no cap). Downloads resolve once for the tree and its songs are stamped. A fault
     * midway (any exception) is [FolderTreeResult.Failed] and returns no song. Null for the Folders root and for
     * any other container.
     */
    public override suspend fun folderTreeTracks(
        containerId: String,
        orderedChildIds: List<String>,
        onProgress: (Int) -> Unit,
    ): FolderTreeResult? {
        if (containerId == FOLDERS_CONTAINER_ID || !isFolderListing(containerId)) return null
        val credential = CredentialProviderRegistry.lookup(serverId) as? SubsonicCredentialProvider
            ?: return FolderTreeResult.Failed("This server's credentials are not available.")
        val songs = ArrayList<SubsonicSong>()
        val seenSongs = HashSet<String>()
        val seenDirs = HashSet<String>()
        val pending = ArrayDeque<String>()
        // Below the first level, subfolders walk by name, as the local folder tree orders every level.
        val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
        fun take(
            listing: SubsonicDirectoryListing,
            folderIds: List<String> = listing.folders.sortedWith(compareBy(collator) { it.name }).map { it.id },
        ) {
            listing.songs.filterTo(songs) { seenSongs.add(it.id) }
            pending.addAll(0, folderIds.distinct())
            onProgress(songs.size)
        }
        try {
            val first = withTransferWork {
                if (containerId.startsWith(MUSIC_FOLDER_PREFIX)) {
                    client.getIndexes(credential, containerId.removePrefix(MUSIC_FOLDER_PREFIX))
                } else {
                    client.getMusicDirectory(credential, containerId.removePrefix(DIR_PREFIX)).also {
                        seenDirs.add(containerId.removePrefix(DIR_PREFIX))
                    }
                }
            }
            // The first level walks in the order the screen shows it.
            val rank = orderedChildIds.withIndex().associate { it.value.removePrefix(DIR_PREFIX) to it.index }
            take(first, first.folders.map { it.id }.sortedBy { rank[it] ?: Int.MAX_VALUE })
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (!seenDirs.add(id)) continue
                take(withTransferWork { client.getMusicDirectory(credential, id) })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = mapFailureToBrowsePageResult(e, emptyList(), emptyList())
            return FolderTreeResult.Failed((failure as? BrowsePageResult.Error)?.cause ?: "The server could not be reached.")
        }
        val downloadsDisabled = resolveDownloadsDisabled(songs.firstOrNull()?.id)
        val tracks = songs.map { it.toNetworkTrack(serverId, client, downloadsDisabled) }
        stampWitnesses(songs)
        return FolderTreeResult.Tracks(tracks)
    }

    /** The 1-arg form is the songs form, so every id this lane builds is tagged. */
    public override fun searchContainerId(query: String): String = "$SEARCH_PREFIX$SEARCH_TAG_SONGS$query"

    /** See [LibrarySource.isSearchContainer] — this lane's own [SEARCH_PREFIX]. */
    public override fun isSearchContainer(containerId: String): Boolean = containerId.startsWith(SEARCH_PREFIX)

    // isPlaylistsContainer is not overridden: [PLAYLISTS_CONTAINER_ID] is the literal `"playlists"`, so this
    // lane inherits [LibrarySource.isPlaylistsContainer]'s default
    // (`containerId == "playlists"`) unchanged; see that KDoc.

    public companion object {
        /** Root containerId — the flat album sweep. Mirrors DLNA's `"0"` root convention. */
        public const val ROOT_CONTAINER_ID: String = "0"

        /** Sentinel containerId for the tracks root (lists no tracks itself; search finds songs). */
        public const val TRACKS_CONTAINER_ID: String = "tracks"

        /** Sentinel containerId for the artist-index entry point. */
        public const val ARTISTS_CONTAINER_ID: String = "artists"

        /** Sentinel containerId for the Artists root: the artist rows marked with the `artist` role. */
        public const val PERFORMERS_CONTAINER_ID: String = "performers"

        /**
         * containerId prefix for one performer's albums: `"performer:<n>:<id><name>"`, the artist id
         * of `n` characters followed by the artist's name (see [lengthPrefixed]).
         */
        internal const val PERFORMER_PREFIX: String = "performer:"

        /** Sentinel containerId for the Folders root: the server's music folders and their top-level directories. */
        public const val FOLDERS_CONTAINER_ID: String = "folders"

        /** containerId prefix for one music folder of a server that has several: `"musicfolder:<id>"`. */
        internal const val MUSIC_FOLDER_PREFIX: String = "musicfolder:"

        /** containerId prefix for one directory: `"dir:<id>"`, the server's directory id. */
        internal const val DIR_PREFIX: String = "dir:"

        /** The roots a visit to a view opens on; each one's collection starts the view checks. */
        private val VIEW_ROOT_IDS: Set<String> = setOf(
            ROOT_CONTAINER_ID,
            ARTISTS_CONTAINER_ID,
            TRACKS_CONTAINER_ID,
            PERFORMERS_CONTAINER_ID,
            FOLDERS_CONTAINER_ID,
        )

        /** Joins [first] and [second] as `"<first.length>:<first><second>"`, so a parser needs no delimiter in either. */
        internal fun lengthPrefixed(first: String, second: String): String = "${first.length}:$first$second"

        internal const val ARTIST_PREFIX: String = "artist:"
        internal const val ALBUM_PREFIX: String = "album:"

        /** Sentinel containerId for the server-playlists index entry point.
         *  Mirrors [ARTISTS_CONTAINER_ID]'s
         *  own sentinel-string shape (a fixed literal, not a prefix). */
        public const val PLAYLISTS_CONTAINER_ID: String = "playlists"

        /** containerId prefix for one playlist's own track listing.
         *  Mirrors [ARTIST_PREFIX]/[ALBUM_PREFIX]'s
         *  own round-trip discipline: the remainder of the containerId after
         *  this prefix is the literal Subsonic playlist id. */
        internal const val PLAYLIST_PREFIX: String = "playlist:"

        /** The synthetic root-folder row itself.
         *  `childCount = null` (
         *  this folder's child count is not known without a fetch, mirroring
         *  every other sentinel-shaped root entry's own null default). The
         *  exact string `"Server Playlists"` (R4) is a single greppable
         *  literal here, never composed from concatenation. */
        private val PLAYLISTS_FOLDER = NetworkContainer(id = PLAYLISTS_CONTAINER_ID, title = "Server Playlists", childCount = null)

        /** containerId prefix for the search entry point.
         *  Value-identical to
         *  [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource.SEARCH_PREFIX]/
         *  [com.voxmachinaaudio.player.network.plex.PlexLibrarySource.SEARCH_PREFIX]
         *  (each lane owns its own const — no
         *  hoisted shared const at [LibrarySource]). The remainder of the
         *  containerId after this prefix is the literal search query string,
         *  round-tripped exactly as [ARTIST_PREFIX]/[ALBUM_PREFIX] round-trip
         *  their ids. */
        public const val SEARCH_PREFIX: String = "search:"

        private const val SEARCH_TAG_SONGS: String = "t:"
        private const val SEARCH_TAG_ARTISTS: String = "ar:"
        private const val SEARCH_TAG_ALBUM_ARTISTS: String = "aa:"
        private const val SEARCH_TAG_ALBUMS: String = "al:"
        private const val ROLE_ARTIST: String = "artist"
        private const val ROLE_ALBUM_ARTIST: String = "albumartist"

        /** The message a search ends with when Navidrome refuses a too-short query. */
        private const val SEARCH_TOO_SHORT_CAUSE: String = "This server needs at least two characters to search."

        /** What a performer's listing says when no song credited to that artist was found. */
        private const val NO_SONGS_BY_ARTIST_CAUSE: String = "No songs by this artist were found on this server."

        /** The message a tracks sweep that gathered songs ends with when the server stops answering. */
        private const val TRACKS_FAULT_CAUSE: String = "The server stopped answering; only part of the library is shown."

        private const val TRUST_CAUSE_DEPTH: Int = 12

        /** The message the tracks root ends with when the paged-search check got no answer. */
        private const val PAGED_CHECK_UNANSWERED_CAUSE: String =
            "This server did not answer; songs are found by search for now."

        /** The message a search sweep ends with when the server repeats results. */
        private const val SEARCH_REPEAT_CAUSE: String = "The server sent the same results twice; the results gathered so far are shown."

        /** Results requested per `search3.view` call. */
        private const val SEARCH_PAGE_SIZE: Int = 500

        /** Pagination safety cap for [browseAlbumSweep] — mirrors
         *  [com.voxmachinaaudio.player.network.content.ContentDirectoryClient.MAX_BROWSE_ITERATIONS]. */
        internal const val MAX_ALBUM_PAGE_ITERATIONS: Int = 500

        /**
         * `endpointClass` vocabulary constant for the downloads-capability
         * dossier row, mirroring
         * [SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH]'s own placement
         * (owned by the reader class, per the `dossierRangeWitnessSink`
         * factory KDoc's "e.g. `JellyfinLibrarySource.ENDPOINT_CLASS_STREAM`"
         * precedent). Written by [SubsonicDownloadWitnessSink]; read by
         * [browseAlbumTracks] via [dossierDao].
         */
        public const val ENDPOINT_CLASS_DOWNLOAD: String = "subsonic-download"

        /**
         * `endpointClass` of the dossier row that records whether this server pages the
         * quoted empty query ([SubsonicApiClient.probePagedSearchCapability]); `rangeSupported`
         * carries capable / not capable, and an absent row is unknown. Written by
         * [pagedSweepVerdict]; read there for [browseTracksRoot]. The row
         * `subsonic-search3-empty-query` that preceded it is not read by anything.
         */
        public const val ENDPOINT_CLASS_SEARCH3_PAGED: String = "subsonic-search3-paged"

        /**
         * `endpointClass` of the dossier row that records whether this server marks artist roles
         * ([SubsonicApiClient.probeArtistRoles]); `rangeSupported` carries capable / not capable,
         * and an absent row is unknown. Written by [readOrProbe] through [settleOffer].
         */
        public const val ENDPOINT_CLASS_ARTIST_ROLES: String = "subsonic-artist-roles"

        /**
         * `endpointClass` of the dossier row that records whether this server has real folders
         * ([SubsonicApiClient.probeRealFolders]); `rangeSupported` carries capable / not capable,
         * and an absent row is unknown. Written by [readOrProbe] through [settleOffer].
         */
        public const val ENDPOINT_CLASS_REAL_FOLDERS: String = "subsonic-real-folders"

        private val AUTH_ERROR_CODES: Set<Int> = setOf(
            SubsonicErrorCode.WRONG_CREDENTIALS,
            SubsonicErrorCode.TOKEN_AUTH_NOT_SUPPORTED_FOR_LDAP,
            SubsonicErrorCode.AUTH_MECHANISM_NOT_SUPPORTED,
            SubsonicErrorCode.MULTIPLE_CONFLICTING_AUTH_MECHANISMS,
            SubsonicErrorCode.INVALID_API_KEY,
            SubsonicErrorCode.NOT_AUTHORIZED,
        )

        private const val TAG = "SubsonicLibrarySource"

        /**
         * [BrowseSort] subset [sortCapabilities] offers for [ROOT_CONTAINER_ID]
         * — restricted to the
         * DISTINCT orderings [toAlbumListType] actually produces at this
         * container's granularity (every row IS an album, so TITLE and ALBUM
         * both read "alphabetical by album name" and are redundant; ARTIST
         * and ALBUM_ARTIST both read "alphabetical by album-credited artist"
         * and are redundant). Offering a redundant key would let a listener
         * pick "Title" expecting a distinct ordering from "Album" and see no
         * change — the dishonest-capability failure mode the capability honesty
         * gate exists to prevent. TITLE and ARTIST are DROPPED; their sibling
         * (ALBUM, ALBUM_ARTIST respectively) is kept as the canonical name
         * for that ordering at this scope.
         */
        private val SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.ALBUM,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers for the Album Artists
         * index ([ARTISTS_CONTAINER_ID]), the Artists root ([PERFORMERS_CONTAINER_ID]), the tracks
         * root ([TRACKS_CONTAINER_ID]) and an artist's page ([ARTIST_PREFIX], [PERFORMER_PREFIX]). These
         * containers' [NetworkTrack]/[NetworkContainer] instances genuinely
         * carry every field this set names (subject to the caller's own
         * actual-data prune for [BrowseSort.ALBUM_ARTIST]/[BrowseSort.RECENT]
         * — see [LibrarySource.clientSortCapabilities]'s own KDoc on the
         * OpenSubsonic-extension caveat). A [SEARCH_PREFIX] container is
         * NOT among them — it is withheld to [emptySet] (results keep the
         * server's relevance order). [PLAYLISTS_CONTAINER_ID] and
         * [PLAYLIST_PREFIX] narrow and withhold this set further still —
         * see [clientSortCapabilities]'s own KDoc for the per-shape
         * reasoning.
         */
        private val CLIENT_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
            BrowseSort.ALBUM_ARTIST,
            BrowseSort.RECENT,
        )

        /**
         * The folder sort's choices: local's folder sorts that a network track can be ordered by
         * (title, artist, album, recently added). File name, track number and oldest-first are
         * not offered: a network track carries no file name or track number, and [BrowseSort] has
         * no oldest-first order.
         */
        private val FOLDER_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
            BrowseSort.RECENT,
        )

        /** [BrowseSort] candidate set [clientSortCapabilities] offers for
         *  [PLAYLISTS_CONTAINER_ID]
         *  TITLE only. See [clientSortCapabilities]'s own KDoc for the full
         *  reasoning (no artist/album axis on a playlist row; RECENT withheld). */
        private val PLAYLISTS_INDEX_SORTABLE_KEYS: Set<BrowseSort> = setOf(BrowseSort.TITLE)
    }
}

/**
 * Maps [BrowseSort] onto `getAlbumList2`'s own `type=` vocabulary.
 * [BrowseSort.ServerDefault] maps to
 * `"alphabeticalByName"` — the EXACT value [SubsonicLibrarySource.browseAlbumSweep]
 * sent when no sort is chosen (see [BrowseSort] class KDoc).
 * [BrowseSort.TITLE]/[BrowseSort.ALBUM] both read as "alphabetical by album
 * name" — Subsonic's `getAlbumList2` has no separate title-vs-album-name
 * axis at this ROOT album-sweep level (there is no per-track title to sort
 * by; every row here IS an album). [BrowseSort.ARTIST]/[BrowseSort.ALBUM_ARTIST]
 * both map to `"alphabeticalByArtist"` — the ID3-tree album-list endpoint
 * has one artist axis, the album-credited artist, matching this class's own
 * ID3 discipline (class KDoc "containerId scheme").
 */
private fun BrowseSort.toAlbumListType(): String = when (this) {
    BrowseSort.ServerDefault, BrowseSort.TITLE, BrowseSort.ALBUM -> "alphabeticalByName"
    BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST -> "alphabeticalByArtist"
    BrowseSort.RECENT -> "newest"
}

/** Adapts a [SubsonicArtistRef] into a lane-neutral [NetworkContainer]. */
private fun SubsonicArtistRef.toContainer(): NetworkContainer =
    NetworkContainer(id = "${SubsonicLibrarySource.ARTIST_PREFIX}$id", title = name, childCount = albumCount)

/**
 * Adapts a [SubsonicArtistRef] marked with the `artist` role into a performer container: it
 * opens that artist's credited songs (never `getArtist`, which a performer-only artist leaves
 * empty). No child count: the artist's `albumCount` counts album credits only.
 */
private fun SubsonicArtistRef.toPerformerContainer(): NetworkContainer =
    NetworkContainer(
        id = "${SubsonicLibrarySource.PERFORMER_PREFIX}${SubsonicLibrarySource.lengthPrefixed(id, name)}",
        title = name,
        childCount = null,
    )

/** The plain album container of the album [song] belongs to; [song] must carry an album id. */
private fun songAlbumContainer(song: SubsonicSong): NetworkContainer =
    NetworkContainer(
        id = "${SubsonicLibrarySource.ALBUM_PREFIX}${requireNotNull(song.albumId)}",
        title = song.album.orEmpty(),
        childCount = null,
        albumArtist = song.albumArtist,
    )

/**
 * Adapts a [SubsonicAlbumRef] into a lane-neutral [NetworkContainer].
 * [SubsonicAlbumRef.artist]/[SubsonicAlbumRef.created]
 * thread onto [NetworkContainer.albumArtist]/[NetworkContainer.dateAddedEpochMs] —
 * the cheap album-granularity evidence this endpoint already returns per-row
 * (no additional HTTP fetch).
 */
private fun SubsonicAlbumRef.toContainer(): NetworkContainer =
    NetworkContainer(
        id = "${SubsonicLibrarySource.ALBUM_PREFIX}$id",
        title = name,
        childCount = songCount,
        albumArtist = artist,
        dateAddedEpochMs = parseIso8601ToEpochMs(created),
    )

/**
 * Adapts a [SubsonicPlaylist] into a lane-neutral [NetworkContainer].
 * [SubsonicPlaylist.created] threads onto
 * [NetworkContainer.dateAddedEpochMs] via the SAME [parseIso8601ToEpochMs]
 * parser [SubsonicAlbumRef.toContainer] already uses (this lane's playlist
 * row carries the identical ISO-8601 shape) -- carried on the row for
 * completeness even though [SubsonicLibrarySource.clientSortCapabilities]
 * withholds [BrowseSort.RECENT] at [SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID]
 * (see that method's own KDoc).
 */
private fun SubsonicPlaylist.toContainer(): NetworkContainer =
    NetworkContainer(
        id = "${SubsonicLibrarySource.PLAYLIST_PREFIX}$id",
        title = name,
        childCount = songCount,
        dateAddedEpochMs = parseIso8601ToEpochMs(created),
    )

/**
 * Adapts a [SubsonicSong] (Subsonic `Child`) into a lane-neutral
 * [NetworkTrack] — the ONLY mapping site from [SubsonicSong] to
 * [NetworkTrack] in this file. See [SubsonicLibrarySource] class KDoc
 * "Byte-honesty" for why [uri] is [SubsonicApiClient.buildDownloadUrl] —
 * the download-first primary (`stream.view?format=raw` is the documented
 * dossier-driven fallback, not built here) — and "Advertised.SourceFile /
 * transcodeDeclared" for the [Advertised.SourceFile] population — SOURCE-FILE
 * catalog truth (`suffix`/`contentType`/`transcodedContentType`/
 * `transcodedSuffix`), never the `stream`/`download` endpoint's own response.
 *
 * [uri]/[NetworkTrack.albumArtUri] are both built via [client]'s
 * credential-free URL builders (decoration happens only at the three
 * sanctioned [com.voxmachinaaudio.player.network.credential.CredentialProvider.decorateUrl]
 * sites, never here — `uriString` stays the
 * credential-free write key).
 *
 * **[downloadsDisabled] .** `true`
 * only on a witnessed `(serverId, `[SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD]`)`
 * dossier verdict (see [SubsonicLibrarySource.browseAlbumTracks]'s own fresh
 * per-collection read) — then [uri] is [client]'s [SubsonicApiClient.buildStreamUrl]
 * (`format=raw`, the documented fallback) instead of [SubsonicApiClient.buildDownloadUrl].
 * `false` (the default) is
 * byte-identical to the plain download URL.
 */
private fun SubsonicSong.toNetworkTrack(
    serverId: String,
    client: SubsonicApiClient,
    downloadsDisabled: Boolean = false,
): NetworkTrack =
    NetworkTrack(
        serverId = serverId,
        id = id,
        uri = if (downloadsDisabled) client.buildStreamUrl(id) else client.buildDownloadUrl(id),
        title = title,
        artist = artist,
        album = album,
        albumArtUri = coverArt?.let { client.buildCoverArtUrl(it) },
        durationMs = duration?.let { it.toLong() * 1000L },
        advertised = Advertised.SourceFile(
            suffix = suffix,
            contentType = contentType,
            transcodedContentType = transcodedContentType,
            transcodedSuffix = transcodedSuffix,
            bitDepth = bitDepth,
            samplingRate = samplingRate,
            // Catalog byte-size
            // carried as witness evidence — see [Advertised.SourceFile.sizeBytes]
            // KDoc for why it is carriage-only (no comparator without a
            // ratified tolerance).
            sizeBytes = size,
        ),
        mbid = musicBrainzId,
        // albumArtist is SERVER-DEPENDENT
        // (OpenSubsonic displayAlbumArtist/albumArtists[] extension, null on
        // legacy Subsonic/Airsonic); dateAddedEpochMs threads SubsonicSong.created
        // through
        // the shared ISO-8601 parser, null-tolerant on any malformed/absent value.
        albumArtist = albumArtist,
        dateAddedEpochMs = parseIso8601ToEpochMs(created),
    )
