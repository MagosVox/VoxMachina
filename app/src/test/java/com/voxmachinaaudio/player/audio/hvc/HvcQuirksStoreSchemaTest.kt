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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Law XIV path-level proof for the HvcQuirksStore v1/v2 schema serializer.
 *
 * Rite of the Remembered Sink — G1.
 */
class HvcQuirksStoreSchemaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(): HvcQuirksStore {
        val file = tmp.newFile("hvc_schema_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return HvcQuirksStore(dataStore)
    }

    // Must be suspend: the DataStore scope runs on the test dispatcher, which runBlocking cannot pump.
    private suspend fun makeStoreWithRaw(rawValue: String): HvcQuirksStore {
        val file = tmp.newFile("hvc_schema_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        val key = stringPreferencesKey("hvc:${0xABCD}:${0xEF01}:512")
        dataStore.edit { it[key] = rawValue }
        return HvcQuirksStore(dataStore)
    }

    @Test
    fun `v2 round-trip preserves capability + fuId + volumeDb byte-exact`() = runTest(dispatcher) {
        val store = makeStore()
        val vid = 0xABCD; val pid = 0xEF01; val bcd = 512
        for (db in listOf(-128f, -60f, -3.247f, 0f, 6f, 128f)) {
            store.saveCapability(vid, pid, bcd, HvcCapability.HVC_CAPABLE_MASTER, fuId = 5)
            store.writeVolumeDb(vid, pid, bcd, db)
            val loaded = store.loadCapability(vid, pid, bcd)
            assertNotNull(loaded)
            assertEquals(HvcCapability.HVC_CAPABLE_MASTER, loaded!!.capability)
            assertEquals(5, loaded.fuId)
            assertNotNull(loaded.volumeDb)
            assertEquals(db.toRawBits(), loaded.volumeDb!!.toRawBits())
        }
    }

    @Test
    fun `v1 legacy entry decodes with volumeDb null`() = runTest(dispatcher) {
        val store = makeStoreWithRaw("HVC_CAPABLE_MASTER:5")
        val loaded = store.loadCapability(0xABCD, 0xEF01, 512)
        assertNotNull(loaded)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, loaded!!.capability)
        assertEquals(5, loaded.fuId)
        assertNull(loaded.volumeDb)
    }

    @Test
    fun `v1 bare-name legacy entry decodes with fuId and volumeDb null`() = runTest(dispatcher) {
        val store = makeStoreWithRaw("HVC_CAPABLE_MASTER")
        val loaded = store.loadCapability(0xABCD, 0xEF01, 512)
        assertNotNull(loaded)
        assertEquals(HvcCapability.HVC_CAPABLE_MASTER, loaded!!.capability)
        assertNull(loaded.fuId)
        assertNull(loaded.volumeDb)
    }

    @Test
    fun `NaN on encode writes the null sentinel and decodes back to volumeDb null`() =
        runTest(dispatcher) {
            val store = makeStore()
            val vid = 0xABCD; val pid = 0xEF01; val bcd = 512
            val encoded = store.encodeV2(HvcCapability.HVC_CAPABLE_MASTER, 5, Float.NaN)
            assertTrue("NaN must encode as 'null' segment, got: $encoded", encoded.endsWith(":null"))

            store.saveCapability(vid, pid, bcd, HvcCapability.HVC_CAPABLE_MASTER, fuId = 5)
            store.writeVolumeDb(vid, pid, bcd, Float.NaN)
            val loaded = store.loadCapability(vid, pid, bcd)
            assertNotNull(loaded)
            assertNull("NaN write must round-trip to null volumeDb", loaded!!.volumeDb)
        }

    @Test
    fun `malformed v2 wrong segment count returns null without throwing`() = runTest(dispatcher) {
        val store = makeStoreWithRaw("v2:HVC_CAPABLE_MASTER:5")
        val loaded = store.loadCapability(0xABCD, 0xEF01, 512)
        assertNull(loaded)
    }

    @Test
    fun `malformed v2 non-hex volumeDb returns null without throwing`() = runTest(dispatcher) {
        val store = makeStoreWithRaw("v2:HVC_CAPABLE_MASTER:5:zznothexz")
        val loaded = store.loadCapability(0xABCD, 0xEF01, 512)
        assertNull(loaded)
    }

    @Test
    fun `NaN bit pattern present in stored v2 decodes back to null`() = runTest(dispatcher) {
        val nanHex = "%08x".format(Float.NaN.toRawBits())
        val store = makeStoreWithRaw("v2:HVC_CAPABLE_MASTER:5:$nanHex")
        val loaded = store.loadCapability(0xABCD, 0xEF01, 512)
        assertNotNull(loaded)
        assertNull("Stored NaN bit pattern must decode to null volumeDb", loaded!!.volumeDb)
    }

    @Test
    fun `encodeV2 null fuId and null volumeDb both serialize as 'null' segments`() {
        val store = makeStore()
        val encoded = store.encodeV2(HvcCapability.HVC_ABSENT, null, null)
        assertEquals("v2:HVC_ABSENT:null:null", encoded)
    }
}
