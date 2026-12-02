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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Classification of a USB Audio Class Feature Unit's hardware volume capability
 * for a specific DAC, derived from descriptor-parse + range-validation.
 *
 * The five states map directly to the classification invariant
 * [HVC_DEGENERATE] and [HVC_ABSENT] are both treated
 * as "HVC-absent" for dialog and routing purposes — this is a classification axis,
 * not a routing flag.
 *
 * Persist/restore via [name] (enum name strings, not ordinals).
 */
public enum class HvcCapability {

    /**
     * Feature Unit exposes Volume Control on master channel (channel 0) only.
     * Per-channel balance via HVC is unavailable; balance requires DVC.
     * Covers: master-only UAC1 (Volume bit set on channel-0 run only) and
     * master-only UAC2 (bit-pair `11` on bmaControls[0..3] only).
     */
    HVC_CAPABLE_MASTER,

    /**
     * Feature Unit exposes Volume Control on individual channels (1..N) but NOT
     * on the master channel (channel 0). The richest topology: synthesize a master
     * level by moving all per-channel controls in lock-step; achieve balance by
     * offsetting left vs right. No separate master control exists.
     */
    HVC_CAPABLE_PER_CHANNEL,

    /**
     * Feature Unit exposes Volume Control on both the master channel (0) AND at
     * least one individual channel. Maximum flexibility: use master for symmetric
     * level, per-channel for balance offsets.
     */
    HVC_CAPABLE_BOTH,

    /**
     * Feature Unit descriptor was present and parsed, but range validation failed:
     * the reported [MIN, MAX, RES] triplet is degenerate (MIN==MAX, RES==0, MIN>MAX,
     * or wMIN==0x8000 with no usable range above silence). Routes to DVC fallback.
     * Classified as HVC-absent for dialog purposes.
     */
    HVC_DEGENERATE,

    /**
     * No Feature Unit with Volume Control was found on the reverse-path traversal
     * from any playback Output Terminal, or the descriptor parse yielded no usable
     * Volume-capable FU. Routes to DVC fallback.
     * Classified as HVC-absent for dialog purposes.
     */
    HVC_ABSENT;

    /**
     * True when this classification indicates a usable hardware volume control
     * is available. False for [HVC_DEGENERATE] and [HVC_ABSENT].
     *
     * The dialog fires when !isUsable.
     */
    public val isUsable: Boolean
        get() = this == HVC_CAPABLE_MASTER ||
                this == HVC_CAPABLE_PER_CHANNEL ||
                this == HVC_CAPABLE_BOTH

    /**
     * True when per-channel (left/right) volume controls are available,
     * enabling lossless hardware balance.
     */
    public val supportsHardwareBalance: Boolean
        get() = this == HVC_CAPABLE_PER_CHANNEL || this == HVC_CAPABLE_BOTH
}
