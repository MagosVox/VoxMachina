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
 * The chosen playback contract for the current session.
 *
 * Every downstream component — packers, transport, packet sizing —
 * must derive its behavior from this single structure.
 */
data class StreamSpec(
    val sampleRateHz: Int,
    val channelCount: Int,
    val subslotSize: Int,
    val bitResolution: Int,
    val payloadFormat: PayloadFormat,
    val endpointAddress: Int,
    val feedbackEndpointAddress: Int,
    /** Feedback endpoint wMaxPacketSize from descriptor (0 = not available). */
    val feedbackMaxPacketSize: Int = 0,
    /** Feedback endpoint bInterval. Reporting period = 2^(bInterval-1) microframes. */
    val feedbackEndpointInterval: Int = 1,
    val usbSpeedClass: UsbSpeedClass = UsbSpeedClass.HIGH,
    val syncType: SyncType,
    val maxPacketSize: Int,
    /** Winning profile's alternate setting — with `endpointAddress`, the whole identity for profile lookup (`profileFor`). Default -1 for test code. */
    val alternateSetting: Int = -1,
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be > 0, got $sampleRateHz" }
        require(channelCount > 0) { "channelCount must be > 0, got $channelCount" }
        require(subslotSize > 0) { "subslotSize must be > 0, got $subslotSize" }
        require(bitResolution > 0) { "bitResolution must be > 0, got $bitResolution" }
        require(maxPacketSize > 0) { "maxPacketSize must be > 0, got $maxPacketSize" }
    }
}
