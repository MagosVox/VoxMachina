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
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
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
 * Unit tests for [BtRoutePreferences] focusing on the wired sentinel arm.
 *
 * Wired Petition — G1.
 *
 *   I-W-1: [BtRoutePreferences.saveWiredRoute] + [BtRoutePreferences.selectedRouteSelection]
 *           round-trips to [HereticalRouteSelection.WiredHeadset].
 *
 *   I-W-2: Decode PRIORITY — speaker beats wired, wired beats USB, wired beats BT.
 *           No two route states can co-decode.
 *
 *   I-W-3: N×N cross-state clear matrix.
 *           - [saveWiredRoute] clears speaker sentinel, BT name/profile, and USB keys.
 *           - [saveBuiltInSpeaker] clears wired sentinel.
 *           - [saveSelectedRoute] (BT) clears wired sentinel.
 *           - [saveUsbSharedRoute] clears wired sentinel.
 *           - [clearSelectedRoute] writes [HereticalRouteSelection.BuiltInSpeaker].
 *
 *   I-W-4: Cold start (no keys) → [HereticalRouteSelection.BuiltInSpeaker].
 *
 * No Context / Robolectric needed: uses the internal [DataStore] injection seam
 * (secondary constructor [BtRoutePreferences(testStore)]).
 */
class BtRoutePreferencesWiredTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /** Build a fresh [BtRoutePreferences] backed by a temp file — no singleton collision. */
    private fun makePrefs(): BtRoutePreferences {
        val file = tmp.newFile("bt_route_wired_${UUID.randomUUID()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = CoroutineScope(dispatcher),
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(ds)
    }

    // ---- I-W-1: Wired round-trip ----

    @Test
    fun `saveWiredRoute then selectedRouteSelection decodes to WiredHeadset`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            prefs.saveWiredRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Should decode to WiredHeadset [I-W-1]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    // ---- I-W-4: Cold start ----

    @Test
    fun `cold start (no keys) decodes to BuiltInSpeaker`() =
        runTest(dispatcher) {
            val result = makePrefs().selectedRouteSelection().first()
            assertEquals(
                "Cold start (no keys) must decode to BuiltInSpeaker [I-W-4]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    // ---- I-W-2: Decode priority ----

    @Test
    fun `speaker sentinel takes priority over wired sentinel — speaker wins`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            // Write wired first, then speaker on top.
            prefs.saveWiredRoute()
            prefs.saveBuiltInSpeaker() // clears wired sentinel

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Speaker beats wired — priority rule [I-W-2]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `wired sentinel beats USB key — wired wins over USB`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            // Write USB, then wired on top.
            prefs.saveUsbSharedRoute("SMSL SU-1", deviceId = 42)
            prefs.saveWiredRoute() // must clear USB keys

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Wired beats USB when wired sentinel set [I-W-2]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    @Test
    fun `wired sentinel beats BT keys — wired wins over BT`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            // Write BT, then wired on top.
            prefs.saveSelectedRoute("AirPods Pro", BtProfile.A2DP)
            prefs.saveWiredRoute() // must clear BT keys

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Wired beats BT when wired sentinel set [I-W-2]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    @Test
    fun `USB wins over BT but wired wins over USB — full priority chain`() =
        runTest(dispatcher) {
            val prefs = makePrefs()

            // Write BT → USB (clears BT) → Wired (clears USB) — wired must win.
            prefs.saveSelectedRoute("Sony WH-1000XM5", BtProfile.A2DP)
            prefs.saveUsbSharedRoute("Chord Mojo 2", deviceId = 5)
            prefs.saveWiredRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Full priority chain: Speaker > Wired > USB > BT [I-W-2]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    // ---- I-W-3: N×N cross-state clear matrix ----
    //
    // Each of the five save/clear methods must clear ALL sibling sentinel/key state.
    // A missed clear = silent wrong-route decode.

    @Test
    fun `saveWiredRoute clears speaker sentinel`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveBuiltInSpeaker()        // write speaker sentinel
            prefs.saveWiredRoute()            // must clear it

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveWiredRoute must clear speaker sentinel [I-W-3]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    @Test
    fun `saveWiredRoute clears BT name and profile keys`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveSelectedRoute("Sony WH-1000XM5", BtProfile.A2DP)
            prefs.saveWiredRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveWiredRoute must clear BT keys [I-W-3]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    @Test
    fun `saveWiredRoute clears USB product name and deviceId keys`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("Topping DX3 Pro+", deviceId = 99)
            prefs.saveWiredRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveWiredRoute must clear USB keys [I-W-3]",
                HereticalRouteSelection.WiredHeadset,
                result,
            )
        }

    @Test
    fun `saveBuiltInSpeaker clears wired sentinel`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveWiredRoute()
            prefs.saveBuiltInSpeaker()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveBuiltInSpeaker must clear wired sentinel [I-W-3]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    @Test
    fun `saveSelectedRoute(BT) clears wired sentinel`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveWiredRoute()
            prefs.saveSelectedRoute("AirPods Max", BtProfile.A2DP)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveSelectedRoute(BT) must clear wired sentinel [I-W-3]",
                HereticalRouteSelection.Bt("AirPods Max", BtProfile.A2DP),
                result,
            )
        }

    @Test
    fun `saveUsbSharedRoute clears wired sentinel`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveWiredRoute()
            prefs.saveUsbSharedRoute("AudioQuest DragonFly", deviceId = 7)

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "saveUsbSharedRoute must clear wired sentinel [I-W-3]",
                HereticalRouteSelection.UsbShared("AudioQuest DragonFly", 7),
                result,
            )
        }

    @Test
    fun `clearSelectedRoute writes BuiltInSpeaker after wired selection`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveWiredRoute()
            prefs.clearSelectedRoute()

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "clearSelectedRoute must clear wired sentinel → BuiltInSpeaker [I-W-3]",
                HereticalRouteSelection.BuiltInSpeaker,
                result,
            )
        }

    // ---- Completeness guard — wired decodes after USB+BT writes with no wired set ----

    @Test
    fun `no wired sentinel present — USB decodes as USB not Wired`() =
        runTest(dispatcher) {
            val prefs = makePrefs()
            prefs.saveUsbSharedRoute("FiiO BTR7", deviceId = 77)
            // Deliberately do NOT call saveWiredRoute.

            val result = prefs.selectedRouteSelection().first()
            assertEquals(
                "Without wired sentinel, USB key must decode to UsbShared not WiredHeadset",
                HereticalRouteSelection.UsbShared("FiiO BTR7", 77),
                result,
            )
        }
}
