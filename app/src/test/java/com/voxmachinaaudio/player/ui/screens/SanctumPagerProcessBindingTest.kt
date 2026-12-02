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

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TA1 (what tested): composes the production [rememberSanctumPagerState] (the helper
 * `SanctumScreen` builds its chapter pager from) in a bare Compose composition with a real
 * [SaveableStateRegistry], moves the pager to Chapter IV (page 3), saves the registry, then
 * composes again against the saved map. It asserts the restored `currentPage`: with the SAME
 * process token the page is 3 (rotation: same process, same token); with a DIFFERENT token
 * it is 0 (process death: a new process holds a new token); with nothing saved it is 0. A
 * source-text test asserts `SanctumScreen.kt` builds its pager with `rememberSanctumPagerState`
 * and calls `rememberPagerState(` nowhere else.
 *
 * TA2 (user-observable): the listener reads Chapter IV of the Sanctum and rotates the phone:
 * Chapter IV is still showing. The Android low-memory killer then takes the app in the
 * background and the listener returns: the Sanctum opens on Chapter I, the beginning of the
 * rite, as the Regent ruled, and not on Chapter IV.
 *
 * **What this test is, honestly.** A JVM test cannot kill a process, so "a different process"
 * is a different token handed to the same helper, which is the only thing a new process
 * changes (the token is a per-class-load value). That the screen routes through the helper,
 * and that the helper's default token is the `UUID`-initialised [sanctumProcessToken], are
 * pinned by source-text tests at the foot of this class (a PIN, not a proof: a JVM test cannot
 * compose the whole screen). A behaviour test adds that the production token is the same value
 * on every read and is a well-formed `UUID`. That it DIFFERS per process rests on the pinned
 * construction (a `UUID` evaluated once per class load) and cannot be run in one JVM. The
 * end-to-end witness is the device spot check (kill with `run-as <pkg> kill -9`, reopen the
 * Sanctum).
 *
 * TA3 (semantics): preserves Rite of the Kindled Cog Q4 ("Process kill resets to Chapter I
 * always -- the rite begins at the beginning"; `memory/completed/campaign_rite_of_the_kindled_cog.md`
 * :124, :382), which Borne Scroll G2-F's process-stable shell keys would otherwise have
 * broken by making process-death restoration work (Borne Scroll §7 G2-F, ruling "Honour Q4").
 */
class SanctumPagerProcessBindingTest {

    private class NoopApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    /**
     * Composes the production helper once under [registry] and [token], hands its PagerState to
     * [use], and returns what the registry saves while the composition is still live (a
     * disposed composition has already unregistered its savers, as on a real activity save).
     */
    private fun composeOnce(
        registry: SaveableStateRegistry,
        token: String,
        use: (PagerState) -> Unit,
    ): Map<String, List<Any?>> {
        val recomposer = Recomposer(EmptyCoroutineContext)
        val composition = Composition(NoopApplier(), recomposer)
        try {
            composition.setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    use(rememberSanctumPagerState(processToken = token) { 7 })
                }
            }
            return registry.performSave()
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
    }

    /** Opens a pager under [token], moves it to [page], and returns what the registry saved. */
    private fun savedAfterReadingChapter(token: String, page: Int): Map<String, List<Any?>> {
        val registry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        return composeOnce(registry, token) { it.requestScrollToPage(page) }
    }

    private fun restoredPage(saved: Map<String, List<Any?>>, token: String): Int {
        val registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
        var page = -1
        composeOnce(registry, token) { page = it.currentPage }
        return page
    }

    @Test
    fun `the same process token restores the chapter - rotation keeps it`() {
        val saved = savedAfterReadingChapter(token = "process-A", page = 3)
        assertEquals(3, restoredPage(saved, token = "process-A"))
    }

    @Test
    fun `a different process token opens on Chapter I - a killed process never restores`() {
        val saved = savedAfterReadingChapter(token = "process-A", page = 3)
        assertEquals(0, restoredPage(saved, token = "process-B"))
    }

    @Test
    fun `a fresh pager with nothing saved opens on Chapter I`() {
        assertEquals(0, restoredPage(emptyMap(), token = "process-A"))
    }

    private fun sanctumSource(): String {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/SanctumScreen.kt")
        assertTrue("SanctumScreen.kt not found (test working directory is module root)", file.exists())
        return file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the process token is declared once per class load as a UUID and is the helper's default`() {
        val source = sanctumSource()
        assertTrue(
            "sanctumProcessToken must be the one-shot declaration " +
                "`internal val sanctumProcessToken: String = UUID.randomUUID().toString()` " +
                "(a literal is the same in every process; a getter is a new key per read)",
            source.contains("internal val sanctumProcessToken: String = UUID.randomUUID().toString()"),
        )
        assertTrue(
            "rememberSanctumPagerState must default its token to sanctumProcessToken",
            source.contains("processToken: String = sanctumProcessToken,"),
        )
    }

    @Test
    fun `the production process token is one stable well-formed UUID`() {
        val first = sanctumProcessToken
        val second = sanctumProcessToken
        assertEquals("a new token per read would reset the pager on every recomposition", first, second)
        assertEquals(first, java.util.UUID.fromString(first).toString())
    }

    @Test
    fun `SanctumScreen builds its pager through the process-bound helper and never directly`() {
        val source = sanctumSource()
        assertTrue(
            "SanctumScreen must build its chapter pager with rememberSanctumPagerState",
            source.contains("val pagerState = rememberSanctumPagerState {"),
        )
        // The only direct call is the helper's own body.
        assertEquals(
            "rememberPagerState( may be called only inside rememberSanctumPagerState",
            1,
            Regex("\\brememberPagerState\\(").findAll(source).count(),
        )
    }
}
