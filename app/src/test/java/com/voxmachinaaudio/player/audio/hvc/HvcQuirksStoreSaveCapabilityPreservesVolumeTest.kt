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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Regression tripwire: saveCapability must preserve any existing volumeDb at the
 * exact key. Future maintainers updating capability classification must not silently
 * drop the per-DAC remembered setpoint.
 *
 * Rite of the Remembered Sink — G1.
 */
class HvcQuirksStoreSaveCapabilityPreservesVolumeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(): HvcQuirksStore {
        val file = tmp.newFile("hvc_pres_${UUID.randomUUID()}.preferences_pb")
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
    fun `saveCapability preserves existing volumeDb at the same bcdDevice key`() =
        runTest(dispatcher) {
            val store = makeStore()
            val vid = 0xA0A1; val pid = 0xB0B1; val bcd = 768

            // Write volumeDb first (capability defaults to HVC_ABSENT)
            store.writeVolumeDb(vid, pid, bcd, -5f)

            // Then call saveCapability with a different capability + fuId at the SAME key.
            store.saveCapability(vid, pid, bcd, HvcCapability.HVC_CAPABLE_PER_CHANNEL, fuId = 9)

            val loaded = store.loadCapability(vid, pid, bcd)
            assertNotNull(loaded)
            assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, loaded!!.capability)
            assertEquals(9, loaded.fuId)
            assertEquals(
                "volumeDb must survive saveCapability rewrite",
                (-5f).toRawBits(),
                loaded.volumeDb!!.toRawBits(),
            )
        }
}
