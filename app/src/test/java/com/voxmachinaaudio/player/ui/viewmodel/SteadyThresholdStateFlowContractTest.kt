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

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method

/**
 * Rite of the Steady Threshold G1 — structural contract test.
 *
 * Mirrors [SteadyPickerRouteSelectionContractTest]: the prior rite converted the
 * heretical route-selection + settled signals to `StateFlow` params collected
 * *inside* `OutputDevicePicker`. This rite finishes the job for:
 *
 * (a) **Session flows** — `positionMs` / `durationMs` / `isSessionActive`: now
 *     `StateFlow` params on [com.voxmachinaaudio.player.ui.screens.SettingsScreen]
 *     and collected INSIDE `DvcSection` (the extracted child composable). This confines
 *     per-tick position recomposition and the mini-flip burst to the DVC subtree only.
 *
 * (b) **Route-list flows** — `hereticalUsbRoutes` / `wiredConnected`: now `StateFlow`
 *     params on [com.voxmachinaaudio.player.ui.screens.SettingsScreen] (nullable,
 *     matching ViewModel nullability) and collected INSIDE `OutputDevicePicker`, joining
 *     the existing Steady-Picker collection block.
 *
 * **Test posture:** reflection on `PlaybackViewModel`'s getter methods witnesses that
 * the five source properties are `StateFlow` (not ad-hoc hot flows or cold flows).
 * A `StateFlow` held as a `val` is collected once per subscriber, not rebuilt per
 * recomposition. Witnessing the type IS witnessing the stability claim — exactly the
 * posture of the sibling [SteadyPickerRouteSelectionContractTest].
 *
 * The collection sites themselves (inside `DvcSection` and `OutputDevicePicker`) are
 * compile-time-enforced by the param type change: only a `StateFlow<T>` arg satisfies
 * those params, so a regression that reintroduces a scalar `.value` at `SettingsRoute`
 * would fail to compile.
 */
class SteadyThresholdStateFlowContractTest {

    private val vmClass: Class<*> =
        Class.forName("com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel")

    // ── Session flow witnesses ────────────────────────────────────────────────

    /**
     * `positionMs` is a `StateFlow<Long>` property on `PlaybackViewModel`. Passing it
     * as a `StateFlow` param (not `.collectAsState().value`) to `SettingsScreen` is the
     * structural guarantee that per-tick position emissions do not recompose `SettingsRoute`.
     */
    @Test
    fun steadyThreshold_positionMs_isStateFlowProperty() {
        assertStateFlowGetter("getPositionMs", "positionMs")
    }

    /**
     * `durationMs` is a `StateFlow<Long>` property on `PlaybackViewModel`. The pre-G1
     * code applied `takeIf { it > 0L }` at the `SettingsRoute` call site; post-G1 the
     * raw `StateFlow<Long>` is passed and the sentinel is applied inside `DvcSection`.
     */
    @Test
    fun steadyThreshold_durationMs_isStateFlowProperty() {
        assertStateFlowGetter("getDurationMs", "durationMs")
    }

    /**
     * `isSessionActive` is a `StateFlow<Boolean>` property on `PlaybackViewModel`. The
     * mini-flip cycles it false→true; collecting at `SettingsRoute` and threading the
     * bare value was a root cause of the burst recompose.
     *
     * Note: Kotlin generates the JVM accessor as `isSessionActive()` (not `getIsSessionActive()`)
     * because the property name starts with `is` — the Kotlin JavaBeans convention for
     * Boolean-typed getters. The test probes the correct JVM method name.
     */
    @Test
    fun steadyThreshold_isSessionActive_isStateFlowProperty() {
        // Kotlin `val isSessionActive` → JVM getter `isSessionActive()` (is-prefix convention),
        // NOT `getIsSessionActive()`. The return type is StateFlow, not Boolean — the is-prefix
        // affects only the name, not the type inference.
        val getter: Method? = vmClass.methods.firstOrNull { it.name == "isSessionActive" }
        assertNotNull(
            "Steady Threshold: isSessionActive() must be declared on PlaybackViewModel " +
                "(isSessionActive must be a StateFlow property so it can be passed raw to " +
                "SettingsScreen — Kotlin is-prefix convention: getter is isSessionActive(), " +
                "not getIsSessionActive())",
            getter,
        )
        val returnTypeName = getter?.returnType?.name ?: ""
        assertTrue(
            "Steady Threshold: isSessionActive() must return a StateFlow (got: $returnTypeName). " +
                "The is-prefix naming applies to the getter name; the type is still StateFlow<Boolean>.",
            returnTypeName.contains("StateFlow"),
        )
    }

