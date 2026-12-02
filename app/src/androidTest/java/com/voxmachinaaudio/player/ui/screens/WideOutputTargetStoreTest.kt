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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.persistence.WideOutputTargetStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WideOutputTargetStoreTest {
    /**
     * TA1: Saves independent complete pairs for two DAC identities through real DataStore, replaces one pair,
     *   reloads both pairs through one startup-cache snapshot from a new store instance, then clears one model to Auto.
     * TA2: Reconnecting a DAC restores its own output choices without borrowing another DAC's rate or depth.
     * TA3: Wide Measure I1/I2: per-model persistence and both axes committed/read as one immutable snapshot.
     */
    @Test fun pairs_survive_reload_and_remain_isolated_per_dac() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = WideOutputTargetStore(context)
        val first = WideOutputTarget(48_000, 16)
        val second = WideOutputTarget(96_000, 24)
        try {
            store.save(65001, 1, first)
            store.save(65001, 2, second)
            store.save(65001, 1, WideOutputTarget(null, 32))
            val reopened = WideOutputTargetStore(context)
            val startupSnapshot = reopened.loadAll()
            assertEquals(WideOutputTarget(null, 32), startupSnapshot[65001 to 1])
            assertEquals(second, startupSnapshot[65001 to 2])
            store.save(65001, 1, WideOutputTarget.AUTO)
            assertEquals(WideOutputTarget.AUTO, reopened.load(65001, 1))
            assertEquals(second, reopened.load(65001, 2))
        } finally {
            store.save(65001, 1, WideOutputTarget.AUTO)
            store.save(65001, 2, WideOutputTarget.AUTO)
        }
    }

    /**
     * TA1: Persists an invalid legacy pair, reloads it verbatim, and verifies the startup cache retains it too.
     * TA2: An unavailable saved format stays visible for correction rather than silently changing to Auto.
     * TA3: Wide Measure I3: persistence cannot silently substitute a different pair before admission.
     */
    @Test fun invalid_values_are_preserved_for_explicit_admission_refusal() = runBlocking {
        val store = WideOutputTargetStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val invalid = WideOutputTarget(-10, 7)
        try {
            store.save(65001, 3, invalid)
            assertEquals(invalid, store.load(65001, 3))
            assertEquals(invalid, store.loadAll()[65001 to 3])
        } finally { store.save(65001, 3, WideOutputTarget.AUTO) }
    }
}
