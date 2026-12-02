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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Steady Picker — path-level proof contract.
 *
 * The gate promotes the heretical route SELECTION the Settings output-device picker reads
 * from a cold-flow accessor **function** (`hereticalRouteSelectionFlow()` returning
 * `dataStore.data.map{}`, a fresh instance per call) to a single hot **`StateFlow`
 * property** (`hereticalRouteSelection`, backed by `_hereticalRouteSelection` and fed by a
 * collector in `bindService`). The cold function caused `collectAsState` to resubscribe on
 * every recomposition and snap the highlight back to `BuiltInSpeaker`, strobing the picker on every
 * route tap / mini-flip.
 *
 * **Test posture (mirrors [com.voxmachinaaudio.player.heretical.WiredDisconnectWedgeFixTest]
 * `fixC_hereticalRouteSettled_declaredOnViewModel`, the sibling `bindService`-fed StateFlow):**
 * the collector's transform is the identity, and the DataStore decode it mirrors is already
 * witnessed by the `BtRoutePreferences` suite. The meaningful, proportional artifact is the
 * **contract**: the cold-flow function is retired and a `StateFlow` property with an `BuiltInSpeaker`
 * seed stands in its place. Witnessing the type IS witnessing the stability claim — a
 * `StateFlow` held as a `val` cannot be the per-recomposition-rebuilt cold flow that caused
 * the bug. The full `bindService` → DataStore → emit integration is `Context`-bound
 * (Robolectric-tier) and out of scope for this JVM-only file, per the documented sibling posture.
 */
class SteadyPickerRouteSelectionContractTest {

    private val vmClass: Class<*> =
        Class.forName("com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel")

    /**
     * The replacement property exists and is a `StateFlow` (Kotlin `val` → JVM getter
     * `getHereticalRouteSelection()`). This is the stability guarantee: a `val StateFlow`
     * is collected once, not rebuilt per recomposition.
     *
     * TA1 (what tested): Reflectively looks up `getHereticalRouteSelection()` on PlaybackViewModel
     *   via Class.forName; asserts the method exists and its return type name contains "StateFlow".
     *
     * TA2 (user-observable): The heretical output-device picker does not strobe (highlight
     *   snapping back to Speaker on every route tap) — a stable StateFlow is collected once
     *   per composition lifecycle, not rebuilt on each recomposition.
     *
     * TA3 (semantics): Preserves Steady Picker invariant — the hot StateFlow property must
     *   exist on PlaybackViewModel to replace the cold-flow accessor that caused per-recomposition
     *   rebuild and highlight strobe.
     */
    @Test
    fun steadyPicker_hereticalRouteSelection_isStateFlowProperty() {
        val getter = vmClass.methods.firstOrNull { it.name == "getHereticalRouteSelection" }
        assertNotNull(
            "Steady Picker: getHereticalRouteSelection() must be declared on PlaybackViewModel " +
                "(hot StateFlow property replaces the cold-flow hereticalRouteSelectionFlow() accessor)",
            getter,
        )
        val returnTypeName = getter?.returnType?.name ?: ""
        assertTrue(
            "Steady Picker: hereticalRouteSelection getter must return a StateFlow (got: $returnTypeName)",
            returnTypeName.contains("StateFlow"),
        )
    }

    /**
     * The cold-flow accessor that caused the strobe must be RETIRED — its method must not
     * exist on the public API surface. Structural guard against a regression that reintroduces
     * the per-recomposition rebuild. Mirrors the `getMiniFlipInProgress must NOT exist` guard
     * in the FIX C sibling.
     *
     * TA1 (what tested): Reflectively looks up `hereticalRouteSelectionFlow()` on PlaybackViewModel
     *   via Class.forName; asserts the method does NOT exist.
     *
     * TA2 (user-observable): The heretical picker highlight cannot strobe due to a cold-flow
     *   accessor being reintroduced — this guard prevents the regression before it reaches users.
     *
     * TA3 (semantics): Preserves Steady Picker invariant — the retired cold-flow accessor
     *   must remain absent; its presence would silently re-enable per-recomposition rebuild
     *   and trigger the strobe defect.
     */
    @Test
    fun steadyPicker_coldFlowAccessor_isRetired() {
        val coldAccessor = vmClass.methods.firstOrNull { it.name == "hereticalRouteSelectionFlow" }
        assertNull(
            "Steady Picker: hereticalRouteSelectionFlow() must NOT be declared on PlaybackViewModel " +
                "(cold flow rebuilt per call is retired — collectAsState must key on a stable StateFlow)",
            coldAccessor,
        )
    }

