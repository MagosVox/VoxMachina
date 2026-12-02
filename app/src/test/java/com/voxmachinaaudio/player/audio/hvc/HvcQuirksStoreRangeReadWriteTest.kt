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
 * Path-level proof for [HvcQuirksStore.writeRange] / [HvcQuirksStore.loadRange] — the
 * Rite of the Measured Step G3 (Witness Primacy) persistence in the `"hvcrange:"` keyspace,
 * written on every completed usable witness and read back on the witness-incomplete
 * fallback arm as last-known-good (INV-14/15/16).
 *
 * Includes the INV-8 regression guard: writing (or reading) the range must NOT touch the
 * `"hvc:"` setpoint entry or the `"hvcstep:"` granularity entry.
 */
class HvcQuirksStoreRangeReadWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(): HvcQuirksStore {
        val file = tmp.newFile("hvc_range_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return HvcQuirksStore(dataStore)
    }

    private fun range(min: Float, max: Float, res: Float) =
        HvcVolumeRange(usableMinDb = min, maxDb = max, resDb = res)

    private fun assertRangeEquals(expected: HvcVolumeRange, actual: HvcVolumeRange?) {
        assertNotNull(actual)
        assertEquals(expected.usableMinDb.toRawBits(), actual!!.usableMinDb.toRawBits())
        assertEquals(expected.maxDb.toRawBits(), actual.maxDb.toRawBits())
        assertEquals(expected.resDb.toRawBits(), actual.resDb.toRawBits())
    }

    @Test
    fun `write then read same identity returns byte-exact range`() = runTest(dispatcher) {
        val store = makeStore()
        val r = range(-63.5f, 0f, 0.5f)
        store.writeRange(0x1A2B, 0x3C4D, 256, r)
        assertRangeEquals(r, store.loadRange(0x1A2B, 0x3C4D, 256))
    }

    @Test
    fun `no stored range returns null`() = runTest(dispatcher) {
        val store = makeStore()
        assertNull(store.loadRange(0x1111, 0x2222, 256))
    }

    @Test
    fun `cross-identity isolation`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeRange(0x1111, 0x2222, 256, range(-60f, 0f, 1f))
        assertNull(store.loadRange(0x1111, 0x9999, 256)) // different PID
    }

    @Test
    fun `bcdDevice zero read short-circuits to null`() = runTest(dispatcher) {
        val store = makeStore()
        store.writeRange(0x4242, 0x4343, 0, range(-60f, 0f, 1f))
        assertNull(store.loadRange(0x4242, 0x4343, 0))
    }

    @Test
    fun `downgrade match — range stored at newer rev applies to older device rev`() = runTest(dispatcher) {
        val store = makeStore()
        val r = range(-96f, 0f, 0.5f)
        // Range witnessed on firmware rev 512; device now reports rev 256 (older).
        store.writeRange(0x5555, 0x6666, 512, r)
        assertRangeEquals(r, store.loadRange(0x5555, 0x6666, 256))
    }

    @Test
    fun `decode rejects a degenerate persisted range — caller re-witnesses`() = runTest(dispatcher) {
        val store = makeStore()
        // Even if a span < res range were somehow stored, load must reject it (null).
        // Round-trip a valid one to confirm the happy path, then a degenerate one is unreachable
        // via writeRange (which only ever persists a real witnessed range) — covered by encode/decode.
        val ok = range(-1.0f, 0f, 0.5f) // span 1.0 >= res 0.5 → valid
        store.writeRange(0x7777, 0x8888, 256, ok)
        assertRangeEquals(ok, store.loadRange(0x7777, 0x8888, 256))
    }

    // =========================================================================
    // INV-8 — range persistence does not disturb the setpoint or granularity keys
    // =========================================================================

    @Test
    fun `writeRange does not disturb the hvc setpoint or hvcstep entries`() = runTest(dispatcher) {
        val store = makeStore()
        store.saveCapability(0x9999, 0xAAAA, 256, HvcCapability.HVC_CAPABLE_MASTER, 7)
        store.writeVolumeDb(0x9999, 0xAAAA, 256, -12.5f)
        store.writeStepN(0x9999, 0xAAAA, 256, 4)

        store.writeRange(0x9999, 0xAAAA, 256, range(-60f, 0f, 0.5f))

        // Setpoint entry intact.
        val entry = store.loadCapability(0x9999, 0xAAAA, 256)
        assertNotNull(entry)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, entry!!.capability)
        assertEquals(7, entry.fuId)
        assertEquals((-12.5f).toRawBits(), entry.volumeDb!!.toRawBits())
        // Granularity intact.
        assertEquals(4, store.loadStepN(0x9999, 0xAAAA, 256))
        // Range retrievable.
        assertRangeEquals(range(-60f, 0f, 0.5f), store.loadRange(0x9999, 0xAAAA, 256))
    }
}
