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

package com.voxmachinaaudio.player.ui.screens.studio

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Tuning Studio, Gate G2 — proof artifacts for the two pure
 * functions in [StudioHaptics.kt] that DON'T touch a real `Vibrator`:
 * [selectStudioHapticTier] (hardware-tier selection ladder, BINDING per
 * dispatch) and [shouldDispatchStudioHaptic] (the "haptics OFF silences
 * everything" gate). The actual acquisition ([StudioHaptics.acquire]) and
 * `VibrationEffect` dispatch ([StudioHaptics.fire]) are Android-Vibrator-only
 * and carried on-device — no JVM harness exists for them (same posture as
 * [StudioPaintGestureTest]'s own composable-gesture-owner carve-out).
 *
 * `Build.VERSION_CODES` constants are safe to reference under the plain JVM
 * unit-test `android.jar` stub (they are compile-time `int` fields, not
 * stubbed method bodies) — no Robolectric needed.
 */
class StudioHapticsTierTest {

    // ---- selectStudioHapticTier — the graceful hardware-degradation ladder ----

    @Test
    fun `selectStudioHapticTier — no vibrator hardware at all is NONE regardless of every other signal`() {
        val tier = selectStudioHapticTier(
            apiLevel = Build.VERSION_CODES.TIRAMISU,
            hasVibrator = false,
            primitivesSupported = true,
            hasAmplitudeControl = true,
        )
        assertEquals(StudioHapticTier.NONE, tier)
    }

    @Test
    fun `selectStudioHapticTier — API 31+ with primitives supported is COMPOSITION_PRIMITIVES`() {
        val tier = selectStudioHapticTier(
            apiLevel = Build.VERSION_CODES.S,
            hasVibrator = true,
            primitivesSupported = true,
            hasAmplitudeControl = true,
        )
        assertEquals(StudioHapticTier.COMPOSITION_PRIMITIVES, tier)
    }

    @Test
    fun `selectStudioHapticTier — API 31+ WITHOUT primitives degrades to AMPLITUDE_CONTROL when available`() {
        val tier = selectStudioHapticTier(
            apiLevel = Build.VERSION_CODES.S,
            hasVibrator = true,
            primitivesSupported = false,
            hasAmplitudeControl = true,
        )
        assertEquals(StudioHapticTier.AMPLITUDE_CONTROL, tier)
    }

    @Test
    fun `selectStudioHapticTier — API 26-30 with amplitude control is AMPLITUDE_CONTROL`() {
        val tier = selectStudioHapticTier(
            apiLevel = Build.VERSION_CODES.O,
            hasVibrator = true,
            primitivesSupported = false,
            hasAmplitudeControl = true,
        )
        assertEquals(StudioHapticTier.AMPLITUDE_CONTROL, tier)
    }

    @Test
    fun `selectStudioHapticTier — API below O with a vibrator but no amplitude control is BASIC`() {
        val tier = selectStudioHapticTier(
            apiLevel = 25,
            hasVibrator = true,
            primitivesSupported = false,
            hasAmplitudeControl = false,
        )
        assertEquals(StudioHapticTier.BASIC, tier)
    }

    @Test
    fun `selectStudioHapticTier — API 31+ vibrator present but neither primitives nor amplitude control is BASIC`() {
        val tier = selectStudioHapticTier(
            apiLevel = Build.VERSION_CODES.S,
            hasVibrator = true,
            primitivesSupported = false,
            hasAmplitudeControl = false,
        )
        assertEquals(StudioHapticTier.BASIC, tier)
    }

    @Test
    fun `selectStudioHapticTier — minSdk 29 device (below O) with a vibrator is BASIC, never NONE`() {
        // minSdk is 29 (AndroidManifest); the app's floor device class still
        // has SOME vibrator motor in the overwhelming case, just not
        // necessarily amplitude control or composition primitives.
        val tier = selectStudioHapticTier(
            apiLevel = 29,
            hasVibrator = true,
            primitivesSupported = false,
            hasAmplitudeControl = false,
        )
        assertEquals(StudioHapticTier.BASIC, tier)
    }

    // ---- shouldDispatchStudioHaptic — the defeatability / consent gate ----

    @Test
    fun `shouldDispatchStudioHaptic — enabled with a real tier dispatches`() {
        assertTrue(shouldDispatchStudioHaptic(enabled = true, tier = StudioHapticTier.AMPLITUDE_CONTROL))
        assertTrue(shouldDispatchStudioHaptic(enabled = true, tier = StudioHapticTier.COMPOSITION_PRIMITIVES))
        assertTrue(shouldDispatchStudioHaptic(enabled = true, tier = StudioHapticTier.BASIC))
    }

    @Test
    fun `shouldDispatchStudioHaptic — toggle OFF silences every tier, including a fully-capable device`() {
        assertFalse(shouldDispatchStudioHaptic(enabled = false, tier = StudioHapticTier.COMPOSITION_PRIMITIVES))
        assertFalse(shouldDispatchStudioHaptic(enabled = false, tier = StudioHapticTier.AMPLITUDE_CONTROL))
        assertFalse(shouldDispatchStudioHaptic(enabled = false, tier = StudioHapticTier.BASIC))
    }

    @Test
    fun `shouldDispatchStudioHaptic — NONE tier silences even when the toggle is enabled (no hardware to fire)`() {
        assertFalse(shouldDispatchStudioHaptic(enabled = true, tier = StudioHapticTier.NONE))
    }

    @Test
    fun `shouldDispatchStudioHaptic — both OFF and NONE together still silences (no double-negative surprise)`() {
        assertFalse(shouldDispatchStudioHaptic(enabled = false, tier = StudioHapticTier.NONE))
    }

    // ---- shouldFireGivenThrottle — the main-thread haptic-storm fix's coalesce gate ----

    @Test
    fun `shouldFireGivenThrottle — never fired yet (sentinel) always fires`() {
        assertTrue(shouldFireGivenThrottle(nowNanos = 0L, lastFireNanos = Long.MIN_VALUE, minIntervalMs = 24L))
        assertTrue(
            shouldFireGivenThrottle(nowNanos = Long.MAX_VALUE, lastFireNanos = Long.MIN_VALUE, minIntervalMs = 24L),
        )
    }

    @Test
    fun `shouldFireGivenThrottle — interval fully elapsed fires`() {
        val lastFire = 1_000_000_000L // 1s in nanos
        val now = lastFire + 24_000_000L // exactly 24ms later
        assertTrue(shouldFireGivenThrottle(nowNanos = now, lastFireNanos = lastFire, minIntervalMs = 24L))
    }

    @Test
    fun `shouldFireGivenThrottle — well past the interval fires`() {
        val lastFire = 1_000_000_000L
        val now = lastFire + 100_000_000L // 100ms later
        assertTrue(shouldFireGivenThrottle(nowNanos = now, lastFireNanos = lastFire, minIntervalMs = 24L))
    }

    @Test
    fun `shouldFireGivenThrottle — a fast crossing storm inside the interval is dropped`() {
        val lastFire = 1_000_000_000L
        val now = lastFire + 5_000_000L // 5ms later — well under the 24ms floor
        assertFalse(shouldFireGivenThrottle(nowNanos = now, lastFireNanos = lastFire, minIntervalMs = 24L))
    }

    @Test
    fun `shouldFireGivenThrottle — just under the interval is dropped`() {
        val lastFire = 1_000_000_000L
        val now = lastFire + 23_900_000L // 23.9ms later
        assertFalse(shouldFireGivenThrottle(nowNanos = now, lastFireNanos = lastFire, minIntervalMs = 24L))
    }
}
