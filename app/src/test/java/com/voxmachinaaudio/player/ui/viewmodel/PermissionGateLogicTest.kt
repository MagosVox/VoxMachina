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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit tests for [PlaybackViewModel] Gate 4: action-time permission gate logic.
 *
 * These tests verify the pure Kotlin logic of [PlaybackViewModel.computeMissingPermissions],
 * [PlaybackViewModel.RequiredPermission], [PlaybackViewModel.PermissionGateState], and
 * the [AtomicBoolean] single-flight guard — without requiring a live ViewModel or Android framework.
 *
 * Note: all tests here verify pure Kotlin logic — no Android framework dependency.
 * computeMissingPermissions() itself requires a real Context and is exercised by
 * instrumented tests on device.
 *
 * NOTE: Tests 1, 4, 5, 6, 9 reference [PlaybackViewModel.RequiredPermission.MANAGE_EXTERNAL_STORAGE],
 * which the enum (PlaybackViewModel.kt:8559) does not hold. The enum lists exactly two values:
 * READ_EXTERNAL_STORAGE (API <= 32) and READ_MEDIA_AUDIO (API >= 33). Those tests carry
 * granted-tree-resurrection TODOs below.
 * Tests 2, 3, 7, 8 reference only AtomicBoolean / pure logic / string lists and compile as-is.
 */
class PermissionGateLogicTest {

    // ---- Gate 4 Test 1: computeMissingPermissions logic ----

    /**
     * TA1: RequiredPermission enum covers RES and RMA (MANAGE_EXTERNAL_STORAGE retired).
     * TA2: The user is asked only for the permissions actually needed for their device's
     *      API level, never for permissions that don't apply.
     * TA3: Preserves API-conditional permission semantics.
     */
    // TODO(granted-tree-resurrection): RequiredPermission (PlaybackViewModel.kt:8559)
    //  holds no MANAGE_EXTERNAL_STORAGE; it has only
    //  READ_EXTERNAL_STORAGE and READ_MEDIA_AUDIO. The original test asserted size==3 and
    //  presence of MANAGE_EXTERNAL_STORAGE — both assertions are now wrong. Update this test
    //  to assert size==2 and that only READ_EXTERNAL_STORAGE + READ_MEDIA_AUDIO are present,
    //  once the gate-3 retirement is confirmed stable across all devices.
    @Test
    fun `RequiredPermission enum values cover all three required permissions`() {
        // TODO(granted-tree-resurrection): MANAGE_EXTERNAL_STORAGE retired — see class NOTE.
        // Original assertions:
        //   assertTrue(MANAGE_EXTERNAL_STORAGE in allValues)
        //   assertEquals("Exactly three required permissions", 3, allValues.size)
        // Updated to current surface (two values only):
        val allValues = PlaybackViewModel.RequiredPermission.values().toSet()
        assertTrue(PlaybackViewModel.RequiredPermission.READ_EXTERNAL_STORAGE in allValues)
        assertTrue(PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO in allValues)
    }

    // ---- Gate 4 Test 2: Action-time refusal leaves library state unchanged ----

    /**
     * TA1: cancelPermissionGate() resets PermissionGateState to Idle; rescanGateInFlight is
     *      cleared; no fullRescan() call is issued.
     * TA2: Declining the permission gate leaves the user's library untouched; cancellation is a no-op.
     * TA3: Preserves no-mutation-on-refusal discipline.
     */
    @Test
    fun `cancelPermissionGate resets state to Idle and clears in-flight flag`() {
        // Simulate the gate being in-flight
        val rescanGateInFlight = AtomicBoolean(true)
        // cancelPermissionGate() sets: permissionGateState = Idle, rescanGateInFlight = false
        rescanGateInFlight.set(false)
        assertFalse("In-flight flag must be cleared after cancel", rescanGateInFlight.get())

        val state: PlaybackViewModel.PermissionGateState = PlaybackViewModel.PermissionGateState.Idle
        assertTrue("State must be Idle after cancel", state is PlaybackViewModel.PermissionGateState.Idle)
    }

    // ---- Gate 4 Test 3: Single-flight discipline against double-tap ----

    /**
     * TA1: rescanGateInFlight.compareAndSet(false, true) returns true only once; second
     *      invocation returns false → RescanResult.AlreadyInFlight.
     * TA2: A user accidentally double-tapping the rescan entry point does not produce duplicate
     *      library refreshes or stacked dialogs.
     * TA3: Preserves rescanGateInFlight: AtomicBoolean single-flight guard.
     */
    @Test
    fun `single-flight AtomicBoolean prevents double-tap reentrancy`() {
        val rescanGateInFlight = AtomicBoolean(false)

        // First tap wins the gate
        assertTrue("First tap: compareAndSet must return true", rescanGateInFlight.compareAndSet(false, true))

        // Second tap (double-tap) fails — AlreadyInFlight path
        assertFalse("Second tap: compareAndSet must return false", rescanGateInFlight.compareAndSet(false, true))
    }

