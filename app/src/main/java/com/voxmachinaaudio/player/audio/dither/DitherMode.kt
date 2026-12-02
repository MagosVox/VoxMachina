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

package com.voxmachinaaudio.player.audio.dither

/**
 * Quantization dither mode for [PcmPacker][com.voxmachinaaudio.player.audio.PcmPacker].
 *
 * Decided at session assembly time (Law §I.2 — policy precedes runtime).
 * Never silently applied or suppressed (Anti-pattern §VI.1).
 *
 * Honest Quantization (§PK1).
 */
enum class DitherMode {
    /** No dither. Exact rounding. For silence, test harness, integer bypass. */
    NONE,
    /** TPDF dither. Triangular noise at ±1 LSB before rounding. Production default for float→int. */
    TPDF,
}
