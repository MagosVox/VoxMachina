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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.data.Song

/**
 * Render-seam derivation of the displayed source envelope.
 *
 * Pure functions for the two-path Elvis derivation, extracted from the Compose
 * composables so they can be tested in pure unit-test scope (the same extract-and-test
 * pattern as `sanitize{Ffmpeg,Flac}ContainerFormat`). The composables call these functions directly.
 *
 * **Mixed-provenance contract:**
 *  - DSD path: `source.envelope` (parser-stamped via `forDsd` from
 *    `DsdStreamInfo.dsdContainer`).
 *  - Non-DSD path: `Song.containerFormat` → Oracle.
 *  - The two chains converge **only here**, at the render seam — never in
 *    the runtime factory layer.
 */
object EnvelopeRenderDerivation {

    /**
     * Derive the envelope to display, given the playback state.
     *
     * Returns null when:
     *  - Both `source` is null and `song` is null (no track loaded).
     *  - `source.envelope` is null AND `song?.containerFormat` is null
     *    (legacy row, probe failure, DSD short-circuit row that doesn't
     *    yet have its session-time parser stamp).
     *  - `song.containerFormat` is set but Oracle returns null (unrecognized
     *    envelope name).
     *
     * The Elvis chain produces a non-null `SourceEnvelope` whenever EITHER
     * source has a verdict to surface.
     */
    fun derive(source: SourceMetadata?, song: Song?): SourceEnvelope? {
        // Fast path: source-stamped (DSD chain).
        source?.envelope?.let { return it }
        // Non-DSD chain: Song.containerFormat via Oracle.
        val containerFormat = song?.containerFormat ?: return null
        return LosslessContainerOracle.envelopeFromContainerFormat(
            containerFormat,
            song.compressionType,
        )
    }

    /**
     * Pipeline Peek collapse rule: returns true when the envelope row should be
     * elided because its display name already matches the codec string.
     *
     * Avoid duplicate witness — Peek already shows the format. The collapse
     * fires only for derived envelopes whose display name *exactly* equals the
     * codec (case-sensitive). Common collapse cases:
     *  - FLAC envelope + "FLAC" codec → collapse.
     *  - MP3 envelope + "MP3" codec → collapse.
     *  - WavPack envelope + "WavPack" codec (PCM-WavPack) → collapse.
     *
     * Non-collapse cases (envelope row shown):
     *  - DSF envelope + "DSD64" codec.
     *  - DFF (DST) envelope + "DSD64" codec.
     *  - Ogg envelope + "FLAC" codec (FLAC-in-Ogg).
     *  - MP4 envelope + "AAC" codec.
     *  - WavPack envelope + "DSD64" codec (WavPack-DSD).
     *
     * Empty `source.codec` never collapses (the equality fails harmlessly;
     * envelope row is shown — safe-elide default).
     */
    fun shouldCollapseInPeek(envelope: SourceEnvelope?, codec: String?): Boolean {
        if (envelope == null) return false
        return envelope.displayName == codec
    }
}
