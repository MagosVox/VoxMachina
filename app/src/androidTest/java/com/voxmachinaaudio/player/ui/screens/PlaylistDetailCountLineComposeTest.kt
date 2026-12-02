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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for [PlaylistDetailCountLine] - the playlist-detail count line that
 * carries the inline unavailable-tracks warning (Rite of the Borne Scroll, D-LEG-1: the warning left
 * the header's trailing slot, where a second 48dp control overran the header's 48dp end reservation
 * and landed on the title).
 *
 * ## TA1 (what is tested)
 * Composes [PlaylistDetailCountLine] with three unavailable tracks and asserts the warning group is
 * ONE node described "3 unavailable tracks" with a click action and a height of at least 48dp; taps
 * it and asserts the two actions ("View unavailable", "Remove all unavailable") appear, and that
 * tapping each invokes exactly its own callback. With one unavailable track it asserts the singular
 * description "1 unavailable track". With zero unavailable tracks it asserts the line shows "12 tracks"
 * and that neither the unavailable group (by either description) nor its menu exists.
 *
 * ## TA2 (user-observable behavior protected)
 * A listener whose playlist holds unavailable songs sees the warning and its count beside the track
 * count; one tap on it offers "View unavailable" and "Remove all unavailable". (That the line sits
 * beneath the title, never over it, is attested by the PlaylistDetailWithGhostAndMenu goldens, not here.) A playlist with nothing unavailable shows no warning at all. If the
 * group lost its click action, its 48dp touch floor, or its actions, the listener could no longer
 * reach or comfortably hit the only way to clear unavailable songs from the detail screen.
 *
 * ## TA3 (semantics preserved)
 * `geometric_canon.md` II.5 (48dp point-target floor); the Borne Scroll D-LEG-1 ruling ("Into the
 * count line": the warning is tappable, 48dp, and opens the same ghost actions the header indicator
 * opened); the Engine's warning-glyph convention (`ErrorRow`); `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistDetailCountLineComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun setLine(ghostCount: Int, onView: () -> Unit = {}, onRemoveAll: () -> Unit = {}) {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    PlaylistDetailCountLine(
                        trackCount = 12,
                        ghostCount = ghostCount,
                        onViewUnavailable = onView,
                        onRemoveAllUnavailable = onRemoveAll,
                    )
                }
            }
        }
    }

    /**
     * TA1: three unavailable tracks - the group is one clickable node of at least 48dp that opens both actions.
     * TA2: the listener can find, comfortably hit and open the unavailable-tracks actions from the count line.
     * TA3: geometric.II.5 48dp floor; Borne Scroll D-LEG-1 (warning inline in the count line, tappable).
     */
    @Test
    fun ghostGroup_isOneClickableNodeAtTheTouchFloor_andOpensBothActions() {
        setLine(ghostCount = 3)

        composeRule.onNodeWithText("12 tracks").assertIsDisplayed()
        val group = composeRule.onNodeWithContentDescription("3 unavailable tracks")
        group.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)

        group.performClick()
        composeRule.onNodeWithText("View unavailable").assertIsDisplayed()
        composeRule.onNodeWithText("Remove all unavailable").assertIsDisplayed()
    }

    /**
     * TA1: each menu item invokes only its own callback.
     * TA2: "View unavailable" shows the unavailable tracks and "Remove all unavailable" removes them -
     *   a swapped wiring would delete songs when the listener only meant to look.
     * TA3: Borne Scroll D-LEG-1 ("opens the SAME ghost actions the header indicator opened").
     */
    @Test
    fun ghostMenu_itemsInvokeTheirOwnCallbacks() {
        val calls = mutableListOf<String>()
        setLine(ghostCount = 3, onView = { calls += "view" }, onRemoveAll = { calls += "remove" })

        composeRule.onNodeWithContentDescription("3 unavailable tracks").performClick()
        composeRule.onNodeWithText("View unavailable").performClick()
        composeRule.onNodeWithContentDescription("3 unavailable tracks").performClick()
        composeRule.onNodeWithText("Remove all unavailable").performClick()

        assertEquals(listOf("view", "remove"), calls)
    }

    /**
     * TA1: one unavailable track - the group's description is the singular "1 unavailable track".
     * TA2: a listener using a screen reader hears "1 unavailable track", not "1 unavailable tracks".
     * TA3: the card glyph and this line announce the same pluralised phrase; Borne Scroll D-LEG-1/2.
     */
    @Test
    fun oneGhost_isDescribedInTheSingular() {
        setLine(ghostCount = 1)

        composeRule.onNodeWithContentDescription("1 unavailable track").assertIsDisplayed().assertHasClickAction()
    }

    /**
     * TA1: zero unavailable tracks - the track count is composed; the warning group and its menu are absent.
     * TA2: a playlist with nothing unavailable shows no warning (a stray warning would cry wolf).
     * TA3: Borne Scroll D-LEG-1 (the group appears only when the playlist has Ghosts).
     */
    @Test
    fun noGhosts_showsTheTrackCountAndNoWarningGroup() {
        setLine(ghostCount = 0)

        composeRule.onNodeWithText("12 tracks").assertIsDisplayed()
        composeRule.onNode(hasContentDescription("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNodeWithText("View unavailable").assertDoesNotExist()
    }
}
