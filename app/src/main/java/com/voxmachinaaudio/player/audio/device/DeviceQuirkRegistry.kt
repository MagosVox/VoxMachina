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

package com.voxmachinaaudio.player.audio.device

/**
 * Registry of known USB audio device quirk profiles.
 *
 * Pure Kotlin — no Android dependencies. Testable on plain JVM.
 *
 * Lookup is by vendorId + productId. Unknown devices receive
 * [DEFAULT] — a conservative profile that does less, not more.
 *
 * Conservative default doctrine:
 *   SET_CUR is OPTIONAL for unknown devices: attempted, but the session
 *   proceeds regardless of success or STALL. Rate switching uses PROVISIONAL
 *   mode (rateSwitchPrior=UNKNOWN) — unknown devices must pass a pre-session
 *   SET_CUR probe before switching from the scan-time baseline rate.
 *   A device with confirmed rate-switching capability earns a registry
 *   entry with rateSwitchPrior=KNOWN_SWITCHABLE (PROVEN mode).
 *
 * Adding a new device: add a [DeviceQuirkProfile] to [KNOWN_DEVICES].
 * No other changes required.
 */
object DeviceQuirkRegistry {

    /**
     * Conservative default for unknown devices.
     *
     * Does less, not more:
     *   - SET_CUR optional: attempted, not required. Proceeds on STALL.
     *   - PLL stabilization delay: 50ms after SET_CUR (field-tested safe at 0ms)
     *   - GET_RANGE attempted: reliable on most compliant devices
     *   - Rate switch via PROVISIONAL: pre-session SET_CUR probe required before
     *     switching from scan-time baseline. Devices earn PROVEN via registry entry.
     *   - Standard fallback rates materialized explicitly
     *
     * A device that requires different behavior earns a registry entry.
     */
    val DEFAULT = DeviceQuirkProfile(
        vendorId                = 0,
        productId               = 0,
        displayName             = "Unknown Device",
        postSetCurDelayMs       = 50L,   // PLL settle after SET_CUR — field-tested safe at 0ms on all fleet devices
        clockRangeQueryReliable = true,
        setCurBehavior          = SetCurBehavior.OPTIONAL,  // Try SET_CUR; proceed if it fails
        stableSampleRatesHz     = setOf(44100, 48000, 96000, 192000),
        rateSwitchPrior         = RateSwitchPrior.UNKNOWN,  // PROVISIONAL — unknown devices earn rate-switch trust via probe
    )

    /**
     * Known device profiles.
     * Keyed by (vendorId shl 16) or productId for O(1) lookup.
     */
    private val KNOWN_DEVICES: Map<Long, DeviceQuirkProfile> = buildMap {
        // TC44Grip: works on DEFAULT after claimInterface fix (field trial 20260322).
        // GET_RANGE returns 10 discrete rates, SET_CUR confirmed result=4.
    }

    /**
     * Return the quirk profile for this device, or [DEFAULT]
     * if the device is not in the registry.
     *
     * Never returns null. Never throws.
     */
    fun profileFor(vendorId: Int, productId: Int): DeviceQuirkProfile =
        KNOWN_DEVICES[key(vendorId, productId)] ?: DEFAULT

    /**
     * Whether this device has a known profile in the registry.
     */
    fun isKnown(vendorId: Int, productId: Int): Boolean =
        KNOWN_DEVICES.containsKey(key(vendorId, productId))

    private fun MutableMap<Long, DeviceQuirkProfile>.register(
        profile: DeviceQuirkProfile,
    ) {
        put(key(profile.vendorId, profile.productId), profile)
    }

    private fun key(vendorId: Int, productId: Int): Long =
        (vendorId.toLong() shl 16) or productId.toLong()
}
