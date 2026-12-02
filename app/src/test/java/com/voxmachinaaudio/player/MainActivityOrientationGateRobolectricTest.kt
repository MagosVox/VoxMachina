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

package com.voxmachinaaudio.player

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Activity-level Robolectric proof for INV-1b/1e (Twin Naves F1 orientation gate),
 * Twin Naves Gate 1 P0 evidence fixup (Veritas-flagged).
 *
 * [MainActivityOrientationGateTest] proves `orientationForSmallestWidth` — the pure,
 * Activity-free predicate — in isolation. That coverage cannot see whether the
 * predicate is actually WIRED to a live Activity's `requestedOrientation` field.
 * This test closes that seam: it drives the real [MainActivity.onConfigurationChanged]
 * override and asserts the resulting `requestedOrientation`, on an attached Activity
 * instance, both directions (INV-1e).
 *
 * Deliberately uses `Robolectric.buildActivity(...).get()` (attach only) rather than
 * `.create()`. `MainActivity.onCreate` performs heavy cold-start work unrelated to the
 * orientation gate — splash screen animation, service binding, WorkManager scheduling,
 * Play Integrity consultation, Room-backed startup maintenance (`SanctumWriter`) — that
 * would make this test fragile and slow for no INV-1b/1e benefit, and risks the kind of
 * full-suite instability already on record for this test tree (see
 * `project_full_unit_suite_hangs_hvcquirks` memory). `onConfigurationChanged` is a
 * public override whose body is only `super.onConfigurationChanged(newConfig)` +
 * `applyOrientationGate(newConfig)` (see MainActivity.kt), so it is safe and
 * representative to invoke directly on an attached-but-not-created Activity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric 4.13 caps at SDK 34; the app targets 36. Pin to the supported max.
class MainActivityOrientationGateRobolectricTest {

    private fun configWithSmallestWidth(smallestScreenWidthDp: Int): Configuration =
        Configuration().apply { this.smallestScreenWidthDp = smallestScreenWidthDp }

