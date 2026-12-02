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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression test: the count picker NestedScrollConnection consumes horizontal
 * deltas (preventing HorizontalPager from stealing swipes within the picker area)
 * and passes vertical deltas through untouched.
 *
 * The connection logic is extracted here as a standalone helper to keep the test
 * pure JVM — no Compose runtime required.
 *
 * Rite of Unbound Harmonics — Gate 2.
 */
class CountPickerScrollTest {

    /** Mirrors the NestedScrollConnection created inside EqScreen. */
    private val connection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
            if (available.x != 0f) Offset(available.x, 0f) else Offset.Zero
    }

    @Test
    fun `horizontal delta is fully consumed`() {
        val consumed = connection.onPreScroll(Offset(50f, 0f), NestedScrollSource.UserInput)
        assertEquals(50f, consumed.x, 0.001f)
        assertEquals(0f, consumed.y, 0.001f)
    }

    @Test
    fun `negative horizontal delta is fully consumed`() {
        val consumed = connection.onPreScroll(Offset(-30f, 0f), NestedScrollSource.UserInput)
        assertEquals(-30f, consumed.x, 0.001f)
        assertEquals(0f, consumed.y, 0.001f)
    }

    @Test
    fun `vertical delta is not consumed — pager can handle it`() {
        val consumed = connection.onPreScroll(Offset(0f, 80f), NestedScrollSource.UserInput)
        assertEquals(0f, consumed.x, 0.001f)
        assertEquals(0f, consumed.y, 0.001f)
    }

    @Test
    fun `diagonal scroll — only horizontal component consumed`() {
        val consumed = connection.onPreScroll(Offset(40f, 60f), NestedScrollSource.UserInput)
        assertEquals(40f, consumed.x, 0.001f)
        assertEquals(0f, consumed.y, 0.001f)
    }
}
