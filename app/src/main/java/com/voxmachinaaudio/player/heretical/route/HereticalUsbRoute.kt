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

// Zero engine.* or audio.* imports — segregation-test-clean.
package com.voxmachinaaudio.player.heretical.route

/**
 * A single qualifying USB audio output device currently connected and available via
 * the Android shared mixer.
 *
 * Populated by [com.voxmachinaaudio.player.bt.BtRouteRepository.usbRoutes] from
 * [android.media.AudioDeviceInfo.TYPE_USB_DEVICE] and
 * [android.media.AudioDeviceInfo.TYPE_USB_HEADSET] outputs. Enumeration requires no
 * additional permission — [android.media.AudioManager.getDevices] is unrestricted.
 *
 * [deviceId] is [android.media.AudioDeviceInfo.id] — session-volatile. Do NOT persist by id.
 * Persistence uses [productName] via [com.voxmachinaaudio.player.bt.BtRoutePreferences]
 * (same DataStore, separate key set).
 *
 * USB shared-mixer output picker.
 */
public data class HereticalUsbRoute(
    /** [android.media.AudioDeviceInfo.id] — session-volatile; do NOT persist. */
    val deviceId: Int,
    /** [android.media.AudioDeviceInfo.productName] — used as the stable identity key. */
    val productName: String,
)
