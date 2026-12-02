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
 * Law XIV path-level proof for the §G3 Rite of the Even Sink `bcdDevice == 0` short-circuit
 * (I-NO-WILDCARD-VERDICT).
 *
 * `0x0000` is a legitimate vendor-shipped `bcdDevice`. The downgrade-only filter
 * `storedRev >= bcdDevice` becomes `storedRev >= 0` — true for every stored revision — so a
 * pre-G3 `bcdDevice == 0` lookup matched ALL entries and `minByOrNull` adopted the oldest
 * verdict; two different-silicon units both reporting `0` would collide on one key. G3 makes
 * `loadCapability(bcdDevice = 0)` return null so the caller re-classifies on the device's own
 * descriptors. The carry-forward (downgrade-only) path for `bcdDevice > 0` is unaffected.
 */
class HvcQuirksStoreBcdZeroWildcardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(): HvcQuirksStore {
        val file = tmp.newFile("hvc_bcd0_${UUID.randomUUID()}.preferences_pb")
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
    fun `bcdDevice 0 lookup returns null when entries exist at other revisions`() =
        runTest(dispatcher) {
            val store = makeStore()
            val vid = 0xC0DE; val pid = 0xD0D0
            // A verdict classified on a real, non-zero firmware revision.
            store.saveCapability(vid, pid, bcdDevice = 768, HvcCapability.HVC_DEGENERATE, fuId = 3)

            // A different-silicon unit of the same VID:PID legitimately reporting bcdDevice=0
            // must NOT inherit the rev-768 verdict by wildcard collision — it re-classifies.
            val loaded = store.loadCapability(vid, pid, bcdDevice = 0)
            assertNull("bcdDevice=0 must not adopt another revision's verdict", loaded)
        }

    @Test
    fun `bcdDevice 0 lookup returns null even when an exact rev-0 entry exists`() =
        runTest(dispatcher) {
            val store = makeStore()
            val vid = 0xC0DE; val pid = 0xD0D0
            // Even an exact rev-0 entry is untrustworthy: two different-silicon units both
            // reporting 0 share the "hvc:VID:PID:0" key. Conservative: re-classify.
            store.saveCapability(vid, pid, bcdDevice = 0, HvcCapability.HVC_CAPABLE_MASTER, fuId = 5)

            val loaded = store.loadCapability(vid, pid, bcdDevice = 0)
            assertNull("bcdDevice=0 must re-classify, not trust the ambiguous rev-0 key", loaded)
        }

    @Test
    fun `bcdDevice greater than 0 carry-forward path is unaffected`() = runTest(dispatcher) {
        val store = makeStore()
        val vid = 0xC0DE; val pid = 0xD0D0
        // Exact-revision match still works.
        store.saveCapability(vid, pid, bcdDevice = 512, HvcCapability.HVC_CAPABLE_PER_CHANNEL, fuId = 7)
        val exact = store.loadCapability(vid, pid, bcdDevice = 512)
        assertNotNull("exact-revision match must still resolve for bcdDevice>0", exact)
        assertEquals(HvcCapability.HVC_CAPABLE_PER_CHANNEL, exact!!.capability)
        assertEquals(7, exact.fuId)

        // Downgrade-only match still works: a verdict stored on a newer firmware (768)
        // applies to a device currently reporting an older-or-equal revision (512).
        val store2 = makeStore()
        store2.saveCapability(vid, pid, bcdDevice = 768, HvcCapability.HVC_CAPABLE_MASTER, fuId = 9)
        val downgrade = store2.loadCapability(vid, pid, bcdDevice = 512)
        assertNotNull("downgrade-only match must still resolve for bcdDevice>0", downgrade)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, downgrade!!.capability)
        assertEquals(9, downgrade.fuId)
    }
}
