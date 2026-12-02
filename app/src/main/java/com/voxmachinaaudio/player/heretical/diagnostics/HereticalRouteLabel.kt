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

package com.voxmachinaaudio.player.heretical.diagnostics

/**
 * Canonical display label for a witnessed [HereticalRoute] — the SINGLE source of truth
 * consumed by BOTH the home-screen widget badge ([com.voxmachinaaudio.player.widget.LesserWitnessController])
 * and the media notification ([com.voxmachinaaudio.player.service.hereticalNotificationLabel]).
 *
 * ALL-CAPS chip form, identical on both surfaces so they can never drift:
 * - [HereticalRoute.Speaker]    → "SPEAKER"
 * - [HereticalRoute.Wired]      → "WIRED"
 * - [HereticalRoute.UsbShared]  → "USB (SHARED)"
 * - [HereticalRoute.Bluetooth]  → the witnessed codec name (uppercased), or the BT profile
 *   display name when codec detection failed (e.g. "APTX", "LDAC", "LE Headset").
 *
 * Extracted from the prior inline `when` in
 * `LesserWitnessController`; the media notification now renders the SAME label rather than
 * a divergent "BT · codec" form. Pure Kotlin — no Android framework, no engine or audio
 * package dependency (charter.H1) — and directly unit-testable.
 */
public fun hereticalRouteLabel(route: HereticalRoute): String = when (route) {
    is HereticalRoute.Speaker -> "SPEAKER"
    is HereticalRoute.Wired -> "WIRED"
    is HereticalRoute.UsbShared -> "USB (SHARED)"
    is HereticalRoute.Bluetooth -> route.codec?.uppercase() ?: route.profile.displayName
}
