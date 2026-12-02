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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.runtime.compositionLocalOf

/**
 * Which policy's VOICE the processor lockouts speak in. The lockout
 * itself is one posture shared by Bit Perfect and the `MODULATED_DSD` creed
 * (`FidelityPolicy.refusesProcessorChain`), but the WORDS it drives must name the policy that is actually
 * holding the chain: "Bit Perfect mode" under the creed would be a false statement. True while the
 * session's policy is the creed; provided ONCE at the Activity's composition root from
 * `PlaybackViewModel.processorLockedByCreed` (the same `StaticDiagnostics.sessionLockedByCreed`
 * derivation the Apply Now reason reads), read only by the copy sites ([rememberAlterationForbiddenText],
 * the EQ status strip, the Apply Now reason). Its own file: it is a composition-local of the whole UI, not
 * part of the Bit Perfect flavour pool.
 */
internal val LocalLockedByCreed = compositionLocalOf { false }
