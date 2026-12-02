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

package com.voxmachinaaudio.player.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.ui.screens.LibraryScreen
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Instrumented Compose proof for the Charitable Wire H6 / Risen Wire Gate 4
 * session wiring — the acquire/release `DisposableEffect` seams that the pure
 * JVM [com.voxmachinaaudio.player.network.lifecycle] unit test cannot see.
 *
 * ## What is proven at which level
 *
 * **Level 1 — real production composable (full proof).** Tests 1 and 2 compose
 * the REAL [LibraryScreen] with a REAL [NetworkBrowseSession] (concrete final
 * class — no fake possible or needed; its constructor takes counting
 * `onSessionStart`/`onSessionStop` suspend lambdas and an injectable scope).
 * The `subTab` state is `rememberSaveable`-internal to LibraryScreen, so the
 * tests drive it the way a user does: through the Local/Streaming FilterChip
 * semantics nodes. This executes the exact production `DisposableEffect(browseSession)`
 * inside the `subTab == Streaming` branch (LibraryScreen.kt ~:388).
 *
 * **Level 2 — exact-shape mirror (pattern proof).** Tests 3 and 4 reproduce the
 * MainActivity ContentDirectoryBrowse wiring shape verbatim —
 * `DisposableEffect(browseSessionModule)` keyed on a nullable module holder,
 * resolving `module?.browseSession` inside the effect body (MainActivity.kt
 * ~:6608) — driving the same real [NetworkBrowseSession]. The production
 * MainActivity composable cannot be composed in isolation: it is a `composable`
 * route body inside the activity's NavHost, dependent on the VoxMachinaApplication
 * application context and nav back-stack arguments. The route-level
 * instantiation therefore remains carried to device-proof; what THIS proves is
 * the wiring pattern (nullable-module keying, acquire-on-compose,
 * release-on-dispose) plus the session controller under real composition
 * lifecycle, including the refcounted sub-tab -> browse-route handoff.
 *
 * ## Worker settling
 * [NetworkBrowseSession]'s worker runs on an injected test-owned scope
 * (`Dispatchers.Default`) which Compose's idling policy does NOT track, so the
 * tests settle via `composeRule.waitUntil { ... }` on the counting lambdas,
 * never via bare `waitForIdle()`.
 *
 * Suite hygiene: the worker scope is cancelled in [tearDown]; no global state
 * is touched (the session under test is per-test local, never the production
 * `NetworkApplicationModule`).
 */
