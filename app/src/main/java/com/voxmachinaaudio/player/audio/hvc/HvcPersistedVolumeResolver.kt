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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Pure predicate that resolves the dB value to seed into [PlaybackEngine.seedHvcVolumeDb]
 * at the per-identity post-scan seam in [com.voxmachinaaudio.player.service.PlaybackService].
 *
 * - If [entry] is non-null AND its [HvcQuirkEntry.volumeDb] is non-null → return the
 *   per-DAC remembered value (v2 hit).
 * - Otherwise → return [fallback] (the legacy-global `KEY_HVC_VOLUME_DB` value). This covers v1 entries with `volumeDb=null`
 *   and the no-entry case in one branch.
 *
 * Pure object — no Android types. Called from the production seed seam AND from
 * the path-level proof test; the production predicate IS the tested predicate.
 *
 */
public object HvcPersistedVolumeResolver {

    public fun resolvePersistedHvcDb(entry: HvcQuirkEntry?, fallback: Float): Float {
        val persisted = entry?.volumeDb
        return persisted ?: fallback
    }
}
