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

import android.content.Context
import android.os.storage.StorageManager

/**
 * Production [StorageVolumeProvider] backed by [StorageManager.getStorageVolumes].
 *
 * This class is the **sole** production call site for
 * [StorageManager.getStorageVolumes] in the UUID-resolution
 * path. All consumers (PlaybackViewModel, LibrarySyncManager) interact
 * only with the [StorageVolumeProvider] interface and [VolumeSnapshot] value
 * type, enabling pure JVM unit testing via [FakeStorageVolumeProvider].
 *
 * Maps each [android.os.storage.StorageVolume] to [VolumeSnapshot]:
 * - [VolumeSnapshot.uuid] — [android.os.storage.StorageVolume.uuid] (API 24+;
 *   project minSdk is 29).
 * - [VolumeSnapshot.description] — [android.os.storage.StorageVolume.getDescription]
 *   with the application context.
 * - [VolumeSnapshot.isRemovable] — [android.os.storage.StorageVolume.isRemovable].
 * - [VolumeSnapshot.state] — [android.os.storage.StorageVolume.state].
 * - [VolumeSnapshot.directory] — [android.os.storage.StorageVolume.getDirectory] path on API 30+; null on API 29.
 */
internal class AndroidStorageVolumeProvider(context: Context) : StorageVolumeProvider {

    private val context: Context = context.applicationContext

    override fun getStorageVolumes(): List<VolumeSnapshot> {
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        return sm.storageVolumes.map { vol ->
            VolumeSnapshot(
                uuid = vol.uuid,
                description = vol.getDescription(context),
                isRemovable = vol.isRemovable,
                state = vol.state,
                directory = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    vol.directory?.path
                } else {
                    null
                },
            )
        }
    }
}
