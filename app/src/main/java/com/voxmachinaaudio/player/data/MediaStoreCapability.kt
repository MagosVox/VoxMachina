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

package com.voxmachinaaudio.player.data

import android.os.Build
import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * Predicate: does this [SongEntity] carry sufficient MediaStore-supplied metadata for
 * direct ingest without [MediaAnnalist] intervention?
 *
 * API-stratified:
 * [MediaStore.Audio.AudioColumns.SAMPLERATE] was unreliable on stock-AOSP prior to API 31.
 * Without stratification every standard-format row on API 29-30 would test incapable, routing
 * the entire library through the Annalist on first sync (~20 minutes on a 33k-file library).
 *
 * On API 31+ (Android 12+): capable iff durationMs > 0, sampleRate > 0, and mimeType is
 * non-blank — all three fields reliably populated by MediaStore on stock-AOSP.
 *
 * On API 29-30: capable iff durationMs > 0 and mimeType is non-blank — sampleRate excluded
 * because MediaStore returns null for it on those API levels even for standard formats.
 *
 * [bitDepth] is excluded uniformly — MediaStore's bits_per_sample column is not stable
 * enough across OEMs to gate capability on it.
 *
 * [mimeType] guard: a row with durationMs > 0 and sampleRate > 0
 * but null/blank mimeType would otherwise pass as capable, breaking filter chips and the
 * lossless classifier downstream.
 *
 * Production callers MUST forward [sdkInt] explicitly — never rely on the default — so that
 * the [LibrarySyncManager]'s injectable [sdkInt] propagates into the predicate and the API
 * 29-30 branch is exercised by tests.
 *
 * Calling [isCapable] is not a guarantee of perfect metadata; it is a capability gate that
 * prevents known-deficient rows from entering the cache with placeholder values. Annalist
 * extraction improves fidelity on incapable rows; capable rows pass through with zero
 * Annalist work (predicate-only cost, nanoseconds per row).
 */
public object MediaStoreCapability {

    /**
     * Returns true if [entity] carries sufficient MediaStore-supplied metadata to be
     * ingested without [MediaAnnalist] intervention.
     *
     * @param entity   The [SongEntity] as built from MediaStore cursor data.
     * @param apiLevel The Android API level to stratify against. Callers MUST pass
     *                 their own injectable [sdkInt] rather than relying on the default,
     *                 to ensure the API 29-30 branch is reachable under test.
     */
    public fun isCapable(
        entity: SongEntity,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): Boolean =
        if (apiLevel >= Build.VERSION_CODES.S /* API 31 */) {
            entity.durationMs > 0 &&
                entity.sampleRate != null && entity.sampleRate!! > 0 &&
                !entity.mimeType.isNullOrBlank()
        } else {
            // API 29-30: sampleRate unreliable from MediaStore on stock-AOSP;
            // durationMs + mimeType are sufficient to gate capability.
            entity.durationMs > 0 && !entity.mimeType.isNullOrBlank()
        }
}
