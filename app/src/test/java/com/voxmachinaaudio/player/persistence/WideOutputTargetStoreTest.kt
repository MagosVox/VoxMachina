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

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.voxmachinaaudio.player.common.WideOutputTarget
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Second Coda of the Wide Measure, P-J: the store's one write is a plain, whole-pair save (the conditional `saveIf` and
 * the capture reservation are retired). This replaces the reservation/conditional-transaction cases of the former
 * `WideOutputTargetCommitTest`, whose subject no longer exists. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideOutputTargetStoreTest {
    private class FakeStore : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        var fail = false
        var transactions = 0
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            transactions++
            val next = transform(data.value)
            if (fail) throw IOException("injected disk failure")
            data.value = next
            return next
        }
    }

    /**
     * TA1: Saves a complete pair, a rate-only pair, a depth-only pair and Auto to the real store over an in-memory
     *   DataStore, for one DAC, reading each back with `load`; then saves a second DAC and reads `loadAll`.
     * TA2: The listener's chosen output format survives a restart exactly as chosen, per DAC, and choosing Auto on one
     *   axis really clears it (the DAC then plays at its own rate or depth again).
     * TA3: Wide Measure I2 (both axes in one transaction, null clears an axis) as kept by Second Coda P-J; per-DAC keys
     *   never leak between models.
     */
    @Test fun a_plain_save_round_trips_each_pair_shape_per_dac() = runTest {
        val store = WideOutputTargetStore(FakeStore())
        for (shape in listOf(WideOutputTarget(96_000, 24), WideOutputTarget(48_000, null), WideOutputTarget(null, 16), WideOutputTarget.AUTO)) {
            store.save(1, 2, shape)
            assertEquals(shape, store.load(1, 2))
        }
        store.save(1, 2, WideOutputTarget(44_100, 16))
        store.save(3, 4, WideOutputTarget(192_000, 32))
        assertEquals(WideOutputTarget(44_100, 16), store.load(1, 2))
        assertEquals(mapOf((1 to 2) to WideOutputTarget(44_100, 16), (3 to 4) to WideOutputTarget(192_000, 32)), store.loadAll())
    }

    /**
     * TA1: Saves an old pair, makes the next write throw an IOException (a disk failure), calls the real `save`, and reads
     *   the pair back.
     * TA2: A failed save never leaves a half-written or replaced output format: the choice the listener had before still
     *   stands on disk, and the caller (which publishes only after a save returns) never announces the lost one.
     * TA3: Second Coda P-J: with no conditional transaction and no rollback write, a write failure is an exception before
     *   any publication, and the durable value is unchanged.
     */
    @Test fun a_failed_write_throws_and_leaves_the_durable_pair_unchanged() = runTest {
        val backing = FakeStore()
        val store = WideOutputTargetStore(backing)
        val old = WideOutputTarget(48_000, 16)
        store.save(1, 2, old)
        backing.fail = true
        try {
            store.save(1, 2, WideOutputTarget(96_000, 24))
            fail("a write failure must surface")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("injected"))
        }
        backing.fail = false
        assertEquals(old, store.load(1, 2))
        assertFalse(store.load(1, 2) == WideOutputTarget(96_000, 24))
        assertEquals("one seed plus one failed attempt, no rollback write", 2, backing.transactions)
    }
}
