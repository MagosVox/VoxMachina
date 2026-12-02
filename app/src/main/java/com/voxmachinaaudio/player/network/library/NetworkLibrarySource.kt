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

import android.util.Log
import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.userMessage
import com.voxmachinaaudio.player.network.content.userVisibleCopy
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.ContentDirectoryClient
import com.voxmachinaaudio.player.network.content.DIDLContainer
import com.voxmachinaaudio.player.network.content.DIDLItem
import com.voxmachinaaudio.player.network.content.DIDLResource
import com.voxmachinaaudio.player.network.discovery.DiscoveredDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/**
 * Library-layer adapter wrapping a single discovered UPnP MediaServer.
 *
 * Exposes [browseTracks] as a paginated [Flow] over [BrowsePageResult]. Pagination
 * is implemented internally via repeated [ContentDirectoryBrowser.browse] calls;
 * callers receive progressive [BrowsePageResult.Page] emissions as pages arrive.
 *
 * **Scope binding:**
 * Each [NetworkLibrarySource] is given a [CoroutineScope] owned by
 * [NetworkSourceCoordinator]. When the corresponding server is removed from the
 * discovered device list, the coordinator cancels this scope — which terminates
 * any in-flight [browseTracks] Flow via structured coroutine cancellation.
 *
 * **BrowseOutcome translation:**
 * [BrowseOutcome] is NOT leaked past this class. The [BrowsePageResult] sealed type
 * is the library-layer contract for all callers (`charter.§I.1`).
 *
 * **DIDL adapter:** this class is
 * also the ONLY site that maps DLNA's `DIDLItem`/`DIDLResource`/`DIDLContainer`
 * wire model into the lane-neutral [NetworkTrack]/[NetworkContainer]/[Advertised.Didl]
 * types — via the private [DIDLItem.toNetworkTrack] / [DIDLContainer.toNetworkContainer]
 * extension functions below. DIDL types do not escape this file; every consumer past
 * this adapter (UI, engine, [BrowsePageResult]) sees only the neutral model, with
 * byte-identical strings/verdicts reaching the same comparisons.
 *
 * **[LibrarySource] seam:** this class implements
 * [LibrarySource] — the protocol-agnostic browse contract ([serverId],
 * [friendlyName], [browseTracks] over [BrowsePageResult]) that a future
 * native-lane server (Subsonic/Jellyfin/Plex) will also implement.
 * [controlUrl] and [scope] are DLNA-specific / coordinator-owned and
 * deliberately stay off that interface.
 *
 * @property serverId Canonical server UUID — [DiscoveredDevice.uuid].
 * @property friendlyName Human-readable UPnP friendly name from the device description
 *   (e.g. "Plex Media Server on NAS"). Equality is still keyed on [serverId]; this
 *   field is display-only.
 * @property controlUrl ContentDirectory:1 SOAP control endpoint URL.
 * @property contentDirectoryClient Shared SOAP client for Browse actions.
 * @property scope CoroutineScope owned by [NetworkSourceCoordinator]; cancelled on
 *   server removal to terminate in-flight pagination.
 */
