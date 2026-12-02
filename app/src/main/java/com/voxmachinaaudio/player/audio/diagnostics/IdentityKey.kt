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

package com.voxmachinaaudio.player.audio.diagnostics

import java.text.Normalizer
import java.util.Locale

/**
 * Derives the stable identity key for a [DeviceDiagnostics] instance.
 *
 * Single source of truth used by both the glyph-visibility predicate in
 * [com.voxmachinaaudio.player.ui.screens.SettingsScreen] and the
 * commit sequence in `WitnessViewModel.commitWitness`.
 *
 * **Key form:**
 * - If `device.vendorId != 0 && device.productId != 0`:
 *   `"vid:%04X|pid:%04X"` formatted with [Locale.ROOT] (e.g. `"vid:2972|pid:0047"`).
 * - Otherwise: `normalize(device.deviceName)`.
 *
 * **Normalize algorithm** (must match TypeScript `normalize()` in `functions/witness.ts`):
 * 1. NFC normalization.
 * 2. Trim leading/trailing whitespace.
 * 3. Lowercase with [Locale.ROOT].
 * 4. Replace every run of ASCII whitespace characters `[ \t\n\r]+` with a single space.
 *
 */
public object IdentityKey {

    /**
     * Returns the identity key for [device].
     *
     * Uses VID+PID hex form when both are non-zero; otherwise normalizes the
     * device name. Callers must not guard against null — [DeviceDiagnostics.vendorId]
     * and [DeviceDiagnostics.productId] are non-nullable `Int` (zero means absent).
     */
    public fun of(device: DeviceDiagnostics): String {
        return if (device.vendorId != 0 && device.productId != 0) {
            String.format(Locale.ROOT, "vid:%04X|pid:%04X", device.vendorId, device.productId)
        } else {
            normalize(device.deviceName)
        }
    }

    /**
     * Normalizes a raw device name string to a stable key segment.
     *
     * Algorithm: NFC → trim → lowercase(Locale.ROOT) → collapse ASCII whitespace.
     * Matches the TypeScript `normalize()` in `functions/witness.ts` character-for-character.
     */
    internal fun normalize(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val trimmed = nfc.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower.replace(Regex("[ \t\n\r]+"), " ")
    }
}
