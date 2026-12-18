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

/**
 * Sealed result hierarchy for [NetworkLibrarySource.browseTracks].
 *
 * This type is the library-layer translation of [BrowseOutcome]; `BrowseOutcome` is
 * NOT leaked past [NetworkLibrarySource] (`charter.§I.1` — no silent failure at any
 * boundary). Every failure path emits a named typed variant; silent empty-list
 * fallback is structurally impossible.
 *
 * **Progressive emission contract:**
 * - [Page] is emitted once per successful Browse call as items are fetched.
 * - [Completed] is emitted once on normal termination (all pages consumed). The Flow
 *   then ends normally.
 * - [PartialWithError] is emitted when the loop terminates early with some items
 *   already collected: mid-loop [BrowseOutcome.NetworkError], [BrowseOutcome.Truncated],
 *   or pagination cap hit. The accumulated tracks/containers up to the failure point
 *   are included. The Flow then ends normally after emission.
 * - [Error] is emitted on total failure (no usable items): [BrowseOutcome.Fault],
 *   [BrowseOutcome.AuthRequired], or a first-page [BrowseOutcome.NetworkError] with
 *   no prior accumulation. The Flow then ends normally after emission.
 *
 * Consumers MUST exhaustively handle all four variants (`charter.§I.1`).
 */
public sealed class BrowsePageResult {

    /**
     * One page of results from a single Browse call.
     *
     * [tracks] are the lane-neutral [NetworkTrack] instances the owning
     * [LibrarySource] adapted from its native catalog items on this page —
     * items with no selectable resource have already been filtered out.
     * [containers] are the child containers on this page.
     *
     * More [Page] emissions may follow; the flow is not yet complete.
     */
    public data class Page(
        val tracks: List<NetworkTrack>,
        val containers: List<NetworkContainer>,
    ) : BrowsePageResult()

    /**
     * Normal termination — all pages consumed.
     *
     * [totalTracks] and [totalContainers] are the accumulated counts across all
     * [Page] emissions. Emitted once, then the Flow completes normally.
     */
    public data class Completed(
        val totalTracks: Int,
        val totalContainers: Int,
    ) : BrowsePageResult()

    /**
     * Early termination with partial results — some items were collected before the
     * failure occurred.
     *
     * [tracks] and [containers] are all items accumulated prior to the failure.
     * [cause] is a human-readable description of why pagination terminated early.
     *
     * Covers: mid-loop [BrowseOutcome.NetworkError], [BrowseOutcome.Truncated],
     * pagination cap hit at [ContentDirectoryClient.MAX_BROWSE_ITERATIONS], and a
     * repeated page (a server not honouring its paging offset;
     * the repeat is never accumulated). A cap or repeated-page
     * [cause] states only what the loop did and gathered, never what the server
     * holds.
     */
    public data class PartialWithError(
        val tracks: List<NetworkTrack>,
        val containers: List<NetworkContainer>,
        val cause: String,
    ) : BrowsePageResult()

    /**
     * Total failure — no usable items were collected.
     *
     * [cause] is a human-readable description of the failure.
     * [isAuthRequired] is true when the server returned HTTP 401.
     * [realm] is the WWW-Authenticate realm string if provided, or null.
     */
    public data class Error(
        val cause: String,
        val isAuthRequired: Boolean,
        val realm: String?,
    ) : BrowsePageResult()
}

/**
 * The [BrowsePageResult.PartialWithError.cause] of a browse that stopped before the server
 * finished, naming only what is known: the items gathered so far are shown.
 */
internal const val BROWSE_STOPPED_ITEMS_CAUSE: String =
    "This browse stopped before the server finished; the items gathered so far are shown."

/**
 * The [BrowsePageResult.PartialWithError.cause] of a sweep whose server re-served items it had
 * already sent: the items gathered so far are shown.
 */
internal const val BROWSE_SAME_ITEMS_CAUSE: String =
    "The server sent the same items twice; the items gathered so far are shown."
