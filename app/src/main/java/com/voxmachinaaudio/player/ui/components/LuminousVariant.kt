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
 * The two renderers of the Luminous stage. Both run on ONE stage: the same
 * reader, history, light, ballistics, surge and gestures; each is a renderer on that stack (the Emblem's rings, or the
 * Filament running free across the stage with a great out-of-focus cog before it), never a second stack.
 *
 * The variant is the listener's remembered choice for the mode (a slot of its own beside the LUMINOUS background);
 * [name] is what is persisted.
 *
 * @param label the picker's wording for it ("The Gilded Standard" and "The Great Wheel"; [name] stays the persisted key).
 * @param exposureCeiling the exposure's ceiling on this renderer's stage (the mock's `EXPO_CEIL`: "just above the
 *   nocturne's loudest section on each stage"): 0.2 over the Emblem's bore, 0.12 over the whole stage for the free thread.
 */
enum class LuminousVariant(val label: String, val exposureCeiling: Float) {
    /** The waveform inside three turning rings and two ears. The default: what a first-time listener sees. */
    EMBLEM("The Gilded Standard", LuminousExposure.CEILING),

    /** The thread across the whole stage, a great near cog turning out of focus before it. The alternate. */
    FILAMENT_COG("The Great Wheel", 0.12f),
    ;

    companion object {
        /** What a listener who has never chosen sees ("The Gilded Standard"). */
        val DEFAULT = EMBLEM

        /** A persisted [name] back to a variant; anything unknown (or never stored) is the [DEFAULT]. */
        fun parse(name: String?): LuminousVariant = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
