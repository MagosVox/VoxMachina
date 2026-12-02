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

// MIRROR: copied from engine/gain/GainController.kt (NormalizationSource enum) per
// complete segregation (charter.H1: heretical/ carries
// zero engine.* or audio.* imports). Same precedent as heretical/transform/ResamplerFilterMode.kt.
// Diff on NormalizationSource changes (NONE / REPLAYGAIN / LOUDNESS is a closed, rarely-
// changing set — the mirror-copy cost is low and the alternative is a seal breach).
package com.voxmachinaaudio.player.heretical.diagnostics

/**
 * Heretical-local mirror of [com.voxmachinaaudio.player.engine.gain.NormalizationSource].
 *
 * The heretical-route pipeline-card stage
 * gained the same source-aware title the DIGITAL/sacred stage already has. The heretical
 * diagnostics snapshot ([HereticalDiagnosticsSnapshot]) needs to carry WHICH source
 * produced its `replayGainLinear`/`replayGainActive`/`replayGainMode` fields, but
 * `heretical/` cannot import `engine.gain.NormalizationSource` directly (charter.H1).
 *
 * Translated at the boundary: [com.voxmachinaaudio.player.data.loudness.HereticalGainResolver]
 * (which lives in `data.loudness`, NOT `heretical/`, and already imports the real
 * `engine.gain.NormalizationSource`) receives the real enum and returns this mirror inside
 * [com.voxmachinaaudio.player.heretical.session.RgComputed]. The UI layer
 * ([com.voxmachinaaudio.player.ui.components.RenderPipelineCard], which already
 * imports both `heretical.diagnostics.*` and `engine.gain.NormalizationSource` — the seal
 * is a `heretical/`-package-internal purity rule, not a UI-layer one) translates this
 * mirror back to the real enum to reuse the shared `normalizationStageTitle` function.
 */
public enum class HereticalNormalizationSource { NONE, REPLAYGAIN, LOUDNESS }
