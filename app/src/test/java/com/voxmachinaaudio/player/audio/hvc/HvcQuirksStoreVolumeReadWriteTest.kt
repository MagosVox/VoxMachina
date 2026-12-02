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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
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
 * Law XIV path-level proof for HvcQuirksStore.writeVolumeDb.
 *
 * Rite of the Remembered Sink — G1.
 */
class HvcQuirksStoreVolumeReadWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private data class Made(val store: HvcQuirksStore, val file: java.io.File)

    private fun makeStore(): Made {
        val file = tmp.newFile("hvc_rw_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return Made(HvcQuirksStore(dataStore), file)
    }

    @Test
    fun `write then read same identity returns same value`() = runTest(dispatcher) {
        val store = makeStore().store
        store.writeVolumeDb(0x1A2B, 0x3C4D, 256, -12.5f)
        val loaded = store.loadCapability(0x1A2B, 0x3C4D, 256)
        assertNotNull(loaded)
        assertEquals((-12.5f).toRawBits(), loaded!!.volumeDb!!.toRawBits())
        // No prior capability — fresh write defaults to HVC_ABSENT, fuId=null
        assertEquals(HvcCapability.HVC_ABSENT, loaded.capability)
        assertNull(loaded.fuId)
    }

    @Test
    fun `cross-identity isolation — A write does not affect B read`() = runTest(dispatcher) {
        val store = makeStore().store
        store.writeVolumeDb(0x1111, 0x2222, 256, -5f)
        // Different PID, same VID/bcd
        val loadedB = store.loadCapability(0x1111, 0x9999, 256)
        assertNull(loadedB)
    }

    @Test
    fun `lazy v1 to v2 upgrade on first writeVolumeDb`() = runTest(dispatcher) {
        val made = makeStore()
        // Pre-seed a v1 legacy entry directly
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { made.file.absolutePath.toPath() },
        )
        val key = stringPreferencesKey("hvc:${0x4242}:${0x4343}:256")
        dataStore.edit { it[key] = "HVC_CAPABLE_MASTER:7" }

        // Use a NEW HvcQuirksStore on the same file to verify
        val store2 = HvcQuirksStore(dataStore)
        // Pre-write: confirm v1 decodes with volumeDb null
        val before = store2.loadCapability(0x4242, 0x4343, 256)
        assertNotNull(before)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, before!!.capability)
        assertEquals(7, before.fuId)
        assertNull(before.volumeDb)

        // Write a volume — this should rewrite as v2, preserving capability + fuId.
        store2.writeVolumeDb(0x4242, 0x4343, 256, -22.5f)

        val after = store2.loadCapability(0x4242, 0x4343, 256)
        assertNotNull(after)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, after!!.capability)
        assertEquals(7, after.fuId)
        assertEquals((-22.5f).toRawBits(), after.volumeDb!!.toRawBits())
    }

    /**
     * Firmware-bump cohort: writeVolumeDb at a NEW bcdDevice for a VID:PID that
     * already has a capability entry at an OLDER bcdDevice must carry the
     * downgrade-matched capability + fuId forward rather than fabricating
     * HVC_ABSENT. Prevents indefinite capability regression on firmware updates.
     */
    @Test
    fun `writeVolumeDb at new bcdDevice carries downgrade-matched capability forward`() = runTest(dispatcher) {
        val store = makeStore().store
        // Prior firmware: scanner stores capability + fuId at bcdDevice=0x0100 (=256)
        store.saveCapability(0x5555, 0x6666, 256, HvcCapability.HVC_CAPABLE_MASTER, 9)
        // Firmware bumps to bcdDevice=0x0200 (=512). Rocker press triggers writeVolumeDb
        // at the new bcdDevice — no exact-key entry at :529 exists.
        store.writeVolumeDb(0x5555, 0x6666, 512, -8.0f)

        // Read at the new bcdDevice: capability must be carried forward, NOT HVC_ABSENT.
        val loaded = store.loadCapability(0x5555, 0x6666, 512)
        assertNotNull(loaded)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, loaded!!.capability)
        assertEquals(9, loaded.fuId)
        assertEquals((-8.0f).toRawBits(), loaded.volumeDb!!.toRawBits())
    }

    @Test
    fun `writeVolumeDb with no prior entry anywhere fabricates HVC_ABSENT`() = runTest(dispatcher) {
        val store = makeStore().store
        // First-ever interaction with this VID:PID — no prior saveCapability.
        store.writeVolumeDb(0x7777, 0x8888, 256, -15.0f)

        val loaded = store.loadCapability(0x7777, 0x8888, 256)
        assertNotNull(loaded)
        // Only when nothing exists for this VID:PID at all does HVC_ABSENT remain.
        assertEquals(HvcCapability.HVC_ABSENT, loaded!!.capability)
        assertNull(loaded.fuId)
        assertEquals((-15.0f).toRawBits(), loaded.volumeDb!!.toRawBits())
    }
}
