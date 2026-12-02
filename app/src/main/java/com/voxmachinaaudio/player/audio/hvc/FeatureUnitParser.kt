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

import androidx.annotation.VisibleForTesting

/**
 * Stateless parser for USB Audio Class Feature Unit descriptors (subtype 0x06),
 * for both UAC1 (§4.3.2.5) and UAC2 (§4.7.2.8).
 *
 * This object contains ONLY descriptor byte-layout logic — no USB control transfers,
 * no Android types. GET RANGE requests are issued separately in [HvcClassifier].
 *
 * **Thread safety:** all methods are pure functions. Safe to call from any thread.
 */
internal object FeatureUnitParser {

    // Feature Unit descriptor subtype (same value under both UAC1 and UAC2)
    internal const val SUBTYPE_FEATURE_UNIT = 0x06


    /**
     * Parse a UAC1 Feature Unit descriptor starting at [offset] in [raw].
     *
     * Descriptor layout (UAC1 §4.3.2.5):
     * ```
     * offset+0   bLength           (total descriptor length; formula: 7 + (ch+1)*n)
     * offset+1   bDescriptorType   (0x24 = CS_INTERFACE)
     * offset+2   bDescriptorSubtype (0x06 = FEATURE_UNIT)
     * offset+3   bUnitID
     * offset+4   bSourceID
     * offset+5   bControlSize      n  (typically 1, ≥1 always; vendor bytes in positions >0)
     * offset+6                     bmaControls[0]   master channel run, n bytes
     * offset+6+n                   bmaControls[1]   logical channel 1 run, n bytes
     * ...
     * offset+6+ch*n                bmaControls[ch]  logical channel ch run, n bytes
     * offset+6+(ch+1)*n            iFeature         1 byte, string descriptor index
     * ```
     *
     * **Volume bit:** bit 1 (D1) of **byte 0** of each `bControlSize`-byte run.
     * Subsequent bytes in the run are vendor-defined; Volume is ONLY in byte 0.
     *
     * **Critical:** the trailing `iFeature` byte
     * sits AFTER `bmaControls` and MUST be excluded from the channel-run count, otherwise a
     * master-only DAC with non-zero `iFeature` (any odd value ≥ 2; common when a localized
     * string descriptor is present) reads `iFeature` as a phantom logical channel and
     * misclassifies as `HVC_CAPABLE_BOTH`. Correct arithmetic: `numRuns = (length - 7) /
     * bControlSize`, and `(length - 7) % bControlSize` must be zero (one trailing iFeature
     * byte). Both are sanity-checked.
     *
     * UAC1 has no read-only / programmable distinction at the descriptor level.
     * A Volume bit set means the control is present; programmability is discovered
     * behaviourally (failed SET_CUR = STALL → treat as unavailable).
     *
     * @param raw        full raw descriptor byte array
     * @param offset     byte offset of the start of this Feature Unit descriptor
     * @param length     bLength value from the descriptor
     * @return           [HvcChannelModel] or null if the descriptor is malformed
     */
    fun parseUac1(raw: ByteArray, offset: Int, length: Int): HvcChannelModel? {
        // Minimum: bLength = 7 + (0+1)*1 = 8 (header 6 + master run 1 + iFeature 1)
        if (length < 8) return null
        if (offset + length > raw.size) return null

        val bControlSize = raw.u8(offset + 5)
        if (bControlSize < 1) return null

        // bmaControls bytes lie between offset+6 and offset+length-1 (last byte is iFeature).
        // Total bmaControls bytes = length - 7 (subtract 6 header bytes + 1 iFeature byte).
        // Number of channel runs = (length - 7) / bControlSize; must divide evenly.
        val totalBmaBytes = length - 7
        if (totalBmaBytes < bControlSize) return null         // need at least master run
        if (totalBmaBytes % bControlSize != 0) return null    // spec sanity: even divide

        val numRuns = totalBmaBytes / bControlSize

        var masterPresent = false
        var perChannelCount = 0

        for (runIndex in 0 until numRuns) {
            val byteZeroOffset = offset + 6 + runIndex * bControlSize

            // Bit 1 of byte 0 of the run = Volume Control present
            val byteZero = raw.u8(byteZeroOffset)
            val volumePresent = (byteZero and 0x02) != 0

            if (volumePresent) {
                if (runIndex == 0) {
                    masterPresent = true
                } else {
                    perChannelCount++
                }
            }
        }

        return HvcChannelModel(
            masterPresent   = masterPresent,
            perChannelCount = perChannelCount,
        )
    }


