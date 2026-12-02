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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.hereticalRouteLabel

/**
 * Output label rendered in the media notification when the HERETICAL pipeline owns the output.
 *
 * Names the witnessed route via the canonical [hereticalRouteLabel] — the SAME label the
 * home-screen widget badge renders — prefixed with "HERETICAL · " to mark the non-bit-perfect
 * path honestly. When no diagnostics have been emitted yet (route == null on a fresh session),
 * falls back to "HERETICAL · Audio" — never "Idle" (the bug this gate fixes: the engine
 * diagnostics report IDLE while the heretical session is live).
 *
 * Pure mapping — no Android framework — so it is the directly unit-testable path-level proof
 * for the truth-fix (see HereticalNotificationLabelTest).
 */
internal fun hereticalNotificationLabel(route: HereticalRoute?): String =
    if (route != null) "HERETICAL · ${hereticalRouteLabel(route)}" else "HERETICAL · Audio"
