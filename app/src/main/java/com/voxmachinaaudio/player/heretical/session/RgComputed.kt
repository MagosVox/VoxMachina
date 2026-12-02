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

// Heretical-local primitive holder for the boundary-computed RG result.
// Zero engine.* or audio.* imports (charter.H1 hermeticity).
// Declared inside heretical/session/ so it remains on the heretical side of the seal.
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource

/**
 * Immutable result of the service-boundary RG computation for the heretical road.
 *
 * Produced by the `computeRg` lambda injected into [HereticalSessionFactory] and
 * [HereticalPipeline]. All fields are primitives or heretical-local types — no `audio.*`
 * or `engine.*` types cross the seal.
 *
 * @param linear  ReplayGain/Loudness linear scalar for the current track. 1.0f = no
 *                normalization / disabled / track has no tags. May be > 1.0f for
 *                normalization boost on tagged/measured files.
 * @param active  True when a normalization source is enabled AND the scalar differs from
 *                unity (i.e. the gain stage will visibly do work). Used to render the
 *                normalization stage on the Pipeline Card.
 * @param modeLabel  Human-readable mode label for diagnostics — "Track" / "Album" (RG) or
 *                "Loudness" (measured-loudness). Null when normalization is disabled or no
 *                tags/measurement were present (absence = no label).
 * @param source  which [HereticalNormalizationSource]
 *                produced [linear]/[active]/[modeLabel] — lets the Pipeline Card pick the
 *                source-aware stage title without re-deriving selector state. Additive;
 *                defaults to [HereticalNormalizationSource.REPLAYGAIN] for any caller that
 *                does not yet supply it (matching [linear]/[active]/[modeLabel]'s own
 *                RG-only meaning).
 * @param returnedDb  Displayed equals applied: the part of the stage's level cost that the loudness
 *                normalisation gave back, dB, from the SAME call that formed [linear] (`appliedNormalization`'s `returnedDb`). 0 unless a credit was
 *                applied (the LOUDNESS source, a measured selection, a stage that costs level).
 */
internal data class RgComputed(
    val linear: Float,
    val active: Boolean,
    val modeLabel: String?,
    val source: HereticalNormalizationSource = HereticalNormalizationSource.REPLAYGAIN,
    val returnedDb: Float = 0f,
)
