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

package com.voxmachinaaudio.player.persistence

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The BassPrint toggle and notch store (Basshead's Benediction G5, build list item 2): real DataStore under Robolectric.
 * The store is write-only plus one-shot readers (the service seeds the engine once; the view model's mirror is the
 * surface's source of truth), so there are no flows to observe. (The `effectiveNotch` calls pass the Gated Print's gate positionally, open.) Per-test isolation via clearAllForTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TemperedPreferenceStoreTest {

    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        runBlocking { TemperedPreferenceStore.clearAllForTest(ctx) }
    }

    private fun store() = TemperedPreferenceStore(ctx)

    /**
     * TA1 (what tested): after a write (enabled = true, notch = 3) and a clear, the one-shot readers return
     *   enabled = false and notch = 7; the constants are 1, 10, 7 and the default toggle is false.
     * TA2 (user-observable): A listener who never touched BassPrint, including every existing install on upgrade, has it
     *   off, and the first time they turn it on it lands on notch 7.
     * TA3 (semantics): Build list item 2 ("an absent notch key defaults to 7, so no first-run flag is needed"; the
     *   toggle defaults off).
     */
    @Test
    fun `absent keys read enabled false and notch 7`() = runBlocking {
        store().setEnabled(true)
        store().setNotch(3)
        assertTrue(TemperedPreferenceStore.readEnabledOnce(ctx))
        assertEquals(3, TemperedPreferenceStore.readNotchOnce(ctx))
        TemperedPreferenceStore.clearAllForTest(ctx)
        assertFalse(TemperedPreferenceStore.readEnabledOnce(ctx))
        assertEquals(7, TemperedPreferenceStore.readNotchOnce(ctx))
        assertEquals(1, TemperedPreferenceStore.MIN_NOTCH)
        assertEquals(10, TemperedPreferenceStore.MAX_NOTCH)
        assertEquals(7, TemperedPreferenceStore.DEFAULT_NOTCH)
        assertFalse(TemperedPreferenceStore.DEFAULT_ENABLED)
    }

    /**
     * TA1 (what tested): persisted raw notches 0, 11, -3 and 99 read back 1, 10, 1 and 10; the pure clamp at its edges
     *   (null reads 7, 1, 10, 0 -> 1, 11 -> 10); `effectiveNotch` is 0 when off whatever the notch and the clamped notch
     *   when on (on, 0 -> 1; on, 11 -> 10; off, 7 -> 0).
     * TA2 (user-observable): The slider has no 0 (the toggle owns off), so no damaged saved value can put the Engine at
     *   notch 0 behind a switch that reads on, or above the top of the scale.
     * TA3 (semantics): "a slider of notches 1 ... 10"; "the UI hands the engine `enabled ? notch : 0`".
     */
    @Test
    fun `notch is clamped to 1 through 10 on read and the effective notch is zero when off`() = runBlocking {
        for ((raw, expected) in listOf(0 to 1, 11 to 10, -3 to 1, 99 to 10)) {
            store().setNotch(raw)
            assertEquals("raw $raw", expected, TemperedPreferenceStore.readNotchOnce(ctx))
        }
        assertEquals(7, TemperedPreferenceStore.clampNotch(null))
        assertEquals(1, TemperedPreferenceStore.clampNotch(1))
        assertEquals(10, TemperedPreferenceStore.clampNotch(10))
        assertEquals(1, TemperedPreferenceStore.clampNotch(0))
        assertEquals(10, TemperedPreferenceStore.clampNotch(11))
        assertEquals(0, TemperedPreferenceStore.effectiveNotch(false, 7, true))
        assertEquals(7, TemperedPreferenceStore.effectiveNotch(true, 7, true))
        assertEquals(1, TemperedPreferenceStore.effectiveNotch(true, 0, true))
        assertEquals(10, TemperedPreferenceStore.effectiveNotch(true, 11, true))
    }

    /**
     * TA1 (what tested): writes notch 4, then enabled true / false / true: after each flip the notch still reads 4 and
     *   the toggle reads the flip; then notch 9 with the toggle off: the toggle stays false and the notch reads 9.
     * TA2 (user-observable): Turning BassPrint off and on again returns the listener to the notch they chose, and moving
     *   the slider while it is off does not switch it on.
     * TA3 (semantics): "the notch is stored on its own and survives the toggle".
     */
    @Test
    fun `the notch survives the toggle and the toggle survives the notch`() = runBlocking {
        val s = store()
        s.setNotch(4)
        for (flip in listOf(true, false, true)) {
            s.setEnabled(flip)
            assertEquals(flip, TemperedPreferenceStore.readEnabledOnce(ctx))
            assertEquals(4, TemperedPreferenceStore.readNotchOnce(ctx))
        }
        s.setEnabled(false)
        s.setNotch(9)
        assertFalse(TemperedPreferenceStore.readEnabledOnce(ctx))
        assertEquals(9, TemperedPreferenceStore.readNotchOnce(ctx))
    }
}
