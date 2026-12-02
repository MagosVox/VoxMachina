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

package com.voxmachinaaudio.player.data.sanctum

/**
 * Compile-time feature flags controlling Sanctum Anamnesium substrate behavior.
 *
 * These flags gate laurel axes and substrate writes whose prerequisites have not yet
 * shipped. Flip to `true` when the corresponding feature merges.
 */
object SanctumFeatureFlags {

    /**
     * Documentation marker: `true` when the Album Concordat has shipped.
     *
     * **This flag is not read by any runtime code.** It is a code-comment beacon
     * that marks the shipping gate for the Folder CUE laurel axis machinery.
     * Flipping it to `true` has no runtime effect until the
     * three steps listed below are completed.
     *
     * When Album Concordat merges to main, the following is required:
     * 1. Add the Folder CUE axis entry to `LaurelCatalog.allAxes`.
     * 2. Add substrate write-points in [SanctumWriter] for per-track
     *    CUE-virtual DSD-song play-event accumulation (one `sanctum_events`
     *    row per qualified CUE-virtual track on the appropriate axis).
     * 3. Wire the citation strings and threshold table.
     *
     * Only then flip this constant to `true` to signal that the axis is live.
     */
    const val ALBUM_CONCORDAT_SHIPPED: Boolean = false
}