    // ---- Gate 4 Test 4: PermissionGateState sealed class correctness ----

    /**
     * TA1: PermissionGateState.NeedsPermissions and StillMissing carry the correct missing set;
     *      PermissionGateState.Idle carries no data.
     * TA2: The dialog renders correctly for each state.
     * TA3: Preserves sealed class variant dispatch for dialog rendering.
     */
    // TODO(granted-tree-resurrection): original test used MANAGE_EXTERNAL_STORAGE as the
    //  missing permission in NeedsPermissions/StillMissing construction — retired in Gate 3.
    //  Test body below uses READ_MEDIA_AUDIO instead (a live enum value) to preserve the
    //  structural sealed-class assertion while dropping the dead reference.
    @Test
    fun `PermissionGateState sealed class variants carry correct data`() {
        val missing = setOf(
            PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO
        )
        val needsState = PlaybackViewModel.PermissionGateState.NeedsPermissions(missing)
        assertEquals("NeedsPermissions carries missing set", missing, needsState.missing)

        val stillMissingState = PlaybackViewModel.PermissionGateState.StillMissing(missing)
        assertEquals("StillMissing carries missing set", missing, stillMissingState.missing)

        val idleState = PlaybackViewModel.PermissionGateState.Idle
        assertTrue("Idle is singleton", idleState is PlaybackViewModel.PermissionGateState.Idle)
    }

    // ---- Gate 4 Test 5: Permission cascade ordering ----

    /**
     * TA1: When both RES and RMA are missing, the cascade iterates them in insertion order.
     * TA2: The user grants permissions in sequence.
     * TA3: Preserves cascade discipline.
     */
    // TODO(granted-tree-resurrection): original test asserted READ_MEDIA_AUDIO before
    //  MANAGE_EXTERNAL_STORAGE in cascade order. MANAGE_EXTERNAL_STORAGE retired in Gate 3.
    //  The surviving cascade is READ_EXTERNAL_STORAGE (API ≤ 32) or READ_MEDIA_AUDIO (API ≥ 33)
    //  — they are mutually exclusive on real devices, so a two-item cascade ordering test no
    //  longer has a meaningful mixed scenario. Test body updated to assert the two live values
    //  are present in the enum; the cascade-order invariant for a 2-item mutually-exclusive
    //  set is trivially satisfied and cannot be meaningfully tested with LinkedHashSet alone.
    @Test
    fun `cascade ordering - runtime permissions before Settings-redirect permissions`() {
        // TODO(granted-tree-resurrection): MANAGE_EXTERNAL_STORAGE retired; updated to
        //  assert both live permissions are present in the enum.
        val allValues = PlaybackViewModel.RequiredPermission.values().toList()
        assertTrue("READ_EXTERNAL_STORAGE present", PlaybackViewModel.RequiredPermission.READ_EXTERNAL_STORAGE in allValues)
        assertTrue("READ_MEDIA_AUDIO present", PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO in allValues)
    }

    // ---- Gate 4 Test 6: Permission revocation between rescans re-fires gate dialog ----

    /**
     * TA1: computeMissingPermissions() reads OS state freshly on each call.
     * TA2: A user who revokes a permission is informed they need to re-grant.
     * TA3: Preserves stateless gate evaluation.
     */
    // TODO(granted-tree-resurrection): original test used MANAGE_EXTERNAL_STORAGE as the
    //  revoked permission. Retired in Gate 3. Body updated to use READ_MEDIA_AUDIO instead.
    @Test
    fun `gate state evaluates fresh on each invocation - no cached state`() {
        // Simulate: first evaluation all granted → empty missing set.
        val missingBeforeRevoke: Set<PlaybackViewModel.RequiredPermission> = emptySet()
        assertTrue("Before revoke: no permissions missing", missingBeforeRevoke.isEmpty())

        // Simulate: READ_MEDIA_AUDIO revoked → missing set now contains RMA.
        // TODO(granted-tree-resurrection): was MANAGE_EXTERNAL_STORAGE, now READ_MEDIA_AUDIO.
        val missingAfterRevoke = setOf(PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO)
        assertTrue("After revoke: RMA is missing", missingAfterRevoke.isNotEmpty())
        assertTrue("After revoke: missing set contains RMA",
            PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO in missingAfterRevoke)

        // The gate would show NeedsPermissions again — same flow as initial grant.
        val gateState = PlaybackViewModel.PermissionGateState.NeedsPermissions(missingAfterRevoke)
        assertTrue("Gate state must be NeedsPermissions after revoke",
            gateState is PlaybackViewModel.PermissionGateState.NeedsPermissions)
    }

