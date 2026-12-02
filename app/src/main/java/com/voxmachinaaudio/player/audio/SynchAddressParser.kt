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

package com.voxmachinaaudio.player.audio

/**
 * UAC1 bSynchAddress extractor.
 *
 * Performs a stateful single-pass scan of a raw USB descriptor byte array and
 * extracts bSynchAddress entries for UAC1 async OUT isochronous endpoints.
 *
 * The parser is a self-contained object that maintains its own scan state.
 * Callers pass only [raw] — no external AC-header state is injected.
 *
 * This preserves the ordering guarantee: extraction is gated on seeing the
 * AC HEADER in the byte stream before any AS endpoint. A device that places
 * AS endpoints before the AC header is malformed; those endpoints are silently
 * skipped (acParsed == false at that stream position).
 *
 * Charter compliance: zero policy logic; reads and forwards what the spec says.
 */
internal object SynchAddressParser {

    // USB descriptor type constants (local, avoids dependency on DescriptorScanner internals)
    private const val USB_DT_INTERFACE       = 0x04
    private const val USB_DT_ENDPOINT        = 0x05
    private const val USB_DT_CS_INTERFACE    = 0x24

    private const val USB_SUBCLASS_AUDIO_CONTROL   = 0x01
    private const val USB_SUBCLASS_AUDIO_STREAMING = 0x02
    private const val USB_CLASS_AUDIO              = 0x01

    private const val CS_AC_HEADER   = 0x01
    private const val UAC2_SPEC_VERSION = 0x0200

    // Standard endpoint (type 0x05) byte layout for UAC1:
    //   [0] bLength  [1] bDescriptorType  [2] bEndpointAddress  [3] bmAttributes
    //   [4] wMaxPacketSize lo  [5] wMaxPacketSize hi  [6] bInterval
    //   [7] bRefresh  [8] bSynchAddress
    private const val EP_MIN_LENGTH = 9

    /**
     * Parse bSynchAddress entries from [raw].
     *
     * Returns a [SynchAddressMap] keyed by (interfaceNumber, altSetting).
     * Every entry in the returned map represents an async OUT data endpoint
     * that explicitly declared a non-zero UAC1 feedback partner address.
     */
    fun parse(raw: ByteArray): SynchAddressMap {
        val entries = mutableMapOf<Pair<Int, Int>, Int>()

        var acParsed            = false
        var audioSpecVersion    = 0
        var currentIfaceNumber  = -1
        var currentAltSetting   = -1
        var currentIfaceClass   = -1
        var currentIfaceSubclass = -1

        var offset = 0
        while (offset + 1 < raw.size) {
            val length = raw.u8(offset)
            if (length < 2 || offset + length > raw.size) break

            val type = raw.u8(offset + 1)

            when (type) {
                USB_DT_INTERFACE -> {
                    if (length >= 9) {
                        currentIfaceNumber   = raw.u8(offset + 2)
                        currentAltSetting    = raw.u8(offset + 3)
                        currentIfaceClass    = raw.u8(offset + 5)
                        currentIfaceSubclass = raw.u8(offset + 6)
                    }
                }

                USB_DT_CS_INTERFACE -> {
                    if (length >= 3 &&
                        currentIfaceClass    == USB_CLASS_AUDIO &&
                        currentIfaceSubclass == USB_SUBCLASS_AUDIO_CONTROL
                    ) {
                        val subtype = raw.u8(offset + 2)
                        if (subtype == CS_AC_HEADER && length >= 5) {
                            val lo = raw.u8(offset + 3)
                            val hi = raw.u8(offset + 4)
                            audioSpecVersion = lo or (hi shl 8)
                            acParsed = true
                        }
                    }
                }

                USB_DT_ENDPOINT -> {
                    // Guard: only extract when ordering guarantee is satisfied and we
                    // are in a UAC1 AS interface.
                    if (length < EP_MIN_LENGTH) {
                        offset += length
                        continue
                    }
                    if (!acParsed || audioSpecVersion >= UAC2_SPEC_VERSION) {
                        offset += length
                        continue
                    }
                    if (currentIfaceClass    != USB_CLASS_AUDIO ||
                        currentIfaceSubclass != USB_SUBCLASS_AUDIO_STREAMING
                    ) {
                        offset += length
                        continue
                    }

                    val bEndpointAddress = raw.u8(offset + 2)
                    val bmAttributes     = raw.u8(offset + 3)
                    val bSynchAddress    = raw.u8(offset + 8)

                    val isOut       = (bEndpointAddress and 0x80) == 0
                    val isIso       = (bmAttributes and 0x03) == 0x01
                    val isAsync     = ((bmAttributes shr 2) and 0x03) == 0x01
                    val hasSynch    = bSynchAddress != 0

                    if (isOut && isIso && isAsync && hasSynch) {
                        entries[Pair(currentIfaceNumber, currentAltSetting)] = bSynchAddress
                    }
                }
            }

            offset += length
        }

        return SynchAddressMap(entries)
    }

    /**
     * Given a declared feedback address and the geometry map for an alt,
     * returns the validated [EndpointGeometry] or null if the address is not
     * present in [inIsoGeometry].
     */
    fun resolveGeometry(
        declaredAddress: Int,
        inIsoGeometry: Map<Int, EndpointGeometry>,
    ): EndpointGeometry? = inIsoGeometry[declaredAddress]

    private fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF
}

/**
 * Result of [SynchAddressParser.parse].
 *
 * Key: (interfaceNumber, altSetting) of the async OUT data endpoint.
 * Value: bSynchAddress declared by that endpoint's raw descriptor.
 *
 * Keyed with [Pair] so this type has no dependency on [DescriptorScanner]'s
 * private [AltKey] inner class. The scanner call-site converts to [AltKey]
 * when populating [ParseResult.synchAddressMap].
 */
internal data class SynchAddressMap(
    val entries: Map<Pair<Int, Int>, Int>,
)

/**
 * Geometry of a USB endpoint as read from the raw descriptor stream
 * (Phase 2 enumeration, IN ISO endpoints).
 */
internal data class EndpointGeometry(
    val maxPacketSize: Int,
    val interval: Int,
)
