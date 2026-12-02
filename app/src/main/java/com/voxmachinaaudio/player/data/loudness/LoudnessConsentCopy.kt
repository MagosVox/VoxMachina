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

package com.voxmachinaaudio.player.data.loudness

/**
 * The Loudness Normalization consent-dialog body. Shown VERBATIM in two places: [com.voxmachinaaudio.player.ui.screens.SettingsScreen]'s
 * `LoudnessNormalizationSection` consent dialog and
 * [com.voxmachinaaudio.player.ui.screens.LibraryManagementScreen]'s own
 * consent dialog — the same acquisition mechanism must never say something
 * subtly different about itself depending on which screen a listener opened
 * it from.
 *
 * **Single shared constant, to close the drift risk structurally.** A single
 * shared constant makes byte-identity a structural property (both call
 * sites reference the SAME [String]) rather than a convention two authors
 * must remember to preserve by hand on every future edit.
 */
internal object LoudnessConsentCopy {
    /**
     * The consent dialog's body text. Discloses: what is measured, that the
     * decision weighs live device condition, that it never runs when the
     * device cannot spare it, that it never interrupts playback, that it
     * only reads files to measure them and never writes tags or alters
     * ReplayGain values in the listener's files, and that the listener may
     * turn it off at any time in Library Management.
     */
    const val DIALOG_BODY: String = "The Engine will measure your library's loudness in the " +
        "background so every track plays at one consistent level. " +
        "This work is weighed against your device's live condition — " +
        "battery level, charging state, temperature, processor cores, " +
        "and memory all bear on the decision. It will not run when the " +
        "device cannot spare it, and it never interrupts playback. " +
        "It reads your files only to measure them — it never writes tags " +
        "and never alters the ReplayGain values in your files. " +
        "You may turn it off at any time in Library Management."
}
