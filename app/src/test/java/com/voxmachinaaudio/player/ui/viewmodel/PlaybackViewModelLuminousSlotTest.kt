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
import com.voxmachinaaudio.player.ui.components.AmbientStyle
import com.voxmachinaaudio.player.ui.screens.LUMINOUS_BACKDROPS
import com.voxmachinaaudio.player.ui.screens.isLuminousBackdrop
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
 * Rite of the Luminous Immersion, G3 -- the LUMINOUS background slot (L13, F5; invariant P10) on the view model.
 *
 * What runs and what is pinned. The setter's behaviour runs on a bare view model (no store bound, so nothing
 * persists and nothing is launched against a store). The seeding rule lives in the `bindService` store collector,
 * which needs a bound service and cannot be driven in a plain JVM test; it is therefore pinned STRUCTURALLY here
 * (source text), and the store's own key is proved behaviourally in `PlaybackStateStoreLuminousSlotTest`.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelLuminousSlotTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun String.lf() = replace("\r\n", "\n")

    /** R61: the five backgrounds the immersive view admits (R58 rolled Minimal back): the three photographs, Chromatic Drift and Bokeh. */
    private val admitted = listOf(AmbientStyle.BLUR, AmbientStyle.DUAL_PARALLAX, AmbientStyle.PRISMATIC, AmbientStyle.CHROMATIC_DRIFT, AmbientStyle.BOKEH)

    /**
     * TA1 (what tested): on a fresh view model the slot reads BLUR (its pre-seed value) and the user's style reads
     *   its own default; `setLuminousAmbientStyle` with each ADMITTED style (R54: Minimal and the three photographs)
     *   moves the slot to that style; with EVERY other style (the procedural, material and cinematic ones) the slot is
     *   left unchanged, whatever it held; and across all of those calls the user's `ambientStyle` never moves.
     * TA2 (user-observable): choosing a background in the immersive view changes the immersive background only; the
     *   listener's normal ambient is exactly as they left it; and the immersive view never ends up on a style that
     *   would wash out the stage (only Minimal and the three photographs are accepted).
     * TA3 (semantics): L13 / F5 / P10 / R54 ("a pick writes only the LUMINOUS slot; names that are not admitted are
     *   refused; the user's style is unchanged by a pick"). NOT covered: seeding (structural pin below), the picker's menu.
     */
    @Test
    fun luminousSlot_acceptsOnlyAdmitted_andLeavesTheUsersStyleAlone() {
        val vm = PlaybackViewModel()
        val userStyle = vm.ambientStyle.value
        assertEquals(AmbientStyle.BLUR, vm.luminousAmbientStyle.value)
        for (style in admitted) {
            vm.setLuminousAmbientStyle(style)
            assertEquals(style, vm.luminousAmbientStyle.value)
            assertEquals("a slot pick never moves the user's style", userStyle, vm.ambientStyle.value)
        }
        val refused = AmbientStyle.entries.filter { it !in admitted }
        assertTrue("there are styles to refuse", refused.size >= 3)
        for (held in admitted) {
            vm.setLuminousAmbientStyle(held)
            for (style in refused) {
                vm.setLuminousAmbientStyle(style)
                assertEquals("$style is refused while the slot holds $held", held, vm.luminousAmbientStyle.value)
                assertEquals(userStyle, vm.ambientStyle.value)
            }
        }
    }

    /**
     * TA1 (what tested): the R54 gate, `isLuminousBackdrop` (R61): the three photographic styles (Blur, Dual
     *   Parallax, Prismatic), Chromatic Drift and Bokeh are in (and `LUMINOUS_BACKDROPS` is exactly them); every other `AmbientStyle`, Minimal included, is out.
     * TA2 (user-observable): the immersive picker offers, and the app keeps, only black (nothing to light) and the
     *   photographs the thread lights.
     * TA3 (semantics): R54. NOT covered: the picker's row order (Minimal first).
     */
    @Test
    fun theGateAdmitsTheFiveBackdropsOnly() {
        for (style in AmbientStyle.entries) {
            assertEquals("$style", style in admitted, isLuminousBackdrop(style))
        }
        assertEquals(5, AmbientStyle.entries.count { isLuminousBackdrop(it) })
        assertEquals("the picker list is the gate", admitted, LUMINOUS_BACKDROPS)
    }

    /**
     * TA1 (what tested): the reverse independence on a bare view model: `setAmbientStyle` of a style outside the gate
     *   leaves the slot where the last pick put it. (On a bare view model `setAmbientStyle` does not itself move
     *   `ambientStyle`: that flow is set by the store collector. So the first test's "the user's style never
     *   moves" is NOT discriminating at this level; the discriminating proofs are the structural pin of the
     *   setter body below and the store test's two-key independence.)
     * TA2 (user-observable): changing the normal ambient does not change the immersive background.
     * TA3 (semantics): L13 / F5 (two independent slots). NOT covered: persistence (the store test).
     */
    @Test
    fun theUsersStyle_doesNotMoveTheSlot() {
        val vm = PlaybackViewModel()
        vm.setLuminousAmbientStyle(AmbientStyle.PRISMATIC)
        val other = AmbientStyle.entries.first { it !in admitted }
        vm.setAmbientStyle(other)
        assertEquals("a user-style write never moves the slot", AmbientStyle.PRISMATIC, vm.luminousAmbientStyle.value)
    }

    /**
     * TA1 (what tested): in `PlaybackViewModel.kt`, (1) the body of `setLuminousAmbientStyle` begins with the
     *   refusal of what the R54 gate does not admit (`if (!...isLuminousBackdrop(style)) return`), writes `_luminousAmbientStyle` and the
     *   store's `setLuminousAmbientStyle` and names neither `setAmbientStyle(` nor `_ambientStyle`; (2) the body of
     *   `setAmbientStyle` names no `_luminousAmbientStyle`; (3) the seed block reads the stored slot first, accepts
     *   only an admitted parse (R54), else seeds from the user's stored style (accepted only if admitted) else BLUR,
     *   and persists the seed (`store.setLuminousAmbientStyle(seed.name)`) in the NO-STORED-SLOT branch only, never
     *   in the restore branch (so it is seeded once); (4) in `NowPlayingScreen.kt` the write-through reconciler
     *   (`LaunchedEffect(ambientStyle) {`) mentions no luminous style, the slot is read in exactly two places (the collect
     *   and the one `luminous`-gated derive `displayedAmbientStyle`), and the background and both pickers use that derive
     *   and the one pick handler (re-pinned at the G3 fix pass, which folded three gated reads into one derive).
     * TA2 (user-observable): the immersive background is set once from the listener's own photographic choice (or
     *   Blur) and thereafter is only what they pick in the immersive picker; nothing the reconciler repairs can
     *   reach it.
     * TA3 (semantics): P10 ("seeded once; the slot never feeds the reconciler; a pick never calls setAmbientStyle").
     *   NOT covered: that the collector actually runs these lines against a real store (a bound service is needed;
     *   not constructible in a JVM test), nor Android's DataStore round trip (the store test).
     */
    @Test
    fun slotSeedingAndIsolation_arePinnedInSource() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf()

        val setter = vm.substringAfter("fun setLuminousAmbientStyle(style:").substringBefore("\n    }")
        assertTrue("refuses what the gate does not admit, first", setter.trimStart().lines().drop(1).first().trim().let {
            it.startsWith("if (!") && it.contains("isLuminousBackdrop(style)") && it.endsWith("return")
        })
        assertTrue(setter.contains("_luminousAmbientStyle.value = style"))
        assertTrue(setter.contains("stateStore?.setLuminousAmbientStyle(style.name)"))
        assertFalse("a slot pick never calls setAmbientStyle", setter.contains("setAmbientStyle("))
        assertFalse("a slot pick never touches the user's flow", setter.contains("_ambientStyle"))

        val userSetter = vm.substringAfter("    fun setAmbientStyle(style:").substringBefore("\n    }")
        assertTrue("the user's setter is the one it was", userSetter.contains("stateStore?.setAmbientStyle(style.name)"))
        assertFalse("the user's setter never writes the slot", userSetter.contains("uminousAmbientStyle"))

        val seed = vm.indexOf("val admitted = { s: com.voxmachinaaudio.player.ui.components.AmbientStyle? ->").let { at -> vm.substring(vm.lastIndexOf("viewModelScope.launch {", at), vm.indexOf("viewModelScope.launch {", at)) }
        val restoreAt = seed.indexOf("val stored = admitted(parse(store.luminousAmbientStyle.first()))")
        assertTrue("reads the stored slot first, through the admission filter", restoreAt >= 0)
        val ifStored = seed.indexOf("if (stored != null) {")
        val elseBranch = seed.indexOf("} else {")
        assertTrue("restore branch precedes the seed branch", restoreAt < ifStored && ifStored < elseBranch)
        val restoreBranch = seed.substring(ifStored, elseBranch)
        val seedBranch = seed.substring(elseBranch)
        assertTrue(restoreBranch.contains("_luminousAmbientStyle.value = stored"))
        assertFalse("the restore branch never persists (seeded once)", restoreBranch.contains("setLuminousAmbientStyle"))
        assertTrue(
            "R66: the seed is Chromatic Drift outright, whatever the listener's own style",
            seedBranch.contains("val seed = com.voxmachinaaudio.player.ui.components.AmbientStyle.CHROMATIC_DRIFT") && !seed.contains("store.ambientStyle"),
        )
        assertTrue("the seed is persisted under the slot's own setter", seedBranch.contains("store.setLuminousAmbientStyle(seed.name)"))
        assertFalse("the collector never writes the user's style", seed.contains("setAmbientStyle"))
        assertTrue(
            "admitted means the R61 gate: one of the five backdrops",
            seed.contains("isLuminousBackdrop(it)"),
        )

        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        val reconciler = screen.substringAfter("LaunchedEffect(ambientStyle) {").substringBefore("\n    }")
        assertFalse("the reconciler never sees the slot", reconciler.contains("uminous"))
        val codeUses = screen.lines().map { it.trim() }.filter { !it.startsWith("//") && it.contains("luminousAmbientStyle") }
        assertEquals(
            "the slot is read in exactly two places (G3 fix pass: one derive feeds the background and both pickers)",
            listOf(
                "val luminousAmbientStyle by viewModel.luminousAmbientStyle.collectAsStateWithLifecycle()",
                "val displayedAmbientStyle = if (luminous) luminousAmbientStyle else ambientStyle",
            ),
            codeUses,
        )
        // The single derive and the single pick handler are what the background and BOTH pickers use.
        val code = screen.lines().filter { !it.trim().startsWith("//") }.joinToString("\n")
        assertEquals("the background", 1, Regex("""style = displayedAmbientStyle,""").findAll(code).count())
        assertEquals("both pickers show the derive", 2, Regex("""currentStyle = displayedAmbientStyle,""").findAll(code).count())
        assertEquals("both pickers pick through the one handler", 2, Regex("""onStyleSelected = onAmbientStylePicked,""").findAll(code).count())
        assertTrue(
            "the handler writes the slot in LUMINOUS and the user's style otherwise, and nothing else",
            code.contains("val onAmbientStylePicked: (AmbientStyle) -> Unit = {\n        if (luminous) viewModel.setLuminousAmbientStyle(it) else viewModel.setAmbientStyle(it)\n    }"),
        )
        assertEquals("the user's setter is called from the one handler and the reconciler only", 2, Regex("""viewModel\.setAmbientStyle\(""").findAll(code).count())
    }
}
