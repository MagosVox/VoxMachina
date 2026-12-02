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

package com.voxmachinaaudio.player.data.saf

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Smoke test for [AndroidStorageVolumeProvider] — the production wrapper around
 * [android.os.storage.StorageManager.getStorageVolumes].
 *
 * [AndroidStorageVolumeProvider] is a `final` Android framework boundary class
 * that cannot be exercised in pure JVM unit tests without Robolectric. This single
 * instrumented smoke test validates that the production wrapper instantiates
 * correctly against a real device/emulator [android.content.Context] and returns
 * a non-empty [List]<[VolumeSnapshot]> — primary emulated storage is always
 * present on any Android device.
 *
 * **Scope:** This test is deliberately narrow. Device-specific UUID values are not
 * asserted — the primary emulated volume has a null UUID by Android contract, and
 * any SD card or USB UUIDs vary per device configuration. The meaningful assertions
 * are existence (result is non-null) and cardinality (≥1 volume always present).
 *
 * **What is NOT tested here:** Specific UUID values, volume count beyond the
 * minimum, or the UUID-resolution path itself. Those are exercised exhaustively in
 * [com.voxmachinaaudio.player.data.EphemeralCensusFieldShapeTest] via
 * [FakeStorageVolumeProvider], which provides full JVM coverage of the
 * reconciliation logic independently of the production framework wrapper.
 *
 * TA1 (what tested): Instantiates [AndroidStorageVolumeProvider] using the real
 *   instrumentation [android.content.Context]; calls [AndroidStorageVolumeProvider.getStorageVolumes];
 *   asserts the returned list is non-null and contains at least one [VolumeSnapshot]
 *   (primary emulated storage is always present on any Android device or emulator).
 *
 * TA2 (user-observable): The production [StorageVolumeProvider] wrapper correctly
 *   enumerates mounted storage volumes on the real device. If this test fails,
 *   grant-time UUID resolution ([PlaybackViewModel.onLibraryRootGranted] G3) and
 *   sync-time reconciliation ([LibrarySyncManager.reconcileVolumeUuids] G4) would
 *   receive empty volume lists on the user's device, silently preventing UUID
 *   back-fill and URI refresh for all library roots.
 *
 * TA3 (semantics): Validates the production crossing point declared in
 *   [StorageVolumeProvider] KDoc — "Sole call to [android.os.storage.StorageManager.getStorageVolumes]
 *   lives in [AndroidStorageVolumeProvider]." Smoke-tests the Rite of the Ephemeral
 *   Census G5 §Test strategy invariant that the production wrapper roundtrips correctly
 *   on a real device, confirming that the seam abstraction ([StorageVolumeProvider] /
 *   [VolumeSnapshot]) faithfully represents the OS volume state. Primary emulated
 *   storage ≥1-volume assertion is the minimum device-invariant condition guaranteed
 *   by Android across all API levels (minSdk 29+).
 *
 * Rite of the Ephemeral Census — Gate 5 (2026-06-06).
 */
@RunWith(AndroidJUnit4::class)
class AndroidStorageVolumeProviderSmokeTest {

    @Test
    fun androidStorageVolumeProvider_getStorageVolumes_returns_at_least_one_snapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = AndroidStorageVolumeProvider(context)

        val volumes = provider.getStorageVolumes()

        assertNotNull(
            "AndroidStorageVolumeProvider.getStorageVolumes() must not return null",
            volumes,
        )
        assertFalse(
            "AndroidStorageVolumeProvider.getStorageVolumes() must return at least one VolumeSnapshot " +
                "(primary emulated storage is always present on any Android device or emulator)",
            volumes.isEmpty(),
        )
    }
}
