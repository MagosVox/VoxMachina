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

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose test of the Folders list's scroll position (Rite of the Arrayed Shelf, Gate 1; the Scrutator's
 * composed-restore finding and fork G1-F1, ruled "Hoist (A)"): the hoisted list state and last-seen-folder slot, and
 * the production [FolderScrollResetEffect] that reads them, driven through the same shapes the Library puts them in.
 *
 * The host holds its own state pair above a child that is removed and re-added, the shape LibraryScreen has, and
 * calls the production effect from inside that child beside a 100-row list, as FolderBrowserContent does. The whole
 * of LibraryScreen is not composed: what is attested here is the effect, and that the pair so placed survives the
 * child leaving and the saveable round trip. That LibraryScreen itself places the pair there is pinned by the
 * structural `ArrayedShelfG1FolderScrollGrepTest`, and witnessed on the emulator (campaign doc §7).
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries its
 * own block.
 */
@RunWith(AndroidJUnit4::class)
class FolderScrollResetComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val showChild = mutableStateOf(true)
    private val folderPath = mutableStateOf<String?>("/music/A")
    private var listState: LazyListState? = null

    @Composable
    private fun Host() {
        // The pair, held above the child: what LibraryScreen holds above its subTab and viewMode branches.
        val folderListState = rememberLazyListState()
        val lastSeenFolderPath: MutableState<String?> = rememberSaveable { mutableStateOf<String?>(null) }
        SideEffect { listState = folderListState }
        if (showChild.value) {
            // The child: what leaves composition on the view toggle and the Local / Streaming sub-tab.
            FolderScrollResetEffect(folderListState, lastSeenFolderPath, folderPath.value)
            LazyColumn(modifier = Modifier.height(200.dp).testTag(LIST_TAG), state = folderListState) {
                items((0 until ROWS).toList()) { Text("Row $it", modifier = Modifier.height(40.dp)) }
            }
        }
    }

    private fun scrollTo(index: Int) {
        composeTestRule.onNodeWithTag(LIST_TAG).performScrollToIndex(index)
        composeTestRule.waitForIdle()
        assertEquals(index, firstVisible())
    }

    private fun firstVisible(): Int = composeTestRule.runOnIdle { listState!!.firstVisibleItemIndex }

    /**
     * TA1: Hosts the hoisted pair above a child holding a 100-row list and the production `FolderScrollResetEffect`;
     *   scrolls to row 60; removes the child and re-adds it with the folder path unchanged; asserts the list reads row
     *   60 again.
     * TA2: Choosing Albums, then Folders again (or Streaming, then Local) in the Library leaves the folder list exactly
     *   where the listener had scrolled it.
     * TA3: Preserves Arrayed Shelf lock §5.5 (amended by fork G1-F1, "Hoist (A)") / I-AS-8 ("Leaving and returning by
     *   any path restores the prior position"). Catches the effect mutations that reset on every entry rather than on
     *   a different folder (a dropped or always-true guard). That the hoisted placement keeps the position is shown
     *   by this host's shape; that LibraryScreen keeps that placement is the structural grep's to pin, not this test's.
     */
    @Test
    fun the_position_survives_the_child_leaving_and_returning_on_the_same_folder() {
        composeTestRule.setContent { Host() }
        scrollTo(60)

        showChild.value = false
        composeTestRule.waitForIdle()
        showChild.value = true
        composeTestRule.waitForIdle()

        assertEquals(60, firstVisible())
    }

    /**
     * TA1: Scrolls the hosted list to row 60, changes the folder path to a different folder, and asserts the list
     *   reads row 0; scrolls to row 60 again, removes and re-adds the child while the path is changed once more, and
     *   asserts row 0 again.
     * TA2: Opening a different folder, from where the previous one was left scrolled, starts it at the top, including
     *   when the Library was elsewhere (Albums, Streaming) as the listener went back to open it.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 (the list returns to the top when the listener opens a different
     *   folder). Catches the mutation that never resets (a new folder opens at the old folder's position), or resets
     *   only when the child is first composed.
     */
    @Test
    fun a_different_folder_returns_the_list_to_the_top() {
        composeTestRule.setContent { Host() }
        scrollTo(60)

        folderPath.value = "/music/B"
        composeTestRule.waitForIdle()
        assertEquals(0, firstVisible())

        scrollTo(60)
        showChild.value = false
        composeTestRule.waitForIdle()
        folderPath.value = "/music/C"
        showChild.value = true
        composeTestRule.waitForIdle()

        assertEquals(0, firstVisible())
    }

    /**
     * TA1: Hosts the pair through `StateRestorationTester`; scrolls to row 60 on the same folder path; emulates the
     *   saved-instance-state round trip (the activity recreated); asserts the list reads row 60, not row 0.
     * TA2: Turning the phone, with a folder scrolled, leaves the folder list where it was.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 (a rotation finds the slot equal and the restored position
     *   stands on the first frame). Catches the effect mutation that resets whenever the effect is first entered, and
     *   shows that a saveable slot is what makes the round trip keep the position (a plain `remember` in this host
     *   would restart at null and reset the list); that LibraryScreen's slot is saveable is the structural grep's to
     *   pin.
     */
    @Test
    fun the_position_survives_a_saved_state_round_trip_on_the_same_folder() {
        val restorationTester = StateRestorationTester(composeTestRule)
        restorationTester.setContent { Host() }
        scrollTo(60)

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        assertEquals(60, firstVisible())
    }

    private companion object {
        const val LIST_TAG = "folderList"
        const val ROWS = 100
    }
}
