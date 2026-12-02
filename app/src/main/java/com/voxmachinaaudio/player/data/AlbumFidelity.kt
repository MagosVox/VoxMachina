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

/**
 * Source-fidelity tier for an album's dominant track cohort.
 *
 * Ordinal ascending — **load-bearing** for tier comparison (chevron direction is
 * judged by ordinal delta; see [AlbumFidelityClassifier]). Do not reorder.
 */
enum class FidelityTier {
    LOSSY,
    STANDARD_LOSSLESS,
    HIRES_OR_DSD,
}

/**
 * Deviation marker for a non-uniform album — signals that witnessed tracks exist
 * outside the majority/floor tier, and in which direction(s).
 */
enum class FidelityChevron {
    NONE,
    UP,
    DOWN,
    BOTH,
}

/**
 * Structured, format-agnostic fidelity value — the exact cohort-representative value
 * within a tier. **No formatting lives here**; string
 * rendering is a UI concern via the documented reuse anchors
 * (`annexFormatDepthBits`/`annexFormatRateHz`, `DsdRate.fromBitRateHz`,
 * `UiFormatters.formatLabel`).
 */
sealed interface FidelityValue {
    /** Lossless PCM: bit depth + sample rate, as witnessed at ingest. */
    data class Lossless(val bitDepth: Int, val sampleRateHz: Int) : FidelityValue

    /** DSD: the witnessed bit rate in Hz (e.g. 2 822 400 for DSD64). */
    data class Dsd(val rateHz: Int) : FidelityValue

    /** Lossy: the source MIME type, for codec-name resolution at render time. */
    data class Lossy(val mimeType: String) : FidelityValue
}

/**
 * An album's aggregated source-fidelity stamp: the majority (or tie-floor) cohort's
 * exact [value], its [tier], and a [chevron] signaling deviation among the witnessed
 * tracks. Produced by [AlbumFidelityClassifier.aggregate]; `null` on [AlbumSummary]
 * means all-unwitnessed (no probe-clean tracks in the album).
 */
data class AlbumFidelity(
    val value: FidelityValue,
    val tier: FidelityTier,
    val chevron: FidelityChevron,
)
