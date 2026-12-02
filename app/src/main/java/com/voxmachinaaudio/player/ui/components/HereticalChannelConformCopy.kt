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

/**
 * Pure CHANNEL CONFORM "Order" caveat-text derivation for the heretical Pipeline Card.
 *
 * Extracted so the heretical arm's caveat-text decision is exercised directly by a unit test against the REAL function the
 * composable calls (path-level proof), mirroring the sacred arm's
 * [deriveSacredChannelConform]/[SacredChannelConform.orderWitnessed] shape
 * (`SacredChannelConformCopy.kt`). The decision must not live inline in
 * `RenderPipelineCard.kt`, where a future edit to the inline text/condition could pass a mirror test
 * while silently breaking the confession. This function closes that seam.
 *
 * Mirrors the precedent set by [HereticalSourceDecodeCopy.kt] for the heretical card's other
 * copy seams: a tiny pure function taking primitives only, zero `audio.*`/`engine.*` imports.
 *
 * These strings are NOT new copy — they are the exact, already-shipped heretical wording
 * (verbatim identical to the sacred arm's mirrored text). No copy change.
 */

/**
 * Derive the heretical CHANNEL CONFORM "Order" caveat row text.
 *
 * @param channelOrderWitnessed `HereticalDiagnostics.channelOrderWitnessed` —
 *   true iff this session's declared DSDIFF channel order was WITNESSED (resolved), never
 *   assumed from channel count alone. `true` → "Witnessed (declared in file)"; `false`
 *   (default/every other multichannel cohort — DSF, WavPack, or a DFF with no witnessed order)
 *   → unchanged "Assumed (channel count only)".
 */
internal fun hereticalChannelConformOrderCaveat(channelOrderWitnessed: Boolean): String =
    if (channelOrderWitnessed) {
        "Witnessed (declared in file)"
    } else {
        "Assumed (channel count only)"
    }
