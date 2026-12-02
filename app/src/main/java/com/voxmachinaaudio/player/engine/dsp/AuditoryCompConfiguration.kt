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

package com.voxmachinaaudio.player.engine.dsp

/**
 * User-facing auditory compensation configuration.
 *
 * Settled at session assembly (Law T4) — the [enabled] flag and
 * [referenceLevelDb] are read at session-construction time and decide
 * whether the float pipeline includes an [AuditoryCompProcessor].
 * Auditory compensation is on or off; there is no mid-session bypass
 * state (same as Crossfeed).
 *
 * The [referenceLevelDb] is a structural property — changing it triggers
 * `structuralConfigStale` and a session rebuild (or immediate hot-swap
 * via Apply Now with 100 ms rewind).
 *
 * @property enabled Master enable. When false, no [AuditoryCompProcessor] is
 *   instantiated — preserves the integer bypass / DSD Native paths. UI-gated
 *   under BIT_PERFECT ("Alteration Forbidden" dialog).
 * @property referenceLevelDb The user's reference listening level in dB SPL.
 *   At 80 dB SPL, perception is approximately flat and no compensation is
 *   applied. Below 80, bass and treble sensitivity drops — the processor
 *   boosts proportionally. Range: typically 50–80.
 */
data class AuditoryCompConfiguration(
    val enabled: Boolean = false,
    val referenceLevelDb: Float = 75f,
)
