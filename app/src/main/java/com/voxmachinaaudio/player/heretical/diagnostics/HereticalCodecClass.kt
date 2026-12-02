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

package com.voxmachinaaudio.player.heretical.diagnostics

// MIRRORED-AT: common/CodecClassification.kt (CodecClass enum)
// The canonical enum lives in the neutral `common` layer so data/ can consult classifyMime
// without an audio/ dependency. Foundation copy — charter.H1 forbids importing
// audio.* (machine-enforced via HereticalSegregationTest); common.* is the allowlisted shared
// surface and is NOT forbidden, but this mirror declines it anyway as a stricter-than-required
// independence choice — the heretical foundation stays a verbatim copy with zero cross-package
// coupling, not merely the minimum the seal demands.
// Copied verbatim; drift from the canonical is the cardinal sin. When CodecClassification.kt's
// CodecClass enum changes, update here.

/**
 * Classification of audio codec compression type.
 *
 * Sub-charter Law D3: enum type for classified state.
 */
enum class HereticalCodecClass {
    /** Lossless compression. FLAC, ALAC, WAV, AIFF. */
    LOSSLESS,
    /** Lossy compression. MP3, AAC, OGG, Opus. */
    LOSSY,
    /** Uncompressed PCM. WAV with PCM encoding. */
    UNCOMPRESSED,
    /** Cannot be determined for this source. */
    UNKNOWN,
}