public class NetworkLibrarySource internal constructor(
    public override val serverId: String,
    public override val friendlyName: String,
    /**
     * Visible to [NetworkSourceCoordinator]'s reconciliation only: a retained
     * source whose device re-announces with a DIVERGED control endpoint (same UDN,
     * new LOCATION — server restart on a new port) must be rebuilt, or it keeps a
     * dead controlUrl forever while deadline refreshes keep prune from firing.
     */
    internal val controlUrl: String,
    private val contentDirectoryClient: ContentDirectoryBrowser,
    public val scope: CoroutineScope,
) : LibrarySource {

    /**
     * Paginates through all items in [containerId], emitting [BrowsePageResult]
     * variants progressively.
     *
     * **Termination conditions:**
     * 1. Normal: an empty page (`numberReturned == 0`), or the declared
     *    `totalMatches` reached when the server supplied a known positive total —
     *    emits [BrowsePageResult.Completed]. A short-but-non-empty page with the
     *    total not yet reached continues the loop: ContentDirectory:1 permits
     *    short pages at server discretion (Twonky/WMP-era page caps).
     * 1b. Repeated page: a non-empty page whose raw
     *    DIDL item + container ids equal the previous page's means the server is
     *    not honouring `StartingIndex` — emits [BrowsePageResult.PartialWithError]
     *    (or [BrowsePageResult.Error] when nothing has been gathered) BEFORE the
     *    repeat is emitted or accumulated, with a named [Log.w]. Compared on the
     *    raw ids, pre-filter, so a page of all-unselectable items still compares.
     *    Never [BrowsePageResult.Completed] — the loop cannot know the listing is
     *    whole. Reachable whenever two consecutive non-empty pages carry identical
     *    ids, known total or not: this check runs BEFORE arm 1's total test on the
     *    same page, so a server that declares a total it then fails to reach while
     *    repeating pages ends here, not by arm 1. A known total that IS reached
     *    on a non-repeating page still ends by arm 1 as before.
     * 2. Cap hit: [ContentDirectoryClient.MAX_BROWSE_ITERATIONS] reached — emits
     *    [BrowsePageResult.PartialWithError] with a named [Log.w].
     *    Its copy states the loop's OWN ceiling, not what the server holds.
     * 3. Mid-loop server error: [BrowseOutcome.NetworkError] or [BrowseOutcome.Truncated]
     *    after items already collected — emits [BrowsePageResult.PartialWithError].
     * 4. Total failure: [BrowseOutcome.Fault], [BrowseOutcome.AuthRequired], or first-page
     *    [BrowseOutcome.NetworkError] — emits [BrowsePageResult.Error].
     *
     * Items with no selectable resource (per §XI.C.2) are silently filtered; they do
     * not produce an error. [Advertised.Didl.allResourcesTranscoded] is carried through
     * from [DIDLItem.allResourcesTranscoded] unchanged.
     *
     * Plex normalization: `totalMatches = -1` is stored as `Int.MAX_VALUE` by
     * [BrowseResult] and treated as UNKNOWN — the loop continues until an empty
     * page, bounded by the iteration cap.
     * `totalMatches == 0` is likewise unknown per the CD:1 template.
     *
     * **Cancellation contract:** if [NetworkSourceCoordinator] cancels [scope] (server
     * removed via SSDP bye-bye or timeout), the flow emits a terminal
     * [BrowsePageResult.PartialWithError] or [BrowsePageResult.Error] on the next
     * iteration boundary via a [scope.isActive] check, then terminates. This check
     * occurs at iteration boundaries only — an in-flight
     * [ContentDirectoryBrowser.browse] call will run to completion (its own coroutine
     * suspension is subject to the collector's scope, not the source's).
     * Cancellation is structurally enforced by this guard.
     *
     * @param containerId ContentDirectory object ID to browse (e.g. `"0"` for root).
     * @param requestedPageSize Maximum items per Browse call (default 200).
     * @return Cold [Flow] of [BrowsePageResult]; each collection is a fresh pagination.
     */
    // Kotlin forbids re-declaring a default parameter value on an override —
    // the default lives on LibrarySource.browseTracks; it still applies at
    // call sites statically typed as this concrete class (documented Kotlin
    // behaviour: defaults resolve from the declaration, not the call-site type).
    public override fun browseTracks(
        containerId: String,
        requestedPageSize: Int,
        sort: BrowseSort,
    ): Flow<BrowsePageResult> = flow {
        var startingIndex = 0
        var iterations = 0
        var previousPageIds: List<String>? = null
        val accumulatedTracks = mutableListOf<NetworkTrack>()
        val accumulatedContainers = mutableListOf<NetworkContainer>()

        while (iterations < ContentDirectoryClient.MAX_BROWSE_ITERATIONS) {
            // Short-circuit if the source has been removed from the coordinator.
            if (!scope.isActive) {
                if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
                    emit(
                        BrowsePageResult.PartialWithError(
                            tracks = accumulatedTracks.toList(),
                            containers = accumulatedContainers.toList(),
                            // Plain language on glass; identity in the log.
                            cause = "The server became unavailable before this folder finished loading.",
                        ),
                    )
                } else {
                    emit(
                        BrowsePageResult.Error(
                            cause = "The server is no longer available.",
                            isAuthRequired = false,
                            realm = null,
                        ),
                    )
                }
                return@flow
            }

            val outcome = contentDirectoryClient.browse(
                controlUrl = controlUrl,
                containerId = containerId,
                startingIndex = startingIndex,
                requestedCount = requestedPageSize,
            )

            when (outcome) {
                is BrowseOutcome.Success -> {
                    // No-progress terminal (KDoc
                    // termination 1b). Raw DIDL ids, pre-filter, so a page of
                    // all-unselectable items still compares.
                    val pageIds = outcome.result.items.map { it.id } + outcome.result.containers.map { it.id }
                    if (pageIds.isNotEmpty() && pageIds == previousPageIds) {
                        Log.w(
                            TAG,
                            "server repeated the page at startingIndex=$startingIndex — no progress " +
                                "(container=$containerId server=$serverId)",
                        )
                        // The surface's own nouns only (server, entries):
                        // no "page"/"offset"/"listing" vocabulary on glass.
                        val cause = "The server sent the same entries twice; the entries gathered so far are shown."
                        if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
                            emit(
                                BrowsePageResult.PartialWithError(
                                    tracks = accumulatedTracks.toList(),
                                    containers = accumulatedContainers.toList(),
                                    cause = cause,
                                ),
                            )
                        } else {
                            emit(BrowsePageResult.Error(cause = cause, isAuthRequired = false, realm = null))
                        }
                        return@flow
                    }
                    previousPageIds = pageIds

                    val pageTracks = outcome.result.items.mapNotNullToNetworkTracks(serverId)
                    val pageContainers = outcome.result.containers.map { it.toNetworkContainer() }
                    emit(BrowsePageResult.Page(pageTracks, pageContainers))
                    accumulatedTracks.addAll(pageTracks)
                    accumulatedContainers.addAll(pageContainers)

                    // Termination rule: ContentDirectory:1 §2.7.4.2 permits a
                    // server to return FEWER objects than requested at its own
                    // discretion (Twonky/WMP-era 30/50/100-item page caps), so a
                    // short page is NOT proof of the last page. Terminate on:
                    // 1. An empty page — no server has more to give.
                    // 2. totalMatches reached — when the server declared a real
                    //    total (positive and known; 0 means "unknown" per the CD:1
                    //    template when RequestedCount != 0, and Plex's -1 is
                    //    normalized to Int.MAX_VALUE = unknown by [BrowseResult]).
                    // An unknown total loops until the empty page, still bounded
                    // by MAX_BROWSE_ITERATIONS.
                    val numberReturned = outcome.result.numberReturned
                    val totalMatches = outcome.result.totalMatches
                    val totalKnownAndReached = totalMatches in 1 until Int.MAX_VALUE &&
                        startingIndex + numberReturned >= totalMatches
                    if (numberReturned <= 0 || totalKnownAndReached) {
                        emit(
                            BrowsePageResult.Completed(
                                totalTracks = accumulatedTracks.size,
                                totalContainers = accumulatedContainers.size,
                            ),
                        )
                        return@flow
                    }
                    startingIndex += numberReturned
                }

                is BrowseOutcome.NetworkError -> {
                    // The raw message carries
                    // parser/protocol vocabulary (SAXException, DIDL-Lite, SOAP) and
                    // exception text — diagnostics-only, per the same discipline the
                    // ScanStatus surface declares. Glass gets the authored
                    // userVisibleCopy; the raw truth goes to the log.
                    Log.w(TAG, "Browse network error (server=$serverId): ${outcome.message}")
                    if (accumulatedTracks.isNotEmpty() || accumulatedContainers.isNotEmpty()) {
                        emit(
                            BrowsePageResult.PartialWithError(
                                tracks = accumulatedTracks.toList(),
                                containers = accumulatedContainers.toList(),
                                cause = outcome.userVisibleCopy(),
                            ),
                        )
                    } else {
                        emit(
                            BrowsePageResult.Error(
                                cause = outcome.userVisibleCopy(),
                                isAuthRequired = false,
                                realm = null,
                            ),
                        )
                    }
                    return@flow
                }

                is BrowseOutcome.Truncated -> {
                    Log.w(TAG, "Browse truncated (server=$serverId): ${outcome.cause}")
                    // Merge the partial page's items with previously accumulated items and emit as PartialWithError.
                    val pageTracks = outcome.result.items.mapNotNullToNetworkTracks(serverId)
                    val pageContainers = outcome.result.containers.map { it.toNetworkContainer() }
                    accumulatedTracks.addAll(pageTracks)
                    accumulatedContainers.addAll(pageContainers)
                    emit(
                        BrowsePageResult.PartialWithError(
                            tracks = accumulatedTracks.toList(),
                            containers = accumulatedContainers.toList(),
                            // Authored copy on glass; raw SAX
                            // detail logged above at the outcome site.
                            cause = outcome.userVisibleCopy(),
                        ),
                    )
                    return@flow
                }

                is BrowseOutcome.Fault -> {
                    // Raw fault truth to the log
                    // (glass gets only the authored userMessage table).
                    Log.w(
                        TAG,
                        "Browse SOAP fault (server=$serverId): code=${outcome.upnpErrorCode} " +
                            "desc=${outcome.upnpErrorDescription} faultString=${outcome.faultString}",
                    )
                    // Prefer the typed UPnPError errorCode mapping when present;
                    // falls back to faultString when the server didn't include
                    // <detail>/<UPnPError> in the SOAP fault.
                    emit(
                        BrowsePageResult.Error(
                            cause = outcome.userMessage(),
                            isAuthRequired = false,
                            realm = null,
                        ),
                    )
                    return@flow
                }

                is BrowseOutcome.AuthRequired -> {
                    emit(
                        BrowsePageResult.Error(
                            cause = BrowseOutcome.AUTH_REQUIRED_USER_COPY,
                            isAuthRequired = true,
                            realm = outcome.realm,
                        ),
                    )
                    return@flow
                }
            }

            iterations++
        }

        // Pagination cap hit: emit PartialWithError + named Log.w.
        Log.w(
            TAG,
            "pagination cap hit at ${ContentDirectoryClient.MAX_BROWSE_ITERATIONS} " +
                "iterations for container=$containerId server=$serverId",
        )
        emit(
            BrowsePageResult.PartialWithError(
                tracks = accumulatedTracks.toList(),
                containers = accumulatedContainers.toList(),
                // The cap is this loop's ceiling, not a
                // fact about the server — the copy claims only what is known.
                cause = "This browse stopped before the server finished; the entries gathered so far are shown.",
            ),
        )
    }

    /**
     * DLNA/UPnP ContentDirectory:1 exposes no `GetSortCapabilities`-derived
     * client-facing sort parameter this class negotiates, so
     * guessing a `SortCriteria` string a server
     * might silently ignore would be a faked capability, the one dishonest
     * answer. Unconditionally empty for every
     * [containerId] — no sort control is ever offered for this lane.
     */
    public override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()

    /**
     * The CLIENT tier ([LibrarySource.clientSortCapabilities]) is where DLNA
     * DOES offer a re-sort, unconditionally, for every [containerId].
     * Unlike the server tier above (no
     * `GetSortCapabilities`-derived parameter this class negotiates), a
     * client-side reorder over an already-accumulated container needs no
     * server cooperation at all. Only [BrowseSort.TITLE]/[BrowseSort.ARTIST]/
     * [BrowseSort.ALBUM] are offered, though:
     * DLNA/UPnP ContentDirectory:1's DIDL-Lite carries no
     * "album-credited artist" or "date added to library" field this lane
     * parses ([NetworkTrack.albumArtist]/[NetworkTrack.dateAddedEpochMs] are
     * always null here) — [BrowseSort.ALBUM_ARTIST] and [BrowseSort.RECENT]
     * are structurally absent from this lane's candidate set, not merely
     * pruned by the caller's actual-data check.
     */
    public override fun clientSortCapabilities(containerId: String): Set<BrowseSort> = CLIENT_SORTABLE_KEYS

    /**
     * DLNA/UPnP ContentDirectory:1 exposes no client-facing `Search()` action
     * this class negotiates (hide-when-unsupported; mirrors [sortCapabilities]'s own
     * unconditional-empty posture above). Unconditionally `false` — the UI
     * renders no search field for this lane at all, so [searchContainerId]/
     * [isSearchContainer] (interface defaults, not overridden here) are never
     * reached in practice.
     *
     * **[LibrarySource.supportsPlaylists] is likewise NOT overridden here.**
     * UPnP `ContentDirectory:1`
     * playlist containers expose their tracks as `<item @refID>` references
     * (a reference back into the recursive object namespace, not an inline
     * item) that require a `BrowseMetadata` resolution this class never
     * implements ([ContentDirectoryClient.kt] `:103` — this class delegates
     * every `Browse` SOAP call to that client and has no second resolution
     * path). Rather than emit a playlist folder this lane cannot truthfully
     * resolve, DLNA stays on [LibrarySource.supportsPlaylists]'s own
     * hide-when-unsupported `false` default — no marker, no override,
     * mirroring this method's own unconditional-`false` posture above.
     */
    public override fun supportsSearch(): Boolean = false

    private companion object {
        private const val TAG = "NetworkLibrarySource"

        /**
         * [BrowseSort] candidate set [clientSortCapabilities] offers
         * unconditionally:
         * ALBUM_ARTIST/RECENT excluded (no honest wire field this lane
         * parses), TITLE/ARTIST/ALBUM kept (both track- and container-level
         * fields DLNA genuinely carries).
         */
        private val CLIENT_SORTABLE_KEYS: Set<BrowseSort> = setOf(
            BrowseSort.TITLE,
            BrowseSort.ARTIST,
            BrowseSort.ALBUM,
        )
    }
}