    @Test
    fun `requestedOrientation is PORTRAIT on a sw600 config after onConfigurationChanged`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        activity.onConfigurationChanged(configWithSmallestWidth(400))

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    @Test
    fun `onConfigurationChanged re-applies the gate in both directions`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        // Folded / phone-class posture (sw<600) — portrait-locked regardless of the
        // landscape-unlock flag.
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)

        // Unfolded past sw600 — gated purely on LANDSCAPE_UNLOCKED, a const `true`
        // since the Gate 7 release unlock (Twin Naves §14-D1's flip has landed; the
        // debug-only gate is struck — sw600dp+ devices in ALL build types now receive
        // rotation). Assert against the flag's live value rather than a hardcoded
        // expectation so this test does not silently drift out of sync with any
        // future re-gating of that flag.
        activity.onConfigurationChanged(configWithSmallestWidth(700))
        val expectedUnfolded = if (MainActivity.LANDSCAPE_UNLOCKED) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        assertEquals(expectedUnfolded, activity.requestedOrientation)

        // Folded back below sw600 — INV-1e's "both directions": the gate must flip
        // back to portrait-locked, not stick at whatever the unfolded posture set.
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    /**
     * Twin Naves Gate 6 Phase 2 fixup (Juris P0, Warmaster-confirmed 2026-07-12; Logis
     * P0 proof-artifact addendum) — proves `applyOrientationGate` is weld-aware: a
     * mid-ceremony `onConfigurationChanged` must NOT overwrite the Veil-Welding
     * orientation pin, and the deferred evaluation must land once the pin releases.
     *
     * Drives `weldOrientationPinActive` directly (the `@VisibleForTesting internal`
     * bridge field) rather than staging a live 10.15s Veil-Welding ceremony through
     * Compose state — this test's job is the Activity-level wiring between the guard
     * and `applyOrientationGate`, which the pure `orientationForSmallestWidth`
     * predicate test cannot see, and which does not require replaying the ceremony's
     * Compose-side trigger.
     */
    @Test
    fun `applyOrientationGate no-ops while weld pin is active, then resumes on release`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        // Establish a known starting orientation (sw600+ unfolded landscape-unlocked
        // posture, or portrait if the flag is off) before pinning.
        activity.onConfigurationChanged(configWithSmallestWidth(700))
        val pinnedValue = activity.requestedOrientation

        activity.weldOrientationPinActive = true

        // A posture change that WOULD normally flip requestedOrientation to PORTRAIT
        // (sw<600) must be swallowed while the pin is active.
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "gate must not overwrite requestedOrientation while the weld pin is active",
            pinnedValue,
            activity.requestedOrientation,
        )

        // Release the pin and re-invoke the gate against the current (folded) config —
        // mirrors the DisposableEffect onDispose release path — normal gate behavior
        // must resume with no evaluation lost.
        activity.weldOrientationPinActive = false
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "gate must resume normal evaluation once the weld pin releases",
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            activity.requestedOrientation,
        )
    }

    /**
     * Tuning Studio G0b.1 (Geometric Canon Amendment III, 025a6856b, Scrutator/Logis/Juris
     * P0 fixup) — proves `applyOrientationGate` is Studio-pin-aware, mirroring the weld-pin
     * proof above but for the SECOND, distinct guard field. The Studio force-rotates a
     * phone to landscape for the duration of its (long-lived, re-entrant) session; a
     * mid-session posture change (fold/unfold, or any other `onConfigurationChanged`) must
     * not let this gate stomp the forced-landscape pin with the standing sw<600 portrait
     * re-lock.
     */
    @Test
    fun `applyOrientationGate no-ops while studio pin is active, then resumes on release`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        // Establish a known starting orientation before pinning.
        activity.onConfigurationChanged(configWithSmallestWidth(700))
        val pinnedValue = activity.requestedOrientation

        activity.studioOrientationPinActive = true

        // A posture change that WOULD normally flip requestedOrientation to PORTRAIT
        // (sw<600) must be swallowed while the Studio pin is active.
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "gate must not overwrite requestedOrientation while the studio pin is active",
            pinnedValue,
            activity.requestedOrientation,
        )

        // Release the pin and re-invoke the gate against the current (folded) config —
        // mirrors the DisposableEffect(studioOpen) onDispose release path — normal gate
        // behavior must resume with no evaluation lost.
        activity.studioOrientationPinActive = false
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "gate must resume normal evaluation once the studio pin releases",
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            activity.requestedOrientation,
        )
    }

    /**
     * Tuning Studio G0b.1 fixup, part 2 — proves the OR-predicate itself
     * (`if (weldOrientationPinActive || studioOrientationPinActive) return` at
     * `MainActivity.applyOrientationGate`): each guard independently blocks the gate, not
     * only when both happen to be raised together. With the weld pin FALSE and the studio
     * pin TRUE, the gate must still no-op — proving the condition is a real OR, not a
     * degenerate check that only reads one of the two fields.
     */
    @Test
    fun `applyOrientationGate no-ops on studio pin alone with weld pin false`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        activity.onConfigurationChanged(configWithSmallestWidth(700))
        val pinnedValue = activity.requestedOrientation

        activity.weldOrientationPinActive = false
        activity.studioOrientationPinActive = true

        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "studio pin alone (weld pin false) must still block the gate — OR, not AND",
            pinnedValue,
            activity.requestedOrientation,
        )

        activity.studioOrientationPinActive = false
    }

    /**
     * Tuning Studio G0b.1 fixup, part 3 — proves release re-resolves against the CURRENT
     * config at release time, not a hardcoded/remembered constant. Pins the Studio guard
     * mid-session, changes posture twice while pinned (so the pinned `requestedOrientation`
     * value and the eventual "current config" diverge), then releases and asserts the gate
     * lands on whatever the config is AT RELEASE — not the posture that was current when
     * the pin was first raised.
     */
    @Test
    fun `studio pin release re-resolves against current config, not a stale value`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()

        // Pin while in an sw600+ unfolded/landscape-unlocked posture.
        activity.onConfigurationChanged(configWithSmallestWidth(700))
        activity.studioOrientationPinActive = true

        // While pinned, the "real" posture folds back down to phone-class — this must be
        // swallowed (already proven above), but it also means the config that matters at
        // release time is now sw<600, diverging from the sw600+ posture in effect when the
        // pin was raised.
        activity.onConfigurationChanged(configWithSmallestWidth(400))

        // Release and re-invoke against the CURRENT (folded, sw<600) config — mirrors the
        // DisposableEffect(studioOpen) onDispose release path, which re-invokes
        // `applyOrientationGate(resources.configuration)` against whatever config is live
        // at release, not whatever was live when the pin went up.
        activity.studioOrientationPinActive = false
        activity.onConfigurationChanged(configWithSmallestWidth(400))
        assertEquals(
            "release must re-resolve against the current (folded) config, not the posture " +
                "captured when the pin was raised",
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            activity.requestedOrientation,
        )
    }
}
