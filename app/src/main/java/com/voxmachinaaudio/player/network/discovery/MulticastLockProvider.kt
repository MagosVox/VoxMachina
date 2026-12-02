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

package com.voxmachinaaudio.player.network.discovery

import android.net.wifi.WifiManager

/**
 * Thin interface over [WifiManager.MulticastLock] acquisition, introduced so
 * [NetworkDiscoveryManager] can be unit-tested without a real Android framework.
 *
 * Production usage:
 * ```kotlin
 * AndroidMulticastLockProvider(wifiManager)
 * ```
 *
 * Test usage:
 * ```kotlin
 * NoOpMulticastLockProvider()
 * ```
 */
internal interface MulticastLockProvider {
    fun acquire()
    fun release()
}

/** Production implementation — delegates to [WifiManager.MulticastLock]. */
internal class AndroidMulticastLockProvider(
    wifiManager: WifiManager,
    tag: String = "VoxMachina:SsdpDiscovery",
) : MulticastLockProvider {

    private val lock = wifiManager.createMulticastLock(tag).apply {
        setReferenceCounted(false)
    }

    override fun acquire() = lock.acquire()
    override fun release() = lock.release()
}

/** No-op implementation for unit tests. */
internal class NoOpMulticastLockProvider : MulticastLockProvider {
    override fun acquire() = Unit
    override fun release() = Unit
}
