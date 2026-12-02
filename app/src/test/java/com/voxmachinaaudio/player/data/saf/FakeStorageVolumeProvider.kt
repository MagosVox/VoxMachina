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
 * Test-only [StorageVolumeProvider] backed by a caller-supplied list.
 *
 * Returned list is fixed at construction time — appropriate for unit tests
 * where the set of mounted volumes is a test input, not a live OS query.
 *
 * Rite of the Ephemeral Census — Gate 3 (2026-06-06).
 */
class FakeStorageVolumeProvider(
    private val volumes: List<VolumeSnapshot> = emptyList(),
) : StorageVolumeProvider {
    override fun getStorageVolumes(): List<VolumeSnapshot> = volumes
}
