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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Mirrored Hand, Gate 3 ("HONEST SORT")
 * cure wave. No JVM/Robolectric Compose interaction harness exists (project
 * doctrine, `memory/reference_compose_ui_test_true_state.md`), so the honesty
 * gate's four load-bearing shapes in `ContentDirectoryBrowseScreen.kt` cannot
 * be driven by a real composition in `src/test`. Per house precedent
 * ([com.voxmachinaaudio.player.ui.nav.TapToNowPlayingParitySourceGrepTest],
 * [com.voxmachinaaudio.player.network.stream.ServerDeclaredTranscodeThreadingSourceGrepTest],
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicDownloadWitnessSourceGrepTest]),
 * the discharge is a source-grep pin: it reads `ContentDirectoryBrowseScreen.kt`'s
 * literal text (line-comments stripped, per [stripLineComments]) and asserts
 * the honesty gate's shape directly.
 *
 * These are REGRESSION pins, not fresh-invariant discoveries: they exist so a
 * future edit cannot silently widen the sort control back to the full
 * [com.voxmachinaaudio.player.network.library.BrowseSort] vocabulary, or
 * decouple the wire-bound value from the per-container capability gate,
 * without failing the build.
 */
class ContentDirectoryBrowseSortGateSourceGrepTest {

    /**
     * TA1 (what tested): Asserts the stripped source contains the literal
     *   visibility guard `if (shouldShowSortChip(sortCapabilities, clientSortKeys))`
     *   (Rite of the Ordered Hand, Gate 2 Veritas cure — the two-tier union
     *   moved into `NetworkBrowseSort.kt`'s own `shouldShowSortChip` for
     *   JVM-testability), and that the whole stripped source contains
     *   neither `BrowseSort.entries` nor `BrowseSort.values()` anywhere (the
     *   guard's own file — this class has no other reason to touch the full
     *   enum vocabulary).
     * TA2 (user-observable): the sort control is invisible on any container
     *   with no server-honorable AND no client-honorable sort keys — a
     *   future edit that iterated the FULL enum instead of the per-container
     *   capability sets would leak a control neither tier can honor.
     * TA3 (semantics): Preserves the Gate 3 honesty-gate contract, now
     *   spanning BOTH tiers — the control's presence is governed SOLELY by
     *   `source.sortCapabilities(containerId)`'s and the pruned
     *   `clientSortKeys`' own answers (via `shouldShowSortChip`), never a
     *   static list or the enum's own full vocabulary.
     */
    @Test
    fun `sort control visibility is gated on sortCapabilities or clientSortKeys, never the full BrowseSort vocabulary`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected the literal visibility guard " +
                "`if (shouldShowSortChip(sortCapabilities, clientSortKeys))` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the sort control's visibility gate " +
                "was rewritten (or removed) and no longer matches the two-tier honesty-gate shape this pin holds",
            src.contains("if (shouldShowSortChip(sortCapabilities, clientSortKeys)") &&
                src.contains("val sortChoices = (sortCapabilities + clientSortKeys).filter { it != gatheredSort && it != heldDefaultSort }") &&
                src.contains("((gatheredSort == null && heldDefaultSort == null) || sortChoices.isNotEmpty())"),
        )
        assertFalse(
            "ContentDirectoryBrowseScreen.kt must never reference BrowseSort.entries -- a future edit " +
                "that iterates the FULL enum vocabulary (instead of the per-container sortCapabilities " +
                "set) would leak unsupported sort keys onto a container the server cannot honor them on",
            src.contains("BrowseSort.entries"),
        )
        assertFalse(
            "ContentDirectoryBrowseScreen.kt must never reference BrowseSort.values() -- same failure " +
                "mode as BrowseSort.entries above (leaking the full enum vocabulary past the honesty gate)",
            src.contains("BrowseSort.values()"),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `DropdownMenu(` call
     *   window and asserts it contains `sortCapabilities` (the option list is
     *   built FROM the capabilities set) while containing neither
     *   `BrowseSort.entries` nor `BrowseSort.values()`.
     * TA2 (user-observable): the sort dropdown offers ONLY the keys the
     *   current container's lane actually honors — never a key that silently
     *   does nothing when tapped.
     * TA3 (semantics): Preserves the Gate 3 honesty-gate contract on the
     *   dropdown's own option-list construction, the second load-bearing
     *   site (alongside the visibility guard above) that could independently
     *   regress to the full vocabulary.
     */
    @Test
    fun `the dropdown option list is built from sortCapabilities, never the full BrowseSort vocabulary`() {
        val src = readSource()
        val window = stripLineComments(braceBalancedWindow(src, "DropdownMenu("))
        assertTrue(
            "expected the DropdownMenu( ... ) window in ContentDirectoryBrowseScreen.kt to reference " +
                "sortCapabilities -- if this fails, the dropdown's option list is no longer built from " +
                "the per-container capability set",
            window.contains("sortCapabilities"),
        )
        assertFalse(
            "the DropdownMenu( ... ) window must never reference BrowseSort.entries -- a future edit " +
                "that iterates the full enum vocabulary here would leak unsupported keys into the " +
                "dropdown even though the outer visibility guard is untouched",
            window.contains("BrowseSort.entries"),
        )
        assertFalse(
            "the DropdownMenu( ... ) window must never reference BrowseSort.values() -- same failure " +
                "mode as BrowseSort.entries above",
            window.contains("BrowseSort.values()"),
        )
    }

    /**
     * TA1 (what tested): Asserts the stripped source contains the literal
     *   capability-gate guard `if (sortMode in sortCapabilities) sortMode else
     *   BrowseSort.ServerDefault` (the [effectiveSort] computation), and that
     *   the `browseViewModel.startBrowse(...)` call site's final argument is
     *   `effectiveSort`, not the raw retained `sortMode`.
     * TA2 (user-observable): drilling from a container that honored the
     *   user's retained sort choice into one that cannot (e.g. an
     *   album-track container, C-Q1/C-Q4) re-queries that container with the
     *   server's own default rather than sending it a sort key it cannot
     *   honor -- while the user's retained choice survives in memory for
     *   when they return to a container that CAN honor it.
     * TA3 (semantics): Preserves the Gate 3 cure-wave P1 ruling (persistence
     *   + per-container capability gating) -- a future edit that wired the
     *   raw `sortMode` directly into `startBrowse` would silently reintroduce
     *   sending an unsupported sort key to a container that cannot honor it.
     */
    @Test
    fun `the value passed to startBrowse is the capability-gated effectiveSort, never the raw sortMode`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected the literal effectiveSort capability guard " +
                "`if (sortMode in sortCapabilities) sortMode else BrowseSort.ServerDefault` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the effective-sort computation was " +
                "rewritten and no longer gates the retained sortMode against sortCapabilities",
            src.contains("if (sortMode in sortCapabilities) sortMode else BrowseSort.ServerDefault"),
        )
        assertTrue(
            "expected `browseViewModel.startBrowse(source, currentContainerId, effectiveSort)` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, startBrowse is no longer called with " +
                "the capability-gated effectiveSort (it may have regressed to the raw sortMode, which " +
                "can carry an unsupported key straight to the wire on a container that cannot honor it)",
            src.contains("browseViewModel.startBrowse(source, currentContainerId, effectiveSort)"),
        )
    }

    /**
     * TA1 (what tested): Asserts the stripped source contains the literal
     *   `LaunchedEffect(source, currentContainerId, effectiveSort)` key list.
     * TA2 (user-observable): choosing a sort option (or drilling into a
     *   container where the effective wire-bound value changes) re-queries
     *   the server; a key list that dropped the sort axis would leave the
     *   listener's chosen sort silently unapplied.
     * TA3 (semantics): Preserves C-Q3's ratified re-query-on-sort-change
     *   contract, now keyed on the capability-gated [effectiveSort] rather
     *   than the raw retained `sortMode`, so a container change that leaves
     *   the wire-bound value unchanged does not trigger a redundant re-query
     *   while a change that DOES alter it always does.
     */
    @Test
    fun `the LaunchedEffect key set includes effectiveSort`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected `LaunchedEffect(source, currentContainerId, effectiveSort)` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the re-query LaunchedEffect's key " +
                "list no longer includes effectiveSort, and a sort change (or a container change that " +
                "alters the wire-bound value) would no longer restart the browse collection",
            src.contains("LaunchedEffect(source, currentContainerId, effectiveSort)"),
        )
    }

    /**
     * TA1 (what tested): Asserts the stripped source contains the literal
     *   `var sortMode by remember { mutableStateOf(initialSortMode) }` — the
     *   sort mode is SEEDED from the [ContentDirectoryBrowseScreen] parameter
     *   (VM-hoisted at the `ContentDirectoryBrowse` NavHost composable in
     *   `MainActivity.kt`, mirroring [initialContainerStack]'s own VM-hoist)
     *   — and that the stripped source does NOT contain the bare
     *   `mutableStateOf(BrowseSort.ServerDefault)` literal (the pre-cure-wave
     *   keyless composition-scoped shape this pin exists to keep out).
     * TA2 (user-observable): tapping a network track to play advances to Now
     *   Playing, which disposes this composable (the sibling
     *   `DisposableEffect`/`onDispose` at the browse route's NavHost entry
     *   proves the disposal); a keyless `remember` seeded with a constant
     *   would silently reset the user's standing sort preference to
     *   ServerDefault on every return from a play — the screen's
     *   highest-traffic path. Seeding from [initialSortMode] means the
     *   preference survives because it lives in the ViewModel, not the
     *   composition.
     * TA3 (semantics): Preserves the Gate 3 SECOND cure-wave (Ergonomicus P1)
     *   VM-hoist contract — a future edit that reverted to a
     *   composition-scoped constant seed would regress the standing
     *   preference back to being lost on disposal.
     */
    @Test
    fun `sortMode is seeded from the VM-hoisted initialSortMode, never a bare composition constant`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected `var viewSortMode by remember { mutableStateOf(initialSortMode) }` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, sortMode's seed no longer sources " +
                "from the VM-hoisted initialSortMode parameter",
            src.contains("var viewSortMode by remember { mutableStateOf(initialSortMode) }"),
        )
        assertTrue(
            "the folder sort is seeded from the VM-hoisted initialFolderSortMode, apart from the views' sort",
            src.contains("var folderSortMode by remember { mutableStateOf(initialFolderSortMode) }"),
        )
        assertFalse(
            "ContentDirectoryBrowseScreen.kt must never seed sortMode from a bare " +
                "mutableStateOf(BrowseSort.ServerDefault) constant -- that shape is exactly the " +
                "keyless composition-scoped storage this cure wave exists to remove (lost on " +
                "disposal when a track tap navigates to Now Playing)",
            src.contains("mutableStateOf(BrowseSort.ServerDefault)"),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `DropdownMenu(` call
     *   window and asserts every `sortMode = mode` assignment in it is
     *   immediately followed by `onSortModeChange(mode)` (the two literal
     *   lines back to back, whitespace-tolerant).
     * TA2 (user-observable): picking a sort option from the dropdown
     *   persists the choice to the ViewModel (surviving this composable's
     *   disposal on the next track tap), not only to the local composition
     *   var that would be discarded — see the seed pin above for the
     *   disposal proof.
     * TA3 (semantics): Preserves the Gate 3 SECOND cure-wave contract that
     *   the VM is the source of truth for the standing sort preference — a
     *   future edit that set the local `sortMode` var without also calling
     *   [onSortModeChange] would silently decouple the two, so the dropdown
     *   would still work within one composition but the choice would not
     *   survive the disposal the seed pin above protects against.
     */
    @Test
    fun `the dropdown onClick routes every sortMode assignment through onSortModeChange`() {
        val src = readSource()
        val window = stripLineComments(braceBalancedWindow(src, "DropdownMenu("))
        assertTrue(
            "expected `sortMode = mode` followed by `onSortModeChange(mode)` in the DropdownMenu( ... ) " +
                "window of ContentDirectoryBrowseScreen.kt -- if this fails, the dropdown's onClick no " +
                "longer routes the sort choice through onSortModeChange, so it would not persist to the " +
                "VM-hoisted standing preference",
            Regex("viewSortMode\\s*=\\s*mode\\s*\\n\\s*onSortModeChange\\(mode\\)").containsMatchIn(window),
        )
        assertTrue(
            "the folder sort choice must route through onFolderSortModeChange, never onSortModeChange",
            Regex("folderSortMode\\s*=\\s*mode\\s*\\n\\s*onFolderSortModeChange\\(mode\\)").containsMatchIn(window),
        )
    }

    /**
     * TA1 (what tested): Asserts (a) `ContentDirectoryBrowseScreen.kt` calls
     *   `gatedClientSortKeys(` with `browseState.isComplete` and
     *   `browseState.hasPartialResults` among its arguments (the screen-side
     *   call site, Gate 2 Veritas cure), and (b) `NetworkBrowseSort.kt`
     *   itself contains the literal completeness-gate expression
     *   `if (isComplete && !hasPartialResults)` (the enforcement point moved
     *   into that pure function's own body).
     * TA2 (user-observable): a client re-sort NEVER runs while a container
     *   is still loading or arrived only partially — INV-OH-2, the
     *   fidelity-truth floor. A listener browsing a still-loading or
     *   partially-failed folder sees no client sort control silently
     *   applying an incomplete-set reordering.
     * TA3 (semantics): Preserves Rite of the Ordered Hand, Gate 2's
     *   completeness gate across its Veritas-cure relocation — a future edit
     *   that computed `clientSortKeys` without threading the completeness
     *   fields into `gatedClientSortKeys`, or that dropped the guard from
     *   `NetworkBrowseSort.kt` itself, would let a client reorder run over an
     *   accumulation that is still growing.
     */
    @Test
    fun `the client sort key computation is gated on isComplete and not hasPartialResults`() {
        val screenSrc = stripLineComments(readSource())
        assertTrue(
            "expected `gatedClientSortKeys(` to be called with `browseState.isComplete` and " +
                "`browseState.hasPartialResults` in ContentDirectoryBrowseScreen.kt -- if this fails, " +
                "the screen no longer threads the completeness fields into the extracted gate function",
            screenSrc.contains("gatedClientSortKeys(browseState.isComplete, browseState.hasPartialResults,"),
        )
        val sortMathSrc = stripLineComments(readNetworkBrowseSortSource())
        assertTrue(
            "expected the literal completeness gate `if (isComplete && !hasPartialResults)` in " +
                "NetworkBrowseSort.kt -- if this fails, gatedClientSortKeys no longer gates on the " +
                "browse accumulation being complete and free of partial errors (INV-OH-2, the " +
                "fidelity-truth floor)",
            sortMathSrc.contains("if (isComplete && !hasPartialResults)"),
        )
    }

    /**
     * TA1 (what tested): Asserts the stripped source contains the literal
     *   `onNetworkTrackTap(track, displayTracks, index, queueLabel)` call.
     * TA2 (user-observable): tapping a track enqueues the playback queue in
     *   the DISPLAYED (possibly client-reordered) order, not the raw
     *   as-loaded server order underneath it -- the queue must match what
     *   the listener actually sees on screen.
     * TA3 (semantics): Preserves Rite of the Ordered Hand, Gate 2's queue-
     *   parity contract -- a future edit that reverted this call to
     *   `onNetworkTrackTap(track, browseState.tracks)` would silently
     *   decouple the enqueued order from the visible order whenever a
     *   client sort is applied.
     */
    @Test
    fun `the track tap enqueues the displayed (client-sorted) track order`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected the literal `onNetworkTrackTap(track, displayTracks, index, queueLabel)` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the track-tap enqueue no longer uses " +
                "the displayed (client-tier-reordered) track list, so the playback queue could diverge " +
                "from what the listener sees on screen once a client sort is applied",
            src.contains("onNetworkTrackTap(track, displayTracks, index, queueLabel)"),
        )
        assertFalse(
            "ContentDirectoryBrowseScreen.kt must never call onNetworkTrackTap(track, browseState.tracks) " +
                "-- that is the pre-Ordered-Hand shape this pin exists to keep out (it would enqueue the " +
                "raw as-loaded order even when a client sort is visibly applied)",
            src.contains("onNetworkTrackTap(track, browseState.tracks)"),
        )
    }

    /**
     * TA1 (what tested): Asserts the stripped source references both
     *   `sortNetworkTracks(` (the track derivation) and `pinFirst(` (the
     *   container derivation) -- the two pure client-tier reorder entry
     *   points [NetworkBrowseSort.kt] exposes. Re-trued Named Garland G1
     *   cure wave 4 (Scrutator P1): the container path no longer calls
     *   `sortNetworkContainers(` directly from this file -- it now routes
     *   through `pinFirst(`, which calls `sortNetworkContainers(` internally
     *   (see [NetworkBrowseSort.pinFirst]'s own KDoc), so the LITERAL text
     *   `sortNetworkContainers(` no longer appears in
     *   `ContentDirectoryBrowseScreen.kt` even though the container reorder
     *   itself is unchanged in substance.
     * TA2 (user-observable): both track and container listings are subject
     *   to the client re-sort, not merely one of the two row families -- and
     *   the container listing additionally keeps the synthetic playlists
     *   folder pinned first on every sort key (NG-I7, [pinFirst]'s own cure).
     * TA3 (semantics): Preserves the two-list client-derivation contract --
     *   a future edit that dropped either call would silently leave one row
     *   family unreorderable despite the sort control claiming to apply.
     */
    @Test
    fun `the client derivation calls both sortNetworkTracks and pinFirst`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected `sortNetworkTracks(` in ContentDirectoryBrowseScreen.kt -- if this fails, the " +
                "client-tier track reorder derivation was removed or renamed",
            src.contains("sortNetworkTracks("),
        )
        assertTrue(
            "expected `pinFirst(` in ContentDirectoryBrowseScreen.kt -- if this fails, the client-tier " +
                "container reorder derivation was removed or renamed, or reverted to a bare " +
                "sortNetworkContainers( call that would regress NG-I7 (playlists folder no longer pinned " +
                "first on a Plex-shaped root sort)",
            src.contains("pinFirst("),
        )
    }

    /**
     * TA1 (what tested): Extracts the sort chip's `trailingIcon` block
     *   (windowed on the `network_browse_sort_content_description` string
     *   resource, the sort chip's own unique anchor in this file) and asserts
     *   it reads `Modifier.size(voxDims.glyphSm)` and does NOT contain any
     *   `size(18.dp)` (or other bare-literal `size(` on a `Dp` constant)
     *   hardcode.
     * TA2 (user-observable): the sort chip's trailing dropdown-arrow glyph
     *   scales with the bucketed screen-class token (Compact/Regular/Large)
     *   like every other decorative glyph on this screen, instead of staying
     *   pinned to one literal size across all screen classes (P1-GEO-1).
     * TA3 (semantics): Preserves the P1-GEO-1 cure -- a future edit that
     *   reintroduced a bare `18.dp` (or any other hardcoded literal) at this
     *   site, bypassing [com.voxmachinaaudio.player.ui.util.VoxDimensions]'s
     *   glyph token family, would silently regress the sort chip's icon back
     *   off the bucketed-scaling canon (`Doctrine/geometric_canon.md`
     *   registry.S1/S3).
     */
    @Test
    fun `the sort chip's trailingIcon glyph reads voxDims-glyphSm, never a hardcoded size literal`() {
        val src = stripLineComments(readSource())
        val anchor = "network_browse_sort_content_description"
        val anchorIdx = src.indexOf(anchor)
        check(anchorIdx >= 0) {
            "expected to find '$anchor' in ContentDirectoryBrowseScreen.kt -- if this call site moved " +
                "or was renamed, this pin's own anchor needs updating, not silently deleting"
        }
        val window = src.substring(anchorIdx, minOf(src.length, anchorIdx + 200))
        assertTrue(
            "expected `modifier = Modifier.size(voxDims.glyphSm)` on the sort chip's trailingIcon Icon " +
                "in ContentDirectoryBrowseScreen.kt -- if this fails, the trailing dropdown-arrow glyph " +
                "no longer reads the bucketed voxDims.glyphSm token",
            Regex("modifier\\s*=\\s*Modifier\\.size\\(voxDims\\.glyphSm\\)").containsMatchIn(window),
        )
        assertFalse(
            "the sort chip's trailingIcon window must never contain a hardcoded `size(18.dp)` literal " +
                "-- that is the pre-P1-GEO-1-cure shape this pin exists to keep out",
            window.contains("size(18.dp)"),
        )
    }

    /**
     * TA1 (what tested): Counts every `trailingIcon = { Icon( imageVector =
     *   Icons.Filled.ArrowDropDown, ...` site (a "sort-chip site" -- see
     *   [countSortChipTrailingIconSites]'s own doc for the exact window) across
     *   the Mirrored-Hand-converged sibling family this cure wave covers --
     *   `ContentDirectoryBrowseScreen.kt` (the network sort chip, P1-GEO-1) and
     *   `LibraryScreen.kt` (the two LOCAL Tracks-tab sort-chip siblings, the
     *   sibling-parity follow-up) -- asserting the combined count is exactly 4,
     *   and that every one of the 4 matched windows reads
     *   `Modifier.size(voxDims.glyphSm)` with none reading a bare `size(18.dp)`.
     * TA2 (user-observable): all three sort chips this cure wave named --
     *   network browse, and BOTH LibraryScreen Tracks-tab layouts (Compact
     *   Row 1.5 and Regular/Large Row 1) -- scale their trailing dropdown-arrow
     *   glyph identically with the bucketed screen-class token, so a listener
     *   moving between the two screens (or resizing a foldable/tablet across
     *   screen classes) never sees one sibling's chevron sized differently
     *   from the others.
     * TA3 (semantics): Preserves sibling parity across the two files this
     *   follow-up converted -- a future edit that added a FOURTH un-tokened
     *   `trailingIcon`-ArrowDropDown sort-chip site to EITHER file (or
     *   silently reverted any of the 3 existing sites back to a hardcoded
     *   literal) would trip this pin, since the census would no longer equal
     *   3 or a windowed site would no longer read `voxDims.glyphSm`.
     *
     * SCOPE NOTE (deliberately NOT a whole-`app/src/main/java` census): three
     * further `trailingIcon`-ArrowDropDown sort-chip sites exist elsewhere in
     * the tree -- `ManageDuplicatesScreen.kt`, `DiscogsReviewQueueScreen.kt`,
     * `EnrichmentReviewQueueScreen.kt` -- each still holding a bare
     * `size(18.dp)`. Those three sit outside the sibling family this cure
     * wave (Mirrored Hand G3's network-chip convergence + the LibraryScreen.kt
     * Tracks-tab locals) named; asserting `== 3` over the WHOLE tree here
     * would be false today and would encode a false premise into a pin. Widening
     * this pin's scope to those three sites is a separate, undocketed campaign.
     * The folder-browse sort trigger is now a chip with a `trailingIcon` chevron
     * sized by `voxDims.glyphSm`, so it is the third `LibraryScreen.kt` site in
     * this census. The one census-excluded shape left in that file is the
     * Artists chevron (`label` slot).
     */
    @Test
    fun `sibling census over ContentDirectoryBrowseScreen and LibraryScreen finds exactly 4 sort-chip sites, all reading voxDims-glyphSm`() {
        val contentDirectorySrc = stripLineComments(readSource())
        val librarySrc = stripLineComments(readLibraryScreenSource())

        val contentDirectorySites = countSortChipTrailingIconSites(contentDirectorySrc)
        val librarySites = countSortChipTrailingIconSites(librarySrc)

        assertTrue(
            "expected exactly 1 trailingIcon-ArrowDropDown sort-chip site in " +
                "ContentDirectoryBrowseScreen.kt (the network sort chip) -- found $contentDirectorySites",
            contentDirectorySites.size == 1,
        )
        assertTrue(
            "expected exactly 3 trailingIcon-ArrowDropDown sort-chip sites in LibraryScreen.kt (the " +
                "Compact Row 1.5 and Regular/Large Row 1 Tracks-tab sort chips and the folder-view sort chip) -- found ${librarySites.size}",
            librarySites.size == 3,
        )

        val allSites = contentDirectorySites + librarySites
        assertTrue(
            "expected the combined ContentDirectoryBrowseScreen.kt + LibraryScreen.kt sort-chip census " +
                "to equal exactly 4 -- if this fails, either a sibling site was silently added/removed, " +
                "or an existing site's shape drifted enough that the windowing anchor no longer matches " +
                "it (found ${allSites.size})",
            allSites.size == 4,
        )
        for (window in allSites) {
            assertTrue(
                "every sort-chip site in the ContentDirectoryBrowseScreen.kt + LibraryScreen.kt sibling " +
                    "family must read `Modifier.size(voxDims.glyphSm)` -- if this fails, one of the 4 " +
                    "sibling sites regressed off the bucketed glyph token: $window",
                Regex("modifier\\s*=\\s*Modifier\\.size\\(voxDims\\.glyphSm\\)").containsMatchIn(window),
            )
            assertFalse(
                "no sort-chip site in the ContentDirectoryBrowseScreen.kt + LibraryScreen.kt sibling " +
                    "family may contain a hardcoded `size(18.dp)` literal -- that is the pre-cure shape " +
                    "this pin exists to keep out: $window",
                window.contains("size(18.dp)"),
            )
        }
    }

    /**
     * Finds every "sort-chip site" in [src] -- a `trailingIcon = { Icon( ... )
     * }` block whose `Icon` call's `imageVector` is `Icons.Filled.ArrowDropDown`
     * -- and returns each site's own brace-balanced `trailingIcon = { ... }`
     * lambda body via [braceBalancedLambdaWindow], anchored on the `{` that is
     * this SPECIFIC match's own opening brace (not the first occurrence in the
     * file -- load-bearing for `LibraryScreen.kt`, which holds two byte-identical
     * `trailingIcon = { Icon(... ArrowDropDown ...) }` sites). Anchored on
     * `trailingIcon = {` immediately followed (whitespace-tolerant) by
     * `Icon(` then `imageVector = Icons.Filled.ArrowDropDown,` -- this
     * excludes non-sort-chip `trailingIcon` slots in the same files/tree
     * (e.g. `SearchBar.kt`'s clear-icon `trailingIcon`, or `ManageDuplicatesScreen.kt`'s
     * own search-clear `trailingIcon` at a DIFFERENT line from its sort chip)
     * and excludes ArrowDropDown icons rendered OUTSIDE the `trailingIcon` slot
     * (e.g. `LibraryScreen.kt`'s Artists-grouping chevron, deliberately overlaid
     * in the `label` slot rather than `trailingIcon`, per that site's own
     * in-source comment; and `LibraryScreen.kt:1928`'s folder-browse sort
     * chevron, a bare `Row` + `clickable` with no `trailingIcon` slot at all).
     */
    private fun countSortChipTrailingIconSites(src: String): List<String> {
        val anchorRegex = Regex("trailingIcon\\s*=\\s*(\\{)\\s*Icon\\(\\s*imageVector\\s*=\\s*Icons\\.Filled\\.ArrowDropDown,")
        return anchorRegex.findAll(src).map { match ->
            val braceOpenIndex = match.groups[1]!!.range.first
            braceBalancedLambdaWindow(src, braceOpenIndex)
        }.toList()
    }

    /**
     * Extracts the brace-balanced window starting at [braceOpenIndex] (the
     * index of an opening `{`), scanning forward for its matching top-level
     * `}`. A parallel `{`/`}`-balancing variant to [braceBalancedWindow]
     * rather than a reuse of it -- that helper balances `(`/`)` from a call's
     * opening paren (with an optional trailing lambda folded in after the
     * closing paren), but a `trailingIcon = { ... }` site is a bare
     * lambda-literal property assignment with no enclosing call parens to
     * balance, so it needs its own `{`/`}` balance instead; it also takes a
     * caller-supplied START INDEX rather than re-deriving one via
     * `src.indexOf`, since [countSortChipTrailingIconSites] must anchor on
     * the SPECIFIC regex match's own brace, not the first occurrence in the
     * file (two byte-identical sites exist in `LibraryScreen.kt`).
     */
    private fun braceBalancedLambdaWindow(src: String, braceOpenIndex: Int): String {
        var depth = 0
        var i = braceOpenIndex
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceOpenIndex, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException(
            "unbalanced braces scanning lambda window from index $braceOpenIndex",
        )
    }

    /**
     * Extracts the brace-balanced window starting at the `(` that is the
     * last character of [callPrefix] (e.g. `"DropdownMenu("`), scanning
     * forward for the matching top-level `)` -- mirrors
     * [com.voxmachinaaudio.player.ui.nav.TapToNowPlayingParitySourceGrepTest]'s
     * own brace-balanced lambda-window extraction, adapted to a
     * paren-balanced call-argument window since [DropdownMenu] is a
     * multi-argument call, not a single-lambda assignment.
     */
    private fun braceBalancedWindow(src: String, callPrefix: String): String {
        val idx = src.indexOf(callPrefix)
        check(idx >= 0) {
            "expected to find '$callPrefix' in ContentDirectoryBrowseScreen.kt -- if this call site " +
                "moved or was renamed, this pin's own anchor needs updating, not silently deleting"
        }
        val parenOpen = idx + callPrefix.length - 1
        var depth = 0
        var i = parenOpen
        var parenClose = -1
        while (i < src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        parenClose = i
                    }
                }
            }
            if (parenClose >= 0) break
            i++
        }
        check(parenClose >= 0) { "unbalanced parens scanning call window for '$callPrefix'" }
        // [DropdownMenu] (and similarly-shaped Compose calls) take a trailing
        // lambda AFTER the closing paren of their argument list -- the option
        // list this pin is checking for lives in THAT trailing lambda, not
        // the argument list itself. If one follows (allowing only whitespace
        // between the closing paren and the opening brace), fold it into the
        // window too.
        var j = parenClose + 1
        while (j < src.length && src[j].isWhitespace()) j++
        if (j >= src.length || src[j] != '{') return src.substring(parenOpen, parenClose + 1)
        var braceDepth = 0
        var k = j
        while (k < src.length) {
            when (src[k]) {
                '{' -> braceDepth++
                '}' -> {
                    braceDepth--
                    if (braceDepth == 0) return src.substring(parenOpen, k + 1)
                }
            }
            k++
        }
        throw IllegalStateException("unbalanced braces scanning trailing-lambda window for '$callPrefix'")
    }

    /**
     * Drops everything from the first `//` to end-of-line, per line, then
     * rejoins -- so a call left in the source only as a `//`-commented-out
     * line no longer satisfies a `contains(...)` presence check. Deliberately
     * does not understand block comments (`/* ... */`); the windows under
     * test here carry no such comments. Mirrors
     * [com.voxmachinaaudio.player.ui.nav.TapToNowPlayingParitySourceGrepTest]'s
     * own `stripLineComments`.
     */
    private fun stripLineComments(window: String): String =
        window.lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readSource(): String {
        val file = findSourceFile("ContentDirectoryBrowseScreen.kt")
            ?: throw IllegalStateException("ContentDirectoryBrowseScreen.kt not found under app/src/main/java")
        return file.readText()
    }

    /** Gate 2 Veritas cure — [NetworkBrowseSort.kt] now hosts the completeness
     *  gate's own literal expression ([gatedClientSortKeys]), so pinning it
     *  requires reading that sibling file too, mirroring [readSource]'s own
     *  discipline. */
    private fun readNetworkBrowseSortSource(): String {
        val file = findSourceFile("NetworkBrowseSort.kt")
            ?: throw IllegalStateException("NetworkBrowseSort.kt not found under app/src/main/java")
        return file.readText()
    }

    /** Sibling-parity follow-up (P1-GEO-1 census) — [LibraryScreen.kt] hosts the
     *  two LOCAL Tracks-tab sort-chip siblings, so the census pin requires
     *  reading that sibling file too, mirroring [readSource]'s own discipline. */
    private fun readLibraryScreenSource(): String {
        val file = findSourceFile("LibraryScreen.kt")
            ?: throw IllegalStateException("LibraryScreen.kt not found under app/src/main/java")
        return file.readText()
    }

    private fun findSourceFile(fileName: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/$fileName"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/$fileName"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