    /**
     * Parse a UAC2 Feature Unit descriptor starting at [offset] in [raw].
     *
     * Descriptor layout (UAC2 §4.7.2.8 / `linux/usb/audio-v2.h DECLARE_UAC2_FEATURE_UNIT_DESCRIPTOR`):
     * ```
     * offset+0          bLength            = 5 + 4*(p+1) + 1  where p = logical-channel count
     * offset+1          bDescriptorType    (0x24 = CS_INTERFACE)
     * offset+2          bDescriptorSubtype (0x06 = FEATURE_UNIT)
     * offset+3          bUnitID
     * offset+4          bSourceID
     * offset+5          bmaControls(0)     4-byte LE bitmap — master channel
     * offset+9          bmaControls(1)     4-byte LE bitmap — logical channel 1
     * ...
     * offset+5+4*p      bmaControls(p)     4-byte LE bitmap — logical channel p
     * offset+length-1   iFeature           1 byte, string descriptor index
     * ```
     *
     * **Critical:** the UAC2 FU descriptor
     * has NO `bNrChannels` field. `bmaControls` begins immediately after `bSourceID` at
     * `offset+5`, NOT at `offset+6`. The trailing `iFeature` byte at `offset+length-1` MUST
     * be excluded from channel-block iteration. The earlier parser read `bmaControls(0)[0]`
     * as a phantom `bNrChannels` count, then iterated `bmaControls` from `offset+6` onward
     * — silently misclassifying every cooperative stereo UAC2 DAC (master Volume programmable
     * → byte 0 = 0x0C/0x0F → "channel count = 12" → demands 52 bytes of bma → length-check
     * rejection → HVC_ABSENT for the entire UAC2 cohort). Linux `sound/usb/mixer.c`
     * `parse_audio_feature_unit` derives count as `channels = (bLength − 6) / 4 − 1` and
     * iterates `bmaControls` from the field's true start. This implementation mirrors that.
     *
     * Channel count derivation: `numEntries = (length − 6) / 4` where 6 = 5 fixed header bytes
     * + 1 trailing iFeature byte. `numEntries = 1 + p` (master + p logical channels). The bma
     * region must divide evenly into 4-byte blocks: `(length − 6) % 4 == 0`.
     *
     * **Volume Control bit-pair:** index 1 → bits[3:2] of byte 0 of the 4-byte block.
     * - `00` = absent, `01` = present read-only, `11` = host-programmable.
     * Only `11` (host-programmable) is classified as Volume Control present.
     *
     * @param raw        full raw descriptor byte array
     * @param offset     byte offset of the start of this Feature Unit descriptor
     * @param length     bLength value from the descriptor
     * @return           [HvcChannelModel] or null if the descriptor is malformed
     */
    fun parseUac2(raw: ByteArray, offset: Int, length: Int): HvcChannelModel? {
        // Minimum: 5 fixed header bytes + 4 bytes bmaControls(0) + 1 iFeature = 10.
        if (length < 10) return null
        if (offset + length > raw.size) return null

        // bma region = bytes between offset+5 and the trailing iFeature byte.
        // bma size = length - 5 - 1 = length - 6. Must divide evenly into 4-byte blocks.
        val bmaSize = length - 6
        if (bmaSize < 4) return null              // need at least master block
        if (bmaSize % 4 != 0) return null         // spec sanity: even-divide
        val numEntries = bmaSize / 4              // master + p logical channels

        var masterPresent = false
        var perChannelCount = 0

        for (channelIndex in 0 until numEntries) {
            val blockOffset = offset + 5 + channelIndex * 4

            // Volume Control = bit-pair index 1 = bits[3:2] of byte 0
            val byte0 = raw.u8(blockOffset)
            val bitPair = (byte0 ushr 2) and 0x03
            val hostProgrammable = (bitPair == 0x03)

            if (hostProgrammable) {
                if (channelIndex == 0) {
                    masterPresent = true
                } else {
                    perChannelCount++
                }
            }
        }

        return HvcChannelModel(
            masterPresent   = masterPresent,
            perChannelCount = perChannelCount,
        )
    }


