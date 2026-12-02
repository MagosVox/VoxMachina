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

package com.voxmachinaaudio.player.common

/**
 * Single derivation point for the plausible-year range guard.
 *
 * Every tag-decoder site that parses a 4-digit year applies this one range rather than declaring its
 * own guard, so no site admits `0`, negative values, or 5+-digit runs.
 *
 * Homed in `common` (the neutral layer) — not `data/`, because [asValidYear] is a
 * side-effect-free `Int? -> Int?` guard with zero decoder-specific knowledge, suitable for
 * any layer.
 *
 * **Forward-only:** existing rows are unaffected until natural re-witness (Force Rescan /
 * dir-visible change); no backfill.
 *
 * @receiver a candidate year value, already parsed from tag/column text to an `Int?`.
 * @return the same value if it falls within the plausible year range `1000..9999`; `null`
 *   otherwise (including when the receiver itself is `null`).
 */
fun Int?.asValidYear(): Int? = this?.takeIf { it in 1000..9999 }
