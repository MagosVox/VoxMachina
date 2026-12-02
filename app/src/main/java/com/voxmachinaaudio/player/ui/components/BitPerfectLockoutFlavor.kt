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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Bit Perfect "Alteration Forbidden" flavor pool.
 *
 * Mirrors the Sealed Witness flavor pattern in `RenderPipelineCard.kt`: a
 * pool of cathedral-toned lines, picked once per dialog open via
 * `remember { ... }` so the line stays stable for the dialog's lifetime
 * and rolls fresh on the next open.
 *
 * Consumers: `EqScreen`, `ResamplerSubSection`, `ConvolverSubSection`,
 * `CrossfeedSubSection` — all four show the same registry.D-conformant
 * dialog shape (`MatteBlack` + `auramiteBorder` + `VoxDialogTitle`
 * "Alteration Forbidden"); only the body string varies per open.
 *
 * The first entry preserves the original line for familiarity. Other
 * entries vary the imagery (oath, vow, chain, seal, container, witness)
 * while preserving the doctrinal verdict: while Bit Perfect is engaged,
 * the signal cannot be altered — by design, by doctrine, by oath.
 */
internal val bitPerfectAlterationForbiddenPool = listOf(
    "The signal is sacrosanct. No alteration is permitted in Bit Perfect mode.",
    "Bit Perfect is a vow of non-interference. The Engine cannot alter what it has sworn to deliver untouched.",
    "The chain is sealed. To alter one byte would unseal it — the seal is more sacred than your preference.",
    "What the artist encoded must reach the DAC unchanged. Bit Perfect honors that contract.",
    "The signal travels under sacred protection. Disengage Bit Perfect first, then alter what you will.",
    "No DSP, no tuning, no shaping — Bit Perfect is the silence between you and the master tape.",
    "To alter the signal is to break the seal. To break the seal is to leave Bit Perfect mode. Choose.",
    "The Engine pledged purity at session-open. It will not perjure itself mid-stream.",
    "Bit Perfect is a one-way oath. Until the session ends or you revoke it, the signal will not bend.",
    "The Sealed Witness watches. It will record any alteration as a broken vow.",
    "Disengage Bit Perfect to shape the signal. The two cannot coexist — by design, by doctrine, by oath.",
    "The faithful container will not be tampered with while it carries faithful contents.",
    "01001110 01001111 — 'NO', written in the Engine's binary tongue.",
    "Bit Perfect: the binary cant of preservation. The Engine speaks no other tongue while engaged.",
    "Bit Perfect: a tribunal of one. The verdict is non-interference until you call recess.",
    "The signal is under writ of preservation. Your hand is welcome — outside Bit Perfect mode.",
    "The signal flows through a fortified channel. The walls are doctrine; the doctrine is locked.",
    "Bit Perfect is a closed circuit. To alter is to short the circuit. To short is to disengage.",
    "The Engine's ledger records this attempted alteration as a non-event. Bit Perfect tolerates no events.",
    "While Bit Perfect holds, the signal is a relic in transit. Relics are not retouched in transit.",
    "Bit Perfect is engaged. The signal is not yours to shape until you release it.",
    "The Engine has heard your request. The Engine declines.",
    "The signal does not negotiate. Bit Perfect speaks for it.",
)

/**
 * Returns a single randomly-selected line from the
 * [bitPerfectAlterationForbiddenPool]. Call this inside `remember { }`
 * at the dialog's composition site so the line stays stable for the
 * dialog's lifetime; recomposing the dialog without dismissing will not
 * reroll. Dismissing and reopening the dialog yields a fresh line.
 */
fun bitPerfectAlterationForbiddenText(): String =
    bitPerfectAlterationForbiddenPool.random()

/**
 * The "Alteration Forbidden" dialog line, chosen once per dialog open and in the voice of the policy that
 * holds the chain: the Bit Perfect pool, or the creed's ([ModulatedDsdCopy.ALTERATION_FORBIDDEN_POOL]).
 */
@Composable
internal fun rememberAlterationForbiddenText(): String {
    val lockedByCreed = LocalLockedByCreed.current
    return remember(lockedByCreed) { alterationForbiddenText(lockedByCreed) }
}

/** The pure choice behind [rememberAlterationForbiddenText]; the fixed first line under [firstOnly]. */
internal fun alterationForbiddenText(lockedByCreed: Boolean, firstOnly: Boolean = false): String = when {
    lockedByCreed && firstOnly -> ModulatedDsdCopy.ALTERATION_FORBIDDEN_POOL.first()
    lockedByCreed -> ModulatedDsdCopy.ALTERATION_FORBIDDEN_POOL.random()
    firstOnly -> bitPerfectAlterationForbiddenPool.first()
    else -> bitPerfectAlterationForbiddenText()
}
