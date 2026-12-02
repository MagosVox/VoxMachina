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

package com.voxmachinaaudio.player.bt

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection // relocated G-B
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Unit tests for [BtRoutePreferences] focusing on:
 *
 *   I-U-1: [BtRoutePreferences.saveUsbSharedRoute] + [BtRoutePreferences.selectedRouteSelection]
 *           round-trips to [HereticalRouteSelection.UsbShared] with correct name and deviceId.
 *
 *   I-U-2: Decode PRIORITY — speaker sentinel beats USB, USB beats BT, BT beats BuiltInSpeaker.
 *           Two route states can NEVER co-decode.
 *
 *   I-U-3: Cross-state clearing — each save* method clears all other route keys so that
 *           only the saved state is visible on decode.
 *
 *   I-U-4: [BtRoutePreferences.clearSelectedRoute] writes the concrete
 *           [HereticalRouteSelection.BuiltInSpeaker] state.
 *
 * No Context / Robolectric needed: the internal [DataStore] injection seam
 * (secondary constructor [BtRoutePreferences(testStore)]) mirrors the same pattern
 * used by [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore].
 *
 * Wayward Rite — USB shared-mixer output picker.
 */
class BtRoutePreferencesUsbTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /** Build a fresh [BtRoutePreferences] backed by a temp file — no singleton collision. */
    private fun makePrefs(): BtRoutePreferences {
        val file = tmp.newFile("bt_route_${UUID.randomUUID()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = CoroutineScope(dispatcher),
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(ds)
    }

    // ---- I-U-1: USB round-trip ----

    @Test
    fun `saveUsbSharedRoute then selectedRouteSelection decodes to UsbShared with correct name and id`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            prefs.saveUsbSharedRoute(productName = "SMSL SU-1", deviceId = 42)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Should decode to UsbShared [I-U-1]",
                HereticalRouteSelection.UsbShared("SMSL SU-1", 42),
                result,
            )
        }

    @Test
    fun `saveUsbSharedRoute preserves exact productName and deviceId on round-trip`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            prefs.saveUsbSharedRoute(productName = "Topping DX3 Pro+", deviceId = 99)

            val result = prefs.selectedRouteSelection().first()
                as? HereticalRouteSelection.UsbShared
            assertEquals("productName preserved", "Topping DX3 Pro+", result?.productName)
            assertEquals("deviceId preserved", 99, result?.deviceId)
        }

    @Test
    fun `saveUsbSharedRoute with deviceId zero is valid and round-trips`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute(productName = "Unknown USB", deviceId = 0)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "deviceId=0 is a valid stored hint [I-U-1]",
                HereticalRouteSelection.UsbShared("Unknown USB", 0),
                result,
            )
        }

    // ---- I-U-2: Decode priority ----

    @Test
    fun `speaker sentinel takes priority over USB key — speaker wins`() =
        runTest(dispatcher) {
            // Manually write both via separate saves then layer speaker on top.
            val prefs = makePrefs()

            // First write USB
            prefs.saveUsbSharedRoute(productName = "AudioQuest DragonFly", deviceId = 7)
            // Then override with speaker
            prefs.saveBuiltInSpeaker()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Speaker sentinel overrides USB key — priority rule [I-U-2]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `USB wins over BT when speaker sentinel absent — USB key present, BT key also present`() =
        runTest(dispatcher) {
            // Save BT first so those keys are written, then save USB (which clears them).
            val prefs = makePrefs()
            prefs.saveSelectedRoute(productName = "AirPods Pro", profile = BtProfile.A2DP)
            // USB save must clear BT keys.
            prefs.saveUsbSharedRoute(productName = "DragonFly Cobalt", deviceId = 3)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "USB wins over BT (BT keys cleared by saveUsbSharedRoute) [I-U-2]",
                HereticalRouteSelection.UsbShared("DragonFly Cobalt", 3),
                result,
            )
        }

    @Test
    fun `BT decodes when no speaker sentinel and no USB key`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveSelectedRoute(productName = "AirPods Max", profile = BtProfile.A2DP)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "BT decoded when only BT keys present [I-U-2]",
                HereticalRouteSelection.Bt("AirPods Max", BtProfile.A2DP),
                result,
            )
        }

    @Test
    fun `BuiltInSpeaker decoded when no keys present (cold start)`() =
        runTest(dispatcher) {
            val result = makePrefs().selectedRouteSelection().first()
            assertEquals(
                "Cold start decodes to BuiltInSpeaker [I-U-2]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    // ---- I-U-3: Cross-state clearing ----

    @Test
    fun `saveUsbSharedRoute clears speaker sentinel key`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveBuiltInSpeaker()                                 // write speaker sentinel
            prefs.saveUsbSharedRoute("Chord Mojo 2", deviceId = 5)   // must clear it

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveUsbSharedRoute must clear speaker sentinel [I-U-3]",
                HereticalRouteSelection.UsbShared("Chord Mojo 2", 5),
                result,
            )
        }

    @Test
    fun `saveUsbSharedRoute clears BT name and profile keys`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveSelectedRoute("Sony WH-1000XM5", BtProfile.A2DP)
            prefs.saveUsbSharedRoute("iFi hip-dac 3", deviceId = 8)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveUsbSharedRoute must clear BT keys [I-U-3]",
                HereticalRouteSelection.UsbShared("iFi hip-dac 3", 8),
                result,
            )
        }

    @Test
    fun `saveBuiltInSpeaker clears USB keys`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("Qudelix-5K", deviceId = 11)
            prefs.saveBuiltInSpeaker()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveBuiltInSpeaker must clear USB keys [I-U-3]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `saveSelectedRoute(BT) clears USB keys`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("AudioEngine D1", deviceId = 2)
            prefs.saveSelectedRoute("Jabra Evolve2", BtProfile.LE_HEADSET)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveSelectedRoute must clear USB keys [I-U-3]",
                HereticalRouteSelection.Bt("Jabra Evolve2", BtProfile.LE_HEADSET),
                result,
            )
        }

    @Test
    fun `saveSelectedRoute(BT) clears speaker sentinel`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveBuiltInSpeaker()
            prefs.saveSelectedRoute("Anker Q45", BtProfile.A2DP)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveSelectedRoute must clear speaker sentinel [I-U-3]",
                HereticalRouteSelection.Bt("Anker Q45", BtProfile.A2DP),
                result,
            )
        }

    // ---- I-U-4: clearSelectedRoute writes BuiltInSpeaker ----

    @Test
    fun `clearSelectedRoute after USB save decodes to BuiltInSpeaker`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("FiiO BTR7", deviceId = 77)
            prefs.clearSelectedRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "clearSelectedRoute → BuiltInSpeaker (concrete speaker state) [I-U-4]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `clearSelectedRoute after speaker save decodes to BuiltInSpeaker`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveBuiltInSpeaker()
            prefs.clearSelectedRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "clearSelectedRoute after speaker → BuiltInSpeaker [I-U-4]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `clearSelectedRoute after BT save decodes to BuiltInSpeaker`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveSelectedRoute("Bose QC45", BtProfile.A2DP)
            prefs.clearSelectedRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "clearSelectedRoute after BT → BuiltInSpeaker [I-U-4]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `two successive saveUsbSharedRoute calls produce last value (no stale name from first)`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("Device A", deviceId = 1)
            prefs.saveUsbSharedRoute("Device B", deviceId = 2)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Second USB save overwrites first [I-U-3, last-write-wins]",
                HereticalRouteSelection.UsbShared("Device B", 2),
                result,
            )
        }
}
