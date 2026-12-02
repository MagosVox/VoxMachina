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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * Dossier rendering of a USB Audio `wTerminalType`.
 *
 * Exactly two values are named, both from USB Audio Terminal Types 1.0 Table 2-6 (External
 * Terminal Types): 0x0602
 * "Digital audio interface" and 0x0605 "S/PDIF interface". Every other value renders as raw
 * hexadecimal, unnamed; the Engine states no meaning for a code it has not been shown the
 * specification for. A value that is absent renders as the null token (`diag.X1`: named,
 * never elided).
 *
 * Diagnostic text only: nothing in admission, ranking, policy or copy reads or branches on
 * these constants.
 */
internal object TerminalTypeText {

    /** Terminal Types 1.0 Table 2-6: "Digital audio interface". */
    const val DIGITAL_AUDIO_INTERFACE: Int = 0x0602

    /** Terminal Types 1.0 Table 2-6: "S/PDIF interface". */
    const val SPDIF_INTERFACE: Int = 0x0605

    /** `0x%04x`, followed by the one fetched name in parentheses when the value has one; the null token for null. */
    fun render(terminalType: Int?): String {
        if (terminalType == null) return NULL_TOKEN
        val hex = "0x" + terminalType.toString(16).padStart(4, '0')
        return when (terminalType) {
            SPDIF_INTERFACE -> "$hex (S/PDIF interface)"
            DIGITAL_AUDIO_INTERFACE -> "$hex (Digital audio interface)"
            else -> hex
        }
    }
}
