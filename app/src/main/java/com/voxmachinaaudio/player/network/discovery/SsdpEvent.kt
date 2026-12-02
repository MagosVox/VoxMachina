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

/**
 * Sealed event type emitted by [SsdpClient.responses].
 *
 * Replaces the raw [SsdpResponse] emission so that ssdp:byebye departure
 * notifications can be propagated to [NetworkDiscoveryManager] alongside
 * normal discovered-device responses.
 *
 * - [Discovered] — carries a valid [SsdpResponse] from an M-SEARCH response
 *   or ssdp:alive NOTIFY. Triggers a device description fetch.
 * - [Departed] — carries the raw USN from an ssdp:byebye NOTIFY. Triggers
 *   removal of the matching device from `_discoveredDevices` and cancellation
 *   of any pending expiry timer.
 */
internal sealed class SsdpEvent {

    /**
     * An SSDP response (M-SEARCH reply or ssdp:alive NOTIFY) that carries a
     * usable USN and LOCATION. [NetworkDiscoveryManager] will attempt a device
     * description fetch for this response.
     */
    data class Discovered(val response: SsdpResponse) : SsdpEvent()

    /**
     * A ssdp:byebye NOTIFY for the given [usn]. The device must be removed from
     * the live discovered-devices list and its expiry timer cancelled.
     *
     * @property usn Raw USN header value from the byebye datagram.
     */
    data class Departed(val usn: String) : SsdpEvent()
}
