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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.navigation.NavController
import kotlinx.coroutines.flow.first

/**
 * The shell's cross-tab route handoff and the BassPrint return leg, extracted from
 * `MainActivity` so a test can host exactly the code the Activity runs, with its own `NavHost`s and
 * real `NavHostController`s. `MainActivity` calls it once, beside `goToTabRoute`, which stays a thin setter
 * (`shellOverlay = None`, `currentTab = tab`, `pendingTab = tab`, `pendingRoute = route`).
 *
 * **The handoff.** A tab's `NavHost` composes only while that tab is current with no overlay, so a controller never shown
 * this process (or recreated under an overlay) has no graph, and navigating it throws. The effect waits for the pending
 * tab's controller to hold a back-stack entry (its `NavHost` composed and its graph set), pops to that tab's root if it is
 * not already there, clears the wish, then navigates with `launchSingleTop`. A wish whose tab is no longer current, or that
 * an overlay now covers, is dropped. It is safe for any tab, warm or cold.
 *
 * **The return.** [dspReturn] is a three-step marker: 0 none, 1 the BassPrint link was tapped (the destination not yet
 * shown), 2 [LOUDNESS_ROUTE] is shown on the link's behalf. The destination listener on the Settings controller moves 1
 * to 2 on arrival at [LOUDNESS_ROUTE]; a pop back to the Settings root while at 2 clears the marker and calls
 * [onReturnToDsp]; any other destination clears it. The deferred pop to root during the handoff (marker 1) is ignored.
 * A tab or overlay change disarms a nonzero marker. The caller sets the marker to 1 before `goToTabRoute` and clears it
 * before a same-tab pop to root (`onTabTap`).
 *
 * @param currentTab the shell's current tab.
 * @param shellOverlay the shell's current overlay; `None` when no overlay is up.
 * @param pendingTab with [pendingRoute], the handoff's wish; set and cleared together.
 * @param dspReturn the return marker.
 * @param controllerFor the controller of a tab (the Settings one carries the return listener).
 * @param rootRouteFor the root (start-destination leaf) route of a tab.
 * @param loudnessRoute the destination whose arrival arms the return (`Screen.LoudnessManagement.route`).
 * @param onReturnToDsp opens the DSP overlay (the Activity sets `shellOverlay = Dsp`).
 */
@Composable
internal fun TabRouteHandoff(
    currentTab: NavTab,
    shellOverlay: ShellOverlay,
    pendingTab: MutableState<NavTab?>,
    pendingRoute: MutableState<String?>,
    dspReturn: MutableIntState,
    controllerFor: (NavTab) -> NavController,
    rootRouteFor: (NavTab) -> String,
    loudnessRoute: String,
    onReturnToDsp: () -> Unit,
) {
    val settingsController = controllerFor(NavTab.Settings)

    // The return leg: armed only while the destination is shown for the link.
    DisposableEffect(settingsController) {
        val returnListener = NavController.OnDestinationChangedListener { _, destination, _ ->
            val route = destination.route
            when {
                dspReturn.intValue == 0 -> Unit
                route == loudnessRoute -> if (dspReturn.intValue == 1) dspReturn.intValue = 2
                route == rootRouteFor(NavTab.Settings) -> if (dspReturn.intValue == 2) {
                    dspReturn.intValue = 0
                    onReturnToDsp()
                }
                else -> dspReturn.intValue = 0
            }
        }
        settingsController.addOnDestinationChangedListener(returnListener)
        onDispose { settingsController.removeOnDestinationChangedListener(returnListener) }
    }

    // A stuck 1 (the link tapped, the destination never reached) disarms as well as a 2.
    LaunchedEffect(currentTab, shellOverlay) {
        if (dspReturn.intValue != 0 && (currentTab != NavTab.Settings || shellOverlay != ShellOverlay.None)) {
            dspReturn.intValue = 0
        }
    }

    LaunchedEffect(pendingTab.value, pendingRoute.value, currentTab, shellOverlay) {
        val tab = pendingTab.value ?: return@LaunchedEffect
        val route = pendingRoute.value ?: return@LaunchedEffect
        if (currentTab != tab || shellOverlay != ShellOverlay.None) {
            pendingTab.value = null
            pendingRoute.value = null
            return@LaunchedEffect
        }
        val controller = controllerFor(tab)
        controller.currentBackStackEntryFlow.first()
        if (controller.currentDestination?.route != rootRouteFor(tab)) {
            controller.popBackStack(rootRouteFor(tab), inclusive = false)
        }
        pendingTab.value = null
        pendingRoute.value = null
        controller.navigate(route) { launchSingleTop = true }
    }
}