    /**
     * Witness extraction for a UAC1 Feature Unit descriptor starting at [offset] in [raw].
     *
     * Returns a [FeatureUnitWitness] carrying the full per-channel control attribute map
     * across all defined [FeatureUnitControl] entries with `inUac1 = true`. Reads ALL
     * `bControlSize` bytes of each channel run (Bass Boost D8 and Loudness D9 live in
     * byte 1 — a byte-0-only read would silently drop them).
     *
     * UAC1 attribute encoding: a set bit is recorded as
     * [ControlPresence.PRESENT]; UAC1 carries no descriptor-level read-only/programmable
     * distinction. [ControlPresence.ABSENT] is decode-internal and never stored.
     *
     * **[parseUac1] and [HvcChannelModel] are byte-identical pre/post.**
     * This function is a pure sibling that cannot perturb HVC classification.
     *
     * @param raw     full raw descriptor byte array
     * @param offset  byte offset of the start of this Feature Unit descriptor
     * @param length  bLength value from the descriptor
     * @return        [FeatureUnitWitness] or null if the descriptor is malformed
     */
    fun witnessUac1(raw: ByteArray, offset: Int, length: Int): FeatureUnitWitness? {
        // Same structural guards as parseUac1.
        if (length < 8) return null
        if (offset + length > raw.size) return null

        val bControlSize = raw.u8(offset + 5)
        if (bControlSize < 1) return null

        val totalBmaBytes = length - 7
        if (totalBmaBytes < bControlSize) return null
        if (totalBmaBytes % bControlSize != 0) return null

        val numRuns = totalBmaBytes / bControlSize

        val unitId   = raw.u8(offset + 3)
        val sourceId = raw.u8(offset + 4)

        // Build the combined bControlSize-byte integer for each run by little-endian
        // concatenation, then map every UAC1-defined control selector to its bit position.
        val uac1Controls = FeatureUnitControl.entries.filter { it.inUac1 }

        val channels = buildList {
            for (runIndex in 0 until numRuns) {
                val runBase = offset + 6 + runIndex * bControlSize

                // Combine all bControlSize bytes into a single LE integer (UAC1 §4.3.2.5).
                // Bit (sel-1) of the combined value = control selector `sel` present/absent.
                var combinedBits = 0
                for (byteIdx in 0 until bControlSize) {
                    combinedBits = combinedBits or (raw.u8(runBase + byteIdx) shl (byteIdx * 8))
                }

                val controlMap = buildMap<FeatureUnitControl, ControlPresence> {
                    for (ctrl in uac1Controls) {
                        val bitPos = ctrl.selector - 1          // selector is 1-based
                        if ((combinedBits ushr bitPos) and 1 != 0) {
                            // Set bit → PRESENT, never HOST_PROGRAMMABLE
                            put(ctrl, ControlPresence.PRESENT)
                        }
                        // ABSENT → not stored
                    }
                }
                add(ChannelControls(channelIndex = runIndex, controls = controlMap))
            }
        }

        return FeatureUnitWitness(unitId = unitId, sourceId = sourceId, channels = channels)
    }

    // -----------------------------------------------------------------------
    // UAC2 Feature Unit witness  (sibling to parseUac2)
    // -----------------------------------------------------------------------