// DIDL adapter: the ONLY site that maps DLNA wire types to the lane-neutral
// NetworkTrack/NetworkContainer/Advertised.Didl model.
// DIDL types (DIDLItem/DIDLResource/
// DIDLContainer) must not be referenced past this point in the file, nor by
// any consumer outside network.content + this adapter.

/**
 * Maps [items] to lane-neutral [NetworkTrack]s for [serverId], selecting each
 * item's resource per [ContentDirectoryClient.selectResource] (§XI.C.2).
 * Items with no selectable resource are silently filtered — mirrors the
 * pre-adapter `mapNotNull` behaviour exactly.
 */
private fun List<DIDLItem>.mapNotNullToNetworkTracks(serverId: String): List<NetworkTrack> =
    mapNotNull { item ->
        val resource = ContentDirectoryClient.selectResource(item) ?: return@mapNotNull null
        item.toNetworkTrack(serverId, resource)
    }

/**
 * Adapts a [DIDLItem] + its selected [DIDLResource] into a lane-neutral
 * [NetworkTrack]. [Advertised.Didl.protocolInfo] carries [resource.protocolInfo]
 * whole — the single parsing site for MIME extraction stays
 * [NetworkTrack.toPlaybackRequest] (via `extractMime`).
 */
private fun DIDLItem.toNetworkTrack(serverId: String, resource: DIDLResource): NetworkTrack = NetworkTrack(
    serverId = serverId,
    id = id,
    uri = resource.uri,
    title = title,
    artist = artist,
    album = album,
    albumArtUri = albumArtUri,
    durationMs = resource.durationMs,
    advertised = Advertised.Didl(
        protocolInfo = resource.protocolInfo,
        allResourcesTranscoded = allResourcesTranscoded,
        // The selected resource's
        // DIDL-attested sampleFrequency/bitsPerSample, parsed by
        // DidlLiteHandler,
        // carried through so the numeric contradiction witness
        // (TranscodingDetector.advertisedFormatContradictsDecoded, resolver
        // Step 6-ter) fires for DLNA as it already does for OpenSubsonic.
        sampleRateHz = resource.sampleRateHz,
        bitDepth = resource.bitDepth,
    ),
    // WITHHOLD both: DIDL-Lite
    // has no honest album-artist parse (`DidlLiteHandler` never reads
    // `upnp:artist@role`) and no CDS-standardized "date added" field
    // (`dc:date` is release/recording date, a different claim). Explicit
    // null, not merely the default — this is the honesty-gate decision
    // site, not an omission.
    albumArtist = null,
    dateAddedEpochMs = null,
)

/** Adapts a [DIDLContainer] into a lane-neutral [NetworkContainer]. */
private fun DIDLContainer.toNetworkContainer(): NetworkContainer = NetworkContainer(
    id = id,
    title = title,
    childCount = childCount,
    // See toNetworkTrack's own
    // note; identical withhold, no DIDL-Lite evidence for either field at
    // container granularity either.
    albumArtist = null,
    dateAddedEpochMs = null,
)
