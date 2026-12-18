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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.discTrackTitleComparator
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import java.text.Collator
import java.util.Locale

/**
 * Pure client-side sort math for network browse.
 *
 * Mirrors [buildLibraryItems]'s own `Collator.getInstance(Locale.getDefault())`
 * / `Collator.SECONDARY` idiom (`LibraryScreen.kt`) — the same
 * case-/accent-insensitive comparator the LOCAL canon uses, applied here to
 * a CLIENT re-sort of an already-accumulated [com.voxmachinaaudio.player.ui.viewmodel.BrowseState]
 * (in-memory reorder, never a re-query). Extracted as `internal` top-level
 * functions — no Compose, no ViewModel — following the
 * [buildBreadcrumbSeed]/[breadcrumbPopCount] precedent in
 * `ContentDirectoryBrowseScreen.kt` for JVM-testable pure logic lifted out
 * of the composable body.
 *
 * These are the honesty-critical functions the screen's own grep-pins
 * ([ContentDirectoryBrowseSortGateSourceGrepTest]) cover: a client re-sort
 * runs ONLY over a fully-accumulated, non-partial [com.voxmachinaaudio.player.ui.viewmodel.BrowseState]
 * (the fidelity-truth floor — the completeness gate itself lives
 * HERE, [gatedClientSortKeys]), and every comparator below
 * is total and stable so a re-sort never silently drops or duplicates a row.
 *
 * **"Fidelity-truth floor" — scope note.**
 * Every use of that phrase in this file means DISPLAY/ENQUEUE-ORDER honesty
 * — never silently showing a false or partial ordering, and never enqueueing
 * a playback queue in an order the listener did not actually see on screen.
 * It is NOT the charter's BIT_PERFECT/wire-byte fidelity axis: nothing in
 * this file touches the decode/transport path, a stream's byte content, or
 * any DAC-facing signal. A future reader should not infer this mechanism has
 * any bearing on bit-perfect playback — it governs the ORDER rows are shown
 * and queued in, nothing about the bytes those rows point to.
 */

/**
 * Prunes [candidate] — the STRUCTURAL keys [com.voxmachinaaudio.player.network.library.LibrarySource.clientSortCapabilities]
 * declared for the current container — to the keys the ACTUAL loaded
 * [tracks]/[containers] can honestly offer a distinct reordering for.
 *
 * - [BrowseSort.TITLE] — always kept (`title` is non-null on both
 *   [NetworkTrack] and [NetworkContainer]).
 * - [BrowseSort.ARTIST] — kept only if any loaded track carries a non-null
 *   [NetworkTrack.artist] (containers carry no track-level artist field).
 * - [BrowseSort.ALBUM] — kept only if any loaded track carries a non-null
 *   [NetworkTrack.album]. [NetworkContainer] has no distinct album field of
 *   its own — its [NetworkContainer.title] IS the album name at container
 *   granularity — so for a container-only listing this key prunes, leaving
 *   [BrowseSort.TITLE] to represent that same axis rather than offering two
 *   keys that would produce an identical reordering (the redundant-key
 *   dishonesty [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.SORTABLE_KEYS]'s
 *   own KDoc names for the server tier).
 * - [BrowseSort.ALBUM_ARTIST] — kept if any loaded track OR container
 *   carries a non-null [NetworkTrack.albumArtist]/[NetworkContainer.albumArtist].
 * - [BrowseSort.RECENT] — kept if any loaded track OR container carries a
 *   non-null [NetworkTrack.dateAddedEpochMs]/[NetworkContainer.dateAddedEpochMs].
 * - [BrowseSort.OLDEST] — kept on the same presence test as [BrowseSort.RECENT].
 * - [BrowseSort.TRACK] — kept only if any loaded track carries a non-null
 *   [NetworkTrack.trackNumber].
 * - [BrowseSort.FILENAME] — kept only if any loaded track carries a non-null
 *   [NetworkTrack.fileName].
 *
 * [BrowseSort.ServerDefault] is never included — it is the dropdown's own
 * prepended default entry, not a client-offerable key. The returned set
 * preserves [BrowseSort]'s own declaration order.
 */
