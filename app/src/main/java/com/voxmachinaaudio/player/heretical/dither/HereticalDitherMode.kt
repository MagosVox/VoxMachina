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

// MIRROR: transcribed from audio/dither/DitherMode.kt per charter.H1.
// complete-segregation discipline.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.dither

/**
 * Dither mode for heretical-side PCM packing operations.
 *
 * Heretical mirror of `audio/dither/DitherMode.kt`.
 * Declares [TPDF] and [NONE] to match the engine-side enum
 * (required for tests that need to suppress dither for deterministic assertions).
 *
 * **[TPDF] is the production default.** Truncation is foreclosed on the heretical path.
 *
 * Decided at session assembly time (Law §I.2 — policy precedes runtime).
 * Never silently applied or suppressed (Anti-pattern §VI.1).
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal enum class HereticalDitherMode {
    /** No dither. Exact rounding. For silence, test harness, integer bypass. */
    NONE,

    /**
     * TPDF dither. Triangular noise at ±1 LSB before rounding.
     * Production default for float → integer narrowing on the heretical path.
     * Implemented by [com.voxmachinaaudio.player.heretical.dither.HereticalRandomDitherSource].
     */
    TPDF,
}