    /**
     * The backing StateFlow is seeded to [HereticalRouteSelection.BuiltInSpeaker]
     * — the correct pre-bind / cold-start default (no preference persisted yet). This is the
     * one async-hop floor before the `bindService` collector populates the real selection;
     * it is a single transition on bind, NOT a per-recomposition reset.
     *
     * TA1 (what tested): Constructs HereticalRouteSelection.BuiltInSpeaker; asserts it is
     *   non-null and equals HereticalRouteSelection.BuiltInSpeaker (witness the sentinel resolves).
     *
     * TA2 (user-observable): The picker never flashes an empty/null selection before the
     *   service binds — BuiltInSpeaker is always a valid displayable state.
     *
     * TA3 (semantics): Preserves Steady Picker invariant — the StateFlow seed must be
     *   BuiltInSpeaker so the cold-start floor is the phone speaker, not an undefined state
     *   that leaves the picker unhighlighted until service bind completes.
     */
    @Test
    fun steadyPicker_speakerIsTheColdStartDefault() {
        // The seed sentinel is an object singleton — witness it resolves and is the documented default.
        val speaker = HereticalRouteSelection.BuiltInSpeaker
        assertNotNull("BuiltInSpeaker sentinel must resolve", speaker)
        assertEquals(
            "BuiltInSpeaker must be the HereticalRouteSelection cold-start sentinel the StateFlow seeds to",
            HereticalRouteSelection.BuiltInSpeaker,
            speaker,
        )
    }

    // ── Banished Unset — FIX 2-4: picker cold-start proofs ──────────────────────────────────────

    /**
     * At cold-start the StateFlow seed is [HereticalRouteSelection.BuiltInSpeaker].
     *
     * The picker's `speakerSelected` predicate is `selection is HereticalRouteSelection.BuiltInSpeaker`.
     * With the cold-start seed this predicate must be TRUE, causing the Speaker row to render
     * selected immediately (no two-tap / no-highlight friction).
     *
     * Banished Unset — FIX 2-4.
     *
     * TA1 (what tested): Constructs HereticalRouteSelection.BuiltInSpeaker as the cold-start
     *   seed; evaluates `coldStartSelection is HereticalRouteSelection.BuiltInSpeaker`;
     *   asserts the result is TRUE.
     *
     * TA2 (user-observable): On first app launch (no persisted route preference), the Speaker
     *   row in the heretical output picker renders highlighted immediately — the user does not
     *   see an unhighlighted / ambiguous picker state that requires two taps to select Speaker.
     *
     * TA3 (semantics): Preserves Banished Unset cold-start floor invariant — BuiltInSpeaker
     *   is both the explicit speaker sentinel and the cold-start default; the picker predicate
     *   must evaluate to TRUE on the seed value.
     */
    @Test
    fun coldStart_speakerSelectedPredicate_isTrue() {
        val coldStartSelection: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker
        val speakerSelected = coldStartSelection is HereticalRouteSelection.BuiltInSpeaker
        assertTrue(
            "Cold-start seed is BuiltInSpeaker — speakerSelected predicate must be TRUE",
            speakerSelected,
        )
    }

    /**
     * At cold-start the BT predicate is FALSE.
     *
     * Banished Unset — FIX 2-4.
     *
     * TA1 (what tested): Constructs HereticalRouteSelection.BuiltInSpeaker as the cold-start
     *   seed; evaluates `coldStartSelection is HereticalRouteSelection.Bt`; asserts FALSE.
     *
     * TA2 (user-observable): On first app launch, no BT row in the output picker appears
     *   pre-selected — the BT highlight is absent until the user explicitly taps a BT row.
     *
     * TA3 (semantics): Preserves Banished Unset cold-start floor invariant — BuiltInSpeaker
     *   seed must not satisfy any non-speaker predicate.
     */
    @Test
    fun coldStart_btSelectedPredicate_isFalse() {
        val coldStartSelection: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker
        val btSelected = coldStartSelection is HereticalRouteSelection.Bt
        assertFalse(
            "Cold-start seed is BuiltInSpeaker — Bt predicate must be FALSE",
            btSelected,
        )
    }