    // ── Route-list flow witnesses ─────────────────────────────────────────────

    /**
     * `hereticalBtRoutes` is a nullable `StateFlow<List<BtRoute>>?` property on
     * `PlaybackViewModel`. Collecting it at `SettingsRoute` as `.value` fed the
     * mini-flip recompose storm (AudioDeviceCallback fires during the AudioTrack teardown);
     * it is now collected inside `OutputDevicePicker` as `hereticalRoutes`.
     */
    @Test
    fun steadyThreshold_hereticalBtRoutes_isStateFlowProperty() {
        assertNullableStateFlowGetter("getHereticalBtRoutes", "hereticalBtRoutes")
    }

    /**
     * `hereticalUsbRoutes` is a nullable `StateFlow<List<HereticalUsbRoute>>?` property
     * on `PlaybackViewModel`. Collecting it at `SettingsRoute` as `.value` fed the
     * mini-flip recompose storm; it is now collected inside `OutputDevicePicker`.
     */
    @Test
    fun steadyThreshold_hereticalUsbRoutes_isStateFlowProperty() {
        assertNullableStateFlowGetter("getHereticalUsbRoutes", "hereticalUsbRoutes")
    }

    /**
     * `wiredConnected` is a nullable `StateFlow<Boolean>?` property on
     * `PlaybackViewModel`. Collecting it at `SettingsRoute` contributed to the
     * AudioDeviceCallback-driven mini-flip churn; it is now collected inside
     * `OutputDevicePicker`.
     */
    @Test
    fun steadyThreshold_wiredConnected_isStateFlowProperty() {
        assertNullableStateFlowGetter("getWiredConnected", "wiredConnected")
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun assertStateFlowGetter(getterName: String, propName: String) {
        val getter: Method? = vmClass.methods.firstOrNull { it.name == getterName }
        assertNotNull(
            "Steady Threshold: $getterName() must be declared on PlaybackViewModel " +
                "($propName must be a StateFlow property so it can be passed raw to SettingsScreen)",
            getter,
        )
        val returnTypeName = getter?.returnType?.name ?: ""
        assertTrue(
            "Steady Threshold: $getterName() must return a StateFlow (got: $returnTypeName)",
            returnTypeName.contains("StateFlow"),
        )
    }

    private fun assertNullableStateFlowGetter(getterName: String, propName: String) {
        // Nullable properties (`val foo: StateFlow<T>?`) may be declared as a nullable
        // getter returning StateFlow or as a Kotlin property with null type — the JVM
        // getter still returns the concrete StateFlow type when non-null. The meaningful
        // structural guard is that the getter EXISTS on the public API surface (not buried
        // in a local val that can be rebuilt per call) and its return type is StateFlow.
        val getter: Method? = vmClass.methods.firstOrNull { it.name == getterName }
        assertNotNull(
            "Steady Threshold: $getterName() must be declared on PlaybackViewModel " +
                "($propName must be a StateFlow property, nullable outer, so it can be " +
                "passed raw to SettingsScreen — not a per-call cold-flow accessor)",
            getter,
        )
        val returnTypeName = getter?.returnType?.name ?: ""
        assertTrue(
            "Steady Threshold: $getterName() must return a StateFlow (got: $returnTypeName). " +
                "A nullable StateFlow<T>? declared as a Kotlin val still has a getter returning " +
                "StateFlow when non-null; the type check covers the non-null path.",
            returnTypeName.contains("StateFlow"),
        )
    }
}
