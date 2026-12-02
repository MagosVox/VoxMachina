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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FakeStorageVolumeProvider] behavior and [VolumeSnapshot] value semantics.
 *
 * [AndroidStorageVolumeProvider] is intentionally excluded — it wraps
 * [android.os.storage.StorageManager.getStorageVolumes], a final Android framework
 * class with no public constructor; testing it requires Robolectric shadows or a
 * real device. The seam abstraction ([StorageVolumeProvider] / [VolumeSnapshot]) is
 * the testable surface.
 *
 * TA1 (what tested): Constructs [FakeStorageVolumeProvider] with zero volumes, one
 * volume (UUID-bearing), and two volumes (mixed UUID and null-UUID). Asserts that
 * [FakeStorageVolumeProvider.getStorageVolumes] returns the exact list supplied at
 * construction for each case. Also asserts [VolumeSnapshot] equality and field access
 * for a UUID-bearing SD-card snapshot and a null-UUID primary-storage snapshot.
 *
 * TA2 (user-observable): The UUID-resolution path in
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.onLibraryRootGranted]
 * receives accurate volume information from [FakeStorageVolumeProvider] in tests,
 * ensuring that test assertions on volumeUuid reflect the actual resolution logic
 * rather than framework-inaccessible [android.os.storage.StorageVolume] state.
 *
 * TA3 (semantics): Preserves the [StorageVolumeProvider] interface contract and the
 * [VolumeSnapshot] value-type contract (data class equality, null-UUID first-class)
 * introduced by the Rite of the Ephemeral Census — Gate 3, invariants I-G3-2 and
 * I-G3-3 (UUID-null is first-class; no error on absent UUID).
 *
 * Rite of the Ephemeral Census — Gate 3 (2026-06-06).
 */
class StorageVolumeProviderTest {

    // =========================================================================
    // FakeStorageVolumeProvider — empty list
    // =========================================================================

    /**
     * TA1 (what tested): [FakeStorageVolumeProvider] constructed with the default
     *   empty list; asserts [FakeStorageVolumeProvider.getStorageVolumes] returns
     *   an empty list.
     * TA2 (user-observable): Grant-time UUID resolution with no mounted volumes
     *   yields volumeUuid = null without crashing.
     * TA3 (semantics): UUID-null first-class discipline; resolving against an
     *   empty volume list is a valid (not erroneous) outcome — I-G3-3.
     */
    @Test
    fun `FakeStorageVolumeProvider returns empty list when constructed with no volumes`() {
        val provider = FakeStorageVolumeProvider()
        assertTrue(
            "FakeStorageVolumeProvider with no volumes must return empty list",
            provider.getStorageVolumes().isEmpty(),
        )
    }

    // =========================================================================
    // FakeStorageVolumeProvider — single UUID-bearing volume
    // =========================================================================

    /**
     * TA1 (what tested): [FakeStorageVolumeProvider] constructed with one UUID-bearing
     *   [VolumeSnapshot]; asserts [FakeStorageVolumeProvider.getStorageVolumes] returns
     *   a list of size 1 whose single element equals the constructed snapshot.
     * TA2 (user-observable): Grant-time UUID resolution for an SD card produces the
     *   correct UUID in volumeUuid.
     * TA3 (semantics): [FakeStorageVolumeProvider.getStorageVolumes] returns exactly
     *   the list supplied at construction — no mutation, no filtering.
     */
    @Test
    fun `FakeStorageVolumeProvider returns single UUID-bearing snapshot`() {
        val snapshot = VolumeSnapshot(
            uuid = "1234-5678",
            description = "SD Card",
            isRemovable = true,
            state = "mounted",
        )
        val provider = FakeStorageVolumeProvider(listOf(snapshot))
        val result = provider.getStorageVolumes()
        assertEquals(1, result.size)
        assertEquals(snapshot, result[0])
        assertEquals("1234-5678", result[0].uuid)
    }

    // =========================================================================
    // FakeStorageVolumeProvider — null-UUID volume (primary emulated)
    // =========================================================================

    /**
     * TA1 (what tested): [FakeStorageVolumeProvider] constructed with one null-UUID
     *   [VolumeSnapshot]; asserts the returned snapshot has uuid = null.
     * TA2 (user-observable): Primary emulated storage grants resolve volumeUuid = null
     *   (Android contract); the app does not error on this.
     * TA3 (semantics): UUID-null is first-class per I-G3-3; null uuid in [VolumeSnapshot]
     *   is a valid value, not a missing-data indicator.
     */
    @Test
    fun `FakeStorageVolumeProvider returns null-UUID snapshot for primary emulated volume`() {
        val snapshot = VolumeSnapshot(
            uuid = null,
            description = "Internal Shared Storage",
            isRemovable = false,
            state = "mounted",
        )
        val provider = FakeStorageVolumeProvider(listOf(snapshot))
        val result = provider.getStorageVolumes()
        assertEquals(1, result.size)
        assertNull(result[0].uuid)
    }

    // =========================================================================
    // FakeStorageVolumeProvider — two volumes (mixed UUID and null-UUID)
    // =========================================================================

    /**
     * TA1 (what tested): [FakeStorageVolumeProvider] constructed with two snapshots —
     *   one null-UUID (primary) and one UUID-bearing (SD card). Asserts list size is 2,
     *   order is preserved, and both uuids match the constructed values.
     * TA2 (user-observable): UAPP-refugee profile (internal + SD card) — both mounts
     *   appear in the provider result; the UUID-resolution firstOrNull lookup finds the
     *   SD card by its UUID.
     * TA3 (semantics): [FakeStorageVolumeProvider.getStorageVolumes] preserves
     *   insertion order and returns the full list without filtering or reordering.
     */
    @Test
    fun `FakeStorageVolumeProvider returns two-volume list preserving order`() {
        val primary = VolumeSnapshot(uuid = null, description = "Internal", isRemovable = false, state = "mounted")
        val sdCard = VolumeSnapshot(uuid = "ABCD-1234", description = "SD Card", isRemovable = true, state = "mounted")
        val provider = FakeStorageVolumeProvider(listOf(primary, sdCard))
        val result = provider.getStorageVolumes()
        assertEquals(2, result.size)
        assertNull(result[0].uuid)
        assertEquals("ABCD-1234", result[1].uuid)
    }

    // =========================================================================
    // VolumeSnapshot — data class equality and null-UUID field semantics
    // =========================================================================

    /**
     * TA1 (what tested): Two [VolumeSnapshot] instances constructed with identical field
     *   values are equal (data class contract). A third instance with a different uuid
     *   is not equal to either.
     * TA2 (user-observable): VolumeSnapshot equality is used by firstOrNull UUID-matching
     *   in the resolution path; incorrect equality would silently match or miss volumes.
     * TA3 (semantics): [VolumeSnapshot] is a value type (data class); structural equality
     *   is the contract required by the Ephemeral Census UUID-resolution logic.
     */
    @Test
    fun `VolumeSnapshot data class equality holds for equal fields`() {
        val a = VolumeSnapshot(uuid = "1234-5678", description = "SD", isRemovable = true, state = "mounted")
        val b = VolumeSnapshot(uuid = "1234-5678", description = "SD", isRemovable = true, state = "mounted")
        val c = VolumeSnapshot(uuid = "9999-0000", description = "SD", isRemovable = true, state = "mounted")
        assertEquals(a, b)
        assertTrue(a != c)
    }
}
