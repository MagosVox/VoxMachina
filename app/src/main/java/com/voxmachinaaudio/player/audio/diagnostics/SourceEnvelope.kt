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

/**
 * On-disk container envelope — the outer wrapper, distinct from codec (the inner stream)
 * and from [DecoderPath] (the consuming path).
 *
 *
 * **Mixed-provenance witness chains:**
 *  - **Non-DSD:** scan-time persistence via `SourceFidelityProbe` →
 *    `SongEntity.containerFormat` → `Song.containerFormat`. UI derives at render
 *    seam via [LosslessContainerOracle.envelopeFromContainerFormat].
 *  - **DSD:** session-time synthesis. Each DSD parser stamps
 *    [com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo.dsdContainer] at
 *    construction; [SourceMetadata.envelope] is populated for DSD rows only via
 *    `forDsd`. Non-DSD rows leave that field null and the UI Elvis-fallback resolves
 *    via the Song path.
 *
 * The two chains converge **only at the UI render seam** — Pipeline Peek + Advanced
 * Diagnostics — never at the runtime factory layer.
 *
 * Charter A1 framing: this enum carries a fact to *show*, not a fact to *decide on*.
 * No admission policy, routing, rendering, or DSP consumes it — only the two
 * diagnostic surfaces.
 */
enum class SourceEnvelope {
    FLAC,
    OGG,
    MP4,
    MP3,
    AAC,
    WAV,
    AIFF,
    WAVPACK,
    DSF,
    DFF,
    DFF_DST,

    /**
     * Reserved for the WSD envelope (its parser stamps it at construction).
     * No parser populates this value yet; the slot exists so the
     * contract is a single one-line addition in the WSD parser
     * (stamp `dsdContainer = SourceEnvelope.WSD` at `DsdStreamInfo` construction).
     */
    WSD;

    /**
     * Short human-readable label for diagnostic surface rendering.
     * Plain text in the diagnostic register — no glyph, no color signaling.
     */
    val displayName: String
        get() = when (this) {
            FLAC -> "FLAC"
            OGG -> "Ogg"
            MP4 -> "MP4"
            MP3 -> "MP3"
            AAC -> "AAC"
            WAV -> "WAV"
            AIFF -> "AIFF"
            WAVPACK -> "WavPack"
            DSF -> "DSF"
            DFF -> "DFF"
            DFF_DST -> "DFF (DST)"
            WSD -> "WSD"
        }
}
