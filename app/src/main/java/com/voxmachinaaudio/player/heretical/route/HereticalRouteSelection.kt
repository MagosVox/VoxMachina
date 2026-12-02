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

package com.voxmachinaaudio.player.heretical.route

import com.voxmachinaaudio.player.bt.BtProfile

/**
 * Four-state user route selection for the heretical pipeline.
 *
 * [BuiltInSpeaker] is both the explicit speaker choice and the cold-start/default floor.
 * Missing or malformed persisted route data decodes to speaker.
 */
public sealed class HereticalRouteSelection {
    public object BuiltInSpeaker : HereticalRouteSelection()

    /**
     * Bluetooth output selected by the user.
     *
     * [productName] and [profile] together form the stable BT identity key.
     * [android.media.AudioDeviceInfo.id] is session-volatile and is NOT persisted;
     * only the product name + profile survives across reconnects and reboots.
     */
    public data class Bt(val productName: String, val profile: BtProfile) : HereticalRouteSelection()

    /**
     * USB DAC output via the Android shared mixer.
     *
     * [productName] is the stable persisted key used to identify the device across sessions.
     * [deviceId] is session-volatile (Android reassigns it after reconnect/reboot) and is
     * stored only as a best-effort hint for within-session id-match; [productName] is the
     * authoritative identity key.
     */
    public data class UsbShared(val productName: String, val deviceId: Int) : HereticalRouteSelection()

    /**
     * Analog wired headphone output.
     *
     * No stable payload — the wired device is singular and re-resolved from the live
     * [android.media.AudioDeviceInfo] list each session. Only the sentinel is persisted.
     */
    public object WiredHeadset : HereticalRouteSelection()
}
