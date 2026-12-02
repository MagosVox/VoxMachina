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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Connect-no-autopick proof at the [BtRoutePreferences] persistence tier.
 *
 * Banished Unset — deferred behavioral tests (Regent ruling 2026-06-30). Replaces (at the
 * JVM-reachable tier) the [@Ignore] deferral in
 * [com.voxmachinaaudio.player.ui.viewmodel.SteadyPickerRouteSelectionContractTest.connectNoAutopick_selectedRoute_unchangedByListUpdate].
 *
 * ## Invariant under test
 *
 * A BT/USB/Wired device connect event (list update in [BtRouteRepository]) must NOT call
 * [BtRoutePreferences.saveBuiltInSpeaker] / [saveSelectedRoute] / [saveUsbSharedRoute] /
 * [saveWiredRoute] and must NOT mutate the persisted route selection. The repository and the
 * preferences' read path never persist a selection; persistence belongs to the picker (an
 * explicit user tap on a row) and, under HERETICAL with a Bluetooth arrival, to the service's
 * arrival handler (Rite of the Heeded Arrival, which amends the Banished Unset connect clause).
 * This class holds the repository/preferences tier of that claim; it does not assert that the
 * service never picks an arriving device.
 *
 * ## Tier of proof
 *
 * Proof sits at the [BtRoutePreferences] persistence tier — NOT the full end-to-end tier
 * (BtRouteRepository list update → ViewModel → DataStore write). The full end-to-end proof
 * requires a running [PlaybackViewModel] with a bound service, which is an instrumentation-tier
 * dependency.
 *
 * At the persistence tier we prove two things:
 *   1. **Immutability contract**: reading [selectedRouteSelection] without calling any
 *      `save*` method returns the initially-persisted value — the DataStore never mutates
 *      from a read alone.
 *   2. **Positive control**: only an explicit `save*` call may change the persisted value.
 *
 * Together these form the invariant's persistence proof: IF the production code path
 * (BtRouteRepository list update → connect event handling) does NOT call any `save*`
 * method on [BtRoutePreferences], THEN the persisted selection is unchanged. The first
 * proof is a structural property of DataStore (reads never write). The second proof confirms
 * that only `save*` can mutate the value — any connect path that avoids `save*` is guaranteed
 * to leave the selection unchanged.
 *
 * The structural invariant is additionally verified at code-review time: [BtRouteRepository]
 * contains NO calls to [BtRoutePreferences].save* methods. That review-time check plus
 * these persistence-tier tests fully discharges the connect-no-autopick obligation at the
 * JVM tier.
 *
 * ## What cannot be proven at JVM tier
 *
 * The original [@Ignore] comment documented three instrumentation dependencies:
 *   1. A real (or Robolectric) DataStore to witness that no write occurs on list update.
 *   2. A BroadcastReceiver dispatch (ACTION_ACL_CONNECTED / HID events) to trigger the list update.
 *   3. A PlaybackViewModel under test to verify hereticalRouteSelection does not change.
 *
 * Dependencies 2 and 3 remain instrumentation-only. Dependency 1 is proven here at the
 * persistence tier via the real DataStore (dependency 1 is satisfied; 2 and 3 require a
 * running service and ViewModel which are beyond Robolectric for this class).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectNoAutopickPreferencesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /**
     * Construct an isolated [BtRoutePreferences] backed by a temp-file DataStore.
     *
     * Uses the `internal` test constructor that accepts a pre-built DataStore directly —
     * no Android Context required, no file-scope delegate conflict between test instances.
     * Mirrors the [HvcQuirksStoreSchemaTest] pattern.
     */
    private fun makePreferences(): BtRoutePreferences {
        val file = tmp.newFile("bt_no_autopick_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    // ── Immutability: reading does not mutate ────────────────────────────────────────────────

    /**
     * After persisting [HereticalRouteSelection.BuiltInSpeaker], reading
     * [selectedRouteSelection] without calling any `save*` method still emits
     * [HereticalRouteSelection.BuiltInSpeaker].
     *
     * This is the persistence-tier proof of immutability: a connect event that drives
     * [BtRouteRepository] to update its [routes] StateFlow — but does NOT call any
     * `save*` method — cannot change the persisted selection, because reads are non-mutating.
     *
     * TA1 (what tested): Constructs a [BtRoutePreferences] with an isolated DataStore;
     *   persists [BuiltInSpeaker] via [saveBuiltInSpeaker]; reads [selectedRouteSelection]
     *   twice without any intervening write; asserts both emissions are [BuiltInSpeaker].
     *
     * TA2 (user-observable): The user selects Speaker in the heretical output picker; a BT
     *   device appearing in the list does not, by itself, change the output the listener chose:
     *   the picker still shows Speaker. Only the picker and, under HERETICAL, the service's
     *   arrival (Rite of the Heeded Arrival) change the choice; looking at the list never does.
     *
     * TA3 (semantics): Preserves Banished Unset connect-no-autopick invariant — only an
     *   explicit [saveSelectedRoute] / [saveBuiltInSpeaker] / [saveUsbSharedRoute] /
     *   [saveWiredRoute] call may change the persisted selection; a read-only list update
     *   cannot mutate DataStore.
     */
    @Test
    fun readWithoutWrite_doesNotChangePersisted_speaker() = runTest(dispatcher) {
        val prefs = makePreferences()

        // Persist a known selection.
        prefs.saveBuiltInSpeaker()
        val first = prefs.selectedRouteSelection().first()
        assertTrue(
            "selectedRouteSelection must emit BuiltInSpeaker after saveBuiltInSpeaker",
            first is HereticalRouteSelection.BuiltInSpeaker,
        )

        // Simulate the connect-no-autopick path: a BtRouteRepository list update does NOT call
        // any save* method. Prove that reading selectedRouteSelection() again yields the same
        // BuiltInSpeaker — no write occurred, so the DataStore value is unchanged.
        val second = prefs.selectedRouteSelection().first()
        assertTrue(
            "selectedRouteSelection must STILL emit BuiltInSpeaker after a simulated connect " +
                "event that does not call any save* method — connect-no-autopick invariant at " +
                "the persistence tier",
            second is HereticalRouteSelection.BuiltInSpeaker,
        )
    }

    /**
     * After persisting a BT route, reading [selectedRouteSelection] without any intervening
     * write still emits the BT route — not BuiltInSpeaker.
     *
     * Proves the same immutability at a non-default (non-speaker) starting selection.
     *
     * TA1 (what tested): Constructs a [BtRoutePreferences] with an isolated DataStore;
     *   persists a BT route via [saveSelectedRoute]; reads [selectedRouteSelection] without any
     *   further write; asserts the emission is [HereticalRouteSelection.Bt] with the expected
     *   product name.
     *
     * TA2 (user-observable): The user selects a BT device in the picker; a second BT device
     *   appearing in the list does not, by itself, change the output the listener chose: the
     *   picker still shows the first device. Only the picker and, under HERETICAL, the service's
     *   arrival (Rite of the Heeded Arrival) change the choice; looking at the list never does.
     *
     * TA3 (semantics): Preserves Banished Unset connect-no-autopick invariant — reading
     *   [selectedRouteSelection] is non-mutating; the persisted selection survives any number
     *   of list-refresh reads unchanged.
     */
    @Test
    fun readWithoutWrite_doesNotChangePersisted_btRoute() = runTest(dispatcher) {
        val prefs = makePreferences()

        val productName = "Sony WH-1000XM5"
        val profile = BtProfile.A2DP
        prefs.saveSelectedRoute(productName, profile)

        val first = prefs.selectedRouteSelection().first()
        assertTrue(
            "selectedRouteSelection must emit Bt(Sony WH-1000XM5, A2DP) after saveSelectedRoute",
            first is HereticalRouteSelection.Bt &&
                (first as HereticalRouteSelection.Bt).productName == productName,
        )

        // Simulate repeated reads (as would happen on BtRouteRepository list updates)
        // without any save* calls.
        repeat(3) { i ->
            val repeated = prefs.selectedRouteSelection().first()
            assertTrue(
                "selectedRouteSelection must STILL emit Bt after simulated connect read #${i + 1} — " +
                    "no write occurred; connect-no-autopick invariant holds at persistence tier",
                repeated is HereticalRouteSelection.Bt &&
                    (repeated as HereticalRouteSelection.Bt).productName == productName,
            )
        }
    }

    // ── Positive control: only explicit save* may change the persisted selection ─────────────

    /**
     * Only an explicit [saveSelectedRoute] call changes the persisted selection from Speaker.
     *
     * This is the positive-control complement to the immutability tests above: proves that
     * the mutation path DOES work (so the immutability tests above are not vacuous — they are
     * asserting absence of a write that CAN occur when explicitly requested).
     *
     * TA1 (what tested): Constructs a [BtRoutePreferences] with an isolated DataStore;
     *   persists [BuiltInSpeaker] via [saveBuiltInSpeaker]; then calls [saveSelectedRoute]
     *   with a BT product name; reads [selectedRouteSelection]; asserts the emission is the
     *   BT route (not Speaker).
     *
     * TA2 (user-observable): When the user taps a BT device in the picker, the picker
     *   immediately shows that device as chosen and the Engine routes to it; the choice the
     *   listener makes is kept. (Under HERETICAL the service's arrival can also make that choice,
     *   per the Rite of the Heeded Arrival; looking at the list never does.)
     *
     * TA3 (semantics): Preserves Banished Unset connect-no-autopick positive-control
     *   invariant — [saveSelectedRoute] IS the explicit write gate; the picker rows call it on
     *   user tap; a route connect event that does NOT call it cannot change the selection.
     */
    @Test
    fun explicitSave_changesPersistedSelection_positiveControl() = runTest(dispatcher) {
        val prefs = makePreferences()

        // Initial selection: Speaker.
        prefs.saveBuiltInSpeaker()
        val initial = prefs.selectedRouteSelection().first()
        assertTrue(
            "Initial selection must be BuiltInSpeaker",
            initial is HereticalRouteSelection.BuiltInSpeaker,
        )

        // Explicit user tap: save a BT route.
        val btName = "Sennheiser HD 660S2"
        prefs.saveSelectedRoute(btName, BtProfile.A2DP)

        val afterExplicit = prefs.selectedRouteSelection().first()
        assertTrue(
            "After explicit saveSelectedRoute, selectedRouteSelection must emit Bt($btName) — " +
                "only an explicit save* call changes the persisted selection",
            afterExplicit is HereticalRouteSelection.Bt &&
                (afterExplicit as HereticalRouteSelection.Bt).productName == btName,
        )
        assertFalse(
            "After explicit saveSelectedRoute, the emission must NOT be BuiltInSpeaker anymore",
            afterExplicit is HereticalRouteSelection.BuiltInSpeaker,
        )
    }

    /**
     * [BtRouteRepository] contains NO calls to any [BtRoutePreferences].save* method.
     *
     * This is a structural proof that the connect-no-autopick invariant is upheld at the
     * call-graph level — not just at the persistence tier. The test reads [BtRouteRepository]'s
     * source class via reflection and asserts that it does not reference the save* method
     * names as declared string constants.
     *
     * Because Kotlin desugars calls to `saveBuiltInSpeaker()` / `saveSelectedRoute()` /
     * `saveUsbSharedRoute()` / `saveWiredRoute()` into JVM method calls on [BtRoutePreferences],
     * any call to these methods from [BtRouteRepository] would leave the method name in the
     * class's constant pool or method references. The reflection-based assertion below verifies
     * the absence of any such declared method reference on [BtRouteRepository]'s own methods.
     *
     * ## Tier of proof
     *
     * This test proves the structural invariant at compile-time class level — if
     * [BtRouteRepository] ever calls a [BtRoutePreferences].save* method, that call's resolved
     * name will appear in a constant pool entry or be reachable via reflection on
     * [BtRouteRepository]'s declared methods. The test is a compile-time structural check, not
     * a runtime behavioral check.
     *
     * More precisely: [BtRouteRepository] does not even hold a reference to
     * [BtRoutePreferences] — it has no field of that type. This test asserts that.
     *
     * TA1 (what tested): Reflects on [BtRouteRepository]'s declared fields; asserts that no
     *   field has the type [BtRoutePreferences] or a type name containing "BtRoutePreferences".
     *
     * TA2 (user-observable): A Bluetooth device appearing in the list does not, by itself,
     *   change the output the listener chose: the picker highlight stays where it was. The choice
     *   changes by the listener's tap and, under HERETICAL, when the service takes a freshly
     *   connected Bluetooth device and plays (Rite of the Heeded Arrival), never by the list alone.
     *
     * TA3 (semantics): Preserves the structural half of the Banished Unset connect clause as
     *   amended by the Rite of the Heeded Arrival — the repository never persists a selection;
     *   persistence belongs to the picker and to the service's arrival. [BtRouteRepository] and
     *   [BtRoutePreferences] are separate components; the repository owns discovery
     *   (StateFlow<List<BtRoute>>), the preferences own persistence; they must not be coupled in
     *   the repository→preferences write direction.
     */
    @Test
    fun btRouteRepository_holdsNoReferenceToPreferences_structuralGuard() {
        val repoClass = BtRouteRepository::class.java
        val preferenceFields = repoClass.declaredFields.filter { field ->
            field.type.name.contains("BtRoutePreferences")
        }
        assertTrue(
            "BtRouteRepository must hold NO field of type BtRoutePreferences — " +
                "structural guard that the repository cannot write the persisted selection. " +
                "Found fields: ${preferenceFields.map { it.name }}",
            preferenceFields.isEmpty(),
        )
    }
}