    /**
     * Witness extraction for a UAC2 Feature Unit descriptor starting at [offset] in [raw].
     *
     * Returns a [FeatureUnitWitness] carrying the full per-channel control attribute map
     * across all 15 defined [FeatureUnitControl] entries. Reads all 15 bit-pairs in the
     * 4-byte LE block for each channel entry. The reserved D31:30 bit-pair (which would
     * correspond to a 16th "control" per `audio-v2.h`) is not decoded — the count is 15.
     *
     * UAC2 bit-pair attribute encoding:
     * - `00` → [ControlPresence.ABSENT] (decode-internal, not stored)
     * - `01` → [ControlPresence.READ_ONLY]
     * - `11` → [ControlPresence.HOST_PROGRAMMABLE]
     * - `10` → [ControlPresence.ABSENT] (reserved/illegal, not a third state; not stored)
     *
     * **[parseUac2] and [HvcChannelModel] are byte-identical pre/post.**
     * This function is a pure sibling that cannot perturb HVC classification.
     *
     * @param raw     full raw descriptor byte array
     * @param offset  byte offset of the start of this Feature Unit descriptor
     * @param length  bLength value from the descriptor
     * @return        [FeatureUnitWitness] or null if the descriptor is malformed
     */
    fun witnessUac2(raw: ByteArray, offset: Int, length: Int): FeatureUnitWitness? {
        // Same structural guards as parseUac2.
        if (length < 10) return null
        if (offset + length > raw.size) return null

        val bmaSize = length - 6
        if (bmaSize < 4) return null
        if (bmaSize % 4 != 0) return null
        val numEntries = bmaSize / 4

        val unitId   = raw.u8(offset + 3)
        val sourceId = raw.u8(offset + 4)

        val channels = buildList {
            for (channelIndex in 0 until numEntries) {
                val blockOffset = offset + 5 + channelIndex * 4

                // Read the 4-byte LE block as a 32-bit integer.
                val block32 = raw.u8(blockOffset) or
                    (raw.u8(blockOffset + 1) shl 8) or
                    (raw.u8(blockOffset + 2) shl 16) or
                    (raw.u8(blockOffset + 3) shl 24)

                val controlMap = buildMap<FeatureUnitControl, ControlPresence> {
                    for (ctrl in FeatureUnitControl.entries) {
                        // Bit-pair position: [(sel-1)*2 + 1 : (sel-1)*2]
                        val bitPos = (ctrl.selector - 1) * 2
                        val bitPair = (block32 ushr bitPos) and 0x03
                        val presence = when (bitPair) {
                            0x01 -> ControlPresence.READ_ONLY
                            0x03 -> ControlPresence.HOST_PROGRAMMABLE
                            else -> ControlPresence.ABSENT   // 0x00 or 0x10 — not stored
                        }
                        if (presence != ControlPresence.ABSENT) {
                            put(ctrl, presence)
                        }
                        // ABSENT → not stored
                    }
                }
                add(ChannelControls(channelIndex = channelIndex, controls = controlMap))
            }
        }

        return FeatureUnitWitness(unitId = unitId, sourceId = sourceId, channels = channels)
    }

    // -----------------------------------------------------------------------
    // Output Terminal reverse-path helper
    // -----------------------------------------------------------------------

    /**
     * Determine whether a terminal type code represents a playback output (speaker family).
     *
     * Matches the entire 0x03xx Output Speaker family via `(terminalType & 0xFF00) == 0x0300`.
     * Covers:
     * - 0x0301 Speaker
     * - 0x0302 Headphones
     * - 0x0303 Head-Mounted Display Audio
     * - 0x0304 Desktop Speaker
     * - 0x0305 Room Speaker
     * - 0x0306 Communication Speaker
     * - 0x0307 LFE Speaker
     *
     * Ref: USB IF `termt10.pdf`.
     */
    @VisibleForTesting
    internal fun isPlaybackOutputTerminal(terminalType: Int): Boolean =
        (terminalType and 0xFF00) == 0x0300

    // -----------------------------------------------------------------------
    // Byte helpers (private scope — mirrors DescriptorScanner's inline helpers)
    // -----------------------------------------------------------------------

    private fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF
}
