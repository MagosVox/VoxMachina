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

package com.voxmachinaaudio.player.engine.dsp

/**
 * User-facing convolver configuration.
 *
 * Mirrors the [EqConfiguration] shape but is much smaller — the convolver has
 * only three user-controllable knobs: master enable, the active IR's URI
 * string, and the IR's display name. The actual loaded IR samples live
 * separately on `DspChainManager.loadedConvolverIr` (read through `PlaybackEngine.loadedConvolverIr`) so they don't have to
 * survive serialization. The engine holds this configuration as its WANTED room (`DspChainManager.convolverConfiguration`,
 * written only by the load, clear and master-switch acts and the cold seed); the ViewModel mirrors it and the store follows it.
 *
 * Settled at session assembly (Law T4) — the [enabled] flag and [activeIrUri]
 * presence are read at session-construction time and decide whether the
 * float pipeline includes a [ConvolverProcessor]. Convolver is on or off;
 * there is no mid-session bypass state (Convolver is
 * either fully in the chain or fully absent, same as EQ).
 *
 * @property enabled Master enable. When false, no [ConvolverProcessor] is
 *   instantiated regardless of whether an IR is loaded — preserves the
 *   integer bypass / DSD Native paths for users who want them. UI-gated
 *   under BIT_PERFECT.
 * @property activeIrUri Persistent SAF URI string of the loaded IR. Null
 *   when no IR has ever been loaded. Used to re-decode on app start (the
 *   IR samples themselves are NOT persisted — DataStore is the wrong place
 *   for ~MB of float buffers).
 * @property activeIrDisplayName Human-readable label (typically the file
 *   basename). Surfaced in the DSP screen and pipeline card. Null when no
 *   IR is loaded.
 */
data class ConvolverConfiguration(
    val enabled: Boolean = false,
    val activeIrUri: String? = null,
    val activeIrDisplayName: String? = null,
) {
    /**
     * True when the convolver should NOT be in the float pipeline. Used by
     * SessionFactory's instantiation gate. Mirrors [EqConfiguration.isFlat].
     *
     * Inactive in any of these cases:
     *   - Master disabled
     *   - No IR loaded (URI is null)
     */
    fun isInactive(): Boolean = !enabled || activeIrUri == null
}
