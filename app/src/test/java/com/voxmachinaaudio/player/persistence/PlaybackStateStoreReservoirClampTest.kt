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

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the True Reservoir, D3/I5: the Reservoir Depth store clamps to 0..[PlaybackStateStore.MAX_RESERVOIR_SIZE_MB]
 * on read (a value stored by an older build, up to 100, reads as 50) and on write. A real DataStore under
 * Robolectric (the harness of [PlaybackStateStoreChosenMeasureTest]); a stale value is planted into the very
 * DataStore the store reads, by reflection on its file-private `Context.dataStore` accessor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreReservoirClampTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    @Suppress("UNCHECKED_CAST")
    private fun rawStore(): DataStore<Preferences> {
        val clazz = Class.forName("com.voxmachinaaudio.player.persistence.PlaybackStateStoreKt")
        val m = clazz.declaredMethods.first {
            DataStore::class.java.isAssignableFrom(it.returnType) &&
                it.parameterTypes.contentEquals(arrayOf<Class<*>>(Context::class.java))
        }
        m.isAccessible = true
        return m.invoke(null, RuntimeEnvironment.getApplication()) as DataStore<Preferences>
    }

    private val key = intPreferencesKey("reservoir_size_mb")

    // TA1 (what tested): a stored reservoir size of 100, 80, 55 and 51 (written by a build whose slider ran
    //   0-100) reads as 50 through the store's flow; 50, 30 and 5 read as themselves; an absent key reads 0 (the
    //   budget default). The bound is PlaybackStateStore.MAX_RESERVOIR_SIZE_MB, asserted equal to 50 (hand literal).
    // TA2 (user-observable): a listener who had set 55-100 MB under the old slider finds the Annex slider and the
    //   engine at 50 MB, never a label such as "80 MB" and never a ring above the 50 MB cap.
    // TA3: Rite of the True Reservoir I5 (a stored value above 50 reads as 50 everywhere it is read; no migration,
    //   clamp on read, as HvcStepGranularity does).
    // Fails if: the flow stops clamping, or the clamp bound is not 50.
    @Test
    fun `a stored value above the bound reads as the bound`() = runBlocking {
        assertEquals(50, PlaybackStateStore.MAX_RESERVOIR_SIZE_MB)
        assertEquals("absent key", 0, newStore().reservoirSizeMb.first())
        val raw = rawStore()
        for ((stored, read) in listOf(100 to 50, 80 to 50, 55 to 50, 51 to 50, 50 to 50, 30 to 30, 5 to 5)) {
            raw.edit { it[key] = stored }
            assertEquals("stored $stored", read, newStore().reservoirSizeMb.first())
        }
    }

    // TA1 (what tested): setReservoirSizeMb(100) stores 50 (read back from the raw DataStore, not through the
    //   store's own read clamp); setReservoirSizeMb(30) stores 30; setReservoirSizeMb(-4) stores 0.
    // TA2 (user-observable): the slider can never persist a value the engine would have to bound again.
    // TA3: Rite of the True Reservoir I5 (clamp on write to the same bound as on read).
    // Fails if: the write clamp is removed or uses the old 100 bound.
    @Test
    fun `the write clamps to the bound`() = runBlocking {
        val store = newStore()
        val raw = rawStore()
        store.setReservoirSizeMb(100)
        assertEquals(50, raw.data.first()[key])
        store.setReservoirSizeMb(30)
        assertEquals(30, raw.data.first()[key])
        store.setReservoirSizeMb(-4)
        assertEquals(0, raw.data.first()[key])
    }
}
