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

package com.voxmachinaaudio.player.data.extractors

/**
 * Cover-art (APIC / PICTURE / covr) witness threaded by per-extractor APIC arithmetic.
 *
 * **Contract:** the calling extractor computes the absolute file byte offset
 * itself (the extractor knows the carrying chunk's
 * base offset) and surfaces a final absolute value here. The merger does NOT re-do
 * offset arithmetic.
 *
 * **Taint flags:** the merger refuses to emit [absoluteOffset]/[size] when ANY
 * taint flag is set — RAF-seek consumers would land in a de-unsync'd in-memory buffer
 * or on a corrupted covr type indicator.
 *  - [tagLevelUnsyncApplied]: ID3v2.3 tag-level unsync applied to the chunk body.
 *  - [perFrameUnsyncOnApic]: ID3v2.4 per-frame unsync flag on the APIC frame.
 *  - [mp4CovrCorruptTypeIndicator]: MP4 `covr` `data` atom type indicator outside the
 *    {13 (JPEG), 14 (PNG), 27 (BMP)} set.
 */
data class PictureWitness(
    val absoluteOffset: Long,
    val size: Int,
    val tagLevelUnsyncApplied: Boolean = false,
    val perFrameUnsyncOnApic: Boolean = false,
    val mp4CovrCorruptTypeIndicator: Boolean = false,
) {
    /**
     * True when ANY taint flag is set — merger refuses to emit offset/size.
     *
     * **Cascade interaction.** Tainted entries are
     * skipped during the [WitnessOverlayMerger.Inputs.pictureOverlays] cascade;
     * the cascade emits the first untainted entry. When every entry is tainted
     * (or the cascade is empty), the legacy single-witness fallback applies and
     * the tainted-emit-null behavior is preserved.
     */
    val tainted: Boolean
        get() = tagLevelUnsyncApplied || perFrameUnsyncOnApic || mp4CovrCorruptTypeIndicator
}