@RunWith(AndroidJUnit4::class)
class NetworkBrowseSessionComposeWiringTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val startCount = AtomicInteger(0)
    private val stopCount = AtomicInteger(0)

    // Rite of the Cleared Dockets G3: isDiscoveryRunning is required with no
    // default — this flag mirrors the manager-truth contract for a wiring
    // proof with no real NetworkDiscoveryManager behind it. AtomicBoolean:
    // the worker coroutine runs on Dispatchers.Default (real threads).
    private val discoveryRunning = AtomicBoolean(false)

    private val session = NetworkBrowseSession(
        scope = workerScope,
        onSessionStart = { startCount.incrementAndGet() },
        onSessionStop = { stopCount.incrementAndGet() },
        onDiscoveryStart = { discoveryRunning.set(true) },
        onDiscoveryStop = { discoveryRunning.set(false) },
        isDiscoveryRunning = { discoveryRunning.get() },
    )

    @After
    fun tearDown() {
        workerScope.cancel()
    }

    private fun waitUntilCounts(starts: Int, stops: Int) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            startCount.get() == starts && stopCount.get() == stops
        }
    }

    /** Minimal viable LibraryScreen invocation (required params only + session). */
    @Composable
    private fun MinimalLibraryScreen(browseSession: NetworkBrowseSession?) {
        VoxMachinaSecundusTheme {
            CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                LibraryScreen(
                    songs = emptyList(),
                    libraryFeedSongs = emptyList(),
                    currentPlayingUri = null,
                    sortMode = SortMode.TITLE,
                    onSortModeChanged = {},
                    onSongTap = { _, _ -> },
                    onSongLongPress = {},
                    onPlayAll = {},
                    onShuffleAll = {},
                    tracksUiModel = TracksUiModel.EMPTY,
                    browseSession = browseSession,
                )
            }
        }
    }

    /**
     * Level 1: entering the Streaming sub-tab through the real FilterChip fires
     * the production acquire (session starts exactly once); returning to Local
     * fires the release (session stops exactly once). Consumer count returns
     * to zero — no leaked acquisition.
     */
    @Test
    fun libraryScreen_streamingEnterThenLocalReturn_startsOnceStopsOnce() {
        composeRule.setContent { MinimalLibraryScreen(browseSession = session) }

        // Baseline: Local sub-tab holds no session.
        composeRule.waitForIdle()
        assertEquals("No start before entering Streaming", 0, startCount.get())
        assertEquals("No consumers before entering Streaming", 0, session.consumerCountForTest())

        // Enter Streaming — production DisposableEffect must acquire.
        composeRule.onNodeWithText("Streaming").performClick()
        waitUntilCounts(starts = 1, stops = 0)
        assertEquals("Exactly one consumer while Streaming selected", 1, session.consumerCountForTest())

        // Leave to Local — production onDispose must release.
        composeRule.onNodeWithText("Local").performClick()
        waitUntilCounts(starts = 1, stops = 1)
        assertEquals("Consumer count back to zero after leaving Streaming", 0, session.consumerCountForTest())
        assertEquals("Start fired exactly once", 1, startCount.get())
        assertEquals("Stop fired exactly once", 1, stopCount.get())
    }

    /**
     * Level 1: LibraryScreen leaving composition entirely while the Streaming
     * sub-tab is selected releases the session (the onDispose leg of the same
     * production effect — screen removal rather than sub-tab switch).
     */
    @Test
    fun libraryScreen_disposalWhileStreaming_releasesSession() {
        var screenPresent by mutableStateOf(true)
        composeRule.setContent {
            if (screenPresent) MinimalLibraryScreen(browseSession = session)
        }

        composeRule.onNodeWithText("Streaming").performClick()
        waitUntilCounts(starts = 1, stops = 0)

        composeRule.runOnIdle { screenPresent = false }
        waitUntilCounts(starts = 1, stops = 1)
        assertEquals("Consumer count zero after screen disposal", 0, session.consumerCountForTest())
    }

    /**
     * Holder standing in for `NetworkApplicationModule` in the MainActivity
     * wiring shape — the route resolves a nullable module, then the session
     * off it inside the effect body.
     */
    private class ModuleHolder(val browseSession: NetworkBrowseSession)

    /**
     * Exact-shape mirror of MainActivity's ContentDirectoryBrowse wiring
     * (MainActivity.kt ~:6608): DisposableEffect keyed on the nullable module,
     * session resolved INSIDE the effect body, release in onDispose.
     */
    @Composable
    private fun ContentDirectoryBrowseWiringMirror(browseSessionModule: ModuleHolder?) {
        DisposableEffect(browseSessionModule) {
            val s = browseSessionModule?.browseSession
            s?.acquire()
            onDispose { s?.release() }
        }
    }

    /**
     * Level 2: the ContentDirectoryBrowse wiring shape acquires on composition
     * and releases on disposal, against the real session controller.
     */
    @Test
    fun browseRouteWiringShape_acquireOnCompose_releaseOnDispose() {
        val module = ModuleHolder(session)
        var routeComposed by mutableStateOf(true)
        composeRule.setContent {
            if (routeComposed) ContentDirectoryBrowseWiringMirror(browseSessionModule = module)
        }

        waitUntilCounts(starts = 1, stops = 0)
        assertEquals(1, session.consumerCountForTest())

        composeRule.runOnIdle { routeComposed = false }
        waitUntilCounts(starts = 1, stops = 1)
        assertEquals(0, session.consumerCountForTest())
    }

    /**
     * Level 2: refcounted handoff — the Streaming sub-tab consumer (real
     * LibraryScreen) and the browse-route consumer (wiring mirror) overlap;
     * while the second consumer holds the session, the first releasing must
     * NOT stop discovery (the shared receive loop survives the handoff — the
     * H6 navigation-churn guarantee). Only the last release stops it.
     *
     * The overlap is staggered deterministically (acquire second consumer,
     * THEN release first) so the count never touches zero — the documented
     * worker zero-window churn case is out of scope here and covered by the
     * pure unit test.
     */
    @Test
    fun subTabToBrowseRouteHandoff_overlappingConsumers_neverStopsInBetween() {
        val module = ModuleHolder(session)
        var routeComposed by mutableStateOf(false)
        composeRule.setContent {
            MinimalLibraryScreen(browseSession = session)
            if (routeComposed) ContentDirectoryBrowseWiringMirror(browseSessionModule = module)
        }

        // Consumer 1: Streaming sub-tab.
        composeRule.onNodeWithText("Streaming").performClick()
        waitUntilCounts(starts = 1, stops = 0)

        // Consumer 2: browse route composes on top.
        composeRule.runOnIdle { routeComposed = true }
        composeRule.waitUntil(timeoutMillis = 5_000) { session.consumerCountForTest() == 2 }

        // Consumer 1 leaves (back to Local) — session must stay up.
        composeRule.onNodeWithText("Local").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { session.consumerCountForTest() == 1 }
        assertEquals("No stop while a consumer remains", 0, stopCount.get())
        assertEquals("No restart during handoff", 1, startCount.get())

        // Last consumer leaves — now it stops.
        composeRule.runOnIdle { routeComposed = false }
        waitUntilCounts(starts = 1, stops = 1)
        assertEquals(0, session.consumerCountForTest())
    }
}
