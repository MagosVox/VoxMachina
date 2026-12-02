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

package com.voxmachinaaudio.player.heretical.dsd

/**
 * What the host's DSD header witness found for the active track. Replaces the nullable
 * `DsdStreamInfo?` the heretical lane read previously, whose `null` collapsed "not DSD" with
 * "DSD, but its container was structurally refused" - the second then fell through to the PCM
 * ladder and was refused only once a decoder had opened it.
 */
internal sealed interface HereticalDsdWitness {
    /**
     * No recognised DSD container was witnessed: the track is not DSD, there is no current
     * track or URI, or the header probe failed transiently.
     */
    data object Absent : HereticalDsdWitness

    /** A recognised DSD container; [info] drives the native fork and the decimator. */
    data class Present(val info: DsdStreamInfo) : HereticalDsdWitness

    /**
     * The in-house parser recognised DSD magic and refused the container's structure.
     * [detail] is the parser's diagnostic, for logs only - never listener copy.
     */
    data class ContainerRefused(val detail: String) : HereticalDsdWitness
}
