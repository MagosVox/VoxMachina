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
 * Enumeration of the Feature Unit control selectors defined in the USB Audio Class
 * specification.
 *
 * Each entry carries the **selector value** (1-based, matching both the UAC2 bit-pair
 * position `[(sel-1)*2 + 1 : (sel-1)*2]` in the 32-bit LE block and the UAC1 bit
 * position `(sel-1)` in the concatenated `bControlSize`-byte run).
 *
 * **Selector map** (UAC1 §4.3.2.5, UAC2 §4.7.2.8, USB-IF `audio10.h` / `audio-v2.h`):
 * - Selectors 0x01–0x0A are defined in both UAC1 and UAC2 (`inUac1 = true`).
 * - Selectors 0x0B–0x0F are UAC2-only (`inUac1 = false`).
 * - Selector 0x10 (`LATENCY` in `audio-v2.h`) maps to D31:30 — **Reserved** under UAC2
 *   §4.7.2.8 and is **NOT** included here (15 controls total, not 16).
 *
 * **UAC1 note:** a set bit is recorded as [ControlPresence.PRESENT]. UAC1 carries no
 * read-only/programmable descriptor distinction.
 *
 * **UAC2 bit-pair encoding:**
 * - `00` → [ControlPresence.ABSENT] (not stored)
 * - `01` → [ControlPresence.READ_ONLY]
 * - `11` → [ControlPresence.HOST_PROGRAMMABLE]
 * - `10` → [ControlPresence.ABSENT] (reserved/illegal, not a third state; not stored)
 *
 */
public enum class FeatureUnitControl(
    /** USB Audio Class control-selector value (1-based). */
    public val selector: Int,
    /**
     * True when this control is defined in the UAC1 bitmask.
     * False for UAC2-only controls — never emitted in a [ChannelControls] decoded from
     * a UAC1 descriptor.
     */
    public val inUac1: Boolean,
) {
    MUTE(0x01, true),
    VOLUME(0x02, true),
    BASS(0x03, true),
    MID(0x04, true),
    TREBLE(0x05, true),
    GRAPHIC_EQUALIZER(0x06, true),
    AUTOMATIC_GAIN(0x07, true),
    DELAY(0x08, true),
    BASS_BOOST(0x09, true),
    LOUDNESS(0x0A, true),
    INPUT_GAIN(0x0B, false),
    INPUT_GAIN_PAD(0x0C, false),
    PHASE_INVERTER(0x0D, false),
    UNDERFLOW(0x0E, false),
    OVERFLOW(0x0F, false),
}

/**
 * Presence and attribute of a single Feature Unit control, as decoded from the
 * descriptor bytes.
 *
 * **[ABSENT] is decode-internal** — it is used during parsing for `00`/`10` UAC2
 * bit-pairs and for clear UAC1 bits, then **dropped before storage**. A
 * [ChannelControls.controls] map never contains [ABSENT] as a value; omission from
 * the map carries the same meaning.
 *
 */
public enum class ControlPresence {
    /** Control bit/bit-pair is clear (decode-internal only; never stored in the map). */
    ABSENT,
    /** UAC2 bit-pair `01` — control present, not modifiable by the host. */
    READ_ONLY,
    /** UAC2 bit-pair `11` — control present and modifiable via SET_CUR. */
    HOST_PROGRAMMABLE,
    /**
     * UAC1 set bit — control present; no descriptor-level read-only/programmable
     * distinction exists in UAC1.
     */
    PRESENT,
}

/**
 * Per-channel control attribute map for one channel block of a Feature Unit.
 *
 * [channelIndex] 0 = master channel; 1, 2, … = logical channels.
 *
 * [controls] stores **only present** controls (those with [ControlPresence] other than
 * [ControlPresence.ABSENT]). Absence from the map means the descriptor bit was clear —
 * never that the parser failed to look.
 *
 */
public data class ChannelControls(
    /** Channel block index: 0 = master, 1..N = logical channels. */
    val channelIndex: Int,
    /**
     * Control attribute map — **ABSENT entries are never stored**.
     * Keys with no entry were clear in the descriptor.
     */
    val controls: Map<FeatureUnitControl, ControlPresence>,
)

/**
 * Witness record for a single Feature Unit descriptor found during the
 * [com.voxmachinaaudio.player.audio.DescriptorScanner] FU-enumeration pass.
 *
 * Carries the **full per-channel control attribute map** — every defined
 * [FeatureUnitControl], across every channel block (master + logical), for one FU.
 *
 * This is a pure witness: descriptor presence and attribute only. No current
 * control values are read (that would require GET_CUR transfers). No USB control
 * transfers are issued to produce this record.
 *
 * Consumer: the DEVICE FEATURES [com.voxmachinaaudio.player.ui.screens.AdvancedDiagnosticsScreen]
 * DiagSection and [com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter]
 * [DEVICE FEATURES] text section (diag.E1).
 *
 */
public data class FeatureUnitWitness(
    /** Feature Unit entity ID (`bUnitID`). */
    val unitId: Int,
    /** Source entity ID (`bSourceID`). */
    val sourceId: Int,
    /**
     * Per-channel control attribute maps, ordered by [ChannelControls.channelIndex]
     * (master first, then logical channels in descriptor order).
     */
    val channels: List<ChannelControls>,
)
