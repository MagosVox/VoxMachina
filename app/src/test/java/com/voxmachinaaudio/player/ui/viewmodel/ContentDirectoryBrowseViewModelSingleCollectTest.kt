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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [ContentDirectoryBrowseViewModel] — Rite of the Single Utterance, Gate 1.
 * `memory/proposed/campaign_rite_of_the_single_utterance.md`.
 *
 * The defect this suite pins CLOSED: prior to this gate,
 * [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseScreen] held
 * TWO identically-keyed `LaunchedEffect` blocks, each independently collecting
 * the COLD `source.browseTracks(...)` [Flow] — one via this ViewModel (error
 * projection only), one screen-local (content accumulation). Every network
 * browse therefore fired the underlying HTTP round-trip TWICE. This gate makes
 * the ViewModel the SOLE collector; the screen renders [ContentDirectoryBrowseViewModel.browseState]
 * and performs no collection of its own.
 *
 * **T-1 is THE anti-double-fire pin** — it is the test that would have failed
 * under the pre-cure shape (a second, screen-local collector would have driven
 * a SECOND `browseTracks` invocation for the same fake source, which this
 * suite's [CountingLibrarySource] would report as `collectCount == 2`).
 *
 * Idiom: plain `UnconfinedTestDispatcher` as `Dispatchers.Main` (required for
 * [androidx.lifecycle.viewModelScope] initialization), direct `ViewModel()`
 * construction, no Robolectric — the same shape established by
 * [FolderNavStackTest] and [AcoustIdSubmissionViewModelTest] for this
 * package's plain (non-`bindService`) ViewModels. `browseTracks` requires no
 * Android `Context`, so no DB/Robolectric harness is needed here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContentDirectoryBrowseViewModelSingleCollectTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    private fun makeContainer(id: String = "container-1", title: String = "Albums"): NetworkContainer =
        NetworkContainer(id = id, title = title, childCount = 10)

    private fun makeTrack(id: String = "item-1"): NetworkTrack = NetworkTrack(
        serverId = "uuid-server-1",
        id = id,
        uri = "http://server/track.flac",
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumArtUri = null,
        durationMs = 240_000L,
        advertised = Advertised.Didl(
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            allResourcesTranscoded = false,
        ),
    )

    /**
     * Emits a fixed, pre-baked list of [BrowsePageResult]s synchronously on
     * collection (works with [UnconfinedTestDispatcher] — the collector runs
     * to completion inside `startBrowse()` with no manual stepping needed).
     * Increments [collectCount] once per `collect()` — the T-1 pin's
     * instrument.
     */
    private class CountingLibrarySource(
        override val serverId: String = "uuid-server-1",
        override val friendlyName: String = "Fake Server",
        private val results: List<BrowsePageResult>,
    ) : LibrarySource {
        var collectCount = 0
            private set
        var lastRequestedContainerId: String? = null

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = flow {
            lastRequestedContainerId = containerId
            collectCount++
            results.forEach { emit(it) }
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    /**
     * Externally-controllable per-container [MutableSharedFlow]s — lets a test
     * emit results at chosen points (T-4's mid-flight restart) rather than a
     * fixed synchronous sequence.
     */
    private class ControllableLibrarySource(
        override val serverId: String = "uuid-server-1",
        override val friendlyName: String = "Fake Server",
    ) : LibrarySource {
        val flowsByContainer = mutableMapOf<String, MutableSharedFlow<BrowsePageResult>>()
        val collectCountsByContainer = mutableMapOf<String, Int>()

        fun channelFor(containerId: String): MutableSharedFlow<BrowsePageResult> =
            flowsByContainer.getOrPut(containerId) { MutableSharedFlow(extraBufferCapacity = 16) }

        override fun browseTracks(containerId: String, requestedPageSize: Int, sort: BrowseSort): Flow<BrowsePageResult> = flow {
            collectCountsByContainer[containerId] = (collectCountsByContainer[containerId] ?: 0) + 1
            channelFor(containerId).collect { emit(it) }
        }

        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    // -------------------------------------------------------------------------
    // T-1 — single collect (the anti-double-fire pin)
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls `startBrowse(source, "container-1")` against a
     *   [CountingLibrarySource]; asserts `source.collectCount == 1`.
     * TA2 (user-observable): browsing a network folder fires exactly ONE HTTP
     *   round-trip to the server per navigation — not two. A doubled collector meant
     *   every folder open cost the server (and the user's connection) twice the
     *   traffic and twice the latency for identical results.
     * TA3 (semantics): Preserves the Rite of the Single Utterance's Gate 1 invariant —
     *   the ViewModel is the SOLE collector of `source.browseTracks(...)`; the screen
     *   performs no collection of its own.
     */
    @Test
    fun `T-1 - startBrowse collects browseTracks exactly once`() {
        val source = CountingLibrarySource(
            results = listOf(
                BrowsePageResult.Page(tracks = listOf(makeTrack()), containers = emptyList()),
                BrowsePageResult.Completed(totalTracks = 1, totalContainers = 0),
            ),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "container-1")

        assertEquals(
            "Exactly ONE browseTracks collection must run per (source, containerId) — a second, " +
                "screen-local collector would double this to 2 and fire a second network round-trip.",
            1,
            source.collectCount,
        )
    }

    // -------------------------------------------------------------------------
    // T-2 — content parity (accumulation matches the pre-cure screen-local logic)
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Feeds two `BrowsePageResult.Page` emissions followed by
     *   `Completed` through a [CountingLibrarySource]; asserts `browseState.value`
     *   accumulates both pages' tracks/containers in emission order, with
     *   `isLoading = false` and `isComplete = true` after `Completed`.
     * TA2 (user-observable): as a large folder pages in, tracks and sub-folders
     *   appear progressively in the list in the order the server sent them, and
     *   the loading indicator clears only once the full folder has arrived.
     * TA3 (semantics): Preserves the accumulation contract inherited unchanged from
     *   the pre-Gate-1 screen-local logic ([ContentDirectoryBrowseStateTest]'s
     *   `BrowseAccumulator` mirror) — relocating the collector to the ViewModel did
     *   not alter how pages combine.
     */
    @Test
    fun `T-2 - Page then Completed accumulates the expected track and container lists`() {
        val page1 = BrowsePageResult.Page(
            tracks = listOf(makeTrack("item-1")),
            containers = listOf(makeContainer("c1")),
        )
        val page2 = BrowsePageResult.Page(
            tracks = listOf(makeTrack("item-2")),
            containers = emptyList(),
        )
        val source = CountingLibrarySource(
            results = listOf(page1, page2, BrowsePageResult.Completed(totalTracks = 2, totalContainers = 1)),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "container-1")

        val state = vm.browseState.value
        assertEquals(listOf("item-1", "item-2"), state.tracks.map { it.id })
        assertEquals(listOf("c1"), state.containers.map { it.id })
        assertFalse(state.isLoading)
        assertTrue(state.isComplete)
    }

    /**
     * TA1 (what tested): Feeds a single `BrowsePageResult.Completed(totalTracks=0,
     *   totalContainers=0)` with no preceding `Page` through a [CountingLibrarySource];
     *   asserts `browseState.value` has empty tracks/containers, `isLoading = false`,
     *   `isComplete = true`.
     * TA2 (user-observable): browsing an empty network folder shows the explicit
     *   "empty" message rather than an indefinite loading spinner or a bare blank
     *   screen the user might mistake for a hang.
     * TA3 (semantics): Preserves charter.§VI.4's Result-lying prohibition — a
     *   `Completed` result with 0 items is lawful only because the source
     *   explicitly reported an empty result (not an absence of work), and must
     *   remain distinguishable from "still loading."
     */
    @Test
    fun `T-2 - Completed with zero items produces the explicit empty state`() {
        val source = CountingLibrarySource(
            results = listOf(BrowsePageResult.Completed(totalTracks = 0, totalContainers = 0)),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "container-1")

        val state = vm.browseState.value
        assertTrue(state.tracks.isEmpty())
        assertTrue(state.containers.isEmpty())
        assertFalse(state.isLoading)
        assertTrue(state.isComplete)
    }

    // -------------------------------------------------------------------------
    // T-3 — partial results + error surface through the single BrowseState
    // (I-3: Gate 2's typed error surface must not regress — post-cure, that
    // surface is BrowseState's error/isAuthError/authRealm/hasPartialResults/
    // partialError fields, the dedicated browseError/browsePartialError
    // StateFlows having been folded into BrowseState as duplicate signal).
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Emits a single `BrowsePageResult.PartialWithError` from a fake
     *   [LibrarySource]; asserts `vm.browseState.value` carries the accumulated partial
     *   tracks/containers, `isLoading = false`, `hasPartialResults = true`, and
     *   `partialError` equal to the emitted cause.
     * TA2 (user-observable): a browse that terminates early with partial results shows
     *   the accumulated tracks/containers PLUS the partial-error warning banner with the
     *   server's failure reason — not a blank screen, not a silent truncation.
     * TA3 (semantics): Preserves I-3 (typed error signal must not regress) through the
     *   single-surface fold (Rite of the Single Utterance, Gate 1 cure wave, Reductor
     *   P1) — `BrowseState.hasPartialResults`/`partialError` is now the SOLE carrier of
     *   this signal, the screen's rendering condition unchanged.
     */
    @Test
    fun `T-3 - PartialWithError populates partial content and browseState error fields`() {
        val partialTracks = listOf(makeTrack("item-1"))
        val partialContainers = listOf(makeContainer("c1"))
        val source = CountingLibrarySource(
            results = listOf(
                BrowsePageResult.PartialWithError(
                    tracks = partialTracks,
                    containers = partialContainers,
                    cause = "Network timeout during pagination",
                ),
            ),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "container-1")

        val state = vm.browseState.value
        assertEquals(listOf("item-1"), state.tracks.map { it.id })
        assertEquals(listOf("c1"), state.containers.map { it.id })
        assertFalse(state.isLoading)
        assertTrue(state.hasPartialResults)
        assertEquals("Network timeout during pagination", state.partialError)
        // The Error-branch fields must NOT be touched by a PartialWithError result.
        assertNull(state.error)
    }

    /**
     * TA1 (what tested): Emits a single `BrowsePageResult.Error(isAuthRequired=true,
     *   realm=...)` from a fake [LibrarySource]; asserts `vm.browseState.value` carries
     *   `error`, `isAuthError = true`, `authRealm`, and `isLoading = false`.
     * TA2 (user-observable): a server that answers with an auth challenge shows the
     *   auth-required message and (when present) the realm name — not a generic error,
     *   not a blank screen.
     * TA3 (semantics): Preserves I-3 through the single-surface fold (Rite of the Single
     *   Utterance, Gate 1 cure wave, Reductor P1) — `BrowseState.error`/`isAuthError`/
     *   `authRealm` is now the SOLE carrier of this signal.
     */
    @Test
    fun `T-3 - Error populates error, isAuthError, authRealm, and browseState`() {
        val source = CountingLibrarySource(
            results = listOf(
                BrowsePageResult.Error(
                    cause = "Server requires credentials",
                    isAuthRequired = true,
                    realm = "DLNA Media Server",
                ),
            ),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "container-1")

        val state = vm.browseState.value
        assertEquals("Server requires credentials", state.error)
        assertTrue(state.isAuthError)
        assertEquals("DLNA Media Server", state.authRealm)
        assertFalse(state.isLoading)
        // The PartialWithError-branch fields must NOT be touched by an Error result.
        assertFalse(state.hasPartialResults)
        assertNull(state.partialError)
    }

    // -------------------------------------------------------------------------
    // T-4 — restart cancels the prior collection and replaces (not appends).
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls `startBrowse` for `container-1` against a
     *   [ControllableLibrarySource], emits a mid-flight `Page` (no `Completed` yet),
     *   then calls `startBrowse` again for `container-2` and emits its own disjoint
     *   `Page`/`Completed`; asserts `browseState.value` resets on the switch (no
     *   container-1 bleed-through), a late emission on container-1's now-dead
     *   channel has no observable effect, and container-2's content REPLACES rather
     *   than appends to container-1's.
     * TA2 (user-observable): backing out of a large, still-loading folder into a
     *   different one shows ONLY the new folder's contents — never a mix of the
     *   old folder's partially-loaded items and the new folder's items, and never
     *   a late network response for the old folder reappearing after the user has
     *   already navigated away.
     * TA3 (semantics): Preserves I-4 (container-switch job cancellation) — the prior
     *   `browseJob` is cancelled before the new collection starts, and `browseState`
     *   is reset fresh on every `startBrowse` call.
     */
    @Test
    fun `T-4 - startBrowse for a new container cancels the prior collection and replaces its content, not appends`() {
        val source = ControllableLibrarySource()
        val vm = ContentDirectoryBrowseViewModel()

        // Container 1: one page lands, then the collection is left mid-flight
        // (no Completed yet) — this is the "container switch mid-browse" shape.
        vm.startBrowse(source, "container-1")
        assertEquals(1, source.collectCountsByContainer["container-1"])
        val c1Page = BrowsePageResult.Page(tracks = listOf(makeTrack("c1-item")), containers = emptyList())
        assertTrue(source.channelFor("container-1").tryEmit(c1Page))
        assertEquals(listOf("c1-item"), vm.browseState.value.tracks.map { it.id })

        // Container switch — the prior job must be cancelled (I-4), and
        // browseState reset fresh (no bleed-through of container-1's item).
        vm.startBrowse(source, "container-2")
        assertEquals(
            "browseState must reset on container switch, not retain container-1's accumulated tracks",
            emptyList<String>(),
            vm.browseState.value.tracks.map { it.id },
        )

        // A late emission into container-1's now-cancelled channel must have
        // no observable effect — no active collector remains to receive it,
        // and even if delivered, the job guarding browseState is dead.
        source.channelFor("container-1").tryEmit(
            BrowsePageResult.Completed(totalTracks = 1, totalContainers = 0),
        )
        assertTrue(
            "a post-cancellation emission on the OLD container's channel must not resurrect its content",
            vm.browseState.value.tracks.none { it.id == "c1-item" },
        )

        // Container 2 emits its own, disjoint content — REPLACES, not appends.
        val c2Page = BrowsePageResult.Page(tracks = listOf(makeTrack("c2-item")), containers = emptyList())
        source.channelFor("container-2").tryEmit(c2Page)
        source.channelFor("container-2").tryEmit(BrowsePageResult.Completed(totalTracks = 1, totalContainers = 0))

        val finalState = vm.browseState.value
        assertEquals(listOf("c2-item"), finalState.tracks.map { it.id })
        assertTrue(finalState.isComplete)
    }

    // -------------------------------------------------------------------------
    // T-5 — lane-agnostic smoke: the single-collect pin holds regardless of
    // which server shape the fake source stands in for.
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Calls `startBrowse` with a `CountingLibrarySource` configured
     *   with a Subsonic-shaped `serverId`/`friendlyName`; asserts `collectCount == 1`
     *   and the resulting track list matches.
     * TA2 (user-observable): a user browsing a Subsonic server's folders sees the same
     *   single-round-trip behavior as any other server lane — the fix is not
     *   accidentally scoped to one protocol.
     * TA3 (semantics): Preserves the Gate 1 single-collect invariant lane-agnostically —
     *   [ContentDirectoryBrowseViewModel] has no lane-specific branching, so this is a
     *   smoke check that the pin's coverage generalizes rather than a distinct mechanism.
     */
    @Test
    fun `T-5 - single collect holds for a Subsonic-shaped fake source`() {
        val source = CountingLibrarySource(
            serverId = "subsonic-uuid",
            friendlyName = "Subsonic Server",
            results = listOf(
                BrowsePageResult.Page(tracks = listOf(makeTrack("s-item")), containers = emptyList()),
                BrowsePageResult.Completed(totalTracks = 1, totalContainers = 0),
            ),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "root")

        assertEquals(1, source.collectCount)
        assertEquals(listOf("s-item"), vm.browseState.value.tracks.map { it.id })
    }

    /**
     * TA1 (what tested): Calls `startBrowse` with a `CountingLibrarySource` configured
     *   with a DLNA-shaped `serverId`/`friendlyName`; asserts `collectCount == 1` and
     *   the resulting track list matches.
     * TA2 (user-observable): a user browsing a DLNA server's folders sees the same
     *   single-round-trip behavior as any other server lane.
     * TA3 (semantics): Preserves the Gate 1 single-collect invariant lane-agnostically —
     *   companion to the Subsonic-shaped T-5 case above.
     */
    @Test
    fun `T-5 - single collect holds for a DLNA-shaped fake source`() {
        val source = CountingLibrarySource(
            serverId = "dlna-uuid",
            friendlyName = "DLNA Server",
            results = listOf(
                BrowsePageResult.Page(tracks = listOf(makeTrack("d-item")), containers = emptyList()),
                BrowsePageResult.Completed(totalTracks = 1, totalContainers = 0),
            ),
        )
        val vm = ContentDirectoryBrowseViewModel()

        vm.startBrowse(source, "0")

        assertEquals(1, source.collectCount)
        assertEquals(listOf("d-item"), vm.browseState.value.tracks.map { it.id })
    }
}
