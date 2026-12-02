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

package com.voxmachinaaudio.player.ui.navigation

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Basshead's Benediction G5, P0 cure 1: the BassPrint link's cross-tab navigation and its return leg, driven through the
 * PRODUCTION [TabRouteHandoff] (extracted from MainActivity), not a copy.
 *
 * THE FAULT THIS GUARDS: `goToTabRoute` once navigated the Settings `NavController` synchronously. Each tab's `NavHost`
 * composes only while that tab is current with no overlay, so on a cold start that controller had no graph and
 * `navigate` threw (a crash). Source pins missed it, because the code read right; only a host with real `NavHost`s,
 * composed under the production gating, shows it.
 *
 * THE HOST: one real `NavHostController` per tab (the `rememberNavController` production uses; the Compose navigator is
 * registered by it), each tab's `NavHost` composed ONLY while `currentTab == tab && shellOverlay == None`, the Settings
 * graph being `Screen.Settings.route` (root), `Screen.LoudnessManagement.route` and one other route, and NO graph set
 * before the action. DEPARTURE FROM THE BRIEF: `TestNavHostController` lives in `navigation-testing`, which the project
 * does not depend on (and a build-file edit is not mine); a real `NavHostController` is what production runs and behaves
 * identically for these cases (graph-less until its `NavHost` composes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TabRouteHandoffTest {

    @get:Rule
    val rule = createComposeRule()

    private val currentTab = mutableStateOf(NavTab.Library)
    private val overlay = mutableStateOf<ShellOverlay>(ShellOverlay.None)
    private val pendingTab = mutableStateOf<NavTab?>(null)
    private val pendingRoute = mutableStateOf<String?>(null)
    private val dspReturn = mutableIntStateOf(0)
    private var returned = 0
    private val controllers = mutableMapOf<NavTab, NavHostController>()

    private val otherSettingsRoute = "settings_other"
    private val cantorRoute = "library_cantor"

    private fun rootRouteFor(tab: NavTab) = when (tab) {
        NavTab.Library -> Screen.Library.route
        NavTab.Settings -> Screen.Settings.route
        NavTab.Playlists -> Screen.Playlists.route
    }

    @Composable
    private fun Host() {
        val library = rememberNavController()
        val settings = rememberNavController()
        val playlists = rememberNavController()
        controllers[NavTab.Library] = library
        controllers[NavTab.Settings] = settings
        controllers[NavTab.Playlists] = playlists
        TabRouteHandoff(
            currentTab = currentTab.value,
            shellOverlay = overlay.value,
            pendingTab = pendingTab,
            pendingRoute = pendingRoute,
            dspReturn = dspReturn,
            controllerFor = { controllers.getValue(it) },
            rootRouteFor = ::rootRouteFor,
            loudnessRoute = Screen.LoudnessManagement.route,
            onReturnToDsp = { returned++ },
        )
        // Production gating: a tab's NavHost composes only while it is current with no overlay.
        if (overlay.value == ShellOverlay.None) {
            when (currentTab.value) {
                NavTab.Library -> NavHost(library, startDestination = Screen.Library.route) {
                    composable(Screen.Library.route) { Text("library") }
                    composable(cantorRoute) { Text("cantor") }
                }
                NavTab.Settings -> NavHost(settings, startDestination = Screen.Settings.route) {
                    composable(Screen.Settings.route) { Text("settings") }
                    composable(Screen.LoudnessManagement.route) { Text("loudness") }
                    composable(otherSettingsRoute) { Text("other") }
                }
                NavTab.Playlists -> NavHost(playlists, startDestination = Screen.Playlists.route) {
                    composable(Screen.Playlists.route) { Text("playlists") }
                }
            }
        }
    }

    private fun start(tab: NavTab) {
        currentTab.value = tab
        rule.setContent { Host() }
        rule.waitForIdle()
    }

    /** What the BassPrint link does (MainActivity): arm 1, then `goToTabRoute` = set the wish, the tab and the overlay. */
    private fun tapLink() = rule.runOnUiThread {
        dspReturn.intValue = 1
        pendingTab.value = NavTab.Settings
        pendingRoute.value = Screen.LoudnessManagement.route
        currentTab.value = NavTab.Settings
        overlay.value = ShellOverlay.None
    }

    private fun settingsRoute() = rule.runOnUiThread { controllers.getValue(NavTab.Settings).currentDestination?.route }

    /**
     * TA1 (what tested): the OLD SHAPE fails. A real `NavHostController` with the Compose navigator registered and NO graph
     *   (exactly a Settings controller on a cold start) has `navigate(loudness route)` called on it synchronously: it
     *   throws. The exception's class is printed for the report.
     * TA2 (user-observable): Tapping the BassPrint link on a cold start used to crash the app.
     * TA3 (semantics): This proves the cold-start test below is meaningful: it would have failed on the synchronous
     *   `goToTabRoute`.
     */
    @Test
    fun `the old synchronous navigate on a graphless controller throws`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = NavHostController(context).apply { navigatorProvider.addNavigator(ComposeNavigator()) }
        assertNull(controller.currentDestination)
        val thrown = runCatching { controller.navigate(Screen.LoudnessManagement.route) }.exceptionOrNull()
        println("OLD-SHAPE-THROWS: ${thrown?.javaClass?.name}: ${thrown?.message}")
        assertNotNull("navigate on a graphless controller must throw", thrown)
    }

    /**
     * TA1 (what tested): COLD START. Start on Library (the Settings controller has no graph; its NavHost has never
     *   composed). Do what the link does. Nothing throws; after idle the Settings destination is the Loudness Measurement
     *   route and `dspReturn == 2`; `onReturnToDsp` has not run. Then `popBackStack()`: `dspReturn == 0` and
     *   `onReturnToDsp` ran exactly once, and the destination is the Settings root.
     * TA2 (user-observable): The link opens Loudness Measurement on a cold start, and Back returns to the BassPrint pill.
     * TA3 (semantics): the pending-route handoff waits for the controller's graph; the return listener arms on arrival and
     *   fires once on the pop to root.
     */
    @Test
    fun `cold start reaches Loudness Measurement and Back returns to the DSP once`() {
        start(NavTab.Library)
        assertNull("the Settings controller has no graph yet", rule.runOnUiThread { controllers.getValue(NavTab.Settings).currentDestination })
        tapLink()
        rule.waitForIdle()
        assertEquals(Screen.LoudnessManagement.route, settingsRoute())
        assertEquals(2, dspReturn.intValue)
        assertEquals(0, returned)
        assertNull(pendingTab.value)
        assertNull(pendingRoute.value)
        rule.runOnUiThread { controllers.getValue(NavTab.Settings).popBackStack() }
        rule.waitForIdle()
        assertEquals(Screen.Settings.route, settingsRoute())
        assertEquals(0, dspReturn.intValue)
        assertEquals(1, returned)
    }

    /**
     * TA1 (what tested): WARM AND DEEP. Settings is composed and sitting on another route (`settings_other`). The link's
     *   handoff pops to root (which does NOT fire `onReturnToDsp` and does not disarm), then reaches Loudness Measurement
     *   with `dspReturn == 2` and `returned == 0`; a Back then returns to the DSP once.
     * TA2 (user-observable): The link works from any Settings depth.
     * TA3 (semantics): the deferred pop to root during the handoff (marker 1) is ignored by the listener.
     */
    @Test
    fun `warm and deep pops to root silently then reaches Loudness Measurement`() {
        start(NavTab.Settings)
        rule.runOnUiThread { controllers.getValue(NavTab.Settings).navigate(otherSettingsRoute) }
        rule.waitForIdle()
        assertEquals(otherSettingsRoute, settingsRoute())
        tapLink()
        rule.waitForIdle()
        assertEquals(Screen.LoudnessManagement.route, settingsRoute())
        assertEquals(2, dspReturn.intValue)
        assertEquals("the pop to root must not return to the DSP", 0, returned)
        rule.runOnUiThread { controllers.getValue(NavTab.Settings).popBackStack() }
        rule.waitForIdle()
        assertEquals(1, returned)
        assertEquals(0, dspReturn.intValue)
    }

    /**
     * TA1 (what tested): DROP PATHS. With the wish set for Settings but the final state (same write batch, before the
     *   Settings NavHost can compose) either (a) `currentTab` Library, or (b) an overlay (Dsp) raised: the wish is
     *   cleared, the Settings controller still has no graph (nothing navigated), and the marker is disarmed (0).
     * TA2 (user-observable): A link tap overtaken by a tab change or an overlay does not navigate later, behind the
     *   listener's back.
     * TA3 (semantics): "A wish whose tab is no longer current, or that an overlay now covers, is dropped".
     */
    @Test
    fun `a wish overtaken by a tab change is dropped`() {
        start(NavTab.Library)
        rule.runOnUiThread {
            dspReturn.intValue = 1
            pendingTab.value = NavTab.Settings
            pendingRoute.value = Screen.LoudnessManagement.route
            currentTab.value = NavTab.Playlists
        }
        rule.waitForIdle()
        assertNull(pendingTab.value)
        assertNull(pendingRoute.value)
        assertNull(rule.runOnUiThread { controllers.getValue(NavTab.Settings).currentDestination })
        assertEquals(0, dspReturn.intValue)
    }

    @Test
    fun `a wish covered by an overlay is dropped`() {
        start(NavTab.Library)
        rule.runOnUiThread {
            dspReturn.intValue = 1
            pendingTab.value = NavTab.Settings
            pendingRoute.value = Screen.LoudnessManagement.route
            currentTab.value = NavTab.Settings
            overlay.value = ShellOverlay.Dsp
        }
        rule.waitForIdle()
        assertNull(pendingTab.value)
        assertNull(pendingRoute.value)
        assertNull(rule.runOnUiThread { controllers.getValue(NavTab.Settings).currentDestination })
        assertEquals(0, dspReturn.intValue)
        assertEquals(0, returned)
    }

    /**
     * TA1 (what tested): SAME-TAB TAP (`onTabTap` case B). At `dspReturn == 2` on Loudness Measurement, the shell sets
     *   `dspReturn = 0` and THEN pops to the Settings root: `onReturnToDsp` does NOT run, and the destination is the root.
     * TA2 (user-observable): Tapping the Settings tab while on Loudness Measurement goes to Settings, not back to DSP.
     * TA3 (semantics): the caller clears the marker before a same-tab pop to root.
     */
    @Test
    fun `a same-tab tap pops to root without returning to the DSP`() {
        start(NavTab.Library)
        tapLink()
        rule.waitForIdle()
        assertEquals(2, dspReturn.intValue)
        rule.runOnUiThread {
            dspReturn.intValue = 0
            controllers.getValue(NavTab.Settings).popBackStack(Screen.Settings.route, inclusive = false)
        }
        rule.waitForIdle()
        assertEquals(Screen.Settings.route, settingsRoute())
        assertEquals(0, returned)
        assertEquals(0, dspReturn.intValue)
    }

    /**
     * TA1 (what tested): DISARM. (a) marker 1 with the tab changed away from Settings: 0. (b) marker 1 with an overlay
     *   raised over Settings: 0. (c) marker 2 (Loudness Measurement shown) with the tab changed away: 0 and
     *   `onReturnToDsp` did not run. (d) marker 2 with an overlay raised: 0, `onReturnToDsp` did not run.
     * TA2 (user-observable): Leaving Loudness Measurement by any other road never throws the listener back to the DSP
     *   later.
     * TA3 (semantics): "A tab or overlay change disarms a nonzero marker"; a stuck 1 disarms as well as a 2.
     */
    @Test
    fun `a tab change or an overlay disarms marker 1 and marker 2`() {
        // (a) marker 1, tab away
        start(NavTab.Settings)
        rule.runOnUiThread { dspReturn.intValue = 1 }
        rule.runOnUiThread { currentTab.value = NavTab.Playlists }
        rule.waitForIdle()
        assertEquals("1 then tab away", 0, dspReturn.intValue)
        // (b) marker 1, overlay
        rule.runOnUiThread { currentTab.value = NavTab.Settings }
        rule.waitForIdle()
        rule.runOnUiThread { dspReturn.intValue = 1 }
        rule.runOnUiThread { overlay.value = ShellOverlay.Dsp }
        rule.waitForIdle()
        assertEquals("1 then overlay", 0, dspReturn.intValue)
        rule.runOnUiThread { overlay.value = ShellOverlay.None }
        rule.waitForIdle()
        // (c) marker 2, tab away
        tapLink()
        rule.waitForIdle()
        assertEquals(2, dspReturn.intValue)
        rule.runOnUiThread { currentTab.value = NavTab.Library }
        rule.waitForIdle()
        assertEquals("2 then tab away", 0, dspReturn.intValue)
        // (d) marker 2, overlay
        tapLink()
        rule.waitForIdle()
        assertEquals(2, dspReturn.intValue)
        rule.runOnUiThread { overlay.value = ShellOverlay.NowPlaying }
        rule.waitForIdle()
        assertEquals("2 then overlay", 0, dspReturn.intValue)
        assertEquals("no disarm path returns to the DSP", 0, returned)
    }

    /**
     * TA1 (what tested): LIBRARY. A Library-tab wish (the existing Cantor Obscura caller) on a WARM Library controller
     *   still navigates: the destination is the cantor route and the marker was never touched (0); and from a cold
     *   Playlists start the same wish switches tab and reaches the Library destination.
     * TA2 (user-observable): Cantor Obscura's cross-tab jump keeps working.
     * TA3 (semantics): the handoff is safe for any tab, warm or cold.
     */
    @Test
    fun `a library wish still navigates on a warm controller and a cold one`() {
        start(NavTab.Library)
        rule.runOnUiThread {
            pendingTab.value = NavTab.Library
            pendingRoute.value = cantorRoute
        }
        rule.waitForIdle()
        assertEquals(cantorRoute, rule.runOnUiThread { controllers.getValue(NavTab.Library).currentDestination?.route })
        assertEquals(0, dspReturn.intValue)
        assertEquals(0, returned)
        // Cold: leave Library for Playlists, then wish for a route on a tab whose controller is the Library one again.
        rule.runOnUiThread { currentTab.value = NavTab.Playlists }
        rule.waitForIdle()
        rule.runOnUiThread {
            pendingTab.value = NavTab.Library
            pendingRoute.value = cantorRoute
            currentTab.value = NavTab.Library
        }
        rule.waitForIdle()
        assertEquals(cantorRoute, rule.runOnUiThread { controllers.getValue(NavTab.Library).currentDestination?.route })
        assertTrue(pendingTab.value == null && pendingRoute.value == null)
    }

    /**
     * TA1 (what tested): in THIS host, the old shape (switch the tab and navigate the Settings controller in the same
     *   step, as the old `goToTabRoute` did) throws on a cold start, because the Settings NavHost has not composed; the
     *   handoff test above passes on the same host.
     * TA2 (user-observable): The crash the Regent's cold-start link tap would have met.
     * TA3 (semantics): the host really reproduces production's gating, so the cold-start test would have failed on the old shape.
     */
    @Test
    fun `the old shape throws in this very host on a cold start`() {
        start(NavTab.Library)
        val thrown = runCatching {
            rule.runOnUiThread {
                currentTab.value = NavTab.Settings
                controllers.getValue(NavTab.Settings).navigate(Screen.LoudnessManagement.route)
            }
        }.exceptionOrNull()
        println("OLD-SHAPE-IN-HOST: ${thrown?.javaClass?.name}")
        assertNotNull("the synchronous navigate must throw on the graphless Settings controller", thrown)
    }
}
