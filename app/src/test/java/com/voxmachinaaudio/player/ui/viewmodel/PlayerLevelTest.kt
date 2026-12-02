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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G3 -- the one three-level state (L1, invariant P1) and its sole writer.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3). Plain JVM, no Android: the
 * view model is constructed bare (no service bound), the idiom of `PlaybackViewModelVerseStateTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerLevelTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun String.lf() = replace("\r\n", "\n")

    /**
     * TA1 (what tested): `PlayerLevel.chevronStep()` of NORMAL is COLLAPSED, of COLLAPSED is NORMAL, and of
     *   LUMINOUS is LUMINOUS (it holds); the enum's declaration order is NORMAL < COLLAPSED < LUMINOUS.
     * TA2 (user-observable): the header chevron and the tablet corner chevron toggle the full player and the
     *   collapsed one, and never move a listener out of (or into) the immersive view.
     * TA3 (semantics): P1 / P6 (the chevrons step NORMAL<->COLLAPSED only). NOT covered: that a chevron's onClick
     *   calls `chevronStep` (the structural pin in `LuminousWiringStructureTest`), nor its composition.
     */
    @Test
    fun chevronStep_togglesNormalAndCollapsed_andHoldsLuminous() {
        assertEquals(PlayerLevel.COLLAPSED, PlayerLevel.NORMAL.chevronStep())
        assertEquals(PlayerLevel.NORMAL, PlayerLevel.COLLAPSED.chevronStep())
        assertEquals(PlayerLevel.LUMINOUS, PlayerLevel.LUMINOUS.chevronStep())
        assertEquals(
            "the ordering the derived collapse flag relies on",
            listOf(PlayerLevel.NORMAL, PlayerLevel.COLLAPSED, PlayerLevel.LUMINOUS),
            PlayerLevel.entries.toList(),
        )
    }

    /**
     * TA1 (what tested): a fresh view model is NORMAL with the collapse flag false; then for every ordered pair
     *   (from, to) of the three levels (nine transitions, including each self-transition) `setPlayerLevel(from)`
     *   then `setPlayerLevel(to)` leaves `playerLevel == to` and `isPlayerCollapsed == (to >= COLLAPSED)`, with the
     *   invariant also checked after the first write.
     * TA2 (user-observable): whatever route a listener takes between the full player, the collapsed one and the
     *   immersive view, the bottom bar, the transport zone and the verse (all readers of the collapse flag) agree
     *   with the level on screen.
     * TA3 (semantics): P1 (`isPlayerCollapsed == level >= COLLAPSED` at every write). NOT covered: any reader's
     *   behaviour under the flag (the screen and `VerseWiringStructureTest`).
     */
    @Test
    fun setPlayerLevel_keepsTheCollapseFlagDerived_acrossEveryTransition() {
        val fresh = PlaybackViewModel()
        assertEquals(PlayerLevel.NORMAL, fresh.playerLevel.value)
        assertFalse(fresh.isPlayerCollapsed.value)
        for (from in PlayerLevel.entries) {
            for (to in PlayerLevel.entries) {
                val vm = PlaybackViewModel()
                vm.setPlayerLevel(from)
                assertEquals("$from: level", from, vm.playerLevel.value)
                assertEquals("$from: flag", from >= PlayerLevel.COLLAPSED, vm.isPlayerCollapsed.value)
                vm.setPlayerLevel(to)
                assertEquals("$from -> $to: level", to, vm.playerLevel.value)
                assertEquals("$from -> $to: flag", to >= PlayerLevel.COLLAPSED, vm.isPlayerCollapsed.value)
            }
        }
        // The two sets the Boolean readers care about, spelled out.
        val vm = PlaybackViewModel()
        vm.setPlayerLevel(PlayerLevel.LUMINOUS)
        assertTrue("LUMINOUS counts as collapsed for every Boolean reader", vm.isPlayerCollapsed.value)
    }

    /**
     * TA1 (what tested): `PlaybackViewModel.stepChevron()` (what both full-player chevrons now call, G3 fix pass)
     *   reads the view model's OWN level: from NORMAL it writes COLLAPSED, from COLLAPSED it writes NORMAL, from
     *   LUMINOUS it leaves LUMINOUS (the collapse flag stays true); at every step `isPlayerCollapsed == level >=
     *   COLLAPSED` still holds, because the write goes through `setPlayerLevel`.
     * TA2 (user-observable): the header and corner chevrons toggle the full and collapsed player and can never throw
     *   a listener out of the immersive view, even from a stale read.
     * TA3 (semantics): P1, P6. NOT covered: that the chevrons call it (`LuminousWiringStructureTest`).
     */
    @Test
    fun stepChevron_readsTheVmsOwnLevel_andHoldsLuminous() {
        val vm = PlaybackViewModel()
        vm.stepChevron()
        assertEquals(PlayerLevel.COLLAPSED, vm.playerLevel.value)
        assertTrue(vm.isPlayerCollapsed.value)
        vm.stepChevron()
        assertEquals(PlayerLevel.NORMAL, vm.playerLevel.value)
        assertFalse(vm.isPlayerCollapsed.value)
        vm.setPlayerLevel(PlayerLevel.LUMINOUS)
        vm.stepChevron()
        assertEquals(PlayerLevel.LUMINOUS, vm.playerLevel.value)
        assertTrue(vm.isPlayerCollapsed.value)
    }

    /**
     * TA1 (what tested): in `PlaybackViewModel.kt` the text `_playerLevel.value =` occurs exactly once (inside
     *   `setPlayerLevel`) and `_isPlayerCollapsed.value =` occurs exactly once (the same body); the two flows have no
     *   `.update {`, `.emit(` or `tryEmit(` site; the retired `setPlayerCollapsed` is named nowhere in production; and
     *   the only production files that call `setPlayerLevel(` are the view model and `NowPlayingScreen.kt`.
     * TA2 (user-observable): there is no side door by which the immersive level or the collapse flag could change
     *   without the listener's header or corner chevron or the entry chevron (Back writes no level: Rite of the Kept
     *   Immersion, the Regent 2026-11-21; Back leaves the player and the immersive view is kept).
     * TA3 (semantics): P1 (sole writer) and the P2 reachability trace (writers are user events in the screen file
     *   only). NOT covered, what a string test cannot see: a write through reflection, or a call site in the screen
     *   that sits in composition rather than a handler (a review matter for the screen; `NowPlayingScreen` calls are
     *   enumerated in `LuminousWiringStructureTest`).
     */
    @Test
    fun setPlayerLevel_isTheSoleWriterOfBothFlows() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf()
        fun count(needle: String) = Regex(Regex.escape(needle)).findAll(vm).count()
        assertEquals("one write of the level", 1, count("_playerLevel.value ="))
        assertEquals("one write of the derived flag", 1, count("_isPlayerCollapsed.value ="))
        for (flow in listOf("_playerLevel", "_isPlayerCollapsed")) {
            for (side in listOf(".update {", ".update(", ".emit(", ".tryEmit(", ".compareAndSet(", ".getAndUpdate", ".updateAndGet")) {
                assertFalse("$flow has no $side site", vm.contains("$flow$side"))
            }
        }
        val writer = vm.substringAfter("fun setPlayerLevel(level: PlayerLevel) {").substringBefore("\n    }")
        assertTrue("both writes sit in setPlayerLevel", writer.contains("_playerLevel.value = level") && writer.contains("_isPlayerCollapsed.value = level >= PlayerLevel.COLLAPSED"))

        val callers = MainSource.all()
            .filter { (path, text) -> path != "ui/viewmodel/PlaybackViewModel.kt" && text.contains("setPlayerLevel(") }
            .map { it.first }
        assertEquals("only the screen calls the writer", listOf("ui/screens/NowPlayingScreen.kt"), callers)
        for ((path, text) in MainSource.all()) {
            assertFalse("$path names the retired Boolean writer", text.contains("setPlayerCollapsed"))
        }
    }
}
