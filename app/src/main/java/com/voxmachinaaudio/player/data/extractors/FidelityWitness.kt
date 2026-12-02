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
 * Resolved audio-fidelity witness — pre-arbitrated by the calling extractor.
 *
 * **Contract:** A non-null [FidelityWitness] in [WitnessOverlayMerger.Inputs] asserts
 * that the extractor has resolved ALL fidelity fields (whether via native witness, probe,
 * or honest-null per format doctrine — e.g., `mp4a` bitDepth=null is "resolved as null").
 * Extractors MUST pass `null` here when they have not run a resolution pass at all
 * (e.g., walker rejected the file). The merger's behavior on null is to write
 * `sampleRate=null` / `bitDepth=null` / `durationMs=0L` through.
 *
 * `channelCount` is intentionally absent — it flows through
 * [com.voxmachinaaudio.player.audio.BitPerfectScanner.SourceSpec] at engine level and
 * is not carried on [com.voxmachinaaudio.player.data.TrackMetadata].
 */
data class FidelityWitness(
    val sampleRate: Int?,
    val bitDepth: Int?,
    val durationMs: Long,
)