internal fun availableClientSortKeys(
    candidate: Set<BrowseSort>,
    tracks: List<NetworkTrack>,
    containers: List<NetworkContainer>,
): Set<BrowseSort> {
    if (candidate.isEmpty()) return emptySet()
    val result = LinkedHashSet<BrowseSort>()
    for (key in BrowseSort.entries) {
        if (key !in candidate) continue
        val keep = when (key) {
            BrowseSort.ServerDefault -> false
            BrowseSort.TITLE -> true
            BrowseSort.ARTIST -> tracks.any { it.artist != null }
            BrowseSort.ALBUM -> tracks.any { it.album != null }
            BrowseSort.ALBUM_ARTIST -> tracks.any { it.albumArtist != null } || containers.any { it.albumArtist != null }
            BrowseSort.RECENT, BrowseSort.OLDEST ->
                tracks.any { it.dateAddedEpochMs != null } || containers.any { it.dateAddedEpochMs != null }
            BrowseSort.TRACK -> tracks.any { it.trackNumber != null }
            BrowseSort.FILENAME -> tracks.any { it.fileName != null }
        }
        if (keep) result.add(key)
    }
    return result
}

/**
 * The fidelity-truth-floor enforcement point — extracted from `ContentDirectoryBrowseScreen`'s
 * own inline `if (browseState.isComplete && !browseState.hasPartialResults)
 * availableClientSortKeys(...) else emptySet()` expression so the
 * completeness gate is a pure, JVM-testable unit ([NetworkBrowseSortTest])
 * rather than an untestable composable-body expression covered only by a
 * source-grep pin.
 *
 * Returns [emptySet] whenever [isComplete] is `false` or [hasPartialResults]
 * is `true` — a client re-sort NEVER runs over a partial or still-loading
 * accumulation (see this file's own "fidelity-truth floor" scope note
 * above). Otherwise delegates to [availableClientSortKeys] with [candidate]/
 * [tracks]/[containers] passed through unchanged.
 */
internal fun gatedClientSortKeys(
    isComplete: Boolean,
    hasPartialResults: Boolean,
    candidate: Set<BrowseSort>,
    tracks: List<NetworkTrack>,
    containers: List<NetworkContainer>,
): Set<BrowseSort> =
    if (isComplete && !hasPartialResults) availableClientSortKeys(candidate, tracks, containers) else emptySet()

/**
 * Whether the sort control should render at all — the union of "this
 * container has a server-honorable sort" ([serverCaps], from
 * [com.voxmachinaaudio.player.network.library.LibrarySource.sortCapabilities])
 * and "this container has a client-honorable sort" ([clientKeys], from
 * [gatedClientSortKeys]). The two tiers partition every container (never
 * both non-empty for the same containerId — see
 * [com.voxmachinaaudio.player.network.library.LibrarySource.clientSortCapabilities]'s
 * own KDoc), so this is simply "is either tier non-empty," extracted
 * alongside [gatedClientSortKeys] for the same testability reason.
 */
internal fun shouldShowSortChip(serverCaps: Set<BrowseSort>, clientKeys: Set<BrowseSort>): Boolean =
    serverCaps.isNotEmpty() || clientKeys.isNotEmpty()

/**
 * Reorders [tracks] in memory per [mode] — the client tier's track
 * comparator, Collator-based exactly as [buildLibraryItems] uses for the
 * local canon. [BrowseSort.ServerDefault] is the identity mapping (preserve
 * as-loaded/server order); every other branch is a total, stable ordering
 * with a null-field row sorted LAST (a missing value never masquerades as
 * the alphabetically-first or most-recent entry) and a [NetworkTrack.title]
 * tiebreak. [BrowseSort.OLDEST] alone follows the local Oldest instead: a missing date
 * reads as 0 and no title tiebreak applies.
 */
internal fun sortNetworkTracks(tracks: List<NetworkTrack>, mode: BrowseSort): List<NetworkTrack> {
    if (mode == BrowseSort.ServerDefault) return tracks
    val collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.SECONDARY }
    return when (mode) {
        BrowseSort.ServerDefault -> tracks
        BrowseSort.TITLE ->
            tracks.sortedWith(compareBy(collator) { it.title })
        BrowseSort.ARTIST ->
            tracks.sortedWith(
                compareBy<NetworkTrack, String?>(nullsLast(collator)) { it.artist }
                    .thenBy(collator) { it.title },
            )
        // Album, then disc, track and title as the local album order; a track with no disc or
        // track number falls through to its title.
        BrowseSort.ALBUM ->
            tracks.sortedWith(
                compareBy<NetworkTrack, String?>(nullsLast(collator)) { it.album }
                    .then(networkTrackOrder(collator)),
            )
        BrowseSort.TRACK -> tracks.sortedWith(networkTrackOrder(collator))
        BrowseSort.FILENAME -> tracks.sortedWith(networkFileNameOrder(collator))
        BrowseSort.ALBUM_ARTIST ->
            tracks.sortedWith(
                compareBy<NetworkTrack, String?>(nullsLast(collator)) { it.albumArtist }
                    .thenBy(collator) { it.title },
            )
        BrowseSort.RECENT ->
            tracks.sortedWith(
                compareBy<NetworkTrack, Long?>(nullsLast(reverseOrder())) { it.dateAddedEpochMs }
                    .thenBy(collator) { it.title },
            )
        // As the local Oldest: ascending on the date added, a track with none read as 0 (so it
        // leads), ties keeping their incoming order.
        BrowseSort.OLDEST -> tracks.sortedBy { it.dateAddedEpochMs ?: 0L }
    }
}