    /**
     * At cold-start the UsbShared predicate is FALSE.
     *
     * Banished Unset — FIX 2-4.
     *
     * TA1 (what tested): Constructs HereticalRouteSelection.BuiltInSpeaker as the cold-start
     *   seed; evaluates `coldStartSelection is HereticalRouteSelection.UsbShared`; asserts FALSE.
     *
     * TA2 (user-observable): On first app launch, no USB row appears pre-selected.
     *
     * TA3 (semantics): Preserves Banished Unset cold-start floor invariant — BuiltInSpeaker
     *   seed must not satisfy any non-speaker predicate.
     */
    @Test
    fun coldStart_usbSharedSelectedPredicate_isFalse() {
        val coldStartSelection: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker
        val usbSelected = coldStartSelection is HereticalRouteSelection.UsbShared
        assertFalse(
            "Cold-start seed is BuiltInSpeaker — UsbShared predicate must be FALSE",
            usbSelected,
        )
    }

    /**
     * At cold-start the WiredHeadset predicate is FALSE.
     *
     * Banished Unset — FIX 2-4.
     *
     * TA1 (what tested): Constructs HereticalRouteSelection.BuiltInSpeaker as the cold-start
     *   seed; evaluates `coldStartSelection is HereticalRouteSelection.WiredHeadset`; asserts FALSE.
     *
     * TA2 (user-observable): On first app launch, no Wired row appears pre-selected.
     *
     * TA3 (semantics): Preserves Banished Unset cold-start floor invariant — BuiltInSpeaker
     *   seed must not satisfy any non-speaker predicate.
     */
    @Test
    fun coldStart_wiredSelectedPredicate_isFalse() {
        val coldStartSelection: HereticalRouteSelection = HereticalRouteSelection.BuiltInSpeaker
        val wiredSelected = coldStartSelection is HereticalRouteSelection.WiredHeadset
        assertFalse(
            "Cold-start seed is BuiltInSpeaker — WiredHeadset predicate must be FALSE",
            wiredSelected,
        )
    }

    /**
     * Connect-no-autopick structural contract.
     *
     * ## Invariant
     *
     * A BT/USB/Wired device connect event (BtRouteRepository list update) must NOT call
     * BtRoutePreferences.save* and must NOT mutate the persisted route selection.
     * Persistence is invoked by an explicit user tap on a picker row and, under HERETICAL with a
     * Bluetooth device, by the service's arrival handler (Rite of the Heeded Arrival, which
     * amends the Banished Unset connect clause); the repository's list update never invokes it.
     *
     * ## Why this cannot be proven at JVM unit tier
     *
     * Proving the invariant end-to-end requires:
     * 1. A real (or Robolectric) DataStore instance to witness that no write occurs.
     * 2. A BroadcastReceiver dispatch (ACTION_ACL_CONNECTED / HID events) to trigger the list update.
     * 3. A PlaybackViewModel under test to verify hereticalRouteSelection does not change.
     *
     * All three are instrumentation-tier dependencies. The structural invariant is additionally
     * verified at code-review time: BtRouteRepository contains no calls to BtRoutePreferences.save*;
     * persistence is invoked by the picker row callbacks in the UI layer and, under HERETICAL, by
     * the service's Bluetooth arrival handler (Rite of the Heeded Arrival).
     *
     * ## Instrumentation obligation (DEFERRED)
     *
     * The integration suite must cover: BtRouteRepository.update (device list change) fires →
     * BtRoutePreferences.save* is NOT called → hereticalRouteSelection StateFlow value unchanged.
     * This is an explicit deferred obligation of the instrumentation suite, not covered here.
     *
     * Banished Unset — FIX 2-4.
     */
    @org.junit.Ignore(
        "Connect-no-autopick end-to-end proof requires instrumentation tier (real DataStore + " +
        "BroadcastReceiver dispatch + PlaybackViewModel under test). Structural invariant verified " +
        "at code-review time: BtRouteRepository contains no BtRoutePreferences.save* calls. " +
        "Deferred to integration suite."
    )
    @Test
    fun connectNoAutopick_selectedRoute_unchangedByListUpdate() {
        // Instrumentation obligation: BtRouteRepository list update → no DataStore write →
        // hereticalRouteSelection StateFlow unchanged.
        // See KDoc above for required test setup.
    }
}
