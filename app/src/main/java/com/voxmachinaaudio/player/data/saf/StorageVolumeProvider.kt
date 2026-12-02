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

/**
 * Test-seam abstraction around [android.os.storage.StorageManager.getStorageVolumes].
 *
 * [android.os.storage.StorageVolume] is a `final` Android framework class with no
 * public constructor — it cannot be instantiated or doubled in JVM unit tests without
 * Robolectric shadows or reflection hacks. This interface introduces a Vox-owned
 * [VolumeSnapshot] value type that carries the fields consumed by grant-time UUID
 * resolution and sync-time UUID re-resolve, enabling the calling code to
 * be exercised entirely in pure JVM unit tests via [FakeStorageVolumeProvider].
 *
 * Single production call to [android.os.storage.StorageManager.getStorageVolumes] lives
 * in [AndroidStorageVolumeProvider] — the sole crossing point from framework API to
 * Vox-owned type in the UUID-resolution path. Consumers
 * (PlaybackViewModel, LibrarySyncManager) operate exclusively on
 * [VolumeSnapshot]. (Direct `.storageVolumes` property-access calls also exist in
 * [com.voxmachinaaudio.player.data.LibrarySyncManager]'s `extractVolumeRoots` and
 * `resolveVolumeNameToPath` helpers; those serve the
 * volume-root-floor witness chain.)
 *
 * DI injection sites:
 * - [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]: set via
 *   [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService] alongside
 *   other manually-injected dependencies (matches existing ViewModel DI surface; no Hilt).
 * - [com.voxmachinaaudio.player.data.LibrarySyncManager]: constructor parameter with
 *   default wiring to [AndroidStorageVolumeProvider].
 */
interface StorageVolumeProvider {
    /**
     * Returns the current list of [VolumeSnapshot]s representing mounted and
     * unmounted volumes visible to the OS at call time. Semantically equivalent
     * to [android.os.storage.StorageManager.getStorageVolumes] — the result
     * reflects the OS state at the instant of the call; it may change between
     * calls as volumes mount or unmount.
     */
    fun getStorageVolumes(): List<VolumeSnapshot>
}

/**
 * Vox-owned projection of [android.os.storage.StorageVolume] carrying only the
 * fields consumed by grant-time and sync-time UUID resolution.
 *
 * @property uuid Stable UUID string for the volume (e.g. `"1234-5678"` for SD cards
 *   and AOSP-routed USB drives). Null for the primary emulated volume (Android
 *   contract) and for some FAT32 volumes on certain OEMs.
 * @property description Human-readable volume label as returned by
 *   [android.os.storage.StorageVolume.getDescription]. May be null if the framework
 *   returns null (unlikely but defensive).
 * @property isRemovable True for SD cards and external USB drives; false for internal
 *   emulated storage.
 * @property state Volume mount state string — one of the
 *   [android.os.Environment].MEDIA_* constants (e.g. `"mounted"`, `"removed"`).
 * @property directory The volume's mount directory path (`StorageVolume.getDirectory()`, API 30+), or null when the
 *   platform does not report one (API 29) or the volume has none. Its last segment is the name `/storage/<name>`
 *   uses when the volume has no uuid or its uuid differs from the directory name.
 */
data class VolumeSnapshot(
    val uuid: String?,
    val description: String?,
    val isRemovable: Boolean,
    val state: String,
    val directory: String? = null,
)

/**
 * Empty-list fallback used as [LibrarySyncManager]'s constructor default when no
 * production wrapper can be instantiated (null-base [android.content.ContextWrapper]
 * test harnesses). Object identity is preserved across instantiations so callers can
 * reference-check if needed; the JVM allocates one instance.
 *
 * Named so it is greppable and not re-allocated per [LibrarySyncManager] construction.
 */
internal object NullStorageVolumeProvider : StorageVolumeProvider {
    override fun getStorageVolumes(): List<VolumeSnapshot> = emptyList()
}
