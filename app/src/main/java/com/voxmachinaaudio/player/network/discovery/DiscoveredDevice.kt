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
 * A fully-validated UPnP/DLNA MediaServer discovered on the local network.
 *
 * **Emission invariant (post-fetch only):** A [DiscoveredDevice] is emitted by
 * [NetworkDiscoveryManager] only after ALL of the following have succeeded:
 * 1. SSDP response parsed (UUID + LOCATION extracted).
 * 2. HTTP GET on the LOCATION URL returned a 2xx response within the timeout.
 * 3. Device description XML parsed without error.
 * 4. A ContentDirectory service entry (any version ≥ 1) with an absolute control URL was found.
 *
 * **No provisional or partial instances exist.** Consumers may treat
 * every field as authoritative. [friendlyName] is non-nullable because it is
 * extracted from the description XML, not from the raw SSDP response.
 *
 * @property uuid Canonical UDN fragment — the `<UDN>` element value with the
 *   leading `"uuid:"` prefix stripped. Stable across rediscovery cycles.
 *   This is the deduplication key in [NetworkDiscoveryManager].
 * @property location Absolute HTTP(S) URL of the device description document,
 *   as received in the SSDP `LOCATION` header.
 * @property friendlyName Human-readable server name from `<friendlyName>` in
 *   the device description. Never null — devices with absent or empty
 *   [friendlyName] are discarded before emission.
 * @property manufacturer Optional manufacturer string from `<manufacturer>` in
 *   the device description. Null when the server omits the element (legal per
 *   DLNA). Used for Plex-no-DLNA detection (§XI.B.4).
 * @property controlUrl Absolute HTTP(S) URL of the ContentDirectory SOAP
 *   control endpoint. Validated as absolute before emission; Browse uses this
 *   directly for Browse actions.
 * @property expiresAtEpochMs Wall-clock deadline (epoch ms) at which this
 *   record's SSDP advertisement expires — `merge time + CACHE-CONTROL max-age`
 *   (or the documented 1800 s default when the server omits the header),
 *   stamped by [NetworkDiscoveryManager] at merge time.
 *   This is the CROSS-SESSION staleness truth: the
 *   retained device list survives between browse sessions, and the discovery
 *   manager prunes past-deadline records on session start and at each
 *   scan-window close. In-session removal is still driven by the live expiry
 *   timers and ssdp:byebye. `null` only on instances that have not passed
 *   through the manager's merge (e.g. fetcher output before stamping).
 */
public data class DiscoveredDevice(
    val uuid: String,
    val location: String,
    val friendlyName: String,
    val manufacturer: String?,
    val controlUrl: String,
    val expiresAtEpochMs: Long? = null,
)
