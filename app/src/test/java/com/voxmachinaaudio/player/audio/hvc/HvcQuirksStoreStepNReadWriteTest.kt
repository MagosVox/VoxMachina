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

package com.voxmachinaaudio.player.audio.hvc

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Path-level proof for [HvcQuirksStore.writeStepN] / [HvcQuirksStore.loadStepN] — the
 * Rite of the Measured Step G1 per-DAC granularity persistence in the `"hvcstep:"`
 * keyspace.
 *
 * Includes the INV-8 regression guard: writing (or reading) `N` must NOT touch the
 * `"hvc:"` capability/setpoint entry at the same identity.
 */
class HvcQuirksStoreStepNReadWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(): HvcQuirksStore {
        val file = tmp.newFile("hvc_step_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return HvcQuirksStore(dataStore)
    }

    @Test
    fun `write then read same identity returns N`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeStepN(0x1A2B, 0x3C4D, 256, 4)
        assertEquals(4, store.loadStepN(0x1A2B, 0x3C4D, 256))
    }

    @Test
    fun `no stored preference returns null`() = runTest(dispatcher) {
        val store = makeStore()
        assertNull(store.loadStepN(0x1111, 0x2222, 256))
    }

    @Test
    fun `cross-identity isolation — A write does not affect B read`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeStepN(0x1111, 0x2222, 256, 3)
        assertNull(store.loadStepN(0x1111, 0x9999, 256)) // different PID
        assertNull(store.loadStepN(0x1111, 0x2222, 512)) // different bcdDevice
    }

    @Test
    fun `bcdDevice zero read short-circuits to null (I-NO-WILDCARD-VERDICT)`() = runTest(dispatcher) {
        val store = makeStore()
        // A write at bcd=0 stores under its own key, but the read must NOT trust it —
        // two different-silicon units both reporting 0 would collide.
        store.writeStepN(0x4242, 0x4343, 0, 5)
        assertNull(store.loadStepN(0x4242, 0x4343, 0))
    }

    @Test
    fun `writeStepN coerces below-1 up to 1`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeStepN(0x5555, 0x6666, 256, 0)
        assertEquals(1, store.loadStepN(0x5555, 0x6666, 256))
    }

    // =========================================================================
    // INV-8 — HVC setpoint/capability memory untouched by granularity writes
    // =========================================================================

    @Test
    fun `writeStepN does not disturb the hvc setpoint entry at the same identity`() = runTest(dispatcher) {
        val store = makeStore()
        // Establish a capability + remembered setpoint (the "hvc:" v2 entry).
        store.saveCapability(0x7777, 0x8888, 256, HvcCapability.HVC_CAPABLE_MASTER, 9)
        store.writeVolumeDb(0x7777, 0x8888, 256, -12.5f)

        // Now write granularity for the SAME identity.
        store.writeStepN(0x7777, 0x8888, 256, 3)

        // The setpoint entry must be byte-identical — capability, fuId, volumeDb all intact.
        val entry = store.loadCapability(0x7777, 0x8888, 256)
        assertNotNull(entry)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, entry!!.capability)
        assertEquals(9, entry.fuId)
        assertEquals((-12.5f).toRawBits(), entry.volumeDb!!.toRawBits())

        // And N is independently retrievable.
        assertEquals(3, store.loadStepN(0x7777, 0x8888, 256))
    }

    @Test
    fun `writeVolumeDb does not disturb a stored granularity at the same identity`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeStepN(0x9999, 0xAAAA, 256, 4)
        // A later setpoint write (rocker/slider) must leave N intact.
        store.writeVolumeDb(0x9999, 0xAAAA, 256, -8.0f)
        assertEquals(4, store.loadStepN(0x9999, 0xAAAA, 256))
        assertEquals((-8.0f).toRawBits(), store.loadCapability(0x9999, 0xAAAA, 256)!!.volumeDb!!.toRawBits())
    }
}
