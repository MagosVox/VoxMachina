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
 * Raw record emitted by [SsdpClient] for each inbound SSDP datagram that
 * carries a usable USN and LOCATION. This is an internal pipeline type —
 * callers receive [DiscoveredDevice] only after description fetch succeeds.
 *
 * @property usn Raw `USN` header value (e.g. `uuid:X` or `uuid:X::urn:...`).
 * @property location Raw `LOCATION` header value. Validated for absolute
 *   HTTP(S) form before the description fetch is attempted.
 * @property st `ST` or `NT` header value from the response/announcement.
 * @property maxAgeSeconds Parsed `max-age` value from the `CACHE-CONTROL` header,
 *   clamped to `[5, 86400]`, or `null` if the header was absent. Used by
 *   [NetworkDiscoveryManager] to schedule per-device expiry timers per
 *   UPnP Device Architecture 1.1 §1.2 cache-control semantics.
 */
internal data class SsdpResponse(
    val usn: String,
    val location: String,
    val st: String,
    val maxAgeSeconds: Int? = null,
)
