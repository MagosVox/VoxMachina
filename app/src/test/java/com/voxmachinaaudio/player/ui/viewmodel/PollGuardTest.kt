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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Released Measure G3b (W10, I16, I19): behaviour of [runGuardedPollCycle] and [readBoundedOrFalse].
 * Robolectric only because the guard logs through android.util.Log.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PollGuardTest {

    // TA1: a cycle that throws is swallowed; a following cycle still runs. TA3: I16/I19 the poll loop survives a throw.
    @Test
    fun `a throwing cycle is swallowed and the next cycle still runs`() = runTest {
        var ran = 0
        runGuardedPollCycle("t") { throw IllegalStateException("dao down") }
        runGuardedPollCycle("t") { ran++ }
        assertEquals(1, ran)
    }

    // TA1: CancellationException propagates out of the guard.
    @Test
    fun `a CancellationException propagates`() = runTest {
        try {
            runGuardedPollCycle("t") { throw CancellationException("cancelled") }
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test
    fun `a normal cycle runs once`() = runTest {
        var ran = 0
        runGuardedPollCycle("t") { ran++ }
        assertEquals(1, ran)
    }

    @Test
    fun `readBoundedOrFalse returns true when the read is fast and true`() = runTest {
        assertTrue(readBoundedOrFalse(5_000L) { true })
    }

    @Test
    fun `readBoundedOrFalse returns false when the read is fast and false`() = runTest {
        assertFalse(readBoundedOrFalse(5_000L) { false })
    }

    // TA1: a read that never returns yields false after the timeout, in virtual time (no real wait).
    @Test
    fun `readBoundedOrFalse returns false when the read never returns`() = runTest {
        val result = readBoundedOrFalse(5_000L) { awaitCancellation() }
        assertFalse(result)
        assertEquals(5_000L, currentTime)
    }
}
