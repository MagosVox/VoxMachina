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

// (BtRoute, BtProfile, BtCodec were part of the bt/ package on that branch).
// Kept as Bt* because these wrap literal Android Bluetooth API types (BtProfile ↔
// BluetoothA2dp.STATE_CONNECTED; BtCodec ↔ BluetoothCodecConfig constants).
// Zero engine.* or audio.* imports — standalone data layer.
package com.voxmachinaaudio.player.bt

/**
 * A single qualifying Bluetooth audio output device that is currently connected.
 *
 * Qualifying type set per the admission predicate:
 * [BtProfile.A2DP], [BtProfile.LE_HEADSET], [BtProfile.LE_SPEAKER].
 * LE Audio Broadcast (Auracast) is REFUSED — not included in the type set.
 *
 * [deviceId] is [android.media.AudioDeviceInfo.id] — session-volatile. Do NOT persist this.
 * Persistence uses ([productName], [profile]) via [BtRoutePreferences].
 *
 * [codec], [sampleRateHz], [bitsPerSample] are null when codec detection failed,
 * the required API is unavailable, or [BtCodec.UNKNOWN] applies.
 *
 * All [BtCodec.displayName] values are ≤ 12 characters — the Pipeline Card value-column
 * hard cap on Compact-Short.
 */
public data class BtRoute(
    /** [android.media.AudioDeviceInfo.id] — session-volatile; do NOT persist. */
    val deviceId: Int,
    /** [android.media.AudioDeviceInfo.productName] — used as the stable identity key with [profile]. */
    val productName: String,
    /** Bluetooth transport profile. */
    val profile: BtProfile,
    /**
     * Codec active on this route, or null if detection failed / API unavailable.
     * [BtCodec.UNKNOWN] is returned explicitly when the query succeeds but the codec
     * cannot be identified. Null is reserved for query failure or unsupported API level.
     */
    val codec: BtCodec?,
    /** Codec target sample rate in Hz, or null if codec is null or unknown. */
    val sampleRateHz: Int?,
    /** Codec target bit depth, or null if codec is null or unknown. */
    val bitsPerSample: Int?,
)

/**
 * Bluetooth transport profile for a qualifying audio output device.
 *
 * LE Audio Broadcast (Auracast) is refused
 * and is NOT represented here.
 *
 * LE Audio admission ([LE_HEADSET], [LE_SPEAKER]) is gated on API 31+ at enumeration time
 * — only API 29/30 devices see [A2DP] routes.
 */
public enum class BtProfile(public val displayName: String) {
    A2DP("A2DP"),
    LE_HEADSET("LE Headset"),
    LE_SPEAKER("LE Speaker"),
}

/**
 * Bluetooth codec active on a [BtRoute].
 *
 * All [displayName] values are ≤ 12 characters — the Pipeline Card value-column hard cap
 * on Compact-Short. Verified by character count:
 * SBC=3, AAC=3, aptX=4, aptX HD=7, aptX Adapt=10, LDAC=4, LC3=3,
 * Samsung SSC=11, Opus=4, unknown=7. All within limit.
 */
public enum class BtCodec(public val displayName: String) {
    SBC("SBC"),
    AAC("AAC"),
    APTX("aptX"),
    APTX_HD("aptX HD"),
    /** aptX Adaptive — displayName "aptX Adapt" = 10 chars, within Pipeline Card 12-char cap. */
    APTX_ADAPTIVE("aptX Adapt"),
    LDAC("LDAC"),
    LC3("LC3"),
    /** Samsung Scalable Codec — displayName "Samsung SSC" = 11 chars, within 12-char cap. */
    SAMSUNG_SCALABLE("Samsung SSC"),
    OPUS("Opus"),
    /** Codec query succeeded but codec identity could not be determined. Distinct from null (query failure). */
    UNKNOWN("unknown"),
}