/**
 * The file-name order: the collated file name, a track the server gave no path for keyed by its
 * title. The File name sort and Play Folder both order by it.
 */
internal fun networkFileNameOrder(collator: Collator): Comparator<NetworkTrack> =
    compareBy(collator) { it.fileName ?: it.title }

/** Disc, then track number, then title: the local album order, over network tracks. */
private fun networkTrackOrder(collator: Collator): Comparator<NetworkTrack> =
    discTrackTitleComparator(collator, { it.discNumber }, { it.trackNumber }, { it.title })

/**
 * Reorders [containers] via
 * [sortNetworkContainers] while keeping every container [isPinned] answers
 * `true` for FIRST, ahead of the sorted remainder — regardless of [mode],
 * including [BrowseSort.ServerDefault].
 *
 * Plex's root
 * `clientSortCapabilities` is the FULL set (`PlexLibrarySource.kt`), so a Title tap
 * at Plex root runs
 * [sortNetworkContainers] over the synthetic `"Server Playlists"` folder
 * alongside every ordinary album/artist row, and a Collator-based title sort
 * has no reason to leave that folder in the FIRST position the root requires.
 * This function is the lane-neutral fix: partition [isPinned] containers
 * out BEFORE sorting, sort only the remainder, then re-prepend the pinned
 * set untouched.
 *
 * [BrowseSort.ServerDefault] is a deliberate no-op case, not a special
 * branch: [sortNetworkContainers] already returns its input unchanged for
 * that mode, so `pinned + sortNetworkContainers(rest, ServerDefault)` equals
 * `pinned + rest`, which equals the ORIGINAL [containers] list whenever the
 * pinned rows were already first (true for every lane's own root emission —
 * the prepend discipline, [ServerPlaylistsSourceGrepTest]'s own
 * "prepends, never appends" pin). A caller whose [containers] does not
 * contain any [isPinned] row gets `emptyList<NetworkContainer>() +
 * sortNetworkContainers(containers, mode)`, i.e. byte-identical to calling
 * [sortNetworkContainers] directly.
 */
internal fun pinFirst(
    containers: List<NetworkContainer>,
    isPinned: (NetworkContainer) -> Boolean,
    mode: BrowseSort,
): List<NetworkContainer> {
    val (pinned, rest) = containers.partition(isPinned)
    return pinned + sortNetworkContainers(rest, mode)
}

/**
 * Reorders [containers] in memory per [mode] — the client tier's container
 * comparator, companion to [sortNetworkTracks]. [NetworkContainer] carries
 * only [NetworkContainer.title]/[NetworkContainer.albumArtist]/
 * [NetworkContainer.dateAddedEpochMs], so [BrowseSort.TITLE] and
 * [BrowseSort.ALBUM] collapse to the same [NetworkContainer.title] ordering
 * (a container's album name IS its title), and [BrowseSort.ARTIST] and
 * [BrowseSort.ALBUM_ARTIST] collapse to the same [NetworkContainer.albumArtist]
 * ordering. [BrowseSort.ServerDefault] is the identity mapping. Every other
 * branch is total, stable, null-last, with a [NetworkContainer.title]
 * tiebreak.
 */
internal fun sortNetworkContainers(containers: List<NetworkContainer>, mode: BrowseSort): List<NetworkContainer> {
    if (mode == BrowseSort.ServerDefault) return containers
    val collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.SECONDARY }
    return when (mode) {
        BrowseSort.ServerDefault -> containers
        // TRACK, FILENAME and OLDEST are track orders; a container has only its title to order by.
        BrowseSort.TITLE, BrowseSort.ALBUM, BrowseSort.TRACK, BrowseSort.FILENAME, BrowseSort.OLDEST ->
            containers.sortedWith(compareBy(collator) { it.title })
        BrowseSort.ARTIST, BrowseSort.ALBUM_ARTIST ->
            containers.sortedWith(
                compareBy<NetworkContainer, String?>(nullsLast(collator)) { it.albumArtist }
                    .thenBy(collator) { it.title },
            )
        BrowseSort.RECENT ->
            containers.sortedWith(
                compareBy<NetworkContainer, Long?>(nullsLast(reverseOrder())) { it.dateAddedEpochMs }
                    .thenBy(collator) { it.title },
            )
    }
}