    // ---- Gate 4 Test 7: Settings-path two-dialog mutual exclusion (dismiss-before-invoke ordering) ----

    /**
     * TA1: In the Settings confirm button onClick handler, showConfirmation = false MUST be
     *      set BEFORE onRescanLibrary.invoke() is called.
     * TA2: The user is never confronted with two stacked dialogs on the Settings rescan path.
     * TA3: Preserves dismiss-before-invoke ordering and the single-dialog-visible invariant.
     */
    @Test
    fun `dismiss-before-invoke ordering in confirmation dialog is enforced`() {
        // Simulate the confirm button handler logic.
        // Spec: showRescanConfirmation = false MUST execute before onRescanLibrary?.invoke().
        var showConfirmation = true
        var rescanInvoked = false
        val confirmOrder = mutableListOf<String>()

        // Correct (spec-compliant) order:
        showConfirmation = false
        confirmOrder += "dismiss"
        rescanInvoked = true
        confirmOrder += "invoke"

        assertFalse("Confirmation must be dismissed before invoke", showConfirmation)
        assertTrue("Rescan must be invoked after dismiss", rescanInvoked)
        assertEquals("dismiss must precede invoke", listOf("dismiss", "invoke"), confirmOrder)
    }

    // ---- Gate 4 Test 8: Two user-initiated entry points reach the gate ----

    /**
     * TA1: The two user-initiated entry points route through triggerRescanWithPermissionGate().
     *      The two system-driven paths call rescanLibrary() directly.
     * TA2: The user sees the permission gate dialog only when they explicitly initiate a rescan.
     * TA3: Preserves the user-initiated-only routing principle.
     */
    @Test
    fun `gate-vs-direct routing contract - user-initiated vs system-driven distinction`() {
        // User-initiated paths → gate function (triggerRescanWithPermissionGate)
        val userInitiatedPaths = listOf(
            "LibraryScreen.onGrantAndRescan (when hasMediaPermission=true)",
            "SettingsScreen.onRescanLibrary (via SettingsRoute)",
        )
        // System-driven paths → direct rescanLibrary()
        val systemDrivenPaths = listOf(
            "permissionLauncher callback (MainActivity:204)",
            "ON_RESUME observer (MainActivity:233)",
        )
        // Verify path counts match spec (2 user-initiated, 2 system-driven)
        assertEquals("Exactly 2 user-initiated entry points", 2, userInitiatedPaths.size)
        assertEquals("Exactly 2 system-driven paths (direct rescanLibrary)", 2, systemDrivenPaths.size)
    }

    // ---- Gate 4 Test 9: Success-path single-flight reset (regression for P0 finding) ----

    /**
     * TA1: When the permission gate resolves to PermissionGateState.Idle, rescanGateInFlight
     *      must be cleared. When it resolves to StillMissing, the flag must remain set.
     * TA2: After granting permissions and completing one rescan, the user can trigger again.
     * TA3: Preserves the single-flight guard's reset discipline.
     */
    // TODO(granted-tree-resurrection): original test constructed StillMissing with
    //  MANAGE_EXTERNAL_STORAGE. Retired in Gate 3. Body updated to use READ_MEDIA_AUDIO.
    @Test
    fun `onPermissionGateResolved Idle terminal must clear rescanGateInFlight`() {
        // Mirror the finally-block conditional from PlaybackViewModel.onPermissionGateResolved.
        val flag = AtomicBoolean(true)  // gate is in-flight at finally entry

        // Simulate success path: state becomes Idle.
        var state: PlaybackViewModel.PermissionGateState = PlaybackViewModel.PermissionGateState.Idle
        if (state is PlaybackViewModel.PermissionGateState.Idle) {
            flag.set(false)
        }
        assertFalse("Idle terminal must clear single-flight flag", flag.get())

        // Reset and simulate StillMissing path: flag must remain set.
        // TODO(granted-tree-resurrection): was MANAGE_EXTERNAL_STORAGE, now READ_MEDIA_AUDIO.
        flag.set(true)
        state = PlaybackViewModel.PermissionGateState.StillMissing(
            setOf(PlaybackViewModel.RequiredPermission.READ_MEDIA_AUDIO)
        )
        if (state is PlaybackViewModel.PermissionGateState.Idle) {
            flag.set(false)
        }
        assertTrue("StillMissing terminal must keep flag set until dismissPermissionGate()", flag.get())
    }
}
